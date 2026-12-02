package com.manlu.reader

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.manlu.reader.databinding.DialogOptionListBinding
import com.manlu.reader.databinding.ItemOptionRowBinding
import kotlin.math.min

/**
 * 通用选项菜单：与设置首页同一套视觉语言——圆角白卡片、分组标题、14sp 主文字、
 * 细分隔线、右侧对勾、独立的取消卡片。两种呈现方式：
 * - show / actions：屏幕居中的卡片（设置页、浏览页等）
 * - showAt / actionsAt：锚定在触发控件旁边的弹出卡片（阅读页右上角、三级菜单、长按），
 *   手指不用从右上角移到屏幕中央再点，弹出失败时自动回退成居中卡片。
 */
object OptionDialogs {

    fun show(
        ctx: Context,
        title: String,
        keys: List<String>,
        labels: List<String>,
        current: String,
        onPick: (String) -> Unit,
    ) = showList(ctx, title, labels, keys.indexOf(current).coerceAtLeast(0)) { i -> onPick(keys[i]) }

    /** 主题颜色：同一套卡片，但每行左边带一个真实色点 */
    fun showColors(ctx: Context, current: String, onPick: (String) -> Unit) {
        val dots = ThemeColors.keys.map { ThemeColors.swatch(ctx, it) }
        showList(
            ctx, "主题颜色", ThemeColors.labels,
            ThemeColors.keys.indexOf(current).coerceAtLeast(0), dots
        ) { i -> onPick(ThemeColors.keys[i]) }
    }

    /** 长列表（10 个官方模型预设）同样用统一卡片，不再有旧版的分组灰底 */
    fun showFlat(
        ctx: Context,
        title: String,
        keys: List<String>,
        labels: List<String>,
        current: String,
        onPick: (String) -> Unit,
    ) = show(ctx, title, keys, labels, current, onPick)

    /** 简单动作菜单（书签列表、长按菜单等）也用同一套卡片 */
    fun actions(
        ctx: Context,
        title: String,
        labels: List<String>,
        onPick: (Int) -> Unit,
    ) = showList(ctx, title, labels, -1, onPick)

    // ---------- 锚定弹出：贴近触发控件，靠右显示 ----------

    /** 三级菜单（带当前值对勾）：锚定在触发行旁弹出 */
    fun showAt(
        ctx: Context,
        anchor: View,
        title: String,
        keys: List<String>,
        labels: List<String>,
        current: String,
        onPick: (String) -> Unit,
    ) = showAnchored(
        ctx, anchor, title, labels,
        keys.indexOf(current).coerceAtLeast(0), null
    ) { i -> onPick(keys[i]) }

    /** 长列表同样支持锚定弹出 */
    fun showFlatAt(
        ctx: Context,
        anchor: View,
        title: String,
        keys: List<String>,
        labels: List<String>,
        current: String,
        onPick: (String) -> Unit,
    ) = showAt(ctx, anchor, title, keys, labels, current, onPick)

    /** 动作菜单（右上角三点、书签、长按）锚定弹出 */
    fun actionsAt(
        ctx: Context,
        anchor: View,
        title: String,
        labels: List<String>,
        onPick: (Int) -> Unit,
    ) = showAnchored(ctx, anchor, title, labels, -1, null, onPick)

    fun showColorsAt(ctx: Context, anchor: View, current: String, onPick: (String) -> Unit) {
        val dots = ThemeColors.keys.map { ThemeColors.swatch(ctx, it) }
        showAnchored(
            ctx, anchor, "主题颜色", ThemeColors.labels,
            ThemeColors.keys.indexOf(current).coerceAtLeast(0), dots
        ) { i -> onPick(ThemeColors.keys[i]) }
    }

    // ---------- 内部实现 ----------

    /** 不带色点的常规菜单：保留 5 参数的旧签名，避免 trailing lambda 解析歧义 */
    private fun showList(
        ctx: Context,
        title: String,
        labels: List<String>,
        checked: Int,
        onPick: (Int) -> Unit,
    ) = showList(ctx, title, labels, checked, null, false, onPick)

