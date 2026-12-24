package com.tfthelper.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.tfthelper.capture.RoiConfigManager
import com.tfthelper.data.models.NormalizedRect

/**
 * Interactive full-screen landscape ROI calibration tool.
 * Users can load a tablet game screenshot from gallery, drag any of the 4 colored
 * boxes (Top Bar / Augments / Shop / Items) to match their exact tablet layout,
 * and save normalized 0..1 coordinates with zero code changes.
 */
class CalibrationActivity : AppCompatActivity() {

    private lateinit var roiManager: RoiConfigManager
    private lateinit var canvasView: RoiCalibrationView

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.openInputStream(uri)?.use { stream ->
                    val bmp = BitmapFactory.decodeStream(stream)
                    if (bmp != null) {
                        canvasView.setBackgroundBitmap(bmp)
                    }
                }
            }.onFailure {
                Toast.makeText(this, "加载截图失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        roiManager = RoiConfigManager(this)

        val root = FrameLayout(this).apply {
            setBackgroundColor(0xFF0F141E.toInt())
        }

        canvasView = RoiCalibrationView(this, roiManager)
        root.addView(
            canvasView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 14, 24, 14)
            setBackgroundColor(0xCC0F141E.toInt())
        }
        val hint = TextView(this).apply {
            text = "拖动色框中心移动位置，拖动右下角白点缩放大小"
            setTextColor(Color.WHITE)
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnPick = makeBtn("导入游戏截图", 0xFF1E3A8A.toInt()) { pickImageLauncher.launch("image/*") }
        val btnReset = makeBtn("恢复默认", 0xFF475569.toInt()) {
            roiManager.resetAll()
            canvasView.reloadFromPrefs()
            Toast.makeText(this, "已恢复平板默认识别框", Toast.LENGTH_SHORT).show()
        }
        val btnSave = makeBtn("保存并返回", 0xFF0F766E.toInt()) {
            canvasView.saveAll()
            Toast.makeText(this, "识别框坐标已保存", Toast.LENGTH_SHORT).show()
            finish()
        }

        toolbar.addView(hint)
        toolbar.addView(btnPick)
        toolbar.addView(btnReset)
        toolbar.addView(btnSave)

        root.addView(
            toolbar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        )

        setContentView(root)
    }

    private fun makeBtn(label: String, bg: Int, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(24, 14, 24, 14)
            setBackgroundColor(bg)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.marginStart = 14
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    private class RoiCalibrationView(
        context: Context,
        private val roiManager: RoiConfigManager
    ) : View(context) {

        private val rects = linkedMapOf<RoiConfigManager.Region, NormalizedRect>()
        private var bgBitmap: Bitmap? = null
        private var activeRegion: RoiConfigManager.Region? = null
        private var isResizing = false
        private var lastX = 0f
        private var lastY = 0f

        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
        }

        init {
            reloadFromPrefs()
        }

        fun reloadFromPrefs() {
            rects.clear()
            for (r in RoiConfigManager.Region.entries) {
                rects[r] = roiManager.getRect(r)
            }
            invalidate()
        }

        fun setBackgroundBitmap(bmp: Bitmap) {
            bgBitmap?.recycle()
            bgBitmap = bmp
            invalidate()
        }

        fun saveAll() {
            for ((region, rect) in rects) {
                roiManager.saveRect(region, rect)
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            bgBitmap?.let { bmp ->
                canvas.drawBitmap(bmp, null, RectF(0f, 0f, width.toFloat(), height.toFloat()), null)
            }

            for ((region, nr) in rects) {
                val rf = RectF(
                    nr.left * width,
                    nr.top * height,
                    nr.right * width,
                    nr.bottom * height
                )
                strokePaint.color = region.colorHex
                fillPaint.color = (region.colorHex and 0x00FFFFFF) or 0x33000000
                canvas.drawRect(rf, fillPaint)
                canvas.drawRect(rf, strokePaint)
                canvas.drawText(region.labelZh, rf.left + 12f, rf.top + 38f, textPaint)
                canvas.drawCircle(rf.right, rf.bottom, 18f, handlePaint)
            }
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (width <= 0 || height <= 0) return false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                    activeRegion = null
                    isResizing = false

                    for ((region, nr) in rects) {
                        val rightPx = nr.right * width
                        val bottomPx = nr.bottom * height
                        if (kotlin.math.hypot((event.x - rightPx).toDouble(), (event.y - bottomPx).toDouble()) < 48.0) {
                            activeRegion = region
                            isResizing = true
                            return true
                        }
                    }
                    for ((region, nr) in rects) {
                        if (event.x in (nr.left * width)..(nr.right * width) &&
                            event.y in (nr.top * height)..(nr.bottom * height)
                        ) {
                            activeRegion = region
                            isResizing = false
                            return true
                        }
                    }
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    val region = activeRegion ?: return false
                    val cur = rects[region] ?: return false
                    val dx = (event.x - lastX) / width
                    val dy = (event.y - lastY) / height
                    lastX = event.x
                    lastY = event.y

                    val updated = if (isResizing) {
                        NormalizedRect(cur.left, cur.top, cur.right + dx, cur.bottom + dy).clamped()
                    } else {
                        val w = cur.right - cur.left
                        val h = cur.bottom - cur.top
                        val nl = (cur.left + dx).coerceIn(0f, 1f - w)
                        val nt = (cur.top + dy).coerceIn(0f, 1f - h)
                        NormalizedRect(nl, nt, nl + w, nt + h).clamped()
                    }
                    rects[region] = updated
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    activeRegion = null
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
