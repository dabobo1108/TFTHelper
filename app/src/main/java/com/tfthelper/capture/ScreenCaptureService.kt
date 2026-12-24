package com.tfthelper.capture

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.tfthelper.R
import com.tfthelper.data.MetaRepository
import com.tfthelper.data.models.AssistantMode
import com.tfthelper.engine.MatchStateTracker
import com.tfthelper.engine.RuleDecisionEngine
import com.tfthelper.engine.VlmAdvisorClient
import com.tfthelper.ui.MainActivity
import com.tfthelper.ui.OverlayController
import com.tfthelper.vision.FuzzyMatcher
import com.tfthelper.vision.HudParser
import com.tfthelper.vision.LocalOcrEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Android 14/15 compliant foreground MediaProjection service.
 * Keeps a single long-lived VirtualDisplay + ImageReader to avoid Android 14
 * single-use projection token errors, drawing frames strictly on demand.
 */
class ScreenCaptureService : Service(), OverlayController.Callbacks {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "tft_helper_capture_channel"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var metaRepo: MetaRepository
    private lateinit var roiManager: RoiConfigManager
    private lateinit var ocrEngine: LocalOcrEngine
    private lateinit var stateTracker: MatchStateTracker
    private lateinit var vlmClient: VlmAdvisorClient
    private lateinit var overlayController: OverlayController

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureWidth = 1280
    private var captureHeight = 800
    private var rolldownJob: Job? = null
    private var lastAugmentResults: List<RuleDecisionEngine.AugmentRecommendation>? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        metaRepo = MetaRepository(this)
        roiManager = RoiConfigManager(this)
        ocrEngine = LocalOcrEngine()
        stateTracker = MatchStateTracker()
        vlmClient = VlmAdvisorClient()
        overlayController = OverlayController(this, this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14+ requirement: MUST call startForeground with FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        // BEFORE calling mediaProjectionManager.getMediaProjection().
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode == Activity.RESULT_OK && resultData != null) {
            setupMediaProjection(resultCode, resultData)
            overlayController.show(metaRepo.currentMeta.components)
            refreshOverlayUi("已启动 · Patch ${metaRepo.currentMeta.patch}")
        } else {
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun setupMediaProjection(resultCode: Int, data: Intent) {
        releaseProjection()

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)

        // Downscale gently if tablet is > 1920px wide to keep OCR fast & memory light
        val scale = if (metrics.widthPixels > 1920) 1920f / metrics.widthPixels else 1f
        captureWidth = (metrics.widthPixels * scale).toInt().coerceAtLeast(640)
        captureHeight = (metrics.heightPixels * scale).toInt().coerceAtLeast(480)
        val densityDpi = metrics.densityDpi

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpm.getMediaProjection(resultCode, data) ?: return
        mediaProjection = projection

        // Android 14+ requirement: register callback BEFORE createVirtualDisplay
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, mainHandler)