    private fun showList(
        ctx: Context,
        title: String,
        labels: List<String>,
        checked: Int,
        dotColors: List<Int>?,
        cancelAtTop: Boolean = false,
        onPick: (Int) -> Unit,
    ) {
        val b = DialogOptionListBinding.inflate(LayoutInflater.from(ctx))
        val dialog = AlertDialog.Builder(ctx)
            .setView(b.root)
            .setCancelable(true)
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setWindowAnimations(R.style.OptionPopupAnimation)
        fillRows(ctx, b, title, labels, checked, dotColors, { dialog.dismiss() }, onPick)
        // 设置页等居中卡片：取消保持在最下面。仅当锚定弹窗弹出失败、
        // 且原本是从底部向上展开时，回退也保持同样的排布。
        if (cancelAtTop) moveCancelToTop(b, ctx.resources.displayMetrics.density)
        dialog.show()
        dialog.window?.setLayout(
            (ctx.resources.displayMetrics.widthPixels * 0.9f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    /**
     * 锚定弹出：参考 iOS 上下文菜单 / 微信长按菜单的排布——菜单从触发点一侧
     * 往左上展开，不再死贴屏幕右边缘。右侧留 28dp 安全边距（整体左移）、
     * 再上抬 10dp，底部触发时优先放到锚点上方，避免压住进度条和齿轮按钮；
     * 顶部触发（右上三点）则落在下方。两种情况都夹在状态栏/导航栏安全区内。
     */
    private fun showAnchored(
        ctx: Context,
        anchor: View,
        title: String,
        labels: List<String>,
        checked: Int,
        dotColors: List<Int>?,
        onPick: (Int) -> Unit,
    ) {
        val b = DialogOptionListBinding.inflate(LayoutInflater.from(ctx))
        val dm = ctx.resources.displayMetrics
        val density = dm.density
        // 动作菜单（右上三点 / 书签 / 长按）没有「当前值」列，用窄卡片：
        // 网格里有足够横向空间让菜单跟着所点的那一列走，不会被迫贴死在屏幕边上
        val compact = checked < 0
        val cardW = if (compact) 248f * density else 320f * density
        val width = min(cardW, dm.widthPixels * 0.86f).toInt()
        val popup = PopupWindow(b.root, width, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = 10f * density
            // 出现 200ms 从锚点侧展开、收起 145ms 回缩淡出；点选项/点外部/返回键都走这套
            animationStyle = R.style.OptionPopupAnimation
        }
        fillRows(ctx, b, title, labels, checked, dotColors, { popup.dismiss() }, onPick)

        // 先测量，才能算出「上方显示」时的 y 偏移
        b.root.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val h = b.root.measuredHeight
        val loc = IntArray(2)
        anchor.getLocationOnScreen(loc)
        val gap = (10 * density).toInt()          // 与触发控件的间距
        val lift = (10 * density).toInt()         // 额外上抬，别盖住底部那一排
        val topSafe = (28 * density).toInt()
        val bottomSafe = (16 * density).toInt()
        // x 以触发控件的水平中心为基准：长按网格里不同列，菜单就跟着那一列；
        // 右上角三点 / 底部设置行也各自贴着自己的触发点，不再统一钉在屏幕右边。
        val minX = (12 * density).toInt()
        val maxX = (dm.widthPixels - width - 16 * density).toInt().coerceAtLeast(minX)
        val anchorCenterX = loc[0] + anchor.width / 2
        val x = (anchorCenterX - width / 2).coerceIn(minX, maxX)
        val aboveY = loc[1] - h - gap - lift
        val belowY = loc[1] + anchor.height + gap
        val maxY = (dm.heightPixels - h - bottomSafe).coerceAtLeast(topSafe)
        val y = when {
            aboveY >= topSafe -> aboveY
            belowY + h <= dm.heightPixels - bottomSafe -> belowY
            else -> (loc[1] - h - gap).coerceIn(topSafe, maxY)
        }
        // 布局默认「取消在最下面」（与设置页居中卡片、右上角下拉菜单一致）；
        // 只有从底部设置面板向上展开的阅读菜单，才把取消临时挪到最上面，
        // 让关闭动作落在离触发点最近的一侧。只改子节点顺序和边距方向，高度不变。
        val opensUp = y < loc[1]
        if (opensUp) moveCancelToTop(b, density)

        try {
            popup.showAtLocation(anchor.rootView, Gravity.TOP or Gravity.START, x, y)
            // 页面被销毁 / 控件被回收时自动收起，避免 WindowLeaked
            anchor.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {}
                override fun onViewDetachedFromWindow(v: View) {
                    popup.dismiss()
                    anchor.removeOnAttachStateChangeListener(this)
                }
            })
        } catch (_: Exception) {
            // 某些机型 / 窗口状态下弹不出时，退回原来的居中卡片，功能不丢
            showList(ctx, title, labels, checked, dotColors, cancelAtTop = opensUp, onPick = onPick)
        }
    }

    /** 菜单向上展开时把取消卡片挪到最上面（离底部触发点最近） */
    private fun moveCancelToTop(b: DialogOptionListBinding, density: Float) {
        val cancel = b.btnCancel
        val root = cancel.parent as? LinearLayout ?: return
        root.removeView(cancel)
        root.addView(cancel, 0)
        val lp = cancel.layoutParams as LinearLayout.LayoutParams
        lp.topMargin = 0
        lp.bottomMargin = (8 * density).toInt()
        cancel.layoutParams = lp
    }

    /** 居中卡片与锚定弹出共用同一套行渲染，保证视觉完全一致 */
    private fun fillRows(
        ctx: Context,
        b: DialogOptionListBinding,
        title: String,
        labels: List<String>,
        checked: Int,
        dotColors: List<Int>?,
        dismiss: () -> Unit,
        onPick: (Int) -> Unit,
    ) {
        b.tvTitle.text = title
        val accent = ThemeColors.color(ctx)
        val primary = ContextCompat.getColor(ctx, R.color.text_primary)
        val separator = ContextCompat.getColor(ctx, R.color.separator)
        val density = ctx.resources.displayMetrics.density
        val inflater = LayoutInflater.from(ctx)

        labels.forEachIndexed { i, label ->
            if (i > 0) {
                val sep = View(ctx)
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (0.5f * density).toInt().coerceAtLeast(1)
                )
                lp.marginStart = (16 * density).toInt()
                sep.layoutParams = lp
                sep.setBackgroundColor(separator)
                b.rows.addView(sep)
            }
            val row = ItemOptionRowBinding.inflate(inflater, b.rows, false)
            val selected = i == checked
            row.tvLabel.text = label
            row.tvLabel.setTextColor(if (selected) accent else primary)
            if (dotColors != null) {
                row.vDot.visibility = View.VISIBLE
                row.vDot.background?.mutate()?.setTint(dotColors.getOrElse(i) { accent })
            } else {
                row.vDot.visibility = View.GONE
            }
            row.tvCheck.visibility = if (selected) View.VISIBLE else View.INVISIBLE
            row.root.setOnClickListener {
                dismiss()
                onPick(i)
            }
            b.rows.addView(row.root)
        }

        b.btnCancel.setOnClickListener { dismiss() }

        // 选项很多（例如 10 个官方模型预设）时按屏幕高度给列表一个确定的上限，内部滚动
        val dm = ctx.resources.displayMetrics
        val maxListH = (dm.heightPixels * 0.54f).toInt()
        val estimated = labels.size * ((48 * density).toInt() + 1)
        if (estimated > maxListH) {
            val lp = b.scroll.layoutParams
            lp.height = maxListH
            b.scroll.layoutParams = lp
        }
    }
}

