package com.tfthelper.engine

import com.tfthelper.data.models.AugmentInfo
import com.tfthelper.data.models.CompInfo
import com.tfthelper.data.models.CompletedItem
import com.tfthelper.data.models.StreakState
import com.tfthelper.data.models.TftMetaDatabase

/**
 * Deterministic, zero-latency on-device decision engine for:
 * 1. Stage-aware Augment ranking (2-1 / 3-2 / 4-2 AVP + comp synergy)
 * 2. Craftable Item recommendation (prioritizes BiS for locked comp + early slams, skips duplicates)
 * 3. Comp pivot matching (owned units + item fit)
 * 4. Next-step tempo prediction (存钱吃息 / 拉人口 / 小搜稳血 / 大搜锁血 / 慢D三星)
 */
class RuleDecisionEngine(private val meta: TftMetaDatabase) {

    data class AugmentRecommendation(
        val augment: AugmentInfo,
        val stageAvp: Double,
        val verdict: String,
        val slotIndex: Int
    )

    data class ItemRecommendation(
        val item: CompletedItem,
        val score: Int,
        val reason: String
    )

    data class CompRecommendation(
        val comp: CompInfo,
        val fitPercent: Int,
        val missingUnits: List<String>,
        val matchedItems: List<String>
    )

    data class TempoAdvice(
        val actionBadge: String,
        val urgencyColor: String, // "GREEN", "AMBER", "RED"
        val detail: String
    )

    fun rankAugments(
        detectedSlots: List<Pair<Int, AugmentInfo>>,
        state: MatchStateTracker.Snapshot
    ): List<AugmentRecommendation> {
        val lockedComp = meta.comps.find { it.id == state.lockedCompId }
        return detectedSlots.map { (slotIdx, aug) ->
            var adjustedAvp = aug.avpForStage(state.stage)
            // Synergy bonus: econ augments shine when aiming for Fast 8 / Fast 9 in stage 2
            if (lockedComp != null) {
                if (lockedComp.playstyle in listOf("FAST_8", "FAST_9") && aug.category == "ECON" && state.stage.startsWith("2-")) {
                    adjustedAvp -= 0.15
                }
                if (lockedComp.playstyle.startsWith("REROLL") && aug.category == "REROLL" && state.stage.startsWith("2-")) {
                    adjustedAvp -= 0.25
                }
            }
            val verdict = when {
                adjustedAvp <= 4.00 -> "必拿"
                adjustedAvp <= 4.25 -> "推荐"
                adjustedAvp <= 4.45 -> "可用"
                else -> "建议刷新"
            }
            AugmentRecommendation(aug, adjustedAvp, verdict, slotIdx)
        }.sortedBy { it.stageAvp }
    }

    fun recommendItems(
        state: MatchStateTracker.Snapshot,
        topN: Int = 3
    ): List<ItemRecommendation> {
        if (state.ownedComponents.size < 2) return emptyList()

        val counts = state.ownedComponents.groupingBy { it }.eachCount()
        val lockedComp = meta.comps.find { it.id == state.lockedCompId }
        val isEarlyGame = state.stage.startsWith("2-") || state.stage in listOf("3-1", "3-2")

        val craftable = meta.completedItems.filter { item ->
            if (item.components.size != 2) return@filter false
            val c1 = item.components[0]
            val c2 = item.components[1]
            if (c1 == c2) (counts[c1] ?: 0) >= 2
            else (counts[c1] ?: 0) >= 1 && (counts[c2] ?: 0) >= 1
        }

        return craftable.map { item ->
            var score = item.earlySlam
            val reasons = mutableListOf<String>()

            // Penalize duplicate utility/unique-effect items already crafted
            val alreadyEquippedCount = state.equippedItems.count { it == item.id }
            if (alreadyEquippedCount > 0) {
                val isUniqueUtility = item.tags.contains("UTILITY") || item.id in setOf(
                    "SunfireCape", "IonicSpark", "Evenshroud", "LastWhisper", "Morellonomicon", "RedBuff"
                )
                score -= if (isUniqueUtility) 45 else 18
                reasons.add("已有同类装备")
            }

            if (lockedComp != null) {
                val idx = lockedComp.priorityItems.indexOf(item.id)
                if (idx in 0..2) {
                    score += 32
                    reasons.add("锁定阵容核心神装")
                } else if (idx >= 3) {
                    score += 18
                    reasons.add("锁定阵容前排/副C装")
                }
            } else {
                // Count how many S/A comps want this item
                val compDemand = meta.comps.count { it.priorityItems.contains(item.id) }
                score += compDemand * 3
                if (isEarlyGame && item.earlySlam >= 88) {
                    score += 12
                    reasons.add("前期通用打工神装")
                }
            }

            if (reasons.isEmpty()) {
                reasons.add(if (isEarlyGame) "平滑过渡装" else "补强战力")
            }

            ItemRecommendation(item, score, reasons.joinToString(" · "))
        }.sortedByDescending { it.score }.take(topN)
    }