        imageReader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        virtualDisplay = projection.createVirtualDisplay(
            "TFTHelperVirtualDisplay",
            captureWidth,
            captureHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            mainHandler
        )
    }

    /**
     * Grabs the latest frame safely and corrects rowStride padding to avoid sheared bitmaps.
     */
    private fun captureLatestFrame(): Bitmap? {
        val reader = imageReader ?: return null
        val image = reader.acquireLatestImage() ?: return null
        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * captureWidth
            val paddedWidth = captureWidth + rowPadding / pixelStride

            val fullBitmap = Bitmap.createBitmap(paddedWidth, captureHeight, Bitmap.Config.ARGB_8888)
            fullBitmap.copyPixelsFromBuffer(buffer)
            if (paddedWidth == captureWidth) {
                fullBitmap
            } else {
                val cropped = Bitmap.createBitmap(fullBitmap, 0, 0, captureWidth, captureHeight)
                fullBitmap.recycle()
                cropped
            }
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        }
    }

    override fun onAnalyzeAugments() {
        stateTracker.setMode(AssistantMode.AUGMENT)
        serviceScope.launch {
            refreshOverlayUi("正在本地识别海克斯...")
            val frame = withContext(Dispatchers.Default) { captureLatestFrame() }
            if (frame == null) {
                refreshOverlayUi("未获取到画面帧，请切回游戏后重试")
                return@launch
            }
            try {
                val augRect = roiManager.getRect(RoiConfigManager.Region.AUGMENTS)
                val topRect = roiManager.getRect(RoiConfigManager.Region.TOP_BAR)

                val topBmp = RoiConfigManager.cropNormalized(frame, topRect)
                val topText = ocrEngine.recognizeText(topBmp)
                topBmp.recycle()

                val snapBefore = stateTracker.snapshot()
                val hud = HudParser.parseTopBar(topText, snapBefore.hp, snapBefore.gold, snapBefore.level)
                stateTracker.updateHud(hud.stage, hud.hp, hud.gold, hud.level)

                val slotTexts = ocrEngine.recognizeSlots(frame, augRect, 3)
                val detected = slotTexts.mapIndexedNotNull { idx, txt ->
                    FuzzyMatcher.matchAugment(txt, metaRepo.currentMeta.augments)?.let { idx to it.augment }
                }
                val engine = RuleDecisionEngine(metaRepo.currentMeta)
                lastAugmentResults = engine.rankAugments(detected, stateTracker.snapshot())
                refreshOverlayUi("海克斯识别完成（命中 ${detected.size}/3）")
            } finally {
                if (!frame.isRecycled) frame.recycle()
            }
        }
    }

    override fun onQuickAnalyzeAll() {
        serviceScope.launch {
            refreshOverlayUi("正在分析状态栏与商店...")
            val frame = withContext(Dispatchers.Default) { captureLatestFrame() }
            if (frame == null) {
                refreshOverlayUi("未获取到画面帧，请确认游戏在前台")
                return@launch
            }
            try {
                val topRect = roiManager.getRect(RoiConfigManager.Region.TOP_BAR)
                val shopRect = roiManager.getRect(RoiConfigManager.Region.SHOP)

                val topBmp = RoiConfigManager.cropNormalized(frame, topRect)
                val topText = ocrEngine.recognizeText(topBmp)
                topBmp.recycle()

                val snapBefore = stateTracker.snapshot()
                val hud = HudParser.parseTopBar(topText, snapBefore.hp, snapBefore.gold, snapBefore.level)
                stateTracker.updateHud(hud.stage, hud.hp, hud.gold, hud.level)

                val shopTexts = ocrEngine.recognizeSlots(frame, shopRect, 5)
                val foundUnits = FuzzyMatcher.matchAllUnitsInText(
                    shopTexts.joinToString(" "),
                    metaRepo.currentMeta.comps
                )
                stateTracker.addObservedUnits(foundUnits)
                refreshOverlayUi("分析完成 · 识别英雄 ${foundUnits.size} 个")
            } finally {
                if (!frame.isRecycled) frame.recycle()
            }
        }
    }

    override fun onToggleRolldown(enabled: Boolean) {
        rolldownJob?.cancel()
        if (!enabled) {
            stateTracker.setMode(AssistantMode.IDLE)
            overlayController.clearShopHighlights()
            refreshOverlayUi("盯牌模式已关闭")
            return
        }

        val snap = stateTracker.snapshot()
        val lockedComp = metaRepo.currentMeta.comps.find { it.id == snap.lockedCompId }
            ?: metaRepo.currentMeta.comps.firstOrNull()
        if (lockedComp == null) {
            refreshOverlayUi("无可用阵容数据")
            return
        }
        if (snap.lockedCompId == null) {
            stateTracker.setLockedComp(lockedComp.id)
        }
        stateTracker.setMode(AssistantMode.ROLLDOWN)
        refreshOverlayUi("盯牌已开：正在高亮【${lockedComp.nameZh.substringBefore(" ")}】核心卡")

        rolldownJob = serviceScope.launch {
            while (isActive) {
                val frame = withContext(Dispatchers.Default) { captureLatestFrame() }
                if (frame != null) {
                    try {
                        val shopRect = roiManager.getRect(RoiConfigManager.Region.SHOP)
                        val slotTexts = ocrEngine.recognizeSlots(frame, shopRect, 5)
                        val activeComp = metaRepo.currentMeta.comps.find { it.id == stateTracker.snapshot().lockedCompId }
                            ?: lockedComp
                        val matched = mutableMapOf<Int, String>()
                        slotTexts.forEachIndexed { idx, txt ->
                            val unit = FuzzyMatcher.matchShopUnit(txt, activeComp.coreUnits)
                            if (unit != null) {
                                matched[idx] = unit.nameZh
                            }
                        }
                        overlayController.updateShopHighlights(shopRect, matched)
                    } finally {
                        if (!frame.isRecycled) frame.recycle()
                    }
                }
                delay(650)
            }
        }
    }

    override fun onRequestAiAdvice() {
        val prefs = getSharedPreferences("tft_vlm_prefs", Context.MODE_PRIVATE)
        val config = VlmAdvisorClient.VlmConfig(
            baseUrl = prefs.getString("base_url", "").orEmpty(),
            apiKey = prefs.getString("api_key", "").orEmpty(),
            model = prefs.getString("model", "").orEmpty()
        )
        if (!config.isConfigured) {
            refreshOverlayUi("未配置 AI 接口，请返回主界面填写 API Key（本地功能不受影响）")
            return
        }

        stateTracker.setMode(AssistantMode.DEEP_ADVICE)
        serviceScope.launch {
            refreshOverlayUi("正在压缩截图并请求云端 AI 棋路...")
            val frame = withContext(Dispatchers.Default) { captureLatestFrame() }
            if (frame == null) {
                refreshOverlayUi("未获取到画面帧，请重试")
                return@launch
            }
            try {
                val result = vlmClient.requestDeepAdvice(
                    screenshot = frame,
                    state = stateTracker.snapshot(),
                    meta = metaRepo.currentMeta,
                    config = config
                )
                result.onSuccess { advice ->
                    overlayController.updateAiAdvice(
                        action = advice.nextMove.ifBlank { "稳血观察" },
                        item = advice.recommendedItem.ifBlank { "暂不合成" },
                        comp = advice.targetComp.ifBlank { "灵活摇摆" },
                        reason = advice.reason
                    )
                }.onFailure { err ->
                    refreshOverlayUi("AI 请求失败：${err.localizedMessage ?: "网络超时"}")
                }
            } finally {
                if (!frame.isRecycled) frame.recycle()
            }
        }
    }

    override fun onCycleStreak() {
        val next = stateTracker.cycleStreak()
        refreshOverlayUi("已切换状态：${next.labelZh}")
    }

    override fun onCycleLockedComp() {
        val comps = metaRepo.currentMeta.comps
        if (comps.isEmpty()) return
        val currentId = stateTracker.snapshot().lockedCompId
        val nextId = if (currentId == null) {
            comps.first().id
        } else {
            val idx = comps.indexOfFirst { it.id == currentId }
            if (idx < 0 || idx == comps.lastIndex) null else comps[idx + 1].id
        }
        stateTracker.setLockedComp(nextId)
        val label = comps.find { it.id == nextId }?.nameZh?.substringBefore(" ") ?: "未锁阵(自动推荐)"
        refreshOverlayUi("目标阵容：$label")
    }

    override fun onAddComponent(componentId: String) {
        stateTracker.addComponent(componentId)
        val compName = metaRepo.currentMeta.components.find { it.id == componentId }?.shortZh ?: componentId
        refreshOverlayUi("已录入散件：$compName")
    }

    override fun onMarkItemCrafted(itemId: String, components: List<String>) {
        stateTracker.markItemCrafted(itemId, components)
        val itemName = metaRepo.currentMeta.completedItems.find { it.id == itemId }?.nameZh ?: itemId
        refreshOverlayUi("已记录穿戴：$itemName（后续不再重复推荐）")
    }

    override fun onResetMatch() {
        rolldownJob?.cancel()
        overlayController.clearShopHighlights()
        lastAugmentResults = null
        stateTracker.resetNewMatch()
        refreshOverlayUi("已重置为新对局（2-1）")
    }

    override fun onStopAssistant() {
        stopSelf()
    }

    private fun refreshOverlayUi(statusMessage: String) {
        val snap = stateTracker.snapshot()
        val engine = RuleDecisionEngine(metaRepo.currentMeta)
        val lockedComp = metaRepo.currentMeta.comps.find { it.id == snap.lockedCompId }
        val tempo = engine.predictNextMove(snap)
        val items = engine.recommendItems(snap)
        val comps = engine.recommendComps(snap)
        overlayController.updateStateDisplay(
            snapshot = snap,
            lockedComp = lockedComp,
            tempo = tempo,
            items = items,
            comps = comps,
            augments = lastAugmentResults,
            statusMessage = statusMessage
        )
    }

    private fun releaseProjection() {
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { mediaProjection?.stop() }
        virtualDisplay = null
        imageReader = null
        mediaProjection = null
    }

    override fun onDestroy() {
        isRunning = false
        rolldownJob?.cancel()
        serviceScope.cancel()
        overlayController.hide()
        ocrEngine.close()
        releaseProjection()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_tft)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }
}
