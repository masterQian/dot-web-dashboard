package personal.dot.dashboard

import android.app.Activity
import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

internal class OfflineWeb(
    private val context: Activity,
    private val app: AppPackage?,
    private val catalog: () -> List<AppPackage>,
    private val onMessage: (String, JavaScriptReplyProxy) -> Unit,
    private val onCrash: () -> Unit,
    private val onRoute: (String) -> Unit = {}
) {
    private val host = app?.let { appHost(it.id) } ?: HOME_HOST
    private val origin = "https://" + host
    private val policy = "default-src 'self'; script-src 'self' 'unsafe-inline' 'wasm-unsafe-eval'; " +
        "style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self' data:; " +
        "media-src 'self' blob: data:; worker-src blob:; connect-src 'self'; object-src 'none'; " +
        "frame-src 'self'; frame-ancestors 'self'; form-action 'none'; base-uri 'self'"

    val view = WebView(context).apply {
        setBackgroundColor(context.getColor(R.color.console_background))
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.blockNetworkLoads = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        webChromeClient = WebChromeClient()
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !accepts(request.url)

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                if (request.url.scheme == "data" || request.url.scheme == "blob") null else serve(request)

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                if (url != null && url.length <= 4096 && accepts(Uri.parse(url))) onRoute(url)
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                onCrash()
                return true
            }
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(this, "DotNative", setOf(origin)) { _, message, source, main, reply ->
                if (main && accepts(source)) message.data?.let { onMessage(it, reply) }
            }
        }
    }

    fun start(savedUrl: String? = null) {
        val entry = if (app == null) "index.html" else app.entry.split('/').joinToString("/") { Uri.encode(it) }
        val saved = savedUrl?.let(Uri::parse)
        val savedPath = saved?.path?.removePrefix("/")
        val available = if (app == null || saved == null || savedPath == null || !accepts(saved)) false
            else try {
                File(app.root, Formats.path(savedPath)).isFile
            }
            catch (_: IOException) {
                false
            }
        view.loadUrl(if (available) requireNotNull(savedUrl) else origin + "/" + entry)
    }

    private fun accepts(uri: Uri): Boolean = uri.scheme == "https" && uri.host == host
        && uri.userInfo == null && uri.port in setOf(-1, 443)

    private fun serve(request: WebResourceRequest): WebResourceResponse {
        val uri = request.url
        if (!accepts(uri) || request.method != "GET") return error(403, "Forbidden")
        try {
            val path = Formats.path(uri.path?.removePrefix("/").orEmpty())
            if (app != null) {
                if (path == Formats.SDK) return asset("storage.js")
                return file(File(app.root, path), request)
            }
            if (path in setOf("index.html", "home.css", "home.js")) return asset(path)
            val parts = path.split('/')
            if (parts.size == 3 && parts[0] == "icons") {
                val target = catalog().firstOrNull { it.id == parts[1] && it.version.toString() == parts[2] }
                if (target != null) return file(File(target.root, target.icon), request)
            }
        }
        catch (_: IOException) {
            return error(404, "Not Found")
        }
        return error(404, "Not Found")
    }

    private fun asset(path: String): WebResourceResponse =
        response(path, 200, "OK", emptyMap(), context.assets.open(path))

    private fun file(file: File, request: WebResourceRequest): WebResourceResponse {
        if (!file.isFile) return error(404, "Not Found")
        val size = file.length()
        val range = request.requestHeaders.entries.firstOrNull { it.key.equals("Range", true) }?.value
        if (range == null) {
            return response(file.name, 200, "OK", mapOf("Accept-Ranges" to "bytes", "Content-Length" to size.toString()), file.inputStream())
        }
        val match = RANGE.matchEntire(range)
        if (match != null && size > 0) {
            val startText = match.groupValues[1]
            val endText = match.groupValues[2]
            val endValue = endText.toLongOrNull()
            val start = if (startText.isEmpty()) endValue?.let { (size - it).coerceAtLeast(0) } else startText.toLongOrNull()
            val end = if (startText.isEmpty() || endText.isEmpty()) size - 1 else endValue?.coerceAtMost(size - 1)
            if (start != null && end != null && start <= end && start < size) {
                val length = end - start + 1
                val input = file.inputStream()
                try {
                    input.channel.position(start)
                    return response(file.name, 206, "Partial Content", mapOf(
                        "Accept-Ranges" to "bytes", "Content-Range" to "bytes " + start + "-" + end + "/" + size,
                        "Content-Length" to length.toString()
                    ), RangeStream(input, length))
                }
                catch (e: Exception) {
                    input.close()
                    throw e
                }
            }
        }
        return response("error.txt", 416, "Range Not Satisfiable", mapOf("Content-Range" to "bytes */" + size), ByteArrayInputStream(byteArrayOf()))
    }

    private fun error(code: Int, reason: String): WebResourceResponse =
        response("error.txt", code, reason, emptyMap(), ByteArrayInputStream(reason.toByteArray()))

    private fun response(path: String, code: Int, reason: String, extra: Map<String, String>, input: InputStream): WebResourceResponse {
        val extension = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val type = when (extension) {
            "js", "mjs" -> "text/javascript"
            "json", "map" -> "application/json"
            "svg" -> "image/svg+xml"
            "wasm" -> "application/wasm"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "webp" -> "image/webp"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
        }
        val encoding = if (type.startsWith("text/") || type == "application/json" || type == "image/svg+xml") "UTF-8" else null
        return WebResourceResponse(type, encoding, code, reason, mapOf(
            "Cache-Control" to "no-store",
            "Content-Security-Policy" to policy,
            "Origin-Agent-Cluster" to "?1",
            "Cross-Origin-Resource-Policy" to "same-origin",
            "Referrer-Policy" to "no-referrer",
            "X-Content-Type-Options" to "nosniff"
        ) + extra, input)
    }

    private class RangeStream(private val source: InputStream, private var remaining: Long) : InputStream() {
        override fun read(): Int {
            if (remaining == 0L) return -1
            val value = source.read()
            if (value >= 0) remaining--
            return value
        }

        override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
            if (count == 0) return 0
            if (remaining == 0L) return -1
            val size = source.read(bytes, offset, minOf(remaining, count.toLong()).toInt())
            if (size > 0) remaining -= size
            return size
        }

        override fun close() = source.close()
    }

    companion object {
        const val HOME_HOST = "dot-dashboard-home.invalid"
        private val RANGE = Regex("bytes=(\\d{0,19})-(\\d{0,19})")
        private val HEX = "0123456789abcdef"

        private fun appHost(id: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
            val label = buildString {
                for (byte in digest.take(24)) {
                    append(HEX[(byte.toInt() ushr 4) and 15])
                    append(HEX[byte.toInt() and 15])
                }
            }
            return "dot-app-" + label + ".invalid"
        }
    }
}
