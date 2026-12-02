package com.manlu.reader

import android.animation.ValueAnimator
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.manlu.reader.databinding.ActivityReaderBinding
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class ReaderActivity : ThemedActivity() {

    private lateinit var binding: ActivityReaderBinding
    private val bg = Executors.newSingleThreadExecutor()
    /**
     * 当前页解码专用：新页到来时丢弃排队旧任务。保留两个工作线程，
     * 让最新一页能与「已经开始、随后被连点作废」的解码并行；页源本来就被
     * PageCache 的两个预取线程并发读取，因此这里不引入新的线程安全假设。
     */
    private val pageExec = ThreadPoolExecutor(
        2, 2, 30L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>()
    ) { r -> Thread(r, "page-decode").apply { isDaemon = true } }
    /** 跟手翻页的相邻页解码，和当前页解码互不阻塞 */
    private val dragExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "page-drag").apply { isDaemon = true }
    }
    private val main get() = mainExecutor
    private val ui = Handler(Looper.getMainLooper())

    private var source: PageSource? = null
    /** 前后页预取缓存；所有页源（本地 / Range 流式 / OPDS 页流 / 滚动模式）共用 */
    private var pageCache: PageCache? = null
    private var cacheCenter = -1     // 上次建立缓存窗口时的中心页，用于识别跳页
    private var current = 0          // 当前屏幕上显示的页（双页时为这对页的起始页）
    private var target = 0
    private var currentBmp: Bitmap? = null
    /** 本页未经增强的原始解码结果，画质增强页要用它做 Before/After 对比 */
    private var rawBmp: Bitmap? = null
    private var barsVisible = true
    private var animating = false
    /** 上一次翻页动画的进入方向，用于判断「中途翻页」是同向续滑还是反向回退 */
    private var lastEnterSign = 0
    /** 每段动画一个 token；新动画开始时作废旧收尾，杜绝迟到的回调把画面拉回抖动 */
    private var animSeq = 0
    /** 当前帧位姿真值与驱动它的 ValueAnimator：两页内容与位姿同源、一帧一次绘制 */
    private var currentPose = PagePose()
    private var poseAnimator: ValueAnimator? = null
    private var loadToken = 0
    private var colorFilterCache: ColorFilter? = null
    private var scrollAdapter: ScrollPageAdapter? = null
    private val prefetchQueued = AtomicBoolean(false)

    /**
     * 图片内容提交闸门。
     *
     * 「图片来回闪」和动画位姿无关，是内容被多条路径反复替换：翻页动画里
     * 增强结果硬切、提交时重复贴同一张、取消拖拽又重新解码把增强图换回原图。
     * 这里约定：动画 / 拖拽期间绝不碰 imgPage 的 drawable，迟到的结果先寄存，
     * 等画面静止再补；且用 tag 记录当前贴图，重复贴同一张直接跳过。
     */
    private var pendingShowBmp: Bitmap? = null
    private var pendingShowIndex = -1

    private var bookId = ""
    private var bookName = ""
    private var bookType = ""
    private var bookSize = 0L
    private var localUri: String? = null
    private var remoteUrl: String? = null
    private var remoteAuth: AuthCredentials? = null
    /** OPDS 页流模板（Komga / OPDS-PSE）与其总页数 */
    private var pseUrl: String? = null
    private var pseCount = 0

    /** 本次打开是否真的走通了 Range 流式阅读 */
    @Volatile
    private var streaming = false

    /** 本次打开是否走 OPDS 逐页流式（不需要 Range） */
    @Volatile
    private var pageStreaming = false

    private var lastEnhanceKey = ""

    /** 书籍标识：参与增强缓存 key，避免 A 书的增强结果被 B 书命中（串台） */
    private var bookKey = ""

    // ---------- 跟手翻页状态 ----------
    private var dragActive = false
    private var dragDir = 0            // 1 = 下一页，-1 = 上一页
    private var dragNeighbor = -1
    private var dragNeighborBmp: Bitmap? = null
    /** 相邻页未增强的原图：拖拽提交后沿用给画质增强页做 Before，不必重新解码 */
    private var dragNeighborRaw: Bitmap? = null
    private var dragDx = 0f
    private var dragWidth = 1f
    private var dragEnterSign = 1
    /** 本次拖拽按下的高度比例；flip 据此决定卷页从屏幕上方还是下方起角 */
    private var dragAnchorY = 0.5f
    /** 点击翻页时按下的高度：点上半屏与下半屏也会得到不同的卷页起角 */
    private var clickFlipAnchorY = 0.5f
    /**
     * 相邻页位图是否已就位。参考 ViewPager2 的离屏预加载模型：拖拽开始前两页的
     * 内容就必须确定，之后每帧只改属性、绝不换 bitmap。就位前画面保持当前页静止，
     * 不再用「当前页」给上层占位——那正是换图瞬间闪屏、fade/flip 双重叠加的根因。
     */
    private var dragReady = false
    /** 松手后正在播收尾动画，期间迟到的解码回调只能记录位图，不得再摆位姿抢帧 */
    private var dragSettling = false
    /** 起手那一刻的当前页，整个会话内「下层」恒为它 */
    private var dragBaseBmp: Bitmap? = null
    /** 解码比手指慢很多时，用一段短动画补上已滑过的距离，不瞬间跳到目标页 */
    private var dragCatchUp = false
    private var dragToken = 0

    // ---------- 双页翻页（翻半页）状态 ----------
    /** 双页 flip 翻页进行中：动画期间用单页渲染，结束切回拼图 */
    private var spreadFlipActive = false
    /** spread 翻页目标拼图（动画结束要贴回屏幕的拼图位图） */
    private var spreadTargetBmp: Bitmap? = null
    /** 双页 flip 跟手拖拽：四张单页已就位，可跟手半页卷页 */
    private var spreadDragReady = false
    /** 双页 flip 跟手拖拽的四张单页页号（fixed/old/back/under） */
    private var spreadDragPages: IntArray? = null
    /** 封面(0)↔正文的边界拖拽：单页封面与双页拼图之间切换，走整页 slide 而非半页卷页 */
    private var coverEdgeDrag = false

    /**
     * 跟手翻页的触控平滑参数。手指不可能绝对稳定，触摸屏在按住不动时仍会报
     * 1~2px 噪声；旧实现把原始 dx 每帧 1:1 写进 translationX，画面就一直颤。
     * 这里对位移做一阶低通（大位移直通以保跟手），再加一个不重绘的死区。
     */
    private var dragSmoothDx = 0f
    private var dragAppliedDx = 0f
    private var dragStartSlop = 0f
    private var dragFastPx = 0f
    private var dragDeadPx = 0f
    /** 起手时若翻页动画还在跑，就把启动阈值抬高，轻微手抖不该打断动画 */
    private var dragStartedDuringAnim = false

    private val showLoading = Runnable {
        if (!isFinishing && scrollAdapter == null) binding.tvLoading.visibility = View.VISIBLE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)
        Waifu2x.init(this)

        val d = resources.displayMetrics.density
        dragStartSlop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        dragFastPx = 18f * d     // 单帧超过它算「真在翻页」，不做平滑直接跟手
        dragDeadPx = 1.6f * d    // 滤波后变化小于它就不重绘，静止时画面完全不动

        // 阅读器始终沉浸：隐藏状态栏（通知栏）与导航栏（小白条），内容铺满全屏
        enterImmersive()

        if (!readIntent()) return
        bookKey = (remoteUrl ?: localUri ?: bookId).ifBlank { bookId }

        lastEnhanceKey = enhanceKey()
        binding.tvBookTitle.text = bookName
        applyReaderBg()
        applyFitMode()
        binding.btnBack.setOnClickListener { finish() }

        // 返回键分级：先收设置面板 → 再恢复工具栏 → 最后才退出阅读器
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    binding.panelAdjust.visibility == View.VISIBLE -> togglePanel()
                    !barsVisible -> toggleBars()
                    else -> finish()
                }
            }
        })

        // 本地书也提供「⋯」入口（画质增强 / 书签列表对两类书同样适用）
        binding.btnShelf.visibility = View.VISIBLE
        binding.btnShelf.setOnClickListener { showShelfMenu() }
        binding.btnBookmark.setOnClickListener {
            val added = BookStore.toggleBookmark(this, bookId, current)
            updateBookmarkButton()
            Toast.makeText(this, if (added) "已添加书签：第 ${current + 1} 页" else "已移除书签", Toast.LENGTH_SHORT).show()
        }
        updateBookmarkButton()
        applyTopBarCompact()
        binding.btnBookmarkList.setOnClickListener { showBookmarkList() }
        binding.btnReaderSettings.setOnClickListener { togglePanel() }

        binding.seekPage.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                // 拖动时只即时刷新页码；重解码 / 远端请求 / 进度写盘等松手再做，
                // 避免每个 progress 变化都排一次解码任务导致拖动卡顿
                if (fromUser) updatePageLabel(p)
            }
            override fun onStartTrackingTouch(sb: SeekBar) {}
            override fun onStopTrackingTouch(sb: SeekBar) {
                val p = sb.progress
                if (scrollAdapter != null) scrollAdapter?.scrollTo(p) else showPage(p, animate = false)
            }
        })

        // 动画进行中也接受点击：快速连点必须每一次都算数，不能被 animating 挡掉
        binding.imgPage.onTapZone = { zone, anchorY ->
            if (!dragActive) {
                clickFlipAnchorY = anchorY.coerceIn(0f, 1f)
                onZone(zone)
            }
        }
        binding.imgPage.onPageDrag = { dx, phase, velocityX, anchorY ->
            onPageDrag(dx, phase, velocityX, anchorY)
        }
        bindPanelRows()

        applyFilter()
        fillPanel()
        openBook()
    }

    private fun enhanceKey(): String = listOf(
        BookStore.enhanceMode(this), BookStore.imageAdjust(this),
        BookStore.autoCrop(this), BookStore.waifuPreset(this), BookStore.animePreset(this),
    ).joinToString("|")

    private var enhancePageOpened = false

    /**
     * 从画质增强页返回：档位/预设可能已变化，且预览页会作废旧任务，
     * 所以一律重绘当前页，避免停留在「增强中」或显示别的样张结果。
     */
    override fun onResume() {
        super.onResume()
        enterImmersive()
        val now = enhanceKey()
        val changed = lastEnhanceKey.isNotEmpty() && now != lastEnhanceKey
        lastEnhanceKey = now
        if (enhancePageOpened || changed) {
            enhancePageOpened = false
            if (source != null) {
                refreshImages()
                fillPanel()
            }
        }
    }

    /**
     * 阅读器自己处理横竖屏（不重建 Activity），尺寸变了之后必须手工重算：
     * 图片矩阵按新视口重新适配、滚动模式换解码宽度、设置面板重算限高。
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        binding.root.post {
            if (isFinishing) return@post
            if (dragActive) cancelDragImmediate()
            // 解码宽度变了：旧尺寸的增强结果不能再拿来放大显示（会突然发糊）
            EnhanceRenderer.invalidate()
            applyFitMode()
            binding.imgPage.resetMatrix()
            pageCache?.clear()
            cacheCenter = -1
            scrollAdapter?.updateWidth(resources.displayMetrics.widthPixels)
            applyTopBarCompact()
            if (binding.panelAdjust.visibility == View.VISIBLE) limitPanelHeight()
            if (scrollAdapter == null) showPage(current, animate = false)
        }
    }

    /** 记住刚看过的那一页，供设置页进入画质增强时取真实样张 */
    override fun onPause() {
        super.onPause()
        if (!localUri.isNullOrBlank() || !remoteUrl.isNullOrBlank()) {
            BookStore.setLastRead(this, currentSample())
        }
    }

    /** 读取启动参数：本地书籍（uri）或远端流式书籍（remoteUrl + 认证） */
    private fun readIntent(): Boolean {
        val remote = intent.getStringExtra("remoteUrl")
        val uriStr = intent.getStringExtra("uri")
        if (remote.isNullOrBlank() && uriStr.isNullOrBlank()) {
            finish()
            return false
        }
        if (!remote.isNullOrBlank()) {
            remoteUrl = remote
            bookType = intent.getStringExtra("type") ?: "zip"
            bookName = intent.getStringExtra("name") ?: "远端文件"
            bookSize = intent.getLongExtra("size", 0)
            remoteAuth = AuthCredentials(
                intent.getStringExtra("user") ?: "",
                intent.getStringExtra("pass") ?: "",
            )
            bookId = remote.hashCode().toLong().toString()
            pseUrl = intent.getStringExtra("pseUrl")?.takeIf { it.isNotBlank() }
            pseCount = intent.getIntExtra("pseCount", 0)
        } else {
            val b = BookStore.books(this).firstOrNull { it.uri == uriStr } ?: run {
                finish()
                return false
            }
            bookId = b.id
            bookType = b.type
            bookName = b.name
            bookSize = b.size
            if (b.isRemote) {
                // 从书架打开远端书：仍按远端处理，否则会误当成本地文件去复制
                remoteUrl = b.uri
                remoteAuth = AuthCredentials(b.user, b.pass)
                pseUrl = b.pseUrl.ifBlank { null }
                pseCount = b.pseCount
            } else {
                localUri = b.uri
            }
        }
        return true
    }

    private fun onZone(zone: Int) {
        if (scrollAdapter != null) return
        // 设置面板浮在页面右侧，展开时任意分区的点击都先理解为「收起面板」：
        // 否则点右侧会误碰到设置行、点中间会把整条工具栏一起隐藏
        if (binding.panelAdjust.visibility == View.VISIBLE) {
            togglePanel()
            return
        }
        val mode = BookStore.readMode(this)
        val rtl = ReadModes.isRtl(mode)
        // zone 0=左侧点击、2=右侧点击；ltr 时左侧后退/右侧前进，rtl 相反
        val forward = if (rtl) zone == 0 else zone == 2
        when (zone) {
            0, 2 -> showPage(nextPage(target, forward))
            else -> toggleBars()
        }
    }

    /**
     * 翻一页后的目标页号。双页模式：封面(index 0)单独占一屏，正文从 index 1 开始
     * 两两配对(1-2、3-4…)，所以前进 0→1、1→3、3→5，后退 1→0、3→1、5→3。
     * 已在边界（封面再后退 / 末页再前进）时返回 -1 表示无法翻页，调用方据此拦截。
     */
    private fun nextPage(cur: Int, forward: Boolean): Int =
        if (ReadModes.isDouble(BookStore.readMode(this))) {
            if (forward) {
                if (cur <= 0) 1 else cur + 2
            } else {
                when {
                    cur <= 0 -> -1   // 封面首页，不能再后退
                    cur == 1 -> 0    // 正文第一对退回封面
                    else -> cur - 2
                }
            }
        } else {
            cur + if (forward) 1 else -1
        }

    // ---------- 二级面板 / 三级菜单 ----------

    private fun bindPanelRows() {
        binding.rowReadMode.setOnClickListener {
            OptionDialogs.showAt(
                this, binding.rowReadMode, "阅读方向",
                ReadModes.keys, ReadModes.labels, BookStore.readMode(this)
            ) { key ->
                BookStore.setReadMode(this, key)
                applyReadMode()
            }
        }
        binding.rowFilter.setOnClickListener {
            OptionDialogs.showAt(
                this, binding.rowFilter, "图片滤镜",
                PageFilters.keys, PageFilters.labels, BookStore.filter(this)
            ) { key ->
                BookStore.setFilter(this, key)
                applyFilter()
                fillPanel()
            }
        }
        binding.rowAnim.setOnClickListener {
            OptionDialogs.showAt(
                this, binding.rowAnim, "翻页动画", PageAnims.keys,
                PageAnims.keys.map { PageAnims.label(it) }, BookStore.pageAnim(this)
            ) { key ->
                BookStore.setPageAnim(this, key)
                fillPanel()
            }
        }
        binding.rowScaleMode.setOnClickListener {
            ScaleModes.showDialog(this, BookStore.scaleMode(this), binding.rowScaleMode) { key ->
                BookStore.setScaleMode(this, key)
                applyFitMode()
                fillPanel()
            }
        }
        // 画质增强改为独立的一页：带分割线对比预览 + Anime4K / Waifu2x 档位
        binding.rowEnhance.setOnClickListener { openEnhancePage() }
        binding.rowBg.setOnClickListener {
            ReaderBgs.showDialog(this, BookStore.readerBg(this), binding.rowBg) { key ->
                BookStore.setReaderBg(this, key)
                applyReaderBg()
                fillPanel()
            }
        }
    }

    private fun openEnhancePage() {
        enhancePageOpened = true
        BookStore.setLastRead(this, currentSample())
        // 传原始页而不是 currentBmp（后者可能已被增强结果替换），保证左半边是原图
        EnhanceActivity.open(this, rawBmp)
    }

    private fun currentSample(): SampleBook = SampleBook(
        uri = remoteUrl ?: localUri ?: "",
        name = bookName,
        size = bookSize,
        type = bookType,
        user = remoteAuth?.user ?: "",
        pass = remoteAuth?.pass ?: "",
        page = current,
        pseUrl = pseUrl ?: "",
        pseCount = pseCount,
    )

    private fun togglePanel() {
        val open = binding.panelAdjust.visibility != View.VISIBLE
        binding.panelAdjust.animate().cancel()
        binding.panelAdjust.visibility = if (open) View.VISIBLE else View.GONE
        if (open) {
            fillPanel()
            // 展开时从齿轮一侧轻微上浮淡入，不要整块面板「啪」地一下出现
            binding.panelAdjust.alpha = 0f
            binding.panelAdjust.translationY = 16f
            binding.panelAdjust.animate().alpha(1f).translationY(0f)
                .setDuration(190L).setInterpolator(DecelerateInterpolator()).start()
            binding.panelAdjust.post { limitPanelHeight() }
        } else {
            binding.panelAdjust.alpha = 1f
            binding.panelAdjust.translationY = 0f
        }
    }

    /** 面板行数较多，在矮屏上限制高度并允许内部滚动，避免顶到状态栏 */
    private fun limitPanelHeight() {
        // 先还原成自适应，否则从竖屏转到横屏时会沿用竖屏写死的高度
        val lp = binding.panelAdjust.layoutParams
        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
        binding.panelAdjust.layoutParams = lp
        binding.panelAdjust.post {
            if (isFinishing) return@post
            val maxH = (resources.displayMetrics.heightPixels * 0.62f).toInt()
            if (binding.panelAdjust.height > maxH) {
                val p = binding.panelAdjust.layoutParams
                p.height = maxH
                binding.panelAdjust.layoutParams = p
            }
        }
    }

    private fun fillPanel() {
        binding.tvReadMode.text = ReadModes.label(BookStore.readMode(this))
        binding.tvFilter.text = PageFilters.label(BookStore.filter(this))
        binding.tvAnim.text = PageAnims.label(BookStore.pageAnim(this))
        binding.tvScaleMode.text = ScaleModes.label(BookStore.scaleMode(this))
        binding.tvEnhance.text = BookStore.enhanceSummary(this)
        binding.tvBg.text = ReaderBgs.label(BookStore.readerBg(this))
    }

    private fun applyFitMode() {
        val mode = BookStore.scaleMode(this)
        binding.imgPage.fitMode = mode
    }

    private fun applyReaderBg() {
        val key = BookStore.readerBg(this)
        val color = ReaderBgs.color(key)
        if (key == ReaderBgs.PAPER) {
            binding.readerRoot.background = ReaderBgs.texture(this)
        } else {
            binding.readerRoot.setBackgroundColor(color)
        }
        // 两层各自铺满同一底色：上层恒不透明，底层旧页在动画收尾 / 增强替换时
        // 的任何变化都不会从图片留边透出来（覆盖、滑动档「交替闪」的根因）。
        binding.imgPage.pageBackgroundColor = color
        // 挖孔状态栏 / 底部导航栏跟随阅读背景色（默认黑色背景 → 状态栏也是黑色），
        // 状态栏图标的明暗按背景亮度自动取，保证在黑底/白底下都看得清
        window.statusBarColor = color
        window.navigationBarColor = color
        val dark = android.graphics.Color.luminance(color) < 0.5f
        WindowCompat.getInsetsController(window, binding.root).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }

    /**
     * 阅读沉浸式：隐藏系统状态栏（通知栏）与导航栏（小白条）。
     * 顶部工具栏 / 底部进度条由阅读器自绘承载，点按屏幕中间唤出/隐藏，
     * 与系统栏是否显示解耦 —— 系统栏始终保持隐藏，避免手势唤回小白条遮挡内容。
     */
    private fun enterImmersive() {
        val controller = WindowCompat.getInsetsController(window, binding.root)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    /** 画质相关设置变化：作废缓存，分页模式重新解码当前页，滚动模式清空缓存重绘 */
    private fun refreshImages() {
        ui.removeCallbacks(showLoading)
        binding.tvEnhanceState.visibility = View.GONE
        EnhanceRenderer.invalidate()
        if (scrollAdapter != null) scrollAdapter?.invalidate()
        else showPage(current, animate = false)
    }

    /**
     * 右上角「⋯」对本地书 / 远端书都可用，只有远端书显示书架操作；
     * 去掉与右下角齿轮完全重复的「阅读设置」，菜单只放书相关动作。
     */
    private fun showShelfMenu() {
        val url = remoteUrl
        val inShelf = url != null && BookStore.books(this).any { it.uri == url }
        val labels = mutableListOf<String>()
        val codes = mutableListOf<Int>()
        if (url != null) {
            labels.add(if (inShelf) "从书架移除" else "加入书架")
            codes.add(1)
        }
        labels.add("画质增强与预览")
        codes.add(2)
        labels.add("书签列表")
        codes.add(3)
        OptionDialogs.actionsAt(this, binding.btnShelf, "更多操作", labels) { which ->
            when (codes[which]) {
                1 -> if (inShelf) {
                    BookStore.removeBook(this, url!!)
                    Toast.makeText(this, "已从书架移除", Toast.LENGTH_SHORT).show()
                } else {
                    BookStore.addBooks(
                        this,
                        listOf(
                            Book(
                                id = bookId, uri = url!!, name = bookName,
                                size = bookSize, type = bookType,
                                user = remoteAuth?.user ?: "", pass = remoteAuth?.pass ?: "",
                            )
                        )
                    )
                    Toast.makeText(this, "已加入书架，可在「阅读中」找到", Toast.LENGTH_SHORT).show()
                }
                2 -> openEnhancePage()
                3 -> showBookmarkList()
            }
        }
    }

    /** 窄屏 / 横屏把「书签」收进右上角菜单，给书名留出空间 */
    private fun applyTopBarCompact() {
        val dm = resources.displayMetrics
        val compact = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE ||
            dm.widthPixels < 400f * dm.density
        binding.btnBookmarkList.visibility = if (compact) View.GONE else View.VISIBLE
    }

    /** 按钮文案随当前页书签状态变化，不再永远是含糊的「添加」 */
    private fun updateBookmarkButton() {
        val marked = BookStore.getBookmarks(this, bookId).contains(current)
        binding.btnBookmark.text = if (marked) "★ 已收藏" else "☆ 加书签"
    }

    private fun buildColorFilter(): ColorMatrixColorFilter {
        val cm = ColorMatrix()
        when (BookStore.filter(this)) {
            "gray" -> cm.setSaturation(0f)
            "contrast" -> cm.set(
                floatArrayOf(
                    1.3f, 0f, 0f, 0f, -32f,
                    0f, 1.3f, 0f, 0f, -32f,
                    0f, 0f, 1.3f, 0f, -32f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            "warm" -> cm.set(
                floatArrayOf(
                    1.1f, 0.05f, 0f, 0f, 0f,
                    0f, 1.0f, 0f, 0f, 0f,
                    0f, 0f, 0.85f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            "cool" -> cm.set(
                floatArrayOf(
                    0.85f, 0f, 0f, 0f, 0f,
                    0f, 1.0f, 0f, 0f, 0f,
                    0f, 0f, 1.1f, 0f, 0f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            "bright" -> cm.set(
                floatArrayOf(
                    1.25f, 0f, 0f, 0f, 24f,
                    0f, 1.25f, 0f, 0f, 24f,
                    0f, 0f, 1.25f, 0f, 24f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            "invert" -> {
                val inv = ColorMatrix()
                inv.set(
                    floatArrayOf(
                        -1f, 0f, 0f, 0f, 255f,
                        0f, -1f, 0f, 0f, 255f,
                        0f, 0f, -1f, 0f, 255f,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
                cm.postConcat(inv)
            }
        }
        return ColorMatrixColorFilter(cm)
    }

    private fun applyFilter() {
        colorFilterCache = buildColorFilter()
        binding.imgPage.setPageColorFilter(colorFilterCache)
        if (scrollAdapter != null) binding.rvScroll.adapter?.notifyDataSetChanged()
    }

    private fun showBookmarkList() {
        val marks = BookStore.getBookmarks(this, bookId).sorted()
        if (marks.isEmpty()) {
            Toast.makeText(this, "本书还没有书签", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = marks.map { "第 ${it + 1} 页" }
        // 窄屏 / 横屏下「书签」按钮被收进 ⋯ 菜单，不能用隐藏控件当锚点
        val anchor = if (binding.btnBookmarkList.visibility == View.VISIBLE)
            binding.btnBookmarkList else binding.btnShelf
        OptionDialogs.actionsAt(this, anchor, "书签", labels) { i -> jumpTo(marks[i]) }
    }

    private fun jumpTo(page: Int) {
        if (scrollAdapter != null) scrollAdapter?.scrollTo(page) else showPage(page, animate = false)
    }

    // ---------- 打开 ----------

    private fun openBook() {
        // 换书：彻底作废上一本书残留的增强结果 / 在跑的任务 / 等待回调，
        // 否则旧书第 N 页的位图可能被新书第 N 页命中（用户说的「串台」）。
        EnhanceRenderer.invalidate()
        binding.tvLoading.visibility = View.VISIBLE
        binding.tvLoading.text = if (remoteUrl != null) "正在解析目录…" else "载入中…"
        bg.execute {
            try {
                val src = createSource()
                source = src
                pageCache?.close()
                pageCache = PageCache(src)
                cacheCenter = -1
                val isStream = streaming
                val isPageStream = pageStreaming
                val progress = BookStore.getProgress(this, bookId)
                    .coerceIn(0, (src.pageCount - 1).coerceAtLeast(0))
                main.execute {
                    binding.tvLoading.visibility = View.GONE
                    if (remoteUrl != null) {
                        binding.tvStream.visibility = View.VISIBLE
                        binding.tvStream.text = when {
                            isPageStream -> "页流"
                            isStream -> "流式"
                            else -> "缓存"
                        }
                        binding.tvStream.setTextColor(
                            if (isStream) android.graphics.Color.parseColor("#9BE7A8")
                            else android.graphics.Color.parseColor("#FFC98A")
                        )
                    }
                    binding.seekPage.max = (src.pageCount - 1).coerceAtLeast(0)
                    current = progress
                    target = progress
                    if (ReadModes.isScroll(BookStore.readMode(this))) enterScrollMode()
                    else showPage(progress, animate = false)
                    fillPanel()
                }
            } catch (e: PasswordRequiredException) {
                main.execute {
                    binding.tvLoading.visibility = View.GONE
                    askPassword()
                }
            } catch (e: Exception) {
                main.execute {
                    binding.tvLoading.visibility = View.GONE
                    Toast.makeText(this, "打开失败：${e.message}", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }
    }

    private fun createSource(): PageSource {
        val remote = remoteUrl
        if (remote != null) {
            // 优先页流：Komga 等服务器不支持 Range，但提供 OPDS-PSE 逐页图片端点
            val template = pseUrl
            if (!template.isNullOrBlank()) {
                try {
                    val s = PsePageSource.open(template, remoteAuth, pseCount)
                    streaming = true
                    pageStreaming = true
                    return s
                } catch (e: Exception) {
                    pageStreaming = false
                    main.execute {
                        Toast.makeText(
                            this,
                            "页流不可用，尝试整包读取：${e.message?.take(60) ?: "未知原因"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            val type = when (bookType) {
                "cbz" -> "zip"
                "cbr" -> "rar"
                else -> bookType
            }
            if (type == "zip") {
                try {
                    val s = RemoteZipPageSource.open(remote, remoteAuth)
                    streaming = true
                    return s
                } catch (e: Exception) {
                    // 明确告诉用户为什么退回整包缓存，避免「流式好像没了」这种黑盒体验
                    val reason = e.message?.take(70) ?: e.javaClass.simpleName
                    main.execute {
                        Toast.makeText(this, "流式不可用，改用缓存：$reason", Toast.LENGTH_LONG).show()
                    }
                }
                return openDownloaded(remote, "zip")
            }
            return openDownloaded(remote, type)
        }

        val uri = Uri.parse(localUri)
        return when (bookType) {
            "pdf" -> PdfPageSource(this, uri)
            "folder" -> FolderPageSource(this, uri)
            else -> {
                val f = Archive.localCopy(this, uri, bookName, bookSize)
                ArchivePageSource.open(f, bookType, passwords = BookStore.passwords(this))
            }
        }
    }

    private fun openDownloaded(url: String, type: String): PageSource {
        streaming = false
        main.execute {
            binding.tvLoading.visibility = View.VISIBLE
            binding.tvLoading.text = "正在缓存到本地…"
        }
        val name = (bookName.ifBlank { "remote" }) + "." + type
        val f = RemoteClient.download(url, remoteAuth, cacheDir, name, bookSize)
        return when (type) {
            "pdf" -> PdfPageSource(this, Uri.fromFile(f))
            else -> ArchivePageSource.open(f, type, passwords = BookStore.passwords(this))
        }
    }

    private fun askPassword() {
        val input = DialogInputs.inflate(this, "压缩包密码", isPassword = true)
        AlertDialog.Builder(this)
            .setTitle("需要密码")
            .setView(DialogInputs.wrapped(this, input))
            .setPositiveButton("确定") { _, _ ->
                val pw = input.text.toString()
                if (pw.isNotBlank()) {
                    BookStore.addPassword(this, pw)
                    openBook()
                }
            }
            .setNegativeButton("取消") { _, _ -> finish() }
            .setCancelable(false)
            .show()
    }

    // ---------- 阅读模式切换 ----------

    private fun applyReadMode() {
        // 单页 / 双页 / 滚动切换后解码宽度会变，旧缓存的位图尺寸不再匹配
        pageCache?.clear()
        cacheCenter = -1
        applyFitMode()
        if (ReadModes.isScroll(BookStore.readMode(this))) {
            if (scrollAdapter == null) enterScrollMode()
        } else if (scrollAdapter != null) {
            leaveScrollMode()
        } else {
            showPage(current, animate = false)
        }
        fillPanel()
    }

    private fun enterScrollMode() {
        val src = source ?: return
        ui.removeCallbacks(showLoading)
        binding.tvLoading.visibility = View.GONE
        binding.tvEnhanceState.visibility = View.GONE
        binding.imgPage.visibility = View.GONE
        binding.rvScroll.visibility = View.VISIBLE
        val adapter = ScrollPageAdapter(
            source = src,
            sourceId = bookKey,
            pageCache = pageCache,
            targetWidth = resources.displayMetrics.widthPixels,
            options = { BookStore.enhanceOptions(this) },
            colorFilter = { colorFilterCache },
            onTap = { toggleBars() },
            onPageVisible = { p -> onScrollPageVisible(p) },
        )
        scrollAdapter = adapter
        adapter.attach(binding.rvScroll, current)
        updatePageLabel(current)
    }

    private fun leaveScrollMode() {
        scrollAdapter?.release()
        scrollAdapter = null
        pageCache?.clear()
        cacheCenter = -1
        binding.rvScroll.visibility = View.GONE
        binding.rvScroll.clearOnScrollListeners()
        binding.rvScroll.adapter = null
        binding.imgPage.visibility = View.VISIBLE
        currentBmp = null
        showPage(current, animate = false)
    }

    private fun onScrollPageVisible(page: Int) {
        if (page < 0 || page == current) return
        current = page
        target = page
        BookStore.setProgress(this, bookId, page)
        updatePageLabel(page)
        if (binding.seekPage.progress != page) binding.seekPage.progress = page
    }

    // ---------- 翻页（异步画质增强） ----------

    /** 给某一层贴图，并记住当前内容；重复贴同一张直接跳过。
     *  setImageBitmap 会重建 BitmapDrawable、重算矩阵并触发重绘，重复贴等于
     *  白白多出一次「内容刷新」，在动画帧里就是肉眼可见的一闪。 */
    private fun ZoomImageView.putPage(bmp: Bitmap?) {
        if (tag === bmp) return
        tag = bmp
        setPageBitmap(bmp)
    }

    /** 静止态才允许替换当前页内容；动画 / 拖拽期间先寄存 */
    private fun presentCurrentBitmap(bmp: Bitmap, index: Int) {
        if (index != current || bmp.isRecycled) return
        if (animating || dragActive || dragSettling) {
            pendingShowBmp = bmp
            pendingShowIndex = index
            return
        }
        val old = binding.imgPage.tag as? Bitmap
        if (old === bmp) {
            currentBmp = bmp
            return
        }
        binding.imgPage.putPage(bmp)
        binding.imgPage.setUnderPageBitmap(null)
        currentBmp = bmp
        // 不再做「95ms 从 alpha 0.82 淡入」：在黑白漫画上那一下亮度跳变
        // 本身就是用户看到的闪。自绘层换成原子贴图后，同一帧内完成，
        // 没有 drawable 重建 / 矩阵错帧，也不需要任何动画去遮。
    }

    /** 各段收尾统一在这里把寄存的图片补上，调用点必须已经更新完 current */
    private fun flushPendingBitmap() {
        val b = pendingShowBmp ?: return
        val i = pendingShowIndex
        pendingShowBmp = null
        pendingShowIndex = -1
        if (i == current && !b.isRecycled) presentCurrentBitmap(b, i)
    }

    private fun updatePageLabel(index: Int) {
        val count = source?.pageCount ?: 0
        val double = ReadModes.isDouble(BookStore.readMode(this))
        // 封面(index 0)单独占一屏显示单页页码；正文配对(index 1=第2-3页、3=第4-5页…)
        val last = when {
            double && index == 0 -> index + 1
            double && index + 1 < count -> index + 2
            else -> index + 1
        }
        binding.tvPageNum.text = if (last != index + 1) "${index + 1}-$last / $count" else "${index + 1} / $count"
    }

    private fun showPage(index: Int, animate: Boolean = true, reuse: Bitmap? = null) {
        val src = source ?: return
        if (dragActive) return
        // 双页模式：封面(index 0)单独占一屏，正文从 index 1 开始两两配对(1-2、3-4…)。
        // 单页切双页、进度条拖到任意页时，把目标页对齐到「0 或最近的奇数起始页」，
        // 避免出现「2-3」这类错位配对，也避免后退得到 -1 越界回不到第一页。
        val double = ReadModes.isDouble(BookStore.readMode(this))
        val page = if (double) {
            if (index <= 0) 0 else ((index - 1) / 2) * 2 + 1
        } else index
        if (page < 0 || page >= src.pageCount) return
        val cache = pageCache
        // 跳页（拖进度条、书签跳转）：旧窗口的页已经用不上，清掉后围绕新位置重新缓存
        val jump = cacheCenter >= 0 && abs(page - cacheCenter) > 6
        if (jump) cache?.clear()
        cacheCenter = page
        val from = target
        target = page
        current = page
        // 页码 / 进度条 / 阅读进度立刻跟上点击，不等位图解码（需求：页面数要跟上）
        updatePageLabel(page)
        updateBookmarkButton()
        if (binding.seekPage.progress != page) binding.seekPage.progress = page
        BookStore.setProgress(this, bookId, page)

        val token = ++loadToken
        // 新页已经接管：上一页寄存的增强结果一律作废，绝不能贴到新页上
        pendingShowBmp = null
        pendingShowIndex = -1
        // 快速连点：还没开始解码的旧页任务直接丢弃，不让它们堵住最新一页
        pageExec.queue.clear()
        val screenW = resources.displayMetrics.widthPixels
        val mode = BookStore.readMode(this)
        val rtl = ReadModes.isRtl(mode)
        val reqWidth = if (double) (screenW * 0.75f).toInt() else screenW
        val opts = BookStore.enhanceOptions(this)
        val tag = "p:$mode|$bookKey"
        val key = EnhanceRenderer.key(page, opts, tag, reqWidth)
        val cached = EnhanceRenderer.cached(key)
        EnhanceRenderer.setWindow(page - 1..page + 3)

        if (reuse != null) {
            // 跟手翻页提交：目标页位图已经在屏幕上（finishDragCommit 已贴好并归位）。
            // 这里只登记状态，绝不再 applyPage —— 旧实现会再 setImageBitmap 一次，
            // 重算矩阵、多一帧内容刷新，肉眼就是「提交完又闪一下」。
            ui.removeCallbacks(showLoading)
            binding.tvLoading.visibility = View.GONE
            binding.tvEnhanceState.visibility = View.GONE
            currentBmp = reuse
            rawBmp = dragNeighborRaw ?: reuse
            // 拖拽用的可能是未增强的原图：结果已算好就在静止态补一次替换；
            // 还没算好就挂回调等它，仍然走闸门，不会在动画里硬切。
            if (cached != null && cached !== reuse) {
                presentCurrentBitmap(cached, page)
            } else if (cached == null && EnhanceRenderer.needs(opts)) {
                // 只拿未增强的原图做输入；拿增强结果再增强一次会让画面变糊
                dragNeighborRaw?.let { raw ->
                    EnhanceRenderer.submit(key, page, raw, opts) { out ->
                        ui.post {
                            if (token == loadToken && !isFinishing && scrollAdapter == null &&
                                out != null && !out.isRecycled
                            ) presentCurrentBitmap(out, page)
                        }
                    }
                }
            }
            cache?.setWindow(page, reqWidth)
            prefetchEnhance(page, opts, mode)
            flushPendingBitmap()
            return
        }

        if (remoteUrl != null) {
            binding.tvLoading.text = "载入第 ${page + 1} 页…"
            ui.removeCallbacks(showLoading)
            ui.postDelayed(showLoading, 220)
        }
        pageExec.execute decode@{
            if (token != loadToken) return@decode
            val prepared = decodeComposite(
                src, cache, page, reqWidth, double, rtl, opts,
                cancelled = { token != loadToken },
            )
            main.execute apply@{
                if (token != loadToken || isFinishing || scrollAdapter != null || dragActive) return@apply
                ui.removeCallbacks(showLoading)
                binding.tvLoading.visibility = View.GONE
                if (prepared == null) {
                    Toast.makeText(this, "这一页读取失败", Toast.LENGTH_SHORT).show()
                    return@apply
                }
                // 先立刻显示原图（或已经算好的增强结果），翻页绝不等待 GPU / AI
                rawBmp = prepared
                applyPage(from, page, cached ?: prepared, animate)

                if (cached == null && EnhanceRenderer.needs(opts)) {
                    binding.tvEnhanceState.visibility = View.VISIBLE
                    binding.tvEnhanceState.text = if (opts.mode == EnhanceModes.WAIFU2X ||
                        opts.mode == EnhanceModes.LIGHT
                    )
                        "AI 超分中…" else "画质增强中…"
                    val submitted = EnhanceRenderer.submit(key, page, prepared, opts) { out ->
                        ui.post {
                            if (token != loadToken || isFinishing || scrollAdapter != null) return@post
                            binding.tvEnhanceState.visibility = View.GONE
                            // 走统一闸门：翻页动画 / 跟手拖拽期间只寄存，等画面静止
                            // 再替换。旧实现在动画中直接 setImageBitmap，原图被硬切成
                            // 增强图（尺寸与亮度差异明显），就是「动画没问题但图片闪」。
                            if (out != null && !out.isRecycled) presentCurrentBitmap(out, page)
                        }
                    }
                    // 被队列限流或已有同页任务在跑：保持原图，别把「增强中」挂在那
                    if (!submitted) binding.tvEnhanceState.visibility = View.GONE
                } else {
                    binding.tvEnhanceState.visibility = View.GONE
                }
            }
            // 以当前页为中心，向后 12 页 / 向前 12 页异步预取；旧队列会被自动清掉
            if (token == loadToken) {
                cache?.setWindow(page, reqWidth)
                prefetchEnhance(page, opts, mode)
            }
        }
    }

    /**
     * 只解码 + 切白边，不做耗时增强，用于「立即显示」以及作为增强任务的输入。
     * 单次 BitmapFactory 解码不可中断，但每个耗时阶段之间都检查取消标记：
     * 快速连点时，作废旧页不会继续做切白边、第二页解码和双页拼接。
     */
    private fun decodeComposite(
        src: PageSource,
        cache: PageCache?,
        index: Int,
        reqWidth: Int,
        double: Boolean,
        rtl: Boolean,
        opts: EnhanceOptions,
        cancelled: () -> Boolean = { false },
    ): Bitmap? {
        if (cancelled()) return null
        val first = runCatching {
            cache?.get(index, reqWidth) ?: src.loadPage(index, reqWidth)
        }.getOrNull() ?: return null
        if (cancelled()) return null
        val p1 = ImageProcessor.prepare(first, opts)
        if (cancelled()) return null
        // 封面(index 0)在双页模式下单独占一屏，不与第 2 页拼双页
        val second = if (double && index != 0) {
            if (index + 1 < src.pageCount) {
                runCatching {
                    cache?.get(index + 1, reqWidth) ?: src.loadPage(index + 1, reqWidth)
                }.getOrNull()?.let { ImageProcessor.prepare(it, opts) }
            } else {
                // 末页只剩一页：用「书尾」占位页补成双页，保持双页布局不塌成单页
                makeEndpaper(p1.width, p1.height)
            }
        } else null
        if (cancelled()) return null
        return if (second != null) composeDouble(p1, second, rtl) else p1
    }

    /**
     * 静止时把前后相邻页的增强结果提前算好。翻页时 cached() 直接命中，
     * 就不会再出现「先显示原图、几百毫秒后突然换成增强图」的内容跳变。
     * 只在队列有空位时做，绝不把整本排进队列。
     */
    private fun prefetchEnhance(center: Int, opts: EnhanceOptions, mode: String) {
        val src = source ?: return
        if (!EnhanceRenderer.needs(opts)) return
        if (EnhanceRenderer.pendingCount() >= 3) return
        if (!prefetchQueued.compareAndSet(false, true)) return
        val double = ReadModes.isDouble(mode)
        val rtl = ReadModes.isRtl(mode)
        val reqWidth = if (double)
            (resources.displayMetrics.widthPixels * 0.75f).toInt()
        else resources.displayMetrics.widthPixels
        // 双页模式前进/后退的目标页号（封面 0↔正文 1 特殊，其余 ±2）；单页 ±1；
        // 边界处返回 -1 由下方 `n !in 0 until pageCount` 拦截
        val fwd = if (double) (if (center <= 0) 1 else center + 2) else center + 1
        val bwd = if (double) {
            when {
                center <= 0 -> -1
                center == 1 -> 0
                else -> center - 2
            }
        } else center - 1
        bg.execute {
            try {
                for (n in intArrayOf(fwd, bwd)) {
                    if (n !in 0 until src.pageCount) continue
                    val key = EnhanceRenderer.key(n, opts, "p:$mode|$bookKey", reqWidth)
                    if (EnhanceRenderer.cached(key) != null) continue
                    val prepared = decodeComposite(
                        src, pageCache, n, reqWidth, double, rtl, opts,
                    ) ?: continue
                    EnhanceRenderer.submit(key, n, prepared, opts, null)
                }
            } finally {
                prefetchQueued.set(false)
            }
        }
    }

    /** 双页拼接：右开时较晚的一页放左边，符合日漫翻页顺序 */
    private fun composeDouble(first: Bitmap, second: Bitmap, rtl: Boolean): Bitmap {
        val left = if (rtl) second else first
        val right = if (rtl) first else second
        val w = left.width + right.width
        val h = maxOf(left.height, right.height)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(ReaderBgs.color(BookStore.readerBg(this)))
        c.drawBitmap(left, 0f, (h - left.height) / 2f, null)
        c.drawBitmap(right, left.width.toFloat(), (h - right.height) / 2f, null)
        return out
    }

    /**
     * 双页模式下末页只剩一页时，补在右边的「书尾」占位页：与真实单页等尺寸的
     * 拟物纸面（噪点纹理 + 左侧书脊阴影 + 居中提示文字），让它像一张真实的纸，
     * 且作为普通单页参与翻页动画，不闪、不跳。
     */
    private fun makeEndpaper(width: Int, height: Int): Bitmap {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        // 纸面底色：跟随当前阅读背景色，和真实页视觉一致
        val base = ReaderBgs.color(BookStore.readerBg(this))
        c.drawColor(base)
        // 纸张噪点：复用与 ReaderBgs.texture 一致的随机噪点，弱化纯色的「假」
        val rnd = java.util.Random(20261115L)
        val p = android.graphics.Paint().apply { isAntiAlias = true }
        val npx = w / 96 + 1
        val npy = h / 96 + 1
        for (gy in 0 until npy) {
            for (gx in 0 until npx) {
                val n = rnd.nextInt(15) - 7
                val px = gx * 96
                val py = gy * 96
                p.color = android.graphics.Color.argb(
                    (14 + rnd.nextInt(12)).coerceAtMost(26),
                    0, 0, 0,
                )
                c.drawRect(
                    px.toFloat(), py.toFloat(),
                    (px + 96).toFloat().coerceAtMost(w.toFloat()),
                    (py + 96).toFloat().coerceAtMost(h.toFloat()), p,
                )
            }
        }
        // 左侧书脊阴影：占位页在右半，书脊贴左缘，向页面内淡出
        val shW = (w * 0.16f).coerceAtLeast(24f)
        val sh = android.graphics.LinearGradient(
            0f, 0f, shW, 0f,
            android.graphics.Color.argb(64, 0, 0, 0),
            android.graphics.Color.TRANSPARENT,
            android.graphics.Shader.TileMode.CLAMP,
        )
        val shPaint = android.graphics.Paint().apply {
            shader = sh
            isAntiAlias = true
        }
        c.drawRect(0f, 0f, shW, h.toFloat(), shPaint)
        // 居中提示文字
        val label = "（完）"
        val fontSize = (h * 0.045f).coerceIn(24f, 64f)
        val textPaint = android.graphics.Paint().apply {
            isAntiAlias = true
            color = android.graphics.Color.argb(110, 120, 110, 96)
            textSize = fontSize
            textAlign = android.graphics.Paint.Align.CENTER
        }
        val ty = h / 2f - (textPaint.ascent() + textPaint.descent()) / 2f
        c.drawText(label, w / 2f, ty, textPaint)
        return out
    }

    private fun applyPage(from: Int, index: Int, bmp: Bitmap?, animate: Boolean) {
        if (bmp == null) return
        current = index
        updatePageLabel(index)
        if (binding.seekPage.progress != index) binding.seekPage.progress = index
        BookStore.setProgress(this, bookId, index)

        // tag 就是 imgPage 当前真正显示的位图，比 currentBmp 更可靠
        // （增强结果可能还在寄存队列里，currentBmp 领先于屏幕）
        val old = binding.imgPage.tag as? Bitmap ?: currentBmp
        val mode = BookStore.pageAnim(this)
        // 中途翻页：先记下上一段动画跑到的位姿，同向连点时从那里接力
        val mid = if (animating) currentPose else null
        cancelPageAnims()
        animating = false
        resetTransforms()

        if (old == null || old === bmp || !animate || mode == "none") {
            binding.imgPage.setUnderPageBitmap(null)
            binding.imgPage.putPage(bmp)
            currentBmp = bmp
            return
        }

        // 双页 + flip：翻页动画只翻半页（前进翻右页 / 后退翻左页），
        // 用四张单页渲染，动画结束再切回完整拼图 —— 避免「整张拼图一起翻」像纸丢掉。
        // 封面(0)↔正文的边界翻页是单页封面与双页拼图之间切换，半页几何不适用，
        // 退化为整页 slide 平滑过渡（下方通用两层动画里 mode 被替换成 slide）。
        if (mode == "flip" && ReadModes.isDouble(BookStore.readMode(this))) {
            val coverEdge = from == 0 || index == 0
            if (!coverEdge) {
                startFlipSpread(from, index, old, bmp)
                return
            }
        }

        // 两层角色恒定：下层 = 当前页，上层 = 目标页（与拖拽阶段完全一致）
        // putPage 会跳过重复贴：同一张图在连续两次收尾里不会再触发一次重绘
        binding.imgPage.setUnderPageBitmap(old)
        binding.imgPage.putPage(bmp)
        currentBmp = bmp

        val rtl = ReadModes.isRtl(BookStore.readMode(this))
        val forward = index >= from
        val enterSign = if (forward) (if (rtl) -1 else 1) else (if (rtl) 1 else -1)
        val w = binding.root.width.toFloat().coerceAtLeast(1f)
        val h = binding.root.height.toFloat().coerceAtLeast(1f)
        // 封面边界翻页：单页↔双页拼图尺寸差异大，用 slide 平移而非半页卷页
        val coverEdge = mode == "flip" && ReadModes.isDouble(BookStore.readMode(this)) &&
            (from == 0 || index == 0)
        val effMode = if (coverEdge) "slide" else mode
        val duration = when {
            mid != null && mode == "flip" -> 240L
            mid != null -> 165L
            mode == "flip" -> 430L
            else -> 230L
        }

        var start = poseFor(effMode, 0f, enterSign, w, h, clickFlipAnchorY)
        if (mid != null && lastEnterSign == enterSign) {
            // 同方向连点：新页从上一段动画当前位置接着走，不弹回屏幕边缘。
            // alpha / rotationY 也必须一起接力：fade 档旧实现会突然从 alpha=0
            // 重新淡入、flip 档会突然弹回 72°，看起来就是画面闪一下。
            start = start.copy(
                pageX = mid.pageX.coerceIn(-w, w),
                pageAlpha = mid.pageAlpha.coerceIn(0f, 1f),
                pageRotY = mid.pageRotY,
                flipProgress = if (mode == "flip") mid.flipProgress.coerceIn(0f, 1f) else -1f,
            )
        }
        applyPose(start)
        animating = true
        animateToPose(poseFor(effMode, 1f, enterSign, w, h, clickFlipAnchorY), duration)
        scheduleAnimEnd(duration) { finishAnim() }
        lastEnterSign = enterSign
    }

    /** 双页 flip 翻页：只翻半页。from=原拼图起始页，index=目标拼图起始页，old/bmp 为两张拼图 */
    private fun startFlipSpread(from: Int, index: Int, old: Bitmap, targetBmp: Bitmap) {
        val src = source ?: return
        val rtl = ReadModes.isRtl(BookStore.readMode(this))
        val forward = index >= from
        val enterSign = if (forward) (if (rtl) -1 else 1) else (if (rtl) 1 else -1)
        val pages = spreadPageIndices(from, index, forward)

        val w = binding.root.width.toFloat().coerceAtLeast(1f)
        val h = binding.root.height.toFloat().coerceAtLeast(1f)

        // 边界（首页/末页奇数页导致背/底页越界）：退化回整张拼图翻，保证不闪不崩
        if (pages == null) {
            binding.imgPage.setUnderPageBitmap(old)
            binding.imgPage.putPage(targetBmp)
            currentBmp = targetBmp
            applyPose(poseFor("flip", 0f, enterSign, w, h, clickFlipAnchorY))
            animating = true
            animateToPose(poseFor("flip", 1f, enterSign, w, h, clickFlipAnchorY), 430L)
            scheduleAnimEnd(430L) { finishAnim() }
            lastEnterSign = enterSign
            return
        }

        val reqWidth = (resources.displayMetrics.widthPixels * 0.75f).toInt()
        val opts = BookStore.enhanceOptions(this)
        val token = ++loadToken
        spreadFlipActive = true
        spreadTargetBmp = targetBmp
        val spread = enterSign // 1=翻右半，-1=翻左半

        bg.execute {
            if (token != loadToken) return@execute
            // old（pages[1]）永远是真实页，作为占位页的尺寸参考
            val refIdx = pages[1]
            // 快速连点：每解码一页就检查一次 token，一旦发现已被更新的翻页
            // 作废旧任务立刻中断，不再把剩下几页解码完，尽快把单线程 bg 让给
            // 最新翻页 —— 否则连点 N 次，前 N-1 次都要完整解码 4 页才轮到最新的。
            val fixed = loadSpreadPage(pages[0], refIdx, reqWidth, opts)
            if (token != loadToken) return@execute
            val oldB = loadSpreadPage(pages[1], refIdx, reqWidth, opts)
            if (token != loadToken) return@execute
            val back = loadSpreadPage(pages[2], refIdx, reqWidth, opts)
            if (token != loadToken) return@execute
            val under = loadSpreadPage(pages[3], refIdx, reqWidth, opts)
            if (token != loadToken) return@execute
            main.execute apply@{
                if (token != loadToken || isFinishing || !spreadFlipActive) return@apply
                if (oldB == null || back == null) {
                    // 单页加载失败：退化回整张拼图翻
                    spreadFlipActive = false
                    binding.imgPage.setUnderPageBitmap(old)
                    binding.imgPage.putPage(targetBmp)
                    currentBmp = targetBmp
                    applyPose(poseFor("flip", 0f, enterSign, w, h, clickFlipAnchorY))
                    animating = true
                    animateToPose(poseFor("flip", 1f, enterSign, w, h, clickFlipAnchorY), 430L)
                    scheduleAnimEnd(430L) { finishAnim() }
                    lastEnterSign = enterSign
                    return@apply
                }
                applySpreadPages(spread, fixed, oldB, back, under, old, targetBmp)
                applyPose(poseFor("flip", 0f, enterSign, w, h, clickFlipAnchorY))
                animating = true
                animateToPose(poseFor("flip", 1f, enterSign, w, h, clickFlipAnchorY), 430L)
                scheduleAnimEnd(430L) { finishAnim() }
                lastEnterSign = enterSign
            }
        }
    }

    /** 加载单页（不拼双页、不做耗时增强），用于双页翻页动画的四张单页 */
    private fun loadSinglePage(index: Int, reqWidth: Int, opts: EnhanceOptions): Bitmap? {
        val src = source ?: return null
        if (index < 0 || index >= src.pageCount) return null
        val raw = runCatching {
            pageCache?.get(index, reqWidth) ?: src.loadPage(index, reqWidth)
        }.getOrNull() ?: return null
        return runCatching { ImageProcessor.prepare(raw, opts) }.getOrNull()
    }

    /**
     * 双页翻页动画用的单页：页号 -1 表示「书尾占位页」，用参考页尺寸生成等大的占位页，
     * 让末页只剩一页时翻页动画仍然四页齐全、连贯不退化。
     */
    private fun loadSpreadPage(index: Int, refIndex: Int, reqWidth: Int, opts: EnhanceOptions): Bitmap? {
        if (index >= 0) return loadSinglePage(index, reqWidth, opts)
        val ref = loadSinglePage(refIndex, reqWidth, opts) ?: return null
        return makeEndpaper(ref.width, ref.height)
    }

    /**
     * 双页半页翻的四张单页页号：fixed/old/back/under。
     * 允许「末页只剩一页」时背/底页或固定页越界（用 -1 表示书尾占位页），
     * 其余三个必须有效；否则返回 null（真正的边界：首页/末页整页退化）。
     */
    private fun spreadPageIndices(from: Int, index: Int, forward: Boolean): IntArray? {
        val src = source ?: return null
        // 封面(0)↔正文边界：单页封面不参与半页卷页，退化为整页翻（返回 null）
        if (from == 0 || index == 0) return null
        val count = src.pageCount
        val fixedPage = if (forward) from else from + 1
        val oldPage = if (forward) from + 1 else from
        val backPage = if (forward) index else index + 1
        val underPage = if (forward) index + 1 else index
        // 越界位：forward 时底页 index+1 可能越界；backward 时固定页 from+1 可能越界
        fun norm(p: Int): Int = if (p in 0 until count) p else -1
        val f = norm(fixedPage)
        val o = norm(oldPage)
        val b = norm(backPage)
        val u = norm(underPage)
        // 至少 old 与 back 必须真实有效，翻起纸与其背面缺一不可；固定页与底页允许占位
        if (o < 0 || b < 0) return null
        // 双页整页越界（例如首页再往前）：fixed 与 old 同越界，整页退化
        if (f < 0 && o < 0) return null
        return intArrayOf(f, o, b, u)
    }

    /** 双页半页翻的四张单页就位：fixed + 翻起正面 + 背面 + 底页 + 起止拼图 */
    private fun applySpreadPages(
        spread: Int, fixed: Bitmap?, oldB: Bitmap?, back: Bitmap?, under: Bitmap?,
        startBmp: Bitmap?, endBmp: Bitmap?,
    ) {
        binding.imgPage.setFlipSpread(spread)
        binding.imgPage.setFixedBitmap(fixed)
        binding.imgPage.setPageBitmap(oldB)
        binding.imgPage.setBackBitmap(back)
        binding.imgPage.setUnderPageBitmap(under)
        binding.imgPage.setStartEndBmp(startBmp, endBmp)
    }

    /**
     * 双页 flip 跟手拖拽：加载四张单页（fixed/old/back/under），就位后进入半页卷页跟手。
     * 与点击翻页共用同一套半页几何，只是进度由手指驱动，松手再 commit/cancel 续播。
     */
    private fun loadSpreadDragPages(from: Int, to: Int, forward: Boolean, w: Float, h: Float) {
        val src = source ?: return
        val rtl = ReadModes.isRtl(BookStore.readMode(this))
        val enterSign = if (forward) (if (rtl) -1 else 1) else (if (rtl) 1 else -1)
        val pages = spreadPageIndices(from, to, forward)
        if (pages == null) return // 越界：跟手阶段不翻（松手再走整页路径）
        val base = dragBaseBmp ?: currentBmp ?: return
        val reqWidth = (resources.displayMetrics.widthPixels * 0.75f).toInt()
        val opts = BookStore.enhanceOptions(this)
        val token = ++loadToken
        spreadDragPages = pages
        dragEnterSign = enterSign
        bg.execute {
            if (token != loadToken) return@execute
            // old（pages[1]）永远是真实页，作为占位页的尺寸参考
            val refIdx = pages[1]
            val fixed = loadSpreadPage(pages[0], refIdx, reqWidth, opts)
            val oldB = loadSpreadPage(pages[1], refIdx, reqWidth, opts)
            val back = loadSpreadPage(pages[2], refIdx, reqWidth, opts)
            val under = loadSpreadPage(pages[3], refIdx, reqWidth, opts)
            // 目标完整拼图：跟手收尾帧直接整屏画它，与松手提交后的静止态逐像素一致
            val double = ReadModes.isDouble(BookStore.readMode(this@ReaderActivity))
            val rtl = ReadModes.isRtl(BookStore.readMode(this@ReaderActivity))
            val endFull = runCatching {
                decodeComposite(src, pageCache, to, reqWidth, double, rtl, opts)
            }.getOrNull()
            main.execute {
                if (token != loadToken || !dragActive || dragSettling) return@execute
                if (oldB == null || back == null) return@execute // 加载失败：保持静止
                val spread = enterSign
                val startBmp = base
                val endBmp = endFull
                applySpreadPages(spread, fixed, oldB, back, under, startBmp, endBmp)
                spreadDragReady = true
                val realP = dragProgress().coerceIn(0f, 1f)
                if (realP > 0.42f) {
                    applyPose(poseFor("flip", 0.3f, enterSign, w, h, dragAnchorY))
                    dragCatchUp = true
                    animateToPose(poseFor("flip", realP, enterSign, w, h, dragAnchorY), 130L)
                } else {
                    applyPose(poseFor("flip", realP, enterSign, w, h, dragAnchorY))
                }
            }
        }
    }

    /**
     * 拖拽阶段用的动画档：none 档也给滑动反馈，其余档与点击翻页共用同一套位姿。
     * 双页 + flip 也返回 flip —— 跟手阶段用四张单页做半页卷页（真书翻页），
     * 与点击翻页完全一致，松手 commit/cancel 再续播到位。
     */
    private fun dragMode(): String {
        // 封面(0)↔正文边界拖拽：单页与双页拼图尺寸不同，半页卷页几何不适用，
        // 整页 slide 平移更稳，不闪不跳。
        if (coverEdgeDrag) return "slide"
        val anim = BookStore.pageAnim(this)
        if (anim == "none" || anim.isBlank()) return "slide"
        return anim
    }

    /** PagePose 定义在 ZoomImageView.kt：位姿直接交给自绘 View，每帧整体覆盖 */

    /**
     * 唯一的「翻页动画定义」，等价于 ViewPager2 的 PageTransformer.transformPage()：
     * p = 0 当前页完全显示，p = 1 目标页完全显示；enter 为目标页进入的方向。
     *
     * 拖拽每帧、点击翻页的起终点、松手续播全部调用它，所以慢速滑动天然就是
     * 设置里所选动画的可交互前半段，不会再出现「拖拽一套滑动、松手另一套动画」。
     *
     * 布局要点（旧版闪烁的主因）：slide 档两页始终紧密相邻、一起平移，中间绝不
     * 露出背景；cover / flip 让旧页保持不动也不缩小，避免边缘露底；fade 让目标页
     * 从 alpha=0 淡入，起点不会和底层叠出「两张相同的当前页」。
     */
    private fun poseFor(mode: String, p: Float, enter: Int, w: Float, h: Float, anchorY: Float = 0.5f): PagePose {
        val q = p.coerceIn(0f, 1f)
        val midX = w / 2f
        val midY = h / 2f
        // 底层一律保持不透明：上层已铺满阅读底色，p=1 时把它完全遮住，
        // 不需要「尾段渐隐」。渐隐反而会让留边区域的底色亮度变化，看着像闪。
        return when (mode) {
            "fade" -> PagePose(
                pageX = 0f, pageAlpha = q, pageRotY = 0f, pageScale = 1f,
                pagePivotX = midX, pagePivotY = midY,
                // 标准 cross-fade：旧页同步淡出。否则新页图片没铺满的部分会
                // 一直透出底层旧页，看起来就是「原图和过渡交替闪」。
                underX = 0f, underAlpha = 1f - q, underScale = 1f,
            )
            "flip" -> PagePose(
                pageX = 0f, pageAlpha = 1f, pageRotY = 0f, pageScale = 1f,
                pagePivotX = if (enter > 0) 0f else w, pagePivotY = midY,
                underX = 0f, underAlpha = 1f, underScale = 1f,
                flipProgress = q, flipDirection = enter, flipAnchorY = anchorY,
                // 双页：背面是可读的下一页（双面印刷）；单页：下一页的镜像（薄纸透印）
                flipDouble = ReadModes.isDouble(BookStore.readMode(this)),
                // 双页只翻半页：enter=1 翻右半页、-1 翻左半页；单页整页翻 = 0
                flipSpread = if (ReadModes.isDouble(BookStore.readMode(this))) enter else 0,
            )
            "cover" -> PagePose(
                pageX = enter * w * (1f - q), pageAlpha = 1f, pageRotY = 0f, pageScale = 1f,
                pagePivotX = midX, pagePivotY = midY,
                underX = 0f, underAlpha = 1f, underScale = 1f,
            )
            else -> PagePose( // slide（none 档拖拽也用它给反馈）
                pageX = enter * w * (1f - q), pageAlpha = 1f, pageRotY = 0f, pageScale = 1f,
                pagePivotX = midX, pagePivotY = midY,
                underX = -enter * w * q, underAlpha = 1f, underScale = 1f,
            )
        }
    }

    /** 拖拽帧 / 动画帧：只改一个 pose 字段，由自绘 View 一次 onDraw 画完两层 */
    private fun applyPose(p: PagePose) {
        currentPose = p
        binding.imgPage.pose = p
    }

    /**
     * 从当前位姿插值到目标位姿：提交 p=1、取消 p=0，天然从手指松开处接着走。
     * 每帧只更新一次 pose、invalidate 一次，两页内容与位姿在 onDraw 里同源消费。
     */
    private fun animateToPose(target: PagePose, duration: Long) {
        poseAnimator?.cancel()
        val from = currentPose
        val anim = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                applyPose(PagePose.lerp(from, target, va.animatedValue as Float))
            }
            start()
        }
        poseAnimator = anim
    }

    /**
     * 用延时消息收尾，而不是 withEndAction。
     * ViewPropertyAnimator.cancel() 同样会走 onAnimationEnd，withEndAction 的回调
     * 会在「取消旧动画、开新动画」时被意外触发，把刚设好的起始位移清掉；
     * 这是翻页动画收尾抖动反复出现的根源。这里每段动画带 token，
     * 新动画一开就作废旧收尾，取消动画绝不会执行任何收尾动作。
     */
    private fun scheduleAnimEnd(duration: Long, action: () -> Unit) {
        val token = ++animSeq
        ui.postDelayed({
            if (token == animSeq && !isFinishing) action()
        }, duration + 32L)
    }

    /** 取消翻页动画：停掉 ValueAnimator 并作废所有待执行收尾 */
    private fun cancelPageAnims() {
        animSeq++
        poseAnimator?.cancel()
        poseAnimator = null
        // 半页翻页被打断：清掉固定页/背面/半页模式，避免残留到下一段动画
        if (spreadFlipActive) {
            spreadFlipActive = false
            spreadTargetBmp = null
            binding.imgPage.setFlipSpread(0)
            binding.imgPage.setFixedBitmap(null)
            binding.imgPage.setBackBitmap(null)
            binding.imgPage.setStartEndBmp(null, null)
        }
    }

    private fun finishAnim() {
        animating = false
        if (spreadFlipActive) {
            // 双页半页翻页收尾：清固定页/背面/半页模式/起止拼图，贴回完整拼图
            spreadFlipActive = false
            binding.imgPage.setFlipSpread(0)
            binding.imgPage.setFixedBitmap(null)
            binding.imgPage.setBackBitmap(null)
            binding.imgPage.setUnderPageBitmap(null)
            binding.imgPage.setStartEndBmp(null, null)
            spreadTargetBmp?.let {
                if (!it.isRecycled) {
                    binding.imgPage.putPage(it)
                    currentBmp = it
                }
            }
            spreadTargetBmp = null
        } else {
            binding.imgPage.setUnderPageBitmap(null)
        }
        applyPose(idlePose())
        flushPendingBitmap()
    }

    /** 静止态位姿：上层归位、不透明，底层不画 */
    private fun idlePose(): PagePose = PagePose.idle(
        binding.root.width.toFloat().coerceAtLeast(1f),
        binding.root.height.toFloat().coerceAtLeast(1f),
    )

    private fun resetTransforms() {
        applyPose(idlePose())
    }

    // ---------- 跟手翻页 ----------

    /**
     * 跟手翻页 = 所设翻页动画的可交互前半段。借鉴 ViewPager2 的
     * PageTransformer / 离屏预加载模型，三条硬约束：
     *
     * 1. 内容先行：两层的 bitmap 只在相邻页就绪时固定一次，之后每帧只改属性。
     *    就绪前画面保持当前页完全静止，绝不用「当前页」给上层占位——那正是
     *    换图瞬间闪屏、fade/flip 档叠出两张当前页的根因。
     * 2. 单一进度：p 由位移算出，位姿只由 poseFor(mode, p) 决定，和点击翻页同源。
     * 3. 松手即 settling：迟到的解码回调只登记位图，不再摆位姿与属性动画抢帧。
     */
    private fun onPageDrag(dx: Float, phase: Int, velocityX: Float = 0f, anchorY: Float = 0.5f) {
        val src = source ?: return
        if (scrollAdapter != null) return
        val w = binding.root.width.toFloat().coerceAtLeast(1f)
        val h = binding.root.height.toFloat().coerceAtLeast(1f)
        // 位移还没到跟手阈值、但已经是明确的快速横滑：和点按一样直接翻一页，
        // 单手操作时不必为了触发翻页刻意滑过很长的距离。
        if (phase == 4) {
            if (binding.panelAdjust.visibility == View.VISIBLE) {
                togglePanel()
                return
            }
            val rtl = ReadModes.isRtl(BookStore.readMode(this))
            val forward = if (rtl) dx > 0f else dx < 0f
            val n = nextPage(target, forward)
            if (n in 0 until src.pageCount) {
                clickFlipAnchorY = anchorY.coerceIn(0f, 1f)
                showPage(n, animate = true)
            }
            return
        }
        when (phase) {
            0 -> {
                dragWidth = w
                dragActive = true
                dragReady = false
                dragSettling = false
                dragCatchUp = false
                dragDir = 0
                dragAnchorY = anchorY.coerceIn(0f, 1f)
                dragNeighbor = -1
                dragNeighborBmp = null
                dragNeighborRaw = null
                dragDx = 0f
                dragSmoothDx = 0f
                dragAppliedDx = 0f
                spreadDragReady = false
                spreadDragPages = null
                coverEdgeDrag = false
                // 取屏幕上真正在显示的图，而不是可能领先于画面的 currentBmp
                dragBaseBmp = binding.imgPage.tag as? Bitmap ?: currentBmp
                dragToken++
                dragStartedDuringAnim = animating
                if (dragStartedDuringAnim) {
                    // 打断上一段翻页动画：立刻收敛到完整页，别把画面冻在半途，
                    // 也别让 animating 卡在 true 把后续增强结果永久寄存。
                    cancelPageAnims()
                    resetTransforms()
                    binding.imgPage.setUnderPageBitmap(null)
                    animating = false
                } else {
                    // 静止态起手：只收掉可能残留的位姿动画并归位，不换任何图
                    cancelPageAnims()
                    resetTransforms()
                }
                ui.removeCallbacks(showLoading)
                binding.tvLoading.visibility = View.GONE
                // 起手不动任何 View：画面保持当前页，等两页内容都确定再摆放
            }
            1 -> {
                if (!dragActive || dragSettling) return
                // 方向判定用原始位移（不平滑），阈值按系统 touchSlop 取
                val slop = if (dragStartedDuringAnim) dragStartSlop * 2.2f else dragStartSlop
                if (dragDir == 0 && abs(dx) > slop) {
                    val rtl = ReadModes.isRtl(BookStore.readMode(this))
                    val forward = if (rtl) dx > 0f else dx < 0f
                    val n = nextPage(target, forward)
                    if (n in 0 until src.pageCount) {
                        cancelPageAnims()
                        animating = false
                        if (dragStartedDuringAnim) {
                            // 打断上一段动画时先收敛到完整页，别把画面冻在半途
                            resetTransforms()
                            binding.imgPage.setUnderPageBitmap(null)
                            dragBaseBmp?.let { binding.imgPage.putPage(it) }
                        }
                        dragDir = if (forward) 1 else -1
                        dragNeighbor = n
                        dragEnterSign = if (forward) (if (rtl) -1 else 1) else (if (rtl) 1 else -1)
                        dragSmoothDx = dx
                        dragAppliedDx = dx
                        dragDx = dx
                        // 双页 + flip：加载四张单页做半页卷页跟手；封面(0)↔正文边界翻页
                        // 是单页与双页拼图之间切换，半页几何不适用，退化为整页 slide 拖拽；
                        // 其余：同步/后台加载拼图
                        val coverEdge = ReadModes.isDouble(BookStore.readMode(this)) &&
                            (target == 0 || n == 0)
                        coverEdgeDrag = coverEdge
                        val isSpreadDrag = !coverEdge &&
                            BookStore.pageAnim(this) == "flip" &&
                            ReadModes.isDouble(BookStore.readMode(this))
                        if (isSpreadDrag) {
                            loadSpreadDragPages(target, n, forward, w, h)
                        } else {
                            val bmp = loadDragNeighborSync(n)
                            if (bmp != null) enterDragReady(bmp, w, h) else loadDragNeighbor(n, w, h)
                        }
                    }
                }
                if (dragDir == 0) return

                // 一阶低通：快速滑动直通不滞后，中速轻平滑，细微抖动强衰减
                val jump = abs(dx - dragSmoothDx)
                val alpha = when {
                    jump > dragFastPx -> 1f
                    jump > dragDeadPx * 2f -> 0.75f
                    else -> 0.35f
                }
                dragSmoothDx += (dx - dragSmoothDx) * alpha
                if (abs(dragSmoothDx - dragAppliedDx) < dragDeadPx) return
                dragAppliedDx = dragSmoothDx
                dragDx = dragSmoothDx
                if (dragCatchUp) {
                    // 手指继续动：补位动画让位给实时跟手
                    cancelPageAnims()
                    dragCatchUp = false
                }
                // 双页半页翻用 spreadDragReady，其余用 dragReady；内容没就位则不摆位姿
                val ready = if (spreadDragPages != null) spreadDragReady else dragReady
                if (!ready) return    // 内容没就位：不摆位姿，画面完全静止
                applyPose(poseFor(dragMode(), dragProgress(), dragEnterSign, dragWidth, h, dragAnchorY))
            }
            else -> {
                if (!dragActive || dragSettling) return
                if (dragDir == 0) {
                    // 轻微滑动或已在首页/末页：安静收场，不回弹也不重载页面
                    clearDragState()
                    flushPendingBitmap()
                    return
                }
                dragSettling = true
                val cancel = phase == 3
                // 慢速长滑仍按位移比例决定提交/回弹；明确的快速短滑则直接提交，
                // 速度方向必须与这次翻页方向一致，避免「往回甩一下」也翻页。
                val quickFling = isQuickPageFling(velocityX)
                val commit = !cancel && (abs(dragDx) > dragWidth * 0.26f || quickFling)
                if (dragCatchUp) {
                    cancelPageAnims()
                    dragCatchUp = false
                    applyPose(poseFor(dragMode(), dragProgress(), dragEnterSign, dragWidth, h, dragAnchorY))
                }
                val spreadReady = spreadDragPages != null && spreadDragReady
                if (!dragReady && !spreadReady) {
                    // 相邻页还没解码好就松手：画面自始至终没动过，
                    // 提交则播一次完整的所设翻页动画，取消什么都不做
                    val n = dragNeighbor
                    dragToken++
                    clearSpreadDragState()
                    clearDragState()
                    if (commit) {
                        clickFlipAnchorY = anchorY.coerceIn(0f, 1f)
                        showPage(n, animate = true)
                    } else flushPendingBitmap()
                    return
                }
                if (spreadReady) {
                    if (commit) commitSpreadDrag(dragNeighbor, h) else cancelSpreadDrag(h)
                } else if (commit) {
                    commitDrag(dragNeighbor, h)
                } else cancelDrag(h)
            }
        }
    }

    /** 只查缓存、绝不解码：主线程可安全调用，命中就无需等后台线程 */
    private fun loadDragNeighborSync(n: Int): Bitmap? {
        val opts = BookStore.enhanceOptions(this)
        val mode = BookStore.readMode(this)
        val reqWidth = dragReqWidth(mode)
        val raw = pageCache?.peek(n, reqWidth)?.takeIf { !it.isRecycled }
        val hit = EnhanceRenderer.cached(EnhanceRenderer.key(n, opts, "p:$mode|$bookKey", reqWidth))
        if (hit != null) {
            dragNeighborRaw = raw
            return hit
        }
        // 未开增强 / 自动裁边、且为单页模式时，页缓存里的原图就是最终画面
        if (!EnhanceRenderer.needs(opts) && !opts.autoCrop && !ReadModes.isDouble(mode) && raw != null) {
            dragNeighborRaw = raw
            return raw
        }
        return null
    }

    private fun dragReqWidth(mode: String): Int =
        if (ReadModes.isDouble(mode)) (resources.displayMetrics.widthPixels * 0.75f).toInt()
        else resources.displayMetrics.widthPixels

    private fun loadDragNeighbor(n: Int, w: Float, h: Float) {
        val src = source ?: return
        val token = ++dragToken
        val mode = BookStore.readMode(this)
        val double = ReadModes.isDouble(mode)
        val rtl = ReadModes.isRtl(mode)
        val reqWidth = dragReqWidth(mode)
        val opts = BookStore.enhanceOptions(this)
        val tag = "p:$mode|$bookKey"
        dragExec.execute {
            val hit = EnhanceRenderer.cached(EnhanceRenderer.key(n, opts, tag, reqWidth))
            val decoded = if (hit != null) null else
                decodeComposite(src, pageCache, n, reqWidth, double, rtl, opts)
            val bmp = hit ?: decoded
            val raw = decoded
                ?: pageCache?.peek(n, reqWidth)?.takeIf { !it.isRecycled }
            ui.post {
                if (!dragActive || token != dragToken || dragNeighbor != n) return@post
                dragNeighborBmp = bmp
                dragNeighborRaw = raw
                // 收尾动画期间只登记位图；此时再摆位姿会和属性动画抢同一帧
                if (bmp != null && !dragSettling && !dragReady) enterDragReady(bmp, w, h)
            }
        }
    }

    /** 两页内容一次性固定（整个会话只做这一次），然后进入跟手 */
    private fun enterDragReady(bmp: Bitmap, w: Float, h: Float) {
        if (!dragActive || dragSettling || dragReady) return
        val base = dragBaseBmp ?: currentBmp ?: return
        dragNeighborBmp = bmp
        if (dragNeighborRaw == null) dragNeighborRaw = bmp
        // 整个会话只固定这一次内容；putPage 会跳过与当前相同的图
        binding.imgPage.setUnderPageBitmap(base)
        binding.imgPage.putPage(bmp)
        dragReady = true
        val realP = dragProgress().coerceIn(0f, 1f)
        val mode = dragMode()
        // 解码明显慢于手指时先摆到 0.3，再用 130ms 追上真实进度，
        // 避免「手还没松却一下跳到下一页」
        if (realP > 0.42f) {
            applyPose(poseFor(mode, 0.3f, dragEnterSign, w, h, dragAnchorY))
            dragCatchUp = true
            animateToPose(poseFor(mode, realP, dragEnterSign, w, h, dragAnchorY), 130L)
        } else {
            applyPose(poseFor(mode, realP, dragEnterSign, w, h, dragAnchorY))
        }
    }

    /** 拖拽进度：沿目标页进入方向的有效位移占屏宽的比例 */
    private fun dragProgress(): Float =
        ((-dragEnterSign * dragDx) / dragWidth).coerceIn(-0.12f, 1f)

    /**
     * 快滑判定与 ZoomImageView 的阈值保持一致：850dp/s + 16dp 有效位移。
     * 有效方向与 dragProgress 相同（enter=1 时向左滑，速度为负）。
     */
    private fun isQuickPageFling(velocityX: Float): Boolean {
        if (dragDir == 0 || velocityX == 0f) return false
        val d = resources.displayMetrics.density
        val towardVelocity = -dragEnterSign * velocityX
        val towardDistance = -dragEnterSign * dragDx
        return towardVelocity >= 850f * d && towardDistance >= 16f * d
    }

    private fun commitDrag(neighbor: Int, h: Float) {
        val p = dragProgress().coerceAtLeast(0f)
        if (p >= 0.995f) {
            finishDragCommit(neighbor)
            return
        }
        // 时长按剩余进度算，从手指松开的位置接着播，绝不跳回动画起点。
        // none 档也续播一小段：旧实现直接 finishDragCommit，从「拖到一半的
        // 两页」瞬间跳成整页，在「无动画」档看起来正是一下闪图。
        val duration = if (BookStore.pageAnim(this) == "none") 110L
        else {
            val full = if (dragMode() == "flip") 430L else 230L
            (full * (1f - p)).toLong().coerceAtLeast(if (dragMode() == "flip") 130L else 90L)
        }
        cancelPageAnims()
        animateToPose(poseFor(dragMode(), 1f, dragEnterSign, dragWidth, h, dragAnchorY), duration)
        scheduleAnimEnd(duration) { finishDragCommit(neighbor) }
    }

    /** 双页半页跟手翻提交：从当前进度续播半页 flip 到 q=1，收尾贴回完整拼图 */
    private fun commitSpreadDrag(neighbor: Int, h: Float) {
        val p = dragProgress().coerceAtLeast(0f)
        if (p >= 0.995f) {
            finishSpreadDragCommit(neighbor)
            return
        }
        val duration = (430L * (1f - p)).toLong().coerceAtLeast(130L)
        cancelPageAnims()
        animating = true
        animateToPose(poseFor("flip", 1f, dragEnterSign, dragWidth, h, dragAnchorY), duration)
        scheduleAnimEnd(duration) { finishSpreadDragCommit(neighbor) }
    }

    private fun finishSpreadDragCommit(neighbor: Int) {
        // 目标拼图已在跟手阶段加载为 endBmp，直接贴回，避免 showPage 再解码一次
        val end = binding.imgPage.getEndBmp()
        clearSpreadDragState()
        clearDragState()
        if (end != null && !end.isRecycled) {
            binding.imgPage.putPage(end)
            currentBmp = end
            binding.imgPage.setUnderPageBitmap(null)
            resetTransforms()
            showPage(neighbor, animate = false, reuse = end)
        } else {
            clickFlipAnchorY = dragAnchorY.coerceIn(0f, 1f)
            showPage(neighbor, animate = false)
        }
    }

    /** 双页半页跟手翻取消：从当前进度续播半页 flip 回 q=0，恢复起始拼图 */
    private fun cancelSpreadDrag(h: Float) {
        val p = dragProgress().coerceAtLeast(0f)
        if (p <= 0.001f) {
            restoreSpreadDrag()
            return
        }
        val duration = (200L * p).toLong().coerceAtLeast(90L)
        cancelPageAnims()
        animating = true
        animateToPose(poseFor("flip", 0f, dragEnterSign, dragWidth, h, dragAnchorY), duration)
        scheduleAnimEnd(duration) { restoreSpreadDrag() }
    }

    private fun restoreSpreadDrag() {
        val base = dragBaseBmp
        clearSpreadDragState()
        if (base != null && !base.isRecycled) {
            // 必须 setPageBitmap 而非 putPage：跟手期间 applySpreadPages 用 setPageBitmap
            // 把 pageBitmap 换成了翻起页单页，而 tag 仍指向 base 拼图。putPage 会因
            // tag === base 提前 return，pageBitmap 就停留在单页 → 取消后第 1/2 页「消失」。
            binding.imgPage.tag = base
            binding.imgPage.setPageBitmap(base)
            currentBmp = base
        }
        binding.imgPage.setUnderPageBitmap(null)
        resetTransforms()
        clearDragState()
        flushPendingBitmap()
    }

    /** 清理双页半页跟手翻的 spread 状态（四张单页 + spreadMode + 起止拼图） */
    private fun clearSpreadDragState() {
        spreadDragReady = false
        spreadDragPages = null
        binding.imgPage.setFlipSpread(0)
        binding.imgPage.setFixedBitmap(null)
        binding.imgPage.setBackBitmap(null)
        binding.imgPage.setStartEndBmp(null, null)
    }

    private fun finishDragCommit(neighbor: Int) {
        val bmp = dragNeighborBmp
        if (bmp != null && !bmp.isRecycled) {
            // 通常已经在屏幕上，putPage 会跳过这次重复贴
            binding.imgPage.putPage(bmp)
            currentBmp = bmp
        }
        binding.imgPage.setUnderPageBitmap(null)
        resetTransforms()
        clearDragState()
        // 复用已在屏幕上的位图：不重新解码、不再 applyPage 贴一次图
        showPage(neighbor, animate = false, reuse = bmp)
    }

    private fun cancelDrag(h: Float) {
        val p = dragProgress().coerceAtLeast(0f)
        if (p <= 0.001f) {
            restoreAfterDrag()
            return
        }
        val duration = (170L * p).toLong().coerceAtLeast(90L)
        cancelPageAnims()
        animateToPose(poseFor(dragMode(), 0f, dragEnterSign, dragWidth, h, dragAnchorY), duration)
        scheduleAnimEnd(duration) { restoreAfterDrag() }
    }

    private fun restoreAfterDrag() {
        dragBaseBmp?.let { binding.imgPage.putPage(it) }
        binding.imgPage.setUnderPageBitmap(null)
        resetTransforms()
        clearDragState()
        // 绝不重新解码：旧实现 showPage(current, false) 会把屏幕上已显示的增强图
        // 换回原图，随后增强结果又贴回来，形成「原图↔增强图」来回闪。
        // 拖拽期间寄存的增强结果在这里由闸门统一补上。
        flushPendingBitmap()
    }

    private fun clearDragState() {
        dragActive = false
        dragSettling = false
        // 拖拽会话结束一律清掉动画标记：起手 cancelPageAnims 会作废
        // scheduleAnimEnd 的 finishAnim，不清理就会永久卡住增强结果闸门
        animating = false
        dragReady = false
        dragCatchUp = false
        dragDir = 0
        dragNeighborBmp = null
        dragBaseBmp = null
        coverEdgeDrag = false
        // 半页跟手翻的状态也一并收掉（spreadMode/四张单页/起止拼图）
        clearSpreadDragState()
        // dragNeighborRaw 要在提交后的 showPage(reuse) 里用，留到下次会话起手再清
        dragToken++
    }

    /** 横竖屏切换等场景立刻收掉拖拽，不留半截状态 */
    private fun cancelDragImmediate() {
        cancelPageAnims()
        val base = dragBaseBmp
        if (base != null && !base.isRecycled) {
            // 与 restoreSpreadDrag 同理：spread 拖拽期间 pageBitmap 已被换成单页、
            // tag 仍是 base 拼图，putPage 会因 tag===base 提前 return，必须强制贴回。
            binding.imgPage.tag = base
            binding.imgPage.setPageBitmap(base)
        }
        binding.imgPage.setUnderPageBitmap(null)
        resetTransforms()
        clearDragState()
        flushPendingBitmap()
    }

    private fun toggleBars() {
        barsVisible = !barsVisible
        binding.topBar.visibility = if (barsVisible) View.VISIBLE else View.GONE
        binding.bottomBar.visibility = if (barsVisible) View.VISIBLE else View.GONE
        if (!barsVisible) {
            // 隐藏工具栏时把面板的入场动画状态一起归位，避免下次展开带着半透明残留
            binding.panelAdjust.animate().cancel()
            binding.panelAdjust.visibility = View.GONE
            binding.panelAdjust.alpha = 1f
            binding.panelAdjust.translationY = 0f
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 系统栏被下滑手势短暂唤回后，恢复焦点时重新沉浸，避免小白条/通知栏残留
        if (hasFocus) enterImmersive()
    }

    override fun onDestroy() {
        super.onDestroy()
        loadToken++
        dragToken++
        animSeq++                 // 作废所有还没跑的动画收尾消息
        poseAnimator?.cancel()
        poseAnimator = null
        ui.removeCallbacks(showLoading)
        scrollAdapter?.release()
        pageCache?.close()
        pageCache = null
        source?.close()
        bg.shutdown()
        pageExec.shutdownNow()
        dragExec.shutdownNow()
    }
}
