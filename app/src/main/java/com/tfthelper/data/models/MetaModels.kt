package com.tfthelper.data.models

import com.google.gson.annotations.SerializedName

data class TftMetaDatabase(
    @SerializedName("schema_version") val schemaVersion: String = "1.1",
    @SerializedName("patch") val patch: String = "unknown",
    @SerializedName("set_name") val setName: String = "",
    @SerializedName("updated_at") val updatedAt: String = "",
    @SerializedName("components") val components: List<ItemComponent> = emptyList(),
    @SerializedName("completed_items") val completedItems: List<CompletedItem> = emptyList(),
    @SerializedName("augments") val augments: List<AugmentInfo> = emptyList(),
    @SerializedName("comps") val comps: List<CompInfo> = emptyList()
)

data class ItemComponent(
    @SerializedName("id") val id: String,
    @SerializedName("name_zh") val nameZh: String,
    @SerializedName("name_en") val nameEn: String,
    @SerializedName("short_zh") val shortZh: String
)

data class CompletedItem(
    @SerializedName("id") val id: String,
    @SerializedName("name_zh") val nameZh: String,
    @SerializedName("name_en") val nameEn: String,
    @SerializedName("components") val components: List<String>,
    @SerializedName("early_slam") val earlySlam: Int = 70,
    @SerializedName("tags") val tags: List<String> = emptyList()
)

data class AugmentInfo(
    @SerializedName("id") val id: String,
    @SerializedName("name_zh") val nameZh: String,
    @SerializedName("name_en") val nameEn: String,
    @SerializedName("aliases") val aliases: List<String> = emptyList(),
    @SerializedName("tier") val tier: String = "B",
    @SerializedName("category") val category: String = "COMBAT",
    @SerializedName("avp_by_stage") val avpByStage: Map<String, Double> = emptyMap(),
    @SerializedName("note") val note: String = ""
) {
    fun avpForStage(stage: String): Double {
        val bucket = when {
            stage.startsWith("2-") -> "2-1"
            stage.startsWith("3-") -> "3-2"
            stage.startsWith("4-") || stage.startsWith("5-") -> "4-2"
            else -> "2-1"
        }
        return avpByStage[bucket] ?: avpByStage.values.average().takeIf { !it.isNaN() } ?: 4.50
    }
}

data class CompInfo(
    @SerializedName("id") val id: String,
    @SerializedName("name_zh") val nameZh: String,
    @SerializedName("tier") val tier: String = "A",
    @SerializedName("avg_place") val avgPlace: Double = 4.30,
    @SerializedName("playstyle") val playstyle: String = "FAST_8",
    @SerializedName("early_board") val earlyBoard: String = "",
    @SerializedName("positioning_tip") val positioningTip: String = "",
    @SerializedName("core_units") val coreUnits: List<UnitInfo> = emptyList(),
    @SerializedName("priority_items") val priorityItems: List<String> = emptyList(),
    @SerializedName("tempo_rules") val tempoRules: Map<String, String> = emptyMap()
)

data class UnitInfo(
    @SerializedName("name_zh") val nameZh: String,
    @SerializedName("name_en") val nameEn: String,
    @SerializedName("aliases") val aliases: List<String> = emptyList(),
    @SerializedName("cost") val cost: Int = 1,
    @SerializedName("is_carry") val isCarry: Boolean = false
)

enum class StreakState(val labelZh: String) {
    WIN_STREAK("连胜"),
    LOSS_STREAK("连败"),
    MIXED("交替")
}

enum class AssistantMode(val labelZh: String) {
    IDLE("休眠"),
    AUGMENT("海克斯"),
    ROLLDOWN("盯牌"),
    DEEP_ADVICE("AI棋路")
}

enum class GamePreset(val labelZh: String) {
    TFT_GLOBAL("国际服 TFT 手游"),
    JCC_CN("国服金铲铲之战")
}

data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    fun clamped(): NormalizedRect {
        val l = left.coerceIn(0f, 0.98f)
        val t = top.coerceIn(0f, 0.98f)
        val r = right.coerceIn(l + 0.02f, 1f)
        val b = bottom.coerceIn(t + 0.02f, 1f)
        return NormalizedRect(l, t, r, b)
    }
}

data class VlmAdviceResponse(
    @SerializedName("recommended_item") val recommendedItem: String = "",
    @SerializedName("target_comp") val targetComp: String = "",
    @SerializedName("next_move") val nextMove: String = "",
    @SerializedName("reason") val reason: String = ""
)
