package com.manlu.reader

import android.content.Context
import android.net.Uri

/**
 * 画质增强页的样张来源：按「最近阅读的书 + 页码」重新打开页面。
 * 与阅读器 / 书架封面用的是同一套 PageSource，本地压缩包、图片文件夹、PDF、
 * OPDS/WebDAV 远端 zip 都能取到真实页面；远端优先走 Range 流式，失败才整包缓存。
 */
object SampleSource {

    fun open(ctx: Context, b: SampleBook): PageSource {
        // OPDS 页流：逐页取图，不下载整本（Komga 不支持 Range，只能走这条路）
        if (b.pseUrl.isNotBlank()) {
            return PsePageSource.open(b.pseUrl, AuthCredentials(b.user, b.pass), b.pseCount)
        }
        if (b.isRemote) {
            val type = when (b.type) {
                "cbz" -> "zip"
                "cbr" -> "rar"
                else -> b.type
            }
            val auth = AuthCredentials(b.user, b.pass)
            if (type == "zip") {
                runCatching { RemoteZipPageSource.open(b.uri, auth) }
                    .onSuccess { return it }
            }
            return openDownloaded(ctx, b, type)
        }

        val uri = Uri.parse(b.uri)
        return when (b.type) {
            "pdf" -> PdfPageSource(ctx, uri)
            "folder" -> FolderPageSource(ctx, uri)
            else -> {
                val f = Archive.localCopy(ctx, uri, b.name, b.size)
                ArchivePageSource.open(f, b.type, passwords = BookStore.passwords(ctx))
            }
        }
    }

    private fun openDownloaded(ctx: Context, b: SampleBook, type: String): PageSource {
        val f = RemoteClient.download(
            b.uri, AuthCredentials(b.user, b.pass), ctx.cacheDir,
            "${b.name.ifBlank { "remote" }}.$type", b.size,
        )
        return when (type) {
            "pdf" -> PdfPageSource(ctx, Uri.fromFile(f))
            else -> ArchivePageSource.open(f, type, passwords = BookStore.passwords(ctx))
        }
    }
}
