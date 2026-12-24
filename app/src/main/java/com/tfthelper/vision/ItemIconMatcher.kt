package com.tfthelper.vision

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Lightweight on-device HSV color-signature estimator for the left item bench.
 * Scans vertical slots in the ITEMS ROI for bright non-background icon cells
 * and maps dominant hue/saturation clusters to base TFT components.
 * Designed as a fast zero-model helper alongside 1-tap manual correction chips.
 */
object ItemIconMatcher {

    fun estimateComponentsFromBench(itemsBenchBitmap: Bitmap, maxSlots: Int = 8): List<String> {
        if (itemsBenchBitmap.width < 12 || itemsBenchBitmap.height < 40) return emptyList()
        val slotH = itemsBenchBitmap.height / maxSlots
        if (slotH < 8) return emptyList()

        val detected = mutableListOf<String>()
        val hsv = FloatArray(3)

        for (slot in 0 until maxSlots) {
            val yStart = slot * slotH + slotH / 5
            val yEnd = ((slot + 1) * slotH - slotH / 5).coerceAtMost(itemsBenchBitmap.height - 1)
            val xStart = itemsBenchBitmap.width / 5
            val xEnd = (itemsBenchBitmap.width * 4 / 5).coerceAtMost(itemsBenchBitmap.width - 1)
            if (xEnd <= xStart || yEnd <= yStart) continue

            var brightPixels = 0
            var totalSamples = 0
            var sumHueSin = 0.0
            var sumHueCos = 0.0
            var sumSat = 0.0
            var sumVal = 0.0

            val stepX = ((xEnd - xStart) / 6).coerceAtLeast(1)
            val stepY = ((yEnd - yStart) / 6).coerceAtLeast(1)

            var y = yStart
            while (y < yEnd) {
                var x = xStart
                while (x < xEnd) {
                    val px = itemsBenchBitmap.getPixel(x, y)
                    Color.colorToHSV(px, hsv)
                    totalSamples++
                    if (hsv[2] > 0.36f) {
                        brightPixels++
                        val rad = Math.toRadians(hsv[0].toDouble())
                        sumHueSin += kotlin.math.sin(rad) * hsv[1]
                        sumHueCos += kotlin.math.cos(rad) * hsv[1]
                        sumSat += hsv[1]
                        sumVal += hsv[2]
                    }
                    x += stepX
                }
                y += stepY
            }

            if (totalSamples == 0 || brightPixels.toFloat() / totalSamples < 0.35f) continue

            val avgSat = (sumSat / brightPixels).toFloat()
            val avgVal = (sumVal / brightPixels).toFloat()
            var avgHue = Math.toDegrees(kotlin.math.atan2(sumHueSin, sumHueCos)).toFloat()
            if (avgHue < 0f) avgHue += 360f

            val comp = classifyHsv(avgHue, avgSat, avgVal)
            if (comp != null) detected.add(comp)
        }
        return detected
    }

    fun classifyHsv(hue: Float, sat: Float, value: Float): String? {
        if (value < 0.36f) return null
        if (sat < 0.18f) {
            return if (value > 0.62f) "VEST" else "CLOAK"
        }
        return when {
            hue in 38f..68f -> "BF"        // Golden yellow sword
            hue in 10f..38f -> "BOW"       // Orange-amber bow
            hue in 75f..155f -> "BELT"     // Emerald green belt
            hue in 175f..235f -> "TEAR"    // Cyan-blue tear
            hue in 245f..315f -> "ROD"     // Purple/violet rod
            hue >= 330f || hue < 10f -> "GLOVE" // Crimson/warm brown gloves
            else -> null
        }
    }
}
