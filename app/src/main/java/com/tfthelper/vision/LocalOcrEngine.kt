package com.tfthelper.vision

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.tfthelper.capture.RoiConfigManager
import com.tfthelper.data.models.NormalizedRect
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Offline on-device OCR powered by Google ML Kit Chinese recognizer
 * (handles Simplified/Traditional Chinese, English champion names, and digits).
 */
class LocalOcrEngine {

    private val recognizer = TextRecognition.getClient(
        ChineseTextRecognizerOptions.Builder().build()
    )

    suspend fun recognizeText(bitmap: Bitmap): String = suspendCancellableCoroutine { cont ->
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { result ->
                if (cont.isActive) cont.resume(result.text.orEmpty())
            }
            .addOnFailureListener {
                if (cont.isActive) cont.resume("")
            }
    }

    suspend fun recognizeSlots(
        fullScreen: Bitmap,
        regionRect: NormalizedRect,
        slotCount: Int
    ): List<String> = coroutineScope {
        val regionBmp = RoiConfigManager.cropNormalized(fullScreen, regionRect)
        val slotBitmaps = RoiConfigManager.splitHorizontal(regionBmp, slotCount)
        try {
            slotBitmaps.map { slotBmp ->
                async { recognizeText(slotBmp) }
            }.awaitAll()
        } finally {
            slotBitmaps.forEach { if (!it.isRecycled) it.recycle() }
            if (!regionBmp.isRecycled) regionBmp.recycle()
        }
    }

    fun close() {
        runCatching { recognizer.close() }
    }
}
