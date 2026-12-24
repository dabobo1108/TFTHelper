package com.tfthelper

import com.google.gson.Gson
import com.tfthelper.data.MetaRepository
import com.tfthelper.data.models.NormalizedRect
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Multi-round end-to-end game simulation & stress verification suite.
 * Exercises the exact production Kotlin modules across 5 full matches and extreme edge cases.
 */
class MultiRoundSimulationTest {

    private lateinit var meta: TftMetaDatabase
    private lateinit var engine: RuleDecisionEngine

    @Before
    fun setup() {
        val assetFile = File("src/main/assets/tft_meta_default.json")
        meta = Gson().fromJson(assetFile.readText(), TftMetaDatabase::class.java)
        engine = RuleDecisionEngine(meta)
    }

    @Test
    fun simulateMatch1_Fast8WinStreakPentakill() {
        println("=== [模拟对局 1] 速8连胜 · 五杀铁男 ===")
        val tracker = MatchStateTracker()

        // Round 2-1: Augment pick with noisy OCR
        val hud21 = HudParser.parseTopBar("2-1 金币:12 HP:100 Lv.4", 100, 10, 4)
        tracker.updateHud(hud21.stage, hud21.hp, hud21.gold, hud21.level)
        tracker.setStreak(StreakState.WIN_STREAK)

        val augOcr = listOf("纳什男爵\n之巢", "飞升", "升级洛")
        val detectedAugs = augOcr.mapIndexedNotNull { idx, raw ->
            FuzzyMatcher.matchAugment(raw, meta.augments)?.let { idx to it.augment }
        }
        assertEquals("Should recognize all 3 noisy augments", 3, detectedAugs.size)
        val ranked21 = engine.rankAugments(detectedAugs, tracker.snapshot())
        println("  [2-1 海克斯] Top1=${ranked21[0].augment.nameZh}(${ranked21[0].verdict}, AVP=${ranked21[0].stageAvp})")
        assertEquals("level_up", ranked21[0].augment.id)

        // Round 2-3: Components arrive (BF, CLOAK, VEST, BELT) -> slam Bloodthirster or Sunfire
        tracker.updateHud(newStage = "2-3", newHp = 100, newGold = 24, newLevel = 4)
        tracker.setLockedComp("pentakill_mordekaiser")
        listOf("BF", "CLOAK", "VEST", "BELT").forEach { tracker.addComponent(it) }
        val items23 = engine.recommendItems(tracker.snapshot())
        val tempo23 = engine.predictNextMove(tracker.snapshot())
        println("  [2-3 备战] 棋路=${tempo23.actionBadge} | 推荐装=${items23.map { it.item.nameZh }}")
        assertEquals("拉人口保连胜", tempo23.actionBadge)
        assertEquals("Bloodthirster", items23.first().item.id)

        // Mark Sunfire crafted -> verify duplicate Sunfire is suppressed if another VEST+BELT drops
        tracker.markItemCrafted("SunfireCape", listOf("VEST", "BELT"))
        tracker.addComponent("VEST")
        tracker.addComponent("BELT")
        val itemsAfterSunfire = engine.recommendItems(tracker.snapshot())
        println("  [2-5 穿戴日炎后] 新推荐装=${itemsAfterSunfire.map { "${it.item.nameZh}(${it.score})" }}")
        assertTrue("Bloodthirster must outrank duplicate Sunfire", itemsAfterSunfire.first().item.id == "Bloodthirster")

        // Round 4-2: Fast 8 Rolldown + 5-slot shop highlight check
        tracker.updateHud(newStage = "4-2", newHp = 78, newGold = 56, newLevel = 7)
        val tempo42 = engine.predictNextMove(tracker.snapshot())
        println("  [4-2 大搜] 棋路=${tempo42.actionBadge} (${tempo42.urgencyColor})")
        assertEquals("拉8大搜锁血", tempo42.actionBadge)

        val pentakill = meta.comps.first { it.id == "pentakill_mordekaiser" }
        val shopSlots = listOf("金克丝 4", "莫德凯撒 4", "阿狸 4", "佛耶戈 4", "吉格斯 1")
        val highlighted = shopSlots.mapIndexedNotNull { idx, txt ->
            FuzzyMatcher.matchShopUnit(txt, pentakill.coreUnits)?.let { idx to it.nameZh }
        }.toMap()
        println("  [4-2 盯牌高亮] 命中槽位=$highlighted")
        assertEquals(mapOf(1 to "莫德凯撒", 3 to "佛耶戈"), highlighted)
    }

