package com.manlu.reader

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.PopupWindow
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.recyclerview.widget.GridLayoutManager
import com.manlu.reader.databinding.ActivityMainBinding
import com.manlu.reader.databinding.DialogGridZoomBinding
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min

class MainActivity : ThemedActivity() {

    private lateinit var binding: ActivityMainBinding
    private val bg = Executors.newFixedThreadPool(2)
    private val main get() = mainExecutor
    private lateinit var adapter: BookAdapter
    private var showPrivate = false

    /** 当前书架实际展示的书目（refresh 时更新），批量操作按它解析选中项 */
    private var shownBooks: List<Book> = emptyList()

    private var zoomPopup: PopupWindow? = null
    private var zoomRefresh: (() -> Unit)? = null
    private var pinchStartSpan = 1f
    private var lastZoomStepAt = 0L
    private var zoomToast: Toast? = null

    private val pickFolder = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
    ) { uri -> uri?.let { importFolder(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BookStore.applySavedUiMode(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        Tabs.setup(this, Tabs.SHELF)

        adapter = BookAdapter(
            onTap = { book -> open(book) },
            onLongTap = { book, anchor -> showBookMenu(book, anchor) }
        )
        adapter.onToggleSelect = { book ->
            adapter.toggleSelected(book.id)
            updateSelectionBar()
        }
        binding.recyclerBooks.layoutManager = GridLayoutManager(this, columnCount())
        binding.recyclerBooks.adapter = adapter

        binding.btnImport.setOnClickListener { pickFolder.launch(null) }
        binding.btnPrivate.setOnClickListener { togglePrivateMode() }
        binding.btnZoom.setOnClickListener { showShelfZoomMenu() }
        binding.btnSelectAll.setOnClickListener { toggleSelectAll() }
        binding.btnBatchDelete.setOnClickListener { confirmBatchDelete() }
        binding.btnBatchPrivate.setOnClickListener { showBatchPrivacyMenu() }
        binding.btnBatchCancel.setOnClickListener { exitSelection() }
        attachShelfPinchZoom()
        // 首次布局结束后才有真实列表宽度，按列数与开本比例排卡片
        binding.root.post { if (!isFinishing) applyShelfZoom() }
    }

    private fun columnCount(): Int {
        BookStore.gridCols(this).takeIf { it > 0 }?.let { return it }
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        return maxOf(2, (widthDp / 185).toInt())
    }

    /** 自行处理横竖屏：书架列数、封面比例与可用高度一起重算 */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyShelfZoom()
    }

    // ---------- 书架网格缩放：与浏览页一致（右上角面板 + 双指捏合） ----------

    private fun shelfAvailableWidth(): Float {
        val rv = binding.recyclerBooks
        val w = rv.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        return (w - rv.paddingStart - rv.paddingEnd).coerceAtLeast(1).toFloat()
    }

    private fun shelfAvailableHeight(): Float {
        val rv = binding.recyclerBooks
        val h = rv.height.takeIf { it > 0 }
            ?: (resources.displayMetrics.heightPixels * 0.68f).toInt()
        return (h - rv.paddingTop - rv.paddingBottom).coerceAtLeast(1).toFloat()
    }

    private fun shelfCardWidth(cols: Int): Float {
        val gap = 12f * resources.displayMetrics.density * cols
        return ((shelfAvailableWidth() - gap) / cols.coerceAtLeast(1)).coerceAtLeast(1f)
    }

    /** 一屏大约几行：仅用于提示文案，不参与布局计算 */
    private fun effectiveShelfRows(): Int {
        val d = resources.displayMetrics.density
        val rowH = shelfCardWidth(columnCount()) / BookStore.MANGA_COVER_RATIO + 72f * d
        return (shelfAvailableHeight() / rowH).toInt().coerceIn(2, 10)
    }

    /** 封面比例固定为漫画开本 0.70：卡片高度只随列数变化，与屏幕高度解耦 */
    private fun shelfCoverRatio(@Suppress("UNUSED_PARAMETER") cols: Int): Float =
        BookStore.MANGA_COVER_RATIO

    private fun applyShelfZoom() {
        if (!::adapter.isInitialized) return
        val cols = columnCount().coerceIn(2, 8)
        (binding.recyclerBooks.layoutManager as? GridLayoutManager)?.spanCount = cols
        val ratio = shelfCoverRatio(cols)
        adapter.coverRatio = ratio
        // 只改可见卡片并重新测量，连续捏合时列表不跳回顶部
        for (i in 0 until binding.recyclerBooks.childCount) {
            val cover = binding.recyclerBooks.getChildAt(i)
                .findViewById<RatioImageView>(R.id.imgCover)
            if (cover != null && cover.ratio != ratio) {
                cover.ratio = ratio
                cover.requestLayout()
            }
        }
        zoomRefresh?.invoke()
    }

    private fun showShelfZoomMenu() {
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
            val cols = columnCount()
            b.tvCols.text = cols.toString()
            b.tvSummary.text = "每行 $cols 列 · 漫画开本比例，约 ${effectiveShelfRows()} 行/屏"
            b.btnColsMinus.alpha = if (cols > 2) 1f else 0.35f
            b.btnColsPlus.alpha = if (cols < 8) 1f else 0.35f
        }
        b.btnColsMinus.setOnClickListener {
            BookStore.setGridCols(this, (columnCount() - 1).coerceIn(2, 8)); applyShelfZoom()
        }
        b.btnColsPlus.setOnClickListener {
            BookStore.setGridCols(this, (columnCount() + 1).coerceIn(2, 8)); applyShelfZoom()
        }
        b.btnReset.setOnClickListener {
            BookStore.setGridCols(this, 0)
            applyShelfZoom()
        }
        b.btnDone.setOnClickListener { popup.dismiss() }
        zoomRefresh = { refresh() }
        popup.setOnDismissListener { zoomRefresh = null; zoomPopup = null }
        refresh()

        b.root.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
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
     * 书架双指捏合：单指滚动、点击、长按全部交回 RecyclerView；
     * 只有第二根手指落下后才接管整段手势，避免松指误触书本。
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachShelfPinchZoom() {
        val rv = binding.recyclerBooks
        val detector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                pinchStartSpan = d.currentSpan.coerceAtLeast(1f)
                rv.stopScroll()
                return true
            }

            override fun onScale(d: ScaleGestureDetector): Boolean {
                val span = d.currentSpan.coerceAtLeast(1f)
                val ratio = span / pinchStartSpan
                if (ratio > 1.18f || ratio < 0.85f) {
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastZoomStepAt > 110L) {
                        val delta = if (ratio > 1.18f) -1 else 1
                        val current = columnCount()
                        val next = (current + delta).coerceIn(2, 8)
                        if (next != current) {
                            BookStore.setGridCols(this@MainActivity, next)
                            applyShelfZoom()
                            showShelfZoomToast("每行 $next 列 · 约 ${effectiveShelfRows()} 行")
                        }
                        lastZoomStepAt = now
                    }
                    pinchStartSpan = span
                }
                return true
            }
        })
        var session = false
        rv.setOnTouchListener { _, e ->
            detector.onTouchEvent(e)
            val action = e.actionMasked
            if (action == MotionEvent.ACTION_DOWN) session = false
            if (action == MotionEvent.ACTION_POINTER_DOWN || e.pointerCount >= 2) {
                if (!session) rv.cancelPendingInputEvents()
                session = true
            }
            if (session) {
                rv.stopScroll()
                for (i in 0 until rv.childCount) rv.getChildAt(i).isPressed = false
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                session = false
            }
            session
        }
    }

    private fun showShelfZoomToast(msg: String) {
        val t = zoomToast ?: Toast.makeText(this, msg, Toast.LENGTH_SHORT).also { zoomToast = it }
        t.setText(msg)
        t.show()
    }

    private fun updatePrivateButton() {
        binding.btnPrivate.text = if (showPrivate) "退出隐私" else "隐私"
    }

    private fun togglePrivateMode() {
        if (showPrivate) {
            showPrivate = false
            updatePrivateButton()
            refresh()
            return
        }
        val pin = BookStore.pin(this)
        if (pin.isNullOrBlank()) {
            showPrivate = true
            updatePrivateButton()
            Toast.makeText(this, "未设置密码，隐私模式直接开启（建议去「设置」设置密码）", Toast.LENGTH_LONG).show()
            refresh()
            return
        }
        val input = DialogInputs.inflate(this, "输入密码", isPassword = true)
        AlertDialog.Builder(this)
            .setTitle("隐私模式")
            .setView(DialogInputs.wrapped(this, input))
            .setPositiveButton("确定") { _, _ ->
                if (input.text.toString() == pin) {
                    showPrivate = true
                    updatePrivateButton()
                    refresh()
                } else Toast.makeText(this, "密码错误", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 长按管理：贴着被按的卡片弹出，手指不用从卡片移到屏幕中央 */
    private fun showBookMenu(book: Book, anchor: View) {
        val options = listOf(
            "多选管理",
            "从书架移除",
            if (book.isPrivate) "取消隐私标记" else "标记为隐私"
        )
        OptionDialogs.actionsAt(this, anchor, book.name, options) { which ->
            when (which) {
                0 -> enterSelection(book)
                1 -> AlertDialog.Builder(this)
                    .setTitle("从书架移除")
                    .setMessage("「${book.name}」将从书架移除，本地文件不会被删除。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("移除") { _, _ ->
                        BookStore.removeBook(this, book.uri)
                        refresh()
                    }
                    .show()
                2 -> {
                    BookStore.updateBook(this, book.uri) { it.copy(isPrivate = !it.isPrivate) }
                    refresh()
                }
            }
        }
    }

    // ---------- 多项管理：批量删除 + 批量设置隐私 ----------

    private fun enterSelection(seed: Book?) {
        adapter.selectionMode = true
        seed?.let { adapter.selected.add(it.id) }
        adapter.notifyDataSetChanged()
        binding.batchBar.visibility = View.VISIBLE
        updateSelectionBar()
    }

    private fun exitSelection() {
        adapter.selectionMode = false
        binding.batchBar.visibility = View.GONE
    }

    private fun updateSelectionBar() {
        binding.tvSelCount.text = "已选 ${adapter.selected.size} 本"
        val allSelected = shownBooks.isNotEmpty() &&
            adapter.selected.size >= shownBooks.size
        binding.btnSelectAll.text = if (allSelected) "全不选" else "全选"
    }

    private fun toggleSelectAll() {
        if (shownBooks.isEmpty()) return
        if (adapter.selected.size >= shownBooks.size) adapter.selected.clear()
        else shownBooks.forEach { adapter.selected.add(it.id) }
        adapter.notifyDataSetChanged()
        updateSelectionBar()
    }

    private fun selectedBooks(): List<Book> =
        shownBooks.filter { adapter.selected.contains(it.id) }

    private fun confirmBatchDelete() {
        val sel = selectedBooks()
        if (sel.isEmpty()) {
            Toast.makeText(this, "请先选择书目", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("批量删除")
            .setMessage("将 ${sel.size} 本书从书架移除，本地文件不会被删除。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                sel.forEach { BookStore.removeBook(this, it.uri) }
                exitSelection()
                refresh()
            }
            .show()
    }

    private fun showBatchPrivacyMenu() {
        val sel = selectedBooks()
        if (sel.isEmpty()) {
            Toast.makeText(this, "请先选择书目", Toast.LENGTH_SHORT).show()
            return
        }
        val anyPrivate = sel.any { it.isPrivate }
        val options = if (anyPrivate) listOf("全部设为隐私", "全部取消隐私") else listOf("设为隐私")
        OptionDialogs.actionsAt(this, binding.btnBatchPrivate, "批量设置隐私（${sel.size} 本）", options) { which ->
            val toPrivate = if (anyPrivate) which == 0 else true
            sel.forEach { b ->
                BookStore.updateBook(this, b.uri) { it.copy(isPrivate = toPrivate) }
            }
            exitSelection()
            refresh()
        }
    }

    private fun refresh() {
        val list = BookStore.books(this).filter { showPrivate || !it.isPrivate }
        shownBooks = list
        if (adapter.selectionMode && list.isEmpty()) exitSelection()
        adapter.submit(list)
        if (adapter.selectionMode) updateSelectionBar()
        updatePrivateButton()
        binding.tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        binding.tvHint.text = when {
            list.isEmpty() -> "支持 ZIP / RAR / 7z / CBZ / CBR / PDF / 图片文件夹，可嵌套目录自动扫描"
            else -> "共 ${list.size} 本 · 点击阅读 · 长按管理"
        }
        list.forEach { book ->
            if (!adapter.hasCover(book.id) && coverTried.add(book.id)) loadCoverAsync(book)
        }
    }

    /** 已经尝试过提取封面的书（失败不重试，避免每次进前台都打远端） */
    private val coverTried = HashSet<String>()

    private fun loadCoverAsync(book: Book) {
        bg.execute {
            val cached = Archive.coverCacheFile(this, book.id)
            if (cached.exists()) {
                val bmp = BitmapFactory.decodeFile(cached.absolutePath)
                main.execute { adapter.setCover(book.id, bmp) }
                return@execute
            }
            try {
                val src: PageSource = when {
                    // Komga 这类不支持 Range 的服务器：直接取页流第一页当封面
                    book.pseUrl.isNotBlank() -> PsePageSource.open(
                        book.pseUrl, AuthCredentials(book.user, book.pass), book.pseCount
                    )
                    book.isRemote -> RemoteZipPageSource.open(
                        book.uri, AuthCredentials(book.user, book.pass)
                    )
                    book.type == "pdf" -> PdfPageSource(this, Uri.parse(book.uri))
                    book.type == "folder" -> FolderPageSource(this, Uri.parse(book.uri))
                    else -> {
                        val f = Archive.localCopy(this, Uri.parse(book.uri), book.name, book.size)
                        ArchivePageSource.open(f, book.type, passwords = BookStore.passwords(this))
                    }
                }
                val cover = src.cover()
                src.close()
                // 统一裁成竖版封面（漫画开本约 1:1.43），保证书架上高度一致
                val fixed = cover?.let { makeCover(it) }
                if (fixed != null) {
                    cached.outputStream().use { fixed.compress(Bitmap.CompressFormat.JPEG, 86, it) }
                }
                main.execute { adapter.setCover(book.id, fixed) }
            } catch (_: Exception) {
                main.execute { adapter.setCover(book.id, null) }
            }
        }
    }

    /** 缩放到合适尺寸后，按 0.70 宽高比居中裁切 */
    private fun makeCover(src: Bitmap): Bitmap {
        val targetRatio = 0.70f
        var bmp = src
        if (bmp.width > 640) {
            val h = (bmp.height * 640f / bmp.width).toInt().coerceAtLeast(1)
            bmp = Bitmap.createScaledBitmap(bmp, 640, h, true)
        }
        val ratio = bmp.width.toFloat() / bmp.height
        if (abs(ratio - targetRatio) < 0.01f) return bmp
        return if (ratio > targetRatio) {
            val w = (bmp.height * targetRatio).toInt().coerceAtLeast(1)
            Bitmap.createBitmap(bmp, (bmp.width - w) / 2, 0, w, bmp.height)
        } else {
            val h = (bmp.width / targetRatio).toInt().coerceAtLeast(1)
            Bitmap.createBitmap(bmp, 0, (bmp.height - h) / 2, bmp.width, h)
        }
    }

    private fun importFolder(treeUri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Exception) {
        }
        binding.tvEmpty.visibility = View.GONE
        Toast.makeText(this, "正在扫描目录…", Toast.LENGTH_SHORT).show()

        bg.execute {
            val found = mutableListOf<Book>()
            try {
                val root = DocumentFile.fromTreeUri(this, treeUri)!!
                scan(root, 0, found)
            } catch (e: Exception) {
                main.execute { Toast.makeText(this, "扫描失败：${e.message}", Toast.LENGTH_LONG).show() }
            }
            main.execute {
                BookStore.addBooks(this, found)
                refresh()
                if (found.isEmpty()) Toast.makeText(this, "该目录下没有找到漫画文件", Toast.LENGTH_LONG).show()
                else Toast.makeText(this, "新增 ${found.size} 本", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun scan(dir: DocumentFile, depth: Int, out: MutableList<Book>) {
        if (depth > 4) return
        val children = dir.listFiles()
        var dirImageCount = 0
        var hasArchive = false
        for (f in children) {
            if (f.isDirectory) {
                scan(f, depth + 1, out)
            } else {
                val name = f.name ?: continue
                val e = extOf(name)
                val type = when (e) {
                    "zip", "cbz" -> "zip"
                    "rar", "cbr" -> "rar"
                    "7z" -> "7z"
                    "pdf" -> "pdf"
                    else -> null
                }
                if (type != null) {
                    hasArchive = true
                    out.add(
                        Book(
                            id = f.uri.toString().hashCode().toLong().toString(),
                            uri = f.uri.toString(),
                            name = name.removeSuffix(".${name.substringAfterLast('.')}"),
                            size = f.length(),
                            type = type,
                        )
                    )
                } else if (e in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")) {
                    dirImageCount++
                }
            }
        }
        // 目录本身就是一本（全是图片、无压缩包）
        if (!hasArchive && dirImageCount >= 2) {
            out.add(
                Book(
                    id = dir.uri.toString().hashCode().toLong().toString(),
                    uri = dir.uri.toString(),
                    name = dir.name ?: "图片文件夹",
                    size = 0,
                    type = "folder",
                )
            )
        }
    }

    private fun open(book: Book) {
        if (book.isRemote) {
            // 远端书籍（OPDS/WebDAV）：流式阅读，不下载整包
            startActivity(
                Intent(this, ReaderActivity::class.java).apply {
                    putExtra("remoteUrl", book.uri)
                    putExtra("name", book.name)
                    putExtra("type", book.type)
                    putExtra("size", book.size)
                    putExtra("user", book.user)
                    putExtra("pass", book.pass)
                }
            )
            return
        }
        if (book.type in setOf("zip", "rar", "7z") && book.size > 80L * 1024 * 1024) {
            Toast.makeText(this, "首次打开需复制压缩包到缓存（${"%.0f".format(book.size / 1048576.0)} MB）…", Toast.LENGTH_SHORT).show()
        }
        startActivity(
            Intent(this, ReaderActivity::class.java).putExtra("uri", book.uri)
        )
    }

    override fun onResume() {
        super.onResume()
        refresh()
        // 浏览页与本页共用网格偏好；从浏览返回时立即套用最新列数/行数
        applyShelfZoom()
    }

    /**
     * Tab 实例复用后，其他页面可能还在栈里（只是排在本页下面）。
     * 在书架按返回键要真正退出，而不是把后台的浏览页露出来。
     */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 多选模式优先退出选择，而不是直接退出应用
        if (adapter.selectionMode) {
            exitSelection()
            return
        }
        finishAffinity()
    }
}
