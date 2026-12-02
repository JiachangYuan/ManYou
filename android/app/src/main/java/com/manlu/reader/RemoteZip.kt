package com.manlu.reader

import android.graphics.Bitmap
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.zip.Inflater

/** 服务器没开 Range 分段读取，只能整包下载 */
class RangeNotSupportedException(message: String) : Exception(message)

/** 远端文件访问失败（HTTP 错误 / 网络异常） */
class RemoteAccessException(message: String) : Exception(message)

/** ZIP 结构不支持流式解析（ZIP64 / 加密 / 损坏 / 非 ZIP） */
class ZipFormatException(message: String) : Exception(message)

/**
 * 用 HTTP Range 直接随机读取远端文件，不落盘。
 * 一次只取需要的那几十 KB，因此可以“边下边看”。
 */
class HttpRangeFile(
    private val url: String,
    private val auth: AuthCredentials?,
) {
    private var knownSize = -1L

    /** 单次 Range 请求的上限。服务器只给回一小段时会自动续读，因此这里可以取大一些减少请求数。 */
    private val chunkSize = 512 * 1024

    private fun requestBuilder(range: String?): Request.Builder {
        val rb = Request.Builder().url(url)
            // 关掉 OkHttp 默认的 gzip，否则某些服务器会返回压缩后的整包、Content-Range 失效
            .header("Accept-Encoding", "identity")
        if (range != null) rb.header("Range", range)
        auth?.header()?.let { rb.header("Authorization", it) }
        return rb
    }

    /** 文件总长度；顺带判断服务器是否支持 Range */
    fun size(): Long {
        if (knownSize > 0) return knownSize
        RemoteClient.http.newCall(requestBuilder("bytes=0-0").build()).execute().use { resp ->
            val total = resp.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: -1L
            when {
                resp.code == 206 && total > 0 -> {
                    knownSize = total
                    return total
                }
                resp.code == 200 -> throw RangeNotSupportedException("服务器未开启分段读取（Range）")
                resp.code != 206 -> throw RemoteAccessException(httpMessage(resp.code))
                else -> Unit   // 206 但没带总长度：交给下面的 HEAD 兜底
            }
        }
        // 少数服务器返回 206 但不带总长度，用 HEAD 补齐
        RemoteClient.http.newCall(requestBuilder(null).head().build()).execute().use { resp ->
            val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
            if (len > 0) {
                knownSize = len
                return len
            }
        }
        throw RangeNotSupportedException("无法确认文件大小，服务器未正确返回 Content-Range")
    }

    /**
     * 读取 [offset, offset+length) 字节。
     * 按 chunkSize 拆成多次小请求；若服务器只返回了请求区间的一部分，
     * 会从实际拿到的位置继续读，而不是把「短响应」误判成 ZIP 损坏。
     */
    fun read(offset: Long, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val out = ByteArrayOutputStream(length)
        var pos = offset
        var remaining = length
        var guard = 0
        while (remaining > 0) {
            if (guard++ > 2048) throw RemoteAccessException("分段读取次数过多，已中止")
            val want = minOf(remaining, chunkSize)
            val rb = requestBuilder("bytes=$pos-${pos + want - 1}")
            RemoteClient.http.newCall(rb.build()).execute().use { resp ->
                when {
                    resp.code == 206 -> {
                        // 校验起点：有些服务器忽略 Range 的 start，只回 206，不校验会读到错位数据
                        val cr = resp.header("Content-Range")
                        val start = cr?.substringAfter("bytes ", "")?.substringBefore('-')
                            ?.trim()?.toLongOrNull()
                        if (start != null && start != pos) {
                            throw RangeNotSupportedException("服务器分段起点不正确（返回 $start，应为 $pos）")
                        }
                        val chunk = resp.body?.bytes() ?: ByteArray(0)
                        if (chunk.isEmpty()) throw RemoteAccessException("服务器返回了空的分段数据")
                        // 服务器偶尔会多给（忽略 end），只取本次需要的部分
                        val got = minOf(chunk.size, want)
                        out.write(chunk, 0, got)
                        pos += got
                        remaining -= got
                    }
                    resp.code == 200 -> throw RangeNotSupportedException("服务器未开启分段读取（Range）")
                    else -> throw RemoteAccessException(httpMessage(resp.code))
                }
            }
        }
        return out.toByteArray()
    }

    private fun httpMessage(code: Int): String = when (code) {
        401, 403 -> "认证失败（HTTP $code）：请检查用户名和密码"
        404 -> "文件不存在（HTTP 404）"
        416 -> "读取范围超出文件大小"
        else -> "读取失败 HTTP $code"
    }
}