    @Test
    fun simulateMatch2_LossStreakComebackAndEmergency() {
        println("=== [模拟对局 2] 连败转危为安 · 编舞阿狸 ===")
        val tracker = MatchStateTracker()
        tracker.setStreak(StreakState.LOSS_STREAK)
        tracker.updateHud(newStage = "2-5", newHp = 68, newGold = 42, newLevel = 4)

        val tempo25 = engine.predictNextMove(tracker.snapshot())
        println("  [2-5 连败] 棋路=${tempo25.actionBadge}")
        assertEquals("连败吃满息", tempo25.actionBadge)

        // Stage 3-2 low HP stabilization
        tracker.updateHud(newStage = "3-2", newHp = 54, newGold = 50, newLevel = 5)
        val tempo32 = engine.predictNextMove(tracker.snapshot())
        println("  [3-2 低血] 棋路=${tempo32.actionBadge} | ${tempo32.detail}")
        assertEquals("3-2拉6人口", tempo32.actionBadge)
        assertTrue(tempo32.detail.contains("小搜"))

        // Stage 4-5 critical HP emergency override
        tracker.updateHud(newStage = "4-5", newHp = 24, newGold = 32, newLevel = 8)
        val tempo45 = engine.predictNextMove(tracker.snapshot())
        println("  [4-5 容错红线] 棋路=${tempo45.actionBadge} (${tempo45.urgencyColor})")
        assertEquals("立刻梭哈锁血", tempo45.actionBadge)
        assertEquals("RED", tempo45.urgencyColor)

        // VLM malformed / fenced response resilience
        val fenced = "这是我的建议：\n```json\n{\"recommended_item\":\"蓝霸符\",\"target_comp\":\"编舞阿狸\",\"next_move\":\"全搜二星阿狸\",\"reason\":\"24血容错见底\"}\n```"
        val parsed = VlmAdvisorClient.extractAdviceJson(fenced)
        assertNotNull(parsed)
        assertEquals("蓝霸符", parsed!!.recommendedItem)
        assertEquals("全搜二星阿狸", parsed.nextMove)
    }

    @Test
    fun simulateMatch3_Level6RerollQiyana() {
        println("=== [模拟对局 3] 6级赌狗 · 赌奇亚娜 ===")
        val tracker = MatchStateTracker()
        tracker.setLockedComp("reroll_qiyana")

        tracker.updateHud(newStage = "2-3", newHp = 84, newGold = 28, newLevel = 4)
        val tempo23 = engine.predictNextMove(tracker.snapshot())
        println("  [2-3 赌狗前期] 棋路=${tempo23.actionBadge}")
        assertEquals("存钱吃利息", tempo23.actionBadge)

        tracker.updateHud(newStage = "3-2", newHp = 72, newGold = 54, newLevel = 6)
        val tempo32 = engine.predictNextMove(tracker.snapshot())
        println("  [3-2 6级满息] 棋路=${tempo32.actionBadge}")
        assertEquals("卡50慢D三星", tempo32.actionBadge)

        tracker.updateHud(newStage = "3-5", newHp = 65, newGold = 36, newLevel = 6)
        val tempo35 = engine.predictNextMove(tracker.snapshot())
        println("  [3-5 金币跌破50] 棋路=${tempo35.actionBadge}")
        assertEquals("稳经济攒50", tempo35.actionBadge)
    }

