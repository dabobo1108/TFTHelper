package com.tfthelper

import com.google.gson.Gson
import com.tfthelper.data.MetaRepository
import com.tfthelper.data.models.StreakState
import com.tfthelper.data.models.TftMetaDatabase
import com.tfthelper.engine.MatchStateTracker
import com.tfthelper.engine.RuleDecisionEngine
import com.tfthelper.engine.VlmAdvisorClient
import com.tfthelper.vision.FuzzyMatcher
import com.tfthelper.vision.HudParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class CoreEngineTest {

    private lateinit var meta: TftMetaDatabase
    private lateinit var engine: RuleDecisionEngine

    @Before
    fun setup() {
        val assetFile = File("src/main/assets/tft_meta_default.json")
        assertTrue("Bundled meta JSON must exist", assetFile.exists())
        meta = Gson().fromJson(assetFile.readText(), TftMetaDatabase::class.java)
        engine = RuleDecisionEngine(meta)
    }

    @Test
    fun bundledMetaPassesIntegrityGate() {
        val result = MetaRepository.validateMeta(meta)
        assertTrue("Bundled default meta failed validation: ${result.reason}", result.isValid)
        assertEquals(36, meta.completedItems.size)
        assertEquals(8, meta.components.size)
    }

    @Test
    fun corruptedPatchDayMetaIsRejected() {
        val emptyMeta = TftMetaDatabase(patch = "19.3", comps = emptyList(), augments = emptyList())
        val check = MetaRepository.validateMeta(emptyMeta)
        assertFalse("Empty patch-day meta must be rejected", check.isValid)
    }

    @Test
    fun fuzzyMatcherHandlesOcrTyposAndLineBreaks() {
        val typoMatch = FuzzyMatcher.matchAugment("升级洛", meta.augments)
        assertNotNull(typoMatch)
        assertEquals("level_up", typoMatch!!.augment.id)

        val multilineEnglish = FuzzyMatcher.matchAugment("Baron's\nLair", meta.augments)
        assertNotNull(multilineEnglish)
        assertEquals("barons_lair", multilineEnglish!!.augment.id)
    }

    @Test
    fun stageAwareAugmentRankingFlipsBetween2_1And4_2() {
        val levelUp = meta.augments.first { it.id == "level_up" }
        val boosterPP = meta.augments.first { it.id == "booster_pack_plusplus" }

        val tracker = MatchStateTracker()
        tracker.updateHud(newStage = "2-1", newHp = 100, newGold = 10, newLevel = 4)
        val rank21 = engine.rankAugments(listOf(0 to levelUp, 1 to boosterPP), tracker.snapshot())
        assertEquals("level_up", rank21.first().augment.id)
        assertEquals("必拿", rank21.first().verdict)

        tracker.updateHud(newStage = "4-2", newHp = 60, newGold = 45, newLevel = 8)
        val rank42 = engine.rankAugments(listOf(0 to levelUp, 1 to boosterPP), tracker.snapshot())
        assertEquals("booster_pack_plusplus", rank42.first().augment.id)
    }

    @Test
    fun shopRolldownMatcherHighlightsCoreUnitsOnly() {
        val pentakill = meta.comps.first { it.id == "pentakill_mordekaiser" }
        val hit = FuzzyMatcher.matchShopUnit("莫德凯撒 4", pentakill.coreUnits)
        assertNotNull(hit)
        assertEquals("莫德凯撒", hit!!.nameZh)

        val miss = FuzzyMatcher.matchShopUnit("金克丝 4", pentakill.coreUnits)
        assertNull(miss)
    }

    @Test
    fun itemRecommenderSuppressesDuplicateSunfireAndPrioritizesLockedCompBiS() {
        val tracker = MatchStateTracker()
        tracker.setLockedComp("pentakill_mordekaiser")
        tracker.updateHud(newStage = "3-2", newHp = 78, newGold = 40, newLevel = 6)
        // Own BF, CLOAK (Bloodthirster BiS), VEST, BELT (Sunfire)
        tracker.addComponent("BF")
        tracker.addComponent("CLOAK")
        tracker.addComponent("VEST")
        tracker.addComponent("BELT")

        // Mark Sunfire already equipped on board
        tracker.markItemCrafted("SunfireCape", emptyList())

        val recs = engine.recommendItems(tracker.snapshot(), topN = 3)
        assertTrue(recs.isNotEmpty())
        assertEquals("Bloodthirster", recs.first().item.id)
        assertTrue("Duplicate Sunfire should be ranked below Bloodthirster", recs.first().item.id != "SunfireCape")
    }

    @Test
    fun tempoPredictorCoversEmergencyFast8AndReroll() {
        val tracker = MatchStateTracker()

        // 1. Critical HP emergency
        tracker.updateHud(newStage = "4-5", newHp = 22, newGold = 30, newLevel = 7)
        val emergency = engine.predictNextMove(tracker.snapshot())
        assertEquals("立刻梭哈锁血", emergency.actionBadge)
        assertEquals("RED", emergency.urgencyColor)

        // 2. Standard Fast 8 at 4-2
        tracker.updateHud(newStage = "4-2", newHp = 68, newGold = 54, newLevel = 7)
        tracker.setLockedComp("choreographer_ahri")
        val fast8 = engine.predictNextMove(tracker.snapshot())
        assertEquals("拉8大搜锁血", fast8.actionBadge)

        // 3. Reroll 6 at 3-2 with 52 gold
        tracker.setLockedComp("reroll_qiyana")
        tracker.updateHud(newStage = "3-2", newHp = 75, newGold = 52, newLevel = 6)
        tracker.setStreak(StreakState.WIN_STREAK)
        val reroll = engine.predictNextMove(tracker.snapshot())
        assertEquals("卡50慢D三星", reroll.actionBadge)
    }

    @Test
    fun hudParserExtractsStageGoldHpAndLevel() {
        val parsed = HudParser.parseTopBar("阶段 3-2  金币: 46  HP: 78  Lv.6", 100, 10, 4)
        assertEquals("3-2", parsed.stage)
        assertEquals(46, parsed.gold)
        assertEquals(78, parsed.hp)
        assertEquals(6, parsed.level)
    }

    @Test
    fun vlmClientExtractsJsonFromMarkdownFence() {
        val raw = """
            ```json
            {"recommended_item":"鬼索的狂暴之刃","target_comp":"古风霞","next_move":"拉8大搜","reason":"攻速充裕且血量偏低"}
            ```
        """.trimIndent()
        val parsed = VlmAdvisorClient.extractAdviceJson(raw)
        assertNotNull(parsed)
        assertEquals("鬼索的狂暴之刃", parsed!!.recommendedItem)
        assertEquals("拉8大搜", parsed.nextMove)
    }
}
