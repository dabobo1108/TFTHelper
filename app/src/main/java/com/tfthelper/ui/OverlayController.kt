package com.tfthelper.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.tfthelper.capture.RoiConfigManager
import com.tfthelper.data.models.AssistantMode
import com.tfthelper.data.models.CompInfo
import com.tfthelper.data.models.ItemComponent
import com.tfthelper.data.models.NormalizedRect
import com.tfthelper.engine.MatchStateTracker
import com.tfthelper.engine.RuleDecisionEngine
import kotlin.math.abs

/**
 * Manages two lightweight overlay windows on the Android tablet:
 * 1. Draggable tactical floating pill & expandable compact advice panel
 * 2. Non-touchable transparent Shop Rolldown Highlight layer (draws glowing green boxes on core units)
 */
class OverlayController(
    private val context: Context,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onAnalyzeAugments()
        fun onQuickAnalyzeAll()
        fun onToggleRolldown(enabled: Boolean)
        fun onRequestAiAdvice()
        fun onCycleStreak()
        fun onCycleLockedComp()
        fun onAddComponent(componentId: String)
        fun onMarkItemCrafted(itemId: String, components: List<String>)
        fun onResetMatch()
        fun onStopAssistant()
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootView: View? = null
    private var rootParams: WindowManager.LayoutParams? = null
    private var pillContainer: LinearLayout? = null
    private var panelContainer: LinearLayout? = null
    private var shopHighlightView: ShopHighlightOverlayView? = null

    private var isExpanded = false
    private var isRolldownActive = false

    // UI references inside panel
    private var tvHudSummary: TextView? = null
    private var tvActionBadge: TextView? = null
    private var tvActionDetail: TextView? = null
    private var tvItemsBlock: TextView? = null
    private var tvCompsBlock: TextView? = null
    private var tvAugmentsBlock: TextView? = null
    private var tvStatusFooter: TextView? = null
    private var btnStreak: TextView? = null
    private var btnLockComp: TextView? = null
    private var btnRolldown: TextView? = null
    private var craftQuickContainer: LinearLayout? = null

    @SuppressLint("ClickableViewAccessibility")
    fun show(components: List<ItemComponent>) {
        if (rootView != null) return

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 1. Collapsed floating pill
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundedDrawable(0xEE1A2232.toInt(), 0xFFE2B75B.toInt(), dp(20).toFloat(), dp(2))
        }
        val pillLabel = TextView(context).apply {
            text = "❖ 云顶助手"
            setTextColor(0xFFE2B75B.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, Typeface.BOLD)
        }
        pill.addView(pillLabel)
        pillContainer = pill

        // 2. Expanded tactical panel (compact width tailored for Android tablet side edge)
        val panel = buildTacticalPanel(components)
        panel.visibility = View.GONE
        panelContainer = panel

        container.addView(pill)
        container.addView(panel)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(16)
            y = dp(96)
        }

        // Smooth drag + click detection on pill
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        pill.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (touchX - event.rawX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) moved = true
                    params.x = (initX + dx).coerceAtLeast(0)
                    params.y = (initY + dy).coerceAtLeast(0)
                    runCatching { windowManager.updateViewLayout(container, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        setExpanded(!isExpanded)
                    }
                    true
                }
                else -> false
            }
        }

        rootView = container
        rootParams = params
        windowManager.addView(container, params)

        // Add non-touchable full-screen shop highlight overlay
        val highlight = ShopHighlightOverlayView(context)
        val hlParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        shopHighlightView = highlight
        windowManager.addView(highlight, hlParams)
    }

    private fun buildTacticalPanel(components: List<ItemComponent>): LinearLayout {
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedDrawable(0xF00F141E.toInt(), 0xFF334155.toInt(), dp(14).toFloat(), dp(1))
            layoutParams = LinearLayout.LayoutParams(dp(330), LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        // Header row
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = "云顶棋路助手"
            setTextColor(0xFFE2B75B.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnReset = makeChip("新对局", 0xFF334155.toInt(), 0xFFCBD5E1.toInt()) { callbacks.onResetMatch() }
        val btnHide = makeChip("收起", 0xFF334155.toInt(), 0xFFF8FAFC.toInt()) { setExpanded(false) }
        val btnClose = makeChip("退出", 0xFF7F1D1D.toInt(), 0xFFFCA5A5.toInt()) { callbacks.onStopAssistant() }
        header.addView(title)
        header.addView(btnReset)
        header.addView(spacerH(4))
        header.addView(btnHide)
        header.addView(spacerH(4))
        header.addView(btnClose)
        panel.addView(header)

        // Primary Action Buttons
        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(6))
        }
        val btnAug = makeActionBtn("海克斯", 0xFF1E3A8A.toInt()) { callbacks.onAnalyzeAugments() }
        val btnAll = makeActionBtn("一键分析", 0xFF0F766E.toInt()) { callbacks.onQuickAnalyzeAll() }
        val btnRoll = makeActionBtn("盯牌:关", 0xFF334155.toInt()) {
            isRolldownActive = !isRolldownActive
            callbacks.onToggleRolldown(isRolldownActive)
        }
        btnRolldown = btnRoll
        val btnAi = makeActionBtn("AI棋路", 0xFF7C2D12.toInt()) { callbacks.onRequestAiAdvice() }
        actionsRow.addView(btnAug)
        actionsRow.addView(spacerH(4))
        actionsRow.addView(btnAll)
        actionsRow.addView(spacerH(4))
        actionsRow.addView(btnRoll)
        actionsRow.addView(spacerH(4))
        actionsRow.addView(btnAi)
        panel.addView(actionsRow)

        // Manual State Controls (Streak + Lock Comp)
        val stateRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        val hudText = TextView(context).apply {
            text = "2-1 | 100血 | 10金 | 4级"
            setTextColor(0xFF94A3B8.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvHudSummary = hudText
        val streakChip = makeChip("交替", 0xFF1E293B.toInt(), 0xFF2DD4BF.toInt()) { callbacks.onCycleStreak() }
        btnStreak = streakChip
        val lockChip = makeChip("未锁阵", 0xFF1E293B.toInt(), 0xFFE2B75B.toInt()) { callbacks.onCycleLockedComp() }
        lockChip.maxLines = 1
        lockChip.ellipsize = TextUtils.TruncateAt.END
        btnLockComp = lockChip
        stateRow.addView(hudText)
        stateRow.addView(streakChip)
        stateRow.addView(spacerH(4))
        stateRow.addView(lockChip)
        panel.addView(stateRow)

        // Quick Component Entry Row
        val compScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, 0, 0, dp(6))
        }
        val compRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for (c in components) {
            val chip = makeChip("+${c.shortZh}", 0xFF1E293B.toInt(), 0xFFE2E8F0.toInt()) {
                callbacks.onAddComponent(c.id)
            }
            compRow.addView(chip)
            compRow.addView(spacerH(4))
        }
        compScroll.addView(compRow)
        panel.addView(compScroll)

        // Big Next-Move Action Banner
        val banner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedDrawable(0xFF1A2232.toInt(), 0xFF2DD4BF.toInt(), dp(10).toFloat(), dp(1))
        }
        val actionBadge = TextView(context).apply {
            text = "稳血攒经济"
            setTextColor(0xFF2DD4BF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(typeface, Typeface.BOLD)
        }
        val actionDetail = TextView(context).apply {
            text = "点击「一键分析」或点上方散件，立即生成出装与棋路建议"
            setTextColor(0xFFE2E8F0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        tvActionBadge = actionBadge
        tvActionDetail = actionDetail
        banner.addView(actionBadge)
        banner.addView(actionDetail)
        panel.addView(banner)

        // Scrollable Advice Details
        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(220))
            setPadding(0, dp(6), 0, dp(4))
        }
        val detailsCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        val craftRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(4))
        }
        craftQuickContainer = craftRow
        detailsCol.addView(craftRow)

        tvItemsBlock = makeSectionText("装备建议：点击上方散件按钮，立即推荐不卡手成装")
        tvCompsBlock = makeSectionText("阵容方向：点击「一键分析」识别商店并推荐转型方向")
        tvAugmentsBlock = makeSectionText("海克斯评分：在 2-1/3-2/4-2 弹窗时点「海克斯」秒查均名")
        detailsCol.addView(tvItemsBlock)
        detailsCol.addView(tvCompsBlock)
        detailsCol.addView(tvAugmentsBlock)
        scroll.addView(detailsCol)
        panel.addView(scroll)

        val footer = TextView(context).apply {
            text = "就绪 · 纯视觉只读模式"
            setTextColor(0xFF64748B.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        }
        tvStatusFooter = footer
        panel.addView(footer)

        return panel
    }

    fun setExpanded(expanded: Boolean) {
        isExpanded = expanded
        pillContainer?.visibility = if (expanded) View.GONE else View.VISIBLE
        panelContainer?.visibility = if (expanded) View.VISIBLE else View.GONE
        rootView?.let { v ->
            rootParams?.let { p -> runCatching { windowManager.updateViewLayout(v, p) } }
        }
    }

    fun updateStateDisplay(
        snapshot: MatchStateTracker.Snapshot,
        lockedComp: CompInfo?,
        tempo: RuleDecisionEngine.TempoAdvice,
        items: List<RuleDecisionEngine.ItemRecommendation>,
        comps: List<RuleDecisionEngine.CompRecommendation>,
        augments: List<RuleDecisionEngine.AugmentRecommendation>?,
        statusMessage: String
    ) {
        tvHudSummary?.text = "${snapshot.stage} | ${snapshot.hp}血 | ${snapshot.gold}金 | ${snapshot.level}级"
        btnStreak?.text = snapshot.streak.labelZh
        btnLockComp?.text = lockedComp?.nameZh?.substringBefore(" ") ?: "未锁阵"

        val rolldownOn = snapshot.mode == AssistantMode.ROLLDOWN
        isRolldownActive = rolldownOn
        btnRolldown?.text = if (rolldownOn) "盯牌:开" else "盯牌:关"
        btnRolldown?.background = roundedDrawable(
            if (rolldownOn) 0xFF15803D.toInt() else 0xFF334155.toInt(),
            0x00000000,
            dp(8).toFloat(),
            0
        )

        val accentColor = when (tempo.urgencyColor) {
            "RED" -> 0xFFEF4444.toInt()
            "AMBER" -> 0xFFF59E0B.toInt()
            else -> 0xFF2DD4BF.toInt()
        }
        tvActionBadge?.text = "▶ ${tempo.actionBadge}"
        tvActionBadge?.setTextColor(accentColor)
        tvActionDetail?.text = tempo.detail

        // Quick craft buttons (mark item equipped with 1 tap)
        craftQuickContainer?.removeAllViews()
        if (items.isNotEmpty()) {
            for (rec in items.take(2)) {
                val btn = makeChip("已合:${rec.item.nameZh}", 0xFF1E3A8A.toInt(), 0xFFBFDBFE.toInt()) {
                    callbacks.onMarkItemCrafted(rec.item.id, rec.item.components)
                }
                craftQuickContainer?.addView(btn)
                craftQuickContainer?.addView(spacerH(4))
            }
        }

        val compSummary = if (snapshot.ownedComponents.isEmpty()) {
            "散件：未录入（点上方 +大剑/+攻速 等录入）"
        } else {
            val recLines = if (items.isEmpty()) {
                "散件不足2件，暂不合成"
            } else {
                items.joinToString("\n") { "• ${it.item.nameZh}（${it.reason}）" }
            }
            "推荐合成（已穿戴${snapshot.equippedItems.size}件）：\n$recLines"
        }
        tvItemsBlock?.text = compSummary

        tvCompsBlock?.text = if (comps.isEmpty()) {
            "阵容方向：暂无匹配"
        } else {
            "推荐阵容：\n" + comps.joinToString("\n") { c ->
                "• ${c.comp.nameZh.substringBefore(" ")} [${c.comp.tier}|契合${c.fitPercent}%] 缺:${c.missingUnits.take(3).joinToString("/")}"
            }
        }

        if (augments != null) {
            tvAugmentsBlock?.text = if (augments.isEmpty()) {
                "海克斯识别：未检测到弹窗文字，请确认海克斯框校准位置"
            } else {
                "海克斯评分（${snapshot.stage}）：\n" + augments.joinToString("\n") { a ->
                    "• 槽位${a.slotIndex + 1} ${a.augment.nameZh} [${a.verdict}|均名${String.format("%.2f", a.stageAvp)}]"
                }
            }
        }

        tvStatusFooter?.text = statusMessage
    }

    fun updateAiAdvice(action: String, item: String, comp: String, reason: String) {
        tvActionBadge?.text = "✦ AI棋路：$action"
        tvActionBadge?.setTextColor(0xFFE2B75B.toInt())
        tvActionDetail?.text = "装备：$item | 阵容：$comp\n理由：$reason"
        tvStatusFooter?.text = "AI 深度分析完成"
    }

    fun updateShopHighlights(shopRect: NormalizedRect, matchedSlotIndices: Map<Int, String>) {
        shopHighlightView?.updateHighlights(shopRect, matchedSlotIndices)
    }

    fun clearShopHighlights() {
        shopHighlightView?.clear()
    }

    fun hide() {
        rootView?.let { runCatching { windowManager.removeView(it) } }
        shopHighlightView?.let { runCatching { windowManager.removeView(it) } }
        rootView = null
        shopHighlightView = null
    }

    private fun makeActionBtn(label: String, bgColor: Int, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(6), dp(7), dp(6), dp(7))
            background = roundedDrawable(bgColor, 0x00000000, dp(8).toFloat(), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onClick() }
        }
    }

    private fun makeChip(label: String, bgColor: Int, textColor: Int, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(7), dp(4), dp(7), dp(4))
            background = roundedDrawable(bgColor, 0xFF334155.toInt(), dp(6).toFloat(), dp(1))
            setOnClickListener { onClick() }
        }
    }

    private fun makeSectionText(initial: String): TextView {
        return TextView(context).apply {
            text = initial
            setTextColor(0xFFCBD5E1.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(4), 0, dp(4))
        }
    }

    private fun spacerH(dpVal: Int): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(dp(dpVal), 1)
    }

    private fun roundedDrawable(fill: Int, stroke: Int, radius: Float, strokeWidth: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radius
            if (strokeWidth > 0) setStroke(strokeWidth, stroke)
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    /**
     * Transparent, non-touchable full-screen view that paints bright green target boxes
     * directly above matching champion slots in the 5-card TFT shop during rolldowns.
     */
    private class ShopHighlightOverlayView(context: Context) : View(context) {
        private var shopRect: NormalizedRect? = null
        private var highlights: Map<Int, String> = emptyMap()

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF22C55E.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 8f
        }
        private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xDD15803D.toInt()
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 28f
            typeface = Typeface.DEFAULT_BOLD
        }

        fun updateHighlights(rect: NormalizedRect, matched: Map<Int, String>) {
            shopRect = rect
            highlights = matched
            invalidate()
        }

        fun clear() {
            highlights = emptyMap()
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val rect = shopRect ?: return
            if (highlights.isEmpty()) return

            val left = rect.left * width
            val top = rect.top * height
            val slotW = ((rect.right - rect.left) * width) / 5f
            val bottom = rect.bottom * height

            for ((slotIdx, unitName) in highlights) {
                if (slotIdx !in 0..4) continue
                val sl = left + slotIdx * slotW + 4f
                val sr = sl + slotW - 8f
                canvas.drawRoundRect(sl, top, sr, bottom, 14f, 14f, strokePaint)
                canvas.drawRoundRect(sl, (top - 38f).coerceAtLeast(4f), sr, top, 8f, 8f, badgeBgPaint)
                canvas.drawText("★ $unitName", sl + 10f, (top - 10f).coerceAtLeast(30f), textPaint)
            }
        }
    }
}
