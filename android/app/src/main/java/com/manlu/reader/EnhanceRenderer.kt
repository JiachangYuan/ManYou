package com.manlu.reader

import android.graphics.Bitmap
import android.util.LruCache
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 画质增强的异步渲染队列。
 *
 * 原则（用户明确要求）：
 * 1. 一开始先显示原图，增强结果算完才替换，绝不卡住翻页；
 * 2. 可以提前渲染几页，但绝不一次性把所有页面排进队列；
 * 3. 只保留当前可视窗口附近的队列任务，快速翻页时旧任务自动跳过；
 * 4. 失败或来不及渲染就保持原图，界面不会空白。
 *
 * 单例、单线程 worker：Waifu2x 的 CNN 推理本身很重，并行只会互相抢 CPU。
 *
 * 「串台」防护：每个提交都带 generation，key 带书籍标识与解码宽度。
 * 换书 / 切预设 / 返回预览后，旧任务即使算完也绝不会把别的漫画的位图
 * 投递给新页面（这是之前偶发「别的漫画跑到当前阅读里」的根因）。
 */
object EnhanceRenderer {

    /**
     * 增强结果缓存（以 KB 计）。超分后的单张漫画页可达 20MB+，旧的固定 48MB
     * 只能放 1~2 张：翻回上一页就得重新算一遍，于是又出现一次「原图→增强图」
     * 硬切，连起来看就是图片来回闪。按设备可用内存的 1/4 给，上限 160MB。
     */
    private val cacheSizeKb = (Runtime.getRuntime().maxMemory() / 1024 / 4)
        .coerceIn(64L * 1024, 160L * 1024).toInt()
    private val cache = object : LruCache<String, Bitmap>(cacheSizeKb) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.byteCount / 1024).coerceAtLeast(1)
    }

    /**
     * 最近产出的结果另存一份强引用，不受 LruCache 淘汰影响。
     * 超分单页 20MB+，LRU 只能放几张：翻回上一页时结果已被淘汰，
     * 又变回原图、接着再换成增强图，来回几次就是「图片来回闪」。
     * 当前页与前后相邻页的结果在这里被 pin 住，显示内容始终唯一。
     */
    private val recent = LinkedHashMap<String, Bitmap>(10, 0.75f, true)
    private const val RECENT_MAX = 8

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "enhance-render").apply { isDaemon = true }
    }

    private data class Waiter(val gen: Int, val cb: (Bitmap?) -> Unit)

    private val lock = Any()
    /** key -> 提交时的 generation；用来识别「旧书的任务还没跑完」 */
    private val inFlight = HashMap<String, Int>()
    private val listeners = HashMap<String, MutableList<Waiter>>()
    private val pending = AtomicInteger(0)

    /** 最多排 5 个任务（当前页 + 前后预取），保证压力可控 */
    private const val MAX_PENDING = 5

    @Volatile
    private var generation = 0

    @Volatile
    private var window: IntRange = -2..4

    /**
     * 缓存键必须能区分「哪一本书 / 哪一种解码尺寸」：
     * - tag 由调用方带上书籍标识（uri / bookId），否则 A 漫画第 5 页的增强结果
     *   会被 B 漫画第 5 页命中，出现「串台」；
     * - size 是解码宽度，横竖屏切换、单/双页切换后旧尺寸的结果不能拿来放大显示。
     */
    fun key(page: Int, opts: EnhanceOptions, tag: String, size: Int = 0): String =
        "$tag:$page:$size:${opts.mode}:${opts.adjust}:${opts.autoCrop}:${opts.preset()}:${opts.preview}"

    fun needs(opts: EnhanceOptions): Boolean =
        opts.mode != EnhanceModes.OFF || opts.adjust != ImageAdjust.OFF

    fun cached(key: String): Bitmap? {
        val pinned = synchronized(lock) { recent[key] }?.takeIf { !it.isRecycled }
        if (pinned != null) return pinned
        return cache.get(key)?.takeIf { !it.isRecycled }
    }

    /** 结果既进 LRU 也进受保护窗口；LRU 淘汰后 cached() 仍能命中 */
    private fun remember(key: String, out: Bitmap) {
        cache.put(key, out)
        synchronized(lock) {
            recent[key] = out
            while (recent.size > RECENT_MAX) {
                val oldest = recent.entries.iterator().next().key
                recent.remove(oldest)
            }
        }
    }

    fun setWindow(pages: IntRange) {
        window = pages
    }

    fun pendingCount(): Int = pending.get()

    /** 只作废旧任务、保留已算好的结果（切换预览档位时用） */
    fun cancelPending() {
        generation++
    }

    /** 设置变化 / 换书：作废旧任务与旧结果，并清掉所有等待者 */
    fun invalidate() {
        generation++
        cache.evictAll()
        synchronized(lock) {
            recent.clear()
            inFlight.clear()
            listeners.clear()
        }
    }

    /** 带 generation 的完成回调：旧任务的结果绝不投递给新页面 */
    private fun finish(key: String, out: Bitmap?, gen: Int) {
        val cbs: List<(Bitmap?) -> Unit> = synchronized(lock) {
            if (inFlight[key] != gen) {
                emptyList()
            } else {
                inFlight.remove(key)
                listeners.remove(key)
                    ?.filter { it.gen == gen }
                    ?.map { it.cb }
                    ?: emptyList()
            }
        }
        cbs.forEach { runCatching { it.invoke(out) } }
    }

    /**
     * 提交一次增强。回调在 worker 线程执行，调用方自行切主线程。
     * @return true 表示已排入队列 / 复用在跑的任务 / 命中缓存；false 表示被限流或不需要增强。
     */
    fun submit(
        key: String,
        page: Int,
        src: Bitmap,
        opts: EnhanceOptions,
        onDone: ((Bitmap?) -> Unit)?,
    ): Boolean {
        if (!needs(opts)) return false
        val hit = cached(key)
        if (hit != null) {
            onDone?.invoke(hit)
            return true
        }
        val gen = generation
        val first = synchronized(lock) {
            val running = inFlight[key] == gen
            if (onDone != null) {
                listeners.getOrPut(key) { mutableListOf() }.add(Waiter(gen, onDone))
            }
            if (!running) inFlight[key] = gen
            !running
        }
        // 同页已经有任务在跑（多半是预取），挂上回调等结果即可
        if (!first) return true

        if (pending.get() >= MAX_PENDING) {
            finish(key, null, gen)
            return false
        }
        pending.incrementAndGet()
        runCatching {
            worker.execute {
                try {
                    // 预览任务传 page = -1，不受阅读窗口限制；其余只跑可视窗口内的页
                    val valid = gen == generation && (page < 0 || page in window)
                    if (!valid) {
                        finish(key, null, gen)
                        return@execute
                    }
                    val out = ImageProcessor.enhance(src, opts)
                    if (gen == generation) remember(key, out)
                    finish(key, if (gen == generation) out else null, gen)
                } catch (_: Throwable) {
                    finish(key, null, gen)
                } finally {
                    pending.decrementAndGet()
                }
            }
        }.onFailure {
            pending.decrementAndGet()
            finish(key, null, gen)
            return false
        }
        return true
    }
}
