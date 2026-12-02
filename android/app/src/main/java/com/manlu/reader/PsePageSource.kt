package com.manlu.reader

import android.graphics.Bitmap
import okhttp3.Request
import org.json.JSONArray

/**
 * OPDS Page Streaming Extension（OPDS-PSE）页源 —— Komga 的「流式」正解。
 *
 * Komga 的文件下载端点刻意不支持 HTTP Range（官方 PR #2293 被作者关闭，理由是
 * 「Komga 抽象了底层文件格式，客户端应该用 page API」），所以对它做 ZIP 流式读取
 * 必然失败、只能整包缓存。取而代之，它在每本书的 OPDS entry 里给出：
 *
 *   <link rel="http://vaemendis.net/opds-pse/stream"
 *         href=".../opds/v1.2/books/{id}/pages/{pageNumber}"
 *         pse:count="24" />
 *
 * 这里按页 GET 图片即可：打开书只请求 feed + 当前页，翻到哪页取哪页，
 * 不下载整本、不依赖 Range、不需要服务器做任何额外配置。
 *
 * 端点需要用户具备 PAGE_STREAMING 权限（Komga 用户设置里的「页流式传输」），
 * 默认开启；页码为 0-based（Komga OPDS v1 控制器内部才 +1），这里对 1-based
 * 服务器做了一次 404 自动纠偏。
 */
class PsePageSource private constructor(
    private val urlTemplate: String,
    private val auth: AuthCredentials?,
    override val pageCount: Int,
) : PageSource {

    /** 0 = 0-based，1 = 1-based；遇到第 0 页 404 时自动切换 */
    @Volatile
    private var pageOffset = 0

    /**
     * 原始图片字节缓存：预取窗口里的页即使位图被内存上限淘汰，
     * 翻回去也只要一次本地解码，不用再走一次 HTTP。
     * 按总字节数封顶，访问顺序淘汰最久没用的页。
     */
    private val bytesLock = Any()
    private val bytesCache = LinkedHashMap<Int, ByteArray>(48, 0.75f, true)
    private var bytesTotal = 0L

    override fun loadPage(index: Int, reqWidth: Int): Bitmap? {
        if (index !in 0 until pageCount) return null
        val hit = synchronized(bytesLock) { bytesCache[index] }
        if (hit != null) return decodeScaled(hit, reqWidth)
        val data = fetchPage(index) ?: return null
        synchronized(bytesLock) {
            bytesCache.remove(index)?.let { bytesTotal -= it.size }
            bytesCache[index] = data
            bytesTotal += data.size
            while (bytesTotal > 48L * 1024 * 1024 && bytesCache.size > 1) {
                val it = bytesCache.entries.iterator()
                val eldest = it.next()
                bytesTotal -= eldest.value.size
                it.remove()
            }
            if (bytesTotal < 0) bytesTotal = 0
        }
        return decodeScaled(data, reqWidth)
    }

    private fun fetchPage(index: Int): ByteArray? {
        val url = urlTemplate.replace("{pageNumber}", (index + pageOffset).toString())
        val rb = Request.Builder().url(url).header("Accept", "image/*")
        auth?.header()?.let { rb.header("Authorization", it) }
        RemoteClient.http.newCall(rb.build()).execute().use { resp ->
            if (resp.code == 404 && index == 0 && pageOffset == 0) {
                // 少数服务器页码从 1 开始：切换基准后重试一次
                pageOffset = 1
                return fetchPage(index)
            }
            if (!resp.isSuccessful) {
                throw IllegalStateException("读取第 ${index + 1} 页失败 HTTP ${resp.code}")
            }
            return resp.body?.bytes()
        }
    }

    override fun cover(): Bitmap? = loadPage(0, 512)

    override fun close() {
        synchronized(bytesLock) { bytesCache.clear(); bytesTotal = 0 }
    }

    companion object {

        fun open(template: String, auth: AuthCredentials?, count: Int): PsePageSource {
            val n = if (count > 0) count else fetchPageCount(template, auth)
            return PsePageSource(template, auth, n.coerceAtLeast(1))
        }

        /** feed 没给 pse:count 时，退回 Komga 的 REST 页列表拿总页数 */
        private fun fetchPageCount(template: String, auth: AuthCredentials?): Int {
            val m = Regex("/opds/(v1\\.2|v2)/books/([^/]+)/").find(template) ?: return 1
            val origin = template.substring(0, m.range.first)
            val url = "$origin/api/v1/books/${m.groupValues[2]}/pages"
            val rb = Request.Builder().url(url)
            auth?.header()?.let { rb.header("Authorization", it) }
            return try {
                RemoteClient.http.newCall(rb.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return 1
                    val body = resp.body?.string() ?: return 1
                    JSONArray(body).length().coerceAtLeast(1)
                }
            } catch (_: Exception) {
                1
            }
        }
    }
}
