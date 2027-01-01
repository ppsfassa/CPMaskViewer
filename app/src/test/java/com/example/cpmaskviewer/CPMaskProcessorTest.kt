package com.example.cpmaskviewer

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.random.Random

class CPMaskProcessorTest {

    private fun referenceProcess(pixels: IntArray, w: Int, h: Int, password: String): IntArray {
        val xBlocks = w / 8
        val yBlocks = h / 8
        val masu = xBlocks * yBlocks
        if (masu == 0) return pixels.copyOf()

        val pass = password.uppercase(Locale.US)
        val passLen = if (pass.isNotEmpty()) pass.length else 1
        val cpc = "PWSUIHJTFEVBMCADYLONRGKXQZ"
        val cpa = IntArray(masu)
        val cpm = IntArray(masu)

        var a = -1
        var b = 1
        for (cnt in 0 until masu) {
            val charIdx = if (pass.isNotEmpty()) pass[cnt % passLen].code - 'A'.code else -1
            val cValBase = if (charIdx in 0..25) cpc[charIdx].code - 'A'.code else 0
            val cVal = cValBase + 1 + passLen + (masu % passLen) + cnt
            a = (a + cVal) % masu
            if (a < 0) a += masu
            while (cpa[a] != 0) {
                a = (a + masu + b) % masu
                if (a < 0) a += masu
            }
            cpa[a] = cnt + 1
            b *= -1
        }
        for (cnt in 0 until (masu / 2 + masu % 2)) {
            val idxA = cpa[cnt] - 1
            val idxB = cpa[masu - 1 - cnt] - 1
            cpm[idxA] = idxB
            cpm[idxB] = idxA
        }

        val out = pixels.copyOf()
        var c = 0
        for (yB in 0 until yBlocks) {
            for (xB in 0 until xBlocks) {
                val srcIdx = cpm[c]
                val xSrc = (srcIdx % xBlocks) * 8
                val ySrc = (srcIdx / xBlocks) * 8
                val transpose = ((srcIdx xor c) % 2) == 1
                for (by in 0 until 8) {
                    for (bx in 0 until 8) {
                        val srcBx = if (transpose) by else bx
                        val srcBy = if (transpose) bx else by
                        val pixel = pixels[(ySrc + srcBy) * w + (xSrc + srcBx)]
                        val alpha = (pixel shr 24) and 0xFF
                        val oldR = (pixel shr 16) and 0xFF
                        val oldG = (pixel shr 8) and 0xFF
                        val oldB = pixel and 0xFF
                        out[(yB * 8 + by) * w + (xB * 8 + bx)] =
                            (alpha shl 24) or ((255 - oldG) shl 16) or ((255 - oldR) shl 8) or (255 - oldB)
                    }
                }
                c++
            }
        }
        return out
    }

    private fun randomPixels(w: Int, h: Int, seed: Long): IntArray {
        val rng = Random(seed)
        return IntArray(w * h) { rng.nextInt() }
    }

    @Test
    fun inPlaceMatchesReferenceAcrossSizesAndPasswords() {
        val processor = CPMaskProcessor()
        val cases = listOf(
            Triple(16, 16, "SAMPLE"),      // even block count
            Triple(24, 24, "SECRETKEY"),   // odd block count (includes self-mapped block)
            Triple(29, 19, "MixedCase"),   // non-multiple of 8 (border pixels preserved)
            Triple(8, 8, "A"),             // single block
            Triple(40, 24, "ABC123"),      // unsupported chars fallback to 0
            Triple(16, 24, "")             // empty password safety
        )

        for ((idx, case) in cases.withIndex()) {
            val (w, h, pass) = case
            val original = randomPixels(w, h, seed = idx + 1L)
            val expected = referenceProcess(original, w, h, pass)

            val actual = original.copyOf()
            processor.transformPixelsInPlace(actual, w, h, pass)
            assertArrayEquals("Mismatch for ${w}x$h pass='$pass'", expected, actual)

            // Applying twice restores the exact original image (involution property).
            processor.transformPixelsInPlace(actual, w, h, pass)
            assertArrayEquals("Involution failed for ${w}x$h pass='$pass'", original, actual)
        }
    }

    @Test
    fun imagesSmallerThanBlockRemainUnchanged() {
        val processor = CPMaskProcessor()
        val original = randomPixels(7, 15, seed = 99L)
        val actual = original.copyOf()
        processor.transformPixelsInPlace(actual, 7, 15, "SAMPLE")
        assertArrayEquals(original, actual)
    }

    @Test
    fun permutationMapIsCachedByDimensionsAndNormalizedPassword() {
        val processor = CPMaskProcessor()
        val m1 = processor.getOrCreatePermutationMap(4, 3, "sample")
        val m2 = processor.getOrCreatePermutationMap(4, 3, "SAMPLE")
        assertSame(m1, m2)
    }

    @Test(expected = IllegalStateException::class)
    fun transformHonorsCancellationCallback() {
        val processor = CPMaskProcessor()
        val pixels = randomPixels(32, 32, seed = 7L)
        processor.transformPixelsInPlace(pixels, 32, 32, "SAMPLE") {
            throw IllegalStateException("cancelled")
        }
    }

    @Test
    fun passwordValidationDetectsUnsupportedCharacters() {
        assertFalse(CPMaskProcessor.hasUnsupportedPasswordChars("SAMPLE"))
        assertFalse(CPMaskProcessor.hasUnsupportedPasswordChars("abcXYZ"))
        assertFalse(CPMaskProcessor.hasUnsupportedPasswordChars(""))
        assertTrue(CPMaskProcessor.hasUnsupportedPasswordChars("PASS1"))
        assertTrue(CPMaskProcessor.hasUnsupportedPasswordChars("AB CD"))
        assertTrue(CPMaskProcessor.hasUnsupportedPasswordChars("あいう"))
    }

    @Test
    fun naturalSortOrdersNumericSegmentsProperly() {
        val input = listOf("img10.png", "img2.png", "img1.png", "Img20.png", "img02.png", "a.png")
        val sorted = input.sortedWith(NaturalSort::compare)
        assertEquals(
            listOf("a.png", "img1.png", "img2.png", "img02.png", "img10.png", "Img20.png"),
            sorted
        )
    }
}
