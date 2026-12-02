package com.manlu.reader

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.PopupWindow
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.manlu.reader.databinding.ActivityBrowseBinding
import com.manlu.reader.databinding.DialogGridZoomBinding
import com.manlu.reader.databinding.ItemRemoteBinding
import org.json.JSONArray
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/** 列表行类型与目录快照放在顶层，好让会话缓存能跨 Activity 实例共享 */
internal sealed class Row {
    object Wifi : Row()
    object AddServer : Row()
    data class Svc(val cfg: ServerConfig) : Row()
    data class Entry(val item: RemoteItem) : Row()
}

internal class DirCache(val type: String, var title: String) {
    val opds = ArrayList<RemoteClient.OpdsEntry>()
    val rows = ArrayList<Row>()
    var next: String? = null
    var loaded = false
    var scroll = 0
    var stamp = 0L
    /** LayoutManager 的精确状态（位置+偏移锚点）：恢复时原子生效，无中间帧 */
    var state: Parcelable? = null
}

/**
 * 浏览页会话：即使 Activity 实例真的被销毁（系统回收、返回书架后重进、
 * 深色模式导致的重建），也能回到原来的服务器和目录层级。
 *
 * - 内存态 nav：同一进程内重建时直接用，最快。
 * - 磁盘态：只存「服务器 URL + 路径 + 目录栈 + 滚动位置」，密码不重复落盘，
 *   恢复时从 BookStore 的服务器列表里按 URL 取完整配置；服务器被删掉就自动失效。
 * - dirCache：目录懒缓存随进程存活，重建后返回上一级依旧瞬间出内容，
 *   不用重新拉取，也不会闪一下空白。
 */
internal object BrowseSession {
    private const val PREF = "browse_session"
    private const val K_URL = "srv_url"
    private const val K_PATH = "path"
    private const val K_TITLE = "title"
    private const val K_STACK = "stack"
    private const val K_SCROLL = "scroll"

    internal data class Nav(
        val server: ServerConfig,
        val path: String,
        val title: String,
        val stack: List<Pair<String, String>>,
        val scroll: Int,
    )

    internal val dirCache = ConcurrentHashMap<String, DirCache>()

    @Volatile
    private var memory: Nav? = null

    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun stackJson(stack: List<Pair<String, String>>): String {
        val a = JSONArray()
        stack.forEach { (p, t) -> a.put(JSONArray().put(p).put(t)) }
        return a.toString()
    }

