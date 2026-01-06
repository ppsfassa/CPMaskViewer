package com.example.cpmaskviewer

import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

class CPMaskProcessor {

    suspend fun processImage(originalBitmap: Bitmap, password: String): Bitmap = withContext(Dispatchers.Default) {
        val w = originalBitmap.width
        val h = originalBitmap.height
        val xBlocks = w / 8
        val yBlocks = h / 8
        val targetW = xBlocks * 8
        val targetH = yBlocks * 8
        val masu = xBlocks * yBlocks

        if (masu == 0) return@withContext originalBitmap

        val pass = password.uppercase(Locale.US)
        val passLen = if (pass.isNotEmpty()) pass.length else 1

        // --- 1. 配列作成 (Create Arrays) ---
        val cpc = "PWSUIHJTFEVBMCADYLONRGKXQZ"
        val cpa = IntArray(masu)
        val cpm = IntArray(masu)

        var a = -1
        var b = 1

        // Initialize cpa array
        for (cnt in 0 until masu) {
            val charIdx = (pass[cnt % passLen].code - 'A'.code)
            // Ensure charIdx is valid for cpc (although password should only contain algo-compatible chars, we act safe)
            val cValBase = if (charIdx in 0..25) (cpc[charIdx].code - 'A'.code) else 0
            val cVal = cValBase + 1 + passLen + (masu % passLen) + cnt
            
            a = (a + cVal) % masu
            // Wrap negative result of module
            if (a < 0) a += masu

            while (cpa[a] != 0) {
                a = (a + masu + b) % masu
                if (a < 0) a += masu
            }
            cpa[a] = cnt + 1
            b *= -1
        }

        // Initialize cpm array (Permutation Map)
        for (cnt in 0 until (masu / 2 + masu % 2)) {
            val idxA = cpa[cnt] - 1
            val idxB = cpa[masu - 1 - cnt] - 1
            cpm[idxA] = idxB
            cpm[idxB] = idxA
        }

        // --- 2. ブロック・スクランブル処理 & 3. 色変換処理 (Block Scrambling & Color Transform) ---
        // Get pixels from the bitmap
        val pixels = IntArray(w * h)
        originalBitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val newPixels = IntArray(w * h)
        
        // Copy regions outside the target area directly (if any)
        // Since we are reconstructing the whole image, we can just copy original first if we want,
        // but here we will fill the target area and copy the rest.
        // For simplicity, let's copy everything first.
        System.arraycopy(pixels, 0, newPixels, 0, pixels.size)

        var c = 0
        for (yB in 0 until yBlocks) {
            for (xB in 0 until xBlocks) {
                val srcIdx = cpm[c]
                val xSrc = (srcIdx % xBlocks) * 8
                val ySrc = (srcIdx / xBlocks) * 8

                // Determine if we need to transpose
                val transpose = ((srcIdx xor c) % 2) == 1

                // Copy 8x8 block from (xSrc, ySrc) in pixels to (xB*8, yB*8) in newPixels
                // while applying color transform and transpose
                for (by in 0 until 8) {
                    for (bx in 0 until 8) {
                        // Source pixel coordinates relative to block
                        val srcBx = if (transpose) by else bx
                        val srcBy = if (transpose) bx else by
                        
                        // Source global index
                        val pSrcIndex = (ySrc + srcBy) * w + (xSrc + srcBx)
                        val pixel = pixels[pSrcIndex]

                        // --- Color Transformation ---
                        // Python Logic:
                        // 1. Invert (255 - val)
                        // 2. Swap Green and Red
                        //
                        // Android Color: ARGB (Int)
                        // A: (pixel >> 24) & 0xFF
                        // R: (pixel >> 16) & 0xFF
                        // G: (pixel >> 8) & 0xFF
                        // B: (pixel) & 0xFF
                        //
                        // Target R = 255 - Original G
                        // Target G = 255 - Original R
                        // Target B = 255 - Original B
                        
                        val alpha = (pixel shr 24) and 0xFF
                        val oldR = (pixel shr 16) and 0xFF
                        val oldG = (pixel shr 8) and 0xFF
                        val oldB = pixel and 0xFF

                        val newR = 255 - oldG
                        val newG = 255 - oldR
                        val newB = 255 - oldB

                        val newPixel = (alpha shl 24) or (newR shl 16) or (newG shl 8) or newB

                        // Destination global index
                        val pDstIndex = (yB * 8 + by) * w + (xB * 8 + bx)
                        newPixels[pDstIndex] = newPixel
                    }
                }
                c++
            }
        }

        return@withContext Bitmap.createBitmap(newPixels, w, h, Bitmap.Config.ARGB_8888)
    }
}
