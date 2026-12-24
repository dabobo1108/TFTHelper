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
import com.tfthelper.vision.ImageHashUtil
import com.tfthelper.vision.ItemIconMatcher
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
    fun bundledMetaPassesIntegrityGateAndHasTransitionTips() {
        val result = MetaRepository.validateMeta(meta)
        assertTrue("Bundled default meta failed validation: ${result.reason}", result.isValid)
        assertEquals(36, meta.completedItems.size)
        assertEquals(8, meta.components.size)
        assertTrue("All comps must include earlyBoard and positioningTip", meta.comps.all {
            it.earlyBoard.isNotBlank() && it.positioningTip.isNotBlank()
        })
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
        tracker.addComponent("BF")
        tracker.addComponent("CLOAK")
        tracker.addComponent("VEST")
        tracker.addComponent("BELT")

        tracker.markItemCrafted("SunfireCape", emptyList())

        val recs = engine.recommendItems(tracker.snapshot(), topN = 3)
        assertTrue(recs.isNotEmpty())
        assertEquals("Bloodthirster", recs.first().item.id)
        assertTrue("Duplicate Sunfire should be ranked below Bloodthirster", recs.first().item.id != "SunfireCape")
    }

    @Test
    fun tempoPredictorCoversEmergencyFast8AndReroll() {
        val tracker = MatchStateTracker()

        tracker.updateHud(newStage = "4-5", newHp = 22, newGold = 30, newLevel = 7)
        val emergency = engine.predictNextMove(tracker.snapshot())
        assertEquals("立刻梭哈锁血", emergency.actionBadge)
        assertEquals("RED", emergency.urgencyColor)

        tracker.updateHud(newStage = "4-2", newHp = 68, newGold = 54, newLevel = 7)
        tracker.setLockedComp("choreographer_ahri")
        val fast8 = engine.predictNextMove(tracker.snapshot())
        assertEquals("拉8大搜锁血", fast8.actionBadge)

        tracker.setLockedComp("reroll_qiyana")
        tracker.updateHud(newStage = "3-2", newHp = 75, newGold = 52, newLevel = 6)
        tracker.setStreak(StreakState.WIN_STREAK)
        val reroll = engine.predictNextMove(tracker.snapshot())
        assertEquals("卡50慢D三星", reroll.actionBadge)
    }

    @Test
    fun hudParserExtractsSplitMultiRegionHud() {
        val parsed = HudParser.parseMultiRegion(
            topBarText = "阶段 4-2",
            goldLevelText = "Lv.8  6/8  54",
            rightHpText = "玩家1 64\n玩家2 42",
            fallbackHp = 100,
            fallbackGold = 10,
            fallbackLevel = 4
        )
        assertEquals("4-2", parsed.stage)
        assertEquals(8, parsed.level)
        assertEquals(54, parsed.gold)
        assertEquals(64, parsed.hp)
    }

    @Test
    fun contestedCompDeprioritizesAndSuggestsPivot() {
        val tracker = MatchStateTracker()
        tracker.addObservedUnits(listOf("莫德凯撒", "佛耶戈", "阿狸"))
        tracker.addComponent("BF")
        tracker.addComponent("CLOAK")

        val before = engine.recommendComps(tracker.snapshot(), topN = 5)
        val pentakillBefore = before.first { it.comp.id == "pentakill_mordekaiser" }
        assertFalse(pentakillBefore.isContested)

        tracker.toggleContested("pentakill_mordekaiser")
        val after = engine.recommendComps(tracker.snapshot(), topN = 10)
        val pentakillAfter = after.first { it.comp.id == "pentakill_mordekaiser" }
        assertTrue(pentakillAfter.isContested)
        assertTrue(
            "Contested comp fitPercent should drop significantly",
            pentakillAfter.fitPercent < pentakillBefore.fitPercent
        )
    }

    @Test
    fun dHashDetectsShopRefreshAndSkipsStaticFrames() {
        val gridA = IntArray(72) { idx -> (idx % 9) * 25 }
        val gridSame = gridA.copyOf()
        val gridFlipped = IntArray(72) { idx -> (8 - (idx % 9)) * 25 }

        val hashA = ImageHashUtil.computeDHashFromLumaGrid(gridA)
        val hashSame = ImageHashUtil.computeDHashFromLumaGrid(gridSame)
        val hashFlipped = ImageHashUtil.computeDHashFromLumaGrid(gridFlipped)

        assertFalse("Identical frames must skip OCR", ImageHashUtil.hasMeaningfulChange(hashA, hashSame))
        assertTrue("Refreshed shop frame must trigger OCR", ImageHashUtil.hasMeaningfulChange(hashA, hashFlipped))
        assertTrue("First frame (null prevHash) must trigger OCR", ImageHashUtil.hasMeaningfulChange(null, hashA))
    }

    @Test
    fun itemIconMatcherClassifiesDominantComponentHues() {
        assertEquals("BF", ItemIconMatcher.classifyHsv(50f, 0.75f, 0.85f))
        assertEquals("BOW", ItemIconMatcher.classifyHsv(24f, 0.80f, 0.80f))
        assertEquals("BELT", ItemIconMatcher.classifyHsv(120f, 0.70f, 0.75f))
        assertEquals("TEAR", ItemIconMatcher.classifyHsv(200f, 0.75f, 0.85f))
        assertEquals("ROD", ItemIconMatcher.classifyHsv(280f, 0.70f, 0.80f))
        assertEquals("VEST", ItemIconMatcher.classifyHsv(0f, 0.05f, 0.80f))
        assertEquals("CLOAK", ItemIconMatcher.classifyHsv(0f, 0.08f, 0.48f))
        assertNull(ItemIconMatcher.classifyHsv(50f, 0.50f, 0.20f))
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
