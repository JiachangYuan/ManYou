package com.manlu.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.documentfile.provider.DocumentFile
import net.lingala.zip4j.ZipFile
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/** 统一页面来源抽象 */
interface PageSource {
    val pageCount: Int
    /** 同步解码指定页（调用方放在后台线程） */
    fun loadPage(index: Int, reqWidth: Int): Bitmap?
    fun cover(): Bitmap?
    fun close()
}

/** 压缩包需要密码 / 密码错误 */
class PasswordRequiredException(message: String) : Exception(message)

private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")
private val ARCHIVE_EXT = setOf("zip", "cbz", "rar", "cbr", "7z")

fun extOf(name: String): String = name.substringAfterLast('.', "").lowercase()

object Archive {

    /** 把 SAF/file 内容复制到应用缓存，之后直接按文件读取（快速随机访问）。 */
    fun localCopy(ctx: Context, uri: Uri, name: String, size: Long): File {
        val dir = File(ctx.cacheDir, "archives").apply { mkdirs() }
        val safe = name.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]"), "_")
        val f = File(dir, "${size}_$safe")
        if (f.exists() && f.length() == size) return f
        val tmp = File(dir, "$safe.tmp")
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(tmp).use { out -> input.copyTo(out) }
        } ?: throw IllegalStateException("无法打开文件: $name")
        if (!tmp.renameTo(f)) { tmp.copyTo(f, overwrite = true); tmp.delete() }
        return f
    }

    fun clearCaches(ctx: Context) {
        File(ctx.cacheDir, "archives").deleteRecursively()
        File(ctx.cacheDir, "nested").deleteRecursively()
        File(ctx.cacheDir, "remote").deleteRecursively()
        File(ctx.cacheDir, "opds_thumbs").deleteRecursively()
        File(ctx.filesDir, "covers").deleteRecursively()
    }

    fun cacheSize(ctx: Context): Long =
        (File(ctx.cacheDir, "archives").walk().sumOf { it.length() }) +
            (File(ctx.cacheDir, "nested").walk().sumOf { it.length() }) +
            (File(ctx.cacheDir, "remote").walk().sumOf { it.length() }) +
            (File(ctx.cacheDir, "opds_thumbs").walk().sumOf { it.length() })

    fun coverCacheFile(ctx: Context, bookId: String): File =
        File(File(ctx.filesDir, "covers").apply { mkdirs() }, "$bookId-v2.jpg")
}

/** 按目标宽度解码字节，inSampleSize 降采样控制内存 */
fun decodeScaled(data: ByteArray, reqWidth: Int): Bitmap? {
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(data, 0, data.size, opts)
    if (opts.outWidth <= 0) return null
    var sample = 1
    while (opts.outWidth / (sample * 2) >= reqWidth) sample *= 2
    val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(data, 0, data.size, decodeOpts)
}

fun decodeScaled(stream: InputStream, reqWidth: Int): Bitmap? = decodeScaled(stream.readBytes(), reqWidth)

/**
 * 通用压缩包页面来源：zip/cbz（zip4j，支持加密与中文密码）、rar/cbr（junrar，RAR4）、
 * 7z（commons-compress），并支持压缩包内嵌套压缩包（深度 2）。
 */
