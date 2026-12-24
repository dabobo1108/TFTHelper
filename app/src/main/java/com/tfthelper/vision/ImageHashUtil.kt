package com.tfthelper.vision

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Fast 64-bit Difference Hash (dHash) for detecting when the TFT shop refreshes
 * or when the stage changes, avoiding redundant OCR calls on static frames.
 */
object ImageHashUtil {

    fun computeDHash(bitmap: Bitmap): Long {
        val scaled = Bitmap.createScaledBitmap(bitmap, 9, 8, true)
        return try {
            val luma = IntArray(72)
            for (y in 0 until 8) {
                for (x in 0 until 9) {
                    val px = scaled.getPixel(x, y)
                    luma[y * 9 + x] = (Color.red(px) * 30 + Color.green(px) * 59 + Color.blue(px) * 11) / 100
                }
            }
            computeDHashFromLumaGrid(luma)
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    /**
     * Pure-JVM testable 64-bit dHash from a 9x8 (72-element) grayscale grid.
     */
    fun computeDHashFromLumaGrid(luma9x8: IntArray): Long {
        require(luma9x8.size == 72) { "Expected 9x8=72 luma values" }
        var hash = 0L
        var bit = 0
        for (y in 0 until 8) {
            for (x in 0 until 8) {
                val left = luma9x8[y * 9 + x]
                val right = luma9x8[y * 9 + x + 1]
                if (left > right) {
                    hash = hash or (1L shl bit)
                }
                bit++
            }
        }
        return hash
    }

    fun hammingDistance(a: Long, b: Long): Int {
        return java.lang.Long.bitCount(a xor b)
    }

    fun hasMeaningfulChange(prevHash: Long?, newHash: Long, threshold: Int = 5): Boolean {
        if (prevHash == null) return true
        return hammingDistance(prevHash, newHash) >= threshold
    }
}
