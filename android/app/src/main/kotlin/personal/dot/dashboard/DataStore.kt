package personal.dot.dashboard

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

internal class DataStore(files: File) {
    private val file = AtomicFile(File(files, "user-data.json"))

    fun perform(appId: String, request: JSONObject): Any {
        val method = Formats.string(request, "method")
        val state = load()
        val data = state.optJSONObject(appId) ?: JSONObject()
        if (method == "keys") return JSONArray(data.keys().asSequence().toList().sorted())
        val key = Formats.string(request, "key")
        if (key.isEmpty() || key.length > 240 || key.any(Char::isISOControl)) throw IOException("数据键无效")
        when (method) {
            "get" -> return data.opt(key) ?: JSONObject.NULL
            "set" -> {
                val value = request.opt("value") ?: throw IOException("缺少要保存的 JSON 值")
                checkDepth(value, 0)
                data.put(key, value)
            }
            "remove" -> data.remove(key)
            else -> throw IOException("未知存储操作")
        }
        if (data.length() == 0) state.remove(appId) else state.put(appId, data)
        checkSize(data, APP_LIMIT)
        Formats.atomicWrite(file, checkSize(state, TOTAL_LIMIT))
        return JSONObject.NULL
    }

    fun export(output: OutputStream, id: String?, installedIds: List<String>) {
        val state = load()
        val selected = if (id == null) state else JSONObject().put(id, state.optJSONObject(id) ?: JSONObject())
        for (installedId in installedIds) {
            if (!selected.has(installedId)) selected.put(installedId, JSONObject())
        }
        val backup = JSONObject().put("format", BACKUP_FORMAT).put("version", 1).put("apps", selected)
        output.write(checkSize(backup, BACKUP_LIMIT))
    }

    fun readBackup(input: InputStream): JSONObject {
        val backup = Formats.json(Formats.read(input, BACKUP_LIMIT))
        if (backup.opt("format") != BACKUP_FORMAT || Formats.integer(backup, "version") != 1) {
            throw IOException("备份格式或版本无效")
        }
        val apps = backup.optJSONObject("apps") ?: throw IOException("备份缺少应用数据")
        for (id in apps.keys()) {
            Formats.id(id)
            val data = apps.optJSONObject(id) ?: throw IOException("备份中有无效的应用数据")
            for (key in data.keys()) {
                if (key.isEmpty() || key.length > 240 || key.any(Char::isISOControl)) throw IOException("备份中有无效的数据键")
                checkDepth(data.get(key), 0)
            }
            checkSize(data, APP_LIMIT)
        }
        checkSize(apps, TOTAL_LIMIT)
        return apps
    }

    fun restore(apps: JSONObject) {
        val state = load()
        for (id in apps.keys()) state.put(id, apps.getJSONObject(id))
        Formats.atomicWrite(file, checkSize(state, TOTAL_LIMIT))
    }

    fun remove(appId: String) {
        val state = load()
        state.remove(Formats.id(appId))
        Formats.atomicWrite(file, checkSize(state, TOTAL_LIMIT))
    }

    fun checkpoint(): ByteArray = checkSize(load(), TOTAL_LIMIT)

    fun recover(checkpoint: InputStream) {
        val state = Formats.json(Formats.read(checkpoint, TOTAL_LIMIT))
        Formats.atomicWrite(file, checkSize(state, TOTAL_LIMIT))
    }

    private fun load(): JSONObject {
        if (!file.baseFile.isFile && !File(file.baseFile.path + ".bak").isFile) return JSONObject()
        return file.openRead().use { Formats.json(Formats.read(it, TOTAL_LIMIT)) }
    }

    private fun checkDepth(value: Any, depth: Int) {
        if (depth > 32) throw IOException("数据嵌套超过 32 层")
        when (value) {
            is JSONObject -> for (key in value.keys()) checkDepth(value.get(key), depth + 1)
            is JSONArray -> for (index in 0 until value.length()) checkDepth(value.get(index), depth + 1)
        }
    }

    private fun checkSize(value: JSONObject, limit: Int): ByteArray {
        val bytes = value.toString().toByteArray()
        if (bytes.size > limit) throw IOException("数据超过存储容量限制")
        return bytes
    }

    companion object {
        const val APP_LIMIT = 4 * Formats.MIB
        private const val TOTAL_LIMIT = 32 * Formats.MIB
        private const val BACKUP_LIMIT = TOTAL_LIMIT + 1024
        private const val BACKUP_FORMAT = "dot-dashboard-data"
    }
}