class ArchivePageSource(
    private val pages: List<Pair<String, (Int) -> Bitmap?>>,
    private val closeables: List<AutoCloseable>,
) : PageSource {

    override val pageCount: Int get() = pages.size

    /** zip4j / junrar / 7z 的归档对象不是线程安全的；预取线程池与当前页解码会并发，这里串行化 */
    private val readLock = Any()

    override fun loadPage(index: Int, reqWidth: Int): Bitmap? = synchronized(readLock) {
        pages.getOrNull(index)?.second?.invoke(reqWidth)
    }

    override fun cover(): Bitmap? = synchronized(readLock) {
        pages.firstOrNull()?.second?.invoke(512)
    }

    override fun close() = closeables.forEach { runCatching { it.close() } }

    companion object {

        fun open(file: File, ext: String, depth: Int = 0, passwords: List<String> = emptyList()): ArchivePageSource {
            val pages = mutableListOf<Pair<String, (Int) -> Bitmap?>>()
            val closeables = mutableListOf<AutoCloseable>()
            build(file, ext, depth, passwords, "", pages, closeables)
            if (pages.isEmpty()) throw IllegalStateException("压缩包内没有找到图片")
            return ArchivePageSource(pages, closeables)
        }

        private fun nestedCache(file: File, innerName: String): File {
            val cacheDir: File = file.parentFile?.parentFile ?: File(".")
            val dir = File(cacheDir, "nested")
            dir.mkdirs()
            val safe = innerName.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]"), "_")
            return File(dir, "${file.length()}_$safe")
        }

        private fun build(
            file: File,
            ext: String,
            depth: Int,
            passwords: List<String>,
            prefix: String,
            pages: MutableList<Pair<String, (Int) -> Bitmap?>>,
            closeables: MutableList<AutoCloseable>,
        ) {
            when (ext) {
                "zip", "cbz" -> buildZip(file, depth, passwords, prefix, pages, closeables)
                "rar", "cbr" -> buildRar(file, depth, prefix, pages, closeables)
                "7z" -> build7z(file, depth, prefix, pages, closeables)
                else -> throw IllegalStateException("不支持的格式: .$ext")
            }
        }

        private fun buildZip(
            file: File,
            depth: Int,
            passwords: List<String>,
            prefix: String,
            pages: MutableList<Pair<String, (Int) -> Bitmap?>>,
            closeables: MutableList<AutoCloseable>,
        ) {
            val zf = ZipFile(file)
            if (zf.isEncrypted) {
                if (passwords.isEmpty()) throw PasswordRequiredException("压缩包已加密，需要密码")
                var unlocked = false
                for (pw in passwords) {
                    zf.setPassword(pw.toCharArray())
                    try {
                        zf.fileHeaders.firstOrNull { !it.isDirectory && extOf(it.fileName) in IMAGE_EXT }
                            ?.let { h -> zf.getInputStream(h).use { it.read() } }
                        unlocked = true
                        break
                    } catch (_: Exception) {
                    }
                }
                if (!unlocked) throw PasswordRequiredException("密码不正确")
            }
            for (h in zf.fileHeaders) {
                if (h.isDirectory) continue
                val name = h.fileName
                val e = extOf(name)
                when {
                    e in IMAGE_EXT -> pages.add(prefix + name to { w -> decodeScaled(zf.getInputStream(h), w) })
                    e in ARCHIVE_EXT && depth < 2 -> {
                        val inner = nestedCache(file, name.substringAfterLast('/'))
                        if (!inner.exists() || inner.length() == 0L) {
                            zf.getInputStream(h).use { input -> FileOutputStream(inner).use { input.copyTo(it) } }
                        }
                        runCatching {
                            build(inner, e, depth + 1, passwords, "$prefix$name/", pages, closeables)
                        }.onFailure {
                            if (it is PasswordRequiredException) throw it
                        }
                    }
                }
            }
        }

        private fun buildRar(
            file: File,
            depth: Int,
            prefix: String,
            pages: MutableList<Pair<String, (Int) -> Bitmap?>>,
            closeables: MutableList<AutoCloseable>,
        ) {
            val rar = com.github.junrar.Archive(file)
            closeables.add(rar)
            for (h in rar.fileHeaders) {
                if (h.isDirectory) continue
                val name = h.fileName
                val e = extOf(name)
                when {
                    e in IMAGE_EXT -> pages.add(prefix + name to { w -> decodeScaled(rar.getInputStream(h), w) })
                    e in ARCHIVE_EXT && depth < 2 -> {
                        val inner = nestedCache(file, name.substringAfterLast('\\').substringAfterLast('/'))
                        if (!inner.exists() || inner.length() == 0L) {
                            rar.getInputStream(h).use { input -> FileOutputStream(inner).use { input.copyTo(it) } }
                        }
                        runCatching { build(inner, e, depth + 1, emptyList(), "$prefix$name/", pages, closeables) }
                    }
                }
            }
        }

        private fun build7z(
            file: File,
            depth: Int,
            prefix: String,
            pages: MutableList<Pair<String, (Int) -> Bitmap?>>,
            closeables: MutableList<AutoCloseable>,
        ) {
            val sz = SevenZFile(file)
            closeables.add(sz)
            for (en in sz.entries) {
                if (en.isDirectory) continue
                val name = en.name
                val e = extOf(name)
                when {
                    e in IMAGE_EXT -> pages.add(prefix + name to { w -> decodeScaled(sz.getInputStream(en), w) })
                    e in ARCHIVE_EXT && depth < 2 -> {
                        val inner = nestedCache(file, name.substringAfterLast('/'))
                        if (!inner.exists() || inner.length() == 0L) {
                            sz.getInputStream(en).use { input -> FileOutputStream(inner).use { input.copyTo(it) } }
                        }
                        runCatching { build(inner, e, depth + 1, emptyList(), "$prefix$name/", pages, closeables) }
                    }
                }
            }
        }
    }
}

class PdfPageSource(ctx: Context, uri: Uri) : PageSource {

    private val fd: ParcelFileDescriptor =
        ctx.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("无法打开 PDF")
    private val renderer = PdfRenderer(fd)

    override val pageCount: Int get() = renderer.pageCount

    /** PdfRenderer 不支持并发 openPage，预取时统一串行 */
    private val readLock = Any()

    override fun loadPage(index: Int, reqWidth: Int): Bitmap? = synchronized(readLock) {
        if (index !in 0 until renderer.pageCount) return@synchronized null
        renderer.openPage(index).use { page ->
            val scale = reqWidth.toFloat() / page.width
            val w = (page.width * scale).toInt().coerceAtLeast(1)
            val h = (page.height * scale).toInt().coerceAtLeast(1)
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
        }
    }

    override fun cover(): Bitmap? = loadPage(0, 512)

    override fun close() {
        renderer.close()
        fd.close()
    }
}

/** 图片文件夹页面来源（SAF 目录） */
class FolderPageSource(ctx: Context, treeUri: Uri) : PageSource {

    private val ctx: Context = ctx.applicationContext
    private val files: List<DocumentFile> =
        DocumentFile.fromTreeUri(ctx, treeUri)?.listFiles()
            ?.filter { !it.isDirectory && extOf(it.name ?: "") in IMAGE_EXT }
            ?.sortedBy { (it.name ?: "").lowercase() }
            ?: emptyList()

    override val pageCount: Int get() = files.size

    override fun loadPage(index: Int, reqWidth: Int): Bitmap? {
        val f = files.getOrNull(index) ?: return null
        return ctx.contentResolver.openInputStream(f.uri)?.use { decodeScaled(it, reqWidth) }
    }

    override fun cover(): Bitmap? = loadPage(0, 512)

    override fun close() {}
}
