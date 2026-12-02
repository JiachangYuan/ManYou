package com.manlu.reader

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.manlu.reader.databinding.ActivityEnhanceBinding
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import kotlin.math.sqrt

/**
 * 画质增强的独立层级：
 * - 分割线 Before/After 预览，样张取自「最近阅读的漫画页」，可左右翻页换样张；
 * - 档位（关闭 / Anime4K / Waifu2x）之下再有一层模型预设，右侧显示当前值；
 * - 异步渲染：进入或切换预设时立刻显示原图，增强在后台算完才替换右半边。
 */
class EnhanceActivity : ThemedActivity() {

    private lateinit var binding: ActivityEnhanceBinding
    private val main = Handler(Looper.getMainLooper())
    private val loader = Executors.newSingleThreadExecutor { r ->
        Thread(r, "enhance-sample").apply { isDaemon = true }
    }

    private var sample: Bitmap? = null
    private var renderToken = 0
    private var pageToken = 0

    private var sampleBook: SampleBook? = null

    @Volatile
    private var source: PageSource? = null
    private var page = 0
    private var pageCount = 0
    private var usingDemo = false
    private var optionsVisible = true
    /** 每次打开预览都是独立的缓存命名空间，避免不同漫画样张命中同一份增强结果 */
    private val instanceId = instanceSeq.incrementAndGet()