    fun recommendComps(
        state: MatchStateTracker.Snapshot,
        topN: Int = 3
    ): List<CompRecommendation> {
        val craftableIds = recommendItems(state, topN = 12).map { it.item.id }.toSet()
        val availableItems = craftableIds + state.equippedItems.toSet()

        return meta.comps.map { comp ->
            val unitHits = comp.coreUnits.count { u ->
                state.observedUnits.any { obs ->
                    obs.equals(u.nameZh, ignoreCase = true) ||
                        obs.equals(u.nameEn, ignoreCase = true) ||
                        u.aliases.any { it.equals(obs, ignoreCase = true) }
                }
            }
            val unitRatio = if (comp.coreUnits.isNotEmpty()) unitHits.toDouble() / comp.coreUnits.size else 0.0

            val matchedItemIds = comp.priorityItems.filter { it in availableItems }
            val itemRatio = if (comp.priorityItems.isNotEmpty()) {
                matchedItemIds.size.toDouble() / minOf(4, comp.priorityItems.size)
            } else 0.0

            val tierBonus = if (comp.tier == "S") 12.0 else 4.0
            val lockedBonus = if (comp.id == state.lockedCompId) 25.0 else 0.0

            val rawScore = (unitRatio * 40.0) + (itemRatio.coerceAtMost(1.0) * 45.0) + tierBonus + lockedBonus
            val fitPercent = rawScore.toInt().coerceIn(25, 99)

            val missingUnits = comp.coreUnits
                .filter { u -> state.observedUnits.none { it.equals(u.nameZh, ignoreCase = true) } }
                .map { it.nameZh }

            val matchedItemNames = matchedItemIds.mapNotNull { id ->
                meta.completedItems.find { it.id == id }?.nameZh
            }

            CompRecommendation(comp, fitPercent, missingUnits, matchedItemNames)
        }.sortedByDescending { it.fitPercent }.take(topN)
    }

    fun predictNextMove(state: MatchStateTracker.Snapshot): TempoAdvice {
        val stageParts = state.stage.split("-")
        val major = stageParts.getOrNull(0)?.toIntOrNull() ?: 2
        val minor = stageParts.getOrNull(1)?.toIntOrNull() ?: 1
        val lockedComp = meta.comps.find { it.id == state.lockedCompId }
        val playstyle = lockedComp?.playstyle ?: "FAST_8"

        // Critical HP emergency override
        if (state.hp <= 28 && state.gold >= 16) {
            return TempoAdvice(
                actionBadge = "立刻梭哈锁血",
                urgencyColor = "RED",
                detail = "当前血量仅 ${state.hp}，进入容错红线，立刻搜牌提质量保前四。"
            )
        }

        // Reroll playstyle logic
        if (playstyle.startsWith("REROLL_")) {
            val targetLvl = playstyle.removePrefix("REROLL_").toIntOrNull() ?: 6
            return when {
                state.level < targetLvl && major <= 2 -> TempoAdvice(
                    actionBadge = "存钱吃利息",
                    urgencyColor = "GREEN",
                    detail = "赌狗阵容前期不按F升级，优先攒满 50 金币吃满利息。"
                )
                state.level < targetLvl && major >= 3 -> TempoAdvice(
                    actionBadge = "拉${targetLvl}级慢D",
                    urgencyColor = "AMBER",
                    detail = "升至 ${targetLvl} 人口后保持 50 金币，每回合用多余利息慢搜三星核心。"
                )
                state.gold >= 50 -> TempoAdvice(
                    actionBadge = "卡50慢D三星",
                    urgencyColor = "GREEN",
                    detail = "已达最佳搜牌等级(${state.level}级)，只花超出50金的利息追核心三星。"
                )
                else -> TempoAdvice(
                    actionBadge = "稳经济攒50",
                    urgencyColor = "GREEN",
                    detail = "当前 ${state.gold} 金币，先停手攒回 50 利息再继续慢搜。"
                )
            }
        }

        // Fast 8 / Fast 9 tempo logic
        return when {
            major == 2 && minor <= 3 && state.streak == StreakState.WIN_STREAK && state.level < 5 -> TempoAdvice(
                actionBadge = "拉人口保连胜",
                urgencyColor = "GREEN",
                detail = "连胜节奏良好，可提前升人口合通用过渡装压制战力。"
            )
            major == 2 && state.streak == StreakState.LOSS_STREAK -> TempoAdvice(
                actionBadge = "连败吃满息",
                urgencyColor = "GREEN",
                detail = "连败期绝不D牌不升级，控血吃最大利息并抢选秀核心散件。"
            )
            major == 3 && minor == 2 && state.level < 6 -> TempoAdvice(
                actionBadge = "3-2拉6人口",
                urgencyColor = "AMBER",
                detail = if (state.hp < 65) "血量偏低(${state.hp})，拉6人口小搜10-20金稳血。" else "血量健康，拉6补羁绊后继续存50利息。"
            )
            major == 4 && minor in 1..2 && state.level < 8 -> TempoAdvice(
                actionBadge = "拉8大搜锁血",
                urgencyColor = "RED",
                detail = "4阶段关键启动点，拉8人口大搜二星4费主C与主坦完成转型。"
            )
            major >= 4 && state.level >= 8 && playstyle == "FAST_9" && state.hp >= 55 && state.gold >= 40 -> TempoAdvice(
                actionBadge = "存钱上9级",
                urgencyColor = "GREEN",
                detail = "血量与经济充足，稳住战力准备5-1拉9搜五费大核吃鸡。"
            )
            state.gold >= 50 -> TempoAdvice(
                actionBadge = "吃息拉人口",
                urgencyColor = "GREEN",
                detail = "满50利息状态，用超出利息的金币稳步拉人口，不要盲目D牌。"
            )
            else -> {
                val stageTip = lockedComp?.tempoRules?.get(state.stage)
                    ?: "稳住当前经济(${state.gold}金)与血量(${state.hp})，优先合成不卡手的核心装。"
                TempoAdvice(
                    actionBadge = "稳血攒经济",
                    urgencyColor = "GREEN",
                    detail = stageTip
                )
            }
        }
    }
}
