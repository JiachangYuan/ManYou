package com.manlu.reader

import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.StringReader
import java.net.URI
import java.util.concurrent.TimeUnit

/** 远程目录条目 */
data class RemoteItem(
    val name: String,
    val isDir: Boolean,
    val url: String,   // 完整可访问地址
    val size: Long,
)

class AuthCredentials(val user: String, val pass: String) {
    fun header(): String? = if (user.isBlank()) null else Credentials.basic(user, pass)
}

/** WebDAV / OPDS / 通用下载（OkHttp） */
object RemoteClient {

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun get(url: String, auth: AuthCredentials?): okhttp3.Response {
        val rb = Request.Builder().url(url)
        auth?.header()?.let { rb.header("Authorization", it) }
        return http.newCall(rb.build()).execute()
    }

    /** 下载到缓存目录 remote/，返回本地文件 */
    fun download(url: String, auth: AuthCredentials?, cacheDir: File, name: String, sizeHint: Long = 0): File {
        val dir = File(cacheDir, "remote").apply { mkdirs() }
        val safe = name.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]"), "_")
        val f = File(dir, if (sizeHint > 0) "${sizeHint}_$safe" else safe)
        if (f.exists() && f.length() > 0) return f
        val resp = get(url, auth)
        if (!resp.isSuccessful) throw IllegalStateException("下载失败 HTTP ${resp.code}")
        resp.body!!.byteStream().use { input ->
            val tmp = File(dir, "$safe.tmp")
            FileOutputStream(tmp).use { input.copyTo(it) }
            if (!tmp.renameTo(f)) { tmp.copyTo(f, overwrite = true); tmp.delete() }
        }
        resp.close()
        return f
    }

    // ---------- WebDAV ----------

    fun listWebDav(base: String, auth: AuthCredentials?): List<RemoteItem> {
        val url = if (base.endsWith("/")) base else "$base/"
        val body = """<?xml version="1.0"?>
<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/><D:getcontentlength/></D:prop></D:propfind>"""
        val rb = Request.Builder().url(url)
            .header("Depth", "1")
            .header("Content-Type", "application/xml")
            .method("PROPFIND", body.toRequestBody("application/xml".toMediaTypeOrNull()))
        auth?.header()?.let { rb.header("Authorization", it) }
        http.newCall(rb.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("WebDAV 连接失败 HTTP ${resp.code}")
            return parseMultistatus(resp.body!!.byteStream(), url)
        }
    }

    private fun parseMultistatus(stream: java.io.InputStream, baseUrl: String): List<RemoteItem> {
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setInput(stream, null)
        val items = mutableListOf<RemoteItem>()
        var inResponse = false
        var href: String? = null
        var isDir = false
        var size = 0L
        var depth = 0
        var curProp = ""
        var curText = StringBuilder()

        fun flush() {
            val h = href ?: return
            val full = resolveHref(h, baseUrl)
            // 跳过当前目录本身
            if (full.trimEnd('/') == baseUrl.trimEnd('/')) {
                href = null; isDir = false; size = 0
                return
            }
            val name = java.net.URLDecoder.decode(
                full.trimEnd('/').substringAfterLast('/'), "UTF-8"
            )
            if (name.isNotEmpty()) items.add(RemoteItem(name, isDir, full, size))
            href = null; isDir = false; size = 0
        }

        while (true) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> {
                    depth++
                    when (parser.name.lowercase()) {
                        "response", "d:response" -> inResponse = true
                        "resourcetype", "d:resourcetype" -> curProp = "rt"
                        "collection", "d:collection" -> if (curProp == "rt") isDir = true
                        "getcontentlength", "d:getcontentlength" -> curProp = "len"
                        "href", "d:href" -> curProp = "href"
                    }
                    curText = StringBuilder()
                }
                XmlPullParser.TEXT -> curText.append(parser.text)
                XmlPullParser.END_TAG -> {
                    when (parser.name.lowercase()) {
                        "response", "d:response" -> { if (inResponse) flush(); inResponse = false }
                        "resourcetype", "d:resourcetype" -> curProp = ""
                        "getcontentlength", "d:getcontentlength" -> { size = curText.toString().toLongOrNull() ?: 0L; curProp = "" }
                        "href", "d:href" -> { if (inResponse && href == null) href = curText.toString(); curProp = "" }
                    }
                    depth--
                }
                XmlPullParser.END_DOCUMENT -> break
                else -> {}
            }
        }
        return items.sortedWith(compareByDescending<RemoteItem> { it.isDir }.thenBy { it.name.lowercase() })
    }

    fun resolveHref(href: String, base: String): String = try {
        val dir = if (base.endsWith("/")) base else "$base/"
        URI(dir).resolve(href).toString()
    } catch (_: Exception) {
        href
    }

    // ---------- 目录存在性探测（懒缓存的「二次加载」第一步） ----------

    data class ProbeResult(val ok: Boolean, val reason: String = "")

    /**
     * 进入下一级目录之前先轻量确认这个地址是否还在：
     * OPDS 用 HEAD（不支持则降级带 Range 的小 GET，且不读 body），
     * WebDAV 用 PROPFIND Depth:0。确认通过后才去拉完整目录。
     *
     * 服务器对 HEAD / Range 报 400/405/416/501 时视为「无法判定」直接放行，
     * 交给后面的完整加载去判断，避免把正常目录误判成不存在。
     */
    fun probe(rawUrl: String, auth: AuthCredentials?, webdav: Boolean = false): ProbeResult {
        val u = rawUrl.trim().let {
            if (it.startsWith("http://", true) || it.startsWith("https://", true)) it
            else "http://$it"
        }
        if (webdav) return probeWebDav(u, auth)

        try {
            val rb = Request.Builder().url(u).head()
                .header("Accept", "application/atom+xml,application/xml;q=0.9,*/*;q=0.8")
            auth?.header()?.let { rb.header("Authorization", it) }
            http.newCall(rb.build()).execute().use { resp ->
                when {
                    resp.code in 200..399 -> return ProbeResult(true)
                    resp.code == 404 || resp.code == 410 ->
                        return ProbeResult(false, "服务器返回 HTTP ${resp.code}，目录已不存在")
                    resp.code == 401 || resp.code == 403 ->
                        return ProbeResult(false, "认证失败 HTTP ${resp.code}，请检查用户名和密码")
                    else -> Unit   // 405 / 501 等：降级到 GET 再判一次
                }
            }
        } catch (_: Exception) {
            // 连 HEAD 都失败时继续用 GET 试一次
        }

        return try {
            val rb = Request.Builder().url(u)
                .header("Range", "bytes=0-31")
                .header("Accept-Encoding", "identity")
                .header("Accept", "application/atom+xml,application/xml;q=0.9,*/*;q=0.8")
            auth?.header()?.let { rb.header("Authorization", it) }
            http.newCall(rb.build()).execute().use { resp ->
                val ct = resp.header("Content-Type")?.lowercase().orEmpty()
                when {
                    resp.code == 404 || resp.code == 410 ->
                        ProbeResult(false, "服务器返回 HTTP ${resp.code}，目录已不存在")
                    resp.code == 401 || resp.code == 403 ->
                        ProbeResult(false, "认证失败 HTTP ${resp.code}，请检查用户名和密码")
                    resp.code in 200..299 && ct.contains("text/html") ->
                        ProbeResult(false, "这个地址返回的是网页，可能路径变了或需要登录")
                    resp.code in 200..399 -> ProbeResult(true)
                    resp.code in setOf(400, 405, 416, 501) -> ProbeResult(true)
                    else -> ProbeResult(false, "服务器返回 HTTP ${resp.code}")
                }
            }
        } catch (e: Exception) {
            ProbeResult(false, e.message?.take(80) ?: "无法连接服务器")
        }
    }

    private fun probeWebDav(url: String, auth: AuthCredentials?): ProbeResult {
        val body = """<?xml version="1.0"?>
<D:propfind xmlns:D="DAV:"><D:prop><D:resourcetype/></D:prop></D:propfind>"""
        return try {
            val rb = Request.Builder().url(url)
                .header("Depth", "0")
                .method("PROPFIND", body.toRequestBody("application/xml".toMediaTypeOrNull()))
            auth?.header()?.let { rb.header("Authorization", it) }
            http.newCall(rb.build()).execute().use { resp ->
                when {
                    resp.code in 200..299 -> ProbeResult(true)
                    resp.code == 404 || resp.code == 410 ->
                        ProbeResult(false, "服务器返回 HTTP ${resp.code}，目录已不存在")
                    resp.code == 401 || resp.code == 403 ->
                        ProbeResult(false, "认证失败 HTTP ${resp.code}，请检查用户名和密码")
                    resp.code in setOf(400, 405, 501) -> ProbeResult(true)
                    else -> ProbeResult(false, "服务器返回 HTTP ${resp.code}")
                }
            }
        } catch (e: Exception) {
            ProbeResult(false, e.message?.take(80) ?: "无法连接服务器")
        }
    }

    // ---------- OPDS ----------

    data class OpdsEntry(
        val title: String,
        val isCatalog: Boolean,
        val url: String,
        val size: Long,
        val ext: String = "",
        /** 封面缩略图地址（OPDS 的 image / thumbnail 链接），没有则为空 */
        val thumb: String = "",
        /** OPDS-PSE 页流模板，含 {pageNumber}；Komga 等不支持 Range 的服务器靠它逐页流式阅读 */
        val pageStreamUrl: String = "",
        val pageCount: Int = 0,
    )

    /** 一页 feed：条目与分页地址 */
    data class OpdsFeed(
        val entries: List<OpdsEntry>,
        val nextUrl: String? = null,
    )

    private data class Link(
        val rel: String,
        val href: String,
        val type: String,
        val length: Long,
        /** OPDS-PSE 的 pse:count，即总页数 */
        val count: Int = 0,
    )

    private const val PSE_REL = "http://vaemendis.net/opds-pse/stream"

    /** 解析单个 link，顺带兼容带命名空间前缀的 pse:count */
    private fun parseLink(parser: XmlPullParser): Link {
        val rel = parser.getAttributeValue(null, "rel") ?: ""
        val href = parser.getAttributeValue(null, "href") ?: ""
        val type = parser.getAttributeValue(null, "type") ?: ""
        val len = parser.getAttributeValue(null, "length")?.toLongOrNull() ?: 0L
        var count = parser.getAttributeValue(null, "count")?.toIntOrNull() ?: 0
        if (count <= 0) {
            for (i in 0 until parser.attributeCount) {
                val n = parser.getAttributeName(i).lowercase()
                if (n == "count" || n.endsWith(":count")) {
                    count = parser.getAttributeValue(i)?.toIntOrNull() ?: 0
                    if (count > 0) break
                }
            }
        }
        return Link(rel, href, type, len, count)
    }

    /**
     * 把 PSE 模板里的 {pageNumber} 先换成一个 URI 合法的临时串再 resolve，
     * 免得 java.net.URI 因为花括号抛异常、退化成相对地址。
     */
    private fun resolvePseHref(href: String, feedUrl: String): String {
        if (!href.contains("{pageNumber}")) return resolveHref(href, feedUrl)
        val token = "PSEPAGE0TOKEN"
        return resolveHref(href.replace("{pageNumber}", token), feedUrl)
            .replace(token, "{pageNumber}")
    }

    /** 服务器返回 HTML（登录页 / 错误页 / 导航页）而不是 OPDS feed */
    private class HtmlResponseException(message: String) : Exception(message)

    /** 本阅读器能打开的格式 */
    private val BOOK_EXTS = setOf("zip", "cbz", "rar", "cbr", "7z", "pdf")

    fun listOpds(feedUrl: String, auth: AuthCredentials?): List<OpdsEntry> =
        loadOpdsFeed(feedUrl, auth).entries

    /** 已经拿到确切地址（如目录项的链接）时直接解析，不做 /opds 端点探测 */
    fun loadOpdsExact(url: String, auth: AuthCredentials?): OpdsFeed {
        val u = url.trim().let {
            if (it.startsWith("http://", true) || it.startsWith("https://", true)) it else "http://$it"
        }
        val feed = fetchOpds(u, auth)
        return parseOpds(feed.first, feed.second)
    }

    fun loadOpdsFeed(feedUrl: String, auth: AuthCredentials?): OpdsFeed {
        var url = feedUrl.trim()
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            url = "http://$url"
        }
        // 地址没写全时，按常见 OPDS 端点顺序探测一次
        val candidates = mutableListOf(url)
        if (!url.contains("opds", true)) {
            candidates.add(url.trimEnd('/') + "/opds")
            candidates.add(url.trimEnd('/') + "/opds/v1.2/catalog")
        }
        val errors = mutableListOf<Exception>()
        for (candidate in candidates.distinct()) {
            try {
                val feed = fetchOpds(candidate, auth)
                return parseOpds(feed.first, feed.second)
            } catch (e: Exception) {
                errors.add(e)
            }
        }
        val html = errors.firstOrNull { it is HtmlResponseException }
        throw IllegalStateException((html ?: errors.firstOrNull())?.message ?: "OPDS 连接失败")
    }

    /**
     * 增量版 OPDS 读取：边下载边解析，每攒够 batchSize 条就回调一次。
     *
     * 回调都在调用方线程（后台线程）执行，由调用方决定是否投递到主线程分批展示。
     * 返回前保证 onNext 只调用一次；中途失败会抛异常，调用方应清空已展示的条目。
     */
    fun loadOpdsFeedStream(
        feedUrl: String,
        auth: AuthCredentials?,
        batchSize: Int = 18,
        onBatch: (List<OpdsEntry>) -> Unit,
        onNext: (nextUrl: String?) -> Unit,
    ) {
        var url = feedUrl.trim()
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            url = "http://$url"
        }
        val candidates = mutableListOf(url)
        if (!url.contains("opds", true)) {
            candidates.add(url.trimEnd('/') + "/opds")
            candidates.add(url.trimEnd('/') + "/opds/v1.2/catalog")
        }
        val errors = mutableListOf<Exception>()
        for (candidate in candidates.distinct()) {
            try {
                val fetched = fetchOpdsStreamWithBase(candidate, auth)
                fetched.first.use { stream ->
                    onNext(parseOpdsStream(stream, fetched.second, batchSize, onBatch))
                }
                return
            } catch (e: Exception) {
                errors.add(e)
            }
        }
        val html = errors.firstOrNull { it is HtmlResponseException }
        throw IllegalStateException((html ?: errors.firstOrNull())?.message ?: "OPDS 连接失败")
    }

    /**
     * 直接把响应当流交给解析器，不先把整个 feed 读进内存。
     * 返回的 InputStream 关闭时会连带关闭 Response，避免连接泄漏。
     */
    private fun fetchOpdsStreamWithBase(url: String, auth: AuthCredentials?): Pair<InputStream, String> {
        val rb = Request.Builder().url(url)
            .header("Accept", "application/atom+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("User-Agent", "Roam/0.7 (Android)")
            .header("Accept-Encoding", "identity")
        auth?.header()?.let { rb.header("Authorization", it) }
        val resp = http.newCall(rb.build()).execute()
        try {
            if (!resp.isSuccessful) {
                throw IllegalStateException(
                    when (resp.code) {
                        401, 403 -> "认证失败（HTTP ${resp.code}）：请检查用户名和密码"
                        404 -> "目录不存在（HTTP 404）：请检查 OPDS 地址"
                        else -> "OPDS 连接失败 HTTP ${resp.code}"
                    }
                )
            }
            val raw = resp.body?.byteStream()
                ?: throw IllegalStateException("OPDS 返回内容为空")
            val stream = BufferedInputStream(raw, 16 * 1024)
            // 先窥视开头，防止服务器把登录页/错误页冒充成 feed
            stream.mark(1024)
            val headBytes = ByteArray(800)
            val n = stream.read(headBytes)
            stream.reset()
            val head = String(headBytes, 0, n.coerceAtLeast(0), Charsets.UTF_8)
                .removePrefix("\uFEFF").trim().lowercase()
            if (head.startsWith("<!doctype") || head.startsWith("<html") || head.contains("<html")) {
                throw HtmlResponseException(
                    "这个地址返回的是网页，不是 OPDS 目录。\n\n" +
                        "· 检查地址是否完整（常见为 http://服务器地址:端口/opds）\n" +
                        "· 如果服务器需要登录，请填写用户名和密码\n" +
                        "· Komga 的地址一般是 /opds/v1.2/catalog"
                )
            }
            if (!head.startsWith("<")) {
                throw IllegalStateException("地址返回的内容不是 OPDS（可能是登录页或错误页）")
            }
            if (!head.contains("<feed") && !head.contains("<entry")) {
                throw IllegalStateException("这个地址不是有效的 OPDS 目录（没有找到 feed）")
            }
            val base = resp.request.url.toString()
            // 关闭流时同时释放 Response
            val wrapped = object : java.io.FilterInputStream(stream) {
                override fun close() {
                    super.close()
                    resp.close()
                }
            }
            return wrapped to base
        } catch (e: Exception) {
            resp.close()
            throw e
        }
    }

    /** 边解析边分批吐出条目，返回下一页地址 */
    private fun parseOpdsStream(
        stream: InputStream,
        feedUrl: String,
        batchSize: Int,
        onBatch: (List<OpdsEntry>) -> Unit,
    ): String? {
        val parser = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = true
        }.newPullParser()
        parser.setInput(stream, null)

        val batch = ArrayList<OpdsEntry>(batchSize.coerceAtLeast(1))
        var inEntry = false
        var inTitle = false
        var title = StringBuilder()
        var links = mutableListOf<Link>()
        var nextUrl: String? = null

        fun emit(force: Boolean) {
            if (batch.isEmpty()) return
            if (force || batch.size >= batchSize) {
                onBatch(ArrayList(batch))
                batch.clear()
            }
        }

        while (true) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> when (parser.name.lowercase()) {
                    "entry" -> {
                        inEntry = true
                        title = StringBuilder()
                        links = mutableListOf()
                    }
                    "title" -> if (inEntry) inTitle = true
                    "link" -> {
                        val l = parseLink(parser)
                        if (inEntry) {
                            if (l.href.isNotBlank()) links.add(l)
                        } else if (l.href.isNotBlank()) {
                            if (l.rel.equals("next", true)) {
                                nextUrl = resolveHref(l.href, feedUrl)
                            }
                        }
                    }
                }
                XmlPullParser.TEXT -> if (inTitle) title.append(parser.text)
                XmlPullParser.END_TAG -> when (parser.name.lowercase()) {
                    "title" -> inTitle = false
                    "entry" -> {
                        if (inEntry) buildEntry(title.toString(), links, feedUrl)?.let {
                            batch.add(it)
                            emit(false)
                        }
                        inEntry = false
                    }
                }
                XmlPullParser.END_DOCUMENT -> break
                else -> {}
            }
        }
        // 空 feed 不算错误，交给 UI 显示空状态
        emit(true)
        return nextUrl
    }

    /** 取回 feed 文本；同时识别“网页冒充 feed”的常见错误 */
    private fun fetchOpds(url: String, auth: AuthCredentials?): Pair<String, String> {
        val rb = Request.Builder().url(url)
            // 不带 Accept 时部分服务器会直接返回 HTML 页面
            .header("Accept", "application/atom+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("User-Agent", "Roam/0.3 (Android)")
        auth?.header()?.let { rb.header("Authorization", it) }
        http.newCall(rb.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException(
                    when (resp.code) {
                        401, 403 -> "认证失败（HTTP ${resp.code}）：请检查用户名和密码"
                        404 -> "目录不存在（HTTP 404）：请检查 OPDS 地址"
                        else -> "OPDS 连接失败 HTTP ${resp.code}"
                    }
                )
            }
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            val charset = resp.body?.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
            val text = String(bytes, charset).removePrefix("\uFEFF").trim()
            val head = text.take(800).lowercase()
            if (head.startsWith("<!doctype") || head.startsWith("<html") || head.contains("<html")) {
                throw HtmlResponseException(
                    "这个地址返回的是网页，不是 OPDS 目录。\n\n" +
                        "· 检查地址是否完整（常见为 http://服务器地址:端口/opds）\n" +
                        "· 如果服务器需要登录，请填写用户名和密码\n" +
                        "· Komga 的地址一般是 /opds/v1.2/catalog"
                )
            }
            if (!text.startsWith("<")) {
                throw IllegalStateException("地址返回的内容不是 OPDS（可能是登录页或错误页）")
            }
            if (!head.contains("<feed") && !head.contains("<entry")) {
                throw IllegalStateException("这个地址不是有效的 OPDS 目录（没有找到 feed）")
            }
            return text to resp.request.url.toString()
        }
    }

    private fun parseOpds(xml: String, feedUrl: String): OpdsFeed {
        val parser = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = true
        }.newPullParser()
        parser.setInput(StringReader(xml))

        val entries = mutableListOf<OpdsEntry>()
        var inEntry = false
        var inTitle = false
        var title = StringBuilder()
        var links = mutableListOf<Link>()
        var nextUrl: String? = null

        while (true) {
            when (parser.next()) {
                XmlPullParser.START_TAG -> when (parser.name.lowercase()) {
                    "entry" -> {
                        inEntry = true
                        title = StringBuilder()
                        links = mutableListOf()
                    }
                    "title" -> if (inEntry) inTitle = true
                    "link" -> {
                        val l = parseLink(parser)
                        if (inEntry) {
                            if (l.href.isNotBlank()) links.add(l)
                        } else if (l.href.isNotBlank()) {
                            // feed 级别的 link：分页
                            if (l.rel.equals("next", true)) {
                                nextUrl = resolveHref(l.href, feedUrl)
                            }
                        }
                    }
                }
                XmlPullParser.TEXT -> if (inTitle) title.append(parser.text)
                XmlPullParser.END_TAG -> when (parser.name.lowercase()) {
                    "title" -> inTitle = false
                    "entry" -> {
                        if (inEntry) buildEntry(title.toString(), links, feedUrl)?.let { entries.add(it) }
                        inEntry = false
                    }
                }
                XmlPullParser.END_DOCUMENT -> break
                else -> {}
            }
        }
        return OpdsFeed(entries.distinctBy { it.url }, nextUrl)
    }

    private fun buildEntry(rawTitle: String, links: List<Link>, feedUrl: String): OpdsEntry? {
        val title = rawTitle.replace(Regex("\\s+"), " ").trim().ifBlank { "未命名" }
        // 封面：优先 thumbnail（体积小），其次任意 image/*
        val coverLink = links.firstOrNull {
            it.rel.contains("thumbnail", true) ||
                it.rel.contains("image", true) ||
                it.type.startsWith("image/")
        }
        val thumb = coverLink?.href?.let { resolveHref(it, feedUrl) } ?: ""

        // OPDS Page Streaming Extension（Komga / Kavita）：不下载整本，逐页 GET 图片
        val pse = links.firstOrNull { it.rel.equals(PSE_REL, true) || it.rel.contains("opds-pse/stream", true) }
        val pseUrl = pse?.href?.let { resolvePseHref(it, feedUrl) } ?: ""
        val pseCount = pse?.count ?: 0

        // 书籍：任何 acquisition 链接；EPUB 等本阅读器打不开的格式先过滤掉
        val acq = links.firstOrNull {
            it.rel.contains("acquisition", true) && !it.type.contains("opds-catalog", true)
        }
        if (acq != null) {
            val ext = guessExt(acq.href, acq.type)
            if (ext !in BOOK_EXTS) {
                // 服务器给了不支持的整包格式，但有页流时依然可以直接读（例如 Komga 的 PDF）
                if (pseUrl.isBlank()) return null
                return OpdsEntry(title, false, pseUrl, acq.length, "zip", thumb, pseUrl, pseCount)
            }
            return OpdsEntry(
                title, false, resolveHref(acq.href, feedUrl), acq.length, ext, thumb,
                pseUrl, pseCount
            )
        }
        // 只有页流、没有整包下载链接的书
        if (pseUrl.isNotBlank()) {
            return OpdsEntry(title, false, pseUrl, 0, "zip", thumb, pseUrl, pseCount)
        }
        // 目录：OPDS 导航 feed
        val nav = links.firstOrNull {
            it.rel == "subsection" ||
                (it.type.contains("opds-catalog", true) && it.rel !in setOf("self", "start"))
        }
        if (nav != null) {
            return OpdsEntry(title, true, resolveHref(nav.href, feedUrl), 0, "", thumb)
        }
        // 少数服务器只给一个无 rel 的直链
        val raw = links.firstOrNull { it.rel.isBlank() && guessExt(it.href, it.type) in BOOK_EXTS }
        if (raw != null) {
            return OpdsEntry(
                title, false, resolveHref(raw.href, feedUrl), raw.length,
                guessExt(raw.href, raw.type), thumb
            )
        }
        return null
    }

    private fun guessExt(href: String, type: String): String {
        val path = href.substringBefore('?').substringBefore('#')
        val e = extOf(path.substringAfterLast('/'))
        if (e in BOOK_EXTS) return e
        val t = type.lowercase()
        return when {
            t.contains("cbz") -> "cbz"
            t.contains("cbr") -> "cbr"
            t.contains("zip") -> "zip"
            t.contains("rar") -> "rar"
            t.contains("7z") -> "7z"
            t.contains("pdf") -> "pdf"
            else -> ""
        }
    }
}