    companion object {
        /** 阅读器把「当前页的原始位图」递过来，进入时零延迟显示；WeakReference 不持有页面 */
        private var sampleRef: WeakReference<Bitmap>? = null
        private val instanceSeq = java.util.concurrent.atomic.AtomicInteger(0)

        fun open(ctx: Context, immediate: Bitmap?) {
            sampleRef = immediate?.let { WeakReference(it) }
            ctx.startActivity(Intent(ctx, EnhanceActivity::class.java))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEnhanceBinding.inflate(layoutInflater)
        setContentView(binding.root)
        Waifu2x.init(this)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnPrevPage.setOnClickListener { shiftPage(-1) }
        binding.btnNextPage.setOnClickListener { shiftPage(1) }
        binding.btnPrevMini.setOnClickListener { shiftPage(-1) }
        binding.btnNextMini.setOnClickListener { shiftPage(1) }
        binding.btnToggleOptions.setOnClickListener { toggleOptions() }
        binding.tvMiniInfo.setOnClickListener { toggleOptions() }
        binding.compareView.onTap = { toggleOptions() }

        val segs = listOf(binding.segOff, binding.segAnime, binding.segLight, binding.segWaifu)
        EnhanceModes.keys.forEachIndexed { i, key ->
            segs.getOrNull(i)?.setOnClickListener {
                BookStore.setEnhanceMode(this, key)
                render()
            }
        }
        binding.rowPreset.setOnClickListener { choosePreset() }
        binding.rowCrop.setOnClickListener {
            OptionDialogs.show(
                this, "自动切白边", listOf("off", "on"), listOf("关闭", "开启"),
                if (BookStore.autoCrop(this)) "on" else "off"
            ) { k -> BookStore.setAutoCrop(this, k == "on"); render() }
        }
        binding.rowAdjust.setOnClickListener {
            OptionDialogs.show(
                this, "伽马 / 文档漂白", ImageAdjust.keys, ImageAdjust.labels,
                BookStore.imageAdjust(this)
            ) { k -> BookStore.setImageAdjust(this, k); render() }
        }

        sampleBook = BookStore.lastRead(this)
        val immediate = sampleRef?.get()
        sampleRef = null
        when {
            immediate != null && !immediate.isRecycled -> {
                page = sampleBook?.page ?: 0
                setSampleBitmap(capForMemory(immediate, owned = false))
            }
            sampleBook != null -> loadPage(sampleBook!!.page)
            else -> {
                usingDemo = true
                setSampleBitmap(capForMemory(buildDemoPage(), owned = true))
            }
        }
        render()
    }

    // ---------- 沉浸预览：点图片收起 / 展开选项 ----------

    private fun toggleOptions() {
        optionsVisible = !optionsVisible
        binding.optionsPanel.visibility = if (optionsVisible) View.VISIBLE else View.GONE
        binding.miniBar.visibility = if (optionsVisible) View.GONE else View.VISIBLE
        binding.tvStateMini.visibility = if (optionsVisible) View.GONE else View.VISIBLE
        binding.btnToggleOptions.text = if (optionsVisible) "隐藏选项" else "显示选项"
        // 收起后预览区自动吃掉整块高度，立刻按新尺寸重绘
        binding.compareView.post { binding.compareView.invalidate() }
    }

    private fun setState(text: String) {
        binding.tvState.text = text
        binding.tvStateMini.text = text
    }

    // ---------- 样张：最近阅读的真实漫画页 ----------

    private fun setSampleBitmap(b: Bitmap) {
        sample = b
        binding.compareView.original = b
        binding.compareView.enhanced = null
        binding.compareView.resetZoom()
        updateSampleInfo()
    }

    private fun shiftPage(delta: Int) {
        val book = sampleBook
        if (book == null) {
            Toast.makeText(this, "还没有阅读过漫画，先去读一页就能用真实页面对比", Toast.LENGTH_SHORT).show()
            return
        }
        val next = page + delta
        if (source != null && (next < 0 || next >= pageCount)) {
            Toast.makeText(this, if (delta < 0) "已经是第一页" else "已经是最后一页", Toast.LENGTH_SHORT).show()
            return
        }
        loadPage(next)
    }

    /** 后台重新打开最近阅读的书并解码指定页；换页时复用已打开的 PageSource */
    private fun loadPage(target: Int) {
        val book = sampleBook ?: return
        val token = ++pageToken
        binding.tvSampleInfo.text = "正在读取《${book.name}》第 ${target + 1} 页…"
        loader.execute {
            try {
                if (source == null) source = SampleSource.open(applicationContext, book)
                val s = source ?: throw IllegalStateException("无法打开这本书")
                val idx = target.coerceIn(0, (s.pageCount - 1).coerceAtLeast(0))
                val bmp = s.loadPage(idx, previewWidth()) ?: throw IllegalStateException("这一页读取失败")
                val count = s.pageCount
                main.post {
                    if (isFinishing || token != pageToken) {
                        bmp.recycle()
                        return@post
                    }
                    page = idx
                    pageCount = count
                    usingDemo = false
                    setSampleBitmap(capForMemory(bmp, owned = true))
                    render()
                }
            } catch (e: Exception) {
                main.post {
                    if (isFinishing || token != pageToken) return@post
                    if (sample == null) {
                        usingDemo = true
                        setSampleBitmap(capForMemory(buildDemoPage(), owned = true))
                        render()
                    } else {
                        updateSampleInfo()
                    }
                    Toast.makeText(
                        this, "样张读取失败：${e.message?.take(48) ?: "未知原因"}", Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun updateSampleInfo() {
        val b = sampleBook
        // 显示实际参与对比的原图像素尺寸（切白边开启时是裁切后的尺寸）
        val shown = binding.compareView.original ?: sample
        val px = shown?.let { " · ${it.width}×${it.height}" } ?: ""
        binding.tvSampleInfo.text = when {
            usingDemo -> "内置示例图 · 还没有阅读过漫画$px"
            b != null -> {
                val total = if (pageCount > 0) " / $pageCount" else ""
                "《${b.name}》 · 第 ${page + 1}$total 页 · 最近阅读$px"
            }
            else -> "样张$px"
        }
        binding.btnPrevPage.alpha = if (page > 0 || source == null) 1f else 0.35f
        binding.btnNextPage.alpha = if (pageCount == 0 || page < pageCount - 1) 1f else 0.35f
        binding.tvMiniInfo.text = when {
            usingDemo -> "示例图 · 点图片显示选项"
            b != null -> "《${b.name}》第 ${page + 1} 页 · 点图片显示选项"
            else -> "点图片显示选项"
        }
    }

    /**
     * 样张解码宽度按设备屏幕像素取，保证放大到全屏后仍是 1:1 以上。
     * 之前固定 900px（竖版漫画会被压到约 640×900），全屏预览明显发糊。
     */
    private fun previewWidth(): Int {
        val dm = resources.displayMetrics
        return dm.widthPixels.coerceIn(1080, 1600)
    }

    /** 只对极端大图做内存保护，正常漫画页保持原始解码分辨率 */
    private fun capForMemory(src: Bitmap, owned: Boolean): Bitmap {
        val longest = maxOf(src.width, src.height)
        val pixels = (src.width.toLong() * src.height).coerceAtLeast(1L)
        val kEdge = 2600f / longest
        val kPixels = sqrt(6_000_000f / pixels)
        val k = minOf(1f, kEdge, kPixels)
        if (k >= 0.999f) return src
        val w = (src.width * k).toInt().coerceAtLeast(1)
        val h = (src.height * k).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, w, h, true)
        if (owned) src.recycle()
        return scaled
    }

    // ---------- 档位 / 预设 ----------

    private fun choosePreset() {
        val mode = BookStore.enhanceMode(this)
        if (mode == EnhanceModes.OFF) {
            Toast.makeText(this, "先选择一个增强档位", Toast.LENGTH_SHORT).show()
            return
        }
        val ai = mode == EnhanceModes.WAIFU2X || mode == EnhanceModes.LIGHT
        val (keys, labels, title) = when (mode) {
            EnhanceModes.WAIFU2X -> Triple(
                Waifu2xModels.keys, Waifu2xModels.labels, "Waifu2x 官方模型"
            )
            EnhanceModes.LIGHT -> Triple(
                CompactModels.keys, CompactModels.labels, "轻量 AI 模型"
            )
            else -> Triple(
                Anime4kPresets.keys, Anime4kPresets.labels, "Anime4K 强度 / 倍率预设"
            )
        }
        val current = if (ai) BookStore.waifuPreset(this) else BookStore.animePreset(this)
        OptionDialogs.showFlat(this, title, keys, labels, current) { k ->
            if (ai) BookStore.setWaifuPreset(this, k) else BookStore.setAnimePreset(this, k)
            // 换了权重 / 强度，之前算出来的结果全部作废
            EnhanceRenderer.invalidate()
            render()
        }
    }

    private fun presetLabel(opts: EnhanceOptions): String = when (opts.mode) {
        EnhanceModes.WAIFU2X -> Waifu2xModels.label(opts.waifuPreset)
        EnhanceModes.LIGHT -> CompactModels.label(opts.waifuPreset)
        EnhanceModes.ANIME4K -> Anime4kPresets.label(opts.animePreset)
        else -> "未启用"
    }

    private fun presetDescription(opts: EnhanceOptions): String = when (opts.mode) {
        EnhanceModes.WAIFU2X -> Waifu2xModels.description(opts.waifuPreset)
        EnhanceModes.LIGHT -> CompactModels.description(opts.waifuPreset)
        EnhanceModes.ANIME4K -> "当前档位：${Anime4kPresets.label(opts.animePreset)}。着色器参数档位，不加载额外模型；倍率越高画面越软。"
        else -> "选一个档位后可以再挑下面的模型预设。"
    }

    // ---------- 渲染 ----------

    private fun render() {
        // 预览页用高画质档：推理输入上限从 640px 提到 1280px，右半边才不会比左半边糊
        val opts = BookStore.enhanceOptions(this).copy(preview = true)
        val token = ++renderToken
        EnhanceRenderer.cancelPending()

        updateSegments(opts.mode)
        binding.tvDesc.text = EnhanceModes.description(opts.mode) + "\n" +
            presetDescription(opts) + "\n双指缩放放大看细节（分割线固定在屏幕上），放大后单指拖动画面，贴着分割线拖可调对比位置"
        binding.tvPreset.text = presetLabel(opts)
        binding.rowPreset.alpha = if (opts.mode == EnhanceModes.OFF) 0.5f else 1f
        binding.tvCrop.text = if (opts.autoCrop) "开" else "关"
        binding.tvAdjust.text = ImageAdjust.label(opts.adjust)

        val src = sample ?: return
        val base = ImageProcessor.prepare(src, opts)
        binding.compareView.original = base
        binding.compareView.enhanced = null
        binding.compareView.resetZoom()
        updateSampleInfo()

        if (!EnhanceRenderer.needs(opts)) {
            setState("已关闭增强 · 两侧都是原图")
            return
        }
        setState(
            if (opts.mode == EnhanceModes.WAIFU2X || opts.mode == EnhanceModes.LIGHT)
                "${SrModels.short(opts.waifuPreset)} 推理中…（切换模型后首次要加载权重）"
            else "Anime4K ${Anime4kPresets.short(opts.animePreset)} 渲染中…"
        )

        // instanceId + token + 样张信息：换书 / 换页 / 换解码尺寸都不会复用旧结果
        val key = "preview:$instanceId:$token:${sampleBook?.uri ?: "demo"}:" +
            "${opts.mode}:${opts.preset()}:${opts.adjust}:${opts.autoCrop}:" +
            "$page:${base.width}x${base.height}"
        EnhanceRenderer.submit(key, -1, base, opts) { out ->
            main.post {
                if (isFinishing || token != renderToken) return@post
                if (out == null) {
                    setState("增强未完成 · 保持原图")
                    return@post
                }
                binding.compareView.enhanced = out
                val size = "（${out.width}×${out.height}）"
                setState(
                    when (opts.mode) {
                        EnhanceModes.WAIFU2X, EnhanceModes.LIGHT ->
                            "${SrModels.short(opts.waifuPreset)} · AI 超分完成 ${SrModels.scale(opts.waifuPreset)}× $size"
                        EnhanceModes.ANIME4K -> "Anime4K ${Anime4kPresets.short(opts.animePreset)} · 增强完成 $size"
                        else -> "处理完成 $size"
                    }
                )
            }
        }
    }

    private fun updateSegments(mode: String) {
        val selected = ThemeColors.color(this)
        val plain = Color.TRANSPARENT
        val idx = EnhanceModes.keys.indexOf(mode).coerceAtLeast(0)
        listOf(binding.segOff, binding.segAnime, binding.segLight, binding.segWaifu).forEachIndexed { i, v ->
            v.setBackgroundColor(if (i == idx) selected else plain)
            v.alpha = if (i == idx) 1f else 0.72f
        }
    }

    /** 没有真实页面时，画一张有线稿、网点、灰阶的示例，方便直接看出增强差异 */
    private fun buildDemoPage(): Bitmap {
        val w = 520
        val h = 740
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.WHITE)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
        }

        for (i in 0 until 120) {
            val g = 255 - i * 2
            fill.color = Color.rgb(g, g, g)
            c.drawRect(30f + i * 3.7f, 32f, 33f + i * 3.7f, 62f, fill)
        }
        line.strokeWidth = 3f
        c.drawRect(26f, 88f, w - 26f, 350f, line)
        c.drawRect(26f, 366f, w / 2f - 6f, 704f, line)
        c.drawRect(w / 2f + 6f, 366f, w - 26f, 704f, line)

        fill.color = Color.rgb(90, 90, 90)
        var seed = 17L
        fun rnd(): Float {
            seed = (seed * 1103515245L + 12345L) and 0x7FFFFFFFL
            return seed / 0x7FFFFFFFL.toFloat()
        }
        for (y in 100 until 340 step 9) {
            for (x in 36 until w - 36 step 9) {
                val r = 1.2f + 2.2f * (1f - (x - 36f) / (w - 72f))
                c.drawCircle(x.toFloat(), y.toFloat(), r, fill)
            }
        }
        line.strokeWidth = 1f
        for (i in 0 until 26) {
            val x = 40f + i * 17f
            c.drawLine(x, 380f, x + rnd() * 60f, 690f, line)
        }
        line.strokeWidth = 2.5f
        c.drawCircle(390f, 530f, 96f, line)
        c.drawCircle(390f, 530f, 60f, line)
        line.strokeWidth = 0.8f
        for (i in 0 until 40) {
            val a = i * 0.157f
            c.drawLine(390f, 530f, 390f + 150f * kotlin.math.cos(a), 530f + 150f * kotlin.math.sin(a), line)
        }
        fill.color = Color.BLACK
        fill.textSize = 26f
        c.drawText("画质增强对比 DEMO", 34f, 82f, fill)
        fill.textSize = 16f
        c.drawText("细线 · 网点 · 灰阶 · 边缘", 34f, 726f, fill)
        return b
    }

    override fun onDestroy() {
        super.onDestroy()
        sampleRef = null
        EnhanceRenderer.cancelPending()
        loader.execute { runCatching { source?.close() } }
        loader.shutdown()
    }
}
