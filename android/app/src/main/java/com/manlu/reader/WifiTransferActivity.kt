package com.manlu.reader

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.manlu.reader.databinding.ActivityWifiBinding
import fi.iki.elonen.NanoHTTPD
import java.io.File
import java.net.NetworkInterface
import java.util.concurrent.Executors

/** WiFi 传书：浏览器访问手机地址上传/下载文件，文件保存到 incoming 后可扫描入书架 */
class WifiTransferActivity : ThemedActivity() {

    private lateinit var binding: ActivityWifiBinding
    private var server: TransferServer? = null
    private val bg = Executors.newSingleThreadExecutor()
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    inner class TransferServer(port: Int) : NanoHTTPD(port) {
        override fun serve(session: IHTTPSession): Response {
            return when (session.uri) {
                "/upload" -> handleUpload(session)
                "/file" -> handleDownload(session)
                else -> page(session)
            }
        }

        private fun incoming() = File(filesDir, "incoming").apply { mkdirs() }

        private fun page(session: IHTTPSession): Response {
            val accent = "#%06X".format(ThemeColors.color(this@WifiTransferActivity) and 0xFFFFFF)
            val rows = incoming().listFiles()?.joinToString("") {
                """<div class="row"><span>${escape(it.name)}</span><a href="/file?name=${java.net.URLEncoder.encode(it.name, "UTF-8")}">下载</a></div>"""
            } ?: ""
            val html = """
                <!doctype html><html><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width,initial-scale=1">
                <title>WiFi 传书</title>
                <style>
                  body{font-family:-apple-system,sans-serif;background:#F2F2F7;margin:0;padding:24px;max-width:640px;margin:0 auto}
                  h1{font-size:22px}
                  .card{background:#fff;border-radius:12px;padding:16px;margin-bottom:16px}
                  .row{display:flex;justify-content:space-between;padding:8px 0;border-bottom:0.5px solid #E5E5EA;font-size:14px}
                  .btn{background:$accent;color:#fff;border:0;border-radius:8px;padding:10px 18px;font-size:15px}
                  input[type=file]{margin:10px 0}
                </style></head><body>
                <h1>WiFi 传书</h1>
                <div class="card">
                  <form action="/upload" method="post" enctype="multipart/form-data">
                    <input type="file" name="file">
                    <button class="btn" type="submit">上传到手机</button>
                  </form>
                </div>
                <div class="card">
                  <h3>手机上的文件（${"%.1f".format(totalSize() / 1048576.0)} MB）</h3>
                  $rows
                </div>
                </body></html>
            """.trimIndent()
            return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html)
        }

        private fun handleUpload(session: IHTTPSession): Response {
            val files = mutableMapOf<String, String>()
            session.parseBody(files)
            // NanoHTTPD multipart：临时文件在 files["file"]，原始文件名在 parms["file"]
            val original = session.parms["file"] ?: ""
            val tmpPath = files["file"] ?: return newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "no file")
            val name = original.ifBlank { "upload_${System.currentTimeMillis()}.zip" }
            val safe = name.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]"), "_")
            val dest = File(incoming(), safe)
            File(tmpPath).copyTo(dest, overwrite = true)
            main.post {
                Toast.makeText(this@WifiTransferActivity, "收到文件：$safe", Toast.LENGTH_SHORT).show()
                refreshList()
            }
            return newFixedLengthResponse(Response.Status.REDIRECT, "text/html", "")
                .apply { addHeader("Location", "/") }
        }

        private fun handleDownload(session: IHTTPSession): Response {
            val name = session.parms["name"] ?: return newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", "bad")
            val f = File(incoming(), name.replace(Regex("[/\\\\]"), ""))
            if (!f.exists()) return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "not found")
            return newChunkedResponse(Response.Status.OK, "application/octet-stream", f.inputStream())
        }

        private fun totalSize() = incoming().listFiles()?.sumOf { it.length() } ?: 0L

        private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWifiBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.btnBack.setOnClickListener { finish() }
        binding.btnToggle.setOnClickListener { toggleServer() }
        binding.btnScan.setOnClickListener { scanIncoming() }
        refreshList()
    }

    private fun toggleServer() {
        if (server?.wasStarted() == true) {
            server!!.stop()
            server = null
            binding.tvStatus.text = "已停止"
            binding.btnToggle.text = "启动"
            return
        }
        bg.execute {
            try {
                val s = TransferServer(8089)
                s.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
                main.post {
                    server = s
                    binding.tvStatus.text = "运行中：http://${localIp()}:8089\n在电脑浏览器打开该地址即可上传/下载"
                    binding.btnToggle.text = "停止"
                }
            } catch (e: Exception) {
                main.post { Toast.makeText(this, "启动失败：${e.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun scanIncoming() {
        val dir = File(filesDir, "incoming").apply { mkdirs() }
        val books = dir.listFiles()?.mapNotNull { f ->
            val ext = extOf(f.name)
            if (ext !in setOf("zip", "cbz", "rar", "cbr", "7z", "pdf")) return@mapNotNull null
            Book(
                id = f.absolutePath.hashCode().toLong().toString(),
                uri = "file://" + f.absolutePath,
                name = f.name.removeSuffix(".$ext"),
                size = f.length(),
                type = ext,
            )
        } ?: emptyList()
        BookStore.addBooks(this, books)
        Toast.makeText(this, "新加入 ${books.size} 本", Toast.LENGTH_SHORT).show()
    }

    private fun refreshList() {
        val dir = File(filesDir, "incoming").apply { mkdirs() }
        val list = dir.listFiles()?.joinToString("\n") { "· ${it.name}（${"%.1f".format(it.length() / 1048576.0)} MB）" } ?: ""
        binding.tvFiles.text = list.ifBlank { "还没有通过 WiFi 传书收到文件" }
    }

    private fun localIp(): String = try {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }
            .first { it is java.net.Inet4Address && !it.isLoopbackAddress }
            .hostAddress ?: "0.0.0.0"
    } catch (_: Exception) {
        "0.0.0.0"
    }

    override fun onDestroy() {
        super.onDestroy()
        server?.stop()
        bg.shutdown()
    }
}
