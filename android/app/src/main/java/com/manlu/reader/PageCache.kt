package com.manlu.reader

import android.graphics.Bitmap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.min

/**
 * 阅读页缓存：以当前页为中心，向后 AHEAD 页、向前 BACK 页异步预取解码结果。
 *
 * - get() 是同步的，命中就直接返回位图，翻页不再等网络 / 解压；
 * - setWindow() 会清掉上一轮的排队任务并重排队列，越靠近当前页的越先取；
 * - 跳页时调用方先 clear()，旧缓存和旧任务一起作废，再围绕新位置重新缓存；
 * - 缓存按字节数封顶（随设备可用内存收敛），淘汰离当前页最远的项，
 *   且只从表里移除、不 recycle 位图，避免把 ImageView 正在显示的图回收掉。
 *
 * 位图之外，远端页源各自还有一层「原始图片字节」缓存（见 PsePageSource /
 * RemoteZipPageSource）：即使位图被内存上限淘汰，翻回去也只需要一次本地解码，
 * 不用重新发 HTTP 请求。
 */
class PageCache(private val source: PageSource) {

    companion object {
        const val BACK = 12
        const val AHEAD = 12
        private const val HARD_CAP = 96L * 1024 * 1024
    }

    private val maxBytes = min(HARD_CAP, Runtime.getRuntime().maxMemory() / 4)
        .coerceAtLeast(24L * 1024 * 1024)

    private val lock = Any()
    private val map = HashMap<Long, Bitmap>()
    private var totalBytes = 0L
    private var center = 0
    private var currentWidth = 0

    private val generation = AtomicInteger(0)

    private val exec = ThreadPoolExecutor(
        2, 2, 30L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>()
    ) { r -> Thread(r, "page-prefetch").apply { isDaemon = true } }

    @Volatile
    private var closed = false

    private fun key(index: Int, width: Int): Long =
        (index.toLong() shl 32) or (width.toLong() and 0xFFFFFFFFL)

    private fun indexOf(key: Long): Int = (key shr 32).toInt()
    private fun widthOf(key: Long): Int = (key and 0xFFFFFFFFL).toInt()

    /**
     * 只查已缓存的位图、绝不解码，因此可以在主线程调用。
     * 跟手翻页起手时用它同步取相邻页：拿到就立刻开始跟手，拿不到才走后台解码，
     * 避免「先摆位姿、解码完成再换图」造成的闪屏。
     */
    fun peek(index: Int, width: Int): Bitmap? {
        val k = key(index, width)
        synchronized(lock) {
            val hit = map[k] ?: return null
            if (!hit.isRecycled) return hit
            map.remove(k)
            totalBytes -= hit.byteCount
            return null
        }
    }

    /** 同步取一页；调用方应在后台线程执行 */
    fun get(index: Int, width: Int): Bitmap? {
        val k = key(index, width)
        synchronized(lock) {
            val hit = map[k]
            if (hit != null) {
                if (!hit.isRecycled) return hit
                map.remove(k)
                totalBytes -= hit.byteCount
            }
        }
        val bmp = runCatching { source.loadPage(index, width) }.getOrNull() ?: return null
        synchronized(lock) {
            if (closed) return bmp
            if (!map.containsKey(k)) {
                map[k] = bmp
                totalBytes += bmp.byteCount
            }
            trim()
        }
        return bmp
    }

    /** 围绕当前页重新排预取队列；同一窗口重复调用也不会重复下载 */
    fun setWindow(centerIndex: Int, width: Int) {
        if (closed) return
        val gen = generation.incrementAndGet()
        synchronized(lock) {
            center = centerIndex
            currentWidth = width
            trim()
        }
        // 丢掉上一轮还没开始的任务；正在跑的任务会因为 gen 变化自行跳过写入
        exec.queue.clear()

        val count = source.pageCount
        val order = ArrayList<Int>(AHEAD + BACK)
        for (d in 1..maxOf(AHEAD, BACK)) {
            if (d <= AHEAD && centerIndex + d < count) order.add(centerIndex + d)
            if (d <= BACK && centerIndex - d >= 0) order.add(centerIndex - d)
        }
        for (p in order) {
            val k = key(p, width)
            val queued = synchronized(lock) { map.containsKey(k) }
            if (queued) continue
            runCatching {
                exec.execute {
                    if (closed || gen != generation.get()) return@execute
                    val already = synchronized(lock) { map.containsKey(k) }
                    if (already) return@execute
                    val bmp = runCatching { source.loadPage(p, width) }.getOrNull() ?: return@execute
                    if (closed || gen != generation.get()) return@execute
                    synchronized(lock) {
                        if (!closed && !map.containsKey(k)) {
                            map[k] = bmp
                            totalBytes += bmp.byteCount
                        }
                        trim()
                    }
                }
            }
        }
    }

    /** 跳页 / 换宽度 / 换阅读模式：清掉旧窗口，重新围绕新位置缓存 */
    fun clear() {
        generation.incrementAndGet()
        exec.queue.clear()
        synchronized(lock) {
            map.clear()
            totalBytes = 0
        }
    }

    fun close() {
        closed = true
        clear()
        exec.shutdownNow()
    }

    /** 必须持有 lock 调用：优先淘汰离当前页最远、以及宽度已经过时的页 */
    private fun trim() {
        while (totalBytes > maxBytes && map.isNotEmpty()) {
            val victim = map.entries.maxByOrNull { e ->
                val stale = if (widthOf(e.key) != currentWidth) 1000 else 0
                abs(indexOf(e.key) - center) + stale
            } ?: return
            map.remove(victim.key)
            totalBytes -= victim.value.byteCount.toLong()
        }
        if (totalBytes < 0) totalBytes = 0
    }
}