/** SMB（jcifs-ng） */
object SmbClient {

    private fun context(auth: AuthCredentials?): jcifs.CIFSContext {
        val base = jcifs.context.BaseContext(jcifs.config.PropertyConfiguration(java.util.Properties()))
        return if (auth != null && auth.user.isNotBlank())
            base.withCredentials(jcifs.smb.NtlmPasswordAuthenticator("", auth.user, auth.pass))
        else base
    }

    /** base 形如 smb://192.168.0.25/share/ 或 smb://192.168.0.25/ */
    fun normalize(base: String): String {
        var url = base.trim()
        if (!url.startsWith("smb://")) url = "smb://" + url.removePrefix("//")
        if (!url.endsWith("/")) url += "/"
        return url
    }

    /** 进入 SMB 子目录前的存在性确认（懒缓存的二次加载第一步） */
    fun probe(url: String, auth: AuthCredentials?): RemoteClient.ProbeResult = try {
        val f = jcifs.smb.SmbFile(normalize(url), context(auth))
        if (f.exists()) RemoteClient.ProbeResult(true)
        else RemoteClient.ProbeResult(false, "共享目录不存在或已被移除")
    } catch (e: Exception) {
        RemoteClient.ProbeResult(false, e.message?.take(80) ?: "无法访问 SMB 目录")
    }

    fun list(base: String, auth: AuthCredentials?): List<RemoteItem> {
        val url = normalize(base)
        val dir = jcifs.smb.SmbFile(url, context(auth))
        return dir.listFiles()
            .filter { it.name != "." && it.name != ".." }
            .map { RemoteItem(it.name.trimEnd('/'), it.isDirectory, it.url.toString(), it.length()) }
            .sortedWith(compareByDescending<RemoteItem> { it.isDir }.thenBy { it.name.lowercase() })
    }

    fun download(url: String, auth: AuthCredentials?, cacheDir: File, name: String, sizeHint: Long): File {
        val f = jcifs.smb.SmbFile(normalize(url), context(auth))
        val dir = File(cacheDir, "remote").apply { mkdirs() }
        val safe = name.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]"), "_")
        val out = File(dir, if (sizeHint > 0) "${sizeHint}_$safe" else safe)
        if (out.exists() && out.length() > 0) return out
        val input: java.io.InputStream = f.openInputStream()
        input.use { inp ->
            val tmp = File(dir, "$safe.tmp")
            FileOutputStream(tmp).use { inp.copyTo(it) }
            if (!tmp.renameTo(out)) { tmp.copyTo(out, overwrite = true); tmp.delete() }
        }
        return out
    }
}
