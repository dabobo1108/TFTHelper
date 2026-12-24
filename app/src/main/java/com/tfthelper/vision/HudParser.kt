package com.tfthelper.vision

/**
 * Extracts Stage (TOP_BAR), Gold & Level (GOLD_LEVEL), and HP (RIGHT_HP)
 * cleanly from split mobile/tablet OCR regions, with fallback support for unified strings.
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
    private val levelSlashRegex = Regex("""\b(\d{1,2})\s*/\s*(\d{1,2})\b""")
    private val hpRegex = Regex("""(?:HP|血量)\s*[:：]?\s*(\d{1,3})""", RegexOption.IGNORE_CASE)
    private val goldRegex = Regex("""(?:金币|G|Gold)\s*[:：]?\s*(\d{1,3})""", RegexOption.IGNORE_CASE)

    fun parseMultiRegion(
        topBarText: String,
        goldLevelText: String,
        rightHpText: String,
        fallbackHp: Int,
        fallbackGold: Int,
        fallbackLevel: Int
    ): ParsedHud {
        val stage = stageRegex.find(topBarText)?.let { "${it.groupValues[1]}-${it.groupValues[2]}" }

        // Parse Level & Gold from GOLD_LEVEL region
        val explicitLvl = levelRegex.find(goldLevelText)?.groupValues?.get(1)?.toIntOrNull()
            ?.takeIf { it in 1..10 }
            ?: levelRegex.find(topBarText)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..10 }

        val explicitGold = goldRegex.find(goldLevelText)?.groupValues?.get(1)?.toIntOrNull()
            ?.takeIf { it in 0..250 }
            ?: goldRegex.find(topBarText)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..250 }

        val cleanedGoldArea = goldLevelText
            .replace(levelRegex, " ")
            .replace(levelSlashRegex, " ")
        val guessedGold = explicitGold ?: Regex("""\b(\d{1,3})\b""")
            .findAll(cleanedGoldArea)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .firstOrNull { it in 0..150 }

        // Parse HP from RIGHT_HP region (explicit label or plausible 1..100 number)
        val explicitHp = hpRegex.find(rightHpText)?.groupValues?.get(1)?.toIntOrNull()
            ?.takeIf { it in 1..100 }
            ?: hpRegex.find(topBarText)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..100 }

        val guessedHp = explicitHp ?: Regex("""\b(\d{1,3})\b""")
            .findAll(rightHpText)
            .mapNotNull { it.groupValues[1].toIntOrNull() }
            .firstOrNull { it in 1..100 }

        return ParsedHud(
            stage = stage,
            gold = guessedGold ?: fallbackGold,
            hp = guessedHp ?: fallbackHp,
            level = explicitLvl ?: fallbackLevel
        )
    }

    fun parseTopBar(rawText: String, fallbackHp: Int, fallbackGold: Int, fallbackLevel: Int): ParsedHud {
        return parseMultiRegion(
            topBarText = rawText,
            goldLevelText = rawText,
            rightHpText = rawText,
            fallbackHp = fallbackHp,
            fallbackGold = fallbackGold,
            fallbackLevel = fallbackLevel
        )
    }
}
