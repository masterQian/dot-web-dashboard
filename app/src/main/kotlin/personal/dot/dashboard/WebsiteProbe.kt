package personal.dot.dashboard

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.Executors

internal data class WebsiteInfo(val url: String, val title: String, val icon: Bitmap?, val pwa: PwaInfo? = null)
internal data class PwaInfo(val id: String, val start: String, val scope: String, val title: String, val icon: Bitmap?)

internal class WebsiteProbe(
    activity: Activity,
    private val url: String,
    private val complete: (Result<WebsiteInfo>) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val view = WebView(activity)
    private var icon: Bitmap? = null
    private var done = false
    private var reading = false
    private val timeout = Runnable { fail("等待网页响应超时。") }

    fun start() {
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onReceivedIcon(view: WebView, bitmap: Bitmap) {
                if (bitmap.width > 0 && bitmap.height > 0) icon = bitmap
            }
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.isForMainFrame && !isWebsite(request.url)

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) fail("无法打开网页。请检查网址和网络连接。")
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                if (request.isForMainFrame) fail("网页返回 HTTP " + response.statusCode + "。")
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                fail("网页渲染进程已退出。")
                return true
            }

            override fun onPageFinished(view: WebView, address: String?) {
                if (done || reading || address == null || !isWebsite(Uri.parse(address))) return
                reading = true
                main.postDelayed({ if (!done) readPage(address) }, 450)
            }
        }
        view.setDownloadListener { _, _, _, _, _ -> fail("链接指向下载文件。请输入网页地址。") }
        main.postDelayed(timeout, 25_000)
        view.loadUrl(url)
    }

    private fun readPage(address: String) {
        val page = view.url?.takeIf { isWebsite(Uri.parse(it)) } ?: address
        val browserTitle = view.title.orEmpty()
        view.evaluateJavascript(METADATA) { value ->
            if (done) return@evaluateJavascript
            val data = runCatching { JSONTokener(value).nextValue() as? JSONObject }.getOrNull()
            val host = Uri.parse(url).host.orEmpty()
            val title = (data?.optString("title").orEmpty().ifBlank { browserTitle })
                .replace(Regex("\\s+"), " ").filterNot(Char::isISOControl).trim().take(80).ifBlank { host }
            val candidates = data?.optJSONArray("icons")
            val addresses = (0 until (candidates?.length() ?: 0)).mapNotNull { candidates?.optString(it) }
            val favicon = icon
            io.execute {
                val resolved = favicon?.let(::thumbnail)
                    ?: (addresses + runCatching { URL(URL(page), "/favicon.ico").toString() }.getOrDefault(""))
                        .distinct().take(4).firstNotNullOfOrNull { runCatching { readIcon(it) }.getOrNull() }
                val pwa = runCatching { readPwa(page, data?.optString("manifest").orEmpty()) }.getOrNull()
                main.post {
                    if (!done) {
                        close()
                        complete(Result.success(WebsiteInfo(url, title, resolved, pwa)))
                    }
                }
            }
        }
    }

    private fun fail(text: String) {
        if (done) return
        close()
        complete(Result.failure(IOException(text)))
    }

    fun close() {
        if (done) return
        done = true
        main.removeCallbacksAndMessages(null)
        view.destroy()
    }

    private companion object {
        val io = Executors.newFixedThreadPool(2)
        const val MAX_ICON = 1024 * 1024
        const val ICON_SIZE = 128
        const val METADATA = """(() => ({title: document.title.slice(0, 256),
            manifest: document.querySelector('link[rel~="manifest"]')?.href.slice(0, 4096), icons:
            Array.from(document.querySelectorAll('link[rel]')).filter(link =>
                link.relList.contains('icon') || link.relList.contains('apple-touch-icon'))
                .map(link => link.href).filter(url => url.length < 131072).slice(0, 3)}))()"""

        fun readPwa(page: String, manifest: String): PwaInfo? {
            if (manifest.isBlank() || !AppPackage.sameOrigin(page, manifest)) return null
            val pageUrl = URL(page)
            if (pageUrl.protocol != "https" && pageUrl.host !in setOf("localhost", "127.0.0.1", "[::1]")) return null
            val source = URL(manifest)
            val connection = source.openConnection() as HttpURLConnection
            val json = try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 2400
                connection.readTimeout = 2400
                if (connection.responseCode != 200) return null
                connection.inputStream.use { Formats.json(Formats.read(it, 64 * 1024)) }
            } finally {
                connection.disconnect()
            }
            val title = json.optString("name").ifBlank { json.optString("short_name") }
                .replace(Regex("\\s+"), " ").filterNot(Char::isISOControl).trim().take(80)
            if (title.isBlank() || (!json.has("start_url") && !json.has("display"))) return null
            val start = runCatching { AppPackage.website(URL(source, json.optString("start_url").ifBlank { page }).toString()) }
                .getOrNull()?.takeIf { AppPackage.sameOrigin(page, it) } ?: return null
            val base = URL(start)
            val id = runCatching {
                AppPackage.website(URL(URL(base, "/"), json.optString("id").ifBlank { start }).toString().substringBefore('#'))
            }.getOrNull()?.takeIf { AppPackage.sameOrigin(start, it) } ?: start.substringBefore('#')
            val defaultScope = URL(base, ".").toString()
            val scope = runCatching {
                AppPackage.website(URL(source, json.optString("scope").ifBlank { defaultScope }).toString().substringBefore('#').substringBefore('?'))
            }.getOrNull()?.takeIf { AppPackage.sameOrigin(start, it) && base.path.startsWith(URL(it).path.ifEmpty { "/" }) }
                ?: defaultScope
            val icons = json.optJSONArray("icons")
            val icon = (0 until (icons?.length() ?: 0)).asSequence().take(16)
                .mapNotNull { icons?.optJSONObject(it)?.optString("src")?.takeIf(String::isNotBlank) }
                .take(2).firstNotNullOfOrNull { runCatching { readIcon(URL(source, it).toString()) }.getOrNull() }
            return PwaInfo(id, start, scope, title, icon)
        }

        fun isWebsite(uri: Uri): Boolean =
            uri.scheme in setOf("http", "https") && uri.userInfo == null &&
                uri.host?.let { !OfflineWeb.isLocalHost(it) } == true

        fun thumbnail(image: Bitmap): Bitmap {
            val ratio = minOf(1.0, ICON_SIZE.toDouble() / maxOf(image.width, image.height))
            return Bitmap.createScaledBitmap(image, (image.width * ratio).toInt().coerceAtLeast(1),
                (image.height * ratio).toInt().coerceAtLeast(1), true)
        }

        fun readIcon(address: String): Bitmap? {
            val bytes = if (address.startsWith("data:image/")) {
                val value = address.substringAfter(',', "")
                if (address.substringBefore(',').endsWith(";base64")) Base64.decode(value, Base64.DEFAULT)
                else Uri.decode(value).toByteArray()
            } else downloadIcon(address)
            if (bytes.isEmpty() || bytes.size > MAX_ICON) return null
            val text = bytes.take(512).toByteArray().toString(Charsets.UTF_8)
            if ("<svg" in text) return bytes.inputStream().use { AppIcons.svg(it, ICON_SIZE) }
            return try {
                AppIcons.raster(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), ICON_SIZE)
            } catch (_: IOException) {
                // ICO files can contain standard PNG images, which Android decodes directly.
                embeddedPng(bytes)?.let { AppIcons.raster(ImageDecoder.createSource(ByteBuffer.wrap(it)), ICON_SIZE) }
            }
        }

        fun embeddedPng(bytes: ByteArray): ByteArray? {
            if (bytes.size < 22 || bytes[0].toInt() != 0 || bytes[1].toInt() != 0 || bytes[2].toInt() != 1) return null
            val buffer = ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val count = buffer.getShort(4).toInt() and 0xFFFF
            for (index in 0 until minOf(count, (bytes.size - 6) / 16)) {
                val offset = buffer.getInt(18 + index * 16)
                val length = buffer.getInt(14 + index * 16)
                if (offset >= 0 && length >= 8 && offset <= bytes.size - length &&
                    bytes[offset].toInt() == -119 && bytes[offset + 1] == 80.toByte() &&
                    bytes[offset + 2] == 78.toByte() && bytes[offset + 3] == 71.toByte()) {
                    return bytes.copyOfRange(offset, offset + length)
                }
            }
            return null
        }

        fun downloadIcon(address: String): ByteArray {
            var url = URL(address)
            repeat(4) {
                if (!isWebsite(Uri.parse(url.toString()))) throw IOException("无效图标地址")
                val connection = url.openConnection() as HttpURLConnection
                try {
                    connection.instanceFollowRedirects = false
                    connection.connectTimeout = 3200
                    connection.readTimeout = 3200
                    val status = connection.responseCode
                    if (status in setOf(301, 302, 303, 307, 308)) {
                        url = URL(url, connection.getHeaderField("Location") ?: throw IOException("图标地址无效"))
                    } else if (status == 200) {
                        return connection.inputStream.use { Formats.read(it, MAX_ICON) }
                    } else {
                        throw IOException("图标 HTTP " + status)
                    }
                } finally {
                    connection.disconnect()
                }
            }
            throw IOException("图标重定向次数过多")
        }
    }
}
