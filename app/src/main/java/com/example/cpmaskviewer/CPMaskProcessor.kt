package com.example.cpmaskviewer

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale

class CPMaskProcessor(
    maxCachedMaps: Int = DEFAULT_MAP_CACHE_SIZE
) {
    private data class MapKey(val xBlocks: Int, val yBlocks: Int, val password: String)

    private val mapLock = Any()
    private val mapCache = object : LinkedHashMap<MapKey, IntArray>(maxCachedMaps, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<MapKey, IntArray>?): Boolean {
            return size > maxCachedMaps
        }
    }

    /**
     * Decrypts/scrambles [bitmap] in place when it is mutable ARGB_8888, avoiding extra Bitmap allocation.
     * Callers must only pass a Bitmap owned exclusively by the decryption step.
     */
    suspend fun processImage(bitmap: Bitmap, password: String): Bitmap =
        withContext(Dispatchers.Default) {
            val w = bitmap.width
            val h = bitmap.height
            if (w < BLOCK_SIZE || h < BLOCK_SIZE) return@withContext bitmap

            val target = if (bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888) {
                bitmap
            } else {
                bitmap.copy(Bitmap.Config.ARGB_8888, true)
            }

            val pixels = IntArray(w * h)
            target.getPixels(pixels, 0, w, 0, 0, w, h)

            val ctx = currentCoroutineContext()
            transformPixelsInPlace(
                pixels = pixels,
                width = w,
                height = h,
                password = password,
                checkCancelled = { ctx.ensureActive() }
            )

            target.setPixels(pixels, 0, w, 0, 0, w, h)
            target
        }

    /**
     * Transforms [pixels] (row-major ARGB_8888) in place using CP-Mask 8x8 block permutation and color inversion/R-G swap.
     * Pixels outside the largest 8x8-aligned region remain untouched.
     */
    internal fun transformPixelsInPlace(
        pixels: IntArray,
        width: Int,
        height: Int,
        password: String,
        checkCancelled: () -> Unit = {}
    ) {
        val xBlocks = width / BLOCK_SIZE
        val yBlocks = height / BLOCK_SIZE
        val masu = xBlocks * yBlocks
        if (masu == 0) return

        val cpm = getOrCreatePermutationMap(xBlocks, yBlocks, password, checkCancelled)

        var c = 0
        for (yB in 0 until yBlocks) {
            val dstBaseY = yB * BLOCK_SIZE
            for (xB in 0 until xBlocks) {
                if ((c and 0xFF) == 0) checkCancelled()

                val srcIdx = cpm[c]
                if (srcIdx >= c) {
                    val dstBaseX = xB * BLOCK_SIZE
                    if (srcIdx == c) {
                        // Self-mapped block: ((c xor c) % 2) == 0, so no transpose needed.
                        for (by in 0 until BLOCK_SIZE) {
                            val rowOffset = (dstBaseY + by) * width + dstBaseX
                            for (bx in 0 until BLOCK_SIZE) {
                                val idx = rowOffset + bx
                                pixels[idx] = transformColor(pixels[idx])
                            }
                        }
                    } else {
                        val srcBaseX = (srcIdx % xBlocks) * BLOCK_SIZE
                        val srcBaseY = (srcIdx / xBlocks) * BLOCK_SIZE
                        val transpose = ((srcIdx xor c) and 1) == 1

                        if (transpose) {
                            for (by in 0 until BLOCK_SIZE) {
                                val rowA = (dstBaseY + by) * width + dstBaseX
                                for (bx in 0 until BLOCK_SIZE) {
                                    val idxA = rowA + bx
                                    val idxB = (srcBaseY + bx) * width + (srcBaseX + by)
                                    val pA = pixels[idxA]
                                    val pB = pixels[idxB]
                                    pixels[idxA] = transformColor(pB)
                                    pixels[idxB] = transformColor(pA)
                                }
                            }
                        } else {
                            for (by in 0 until BLOCK_SIZE) {
                                val rowA = (dstBaseY + by) * width + dstBaseX
                                val rowB = (srcBaseY + by) * width + srcBaseX
                                for (bx in 0 until BLOCK_SIZE) {
                                    val idxA = rowA + bx
                                    val idxB = rowB + bx
                                    val pA = pixels[idxA]
                                    val pB = pixels[idxB]
                                    pixels[idxA] = transformColor(pB)
                                    pixels[idxB] = transformColor(pA)
                                }
                            }
                        }
                    }
                }
                c++
            }
        }
    }

    internal fun getOrCreatePermutationMap(
        xBlocks: Int,
        yBlocks: Int,
        password: String,
        checkCancelled: () -> Unit = {}
    ): IntArray {
        val normalized = normalizePassword(password)
        val key = MapKey(xBlocks, yBlocks, normalized)
        synchronized(mapLock) {
            mapCache[key]?.let { return it }
        }

        val computed = buildPermutationMap(xBlocks * yBlocks, normalized, checkCancelled)
        synchronized(mapLock) {
            mapCache[key] = computed
        }
        return computed
    }

    internal fun clearMapCache() {
        synchronized(mapLock) {
            mapCache.clear()
        }
    }

    companion object {
        const val BLOCK_SIZE = 8
        const val DEFAULT_PASSWORD = "SAMPLE"
        private const val DEFAULT_MAP_CACHE_SIZE = 16
        private const val CPC = "PWSUIHJTFEVBMCADYLONRGKXQZ"

        fun normalizePassword(password: String): String = password.uppercase(Locale.US)

        fun hasUnsupportedPasswordChars(password: String): Boolean =
            password.any { ch -> ch !in 'A'..'Z' && ch !in 'a'..'z' }

        internal fun buildPermutationMap(
            masu: Int,
            normalizedPassword: String,
            checkCancelled: () -> Unit = {}
        ): IntArray {
            val passLen = if (normalizedPassword.isNotEmpty()) normalizedPassword.length else 1
            val cpa = IntArray(masu)
            val cpm = IntArray(masu)

            var a = -1
            var b = 1

            for (cnt in 0 until masu) {
                if ((cnt and 0xFF) == 0) checkCancelled()

                val charIdx = if (normalizedPassword.isNotEmpty()) {
                    normalizedPassword[cnt % passLen].code - 'A'.code
                } else {
                    -1
                }
                val cValBase = if (charIdx in 0..25) CPC[charIdx].code - 'A'.code else 0
                val cVal = cValBase + 1 + passLen + (masu % passLen) + cnt

                a = (a + cVal) % masu
                if (a < 0) a += masu

                while (cpa[a] != 0) {
                    a = (a + masu + b) % masu
                    if (a < 0) a += masu
                }
                cpa[a] = cnt + 1
                b = -b
            }

            val half = masu / 2 + masu % 2
            for (cnt in 0 until half) {
                val idxA = cpa[cnt] - 1
                val idxB = cpa[masu - 1 - cnt] - 1
                cpm[idxA] = idxB
                cpm[idxB] = idxA
            }

            return cpm
        }

        private fun transformColor(pixel: Int): Int {
            val alpha = pixel and 0xFF000000.toInt()
            val oldR = (pixel shr 16) and 0xFF
            val oldG = (pixel shr 8) and 0xFF
            val oldB = pixel and 0xFF
            val newR = 255 - oldG
            val newG = 255 - oldR
            val newB = 255 - oldB
            return alpha or (newR shl 16) or (newG shl 8) or newB
        }
    }
}