/**
 * 阅读模式：把「阅读方向」扩展成 单页/双页/连续滚动 × 左开/右开。
 * 双页一次显示相邻两页，连续滚动则是纵向无缝长卷，二者都仍属于阅读方向这一组。
 */
object ReadModes {
    const val SINGLE_LTR = "single_ltr"
    const val SINGLE_RTL = "single_rtl"
    const val DOUBLE_LTR = "double_ltr"
    const val DOUBLE_RTL = "double_rtl"
    const val SCROLL = "scroll"

    val keys = listOf(SINGLE_LTR, SINGLE_RTL, DOUBLE_LTR, DOUBLE_RTL, SCROLL)
    val labels = listOf(
        "单页 · 左开",
        "单页 · 右开（日漫）",
        "双页 · 左开",
        "双页 · 右开（日漫）",
        "连续滚动（上→下）",
    )
    val default = SINGLE_LTR

    fun label(key: String): String = labels.getOrElse(keys.indexOf(key)) { labels[0] }
    fun isDouble(key: String): Boolean = key == DOUBLE_LTR || key == DOUBLE_RTL
    fun isScroll(key: String): Boolean = key == SCROLL
    fun isRtl(key: String): Boolean = key == SINGLE_RTL || key == DOUBLE_RTL
    fun direction(key: String): String = if (isRtl(key)) "rtl" else "ltr"

    /** 兼容旧版读方向偏好：旧值只有 ltr / rtl */
    fun fromLegacy(dir: String): String = if (dir == "rtl") SINGLE_RTL else SINGLE_LTR
}