    @Test
    fun simulateMatch4_Fast9HighRollAndStage4AugmentFlip() {
        println("=== [模拟对局 4] 九五天胡局 · 泽丽吸血鬼 ===")
        val tracker = MatchStateTracker()
        tracker.setLockedComp("zeri_vladimir_fast9")
        tracker.updateHud(newStage = "4-2", newHp = 74, newGold = 52, newLevel = 8)

        val tempo42 = engine.predictNextMove(tracker.snapshot())
        println("  [4-2 8级高血量] 棋路=${tempo42.actionBadge}")
        assertEquals("存钱上9级", tempo42.actionBadge)

        // Verify 4-2 stage-aware augment flip: Booster Pack++ (3.84) beats Level Up! (4.48)
        val levelUp = meta.augments.first { it.id == "level_up" }
        val boosterPP = meta.augments.first { it.id == "booster_pack_plusplus" }
        val ranked42 = engine.rankAugments(listOf(0 to levelUp, 1 to boosterPP), tracker.snapshot())
        println("  [4-2 海克斯翻转] Top1=${ranked42[0].augment.nameZh}(${ranked42[0].stageAvp}) vs Top2=${ranked42[1].augment.nameZh}(${ranked42[1].stageAvp})")
        assertEquals("booster_pack_plusplus", ranked42[0].augment.id)
        assertEquals("建议刷新", ranked42[1].verdict)
    }

    @Test
    fun simulateMatch5_StressConcurrencyLatencyAndEdgeGuards() {
        println("=== [模拟对局 5] 极端压力、并发与边界容错核验 ===")

        // 1. 1,000-iteration 5-slot shop matching latency benchmark
        val ahriComp = meta.comps.first { it.id == "choreographer_ahri" }
        val sampleShop = listOf("阿狸 4", "莫德凯撒 4", "妮蔻 3", "加里奥 4", "奥拉夫 1")
        val startNs = System.nanoTime()
        var totalHits = 0
        repeat(1000) {
            for (slot in sampleShop) {
                if (FuzzyMatcher.matchShopUnit(slot, ahriComp.coreUnits) != null) totalHits++
            }
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        println("  [性能压测] 1000次×5卡槽盯牌匹配总耗时=${String.format("%.2f", elapsedMs)}ms (单次=${String.format("%.4f", elapsedMs / 1000.0)}ms), 命中=$totalHits")
        assertEquals(3000, totalHits)
        assertTrue("1000 rolldown scans must finish under 1000ms", elapsedMs < 1000.0)

        // 2. Multi-threaded MatchStateTracker concurrency test (10 threads x 200 ops)
        val tracker = MatchStateTracker()
        val pool = Executors.newFixedThreadPool(10)
        val latch = CountDownLatch(10)
        val failures = AtomicInteger(0)
        repeat(10) { tIdx ->
            pool.submit {
                try {
                    repeat(200) { i ->
                        tracker.updateHud(newStage = "3-${(i % 6) + 1}", newHp = 100 - (i % 80), newGold = i % 60, newLevel = 4 + (i % 5))
                        tracker.cycleStreak()
                        if (tIdx % 2 == 0) tracker.addComponent("BF") else tracker.removeComponent("BF")
                        val snap = tracker.snapshot()
                        engine.predictNextMove(snap)
                    }
                } catch (_: Throwable) {
                    failures.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }
        }
        latch.await()
        pool.shutdown()
        assertEquals("Zero concurrency exceptions expected", 0, failures.get())

        // 3. Extreme boundary clamping
        tracker.updateHud(newHp = -50, newGold = 9999, newLevel = 99)
        val clamped = tracker.snapshot()
        assertEquals(1, clamped.hp)
        assertEquals(300, clamped.gold)
        assertEquals(10, clamped.level)

        val badRect = NormalizedRect(-0.5f, 1.2f, 0.0f, 1.5f).clamped()
        assertTrue(badRect.left in 0f..1f && badRect.right in 0f..1f && badRect.right > badRect.left)
        assertTrue(badRect.top in 0f..1f && badRect.bottom in 0f..1f && badRect.bottom > badRect.top)

        // 4. Garbage OCR resilience
        val garbageHud = HudParser.parseTopBar("###@@@ 无效乱码 !!!", 82, 34, 6)
        assertEquals(82, garbageHud.hp)
        assertEquals(34, garbageHud.gold)
        assertEquals(6, garbageHud.level)

        // 5. Patch-day corrupt JSON rejection
        assertFalse(MetaRepository.validateMeta(null).isValid)
        assertFalse(MetaRepository.validateMeta(TftMetaDatabase(patch = "")).isValid)
        println("  [边界核验] 并发/越界/乱码/脏数据包全部通过")
    }
}
