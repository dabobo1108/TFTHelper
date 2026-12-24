package com.tfthelper.capture

import android.content.Context
import android.graphics.Bitmap
import com.google.gson.Gson
import com.tfthelper.data.models.NormalizedRect

/**
 * Manages normalized (0.0..1.0) ROI coordinates so tablet resolution changes
 * or slight aspect-ratio differences never break cropping.
 */
class RoiConfigManager(context: Context) {

    enum class Region(val labelZh: String, val colorHex: Int, val defaultRect: NormalizedRect) {
        TOP_BAR("顶部状态栏(阶段/金币/血量)", 0xFF2DD4BF.toInt(), NormalizedRect(0.28f, 0.00f, 0.74f, 0.09f)),
        AUGMENTS("海克斯三选一区域", 0xFFE2B75B.toInt(), NormalizedRect(0.14f, 0.24f, 0.86f, 0.72f)),
        SHOP("底部5张商店卡牌", 0xFF22C55E.toInt(), NormalizedRect(0.18f, 0.80f, 0.84f, 0.99f)),
        ITEMS("左侧装备栏", 0xFFF59E0B.toInt(), NormalizedRect(0.00f, 0.16f, 0.12f, 0.74f))
    }

    private val prefs = context.getSharedPreferences("tft_roi_prefs", Context.MODE_PRIVATE)
    private val gson = Gson()

    fun getRect(region: Region): NormalizedRect {
        val raw = prefs.getString(region.name, null) ?: return region.defaultRect
        return runCatching {
            gson.fromJson(raw, NormalizedRect::class.java)?.clamped() ?: region.defaultRect
        }.getOrDefault(region.defaultRect)
    }

    fun saveRect(region: Region, rect: NormalizedRect) {
        prefs.edit().putString(region.name, gson.toJson(rect.clamped())).apply()
    }

    fun resetAll() {
        prefs.edit().clear().apply()
    }

    companion object {
        fun cropNormalized(source: Bitmap, rect: NormalizedRect): Bitmap {
            val safe = rect.clamped()
            val x = (safe.left * source.width).toInt().coerceIn(0, source.width - 1)
            val y = (safe.top * source.height).toInt().coerceIn(0, source.height - 1)
            val w = ((safe.right - safe.left) * source.width).toInt().coerceIn(1, source.width - x)
            val h = ((safe.bottom - safe.top) * source.height).toInt().coerceIn(1, source.height - y)
            return Bitmap.createBitmap(source, x, y, w, h)
        }

        fun splitHorizontal(source: Bitmap, slots: Int): List<Bitmap> {
            val safeSlots = slots.coerceAtLeast(1)
            val slotW = (source.width / safeSlots).coerceAtLeast(1)
            return (0 until safeSlots).map { idx ->
                val x = (idx * slotW).coerceAtMost(source.width - 1)
                val w = if (idx == safeSlots - 1) (source.width - x).coerceAtLeast(1) else slotW.coerceAtMost(source.width - x)
                Bitmap.createBitmap(source, x, 0, w, source.height)
            }
        }
    }
}