/** 图片滤镜（GPU 增强之外，作用在 ImageView 的 ColorMatrix 上） */
object PageFilters {
    val keys = listOf("none", "gray", "contrast", "warm", "cool", "bright", "invert")
    val labels = listOf("原图", "黑白", "高对比", "暖色", "冷色", "更亮", "反色")
    val default = "none"

    fun label(key: String): String = labels.getOrElse(keys.indexOf(key)) { labels[0] }
}

/**
 * 画质增强档位：都是本地离线的，不联网、不上传图片。
 *
 * ANIME4K —— 多遍 OpenGL 着色器实现的梯度引导线条重建 + 可选 1.6~4× 放大，接近实时。
 * LIGHT   —— 轻量 AI 超分（几 MB 级紧凑模型，RealESR-V3 4× / Compact 2×），比 Waifu2x 快数倍。
 * WAIFU2X —— waifu2x 官方 10 个模型（全部 2×），精修档，单页要跑几秒到几十秒。
 *            阅读器对两个 AI 档都采用「先显示原图，后台算完再替换」的异步渲染。
 *
 * 模型清单见 SrModels（引擎用全量注册表，档位用 Waifu2xModels / CompactModels 子集），
 * 新增模型只需加权重 + 一条注册。旧版的 clear / x15 / x2 偏好值在读取时统一迁移到
 * Anime4K；0.29.0 曾把轻量模型放在 waifu2x 档下，升级后由 BookStore.enhanceMode()
 * 自动迁移到独立的轻量档。
 */
object EnhanceModes {
    const val OFF = "off"
    const val ANIME4K = "anime4k"
    const val LIGHT = "lightai"
    const val WAIFU2X = "waifu2x"

    val keys = listOf(OFF, ANIME4K, LIGHT, WAIFU2X)
    val labels = listOf(
        "关闭",
        "Anime4K · 实时线条增强（1.6~4×）",
        "轻量 AI · 快速超分（较慢）",
        "Waifu2x · 官方模型精修（最慢）",
    )
    val shortLabels = listOf("关闭", "Anime4K", "轻量 AI", "Waifu2x")
    val default = OFF

    val descriptions = listOf(
        "不做任何增强，直接显示原始页面。",
        "GPU 多遍着色器：梯度引导的线条 push、平坦区降噪、细线重建放大。速度接近实时，下面可切 1.6× / 2× / 强力 2× / 3× / 4× 五档。",
        "几 MB 级的轻量 CNN 模型：RealESR-AnimeVideoV3（官方，4×，线条锐利）+ 两个动漫 Compact（2×，更快），速度比 Waifu2x 快数倍，下面可切换模型。",
        "waifu2x 官方 10 个模型（漫画 / 照片 × 不降噪 / 降噪 0~3，全部 2×），端上 CNN 推理单页较慢、会发热，异步渲染完成前一直显示原图。",
    )

    fun label(key: String): String = labels.getOrElse(keys.indexOf(key)) { labels[0] }
    fun short(key: String): String = shortLabels.getOrElse(keys.indexOf(key)) { shortLabels[0] }
    fun description(key: String): String = descriptions.getOrElse(keys.indexOf(key)) { descriptions[0] }

    /** 设置行右侧显示的「档位 + 当前预设」 */
    fun summary(mode: String, waifuPreset: String, animePreset: String): String = when (mode) {
        WAIFU2X -> "Waifu2x · ${Waifu2xModels.short(waifuPreset)}"
        LIGHT -> "轻量 AI · ${CompactModels.short(waifuPreset)}"
        ANIME4K -> "Anime4K · ${Anime4kPresets.short(animePreset)}"
        else -> "关闭"
    }

    /** 兼容旧偏好 */
    fun normalize(key: String): String = when (key) {
        "clear", "x15", "x2" -> ANIME4K
        ANIME4K, LIGHT, WAIFU2X -> key
        else -> OFF
    }
}

/** 图像调整：伽马提亮 / 文档漂白（阈值化），可同时开启 */
object ImageAdjust {
    const val OFF = "off"
    const val GAMMA = "gamma"
    const val BLEACH = "bleach"
    const val BOTH = "both"

    val keys = listOf(OFF, GAMMA, BLEACH, BOTH)
    val labels = listOf("关闭", "伽马提亮", "文档漂白（阈值）", "伽马 + 漂白")
    val default = OFF

    fun label(key: String): String = labels.getOrElse(keys.indexOf(key)) { labels[0] }
    fun gamma(key: String): Float = if (key == GAMMA || key == BOTH) 1.22f else 1.0f
    fun bleach(key: String): Float = if (key == BLEACH || key == BOTH) 0.85f else 0f
}
