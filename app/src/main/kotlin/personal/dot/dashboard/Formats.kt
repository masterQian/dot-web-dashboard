package personal.dot.dashboard

import android.util.AtomicFile
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

internal object Formats {
    const val EXTENSION = ".destiny"
    const val MAX_APP_ARCHIVE = 128L * 1024 * 1024
    const val MIME_TYPE = "application/vnd.dotconsole.destiny"
    const val ALTERNATE_MIME_TYPE = "application/x-destiny"
    const val MANIFEST = "dot-app.json"
    const val SDK = "_dot/storage.js"
    const val MIB = 1024 * 1024
    private val appId = Regex("[a-z][a-z0-9-]*(\\.[a-z][a-z0-9-]*)+")
    private val forbidden = Regex("[\\\\:%?#\\p{Cntrl}]")

    fun id(value: String): String {
        if (value.length > 120 || !appId.matches(value)) throw IOException("应用 ID 无效")
        return value
    }

    fun path(value: String): String {
        if (value.length > 512 || forbidden.containsMatchIn(value)) throw IOException("包内文件路径无效")
        val parts = value.split('/')
        if (parts.size > 24 || parts.any { it.isBlank() || it == "." || it == ".." || it.toByteArray().size > 240 }) {
            throw IOException("包内文件路径无效")
        }
        return value
    }

    fun string(objectValue: JSONObject, key: String): String =
        objectValue.opt(key) as? String ?: throw IOException("缺少有效字段 " + key)

    fun integer(objectValue: JSONObject, key: String): Int =
        (objectValue.opt(key) as? Int)?.takeIf { it > 0 } ?: throw IOException("字段 " + key + " 必须是正整数")

    fun json(bytes: ByteArray): JSONObject {
        try {
            val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes))
            val reader = JSONTokener(text.toString())
            val value = reader.nextValue()
            if (value is JSONObject && reader.nextClean() == '\u0000') return value
        }
        catch (e: JSONException) {
            throw IOException("JSON 格式无效", e)
        }
        catch (e: StackOverflowError) {
            throw IOException("JSON 嵌套过深", e)
        }
        throw IOException("需要一个 JSON 对象")
    }

    fun read(source: InputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        copy(source, output, limit.toLong())
        return output.toByteArray()
    }

    fun copy(source: InputStream, target: OutputStream, limit: Long): Long {
        val buffer = ByteArray(32768)
        var size = 0L
        while (true) {
            val count = source.read(buffer)
            if (count == -1) return size
            size += count
            if (size > limit) throw IOException("文件超过大小限制")
            target.write(buffer, 0, count)
        }
    }

    fun atomicWrite(file: AtomicFile, bytes: ByteArray) {
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            file.finishWrite(stream)
        }
        catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }

    fun mkdir(dir: File) {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("无法创建应用目录")
    }
}
