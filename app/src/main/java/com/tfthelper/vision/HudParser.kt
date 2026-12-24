package com.tfthelper.vision

/**
 * Extracts Stage (e.g., "3-2"), Gold, HP, and Level from noisy top-bar OCR output.
 */
object HudParser {

    data class ParsedHud(
        val stage: String? = null,
        val gold: Int? = null,
        val hp: Int? = null,
        val level: Int? = null
    )

    private val stageRegex = Regex("""([1-7])\s*[-—~_]\s*([1-7])""")
    private val levelRegex = Regex("""(?:Lv\.?|等级|人口)\s*(\d{1,2})""", RegexOption.IGNORE_CASE)
    private val hpRegex = Regex("""(?:HP|血量)\s*[:：]?\s*(\d{1,3})""", RegexOption.IGNORE_CASE)
    private val goldRegex = Regex("""(?:金币|G|Gold)\s*[:：]?\s*(\d{1,3})""", RegexOption.IGNORE_CASE)

    fun parseTopBar(rawText: String, fallbackHp: Int, fallbackGold: Int, fallbackLevel: Int): ParsedHud {
        val stageMatch = stageRegex.find(rawText)
        val stage = stageMatch?.let { "${it.groupValues[1]}-${it.groupValues[2]}" }

        val explicitLevel = levelRegex.find(rawText)?.groupValues?.get(1)?.toIntOrNull()
            ?.takeIf { it in 1..10 }
        val explicitHp = hpRegex.find(rawText)?.groupValues?.get(1)?.toIntOrNull()
            ?.takeIf { it in 1..100 }
        val explicitGold = goldRegex.find(rawText)?.groupValues?.get(1)?.toIntOrNull()
            ?.takeIf { it in 0..250 }

        if (explicitGold != null || explicitHp != null || explicitLevel != null) {
            return ParsedHud(
                stage = stage,
                gold = explicitGold ?: fallbackGold,
                hp = explicitHp ?: fallbackHp,
                level = explicitLevel ?: fallbackLevel
            )
        }

        // Remove stage token so stage digits aren't confused with gold/hp
        val withoutStage = stageMatch?.let { rawText.replace(it.value, " ") } ?: rawText
        val standaloneNums = Regex("""\b(\d{1,3})\b""")
            .findAll(withoutStage)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .toList()

        // Heuristic for TFT top bar: typically gold is a plausible 0..120 value
        val guessedGold = standaloneNums.firstOrNull { it in 0..120 }
        return ParsedHud(
            stage = stage,
            gold = guessedGold ?: fallbackGold,
            hp = fallbackHp,
            level = fallbackLevel
        )
    }
}
