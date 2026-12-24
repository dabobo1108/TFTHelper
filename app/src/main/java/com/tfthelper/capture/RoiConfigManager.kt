package com.tfthelper.capture

import android.content.Context
import android.graphics.Bitmap
import com.google.gson.Gson
import com.tfthelper.data.models.GamePreset
import com.tfthelper.data.models.NormalizedRect

/**
 * Manages normalized (0.0..1.0) ROI coordinates with built-in presets for both
 * TFT Mobile Global (国际服) and Golden Spatula / 金铲铲之战 (国服), plus
 * dedicated Gold/Level and Right-HP anchors matching real mobile layouts.
 */
class RoiConfigManager(context: Context) {

    enum class Region(
        val labelZh: String,
        val colorHex: Int,
        val tftGlobalDefault: NormalizedRect,
        val jccCnDefault: NormalizedRect
    ) {
        TOP_BAR(
            "顶部阶段栏(如3-2)",
            0xFF2DD4BF.toInt(),
            NormalizedRect(0.35f, 0.00f, 0.65f, 0.08f),
            NormalizedRect(0.32f, 0.00f, 0.68f, 0.09f)
        ),
        GOLD_LEVEL(
            "底部金币与人口区",
            0xFF38BDF8.toInt(),
            NormalizedRect(0.08f, 0.74f, 0.56f, 0.84f),
            NormalizedRect(0.06f, 0.73f, 0.58f, 0.83f)
        ),
        RIGHT_HP(
            "右侧玩家血量栏",
            0xFFFB7185.toInt(),
            NormalizedRect(0.88f, 0.14f, 1.00f, 0.78f),
            NormalizedRect(0.87f, 0.14f, 1.00f, 0.78f)
        ),
        AUGMENTS(
            "海克斯三选一区域",
            0xFFE2B75B.toInt(),
            NormalizedRect(0.14f, 0.24f, 0.86f, 0.72f),
            NormalizedRect(0.12f, 0.22f, 0.88f, 0.74f)
        ),
        SHOP(
            "底部5张商店卡牌",
            0xFF22C55E.toInt(),
            NormalizedRect(0.18f, 0.81f, 0.84f, 0.99f),
            NormalizedRect(0.16f, 0.80f, 0.86f, 0.99f)
        ),
        ITEMS(
            "左侧装备栏",
            0xFFF59E0B.toInt(),
            NormalizedRect(0.00f, 0.16f, 0.11f, 0.72f),
            NormalizedRect(0.00f, 0.15f, 0.12f, 0.74f)
        );

        fun defaultFor(preset: GamePreset): NormalizedRect =
            if (preset == GamePreset.JCC_CN) jccCnDefault else tftGlobalDefault
    }

    private val prefs = context.getSharedPreferences("tft_roi_prefs", Context.MODE_PRIVATE)
    private val gson = Gson()

    fun getGamePreset(): GamePreset {
        val raw = prefs.getString("game_preset", GamePreset.TFT_GLOBAL.name)
        return runCatching { GamePreset.valueOf(raw ?: GamePreset.TFT_GLOBAL.name) }
            .getOrDefault(GamePreset.TFT_GLOBAL)
    }

    fun setGamePreset(preset: GamePreset, resetCustomRects: Boolean = true) {
        val editor = prefs.edit().putString("game_preset", preset.name)
        if (resetCustomRects) {
            for (r in Region.entries) {
                editor.remove(r.name)
            }
        }
        editor.apply()
    }

    fun getRect(region: Region): NormalizedRect {
        val fallback = region.defaultFor(getGamePreset())
        val raw = prefs.getString(region.name, null) ?: return fallback
        return runCatching {
            gson.fromJson(raw, NormalizedRect::class.java)?.clamped() ?: fallback
        }.getOrDefault(fallback)
    }

    fun saveRect(region: Region, rect: NormalizedRect) {
        prefs.edit().putString(region.name, gson.toJson(rect.clamped())).apply()
    }

    fun resetAll() {
        val currentPreset = getGamePreset()
        prefs.edit().clear().putString("game_preset", currentPreset.name).apply()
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
