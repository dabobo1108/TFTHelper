package com.tfthelper

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tfthelper.capture.RoiConfigManager
import com.tfthelper.data.MetaRepository
import com.tfthelper.data.models.GamePreset
import com.tfthelper.data.models.NormalizedRect
import com.tfthelper.engine.MatchStateTracker
import com.tfthelper.engine.RuleDecisionEngine
import com.tfthelper.ui.CalibrationActivity
import com.tfthelper.ui.MainActivity
import com.tfthelper.vision.FuzzyMatcher
import com.tfthelper.vision.HudParser
import com.tfthelper.vision.ImageHashUtil
import com.tfthelper.vision.ItemIconMatcher
import com.tfthelper.vision.LocalOcrEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs on a real Android 14 tablet emulator (GitHub Actions AVD) to verify:
 * 1. APK installation, Context, and v1.1 Meta JSON loading (with earlyBoard & positioningTip)
 * 2. MainActivity (including TFT/JCC preset buttons) & CalibrationActivity (6 regions) launch cleanly
 * 3. Real on-device Google ML Kit Chinese + Latin + Digit OCR on a synthetic TFT frame
 * 4. 6-Region ROI persistence, GamePreset switching, dHash Bitmap diffing, and HSV item bench estimator
 */
@RunWith(AndroidJUnit4::class)
class TabletEmulatorInstrumentedTest {

    @Test
    fun appContextAndBundledMetaLoadOnAndroid() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(ctx.packageName.startsWith("com.tfthelper.tablet"))

        val repo = MetaRepository(ctx)
        val validation = MetaRepository.validateMeta(repo.currentMeta)
        assertTrue("Bundled meta must be valid on Android: ${validation.reason}", validation.isValid)
        assertEquals(36, repo.currentMeta.completedItems.size)
        assertTrue(repo.currentMeta.comps.all { it.earlyBoard.isNotBlank() && it.positioningTip.isNotBlank() })
    }

    @Test
    fun mainActivityAndCalibrationActivityLaunchCleanly() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNotNull(activity.findViewById(R.id.btnStartAssistant))
                assertNotNull(activity.findViewById(R.id.tvMetaStatus))
                assertNotNull(activity.findViewById(R.id.btnPresetTft))
                assertNotNull(activity.findViewById(R.id.btnPresetJcc))
            }
        }

        ActivityScenario.launch(CalibrationActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNotNull(activity.window)
            }
        }
    }

    @Test
    fun realMlKitChineseOcrRecognizesSimulatedTftFrame() = runBlocking {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val meta = MetaRepository(ctx).currentMeta
        val ocr = LocalOcrEngine()

        val bmp = Bitmap.createBitmap(1280, 420, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(18, 24, 38))

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 54f
            typeface = Typeface.DEFAULT_BOLD
        }
        canvas.drawText("3-2  HP:78  Gold:46  Lv.6", 80f, 95f, paint)
        canvas.drawText("Level Up!", 80f, 210f, paint)
        canvas.drawText("Baron's Lair", 520f, 210f, paint)
        canvas.drawText("Mordekaiser", 80f, 330f, paint)

        try {
            val recognized = ocr.recognizeText(bmp)
            assertTrue("ML Kit OCR output must not be blank", recognized.isNotBlank())

            val hud = HudParser.parseTopBar(recognized, 100, 10, 4)
            assertEquals("3-2", hud.stage)
            assertEquals(78, hud.hp)
            assertEquals(46, hud.gold)
            assertEquals(6, hud.level)

            val augMatch = FuzzyMatcher.matchAugment(recognized, meta.augments)
            assertNotNull("ML Kit text should match a known augment: $recognized", augMatch)

            val pentakill = meta.comps.first { it.id == "pentakill_mordekaiser" }
            val unitMatch = FuzzyMatcher.matchShopUnit(recognized, pentakill.coreUnits)
            assertNotNull("ML Kit text should match Mordekaiser: $recognized", unitMatch)
            assertEquals("莫德凯撒", unitMatch!!.nameZh)

            val tracker = MatchStateTracker()
            tracker.updateHud(hud.stage, hud.hp, hud.gold, hud.level)
            val tempo = RuleDecisionEngine(meta).predictNextMove(tracker.snapshot())
            assertTrue(tempo.actionBadge.isNotBlank())
        } finally {
            ocr.close()
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    @Test
    fun roiPresetsDHashAndHsvItemMatcherWorkOnAndroidBitmaps() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val roi = RoiConfigManager(ctx)
        roi.setGamePreset(GamePreset.JCC_CN, resetCustomRects = true)
        assertEquals(GamePreset.JCC_CN, roi.getGamePreset())
        assertEquals(6, RoiConfigManager.Region.entries.size)

        val customShop = NormalizedRect(0.16f, 0.78f, 0.85f, 0.98f)
        roi.saveRect(RoiConfigManager.Region.SHOP, customShop)
        val loaded = roi.getRect(RoiConfigManager.Region.SHOP)
        assertEquals(customShop.left, loaded.left, 0.001f)

        // Verify dHash on real Android Bitmaps
        val frameA = Bitmap.createBitmap(320, 120, Bitmap.Config.ARGB_8888)
        val frameB = Bitmap.createBitmap(320, 120, Bitmap.Config.ARGB_8888)
        val canvasA = Canvas(frameA)
        val canvasB = Canvas(frameB)
        canvasA.drawColor(Color.DKGRAY)
        canvasB.drawColor(Color.DKGRAY)
        val pWhite = Paint().apply { color = Color.WHITE }
        canvasA.drawRect(10f, 10f, 120f, 110f, pWhite)
        canvasB.drawRect(200f, 10f, 310f, 110f, pWhite)

        val hashA = ImageHashUtil.computeDHash(frameA)
        val hashA2 = ImageHashUtil.computeDHash(frameA)
        val hashB = ImageHashUtil.computeDHash(frameB)
        assertFalse(ImageHashUtil.hasMeaningfulChange(hashA, hashA2))
        assertTrue(ImageHashUtil.hasMeaningfulChange(hashA, hashB))

        // Verify HSV item bench estimator on a synthetic bench with 2 bright colored slots (BF yellow + TEAR blue)
        val bench = Bitmap.createBitmap(80, 400, Bitmap.Config.ARGB_8888)
        val benchCanvas = Canvas(bench)
        benchCanvas.drawColor(Color.rgb(15, 20, 30))
        benchCanvas.drawRect(10f, 8f, 70f, 44f, Paint().apply { color = Color.rgb(235, 200, 35) })   // Slot 0: BF
        benchCanvas.drawRect(10f, 58f, 70f, 94f, Paint().apply { color = Color.rgb(30, 175, 240) }) // Slot 1: TEAR
        val estimated = ItemIconMatcher.estimateComponentsFromBench(bench, maxSlots = 8)
        assertTrue("Expected BF in $estimated", estimated.contains("BF"))
        assertTrue("Expected TEAR in $estimated", estimated.contains("TEAR"))

        frameA.recycle()
        frameB.recycle()
        bench.recycle()
        roi.setGamePreset(GamePreset.TFT_GLOBAL, resetCustomRects = true)
    }
}
