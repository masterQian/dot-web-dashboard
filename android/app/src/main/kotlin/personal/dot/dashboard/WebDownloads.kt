package personal.dot.dashboard

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.WebView
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.URLUtilCompat
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.zip.ZipFile

@androidx.annotation.OptIn(UnstableApi::class)
internal class WebDownloads(
    private val activity: Activity,
    private val canStart: (WebView) -> Boolean,
    private val notify: (String) -> Unit,
    initialPickerOpen: Boolean,
    private val prepareApp: (File) -> PackageStore.PendingInstall,
    private val openInstall: (BackupStore.Install) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var transfer: Transfer? = null
    private var transformer: Transformer? = null
    private var saving = false
    var pickerOpen = initialPickerOpen
        private set
    private var closed = false
    private val expire = Runnable {
        transfer?.let { current ->
            if (!pickerOpen && !saving) {
                clear(current)
                if (current.notify) notify("等待网页文件数据超时。")
            }
        }
    }

    fun message(view: WebView, text: String, reply: JavaScriptReplyProxy) {
        if (closed || text.length > MAX_MESSAGE) return
        val request = runCatching { JSONObject(text) }.getOrNull() ?: return
        val id = request.optInt("id")
        val method = request.optString("method")
        if (method == "reportFailure") {
            if (canStart(view)) notify(request.optString("error").take(240))
            respond(reply, id, JSONObject().put("status", "ready"))
            return
        }
        val current = transfer
        if (method == "begin") {
            if (current != null || saving || pickerOpen || !canStart(view)) {
                respond(reply, id, failure("当前无法开始导出，请等待已有操作完成或返回该标签页。"))
                return
            }
            val size = request.optLong("size", -1)
            if (size !in 0..MAX_FILE) {
                respond(reply, id, failure("导出文件超过 2 GiB 或大小无效。"))
                return
            }
            val name = request.optString("name").take(1024)
            val type = mimeType(request.optString("mimeType"), name)
            val sourceType = mimeType(request.optString("sourceMimeType").ifEmpty { type }, "")
            val transcode = request.optBoolean("transcodeToMp4") ||
                (sourceType == WEBM && name.endsWith(".mp4", ignoreCase = true))
            if (transcode && (size == 0L || sourceType !in setOf(WEBM, BINARY))) {
                respond(reply, id, failure("转码需要有效的 WebM 视频。"))
                return
            }
            val session = UUID.randomUUID().toString()
            val file = File(activity.cacheDir, "web-export-" + session)
            val output = if (transcode) File(activity.cacheDir, "web-export-" + session + ".mp4") else file
            val outputName = if (transcode) name.substringBeforeLast('.').ifBlank { "recording" } + ".mp4" else name
            val outputType = if (transcode) MP4 else type
            val next = Transfer(view, session, file, output, fileName(outputName, outputType), outputType, size,
                request.optBoolean("saveAs"), request.optBoolean("notify"))
            transfer = next
            refreshTimeout()
            respond(reply, id, JSONObject().put("status", "ready").put("session", session))
            return
        }
        if (current == null || current.view !== view || request.optString("session") != current.session) {
            respond(reply, id, failure("导出会话已结束。"))
            return
        }
        if (current.writing || pickerOpen || saving) {
            respond(reply, id, failure("导出操作正在处理中。"))
            return
        }
        when (method) {
            "chunk" -> append(current, request, id, reply)
            "abort" -> {
                clear(current)
                respond(reply, id, JSONObject().put("status", "cancelled"))
            }
            "finish" -> {
                if (current.received != current.size) {
                    clear(current)
                    respond(reply, id, failure("导出文件的数据不完整。"))
                    return
                }
                handler.removeCallbacks(expire)
                current.complete = { respond(reply, id, it) }
                if (current.file != current.output) transcode(current) else publish(current)
            }
            else -> respond(reply, id, failure("无效的导出操作。"))
        }
    }

    private fun transcode(current: Transfer) {
        saving = true
        try {
            val listener = object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    transformer = null
                    saving = false
                    if (exportResult.videoMimeType != MimeTypes.VIDEO_H264 ||
                        (exportResult.audioMimeType != null && exportResult.audioMimeType != MimeTypes.AUDIO_AAC)) {
                        complete(current, failure("设备未生成 H.264/AAC 格式的 MP4。"))
                    } else {
                        publish(current)
                    }
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exception: ExportException) {
                    transformer = null
                    complete(current, failure("WebM 转 MP4 失败。请确认视频文件完整且编码规格受设备支持。"))
                }
            }
            val job = Transformer.Builder(activity)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .addListener(listener)
                .build()
            transformer = job
            val item = MediaItem.Builder().setUri(Uri.fromFile(current.file)).setMimeType(WEBM).build()
            if (current.notify) notify("正在转换为 MP4…")
            job.start(item, current.output.absolutePath)
        } catch (_: Exception) {
            transformer = null
            complete(current, failure("无法启动 WebM 转 MP4。"))
        }
    }

    private fun publish(current: Transfer) {
        if (current.saveAs) openPicker(current) else save(current, null)
    }

    private fun append(current: Transfer, request: JSONObject, id: Int, reply: JavaScriptReplyProxy) {
        val encoded = request.optString("data")
        if (encoded.isEmpty() || encoded.length > MAX_BASE64 ||
            request.optLong("offset", -1) != current.received) {
            clear(current)
            respond(reply, id, failure("文件数据块的大小或顺序无效。"))
            return
        }
        current.writing = true
        refreshTimeout()
        io.execute {
            val result = runCatching {
                val bytes = Base64.decode(encoded, Base64.DEFAULT)
                if (bytes.isEmpty() || bytes.size > CHUNK || current.received + bytes.size > current.size) {
                    throw IOException("文件数据块大小无效。")
                }
                current.file.appendBytes(bytes)
                bytes.size
            }
            handler.post {
                if (transfer !== current) return@post
                current.writing = false
                result.fold({ size ->
                    current.received += size
                    refreshTimeout()
                    respond(reply, id, JSONObject().put("status", "ready"))
                }, {
                    clear(current)
                    respond(reply, id, failure("无法写入导出缓存，请检查剩余存储空间。"))
                })
            }
        }
    }

    private fun openPicker(current: Transfer) {
        if (!canStart(current.view)) {
            complete(current, failure("请返回该标签页后重新打开保存对话框。"))
            return
        }
        try {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(destinationMimeType(current.name, current.mimeType))
                .putExtra(Intent.EXTRA_TITLE, current.name)
            @Suppress("DEPRECATION")
            activity.startActivityForResult(intent, PICKER_REQUEST)
            pickerOpen = true
        } catch (_: Exception) {
            complete(current, failure("无法打开系统文件保存对话框。"))
        }
    }

    fun pickerResult(resultCode: Int, data: Intent?) {
        if (!pickerOpen) return
        pickerOpen = false
        val uri = data?.data?.takeIf { it.scheme == "content" }
        val current = transfer
        if (current == null) {
            if (resultCode == Activity.RESULT_OK && uri != null) io.execute { deleteDocument(uri) }
            return
        }
        when {
            resultCode == Activity.RESULT_CANCELED -> complete(current, JSONObject().put("status", "cancelled"))
            resultCode != Activity.RESULT_OK || uri == null -> complete(current, failure("系统文件选择器未返回文件。"))
            else -> save(current, uri)
        }
    }

    private fun save(current: Transfer, destination: Uri?) {
        saving = true
        io.execute {
            val result = runCatching {
                val input = if (current.size == 0L) ByteArray(0).inputStream() else current.output.inputStream()
                input.use { source ->
                    if (destination == null) saveToDownloads(current.name, current.mimeType, source)
                    else writeFile(destination, current.name, source)
                }
            }.getOrElse {
                if (destination != null) deleteDocument(destination)
                failure("无法保存文件，请检查剩余存储空间或所选位置。")
            }
            handler.post { complete(current, result) }
        }
    }

    fun networkDownload(view: WebView, url: String, userAgent: String, disposition: String?, mime: String?) {
        if (closed || transfer != null || saving || pickerOpen || !canStart(view)) {
            if (!closed) notify("当前有文件操作正在进行，请稍后重试。")
            return
        }
        saving = true
        io.execute {
            val result = runCatching { download(URL(url), userAgent, disposition, mime) }
                .getOrElse { NetworkResult.Saved(failure("网络文件下载失败：" + (it.message ?: "连接异常"))) }
            handler.post {
                saving = false
                when (result) {
                    is NetworkResult.Saved -> if (!closed) showResult(result.status)
                    is NetworkResult.App -> {
                        if (closed) io.execute(result.preview::close)
                        else openInstall(result.preview)
                    }
                }
            }
        }
    }

    private fun download(initial: URL, agent: String, disposition: String?, mime: String?): NetworkResult {
        var url = initial
        repeat(10) {
            if (url.protocol !in setOf("http", "https") || url.userInfo != null || url.host.isBlank() ||
                OfflineWeb.isLocalHost(url.host)) throw IOException("下载地址无效。")
            val connection = url.openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                connection.setRequestProperty("User-Agent", agent)
                CookieManager.getInstance().getCookie(url.toString())?.let {
                    connection.setRequestProperty("Cookie", it)
                }
                val code = connection.responseCode
                if (code in REDIRECTS) {
                    val next = connection.getHeaderField("Location") ?: throw IOException("重定向地址缺失。")
                    url = URL(url, next)
                } else {
                    if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP " + code)
                    if (connection.contentLengthLong > MAX_FILE) throw IOException("文件超过 2 GiB。")
                    val header = connection.getHeaderField("Content-Disposition") ?: disposition
                    val suggested = URLUtilCompat.getFilenameFromContentDisposition(header.orEmpty())
                        ?: Uri.parse(url.toString()).lastPathSegment.orEmpty()
                    val type = mimeType(connection.contentType ?: mime.orEmpty(), suggested)
                    return connection.inputStream.buffered().use { source ->
                        val name = fileName(suggested, type)
                        source.mark(4)
                        val zip = source.read() == 0x50 && source.read() == 0x4b &&
                            source.read() == 0x03 && source.read() == 0x04
                        source.reset()
                        if (zip && connection.contentLengthLong <= Formats.MAX_APP_ARCHIVE) {
                            inspectDownload(name, type, source)
                        } else {
                            NetworkResult.Saved(saveToDownloads(name, type, source))
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("下载重定向次数过多。")
    }

    private fun inspectDownload(name: String, type: String, source: InputStream): NetworkResult {
        val archive = File.createTempFile("web-download-", ".zip", activity.cacheDir)
        try {
            archive.outputStream().use { Formats.copy(source, it, MAX_FILE) }
            val app = if (archive.length() <= Formats.MAX_APP_ARCHIVE) {
                try {
                    val hasManifest = ZipFile(archive).use { it.getEntry(Formats.MANIFEST)?.isDirectory == false }
                    if (hasManifest) prepareApp(archive) else null
                } catch (_: IOException) {
                    null
                }
            } else null
            return if (app != null) NetworkResult.App(BackupStore.Install(app))
            else NetworkResult.Saved(archive.inputStream().use { saveToDownloads(name, type, it) })
        } finally {
            archive.delete()
        }
    }

    private sealed interface NetworkResult {
        class Saved(val status: JSONObject) : NetworkResult
        class App(val preview: BackupStore.Install) : NetworkResult
    }

    private fun saveToDownloads(name: String, type: String, source: InputStream): JSONObject {
        val resolver = activity.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, destinationMimeType(name, type))
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("无法创建下载文件。")
        try {
            val result = writeFile(uri, name, source)
            val updated = resolver.update(uri, ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }, null, null)
            if (updated != 1) throw IOException("无法发布下载文件。")
            return result
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    private fun writeFile(uri: Uri, name: String, source: InputStream): JSONObject {
        val resolver = activity.contentResolver
        val output = resolver.openOutputStream(uri, "w") ?: throw IOException("无法打开目标文件。")
        var size = 0L
        output.use {
            val buffer = ByteArray(CHUNK)
            while (true) {
                val count = source.read(buffer)
                if (count < 0) break
                size += count
                if (size > MAX_FILE) throw IOException("文件超过 2 GiB。")
                it.write(buffer, 0, count)
            }
        }
        val displayName = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: name
        return JSONObject().put("status", "saved").put("name", displayName).put("size", size)
    }

    private fun deleteDocument(uri: Uri) {
        runCatching { DocumentsContract.deleteDocument(activity.contentResolver, uri) }
    }

    fun detach(view: WebView) {
        transfer?.takeIf { it.view === view && !saving }?.let(::clear)
    }

    fun close() {
        closed = true
        transformer?.let {
            transformer = null
            it.cancel()
            saving = false
        }
        if (!saving) transfer?.let(::clear)
    }

    private fun complete(current: Transfer, result: JSONObject) {
        saving = false
        clear(current)
        if (!closed) {
            current.complete?.invoke(result)
            if (current.notify && result.optString("status") != "failed") showResult(result)
        }
    }

    private fun clear(current: Transfer) {
        transfer = null
        handler.removeCallbacks(expire)
        io.execute {
            current.file.delete()
            if (current.output != current.file) current.output.delete()
        }
    }

    private fun refreshTimeout() {
        handler.removeCallbacks(expire)
        handler.postDelayed(expire, 60_000)
    }

    private fun showResult(result: JSONObject) {
        when (result.optString("status")) {
            "saved" -> notify("已保存 " + result.getString("name"))
            "cancelled" -> notify("已取消保存。")
            "failed" -> notify(result.getString("error"))
        }
    }

    private fun respond(reply: JavaScriptReplyProxy, id: Int, result: JSONObject) {
        runCatching { reply.postMessage(result.put("id", id).toString()) }
    }

    private fun failure(message: String) = JSONObject().put("status", "failed").put("error", message)

    private fun mimeType(value: String, name: String): String {
        val clean = value.substringBefore(';').trim().lowercase(Locale.ROOT)
        if (clean != BINARY && MIME.matches(clean)) return clean
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: BINARY
    }

    private fun fileName(suggested: String, mime: String): String {
        val clean = suggested.replace(INVALID_NAME, "_").trim(' ', '.').ifEmpty { "download" }
        val defaultExtension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
        val name = if ('.' !in clean && defaultExtension != null) clean + "." + defaultExtension else clean
        if (name.toByteArray().size <= 240) return name
        val suffix = name.substringAfterLast('.', "").takeIf { it.toByteArray().size <= 60 }.orEmpty()
        val stem = if (suffix.isEmpty()) name else name.substringBeforeLast('.')
        val prefix = stem.codePoints().limit(44).toArray().let { String(it, 0, it.size) }
        return if (suffix.isEmpty()) prefix else prefix + "." + suffix
    }

    private fun destinationMimeType(name: String, type: String): String {
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val types = MimeTypeMap.getSingleton()
        if (extension.isEmpty() || types.getExtensionFromMimeType(type).equals(extension, ignoreCase = true)) return type
        // Providers can append a different extension if the MIME type and filename conflict.
        return types.getMimeTypeFromExtension(extension) ?: BINARY
    }

    private class Transfer(
        val view: WebView, val session: String, val file: File, val output: File, val name: String, val mimeType: String,
        val size: Long, val saveAs: Boolean, val notify: Boolean
    ) {
        var received = 0L
        var writing = false
        var complete: ((JSONObject) -> Unit)? = null
    }

    companion object {
        const val PICKER_REQUEST = 104
        private const val CHUNK = 256 * 1024
        private const val MAX_BASE64 = (CHUNK + 2) / 3 * 4
        private const val MAX_MESSAGE = MAX_BASE64 + 4096
        private const val MAX_FILE = 2L * 1024 * 1024 * 1024
        private const val BINARY = "application/octet-stream"
        private const val WEBM = "video/webm"
        private const val MP4 = "video/mp4"
        private val MIME = Regex("[a-z0-9!#$%&'+.^_~-]+/[a-z0-9!#$%&'+.^_~-]+")
        private val INVALID_NAME = Regex("""[\\/:*?"<>|\p{Cntrl}]""")
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private val io = Executors.newSingleThreadExecutor()
    }
}
