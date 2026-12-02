package com.manlu.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.min

/**
 * Before / After 对比视图：一条可左右拖动的竖分割线，左侧原图、右侧增强图。
 *
 * 双指缩放 / 单指平移（放大后）用于看 CNN 细节。分割线固定在屏幕位置上，
 * 不随图像缩放/平移移动——放大后左右两半对着的始终是同一块画面内容，
 * 这正是拿来看细节的方式。拖动时实时重绘。
 */
class CompareView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var original: Bitmap? = null
        set(value) { field = value; invalidate() }

    var enhanced: Bitmap? = null
        set(value) { field = value; invalidate() }

    /** 0..1，屏幕归一化坐标：分割线固定在屏幕上，不随缩放/平移移动 */
    var split = 0.5f
        private set

    /** 单击图片（未拖动分割线）时回调，用于收起 / 展开选项面板 */
    var onTap: (() -> Unit)? = null

    private val touchSlop by lazy { ViewConfiguration.get(context).scaledTouchSlop.toFloat() }
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false
    /** 松开一支手指时把平移锚点换到剩下的手指，避免画面突然位移 */
    private var activePointerId = -1

    /** 一次手势只做一件事：拖分割线就绝不改平移，平移就绝不动分割线 */
    private val MODE_NONE = 0
    private val MODE_LINE = 1
    private val MODE_PAN = 2
    private var dragMode = MODE_NONE

    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        // 固定按 dp 画线宽，与图片缩放完全无关
        strokeWidth = 2.5f * resources.displayMetrics.density
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFFFFF")
        style = Paint.Style.FILL
    }
    private val handleInner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ThemeColors.color(context)
        style = Paint.Style.FILL
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * resources.displayMetrics.scaledDensity
        style = Paint.Style.FILL
        setShadowLayer(4f, 0f, 1f, Color.parseColor("#AA000000"))
    }
    private val labelBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#99000000")
        style = Paint.Style.FILL
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            val old = zoom
            zoom = (zoom * d.scaleFactor).coerceIn(1f, 6f)
            val k = zoom / old
            val fx = d.focusX - width / 2f
            val fy = d.focusY - height / 2f
            // 让手指焦点下的内容在缩放前后保持不动
            panX = fx - (fx - panX) * k
            panY = fy - (fy - panY) * k
            clampPan()
            invalidate()
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            parent?.requestDisallowInterceptTouchEvent(false)
            if (zoom <= 1.01f) resetZoom()
        }
    })

    private val gesture = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        // 单击立即生效；双击检测关掉（缩放只由双指负责），
        // 快速连点收起/展开面板不会被吞一次或误触缩放
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (!dragging) {
                performClick()
                onTap?.invoke()
            }
            return true
        }
    })

    init {
        isClickable = true
        gesture.setOnDoubleTapListener(null)
    }

    fun setSplit(v: Float) {
        split = v.coerceIn(0.06f, 0.94f)
        invalidate()
    }

    /** 屏幕坐标 → 归一化分割线位置（分割线固定在屏幕上，直接按屏幕比例换算） */
    private fun setSplitFromScreen(screenX: Float) {
        split = (screenX / width.coerceAtLeast(1)).coerceIn(0.02f, 0.98f)
        invalidate()
    }

    fun resetZoom() {
        zoom = 1f
        panX = 0f
        panY = 0f
        invalidate()
    }

    private fun baseRect(o: Bitmap): RectF {
        val pad = 8f * resources.displayMetrics.density
        val scale = min(
            (width - pad * 2) / o.width.toFloat(),
            (height - pad * 2) / o.height.toFloat(),
        ).coerceAtLeast(0.01f)
        val dw = o.width * scale
        val dh = o.height * scale
        return RectF((width - dw) / 2f, (height - dh) / 2f, (width + dw) / 2f, (height + dh) / 2f)
    }

    private fun transformed(r: RectF): RectF {
        val cx = width / 2f
        val cy = height / 2f
        return RectF(
            (r.left - cx) * zoom + cx + panX,
            (r.top - cy) * zoom + cy + panY,
            (r.right - cx) * zoom + cx + panX,
            (r.bottom - cy) * zoom + cy + panY,
        )
    }

    private fun clampPan() {
        if (zoom <= 1.01f) {
            panX = 0f
            panY = 0f
            return
        }
        val o = original ?: return
        val b = baseRect(o)
        val dw = (b.right - b.left) * zoom
        val dh = (b.bottom - b.top) * zoom
        val maxX = ((dw - width) / 2f).coerceAtLeast(0f) + width * 0.12f
        val maxY = ((dh - height) / 2f).coerceAtLeast(0f) + height * 0.12f
        panX = panX.coerceIn(-maxX, maxX)
        panY = panY.coerceIn(-maxY, maxY)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.parseColor("#141417"))
        val o = original ?: return
        val e = enhanced ?: o
        val dst = transformed(baseRect(o))
        // 分割线完全独立于图片：位置固定在屏幕 x，线长/线宽/手柄半径恒定，
        // 放大或平移图片时它既不放大也不移动，左右两半始终对同一块内容
        val x = width * split

        canvas.save()
        canvas.clipRect(0f, 0f, x, height.toFloat())
        canvas.drawBitmap(o, null, dst, bitmapPaint)
        canvas.restore()

        canvas.save()
        canvas.clipRect(x, 0f, width.toFloat(), height.toFloat())
        canvas.drawBitmap(e, null, dst, bitmapPaint)
        canvas.restore()

        // 未放大时贴合图片上下沿更好看；一旦放大就固定画满屏幕，长度不再随图片变化
        val lineTop = if (zoom > 1.01f) 0f else dst.top
        val lineBottom = if (zoom > 1.01f) height.toFloat() else dst.bottom
        canvas.drawLine(x, lineTop, x, lineBottom, linePaint)
        // 手柄固定在屏幕垂直中心，不取图片中心（放大后图片中心会跑出屏幕）
        val cy = height / 2f
        val r = 19f * resources.displayMetrics.density
        canvas.drawCircle(x, cy, r, handlePaint)
        canvas.drawCircle(x, cy, r * 0.72f, handleInner)
        labelPaint.textAlign = Paint.Align.CENTER
        canvas.drawText("⇆", x, cy + labelPaint.textSize * 0.36f, labelPaint)

        // 两侧标签也固定在屏幕角落，放大后不会跟着图片跑出视野
        val lx = 18f * resources.displayMetrics.density
        val rx = width - 18f * resources.displayMetrics.density
        val ly = 18f * resources.displayMetrics.density
        val tw = labelPaint.measureText("原图")
        val th = labelPaint.textSize
        labelPaint.textAlign = Paint.Align.LEFT
        canvas.drawRoundRect(lx - 8f, ly - th, lx + tw + 8f, ly + 8f, 8f, 8f, labelBg)
        canvas.drawText("原图", lx, ly, labelPaint)
        labelPaint.textAlign = Paint.Align.RIGHT
        val ew = labelPaint.measureText("增强")
        canvas.drawRoundRect(rx - ew - 8f, ly - th, rx + 8f, ly + 8f, 8f, 8f, labelBg)
        canvas.drawText("增强", rx, ly, labelPaint)
    }

    /** 触点是否落在分割线手柄附近（略大于手柄半径，留出手误差） */
    private fun nearSplitLine(screenX: Float): Boolean =
        abs(screenX - width * split) < 28f * resources.displayMetrics.density

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gesture.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                activePointerId = event.getPointerId(0)
                lastX = event.x
                lastY = event.y
                dragging = false
                // 按下时就锁定本次手势：贴着分割线 = 只拖线；其余位置 = 只平移图片
                dragMode = when {
                    zoom <= 1.01f -> MODE_LINE
                    nearSplitLine(event.x) -> MODE_LINE
                    else -> MODE_PAN
                }
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // 第二根手指落下是捏合，取消单指手势的判定
                dragMode = MODE_NONE
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                // 剩余手指重新作为平移锚点，防止松手瞬间画面跳变
                val remainIdx = if (event.actionIndex == 0) 1 else 0
                activePointerId = event.getPointerId(remainIdx)
                lastX = event.getX(remainIdx)
                lastY = event.getY(remainIdx)
                // 按剩余手指的位置重新判定，继续单指拖动仍有响应
                dragMode = when {
                    zoom <= 1.01f -> MODE_LINE
                    nearSplitLine(lastX) -> MODE_LINE
                    else -> MODE_PAN
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scaleDetector.isInProgress && event.pointerCount == 1 && dragMode != MODE_NONE) {
                    val idx = event.findPointerIndex(activePointerId)
                    val px = if (idx >= 0) event.getX(idx) else event.x
                    val py = if (idx >= 0) event.getY(idx) else event.y
                    if (!dragging &&
                        (abs(px - downX) > touchSlop || abs(py - downY) > touchSlop)
                    ) dragging = true
                    if (dragging) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        when (dragMode) {
                            MODE_LINE -> setSplitFromScreen(px)  // 绝不改 panX / panY
                            MODE_PAN -> {
                                panX += px - lastX
                                panY += py - lastY
                                clampPan()
                                invalidate()
                            }
                        }
                    }
                    lastX = px
                    lastY = py
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activePointerId = -1
                dragMode = MODE_NONE
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
