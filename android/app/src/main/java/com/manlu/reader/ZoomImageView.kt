package com.manlu.reader

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.VelocityTracker
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 一帧内两页的完整位姿。p=0 旧页完全显示、p=1 目标页完全显示。
 * 由 ReaderActivity.poseFor() 计算，ZoomImageView 只负责照着画。
 */
data class PagePose(
    val pageX: Float = 0f,
    val pageAlpha: Float = 1f,
    val pageRotY: Float = 0f,
    val pageScale: Float = 1f,
    val pagePivotX: Float = 0f,
    val pagePivotY: Float = 0f,
    val underX: Float = 0f,
    val underAlpha: Float = 1f,
    val underScale: Float = 1f,
    /** 仿真翻页进度；-1 表示普通两层绘制，0..1 走纸页翻转渲染 */
    val flipProgress: Float = -1f,
    val flipDirection: Int = 1,
    /** 卷页起点在屏幕高度上的比例：0=顶部、1=底部，不同起点得到不同的折痕倾角 */
    val flipAnchorY: Float = 0.5f,
    /** 双页模式：翻页动画只翻一半页。0=整页翻（单页），1=翻右半页，-1=翻左半页 */
    val flipSpread: Int = 0,
    /** 双页模式：翻过来的背面显示可读的下一页；单页则显示下一页的镜像 */
    val flipDouble: Boolean = false,
) {
    companion object {
        fun idle(w: Float, h: Float) = PagePose(pagePivotX = w / 2f, pagePivotY = h / 2f)

        fun lerp(a: PagePose, b: PagePose, t: Float) = PagePose(
            pageX = a.pageX + (b.pageX - a.pageX) * t,
            pageAlpha = a.pageAlpha + (b.pageAlpha - a.pageAlpha) * t,
            pageRotY = a.pageRotY + (b.pageRotY - a.pageRotY) * t,
            pageScale = a.pageScale + (b.pageScale - a.pageScale) * t,
            pagePivotX = a.pagePivotX + (b.pagePivotX - a.pagePivotX) * t,
            pagePivotY = a.pagePivotY + (b.pagePivotY - a.pagePivotY) * t,
            underX = a.underX + (b.underX - a.underX) * t,
            underAlpha = a.underAlpha + (b.underAlpha - a.underAlpha) * t,
            underScale = a.underScale + (b.underScale - a.underScale) * t,
            flipProgress = if (a.flipProgress >= 0f && b.flipProgress >= 0f)
                a.flipProgress + (b.flipProgress - a.flipProgress) * t else b.flipProgress,
            flipDirection = b.flipDirection,
            flipAnchorY = a.flipAnchorY + (b.flipAnchorY - a.flipAnchorY) * t,
            flipSpread = b.flipSpread,
            flipDouble = b.flipDouble,
        )
    }
}

/**
 * 漫画页控件：单个 View、一次 onDraw 画完两页（Canvas 自绘）。
 *
 * 【为什么合并成一个 View】
 * 旧版用两个独立 ImageView + ViewPropertyAnimator：两层的 display list 重记录、
 * invalidate、属性矩阵更新走的是三条不同路径，无法保证同一帧同步；内容替换与
 * 属性动画更是各自触发重绘。于是覆盖 / 滑动 / 无动画三档出现「旧页与新页交替」，
 * 而 fade / flip 因全程叠层反而看不出来。开不开画质增强一样闪也印证了这一点：
 * 与内容替换无关，纯粹是两层渲染不同步。
 *
 * 现在：front / under 两张位图 + 一个 PagePose 都是本 View 的字段，ValueAnimator
 * 每帧只更新 pose 并 invalidate 一次，onDraw 里按 pose 原子地画出两层。
 * 每层先铺满与阅读背景一致的底色，层恒不透明，留边不会再透出另一页。
 *
 * 缩放手势、跟手翻页回调仍作用在本 View 上。
 */
class ZoomImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var onTapZone: ((zone: Int, anchorY: Float) -> Unit)? = null

    /**
     * 跟手翻页：phase 0=开始 / 1=移动 / 2=松手 / 3=取消 / 4=未达跟手阈值的快速短滑。
     * dx 为相对按下点的水平位移；velocityX 为松手时的水平速度（px/s），用于区分快滑与慢拖。
     */
    var onPageDrag: ((dx: Float, phase: Int, velocityX: Float, anchorY: Float) -> Unit)? = null

    /** 缩放模式，设置后会自动重新适配当前图片 */
    var fitMode: String = ScaleModes.default
        set(value) {
            field = value
            if (width > 0 && height > 0) resetMatrix() else scheduleMatrixReset()
        }

    /** 当前页 / 目标页位图 */
    private var pageBitmap: Bitmap? = null
    /** 底层旧页位图，仅在翻页动画期间非空 */
    private var underBitmap: Bitmap? = null
    /** 双页翻页时的固定页（翻页区之外的半页，翻页全程不动） */
    private var fixedBitmap: Bitmap? = null
    /** 翻起纸的背面：双页=可读下一页，单页=下一页（镜像与否由 flipDouble 决定） */
    private var backBitmap: Bitmap? = null
    /** 双页翻页的起始整页拼图：动画首帧（q≈0）直接整屏画它，与静止态逐像素一致，消除起始跳变 */
    private var startBmp: Bitmap? = null
    /** 双页翻页的目标整页拼图：动画末帧（q≈1）直接整屏画它，与 finishAnim 贴回的结果逐像素一致，消除收尾跳变 */
    private var endBmp: Bitmap? = null
    private val pagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val bgPaint = Paint()
    private val shadePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** 每层先铺满的底色，保证层不透明 */
    var pageBackgroundColor: Int = Color.BLACK
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** 图片滤镜作用在自绘 paint 上 */
    fun setPageColorFilter(cf: ColorFilter?) {
        pagePaint.colorFilter = cf
        invalidate()
    }

    /** 唯一的位姿真值：改变即重绘，一次 onDraw 把两层画完 */
    var pose: PagePose = PagePose()
        set(value) {
            field = value
            invalidate()
        }

    private val drawMatrix = Matrix()
    private val underMatrix = Matrix()
    private val fixedMatrix = Matrix()
    private val backMatrix = Matrix()
    /** 翻页动画最后一帧（q≈1）收敛时，把背面/目标页临时适配到落地位的一次性矩阵 */
    private val endMatrix = Matrix()
    private val matrixValues = FloatArray(9)
    private var baseScale = 1f
    /** 双页翻页的翻页区：0=整页（单页/静止），1=翻右半页，-1=翻左半页 */
    private var spreadMode = 0
    /** 只有 View 尚未布局时才允许延后一帧重算，并合并重复请求 */
    private var resetPending = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val density = resources.displayMetrics.density

    private val camera3d = Camera()
    private val matrix3d = Matrix()

    // ---------- 卷页网格（drawBitmapMesh 丝滑渲染） ----------
    /**
     * 【为什么用 drawBitmapMesh】
     * 旧版把内容区横切 22 条带、每条带独立 clip+drawBitmap：条带边界是硬切，
     * 折线与自由边全部呈阶梯状（锯齿）。改为网格变形后：
     * - 纸面压缩是双线性插值的一次性纹理变形，不再有条带接缝；
     * - 折线 / 自由边 / 落地边全部用平滑多段线路径裁剪，曲率连续无阶梯；
     * - 每个网格行仍是 x' = F + (x−F)·cosθ 的仿射映射（列方向只需少量网格），
     *   起手点倾角模型与旧版完全一致。
     */
    /** 列方向控制 mesh 压缩 aliasing；行方向决定折线/自由边/阴影的平滑度（性能不敏感，采样拉满） */
    private val flipCols = 16
    private val flipRows = 256
    private val flipVertsFront = FloatArray(2 * (flipCols + 1) * (flipRows + 1))
    private val flipVertsBack = FloatArray(2 * (flipCols + 1) * (flipRows + 1))
    private val flipRect = RectF()
    private val flipPathA = Path()
    private val flipPathB = Path()
    private val flipPathC = Path()
    private val fpY = FloatArray(flipRows + 1)
    private val fpC = FloatArray(flipRows + 1)
    private val fpS = FloatArray(flipRows + 1)
    private val fpF = FloatArray(flipRows + 1)
    /** 纸的自由边屏幕位置：正面行是掀起边 e，背面行是落地边 b（同一公式） */
    private val fpEdge = FloatArray(flipRows + 1)
    private val fpLift = FloatArray(flipRows + 1)

    /**
     * 构建一次卷页网格：每行 outX = F + c·(sx − F) 的仿射映射（c = cosθ）。
     *
     * 正、反面共用**完全相同的公式**：翻起纸是绕折线旋转的刚体，正面（θ<90°）
     * 与背面（θ>90°）的网格变换一致，区别只在「画哪张位图」与「哪个角度段可见」。
     * θ=180° 时 c=−1，映射退化为 x' = 2F − sx，翻起的纸自然平铺到折线的书脊一侧
     * （双页翻右半 → 左半屏），这是背面可读下一页唯一正确的落地方式。
     * 旧的背面公式（a=−c、off 带 lift）把背面翻到屏幕外，正是「点击翻页错乱」的根因。
     */
    private fun buildFlipMesh(verts: FloatArray, bmp: Bitmap, m: Matrix) {
        m.getValues(matrixValues)
        val sc = matrixValues[Matrix.MSCALE_X]
        val scy = matrixValues[Matrix.MSCALE_Y]
        val tx = matrixValues[Matrix.MTRANS_X]
        val ty = matrixValues[Matrix.MTRANS_Y]
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        val rows = flipRows
        val cols = flipCols
        for (j in 0..rows) {
            val c = fpC[j]
            val F = fpF[j]
            val sy = scy * (bh * j / rows) + ty
            val a = c
            val off = F * (1f - c)
            var vi = 2 * (j * (cols + 1))
            for (i in 0..cols) {
                val sx = sc * (bw * i / cols) + tx
                verts[vi] = a * sx + off
                verts[vi + 1] = sy
                vi += 2
            }
        }
    }

    /**
     * 沿折线 / 自由边 / 落地边的整条连续阴影带 —— 矢量级无锯齿。
     *
     * 阴影必须是一条「抗锯齿 Path 单次填充」，绝不能逐行画矩形：矩形堆叠的
     * 外边界无论采样多密都是阶梯。这里把内边界曲线（折线/自由边）与外边界
     * 曲线（内边界偏移 width）围成一条闭合 Path，clipPath 后单次 drawRect，
     * 纵向强度用 Y 向 alpha 渐变（强度随 sin(θ) 平滑变化）。折线/自由边本身
     * 都是连续函数，采样密度由 flipRows 决定（已拉满），Path 边缘由 GPU
     * 抗锯齿光栅化 —— 与矢量图一致，没有像素阶梯。
     */
    private fun edgeShadowBand(
        canvas: Canvas,
        xAt: FloatArray, yAt: FloatArray,
        fromJ: Int, toJ: Int,
        widthAt: (Int) -> Float,   // 该行阴影横向宽度（>0 向 +X 展开）
        alphaAt: (Int) -> Int,
        r: Int, g: Int, b: Int,
    ) {
        if (toJ <= fromJ) return
        val aTop = alphaAt(fromJ).coerceIn(0, 255)
        val aBottom = alphaAt(toJ).coerceIn(0, 255)
        if (aTop <= 1 && aBottom <= 1) return

        // 平滑闭合 Path：内边界曲线 → 外边界曲线 → 闭合
        val path = Path()
        path.moveTo(xAt[fromJ], yAt[fromJ])
        for (j in fromJ + 1..toJ) path.lineTo(xAt[j], yAt[j])
        for (j in toJ downTo fromJ) path.lineTo(xAt[j] + widthAt(j), yAt[j])
        path.close()

        // 包围盒（覆盖整条带的 x 范围）
        var lo = xAt[fromJ]
        var hi = xAt[fromJ]
        for (j in fromJ..toJ) {
            val o = xAt[j] + widthAt(j)
            if (o < lo) lo = o
            if (o > hi) hi = o
            if (xAt[j] < lo) lo = xAt[j]
            if (xAt[j] > hi) hi = xAt[j]
        }

        // Y 向 alpha 渐变：强度从 fromJ 平滑滑到 toJ
        shadePaint.shader = LinearGradient(
            0f, yAt[fromJ], 0f, yAt[toJ],
            Color.argb(aTop, r, g, b), Color.argb(aBottom, r, g, b),
            Shader.TileMode.CLAMP,
        )
        val save = canvas.save()
        canvas.clipPath(path)
        canvas.drawRect(lo, yAt[fromJ], hi, yAt[toJ], shadePaint)
        canvas.restoreToCount(save)
        shadePaint.shader = null
    }

    /**
     * 放大后单指平移的死区。手指按住不动时触摸屏仍会报 1~2px 的坐标噪声，
     * 旧实现把每个 MOVE 的增量 1:1 写进 Matrix，静止时画面就会持续颤动。
     */
    private val panDeadZone = 1.2f * density
    private var panPendX = 0f
    private var panPendY = 0f

    /** 跟手翻页启动阈值比系统 touchSlop 再放宽一点，斜向微动不该打断当前页面 */
    private val pageDragSlop = touchSlop * 1.3f

    private var downX = 0f
    private var downY = 0f
    private var downAnchorY = 0.5f
    private var lastX = 0f
    private var lastY = 0f
    private var dragDx = 0f
    private var draggingPage = false
    private var suppressTap = false

    /** 快速短滑：速度达到阈值且与位移同向即可翻页，不必再拖过四分之一屏 */
    private var velocityTracker: VelocityTracker? = null
    private val maxFlingVelocity = ViewConfiguration.get(context).scaledMaximumFlingVelocity.toFloat()
    private val quickFlingVelocity = 850f * density
    private val quickSwipeMinDistance = 16f * density

    /** 当前负责平移的手指 ID；双指松开一支时重锚到剩下那根，避免画面猛跳 */
    private var activePointerId = -1

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            if (draggingPage) {
                draggingPage = false
                suppressTap = true
                parent?.requestDisallowInterceptTouchEvent(false)
                onPageDrag?.invoke(0f, 3, 0f, downAnchorY)
            }
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomBy(detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    })

    private val gesture = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        /** 关闭双击判定：快速连点必须每一次都算翻页，缩放只保留双指捏合 */
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (suppressTap) {
                suppressTap = false
                return true
            }
            val zone = when {
                e.x < width / 3f -> 0
                e.x > width * 2f / 3f -> 2
                else -> 1
            }
            onTapZone?.invoke(zone, if (height > 0) (e.y / height).coerceIn(0f, 1f) else 0.5f)
            return true
        }
    })

    init {
        gesture.setOnDoubleTapListener(null)
    }

    /** 阅读器统一贴图入口：只改字段 + 同步重算矩阵 + 一次 invalidate */
    fun setPageBitmap(bmp: Bitmap?) {
        val next = bmp?.takeIf { !it.isRecycled }
        if (pageBitmap === next) return
        pageBitmap = next
        refreshMatrices()
    }

    /** 底层旧页，仅翻页动画期间设置；动画结束清成 null */
    fun setUnderPageBitmap(bmp: Bitmap?) {
        val next = bmp?.takeIf { !it.isRecycled }
        if (underBitmap === next) return
        underBitmap = next
        if (next != null) fitInto(next, underMatrix, primary = false, fixed = false) else underMatrix.reset()
        invalidate()
    }

    /** 双页翻页的固定页（左半或右半不动的那页），动画结束清成 null */
    fun setFixedBitmap(bmp: Bitmap?) {
        val next = bmp?.takeIf { !it.isRecycled }
        if (fixedBitmap === next) return
        fixedBitmap = next
        if (next != null) fitInto(next, fixedMatrix, primary = false, fixed = true) else fixedMatrix.reset()
        invalidate()
    }

    /** 翻起纸的背面（双页=可读下一页，单页=下一页），动画结束清成 null */
    fun setBackBitmap(bmp: Bitmap?) {
        val next = bmp?.takeIf { !it.isRecycled }
        if (backBitmap === next) return
        backBitmap = next
        if (next != null) fitInto(next, backMatrix, primary = false, fixed = false) else backMatrix.reset()
        invalidate()
    }

    /** 双页翻页前调用：0=整页，1=翻右半（固定页在左），-1=翻左半（固定页在右） */
    fun setFlipSpread(mode: Int) {
        if (spreadMode == mode) return
        spreadMode = mode
        refreshMatrices()
    }

    /** 双页翻页的起始/目标整页拼图，动画首末帧整屏直画，消除起止跳变；动画结束清成 null */
    fun setStartEndBmp(start: Bitmap?, end: Bitmap?) {
        startBmp = start?.takeIf { !it.isRecycled }
        endBmp = end?.takeIf { !it.isRecycled }
    }

    /** 当前目标拼图（供跟手提交后直接贴回，避免二次解码） */
    fun getEndBmp(): Bitmap? = endBmp

    private fun refreshMatrices() {
        if (width > 0 && height > 0) {
            resetPending = false
            resetMatrix()
        } else {
            scheduleMatrixReset()
        }
        invalidate()
    }

    /** 兼容外部误调 setImageBitmap（本 View 已不是 ImageView，留作安全兜底） */
    fun setImageBitmap(bmp: Bitmap?) = setPageBitmap(bmp)

    override fun onDraw(canvas: Canvas) {
        // 屏幕底色：两层都不画时也不会露白
        bgPaint.color = pageBackgroundColor
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        val p = pose
        val under = underBitmap
        val front = pageBitmap
        if (p.flipProgress >= 0f && front != null) {
            val q = p.flipProgress.coerceIn(0f, 1f)
            if (p.flipDouble) {
                drawSpreadFlip(
                    canvas, fixedBitmap, front, backBitmap, under,
                    q, p.flipDirection, p.flipAnchorY,
                )
            } else {
                drawSingleFlip(canvas, under, front, q, p.flipDirection, p.flipAnchorY)
            }
            return
        }
        if (under != null && p.underAlpha > 0.001f) {
            drawLayer(
                canvas, under, underMatrix,
                p.underX, 0f, p.underScale, p.underAlpha,
                width / 2f, height / 2f,
            )
        }
        if (front != null || p.pageAlpha > 0.001f) {
            drawLayer(
                canvas, front, drawMatrix,
                p.pageX, p.pageRotY, p.pageScale, p.pageAlpha,
                p.pagePivotX, p.pagePivotY,
            )
        }
    }

    /**
     * 双页卷页翻页：只有实际内容区（半页）在翻，阅读背景始终不动。
     *
     * 位图角色（双页翻右半，LTR 前进为例）：
     * - fixed：折线靠书脊一侧固定不动的半页（第 1 页，左半屏）。
     * - old：正在翻起的纸正面（第 2 页，右半屏）。
     * - back：翻起纸的背面（第 3 页，双面印刷可读）。
     * - under：底页（第 4 页，右半屏，翻起纸翻走后露出）。
     *
     * 折线从抓取侧（自由边）平滑扫向书脊，被掀起的纸段绕折线翻转，
     * 翻起 <90° 看正面、>=90° 看背面。正反面共用同一刚体网格变换
     * （x' = F + (x−F)·cosθ），背面在 θ=180° 自然平铺到书脊侧。
     */
    private fun drawSpreadFlip(
        canvas: Canvas, fixed: Bitmap?, old: Bitmap, back: Bitmap?, under: Bitmap?,
        q: Float, direction: Int, anchorY: Float,
    ) {
        val vw = width.toFloat()
        val vh = height.toFloat()
        val ltr = direction >= 0
        val rows = flipRows
        val cols = flipCols
        val an = anchorY.coerceIn(0f, 1f)
        val backBmp = back
        val paper = Color.rgb(244, 240, 231)

        // 固定页 / 底页：直接画位图，不铺全屏底色。drawLayer 会先 drawRect 铺满整个
        // View 再画位图，画底页时就把刚画好的固定页（第 1 页）盖掉了 —— 这就是
        // 「翻页中途第 1 页消失」的根因。阅读背景已在 onDraw 开头铺过，直接 drawBitmap 即可。
        if (fixed != null && !fixed.isRecycled) canvas.drawBitmap(fixed, fixedMatrix, pagePaint)
        if (under != null && !under.isRecycled) canvas.drawBitmap(under, underMatrix, pagePaint)

        if (q >= 0.999f) {
            // 收尾：整屏画目标拼图（第 3+4 页），与 finishAnim 贴回结果逐像素一致。
            val endFull = endBmp
            if (endFull != null) {
                computeFit(endFull, endMatrix, primary = false)
                canvas.drawBitmap(endFull, endMatrix, pagePaint)
            } else if (backBmp != null) {
                computeSpreadFit(backBmp, endMatrix, right = !ltr, primary = false)
                canvas.drawBitmap(backBmp, endMatrix, pagePaint)
            }
            return
        }
        if (q <= 0.001f) {
            // 起翻首帧：整屏画起始拼图（第 1+2 页），消除起始跳变。
            val startFull = startBmp
            if (startFull != null) {
                computeFit(startFull, endMatrix, primary = false)
                canvas.drawBitmap(startFull, endMatrix, pagePaint)
            }
            return
        }

        // 半页适配：翻起页（old）的 drawMatrix 已按「拼图的一半」适配（与 fixed/under
        // 共用同一套 scale/位置，保证动画起手第 1、2 页与静止拼图逐像素对齐，不会
        // 各自「跑偏」）。这里从 drawMatrix 读出真实 scale/位置，正反面沿用同一套
        // 垂直参数，保证分界线处无缝衔接。
        drawMatrix.getValues(matrixValues)
        val fScale = matrixValues[Matrix.MSCALE_X]
        val fW = old.width * fScale
        val fH = old.height * fScale
        val fTx = matrixValues[Matrix.MTRANS_X]
        val fTy = matrixValues[Matrix.MTRANS_Y]
        // 翻起页占据的半屏边缘：ltr 时书脊在其左、rtl 时书脊在其右。折线（书脊）就是
        // 翻起页靠书脊一侧的边，即拼图的中线。
        val spine = if (ltr) fTx else fTx + fW

        // 每行 θ：顶部先翻（起手点越靠上，上方先翻过 90°）
        val tilt = 0.55f
        for (j in 0..rows) {
            val yn = j.toFloat() / rows
            val qy = (q * (1f + tilt * (an - yn))).coerceIn(0.001f, 0.999f)
            val th = Math.PI.toFloat() * qy
            fpC[j] = cos(th)
            fpS[j] = sin(th)
            fpY[j] = fTy + fH * yn
        }
        // cosT 随 yn 单调递减：顶部 cosT<0（已翻过 90°，露背面），底部 cosT>0（正面）。
        var jBack = -1
        for (j in 0..rows) if (fpC[j] < 0f) jBack = j
        val hasBack = jBack >= 0
        val hasFront = jBack < rows

        // ---- 正面：翻起纸（第 2 页）绕书脊旋转，cosT>0 区 ----
        if (hasFront) {
            var vi = 0
            for (j in 0..rows) {
                val c = fpC[j]
                for (i in 0..cols) {
                    val xn = i.toFloat() / cols
                    flipVertsFront[vi] = if (ltr) spine + fW * xn * c else spine - fW * (1f - xn) * c
                    flipVertsFront[vi + 1] = fpY[j]
                    vi += 2
                }
            }
            val jFront0 = jBack + 1
            flipPathB.reset()
            flipPathB.moveTo(spine, fpY[jFront0])
            for (j in jFront0..rows) {
                val c = fpC[j]
                flipPathB.lineTo(if (ltr) spine + fW * c else spine - fW * c, fpY[j])
            }
            flipPathB.lineTo(spine, fpY[rows])
            flipPathB.close()
            val sv = canvas.save()
            canvas.clipPath(flipPathB)
            bgPaint.color = paper
            var x0 = spine
            var x1 = spine
            for (j in jFront0..rows) {
                val free = if (ltr) spine + fW * fpC[j] else spine - fW * fpC[j]
                if (free < x0) x0 = free
                if (free > x1) x1 = free
            }
            canvas.drawRect(min(x0, spine), fpY[jFront0], max(x1, spine), fpY[rows], bgPaint)
            canvas.drawBitmapMesh(old, cols, rows, flipVertsFront, 0, null, 0, pagePaint)
            canvas.restoreToCount(sv)
        }

        // ---- 背面：第 3 页正常方向（不镜像）从书脊向对面展开，cosT<0 区 ----
        if (hasBack && backBmp != null) {
            var vi = 0
            for (j in 0..rows) {
                val c = fpC[j]
                val u = if (c < 0f) -c else 0f
                for (i in 0..cols) {
                    val xn = i.toFloat() / cols
                    flipVertsBack[vi] = if (ltr) spine - fW * u * (1f - xn) else spine + fW * u * xn
                    flipVertsBack[vi + 1] = fpY[j]
                    vi += 2
                }
            }
            flipPathC.reset()
            flipPathC.moveTo(spine, fpY[0])
            for (j in 0..jBack) {
                val u = -fpC[j]
                flipPathC.lineTo(if (ltr) spine - fW * u else spine + fW * u, fpY[j])
            }
            flipPathC.lineTo(spine, fpY[jBack])
            flipPathC.close()
            val sv = canvas.save()
            canvas.clipPath(flipPathC)
            bgPaint.color = paper
            var bx0 = spine
            var bx1 = spine
            for (j in 0..jBack) {
                val free = if (ltr) spine - fW * (-fpC[j]) else spine + fW * (-fpC[j])
                if (free < bx0) bx0 = free
                if (free > bx1) bx1 = free
            }
            canvas.drawRect(min(bx0, spine), fpY[0], max(bx1, spine), fpY[jBack], bgPaint)
            canvas.drawBitmapMesh(backBmp, cols, rows, flipVertsBack, 0, null, 0, pagePaint)
            canvas.restoreToCount(sv)
        }
    }

    /**
     * 单页旋转翻页：下一页（old）作为一张纸，绕屏幕侧边缘从「立起」翻到「平铺」，
     * 落在当前页（under）上完成覆盖 —— 等价于真实双页书里「翻右页」的动作，只是
     * 单页没有左页占位，翻过来的右页直接盖住当前页。
     *
     * - under：当前页（第 1 页），整屏垫底。
     * - old：下一页（第 2 页），绕自由侧边缘旋转。progress q：0=立在边缘，1=平铺覆盖。
     * 旋转是正交投影（无透视），q 从 0→1 时纸从屏幕侧边「翻进来」展开，全程无锯齿。
     */
    private fun drawSingleFlip(
        canvas: Canvas, under: Bitmap?, old: Bitmap, q: Float, direction: Int, anchorY: Float,
    ) {
        val vw = width.toFloat()
        val vh = height.toFloat()
        val ltr = direction >= 0

        // 底页：当前页整屏垫底，翻过来后被 old 盖住
        if (under != null) {
            drawLayer(canvas, under, underMatrix, 0f, 0f, 1f, 1f, vw / 2f, vh / 2f)
        }
        if (q >= 0.999f) {
            // 收尾：目标页（下一页）完整平铺，正好盖住底页 —— 与 finishAnim 后的静止态
            // 逐像素一致，避免「最后一帧还露旧页、下一帧才贴目标页」造成闪一下。
            drawLayer(canvas, old, drawMatrix, 0f, 0f, 1f, 1f, vw / 2f, vh / 2f)
            return
        }
        if (q <= 0.001f) {
            // 起翻：纸立在侧边缘，几乎不可见，只露出底页
            return
        }

        val rows = flipRows
        val cols = flipCols
        // 旋转角：q=0 立起 90°，q=1 平铺 0°。加轻微「顶部先翻」的倾角让起角更自然。
        val base = (Math.PI.toFloat() / 2f) * (1f - q)
        val an = anchorY.coerceIn(0f, 1f)

        drawMatrix.getValues(matrixValues)
        val sc = matrixValues[Matrix.MSCALE_X]
        val scy = matrixValues[Matrix.MSCALE_Y]
        val tx = matrixValues[Matrix.MTRANS_X]
        val ty = matrixValues[Matrix.MTRANS_Y]
        val bw = old.width.toFloat()
        val bh = old.height.toFloat()
        val pivot = if (ltr) vw else 0f
        // 自由边（远离 pivot 的那条边）未旋转时的屏幕 X：ltr 是左边缘，rtl 是右边缘
        val freeX = if (ltr) tx else tx + bw * sc
        val freeSign = if (ltr) 1f else -1f

        for (j in 0..rows) {
            val yn = j.toFloat() / rows
            // 起手点越靠上，上方先落；靠下则下方先落
            val th = base * (1f + 0.35f * (an - yn))
            val c = cos(th)
            val sy = scy * (bh * j / rows) + ty
            fpY[j] = sy
            // 落地边每行位置：自由边绕 pivot 旋转 θ 后落到的地方（顶部先翻，故呈斜线）
            fpEdge[j] = pivot + (freeX - pivot) * c
            fpS[j] = sin(th)
            var vi = 2 * (j * (cols + 1))
            for (i in 0..cols) {
                val sx = sc * (bw * i / cols) + tx
                // 绕自由侧边缘旋转：x' = pivot + (sx − pivot)·cosθ
                flipVertsFront[vi] = pivot + (sx - pivot) * c
                flipVertsFront[vi + 1] = sy
                vi += 2
            }
        }
        canvas.drawBitmapMesh(old, cols, rows, flipVertsFront, 0, null, 0, pagePaint)

        // 纸翻入时在底页上的投影：沿落地边（随顶部先翻而倾斜的那条曲线）向外侧
        // 展开的阴影带。越靠近落地边（书页）越深、越远离越浅，宽度/透明度随 sinθ
        // 同步 —— 纸越立越宽越深，越平越窄越淡。用垂直于落地边方向的渐变，而非
        // 纯竖直矩形，让阴影像真实投影一样从书页边缘柔和晕开。
        if (q < 0.92f) {
            singlePageShadow(canvas, fpEdge, fpY, 0, rows, freeSign, vw)
        }
    }

    /**
     * 单页翻页的落地边阴影：一条沿倾斜落地边展开的带，越靠近落地边越黑。
     *
     * 落地边是「顶部先翻」造成的斜线，阴影带的内边界是落地边曲线、外边界是
     * 落地边向外偏移 widthAt 后的曲线。内部用 LinearGradient 沿「垂直于落地边」
     * 的方向从深（落地边）渐变到浅（外侧），而不是 edgeShadowBand 的 Y 向渐变 ——
     * 这样右往左拉时，远离书页的那一侧自然变淡，贴近翻页纸的那一侧最深，符合
     * 真实阴影的柔和过渡。
     */
    private fun singlePageShadow(
        canvas: Canvas, xAt: FloatArray, yAt: FloatArray,
        fromJ: Int, toJ: Int, freeSign: Float, vw: Float,
    ) {
        if (toJ <= fromJ) return
        // 内边界：落地边曲线；外边界：落地边 + 宽度（随 sinθ 变化）
        val path = Path()
        path.moveTo(xAt[fromJ], yAt[fromJ])
        for (j in fromJ + 1..toJ) path.lineTo(xAt[j], yAt[j])
        for (j in toJ downTo fromJ) {
            val w = -freeSign * vw * (0.06f + 0.20f * fpS[j])
            path.lineTo(xAt[j] + w, yAt[j])
        }
        path.close()

        // 包围盒
        var lo = xAt[fromJ]
        var hi = xAt[fromJ]
        for (j in fromJ..toJ) {
            val w = -freeSign * vw * (0.06f + 0.20f * fpS[j])
            val o = xAt[j] + w
            if (o < lo) lo = o
            if (o > hi) hi = o
            if (xAt[j] < lo) lo = xAt[j]
            if (xAt[j] > hi) hi = xAt[j]
        }

        // 渐变方向：垂直于落地边的平均斜率方向。落地边从 (xTop, yTop) 到 (xBot, yBot)，
        // 其法向指向阴影外侧（-freeSign 方向）。用两个端点让 LinearGradient 斜向渐变。
        val xTop = xAt[fromJ]
        val yTop = yAt[fromJ]
        val xBot = xAt[toJ]
        val yBot = yAt[toJ]
        val dx = xBot - xTop
        val dy = yBot - yTop
        // 落地边单位方向 (ux, uy)，法向 (-uy, ux)；外侧方向取 -freeSign * 法向
        val len = kotlin.math.sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
        val ux = dx / len
        val uy = dy / len
        val nx = -uy * (-freeSign)
        val ny = ux * (-freeSign)

        // 阴影带平均宽度，作为渐变跨度
        val wAvg = vw * (0.06f + 0.20f * fpS[(fromJ + toJ) / 2])
        val cx = (xTop + xBot) / 2f
        val cy = (yTop + yBot) / 2f
        // 深色端在落地边（内边界），浅色端在阴影外侧
        val deepA = (95f * fpS[(fromJ + toJ) / 2]).toInt().coerceIn(0, 255)
        val gx0 = cx - nx * wAvg
        val gy0 = cy - ny * wAvg
        val gx1 = cx + nx * wAvg
        val gy1 = cy + ny * wAvg

        shadePaint.shader = LinearGradient(
            gx0, gy0, gx1, gy1,
            Color.argb(0, 16, 12, 8),
            Color.argb(deepA, 16, 12, 8),
            Shader.TileMode.CLAMP,
        )
        val save = canvas.save()
        canvas.clipPath(path)
        canvas.drawRect(lo, yAt[fromJ], hi, yAt[toJ], shadePaint)
        canvas.restoreToCount(save)
        shadePaint.shader = null
    }

    /**
     * 画一层：先铺满不透明底色，再画位图。整层透明度用 saveLayerAlpha，
     * 保证背景与图片一起淡入淡出，不会各自与下层混合出亮度跳变。
     */
    private fun drawLayer(
        canvas: Canvas,
        bmp: Bitmap?,
        matrix: Matrix,
        x: Float,
        rotY: Float,
        scale: Float,
        alpha: Float,
        pivotX: Float,
        pivotY: Float,
    ) {
        val a = (alpha * 255f).toInt().coerceIn(0, 255)
        if (a <= 0) return
        val outer = canvas.save()
        if (x != 0f) canvas.translate(x, 0f)
        if (rotY != 0f) applyRotationY(canvas, rotY, pivotX, pivotY)
        if (scale != 1f) canvas.scale(scale, scale, pivotX, pivotY)
        val inner = if (a < 255)
            canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), a)
        else -1
        // 必须用 drawRect 而不是 drawColor：drawColor 填的是设备裁剪区，
        // 不会跟着 canvas.translate 移动，上层滑到屏外时也会把旧页盖死。
        bgPaint.color = pageBackgroundColor
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        if (bmp != null && !bmp.isRecycled) canvas.drawBitmap(bmp, matrix, pagePaint)
        if (inner >= 0) canvas.restoreToCount(inner)
        canvas.restoreToCount(outer)
    }

    private fun applyRotationY(canvas: Canvas, deg: Float, px: Float, py: Float, roll: Float = 0f) {
        camera3d.save()
        // 距离拉远一些，避免 flip 档透视过头
        camera3d.setLocation(0f, 0f, -8f * density * 3f)
        camera3d.rotateY(deg)
        if (roll != 0f) camera3d.rotateZ(roll)
        camera3d.getMatrix(matrix3d)
        camera3d.restore()
        matrix3d.preTranslate(-px, -py)
        matrix3d.postTranslate(px, py)
        canvas.concat(matrix3d)
    }

    private fun scheduleMatrixReset() {
        if (resetPending) return
        resetPending = true
        post {
            resetPending = false
            resetMatrix()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x; downY = event.y
                activePointerId = event.getPointerId(0)
                lastX = event.x; lastY = event.y
                dragDx = 0f
                downAnchorY = if (height > 0) (event.y / height).coerceIn(0f, 1f) else 0.5f
                draggingPage = false
                suppressTap = false
                panPendX = 0f; panPendY = 0f
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                suppressTap = true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val remainIdx = if (event.actionIndex == 0) 1 else 0
                activePointerId = event.getPointerId(remainIdx)
                lastX = event.getX(remainIdx)
                lastY = event.getY(remainIdx)
                panPendX = 0f; panPendY = 0f
                suppressTap = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!scaleDetector.isInProgress && event.pointerCount == 1) {
                    val idx = event.findPointerIndex(activePointerId)
                    val px = if (idx >= 0) event.getX(idx) else event.x
                    val py = if (idx >= 0) event.getY(idx) else event.y
                    if (isZoomed()) {
                        panPendX += px - lastX
                        panPendY += py - lastY
                        if (abs(panPendX) + abs(panPendY) >= panDeadZone) {
                            drawMatrix.postTranslate(panPendX, panPendY)
                            clampMatrix()
                            applyMatrix()
                            panPendX = 0f; panPendY = 0f
                        }
                        suppressTap = true
                    } else if (onPageDrag != null) {
                        val dx = px - downX
                        val dy = py - downY
                        if (!draggingPage && abs(dx) > pageDragSlop && abs(dx) > abs(dy) * 1.35f) {
                            draggingPage = true
                            suppressTap = true
                            parent?.requestDisallowInterceptTouchEvent(true)
                            onPageDrag?.invoke(0f, 0, 0f, downAnchorY)
                        }
                        if (draggingPage) {
                            dragDx = dx
                            onPageDrag?.invoke(dx, 1, 0f, downAnchorY)
                        }
                    }
                    lastX = px; lastY = py
                }
            }
        }
        velocityTracker?.addMovement(event)
        // UP / CANCEL 必须先于 GestureDetector：快速短滑要在这里把点击压掉，
        // 否则「还没达到跟手阈值的快滑」会被 onSingleTapUp 当成一次普通点按。
        if (event.actionMasked == MotionEvent.ACTION_UP ||
            event.actionMasked == MotionEvent.ACTION_CANCEL
        ) finishTouch(event)
        gesture.onTouchEvent(event)
        return true
    }

    /** 松手：跟手会话带速度交给阅读器；未进入跟手的快速短滑则直接请求翻页 */
    private fun finishTouch(event: MotionEvent) {
        val isUp = event.actionMasked == MotionEvent.ACTION_UP
        var velocityX = 0f
        if (isUp) {
            velocityTracker?.computeCurrentVelocity(1000, maxFlingVelocity)
            velocityX = if (activePointerId >= 0)
                velocityTracker?.getXVelocity(activePointerId) ?: 0f
            else velocityTracker?.xVelocity ?: 0f
        }
        activePointerId = -1
        panPendX = 0f; panPendY = 0f
        parent?.requestDisallowInterceptTouchEvent(false)
        if (draggingPage) {
            draggingPage = false
            onPageDrag?.invoke(dragDx, if (isUp) 2 else 3, velocityX, downAnchorY)
        } else if (isUp && !suppressTap && !scaleDetector.isInProgress && !isZoomed()) {
            val dx = event.x - downX
            val dy = event.y - downY
            val quickSwipe = abs(velocityX) >= quickFlingVelocity &&
                abs(dx) >= quickSwipeMinDistance &&
                abs(dx) > abs(dy) * 1.2f && velocityX * dx > 0f
            if (quickSwipe) {
                suppressTap = true
                onPageDrag?.invoke(dx, 4, velocityX, downAnchorY)
            }
        }
        velocityTracker?.recycle()
        velocityTracker = null
    }

    fun isZoomed(): Boolean {
        drawMatrix.getValues(matrixValues)
        return matrixValues[Matrix.MSCALE_X] > baseScale * 1.01f
    }

    private fun zoomBy(factor: Float, fx: Float, fy: Float) {
        if (pageBitmap == null) return
        drawMatrix.getValues(matrixValues)
        val cur = matrixValues[Matrix.MSCALE_X].coerceAtLeast(0.0001f)
        val next = (cur * factor).coerceIn(baseScale, baseScale * 8f)
        drawMatrix.postScale(next / cur, next / cur, fx, fy)
        clampMatrix()
        applyMatrix()
    }

    /** 全部位图都按当前视口与 fitMode 重算适配矩阵 */
    fun resetMatrix() {
        pageBitmap?.let { fitInto(it, drawMatrix, primary = true, fixed = false) }
        underBitmap?.let { fitInto(it, underMatrix, primary = false, fixed = false) }
        fixedBitmap?.let { fitInto(it, fixedMatrix, primary = false, fixed = true) }
        backBitmap?.let { fitInto(it, backMatrix, primary = false, fixed = false) }
        invalidate()
    }

    /**
     * 按 spreadMode 把一张位图适配进整屏或半屏：
     * - spreadMode=0：整屏居中（单页 / 静止态拼图）。
     * - spreadMode=1：翻右半页 —— 翻起页/背面/底页占右半，固定页占左半。
     * - spreadMode=-1：翻左半页 —— 翻起页/背面/底页占左半，固定页占右半。
     */
    private fun fitInto(bmp: Bitmap, out: Matrix, primary: Boolean, fixed: Boolean) {
        if (spreadMode == 0) {
            computeFit(bmp, out, primary)
            return
        }
        val right = if (spreadMode == 1) !fixed else fixed
        computeSpreadFit(bmp, out, right, primary)
    }

    private fun computeFit(bmp: Bitmap, out: Matrix, primary: Boolean) {
        val iw = bmp.width
        val ih = bmp.height
        if (iw <= 0 || ih <= 0 || width == 0 || height == 0) return
        val scale = when (fitMode) {
            ScaleModes.FIT_WIDTH -> width.toFloat() / iw
            ScaleModes.FIT_WIDTH_SHRINK -> min(1f, width.toFloat() / iw)
            ScaleModes.FIT_HEIGHT -> height.toFloat() / ih
            ScaleModes.ORIGINAL -> 1f
            else -> min(width.toFloat() / iw, height.toFloat() / ih)
        }
        if (primary) baseScale = scale
        out.setScale(scale, scale, 0f, 0f)
        val tx = (width - iw * scale) / 2f
        val ty = (height - ih * scale) / 2f
        out.postTranslate(if (tx > 0) tx else 0f, if (ty > 0) ty else 0f)
    }

    /**
     * 双页翻页：把单页适配成「整屏双页拼图的一半」。
     *
     * 关键：翻页动画里 fixed/翻起/背面/底页四张单页，必须与静止态那张两页横拼的
     * 整屏拼图逐像素对齐，否则动画一开始第 1 页就会「往左跑」、第 2 页「往右跑」。
     * 所以这里不能把单页独立居中在半屏里（旧实现 min(halfW/iw, h/ih) + 半屏居中，
     * 当单页宽 ≠ 半屏宽时，与拼图对应半页的位置差出半个留边），而是要按「拼图整宽
     * = 2×单页宽」做整屏适配，再取它的左半/右半。
     */
    private fun computeSpreadFit(bmp: Bitmap, out: Matrix, right: Boolean, primary: Boolean) {
        val iw = bmp.width.toFloat()
        val ih = bmp.height.toFloat()
        if (iw <= 0 || ih <= 0 || width == 0 || height == 0) return
        val fullW = 2f * iw // 双页拼图的整宽
        val scale = when (fitMode) {
            ScaleModes.FIT_WIDTH -> width.toFloat() / fullW
            ScaleModes.FIT_WIDTH_SHRINK -> min(1f, width.toFloat() / fullW)
            ScaleModes.FIT_HEIGHT -> height.toFloat() / ih
            ScaleModes.ORIGINAL -> 1f
            else -> min(width.toFloat() / fullW, height.toFloat() / ih)
        }
        if (primary) baseScale = scale
        out.setScale(scale, scale, 0f, 0f)
        val txFull = (width - fullW * scale) / 2f
        val tx = if (right) txFull + iw * scale else txFull
        val ty = (height - ih * scale) / 2f
        out.postTranslate(if (tx > 0) tx else 0f, if (ty > 0) ty else 0f)
    }

    private fun applyMatrix() {
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if ((w != oldw || h != oldh) && (pageBitmap != null || underBitmap != null)) {
            scheduleMatrixReset()
        }
    }

    private fun clampMatrix() {
        val iw = pageBitmap?.width ?: 0
        val ih = pageBitmap?.height ?: 0
        drawMatrix.getValues(matrixValues)
        val scale = matrixValues[Matrix.MSCALE_X]
        val clampedScale = scale.coerceIn(baseScale, baseScale * 8f)
        if (clampedScale != scale) {
            drawMatrix.postScale(clampedScale / scale, clampedScale / scale, width / 2f, height / 2f)
            drawMatrix.getValues(matrixValues)
        }
        val contentW = iw * clampedScale
        val contentH = ih * clampedScale
        if (clampedScale <= baseScale * 1.01f && contentW <= width && contentH <= height) {
            resetMatrix()
            return
        }
        val dx = matrixValues[Matrix.MTRANS_X]
        val dy = matrixValues[Matrix.MTRANS_Y]
        val fixX = if (contentW <= width) (width - contentW) / 2f - dx else
            if (dx > 0) -dx else if (dx + contentW < width) width - contentW - dx else 0f
        val fixY = if (contentH <= height) (height - contentH) / 2f - dy else
            if (dy > 0) -dy else if (dy + contentH < height) height - contentH - dy else 0f
        if (fixX != 0f || fixY != 0f) drawMatrix.postTranslate(fixX, fixY)
    }
}