/** ZIP 中央目录中的一条记录 */
class RemoteZipEntry(
    val name: String,
    val method: Int,
    val compressedSize: Long,
    val uncompressedSize: Long,
    val localOffset: Long,
    val encrypted: Boolean,
)

private val REMOTE_IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif")

private fun u16(b: ByteArray, p: Int): Int =
    (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8)

private fun u32(b: ByteArray, p: Int): Long =
    (b[p].toLong() and 0xFF) or
        ((b[p + 1].toLong() and 0xFF) shl 8) or
        ((b[p + 2].toLong() and 0xFF) shl 16) or
        ((b[p + 3].toLong() and 0xFF) shl 24)

/** 远端 ZIP 的目录解析与单条目解压（只用 Range 请求，不整包下载） */
object RemoteZip {

    /** 解析中央目录，返回所有图片条目 */
    fun imageEntries(file: HttpRangeFile): List<RemoteZipEntry> {
        val size = file.size()
        if (size < 22) throw ZipFormatException("文件太小，不是有效的 ZIP")
        val tailLen = minOf(size, 66_560L).toInt()
        val tailStart = size - tailLen
        val tail = file.read(tailStart, tailLen)
        var eocd = -1
        var i = tail.size - 22
        while (i >= 0) {
            if (u32(tail, i) == 0x06054b50L) {
                eocd = i
                break
            }
            i--
        }
        if (eocd < 0) throw ZipFormatException("没有找到 ZIP 目录（可能不是 ZIP）")
        val count = u16(tail, eocd + 10)
        val cdSize = u32(tail, eocd + 12)
        val cdOffset = u32(tail, eocd + 16)
        if (cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL || count == 0xFFFF) {
            throw ZipFormatException("ZIP64 暂不支持流式阅读")
        }
        if (cdSize <= 0L || cdSize > 32L * 1024 * 1024) throw ZipFormatException("ZIP 目录异常")
        if (cdOffset + cdSize > size) throw ZipFormatException("ZIP 目录越界，文件可能损坏")

        var cdStart = cdOffset
        var cd = file.read(cdStart, cdSize.toInt())
        // 部分压缩包前面被塞了自解压头/自定义前缀，EOCD 里的中央目录偏移会整体偏移。
        // 这时按目录签名回推真实起点，并把差值补到每个条目的本地头偏移上。
        var offsetDelta = 0L
        if (cd.size < 4 || u32(cd, 0) != 0x02014b50L) {
            val found = indexOfSignature(tail, 0x02014b50L)
            if (found >= 0) {
                val actual = tailStart + found
                offsetDelta = actual - cdOffset
                cdStart = actual
                cd = file.read(cdStart, minOf(cdSize, size - cdStart).toInt())
            }
        }
        val result = mutableListOf<RemoteZipEntry>()
        var p = 0
        while (p + 46 <= cd.size) {
            if (u32(cd, p) != 0x02014b50L) break
            val flags = u16(cd, p + 8)
            val method = u16(cd, p + 10)
            val comp = u32(cd, p + 20)
            val uncomp = u32(cd, p + 24)
            val nameLen = u16(cd, p + 28)
            val extraLen = u16(cd, p + 30)
            val commentLen = u16(cd, p + 32)
            val localOffset = u32(cd, p + 42) + offsetDelta
            val nameEnd = p + 46 + nameLen
            if (nameEnd > cd.size) break
            val name = decodeName(cd.copyOfRange(p + 46, nameEnd), flags and 0x800 != 0)
            p = nameEnd + extraLen + commentLen
            if (name.endsWith("/") || comp <= 0) continue
            if (extOf(name) !in REMOTE_IMAGE_EXT) continue
            result.add(
                RemoteZipEntry(
                    name = name,
                    method = method,
                    compressedSize = comp,
                    uncompressedSize = uncomp,
                    localOffset = localOffset,
                    encrypted = flags and 0x1 != 0,
                )
            )
        }
        if (result.isEmpty()) throw ZipFormatException("压缩包里没有图片")
        return result.sortedBy { it.name.lowercase() }
    }

    /** 读出单个条目并解压成图片字节（一次 Range 请求同时取本地头和数据） */
    fun readEntry(file: HttpRangeFile, entry: RemoteZipEntry): ByteArray {
        if (entry.compressedSize > 48L * 1024 * 1024) throw ZipFormatException("单页体积过大")
        val total = file.size()
        val wanted = 30L + 1024L + entry.compressedSize
        val len = (total - entry.localOffset).coerceAtMost(wanted).toInt()
        if (len < 30) throw ZipFormatException("ZIP 结构损坏")
        val block = file.read(entry.localOffset, len)
        if (block.size < 30 || u32(block, 0) != 0x04034b50L) throw ZipFormatException("ZIP 结构损坏")
        val nameLen = u16(block, 26)
        val extraLen = u16(block, 28)
        val dataStart = 30 + nameLen + extraLen
        val dataLen = entry.compressedSize.toInt()
        val raw: ByteArray = if (dataStart + dataLen <= block.size) {
            block.copyOfRange(dataStart, dataStart + dataLen)
        } else {
            // 本地头额外字段过长被截断时，补一次精确请求
            file.read(entry.localOffset + dataStart, dataLen)
        }
        return when (entry.method) {
            0 -> raw
            8 -> inflateRaw(raw)
            else -> throw ZipFormatException("不支持的压缩方式 ${entry.method}")
        }
    }

