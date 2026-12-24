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
import com.tfthelper.data.models.NormalizedRect
import com.tfthelper.engine.MatchStateTracker
import com.tfthelper.engine.RuleDecisionEngine
import com.tfthelper.ui.CalibrationActivity
import com.tfthelper.ui.MainActivity
import com.tfthelper.vision.FuzzyMatcher
import com.tfthelper.vision.HudParser
import com.tfthelper.vision.LocalOcrEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs on a real Android 14 tablet emulator (GitHub Actions AVD) to verify:
 * 1. APK installation, Context, and bundled Meta JSON loading
 * 2. MainActivity & CalibrationActivity launch without crashes
 * 3. Real on-device Google ML Kit Chinese + Latin + Digit OCR on a synthetic TFT frame
 * 4. ROI normalized cropping & SharedPreferences persistence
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
    }

    @Test
    fun mainActivityAndCalibrationActivityLaunchCleanly() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNotNull(activity.findViewById(R.id.btnStartAssistant))
                assertNotNull(activity.findViewById(R.id.tvMetaStatus))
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

        // Render a crisp 1280x420 synthetic TFT frame with HUD + Augment + Champion text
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

            // Verify HUD parsing on real ML Kit output
            val hud = HudParser.parseTopBar(recognized, 100, 10, 4)
            assertEquals("3-2", hud.stage)
            assertEquals(78, hud.hp)
            assertEquals(46, hud.gold)
            assertEquals(6, hud.level)

            // Verify Augment matching + stage-aware ranking on real ML Kit output
            val augMatch = FuzzyMatcher.matchAugment(recognized, meta.augments)
            assertNotNull("ML Kit text should match a known augment: $recognized", augMatch)

            // Verify Shop unit matching on real ML Kit output
            val pentakill = meta.comps.first { it.id == "pentakill_mordekaiser" }
            val unitMatch = FuzzyMatcher.matchShopUnit(recognized, pentakill.coreUnits)
            assertNotNull("ML Kit text should match Mordekaiser: $recognized", unitMatch)
            assertEquals("莫德凯撒", unitMatch!!.nameZh)

            // Verify end-to-end decision engine output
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
    fun roiConfigPersistenceAndNormalizedCropping() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val roi = RoiConfigManager(ctx)
        roi.resetAll()

        val customShop = NormalizedRect(0.16f, 0.78f, 0.85f, 0.98f)
        roi.saveRect(RoiConfigManager.Region.SHOP, customShop)
        val loaded = roi.getRect(RoiConfigManager.Region.SHOP)
        assertEquals(customShop.left, loaded.left, 0.001f)
        assertEquals(customShop.bottom, loaded.bottom, 0.001f)

        val tabletFrame = Bitmap.createBitmap(1920, 1200, Bitmap.Config.ARGB_8888)
        val shopCrop = RoiConfigManager.cropNormalized(tabletFrame, loaded)
        val slots = RoiConfigManager.splitHorizontal(shopCrop, 5)
        try {
            assertEquals(5, slots.size)
            slots.forEach { slot ->
                assertTrue(slot.width > 200)
                assertTrue(slot.height > 150)
            }
        } finally {
            slots.forEach { if (!it.isRecycled) it.recycle() }
            shopCrop.recycle()
            tabletFrame.recycle()
            roi.resetAll()
        }
    }
}
