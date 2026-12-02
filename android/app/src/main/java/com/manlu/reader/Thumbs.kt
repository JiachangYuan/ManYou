package com.manlu.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import okhttp3.Request
import java.io.File
import java.util.concurrent.Executors

/**
 * OPDS 封面缩略图加载：内存 LruCache + 磁盘缓存，避免滚动时反复请求。
 * 服务器不支持缩略图时返回 null，界面显示占位。
 */
object Thumbs {

    private val mem = LruCache<String, Bitmap>(96)
    private val exec = Executors.newFixedThreadPool(3) { r ->
        Thread(r, "thumbs").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    fun cacheDir(ctx: Context): File = File(ctx.cacheDir, "opds_thumbs")

    fun load(
        ctx: Context,
        url: String,
        auth: AuthCredentials?,
        reqWidth: Int,
        cb: (String, Bitmap?) -> Unit,
    ) {
        if (url.isBlank()) {
            cb(url, null)
            return
        }
        mem.get(url)?.let { cb(url, it); return }
        val app = ctx.applicationContext
        runCatching {
            exec.execute {
                val bmp = runCatching { fetch(app, url, auth, reqWidth) }.getOrNull()
                if (bmp != null) mem.put(url, bmp)
                main.post { cb(url, bmp) }
            }
        }
    }

    private fun fetch(ctx: Context, url: String, auth: AuthCredentials?, reqWidth: Int): Bitmap? {
        val dir = cacheDir(ctx).apply { mkdirs() }
        val disk = File(dir, "${url.hashCode().toUInt().toString(16)}.jpg")
        if (disk.exists() && disk.length() > 0) {
            BitmapFactory.decodeFile(disk.absolutePath)?.let { return it }
        }
        val rb = Request.Builder().url(url).header("Accept", "image/*")
        auth?.header()?.let { rb.header("Authorization", it) }
        RemoteClient.http.newCall(rb.build()).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val bytes = resp.body?.bytes() ?: return null
            val bmp = decodeScaled(bytes, reqWidth) ?: return null
            runCatching {
                disk.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            }
            return bmp
        }
    }

    fun clear(ctx: Context) {
        mem.evictAll()
        cacheDir(ctx).deleteRecursively()
    }
}