    /** 在字节数组中找 4 字节小端签名 */
    private fun indexOfSignature(bytes: ByteArray, sig: Long): Int {
        val s0 = (sig and 0xFF).toByte()
        val s1 = ((sig shr 8) and 0xFF).toByte()
        val s2 = ((sig shr 16) and 0xFF).toByte()
        val s3 = ((sig shr 24) and 0xFF).toByte()
        for (i in 0..bytes.size - 4) {
            if (bytes[i] == s0 && bytes[i + 1] == s1 &&
                bytes[i + 2] == s2 && bytes[i + 3] == s3
            ) return i
        }
        return -1
    }

    private fun inflateRaw(data: ByteArray): ByteArray {
        val inflater = Inflater(true)
        try {
            inflater.setInput(data)
            val out = ByteArrayOutputStream(data.size * 3 + 1024)
            val buf = ByteArray(64 * 1024)
            while (!inflater.finished()) {
                val n = runCatching { inflater.inflate(buf) }.getOrElse {
                    throw ZipFormatException("解压失败：${it.message}")
                }
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }

    private fun decodeName(bytes: ByteArray, utf8Flag: Boolean): String {
        if (utf8Flag) return String(bytes, Charsets.UTF_8)
        val utf8 = String(bytes, Charsets.UTF_8)
        if (utf8.toByteArray(Charsets.UTF_8).contentEquals(bytes)) return utf8
        return runCatching { String(bytes, charset("GBK")) }.getOrDefault(utf8)
    }
}

/**
 * 远端压缩包的页面来源：只按页发 Range 请求，翻到哪页取哪页。
 * 额外做 1~2 页预取，翻页手感接近本地文件。
 */
class RemoteZipPageSource private constructor(
    private val file: HttpRangeFile,
    private val pages: List<RemoteZipEntry>,
) : PageSource {

    /** 原始页字节缓存：按访问顺序淘汰，总字节数封顶 48MB */
    private val cache = LinkedHashMap<Int, ByteArray>(48, 0.75f, true)
    private var cacheBytes = 0L
    private val prefetchExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "zip-prefetch").apply { isDaemon = true }
    }

    @Volatile
    private var closed = false

    override val pageCount: Int get() = pages.size

    override fun loadPage(index: Int, reqWidth: Int): Bitmap? {
        val bytes = bytesOf(index) ?: return null
        return decodeScaled(bytes, reqWidth)
    }

    private fun bytesOf(index: Int): ByteArray? {
        if (index !in pages.indices) return null
        synchronized(cache) { cache[index]?.let { return it } }
        val data = RemoteZip.readEntry(file, pages[index])
        synchronized(cache) {
            if (closed) return data
            cache.remove(index)?.let { cacheBytes -= it.size }
            cache[index] = data
            cacheBytes += data.size
            while (cacheBytes > 48L * 1024 * 1024 && cache.size > 1) {
                val it = cache.entries.iterator()
                val eldest = it.next()
                cacheBytes -= eldest.value.size
                it.remove()
            }
            if (cacheBytes < 0) cacheBytes = 0
        }
        return data
    }

    override fun cover(): Bitmap? = loadPage(0, 512)

    /** 后台预取，不阻塞当前翻页 */
    fun prefetch(indexes: IntArray) {
        if (closed) return
        for (i in indexes) {
            if (i !in pages.indices) continue
            val cached = synchronized(cache) { cache.containsKey(i) }
            if (cached) continue
            runCatching {
                prefetchExec.execute {
                    if (closed) return@execute
                    runCatching { bytesOf(i) }
                }
            }
        }
    }

    override fun close() {
        closed = true
        prefetchExec.shutdownNow()
    }

    companion object {
        fun open(url: String, auth: AuthCredentials?): RemoteZipPageSource {
            val f = HttpRangeFile(url, auth)
            val pages = RemoteZip.imageEntries(f)
            if (pages.any { it.encrypted }) throw ZipFormatException("加密 ZIP 不支持流式阅读")
            return RemoteZipPageSource(f, pages)
        }
    }
}
