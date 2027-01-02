package personal.dot.dashboard

import android.app.Activity
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.URLUtilCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import com.google.android.material.R as MaterialR

internal class OfflineWeb(
    private val context: Activity,
    private val app: AppPackage,
    private val onMessage: (String, JavaScriptReplyProxy) -> Unit,
    private val onCrash: () -> Unit,
    private val onRoute: (String) -> Unit = {},
    private val downloads: WebDownloads? = null,
    private val onDownloadUnavailable: () -> Unit = {},
    private val onChooseFile: (WebView, WebChromeClient.FileChooserParams, ValueCallback<Array<Uri>>) -> Boolean
) {
    private val externalStart = app.link
    private val host = if (externalStart == null) appHost(app.id) else ""
    private val origin = "https://" + host
    private val appPolicy = "default-src 'self' https: http:; " +
        "script-src 'self' https: http: 'unsafe-inline' 'wasm-unsafe-eval'; " +
        "style-src 'self' https: http: 'unsafe-inline'; img-src 'self' https: http: data: blob:; " +
        "font-src 'self' https: http: data:; media-src 'self' https: http: blob: data:; " +
        "worker-src 'self' blob:; connect-src 'self' https: http: wss: ws: blob: data:; " +
        "object-src 'none'; frame-ancestors 'self'; form-action 'self' https: http:; base-uri 'self'"
    private val exportScript by lazy {
        context.assets.open("file-export.js").bufferedReader().use { it.readText() }
    }
    private var exportAtDocumentStart = false
    private var exportBridge = false
    private var navigation = 0

    val view = WebView(context).apply {
        setBackgroundColor(context.role(MaterialR.attr.colorSurface))
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.blockNetworkLoads = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams
            ): Boolean {
                val page = navigation
                return onChooseFile(webView, fileChooserParams) { files ->
                    filePathCallback.onReceiveValue(files.takeIf { navigation == page })
                }
            }
        }
        webViewClient = if (externalStart != null) NetworkClient() else object : NetworkClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !accepts(request.url) && !isNetworkUrl(request.url)

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val uri = request.url
                if (accepts(uri)) return serve(request)
                if (uri.scheme == "data" || uri.scheme == "blob" || isNetworkUrl(uri)) return null
                return error(403, "Forbidden")
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (exportBridge && !exportAtDocumentStart && url != null && accepts(Uri.parse(url))) {
                    view.evaluateJavascript(exportScript, null)
                }
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                if (url != null && url.length <= 4096) {
                    val uri = Uri.parse(url)
                    if (accepts(uri)) onRoute(url)
                }
            }
        }

        if (externalStart == null && WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(this, "DotNative", setOf(origin)) { _, message, source, main, reply ->
                if (main && accepts(source)) message.data?.let { onMessage(it, reply) }
            }
            if (downloads != null) {
                exportBridge = true
                WebViewCompat.addWebMessageListener(this, "DotFileNative", setOf(origin)) { view, message, source, main, reply ->
                    if (main && accepts(source)) message.data?.let { downloads.message(view, it, reply) }
                }
                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    WebViewCompat.addDocumentStartJavaScript(this, exportScript, setOf(origin))
                    exportAtDocumentStart = true
                }
            }
        }
        if (downloads != null) {
            setDownloadListener { url, userAgent, disposition, mime, _ ->
                val target = Uri.parse(url)
                val current = this.url?.let(Uri::parse)
                if (isNetworkUrl(target)) {
                    downloads.networkDownload(this, url, userAgent.orEmpty(), disposition, mime)
                } else if (exportBridge && current != null && accepts(current) &&
                    (accepts(target) || target.scheme == "blob" || target.scheme == "data")) {
                    val name = URLUtilCompat.getFilenameFromContentDisposition(disposition.orEmpty())
                        ?: if (accepts(target)) target.lastPathSegment.orEmpty() else ""
                    val script = "globalThis.__dotDownload?.(" + JSONObject.quote(url) + "," +
                        JSONObject.quote(name) + "," + JSONObject.quote(mime.orEmpty()) + ");"
                    evaluateJavascript(if (exportAtDocumentStart) script else exportScript + "\n" + script, null)
                } else {
                    onDownloadUnavailable()
                }
            }
        }
    }

    private open inner class NetworkClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            !isNetworkUrl(request.url)

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            navigation++
            downloads?.detach(view)
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            onCrash()
            return true
        }
    }

    fun start(savedUrl: String? = null) {
        if (externalStart != null) {
            view.loadUrl(externalStart)
            return
        }
        val entry = app.entry.split('/').joinToString("/") { Uri.encode(it) }
        val saved = savedUrl?.let(Uri::parse)
        val savedPath = saved?.path?.removePrefix("/")
        val available = if (saved == null || savedPath == null || !accepts(saved)) false
            else try {
                File(requireNotNull(app.root), Formats.path(savedPath)).isFile
            }
            catch (_: IOException) {
                false
            }
        view.loadUrl(if (available) requireNotNull(savedUrl) else origin + "/" + entry)
    }

    private fun accepts(uri: Uri): Boolean = externalStart == null && uri.scheme == "https" && uri.host == host
        && uri.userInfo == null && uri.port in setOf(-1, 443)

    private fun isNetworkUrl(uri: Uri): Boolean = (uri.scheme == "https" || uri.scheme == "http") &&
        uri.userInfo == null && uri.host?.let { !isLocalHost(it) } == true

    private fun serve(request: WebResourceRequest): WebResourceResponse {
        val uri = request.url
        if (!accepts(uri) || request.method != "GET") return error(403, "Forbidden")
        try {
            val path = Formats.path(uri.path?.removePrefix("/").orEmpty())
            if (path == Formats.SDK) {
                if (exportBridge && !exportAtDocumentStart) {
                    val storage = context.assets.open("storage.js").bufferedReader().use { it.readText() }
                    return response(path, 200, "OK", emptyMap(),
                        ByteArrayInputStream((exportScript + "\n" + storage).toByteArray()))
                }
                return asset("storage.js")
            }
            return file(File(requireNotNull(app.root), path), request)
        }
        catch (_: IOException) {
            return error(404, "Not Found")
        }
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
            "Content-Security-Policy" to appPolicy,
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
        fun isLocalHost(host: String): Boolean {
            val name = host.trimEnd('.').lowercase(Locale.ROOT)
            return name == HOME_HOST || (name.startsWith("dot-app-") && name.endsWith(".invalid"))
        }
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
