package com.tfthelper.vision

import com.tfthelper.data.models.AugmentInfo
import com.tfthelper.data.models.CompInfo
import com.tfthelper.data.models.UnitInfo
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin fuzzy matcher resilient to OCR line breaks, punctuation noise,
 * and single-character CJK recognition errors (e.g., "升级洛" -> "升级咯！").
 */
object FuzzyMatcher {

    fun normalize(raw: String): String {
        return raw.lowercase()
            .replace(Regex("[\\s\\p{Punct}！，。、：；？“”‘’（）【】·]+"), "")
    }

    fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length

        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)

        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(
                    min(curr[j - 1] + 1, prev[j] + 1),
                    prev[j - 1] + cost
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }

    fun similarity(rawInput: String, candidate: String): Double {
        val a = normalize(rawInput)
        val b = normalize(candidate)
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        if (a.contains(b) || b.contains(a)) {
            val ratio = min(a.length, b.length).toDouble() / max(a.length, b.length).toDouble()
            return 0.78 + 0.22 * ratio
        }
        val dist = levenshtein(a, b)
        val maxLen = max(a.length, b.length)
        return (1.0 - dist.toDouble() / maxLen.toDouble()).coerceAtLeast(0.0)
    }

    data class AugmentMatch(val augment: AugmentInfo, val score: Double)

    fun matchAugment(
        ocrText: String,
        augments: List<AugmentInfo>,
        threshold: Double = 0.58
    ): AugmentMatch? {
        if (normalize(ocrText).length < 2) return null
        var best: AugmentMatch? = null
        for (aug in augments) {
            val candidates = buildList {
                add(aug.nameZh)
                add(aug.nameEn)
                addAll(aug.aliases)
            }
            var bestCandScore = 0.0
            for (c in candidates) {
                val s = similarity(ocrText, c)
                if (s > bestCandScore) bestCandScore = s
            }
            if (bestCandScore >= threshold && (best == null || bestCandScore > best.score)) {
                best = AugmentMatch(aug, bestCandScore)
            }
        }
        return best
    }

    /**
     * Checks if a shop slot's OCR text matches any core unit in the locked comp.
     */
    fun matchShopUnit(
        slotOcrText: String,
        targetUnits: List<UnitInfo>,
        threshold: Double = 0.62
    ): UnitInfo? {
        val cleaned = normalize(slotOcrText)
        if (cleaned.isEmpty()) return null
        var bestUnit: UnitInfo? = null
        var bestScore = 0.0
        for (unit in targetUnits) {
            val names = buildList {
                add(unit.nameZh)
                add(unit.nameEn)
                addAll(unit.aliases)
            }
            for (name in names) {
                val normName = normalize(name)
                if (normName.isEmpty()) continue
                val score = if (cleaned.contains(normName)) {
                    0.96
                } else {
                    similarity(cleaned, normName)
                }
                if (score >= threshold && score > bestScore) {
                    bestScore = score
                    bestUnit = unit
                }
            }
        }
        return bestUnit
    }

    fun matchAllUnitsInText(
        ocrText: String,
        comps: List<CompInfo>
    ): List<String> {
        val cleaned = normalize(ocrText)
        if (cleaned.isEmpty()) return emptyList()
        val matched = linkedSetOf<String>()
        for (comp in comps) {
            for (unit in comp.coreUnits) {
                val names = listOf(unit.nameZh, unit.nameEn) + unit.aliases
                if (names.any { n ->
                        val nn = normalize(n)
                        nn.length >= 2 && cleaned.contains(nn)
                    }) {
                    matched.add(unit.nameZh)
                }
            }
        }
        return matched.toList()
    }
}
