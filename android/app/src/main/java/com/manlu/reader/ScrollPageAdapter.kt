package com.manlu.reader

import android.graphics.Bitmap
import android.graphics.ColorFilter
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.manlu.reader.databinding.ItemScrollPageBinding
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * 连续滚动（上→下）阅读模式：一个纵向 RecyclerView，页面按需解码。
 *
 * 画质增强同样是异步的：先把原图塞进列表，增强结果算完再替换对应位置的图；
 * 只增强当前可视窗口及下方两页，快速滑动时旧任务会被 EnhanceRenderer 跳过。
 */
class ScrollPageAdapter(
    private val source: PageSource,
    /** 书籍标识，参与增强缓存 key，避免不同书同页号互相串台 */
    private val sourceId: String = "",
    /** 与分页模式共用的前后页预取缓存，滚动时也享受同一份预取结果 */
    private val pageCache: PageCache? = null,
    private var targetWidth: Int,
    private val options: () -> EnhanceOptions,
    private val colorFilter: () -> ColorFilter?,
    private val onTap: () -> Unit,
    private val onPageVisible: (Int) -> Unit,
) : RecyclerView.Adapter<ScrollPageAdapter.Holder>() {

    class Holder(val binding: ItemScrollPageBinding) : RecyclerView.ViewHolder(binding.root)

    private val ui = Handler(Looper.getMainLooper())
    private val loader = Executors.newSingleThreadExecutor { r ->
        Thread(r, "scroll-page").apply { isDaemon = true }
    }
    private val cache = object : LruCache<Int, Bitmap>(24 * 1024) {
        override fun sizeOf(key: Int, value: Bitmap): Int =
            (value.byteCount / 1024).coerceAtLeast(1)
    }

    @Volatile
    private var firstVisible = 0

    @Volatile
    private var lastVisible = 0

    @Volatile
    private var alive = true

    /** 上次建立预取窗口时的可见页；滚动时每跨 3 页才重排一次预取队列 */
    private var prefetchCenter = -1

    /** 每个位置最近一次请求的版本号，避免旧增强结果盖掉新页面 */
    private val generations = ConcurrentHashMap<Int, Long>()

    private var recyclerView: RecyclerView? = null

    override fun getItemCount(): Int = source.pageCount

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemScrollPageBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val b = holder.binding
        b.tvScrollNum.text = "${position + 1} / $itemCount"
        b.imgScrollPage.colorFilter = colorFilter()
        b.imgScrollPage.setOnClickListener { onTap() }

        val cached = cache.get(position)
        if (cached != null) {
            applyBitmap(b, cached)
            return
        }
        b.imgScrollPage.setImageDrawable(null)
        val lp = b.imgScrollPage.layoutParams
        lp.height = (targetWidth * 1.43f).toInt()
        b.imgScrollPage.layoutParams = lp
        request(position)
    }

    private fun applyBitmap(b: ItemScrollPageBinding, bmp: Bitmap) {
        if (bmp.isRecycled) return
        b.imgScrollPage.setImageBitmap(bmp)
        val h = (targetWidth.toFloat() * bmp.height / bmp.width.coerceAtLeast(1))
            .toInt().coerceAtLeast(120)
        if (b.imgScrollPage.layoutParams.height != h) {
            b.imgScrollPage.layoutParams.height = h
            b.imgScrollPage.requestLayout()
        }
        b.imgScrollPage.visibility = View.VISIBLE
    }

    private fun applyTo(position: Int, bmp: Bitmap) {
        val rv = recyclerView ?: return
        val vh = rv.findViewHolderForAdapterPosition(position) as? Holder ?: return
        vh.binding.imgScrollPage.colorFilter = colorFilter()
        applyBitmap(vh.binding, bmp)
    }

    private val pending = HashSet<Int>()

    private fun request(position: Int) {
        if (!alive || position !in 0 until itemCount) return
        if (cache.get(position) != null) return
        synchronized(pending) { if (!pending.add(position)) return }
        val gen = System.nanoTime()
        generations[position] = gen
        runCatching {
            loader.execute {
                try {
                    // 已经滑出可视窗口的排队请求直接丢弃
                    if (!alive || position < firstVisible - 2 || position > lastVisible + 3) return@execute
                    if (cache.get(position) != null) return@execute

                    val opts = options()
                    val raw = runCatching {
                        pageCache?.get(position, targetWidth) ?: source.loadPage(position, targetWidth)
                    }.getOrNull() ?: return@execute
                    val prepared = ImageProcessor.prepare(raw, opts)
                    val key = EnhanceRenderer.key(position, opts, "s|$sourceId", targetWidth)
                    val hit = EnhanceRenderer.cached(key)
                    val immediate = hit ?: prepared

                    cache.put(position, immediate)
                    if (!alive || generations[position] != gen) return@execute
                    ui.post {
                        if (alive && generations[position] == gen) applyTo(position, immediate)
                    }

                    if (hit == null && EnhanceRenderer.needs(opts)) {
                        EnhanceRenderer.submit(key, position, prepared, opts) { out ->
                            if (out == null || !alive || generations[position] != gen) return@submit
                            cache.put(position, out)
                            ui.post {
                                if (alive && generations[position] == gen) applyTo(position, out)
                            }
                        }
                    }
                } finally {
                    synchronized(pending) { pending.remove(position) }
                }
            }
        }.onFailure { synchronized(pending) { pending.remove(position) } }
    }

    /** 切到滚动模式时调用：接管 RecyclerView 并跳到上次读到的页 */
    fun attach(rv: RecyclerView, startPage: Int) {
        recyclerView = rv
        rv.clearOnScrollListeners()
        // 先设定可见窗口，再挂 adapter，避免跳到中间页时首屏请求被判为「已滑出」而丢弃
        firstVisible = startPage.coerceAtLeast(0)
        lastVisible = startPage + 2
        prefetchCenter = firstVisible
        pageCache?.setWindow(firstVisible, targetWidth)
        EnhanceRenderer.setWindow(firstVisible - 1..lastVisible + 2)
        rv.layoutManager = LinearLayoutManager(rv.context)
        rv.adapter = this
        rv.setHasFixedSize(false)
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                firstVisible = lm.findFirstVisibleItemPosition().coerceAtLeast(0)
                lastVisible = lm.findLastVisibleItemPosition().coerceAtLeast(firstVisible)
                EnhanceRenderer.setWindow(firstVisible - 1..lastVisible + 2)
                onPageVisible(firstVisible)
                if (prefetchCenter < 0 || abs(firstVisible - prefetchCenter) >= 3) {
                    prefetchCenter = firstVisible
                    pageCache?.setWindow(firstVisible, targetWidth)
                }
                // 补齐当前可见页，并预取下方两页
                for (i in firstVisible..lastVisible + 2) request(i)
            }
        })
        (rv.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(startPage, 0)
        rv.post {
            for (i in firstVisible..lastVisible) request(i)
        }
    }

    fun scrollTo(page: Int) {
        // 拖进度条跳页：旧窗口作废，围绕新位置重新缓存
        pageCache?.clear()
        prefetchCenter = page.coerceAtLeast(0)
        pageCache?.setWindow(prefetchCenter, targetWidth)
        recyclerView?.post {
            (recyclerView?.layoutManager as? LinearLayoutManager)
                ?.scrollToPositionWithOffset(page.coerceAtLeast(0), 0)
        }
    }

    /** 横竖屏切换后按新的屏幕宽度重算页面高度，保留当前滚动位置 */
    fun updateWidth(w: Int) {
        if (w <= 0 || w == targetWidth) return
        targetWidth = w
        pageCache?.clear()
        prefetchCenter = firstVisible
        pageCache?.setWindow(firstVisible, w)
        cache.evictAll()
        generations.clear()
        synchronized(pending) { pending.clear() }
        notifyDataSetChanged()
        recyclerView?.post {
            for (i in firstVisible..lastVisible + 1) request(i)
        }
    }

    /** 画质设置变化后，丢弃已处理的位图，重新解码 */
    fun invalidate() {
        EnhanceRenderer.invalidate()
        cache.evictAll()
        generations.clear()
        synchronized(pending) { pending.clear() }
        notifyDataSetChanged()
        recyclerView?.post {
            for (i in firstVisible..lastVisible) request(i)
        }
    }

    fun release() {
        alive = false
        loader.shutdownNow()
        cache.evictAll()
        generations.clear()
        recyclerView = null
    }
}