    private fun parseStack(raw: String?): List<Pair<String, String>> {
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val a = JSONArray(raw)
            (0 until a.length()).mapNotNull { i ->
                val e = a.optJSONArray(i) ?: return@mapNotNull null
                e.optString(0, "") to e.optString(1, "")
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    internal fun save(
        ctx: Context,
        cfg: ServerConfig?,
        path: String,
        title: String,
        stack: List<Pair<String, String>>,
        scroll: Int,
    ) {
        if (cfg == null || path.isBlank()) {
            clear(ctx)
            return
        }
        val nav = Nav(cfg, path, title, stack, scroll)
        memory = nav
        sp(ctx).edit()
            .putString(K_URL, cfg.url)
            .putString(K_PATH, path)
            .putString(K_TITLE, title)
            .putString(K_STACK, stackJson(stack))
            .putInt(K_SCROLL, scroll)
            .apply()
    }

    internal fun load(ctx: Context): Nav? {
        memory?.let { return it }
        val p = sp(ctx)
        val url = p.getString(K_URL, null) ?: return null
        val cfg = try {
            BookStore.servers(ctx).firstOrNull { it.url == url }
        } catch (_: Exception) {
            null
        } ?: return null
        val path = p.getString(K_PATH, "") ?: ""
        if (path.isBlank()) return null
        return Nav(
            cfg, path, p.getString(K_TITLE, "") ?: "",
            parseStack(p.getString(K_STACK, null)), p.getInt(K_SCROLL, -1),
        ).also { memory = it }
    }

    internal fun clear(ctx: Context) {
        memory = null
        sp(ctx).edit().clear().apply()
    }
}

/**
 * 浏览页：WiFi 传书 + WebDAV / SMB / OPDS 服务器。
 *
 * 目录读取全部在后台完成，并且是「渐进式」的：进入目录先清空，feed 边解析边分批回填，
 * 每批之间留很短的间隔，用户看到的是条目陆续淡入，而不是卡在转圈后一次性砸出来。
 * 翻到接近底部时自动取下一页，一次只取一页；目录封面也只预取可视区域附近的几项。
 */
class BrowseActivity : ThemedActivity() {

    private lateinit var binding: ActivityBrowseBinding
    private lateinit var opdsAdapter: OpdsAdapter

    private val bg = Executors.newSingleThreadExecutor()
    // 独立的多线程池：目录请求即使卡住也不会堵住下一次导航（结果用 token 作废）
    private val feedExec = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "opds-feed").apply { isDaemon = true }
    }
    private val coversExec = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "opds-covers").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    /** 网格缩放面板 / 手势反馈 */
    private var zoomPopup: PopupWindow? = null
    private var zoomRefresh: (() -> Unit)? = null
    private var zoomToast: Toast? = null
    private var pinchStartSpan = 1f
    private var lastZoomStepAt = 0L

    private var server: ServerConfig? = null
    private var currentPath = ""
    private var currentTitle = ""
    private val pathStack = ArrayDeque<Pair<String, String>>()  // 路径 → 显示名
    private var rows: List<Row> = emptyList()
    private var opdsNext: String? = null
    /** 搜索结果是本地虚拟层级：会话恢复、Bundle 恢复、搜索入口显隐都要把它当特例 */
    private val searchLevelPrefix = "manreader://search/"
    private var searchRequestToken = 0
    private var loadingMore = false
    private var chainLoads = 0        // 短目录时最多自动续两页，避免一口气拉完整个库
    private var feedToken = 0

    private val folderCovers = ConcurrentHashMap<String, String>()
    private val coverQueued = HashSet<String>()

    /**
     * 目录懒缓存：只用于「返回上一级」时瞬间恢复。
     * 进入下一级一律实时拉取，不做任何前置探测（点击目录必须零等待）。
     */
    private val dirCache: ConcurrentHashMap<String, DirCache> get() = BrowseSession.dirCache

    /**
     * 会话恢复目标位置（-1 表示无）。
     * 恢复走完全独立的「一次性拉取 → 一次性提交 → 一次性定位」路径，
     * 不参与渐进分批管线，从根上避免「分批上屏期间位置被冲掉」的竞态。
     */
    private var pendingScroll = -1

    private val BATCH = 18            // 每批条目数
    private val BATCH_GAP = 26L       // 每批之间的间隔（毫秒）

    /** 漫画 / 可阅读文件的扩展名：占位图用「图书」而不是「文件夹 / 文档」 */
    private val BOOK_EXTS = setOf("zip", "cbz", "rar", "cbr", "7z", "pdf")

    /** 自动加载与封面预取都做去抖，滚动时不重复触发 */
    private val doLoadMore = Runnable { loadMoreOpds(retry = false) }
    private val coverRefresh = Runnable { prefetchVisibleFolderCovers() }

    /**
     * 根页面 / WebDAV·SMB 目录的卡片网格。
     * 列数按 Material 窗口尺寸断点（600 / 840 / 1200dp）自适应；
     * 卡片高度由「卡片宽度」和「屏幕可用高度」共同决定，字号随之缩放，
     * 因此手机竖屏、横屏、平板上都不会出现固定写死的小条目。
     */
    private inner class RowsAdapter : RecyclerView.Adapter<RowsAdapter.VH>() {

        inner class VH(val b: ItemRemoteBinding) : RecyclerView.ViewHolder(b.root)

        /**
         * 主页行（WiFi / 添加 / 服务器）与目录行（Row.Entry）各用一套尺寸：
         * 服务器卡片接近方形，目录 / 书籍卡片保持漫画开本比例，互不干扰。
         */
        var homeCardH = (120 * resources.displayMetrics.density).toInt()
        var entryCardH = (120 * resources.displayMetrics.density).toInt()
        var homeIconSp = 28f
        var homeNameSp = 14f
        var entryIconSp = 28f
        var entryNameSp = 14f

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemRemoteBinding.inflate(layoutInflater, parent, false)
            b.root.layoutParams.height = homeCardH
            return VH(b)
        }

        override fun getItemCount() = rows.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val b = holder.b
            val row = rows[position]
            val isEntry = row is Row.Entry
            val h = if (isEntry) entryCardH else homeCardH
            if (b.root.layoutParams.height != h) {
                b.root.layoutParams.height = h
                b.root.requestLayout()
            }
            b.tvIcon.textSize = if (isEntry) entryIconSp else homeIconSp
            b.tvName.textSize = if (isEntry) entryNameSp else homeNameSp

            when (row) {
                is Row.Wifi -> {
                    b.tvIcon.text = "📶"
                    b.tvName.text = "WiFi 传书"
                    b.tvSub.text = "局域网内免数据线传书"
                    b.tvSize.text = "电脑浏览器上传"
                }
                is Row.AddServer -> {
                    b.tvIcon.text = "＋"
                    b.tvName.text = "添加服务器"
                    b.tvSub.text = "WebDAV · SMB · OPDS"
                    b.tvSize.text = "点击新建"
                }
                is Row.Svc -> {
                    val cfg = row.cfg
                    b.tvIcon.text = when (cfg.type) {
                        "smb" -> "🖥"
                        "opds" -> "📚"
                        else -> "🌐"
                    }
                    b.tvName.text = cfg.name
                    b.tvSub.text = cfg.url.removePrefix("http://").removePrefix("https://")
                        .removePrefix("smb://")
                    b.tvSize.text = when (cfg.type) {
                        "smb" -> "SMB · 长按管理"
                        "opds" -> "OPDS · 长按管理"
                        else -> "WebDAV · 长按管理"
                    }
                }
                is Row.Entry -> {
                    b.tvIcon.text = when {
                        row.item.isDir -> "📁"
                        extOf(row.item.name).lowercase() in BOOK_EXTS -> "📖"
                        else -> "📄"
                    }
                    b.tvName.text = row.item.name
                    b.tvSub.text = if (row.item.isDir) "文件夹" else "可阅读文件"
                    b.tvSize.text = if (row.item.isDir) "点击进入" else formatSize(row.item.size)
                }
            }
            b.root.setOnClickListener { onRowTap(row) }
            b.root.setOnLongClickListener {
                when (row) {
                    is Row.Svc -> {
                        showServerMenu(row.cfg, b.root)
                        true
                    }
                    is Row.Entry -> {
                        copyName(row.item.name)
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private lateinit var rowsAdapter: RowsAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBrowseBinding.inflate(layoutInflater)
        setContentView(binding.root)

        Tabs.setup(this, Tabs.BROWSE)
        rowsAdapter = RowsAdapter()
        binding.listRemote.layoutManager = GridLayoutManager(this, cardColumns())
        binding.listRemote.adapter = rowsAdapter
        refreshCardMetrics()
        binding.btnAdd.setOnClickListener { ServerDialogs.add(this) { showRoot() } }
        binding.btnSearch.setOnClickListener { showSearchDialog() }
        binding.btnZoom.setOnClickListener { showZoomMenu() }
        binding.btnBack.setOnClickListener { navigateBack() }
        // 恢复会话后可能停在很深的目录：长按返回一步回到服务器列表
        binding.btnBack.setOnLongClickListener {
            if (server != null) {
                showRoot()
                Toast.makeText(this, "已回到服务器列表", Toast.LENGTH_SHORT).show()
                true
            } else false
        }

        opdsAdapter = OpdsAdapter(
            auth = { AuthCredentials(server?.user ?: "", server?.pass ?: "") },
            onTap = { e -> onOpdsTap(e) },
            onLongTap = { e, v -> showOpdsLongMenu(e, v) },
            onMore = { loadMoreOpds(retry = true) },
        )
        binding.gridOpds.layoutManager = GridLayoutManager(this, gridColumns())
        binding.gridOpds.adapter = opdsAdapter
        binding.gridOpds.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0) {
                    main.removeCallbacks(coverRefresh)
                    main.postDelayed(coverRefresh, 90)
                }
                if (dy > 0) maybeLoadMore(nearBottom = true)
            }
        })
        // 双指捏合缩放（单指滚动 / 点击 / 长按完全不受影响）
        attachPinchZoom(binding.gridOpds)
        attachPinchZoom(binding.listRemote)
        // 等首帧布局完成后再应用列数与卡片比例，此时才有真实的列表宽度
        binding.root.post { if (!isFinishing) applyGridZoom() }

        val saved = savedInstanceState
        val json = intent.getStringExtra("server")
        when {
            // 进程被系统回收后重建：回到原来的服务器和目录层级，而不是浏览首页
            saved != null && !saved.getString("b_srv_type").isNullOrBlank() -> {
                val nav = navFromBundle(saved)
                if (nav != null) restoreNav(nav) else showRoot()
            }
            json != null -> {
                val o = org.json.JSONObject(json)
                openServer(
                    ServerConfig(
                        o.getString("type"), o.getString("name"), o.getString("url"),
                        o.optString("user", ""), o.optString("pass", "")
                    )
                )
            }
            // 切 Tab 时实例被复用，onCreate 不会重跑；能走到这里说明实例确实被销毁过
            // （返回书架后再进 / 主题重建 / 系统回收），用会话状态把层级续上。
            else -> {
                val nav = BrowseSession.load(this)
                if (nav != null) restoreNav(nav) else showRoot()
            }
        }
    }

    /** 实例被销毁前把导航状态写进会话；切 Tab、返回书架、退到后台都会经过这里 */
    override fun onStop() {
        saveSession()
        super.onStop()
    }

    private fun captureScroll(): Int {
        val lm = if (server?.type == "opds") binding.gridOpds.layoutManager
        else binding.listRemote.layoutManager
        return (lm as? GridLayoutManager)?.findFirstVisibleItemPosition()?.coerceAtLeast(0) ?: 0
    }

    private fun saveSession() {
        val cfg = server ?: return
        if (currentPath.isBlank()) return
        // 搜索结果是本地虚拟层级，无法从网络恢复：不落会话，
        // 磁盘里保留的仍是发起搜索那一层的会话。
        if (currentPath.startsWith(searchLevelPrefix)) return
        val scroll = captureScroll()
        // 让「返回上一级用缓存瞬间恢复」也带上当前层的滚动位置与精确布局状态
        dirCache[cacheKey(cfg, currentPath)]?.let { c ->
            c.scroll = scroll
            c.state = listStateOf(cfg.type)
        }
        BrowseSession.save(this, cfg, currentPath, currentTitle, pathStack.toList(), scroll)
    }

    /** 当前活跃列表的 LayoutManager 精确状态（位置 + 像素偏移），存进目录缓存供原子恢复 */
    private fun listStateOf(type: String?): Parcelable? {
        val lm = if (type == "opds") binding.gridOpds.layoutManager
        else binding.listRemote.layoutManager
        return (lm as? GridLayoutManager)?.onSaveInstanceState()
    }

    /** 横竖屏自行处理：只更新网格列数与卡片尺寸，目录状态、请求、滚动位置全部保留 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 列数、卡片高度、封面比例一起重算：横竖屏可用高度变化时行数要重新对齐
        applyGridZoom()
        binding.gridOpds.post {
            if (!isFinishing) prefetchVisibleFolderCovers()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // 同时落一份会话：系统回收后即使不走 onCreate 的 Bundle 分支也能恢复
        saveSession()
        val cfg = server ?: return
        outState.putString("b_srv_type", cfg.type)
        outState.putString("b_srv_name", cfg.name)
        outState.putString("b_srv_url", cfg.url)
        outState.putString("b_srv_user", cfg.user)
        outState.putString("b_srv_pass", cfg.pass)
        // 搜索结果层无法从网络恢复：Bundle 回退存「发起搜索的那一层」，
        // 重建后至少回到一个能正常加载的真实层级。
        val onSearchLevel = currentPath.startsWith(searchLevelPrefix)
        outState.putString(
            "b_path",
            if (onSearchLevel) pathStack.lastOrNull()?.first ?: "" else currentPath,
        )
        outState.putString(
            "b_title",
            if (onSearchLevel) pathStack.lastOrNull()?.second ?: "" else currentTitle,
        )
        outState.putStringArray("b_stack_paths", pathStack.map { it.first }.toTypedArray())
        outState.putStringArray("b_stack_titles", pathStack.map { it.second }.toTypedArray())
        // 按当前活跃列表（OPDS 网格 / WebDAV·SMB 列表）取位置，两种服务器都不会丢
        captureScroll().takeIf { it >= 0 }?.let { outState.putInt("b_scroll", it) }
    }

    private fun navFromBundle(st: Bundle): BrowseSession.Nav? {
        val cfg = ServerConfig(
            st.getString("b_srv_type") ?: return null,
            st.getString("b_srv_name") ?: "",
            st.getString("b_srv_url") ?: "",
            st.getString("b_srv_user") ?: "",
            st.getString("b_srv_pass") ?: "",
        )
        val paths = st.getStringArray("b_stack_paths") ?: emptyArray()
        val titles = st.getStringArray("b_stack_titles") ?: emptyArray()
        val stack = paths.indices.map { i -> paths[i] to titles.getOrElse(i) { "" } }
        return BrowseSession.Nav(
            cfg, st.getString("b_path")?.takeIf { it.isNotBlank() } ?: cfg.url,
            st.getString("b_title") ?: "", stack, st.getInt("b_scroll", -1),
        )
    }

    /** Bundle 与会话两种来源走同一条恢复路径：只补导航状态，不重复进入目录栈 */
    private fun restoreNav(nav: BrowseSession.Nav) {
        server = nav.server
        currentTitle = nav.title
        pathStack.clear()
        pathStack.addAll(nav.stack)
        binding.btnBack.visibility = View.VISIBLE
        binding.btnAdd.visibility = View.GONE
        binding.tvPath.visibility = View.VISIBLE
        pendingScroll = nav.scroll
        navigateTo(nav.path, nav.title, push = false, direction = 0)
    }

    private fun gridColumns(): Int {
        BookStore.gridCols(this).takeIf { it > 0 }?.let { return it }
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        return minOf(6, maxOf(3, (widthDp / 110).toInt()))
    }

    /** 卡片列数：用户设过就用设置值，否则按 Material 尺寸断点自适应 */
    private fun cardColumns(): Int {
        BookStore.gridCols(this).takeIf { it > 0 }?.let { return it }
        val dm = resources.displayMetrics
        val wDp = dm.widthPixels / dm.density
        return when {
            wDp < 360 -> 1
            wDp < 600 -> 2
            wDp < 840 -> 3
            wDp < 1200 -> 4
            else -> 5
        }
    }

    /**
     * 动态卡片尺寸：宽度按「列数 + 间距」算，高度只由卡片宽度决定。
     * 目录 / 书籍卡片按漫画开本 1:0.70（日漫单行本 182×128mm）；
     * 浏览主页的服务器卡片独立用接近方形的 1:1 比例，与目录 / 书籍区分，
     * 只保底一个可读性最低高度，列数再多文字也不会挤成一团。
     */
    private fun refreshCardMetrics() {
        if (!::rowsAdapter.isInitialized) return
        val dm = resources.displayMetrics
        val cols = cardColumns().coerceAtLeast(1)
        val gapPx = (10 * dm.density).toInt()
        val sidePx = (20 * dm.density).toInt()
        val cardW = ((dm.widthPixels - sidePx - gapPx * (cols - 1)) / cols).coerceAtLeast(1)
        // 主页服务器卡：接近方形，最低高度兜底可读性
        val homeH = cardW.coerceAtLeast((88f * dm.density).toInt())
        // 目录 / 文件卡：漫画开本比例，与 OPDS 网格一致
        val entryH = (cardW / BookStore.MANGA_COVER_RATIO).toInt()
            .coerceAtLeast((84f * dm.density).toInt())
        rowsAdapter.homeCardH = homeH
        rowsAdapter.entryCardH = entryH
        val homeHDp = homeH / dm.density
        rowsAdapter.homeIconSp = (homeHDp * 0.24f).coerceIn(22f, 40f)
        rowsAdapter.homeNameSp = (homeHDp * 0.105f).coerceIn(12.5f, 16.5f)
        val entryHDp = entryH / dm.density
        rowsAdapter.entryIconSp = (entryHDp * 0.23f).coerceIn(20f, 34f)
        rowsAdapter.entryNameSp = (entryHDp * 0.105f).coerceIn(12.5f, 16.5f)
        if (rows.isNotEmpty()) rowsAdapter.notifyDataSetChanged()
    }

    // ---------- 网格缩放：右上角二级菜单 + 双指捏合 ----------

    private fun gridAvailHeight(): Float =
        binding.contentFrame.height.takeIf { it > 0 }?.toFloat()
            ?: (resources.displayMetrics.heightPixels * 0.72f)

    private fun gridCardWidth(cols: Int): Float {
        val dm = resources.displayMetrics
        val side = 12f * dm.density
        val gap = 10f * dm.density
        return ((dm.widthPixels - side - gap * (cols - 1)) / cols)
            .coerceAtLeast(1f)
    }

    /** 当前一屏大约能放几行：仅用于提示文案，不参与任何布局计算 */
    private fun effectiveRows(): Int {
        val dm = resources.displayMetrics
        val rowH = gridCardWidth(gridColumns()) / BookStore.MANGA_COVER_RATIO + 46f * dm.density + 10f * dm.density
        return (gridAvailHeight() / rowH).toInt().coerceIn(2, 10)
    }

    /** 封面宽高比固定为漫画开本 0.70（日漫单行本 182×128mm），高度只随列数变化 */
    private fun computeCoverRatio(@Suppress("UNUSED_PARAMETER") cols: Int): Float = BookStore.MANGA_COVER_RATIO

    /** 把列数 / 行数一并应用到两个网格，改动后重新对齐封面预取窗口 */
    private fun applyGridZoom() {
        if (!::opdsAdapter.isInitialized || !::rowsAdapter.isInitialized) return
        val cols = gridColumns()
        (binding.gridOpds.layoutManager as? GridLayoutManager)?.spanCount = cols
        (binding.listRemote.layoutManager as? GridLayoutManager)?.spanCount = cardColumns()
        val ratio = computeCoverRatio(cols)
        opdsAdapter.setCoverRatio(ratio)
        // 只改可见项的封面比例并重新测量，不 notifyDataSetChanged：
        // 连续捏合时封面不会反复回到占位图，列表也不跳
        for (i in 0 until binding.gridOpds.childCount) {
            val cover = binding.gridOpds.getChildAt(i)
                .findViewById<RatioImageView>(R.id.imgCover)
            if (cover != null && cover.ratio != ratio) {
                cover.ratio = ratio
                cover.requestLayout()
            }
        }
        refreshCardMetrics()
        main.removeCallbacks(coverRefresh)
        main.postDelayed(coverRefresh, 120)
        zoomRefresh?.invoke()
    }

    /** 右上角锚定的二级面板：列数 / 行数各自用加减控制，改动即时生效且持久化 */
    private fun showZoomMenu() {
        if (zoomPopup?.isShowing == true) {
            zoomPopup?.dismiss()
            return
        }
        val b = DialogGridZoomBinding.inflate(layoutInflater)
        val dm = resources.displayMetrics
        val width = min(300f * dm.density, dm.widthPixels * 0.9f).toInt()
        val popup = PopupWindow(b.root, width, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = 10f * dm.density
            animationStyle = R.style.OptionPopupAnimation
        }

        fun refresh() {
            val cols = gridColumns()
            b.tvCols.text = cols.toString()
            b.tvSummary.text = "每行 $cols 列 · 漫画开本比例，约 ${effectiveRows()} 行/屏"
            b.btnColsMinus.alpha = if (cols > 2) 1f else 0.35f
            b.btnColsPlus.alpha = if (cols < 8) 1f else 0.35f
        }
        b.btnColsMinus.setOnClickListener {
            BookStore.setGridCols(this, (gridColumns() - 1).coerceIn(2, 8)); applyGridZoom()
        }
        b.btnColsPlus.setOnClickListener {
            BookStore.setGridCols(this, (gridColumns() + 1).coerceIn(2, 8)); applyGridZoom()
        }
        b.btnReset.setOnClickListener {
            BookStore.setGridCols(this, 0)
            applyGridZoom()
        }
        b.btnDone.setOnClickListener { popup.dismiss() }
        zoomRefresh = { refresh() }
        popup.setOnDismissListener { zoomRefresh = null; zoomPopup = null }
        refresh()

        b.root.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val h = b.root.measuredHeight
        val loc = IntArray(2)
        binding.btnZoom.getLocationOnScreen(loc)
        val margin = (12 * dm.density).toInt()
        val maxX = (dm.widthPixels - width - margin).coerceAtLeast(margin)
        val x = (loc[0] + binding.btnZoom.width - width).coerceIn(margin, maxX)
        val maxY = (dm.heightPixels - h - margin).coerceAtLeast(margin)
        val y = (loc[1] + binding.btnZoom.height + (4 * dm.density).toInt()).coerceIn(margin, maxY)
        try {
            popup.showAtLocation(binding.btnZoom.rootView, Gravity.TOP or Gravity.START, x, y)
            zoomPopup = popup
        } catch (_: Exception) {
            Toast.makeText(this, "当前窗口无法显示缩放面板", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 双指捏合缩放。关键：单指事件一律交回 RecyclerView（返回 false），
     * 竖向滚动、点击、长按、长按菜单都不受影响；只有确实存在两根手指时才
     * 消费事件，并主动清掉子 View 的按压态，避免捏合时列表跟着滚或误触卡片。
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachPinchZoom(rv: RecyclerView) {
        val detector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                pinchStartSpan = d.currentSpan.coerceAtLeast(1f)
                rv.stopScroll()
                return true
            }

            override fun onScale(d: ScaleGestureDetector): Boolean {
                val span = d.currentSpan.coerceAtLeast(1f)
                val ratio = span / pinchStartSpan
                // 张开 = 内容放大 = 列数减少；捏合 = 列数增多
                if (ratio > 1.18f || ratio < 0.85f) {
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastZoomStepAt > 110L) {
                        val delta = if (ratio > 1.18f) -1 else 1
                        val current = gridColumns()
                        val next = (current + delta).coerceIn(2, 8)
                        if (next != current) {
                            BookStore.setGridCols(this@BrowseActivity, next)
                            applyGridZoom()
                            showZoomToast("每行 $next 列 · 约 ${effectiveRows()} 行")
                        }
                        lastZoomStepAt = now
                    }
                    pinchStartSpan = span
                }
                return true
            }
        })
        // 从第二根手指落下到「所有手指抬起」视为一次捏合会话，整段都消费事件；
        // 否则双指松开一支后剩下的 ACTION_UP 会落到卡片上触发一次误点击。
        var session = false
        rv.setOnTouchListener { _, e ->
            detector.onTouchEvent(e)
            val action = e.actionMasked
            // 每次新的单指手势都复位会话：若上一次双指被系统打断而没收到 UP，
            // 残留 session=true 会把后续单指滚动全部吃掉，表现为「列表滑不动」。
            if (action == MotionEvent.ACTION_DOWN) session = false
            if (action == MotionEvent.ACTION_POINTER_DOWN || e.pointerCount >= 2) {
                if (!session) rv.cancelPendingInputEvents()  // 取消子 View 已排队的长按
                session = true
            }
            val consume = session
            if (consume) {
                rv.stopScroll()
                for (i in 0 until rv.childCount) rv.getChildAt(i).isPressed = false
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                session = false
            }
            consume
        }
    }

    private fun showZoomToast(msg: String) {
        val t = zoomToast ?: Toast.makeText(this, msg, Toast.LENGTH_SHORT).also { zoomToast = it }
        t.setText(msg)
        t.show()
    }

    /** 长按服务器：连接 / 编辑 / 删除（CRUD 的 U 与 D） */
    private fun showServerMenu(cfg: ServerConfig, anchor: View) {
        OptionDialogs.actionsAt(
            this, anchor, cfg.name, listOf("连接", "编辑", "删除")
        ) { which ->
            when (which) {
                0 -> openServer(cfg)
                1 -> ServerDialogs.edit(this, cfg) { showRoot() }
                2 -> AlertDialog.Builder(this)
                    .setTitle("删除服务器")
                    .setMessage("确定删除「${cfg.name}」？只移除本机连接配置，不会删除服务器上的文件。")
                    .setPositiveButton("删除") { _, _ ->
                        BookStore.removeServer(this, cfg)
                        Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show()
                        showRoot()
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    /** 浏览 Tab 已选中时再次点击：无论当前在服务器还是深层目录，都回服务器主页 */
    fun returnToBrowseHome() {
        val insideServer = server != null
        if (insideServer) {
            showRoot()
        } else {
            // 已在主页也给一次轻微缩放反馈，避免用户以为没响应（不再弹 Toast）
            binding.contentFrame.animate().cancel()
            binding.contentFrame.alpha = 0.72f
            binding.contentFrame.scaleX = 0.985f
            binding.contentFrame.scaleY = 0.985f
            binding.contentFrame.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(180L).start()
            binding.listRemote.scrollToPosition(0)
        }
    }

    // ---------- 根页面 ----------

    private fun showRoot() {
        // 用户主动回到主页：清掉会话，下次再进浏览就从主页开始
        BrowseSession.clear(this)
        server = null
        currentPath = ""
        currentTitle = ""
        pathStack.clear()
        pendingScroll = -1
        resetFeedState()
        animateLevel(-1)
        binding.tvTitle.text = "浏览"
        binding.btnBack.visibility = View.GONE
        binding.btnAdd.visibility = View.VISIBLE
        binding.tvPath.visibility = View.VISIBLE
        binding.tvPath.text = "WiFi 传书 · WebDAV · SMB · OPDS　｜　长按卡片可管理 · 右上角「缩放」或双指捏合可调整网格"
        binding.pbLoading.visibility = View.GONE
        binding.tvEmpty.visibility = View.GONE
        showGrid(false)

        val list = mutableListOf<Row>()
        list.add(Row.Wifi)
        BookStore.servers(this).forEach { list.add(Row.Svc(it)) }
        list.add(Row.AddServer)
        rows = list
        rowsAdapter.notifyDataSetChanged()
    }

    /** 换目录：取消旧请求、清空旧数据，为「先空后渐进」做准备 */
    private fun resetFeedState() {
        feedToken++
        searchRequestToken++
        main.removeCallbacks(doLoadMore)
        main.removeCallbacks(coverRefresh)
        coverQueued.clear()
        opdsNext = null
        updateSearchButton()
        loadingMore = false
        chainLoads = 0
        opdsAdapter.submit(emptyList(), null)
        opdsAdapter.setFooterLoading(false)
        rows = emptyList()
        rowsAdapter.notifyDataSetChanged()
    }

    // ---------- 服务器 ----------

    private fun openServer(cfg: ServerConfig) {
        server = cfg
        currentTitle = cfg.name
        pathStack.clear()
        pendingScroll = -1
        binding.btnBack.visibility = View.VISIBLE
        binding.btnAdd.visibility = View.GONE
        binding.tvPath.visibility = View.VISIBLE

        val start = when (cfg.type) {
            "smb" -> SmbClient.normalize(cfg.url)
            "webdav" -> {
                var u = cfg.url.trim()
                if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) u = "http://$u"
                if (!u.endsWith("/")) u += "/"
                u
            }
            else -> cfg.url.trim()
        }
        navigateTo(start, cfg.name, push = false, direction = 1)
    }

    /** direction: 1 = 进入下一层（右侧滑入），-1 = 返回上一层（左侧滑入），0 = 不动 */
    private fun navigateTo(path: String, title: String, push: Boolean, direction: Int = 1) {
        val cfg = server ?: return
        if (push) rememberScroll()
        // 只有「返回上一级」吃缓存；进入下一级一律实时读取，点击后立刻开始加载，
        // 不再有 HEAD / PROPFIND 之类的前置探测，也不再有额外的一跳延迟。
        // direction = 0 是「会话恢复」：不是进入下一级，可以放心吃目录快照，
        // 让重建后的页面瞬间出内容，不必重新拉一次网络。
        performNavigate(cfg, path, title, push, direction, direction <= 0)
    }

    /** 真正切换层级：命中懒缓存就瞬间回填，否则实时拉取并写入缓存 */
    private fun performNavigate(
        cfg: ServerConfig,
        path: String,
        title: String,
        push: Boolean,
        direction: Int,
        fromCache: Boolean,
    ) {
        if (push && currentPath.isNotBlank()) pathStack.addLast(currentPath to currentTitle)
        currentPath = path
        currentTitle = title
        val key = cacheKey(cfg, path)
        val cached = if (fromCache) dirCache[key]?.takeIf { it.loaded && it.type == cfg.type }
        else null
        resetFeedState()
        val token = feedToken
        updateHeader()
        animateLevel(direction)
        binding.tvEmpty.visibility = View.GONE

        if (cached != null) {
            binding.pbLoading.visibility = View.GONE
            renderCache(cfg, cached)
            return
        }
        binding.pbLoading.visibility = View.VISIBLE
        val c = dirCache.getOrPut(key) { DirCache(cfg.type, title) }
        c.title = title
        c.opds.clear()
        c.rows.clear()
        c.next = null
        c.loaded = false
        c.scroll = 0
        loadDirectory(cfg, path, token, c)
    }

    /** 二次加载的第二步：确认存在之后才拉全量目录，并同步写入懒缓存 */
    private fun loadDirectory(cfg: ServerConfig, path: String, token: Int, c: DirCache) {
        val auth = AuthCredentials(cfg.user, cfg.pass)
        when (cfg.type) {
            "opds" -> {
                showGrid(true)
                if (pendingScroll > 0) {
                    // 会话恢复：列表透明、走一次性恢复路径，绝不参与分批管线
                    binding.gridOpds.alpha = 0f
                    val want = pendingScroll
                    feedExec.execute { restoreOpds(cfg, path, token, c, want) }
                } else {
                    // 正常进入下一级：从顶部开始看，渐进分批上屏
                    binding.gridOpds.alpha = 1f
                    binding.gridOpds.scrollToPosition(0)
                    feedExec.execute {
                        var seq = 0
                        try {
                            RemoteClient.loadOpdsFeedStream(
                                path, auth, BATCH,
                                onBatch = { batch ->
                                    val delay = (seq++ * BATCH_GAP).coerceAtMost(2000L)
                                    postBatch(token, delay) {
                                        c.opds.addAll(batch)
                                        opdsAdapter.appendBatch(batch)
                                    }
                                },
                                onNext = { next ->
                                    main.post {
                                        if (isFinishing || token != feedToken) return@post
                                        c.next = next
                                        c.loaded = true
                                        c.stamp = System.currentTimeMillis()
                                        binding.pbLoading.visibility = View.GONE
                                        opdsNext = next
                                        opdsAdapter.setNext(next)
                                        if (opdsAdapter.realCount() == 0 && next == null) showEmpty()
                                        // 第一屏没填满时，最多自动补两页
                                        scheduleFillCheck(token)
                                    }
                                },
                            )
                        } catch (e: Exception) {
                            main.post {
                                if (isFinishing || token != feedToken) return@post
                                dirCache.remove(cacheKey(cfg, path))
                                binding.pbLoading.visibility = View.GONE
                                opdsAdapter.submit(emptyList(), null)
                                onFeedError(e)
                            }
                        }
                    }
                }
            }
            else -> {
                showGrid(false)
                if (pendingScroll > 0) {
                    // 会话恢复：一次性恢复路径
                    binding.listRemote.alpha = 0f
                    val want = pendingScroll
                    feedExec.execute { restoreList(cfg, path, token, c, want) }
                } else {
                    binding.listRemote.alpha = 1f
                    binding.listRemote.scrollToPosition(0)
                    feedExec.execute {
                        try {
                            val list: List<Row> = when (cfg.type) {
                                "webdav" -> RemoteClient.listWebDav(path, auth).map { Row.Entry(it) }
                                "smb" -> SmbClient.list(path, auth).map { Row.Entry(it) }
                                else -> emptyList()
                            }
                            list.chunked(20).forEachIndexed { i, chunk ->
                                postBatch(token, (i * BATCH_GAP).coerceAtMost(400)) {
                                    c.rows.addAll(chunk)
                                    rows = rows + chunk
                                    rowsAdapter.notifyDataSetChanged()
                                }
                            }
                            main.post {
                                if (isFinishing || token != feedToken) return@post
                                c.loaded = true
                                c.stamp = System.currentTimeMillis()
                                binding.pbLoading.visibility = View.GONE
                                if (rows.isEmpty()) showEmpty()
                            }
                        } catch (e: Exception) {
                            main.post {
                                if (isFinishing || token != feedToken) return@post
                                dirCache.remove(cacheKey(cfg, path))
                                binding.pbLoading.visibility = View.GONE
                                rows = emptyList()
                                rowsAdapter.notifyDataSetChanged()
                                onFeedError(e)
                            }
                        }
                    }
                }
            }
        }
    }

    /** 从懒缓存瞬间恢复某一级目录：条目、下一页地址、精确布局状态一起还原 */
    private fun renderCache(cfg: ServerConfig, c: DirCache) {
        // 缓存恢复走的是 c.scroll：这里必须把 pendingScroll 消费掉，
        // 否则残留值会让后续进入的子目录被误判成「会话恢复」而透明/回顶。
        // 会话恢复优先用会话里的位置，返回上一级用缓存里的 c.scroll
        val target = if (pendingScroll > 0) pendingScroll else c.scroll
        pendingScroll = -1
        showGrid(cfg.type == "opds")
        if (cfg.type == "opds") {
            binding.gridOpds.alpha = 1f
            opdsAdapter.submit(c.opds.toList(), c.next)
            opdsNext = c.next
            if (c.opds.isEmpty() && c.next == null) showEmpty()
            val lm = binding.gridOpds.layoutManager as? GridLayoutManager
            // 首选恢复保存的精确布局状态：由首次布局原子应用，
            // 没有「先渲染顶部再跳过去」的中间帧，也不受任何投递时序影响。
            // 没有状态（进程重建后的新缓存）才退回 scrollToPositionWithOffset。
            if (c.state != null) {
                lm?.onRestoreInstanceState(c.state)
            } else if (target > 0) {
                lm?.scrollToPositionWithOffset(
                    target.coerceIn(0, (c.opds.size - 1).coerceAtLeast(0)), 0
                )
            }
            binding.gridOpds.post {
                if (isFinishing) return@post
                prefetchVisibleFolderCovers()
            }
        } else {
            rows = c.rows.toList()
            rowsAdapter.notifyDataSetChanged()
            opdsNext = null
            if (rows.isEmpty()) showEmpty()
            val lm = binding.listRemote.layoutManager as? GridLayoutManager
            if (c.state != null) {
                lm?.onRestoreInstanceState(c.state)
            } else if (target > 0) {
                lm?.scrollToPositionWithOffset(
                    target.coerceIn(0, (rows.size - 1).coerceAtLeast(0)), 0
                )
            }
        }
    }

    private fun cacheKey(cfg: ServerConfig, path: String) =
        "${cfg.type}|${cfg.name}|${cfg.url}|$path"

    /** 进入下一层之前记下当前层的滚动位置与精确布局状态，返回时回到同一处 */
    private fun rememberScroll() {
        val cfg = server ?: return
        if (currentPath.isBlank()) return
        val c = dirCache[cacheKey(cfg, currentPath)] ?: return
        val lm = if (cfg.type == "opds") binding.gridOpds.layoutManager
        else binding.listRemote.layoutManager
        c.scroll = (lm as? GridLayoutManager)?.findFirstVisibleItemPosition()
            ?.coerceAtLeast(0) ?: 0
        c.state = (lm as? GridLayoutManager)?.onSaveInstanceState()
    }

    /** 分批回填到主线程；每个投递都带 token，切目录后旧批次自动作废 */
    private fun postBatch(token: Int, delay: Long, block: () -> Unit) {
        if (token != feedToken) return
        if (delay <= 0L) {
            main.post {
                if (!isFinishing && token == feedToken) {
                    block()
                    onRowsAdded()
                }
            }
        } else {
            main.postDelayed({
                if (!isFinishing && token == feedToken) {
                    block()
                    onRowsAdded()
                }
            }, delay)
        }
    }

    /** 渐进分批上屏后刷新可视区域的目录封面预取 */
    private fun onRowsAdded() {
        if (server?.type != "opds") return
        main.removeCallbacks(coverRefresh)
        main.postDelayed(coverRefresh, 120)
    }

    // ---------- 会话恢复：独立的一次性路径 ----------

    /**
     * OPDS 会话恢复：整页拉取直到覆盖原滚动位置（最多续 10 页），
     * 然后在主线程一次性提交、一次性定位、再显示。
     * 全程不与渐进分批管线交叉，不存在「批次陆续上屏冲掉位置」的竞态。
     */
    private fun restoreOpds(cfg: ServerConfig, path: String, token: Int, c: DirCache, want: Int) {
        val auth = AuthCredentials(cfg.user, cfg.pass)
        try {
            val all = mutableListOf<RemoteClient.OpdsEntry>()
            var next: String? = path
            var pages = 0
            while (next != null && pages < 10) {
                if (token != feedToken) return
                val feed = RemoteClient.loadOpdsFeed(next, auth)
                all.addAll(feed.entries)
                c.next = feed.nextUrl
                next = if (all.size > want) null else feed.nextUrl
                pages++
            }
            main.post {
                if (isFinishing || token != feedToken) return@post
                c.opds.addAll(all)
                c.loaded = true
                c.stamp = System.currentTimeMillis()
                opdsNext = c.next
                opdsAdapter.submit(all.toList(), c.next)
                binding.pbLoading.visibility = View.GONE
                pendingScroll = -1
                binding.gridOpds.alpha = 1f
                if (all.isEmpty() && c.next == null) {
                    showEmpty()
                    return@post
                }
                val target = want.coerceIn(0, (all.size - 1).coerceAtLeast(0))
                (binding.gridOpds.layoutManager as? GridLayoutManager)
                    ?.scrollToPositionWithOffset(target, 0)
                // 布局完成后再断言一次，防止列数变更等偶发布局把位置冲掉
                binding.gridOpds.post {
                    if (isFinishing || token != feedToken) return@post
                    (binding.gridOpds.layoutManager as? GridLayoutManager)
                        ?.scrollToPositionWithOffset(target, 0)
                    prefetchVisibleFolderCovers()
                }
            }
        } catch (e: Exception) {
            main.post {
                if (isFinishing || token != feedToken) return@post
                dirCache.remove(cacheKey(cfg, path))
                binding.pbLoading.visibility = View.GONE
                pendingScroll = -1
                binding.gridOpds.alpha = 1f
                opdsAdapter.submit(emptyList(), null)
                onFeedError(e)
            }
        }
    }

    /** WebDAV/SMB 会话恢复：全量拉取后一次性提交、定位、显示 */
    private fun restoreList(cfg: ServerConfig, path: String, token: Int, c: DirCache, want: Int) {
        val auth = AuthCredentials(cfg.user, cfg.pass)
        try {
            val list: List<Row> = when (cfg.type) {
                "webdav" -> RemoteClient.listWebDav(path, auth).map { Row.Entry(it) }
                "smb" -> SmbClient.list(path, auth).map { Row.Entry(it) }
                else -> emptyList()
            }
            main.post {
                if (isFinishing || token != feedToken) return@post
                c.rows.addAll(list)
                c.loaded = true
                c.stamp = System.currentTimeMillis()
                rows = list
                rowsAdapter.notifyDataSetChanged()
                binding.pbLoading.visibility = View.GONE
                pendingScroll = -1
                binding.listRemote.alpha = 1f
                if (rows.isEmpty()) {
                    showEmpty()
                    return@post
                }
                val target = want.coerceIn(0, rows.size - 1)
                (binding.listRemote.layoutManager as? GridLayoutManager)
                    ?.scrollToPositionWithOffset(target, 0)
                binding.listRemote.post {
                    if (isFinishing || token != feedToken) return@post
                    (binding.listRemote.layoutManager as? GridLayoutManager)
                        ?.scrollToPositionWithOffset(target, 0)
                }
            }
        } catch (e: Exception) {
            main.post {
                if (isFinishing || token != feedToken) return@post
                dirCache.remove(cacheKey(cfg, path))
                binding.pbLoading.visibility = View.GONE
                pendingScroll = -1
                binding.listRemote.alpha = 1f
                rows = emptyList()
                rowsAdapter.notifyDataSetChanged()
                onFeedError(e)
            }
        }
    }

    private fun showEmpty() {
        binding.tvEmpty.visibility = View.VISIBLE
        binding.tvEmpty.text = "这个目录里没有可显示的内容"
    }

    private fun onFeedError(e: Exception) {
        val msg = e.message ?: "未知错误"
        // 进入下一级是实时读取：目录被删/改名时这里直接 404，给一句明确提示，
        // 让用户自己返回上一级重新加载，而不需要额外发一次探测请求。
        val stale = msg.contains("404") || msg.contains("不存在") || msg.contains("Not Found")
        val dlg = AlertDialog.Builder(this)
            .setTitle(if (stale) "目录已不可用" else "读取失败")
            .setMessage(
                if (stale) "这个目录在服务器上已经不存在或已被改名：$msg\n\n请返回上一级重新加载列表。"
                else msg
            )
            .setPositiveButton(if (stale) "返回上一级" else "知道了") { _, _ ->
                if (stale) navigateBack()
            }
        if (stale) dlg.setNegativeButton("留在当前页", null)
        dlg.show()
    }

    private fun updateHeader() {
        binding.tvTitle.text = currentTitle.ifBlank { server?.name ?: "浏览" }
        val parts = mutableListOf<String>()
        server?.let { s -> if (currentTitle != s.name) parts.add(s.name) }
        pathStack.forEach { parts.add(it.second) }
        if (currentTitle.isNotBlank() && currentTitle != server?.name) parts.add(currentTitle)
        binding.tvPath.text = parts.joinToString(" › ")
        // 进入目录后根页面的「长按服务器卡片」提示会被面包屑覆盖，
        // 这里补一条常驻线索，否则「长按漫画加书架」这个唯一入口很难被发现
        if (server != null && parts.size > 1) binding.tvPath.append(" · 长按漫画可加入书架")
    }

    private fun showGrid(on: Boolean) {
        binding.gridOpds.visibility = if (on) View.VISIBLE else View.GONE
        binding.listRemote.visibility = if (on) View.GONE else View.VISIBLE
    }

    /** 进入 / 返回目录：内容整体从侧边轻微滑入 + 淡入，给用户「换了一层」的感知 */
    private fun animateLevel(direction: Int) {
        if (direction == 0) return
        val v = binding.contentFrame
        val title = binding.tvTitle
        val w = resources.displayMetrics.widthPixels.toFloat()
        val off = w * 0.13f * direction
        v.animate().cancel()
        title.animate().cancel()
        v.translationX = off
        v.alpha = 0.30f
        v.scaleX = 0.985f
        v.scaleY = 0.985f
        v.animate().translationX(0f).alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(270L).setInterpolator(DecelerateInterpolator(1.3f)).start()
        title.translationX = off * 0.30f
        title.alpha = 0.45f
        title.animate().translationX(0f).alpha(1f).setDuration(270L).start()
    }

    private fun navigateBack() {
        if (server == null) {
            // 主 Tab 各自单实例；根页面返回统一回书架，避免露出其它主入口
            Tabs.home(this)
            return
        }
        if (pathStack.isNotEmpty()) {
            val (url, title) = pathStack.removeLast()
            navigateTo(url, title, push = false, direction = -1)
        } else {
            showRoot()
        }
    }

    private fun onRowTap(row: Row) {
        when (row) {
            is Row.Wifi -> startActivity(Intent(this, WifiTransferActivity::class.java))
            is Row.AddServer -> ServerDialogs.add(this) { showRoot() }
            is Row.Svc -> openServer(row.cfg)
            is Row.Entry -> {
                if (row.item.isDir) {
                    navigateTo(
                        if (row.item.url.endsWith("/")) row.item.url else row.item.url + "/",
                        row.item.name,
                        push = true,
                        direction = 1,
                    )
                } else {
                    openRemoteFile(row.item.name, row.item.url, row.item.size, extOf(row.item.name))
                }
            }
        }
    }

    // ---------- OPDS 自动分页 ----------

    /** 接近底部时预取：留约两行的提前量，用户基本察觉不到加载 */
    private fun maybeLoadMore(nearBottom: Boolean) {
        if (opdsNext == null) return
        if (loadingMore || server?.type != "opds") return
        // 已经失败过就等用户主动点页脚重试，避免滚动时不停重发请求
        if (opdsAdapter.hasFooterError()) return
        if (nearBottom) {
            val lm = binding.gridOpds.layoutManager as? GridLayoutManager ?: return
            val last = lm.findLastVisibleItemPosition()
            val total = opdsAdapter.itemCount
            val threshold = gridColumns() * 2
            if (last < total - threshold - 1) return
        }
        main.removeCallbacks(doLoadMore)
        main.postDelayed(doLoadMore, 130)
    }

    /** 只在「第一页没撑满屏幕」时补一到两页，不做整库预取 */
    private fun scheduleFillCheck(token: Int) {
        binding.gridOpds.post {
            if (isFinishing || token != feedToken) return@post
            if (opdsNext == null) return@post
            if (chainLoads >= 2 || loadingMore) return@post
            val filled = binding.gridOpds.computeVerticalScrollRange() > binding.gridOpds.height
            if (!filled) {
                chainLoads++
                loadMoreOpds(retry = false)
            }
        }
    }

    private fun loadMoreOpds(retry: Boolean) {
        val cfg = server ?: return
        val next = opdsNext ?: return
        if (loadingMore) return
        if (!retry && opdsAdapter.hasFooterError()) return
        loadingMore = true
        val token = feedToken
        // 自动续页的条目也要写进当前层快照，返回上一级时不会只剩第一页
        val c = dirCache[cacheKey(cfg, currentPath)]
        opdsAdapter.setFooterLoading(true)
        feedExec.execute {
            try {
                val feed = RemoteClient.loadOpdsFeed(next, AuthCredentials(cfg.user, cfg.pass))
                feed.entries.chunked(BATCH).forEachIndexed { i, chunk ->
                    postBatch(token, (i * BATCH_GAP).coerceAtMost(400)) {
                        c?.opds?.addAll(chunk)
                        opdsAdapter.appendBatch(chunk)
                    }
                }
                main.post {
                    if (isFinishing || token != feedToken) return@post
                    loadingMore = false
                    opdsNext = feed.nextUrl
                    c?.next = feed.nextUrl
                    opdsAdapter.setFooterLoading(false)
                    opdsAdapter.setNext(feed.nextUrl)
                    scheduleFillCheck(token)
                }
            } catch (e: Exception) {
                main.post {
                    if (isFinishing || token != feedToken) return@post
                    loadingMore = false
                    opdsAdapter.setFooterLoading(false)
                    opdsAdapter.setFooterError(true)
                    Toast.makeText(this, "加载下一页失败：${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // ---------- 目录封面：只预取可视区域附近，最多 6 项一轮 ----------

    private fun prefetchVisibleFolderCovers() {
        val cfg = server ?: return
        if (cfg.type != "opds" || isFinishing) return
        val lm = binding.gridOpds.layoutManager as? GridLayoutManager ?: return
        val token = feedToken
        val cols = gridColumns()
        val from = (lm.findFirstVisibleItemPosition() - cols).coerceAtLeast(0)
        val to = (lm.findLastVisibleItemPosition() + cols * 2).coerceAtMost(opdsAdapter.realCount())
        val auth = AuthCredentials(cfg.user, cfg.pass)
        var scheduled = 0
        for (i in from until to) {
            val e = opdsAdapter.entryAt(i) ?: continue
            if (!e.isCatalog || e.thumb.isNotBlank()) continue
            val cached = folderCovers[e.url]
            if (cached != null) {
                if (cached.isNotBlank()) opdsAdapter.setCover(e.url, cached)
                continue
            }
            if (!coverQueued.add(e.url)) continue
            coversExec.execute {
                if (token != feedToken || isFinishing) return@execute
                val thumb = runCatching { firstChildCover(e.url, auth, 0) }.getOrNull().orEmpty()
                folderCovers[e.url] = thumb
                if (thumb.isNotBlank() && token == feedToken && !isFinishing) {
                    main.post { if (token == feedToken) opdsAdapter.setCover(e.url, thumb) }
                }
            }
            if (++scheduled >= 6) break
        }
    }

    /** 递归找第一个带封面的子节点，最多向下两级 */
    private fun firstChildCover(url: String, auth: AuthCredentials, depth: Int): String {
        if (depth > 2) return ""
        val feed = RemoteClient.loadOpdsExact(url, auth)
        val first = feed.entries.firstOrNull() ?: return ""
        if (first.thumb.isNotBlank()) return first.thumb
        feed.entries.firstOrNull { it.thumb.isNotBlank() }?.let { return it.thumb }
        return if (first.isCatalog) firstChildCover(first.url, auth, depth + 1) else ""
    }

    // ---------- OPDS 搜索 / 条目交互 ----------

    /** OPDS 服务器的每一层都显示搜索入口；服务器主页与本地搜索结果层不显示 */
    private fun updateSearchButton() {
        binding.btnSearch.visibility =
            if (server?.type == "opds" &&
                currentPath.isNotBlank() &&
                !currentPath.startsWith(searchLevelPrefix)
            ) {
                View.VISIBLE
            } else {
                View.GONE
            }
    }

    private fun showSearchDialog() {
        if (server?.type != "opds") return
        if (currentPath.isBlank() || currentPath.startsWith(searchLevelPrefix)) return
        val input = DialogInputs.inflate(this, "输入漫画或文件夹名称")
        val container = DialogInputs.wrapped(this, input, horizontalDp = 20)
        val dialog = AlertDialog.Builder(this)
            .setTitle("搜索「$currentTitle」")
            .setMessage("递归搜索当前层级下的所有子目录与漫画（大目录最多约 30 秒）")
            .setView(container)
            .setPositiveButton("搜索", null)
            .setNegativeButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val query = input.text.toString().trim()
                if (query.isEmpty()) {
                    input.error = "请输入搜索关键词"
                    return@setOnClickListener
                }
                dialog.dismiss()
                startRecursiveSearch(query)
            }
        }
        dialog.show()
        input.requestFocus()
        dialog.window?.setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        )
    }

    /**
     * 本地递归搜索：从当前层级开始 BFS 遍历所有子目录（每个目录跟完分页），
     * 名称包含关键词的条目——目录与漫画——都进结果。
     * - 单个子目录加载失败直接跳过，不影响其它分支；
     * - 有请求数（400 个 feed）、结果数（500 条）与时间（30 秒）三重上限，
     *   防止在超大目录上失控；
     * - 用户切走、进其它目录或再次搜索时通过 token 立即作废。
     */
    private fun startRecursiveSearch(query: String) {
        val cfg = server ?: return
        val startUrl = currentPath
        if (startUrl.isBlank()) return
        val feedAtStart = feedToken
        val request = ++searchRequestToken
        binding.pbLoading.visibility = View.VISIBLE
        feedExec.execute {
            val auth = AuthCredentials(cfg.user, cfg.pass)
            val q = query.lowercase()
            val results = LinkedHashMap<String, RemoteClient.OpdsEntry>()
            val pending = ArrayDeque<String>()
            val visited = HashSet<String>()
            pending.addLast(startUrl)
            visited.add(startUrl)
            val deadline = System.currentTimeMillis() + 30_000
            var feeds = 0
            fun cancelled(): Boolean =
                isFinishing || feedAtStart != feedToken || request != searchRequestToken

            while (pending.isNotEmpty() && feeds < 400 && results.size < 500 &&
                System.currentTimeMillis() < deadline
            ) {
                if (cancelled()) return@execute
                // 跟完单个目录的所有分页
                var url: String? = pending.removeFirst()
                while (url != null && feeds < 400 && results.size < 500 &&
                    System.currentTimeMillis() < deadline
                ) {
                    if (cancelled()) return@execute
                    val feed = try {
                        RemoteClient.loadOpdsFeed(url, auth)
                    } catch (e: Exception) {
                        null // 单个目录失败跳过，继续其它分支
                    }
                    if (feed == null) break
                    feeds++
                    for (e in feed.entries) {
                        if (e.title.lowercase().contains(q) && e.url !in results) {
                            results[e.url] = e
                        }
                        if (e.isCatalog && visited.add(e.url)) pending.addLast(e.url)
                    }
                    url = feed.nextUrl
                }
            }
            val scanned = feeds
            val found = results.values.toList()
            main.post {
                if (isFinishing || feedAtStart != feedToken || request != searchRequestToken) {
                    return@post
                }
                binding.pbLoading.visibility = View.GONE
                showSearchResults(found, query, scanned)
            }
        }
    }

    /** 搜索结果作为可返回的一层虚拟目录展示：点击、长按、进目录与普通层级完全一致 */
    private fun showSearchResults(
        list: List<RemoteClient.OpdsEntry>,
        query: String,
        scanned: Int,
    ) {
        if (list.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("没有找到")
                .setMessage("在 $scanned 个目录里没有找到名称包含「$query」的内容")
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        rememberScroll()
        pathStack.addLast(currentPath to currentTitle)
        currentPath = searchLevelPrefix + query
        currentTitle = "搜索：$query"
        resetFeedState()
        updateHeader()
        animateLevel(1)
        binding.tvEmpty.visibility = View.GONE
        showGrid(true)
        binding.gridOpds.alpha = 1f
        binding.gridOpds.scrollToPosition(0)
        binding.pbLoading.visibility = View.GONE
        opdsAdapter.submit(list, null)
        opdsNext = null
        binding.gridOpds.post {
            if (!isFinishing) prefetchVisibleFolderCovers()
        }
    }

    private fun onOpdsTap(e: RemoteClient.OpdsEntry) {
        if (e.isCatalog) {
            navigateTo(e.url, e.title, push = true, direction = 1)
            return
        }
        // 点击 = 直接流式阅读：不弹窗、不自动加入书架
        openOpdsBook(e, addToShelf = false)
    }

    /** 复制目录 / 漫画的显示名称；WebDAV、SMB 与 OPDS 共用 */
    private fun copyName(name: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("漫画或文件夹名称", name))
        Toast.makeText(this, "已复制名称：$name", Toast.LENGTH_SHORT).show()
    }

    /** 长按：加入书架与复制名称的入口在这里，点击不会再弹选项 */
    private fun showOpdsLongMenu(e: RemoteClient.OpdsEntry, anchor: View) {
        if (e.isCatalog) {
            val options = listOf("进入目录", "复制名称")
            OptionDialogs.actionsAt(this, anchor, e.title, options) { which ->
                when (options[which]) {
                    "进入目录" -> navigateTo(e.url, e.title, push = true, direction = 1)
                    "复制名称" -> copyName(e.title)
                }
            }
            return
        }
        val inShelf = BookStore.books(this).any { it.uri == e.url }
        val options = mutableListOf(
            if (e.pageStreamUrl.isNotBlank()) "直接阅读（OPDS 页流）"
            else "直接阅读（流式 / 不支持时缓存）"
        )
        if (inShelf) options.add("从书架移除")
        else {
            options.add("加入书架")
            options.add("加入书架并阅读")
        }
        options.add("复制名称")
        OptionDialogs.actionsAt(this, anchor, e.title, options) { which ->
            when (options[which]) {
                "复制名称" -> copyName(e.title)
                "从书架移除" -> {
                    BookStore.removeBook(this, e.url)
                    Toast.makeText(this, "已从书架移除", Toast.LENGTH_SHORT).show()
                }
                "加入书架" -> {
                    BookStore.addBooks(this, listOf(bookOf(e)))
                    Toast.makeText(this, "已加入书架，可在「阅读中」找到", Toast.LENGTH_SHORT).show()
                }
                "加入书架并阅读" -> openOpdsBook(e, addToShelf = true)
                else -> openOpdsBook(e, addToShelf = false)
            }
        }
    }

    private fun bookOf(e: RemoteClient.OpdsEntry): Book {
        val cfg = server
        return Book(
            id = e.url.hashCode().toLong().toString(),
            uri = e.url,
            name = e.title,
            size = e.size,
            type = when (e.ext.lowercase()) {
                "cbr", "rar" -> "rar"
                "7z" -> "7z"
                "pdf" -> "pdf"
                else -> "zip"
            },
            user = cfg?.user ?: "",
            pass = cfg?.pass ?: "",
            pseUrl = e.pageStreamUrl,
            pseCount = e.pageCount,
        )
    }

    private fun openOpdsBook(e: RemoteClient.OpdsEntry, addToShelf: Boolean) {
        val book = bookOf(e)
        if (addToShelf || BookStore.opdsHistory(this)) {
            BookStore.addBooks(this, listOf(book))
            val msg = if (addToShelf) "已加入书架" else "已记入「阅读中」"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
        startActivity(
            Intent(this, ReaderActivity::class.java).apply {
                putExtra("remoteUrl", e.url)
                putExtra("name", e.title)
                putExtra("type", book.type)
                putExtra("size", e.size)
                putExtra("user", book.user)
                putExtra("pass", book.pass)
                putExtra("pseUrl", book.pseUrl)
                putExtra("pseCount", book.pseCount)
            }
        )
    }

    // ---------- WebDAV / SMB 文件 ----------

    private fun openRemoteFile(name: String, url: String, size: Long, extHint: String) {
        val cfg = server ?: return
        val ext = extHint.ifBlank { extOf(name) }
        if (ext !in setOf("zip", "cbz", "rar", "cbr", "7z", "pdf")) {
            Toast.makeText(this, "暂不支持的格式：${if (ext.isBlank()) "未知" else ".$ext"}", Toast.LENGTH_SHORT).show()
            return
        }
        // HTTP(S) 上的 zip/cbz 也走流式阅读；服务器不支持 Range 时阅读器内部会自动回退缓存
        if ((ext == "zip" || ext == "cbz") && url.startsWith("http")) {
            startActivity(
                Intent(this, ReaderActivity::class.java).apply {
                    putExtra("remoteUrl", url)
                    putExtra("name", name)
                    putExtra("type", "zip")
                    putExtra("size", size)
                    putExtra("user", cfg.user)
                    putExtra("pass", cfg.pass)
                }
            )
            return
        }
        val auth = AuthCredentials(cfg.user, cfg.pass)
        val dlg = AlertDialog.Builder(this)
            .setTitle("正在下载到缓存")
            .setMessage(name)
            .setCancelable(false)
            .create()
        dlg.show()
        bg.execute {
            try {
                val fileName = if (name.endsWith(".$ext", true)) name else "$name.$ext"
                val file = when (cfg.type) {
                    "smb" -> SmbClient.download(url, auth, cacheDir, fileName, size)
                    else -> RemoteClient.download(url, auth, cacheDir, fileName, size)
                }
                val book = Book(
                    id = file.absolutePath.hashCode().toLong().toString(),
                    uri = "file://" + file.absolutePath,
                    name = name.removeSuffix(".$ext"),
                    size = file.length(),
                    type = if (ext == "cbz") "zip" else if (ext == "cbr") "rar" else ext,
                )
                BookStore.addBooks(this, listOf(book))
                main.post {
                    dlg.dismiss()
                    Toast.makeText(this, "已加入书架", Toast.LENGTH_SHORT).show()
                    startActivity(
                        Intent(this, ReaderActivity::class.java).putExtra("uri", book.uri)
                    )
                }
            } catch (e: Exception) {
                main.post {
                    dlg.dismiss()
                    AlertDialog.Builder(this)
                        .setTitle("下载失败")
                        .setMessage(e.message ?: "未知错误")
                        .setPositiveButton("知道了", null)
                        .show()
                }
            }
        }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes <= 0 -> ""
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / 1048576.0)
        else -> "%.2f GB".format(bytes / 1073741824.0)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        navigateBack()
    }

    override fun onDestroy() {
        super.onDestroy()
        zoomPopup?.dismiss()
        zoomRefresh = null
        main.removeCallbacks(doLoadMore)
        main.removeCallbacks(coverRefresh)
        coversExec.shutdownNow()
        feedExec.shutdownNow()
        bg.shutdown()
    }
}
