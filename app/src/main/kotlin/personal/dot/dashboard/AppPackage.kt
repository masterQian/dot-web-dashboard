package personal.dot.dashboard

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale

internal data class AppPackage(
    val id: String,
    val name: String,
    val version: Int,
    val entry: String,
    val icon: String,
    val root: File
) {
    fun summary(): JSONObject = JSONObject().put("id", id).put("name", name).put("version", version)
        .put("icon", "https://" + OfflineWeb.HOME_HOST + "/icons/" + id + "/" + version + "?updated=" + File(root, icon).lastModified())

    companion object {
        fun read(root: File): AppPackage {
            val json = File(root, Formats.MANIFEST).inputStream().use { Formats.json(Formats.read(it, 16 * 1024)) }
            if (Formats.integer(json, "manifestVersion") != 1) throw IOException("当前控制台不支持此清单版本")
            val id = Formats.id(Formats.string(json, "id"))
            val name = Formats.string(json, "name").trim()
            if (name.isEmpty() || name.length > 80 || name.any(Char::isISOControl)) throw IOException("应用名称无效")
            val version = Formats.integer(json, "version")
            val entry = Formats.path(Formats.string(json, "entry"))
            val lower = entry.lowercase(Locale.ROOT)
            if (!(lower.endsWith(".html") || lower.endsWith(".htm")) || !File(root, entry).isFile) {
                throw IOException("找不到清单中指定的 HTML 入口")
            }
            val icon = Formats.path(Formats.string(json, "icon"))
            val image = File(root, icon)
            if (!icon.lowercase(Locale.ROOT).matches(Regex(".+\\.(png|webp|jpe?g|svg)"))
                || !image.isFile || image.length() > Formats.MIB) {
                throw IOException("应用图标不存在、格式不支持或超过 1 MiB")
            }
            return AppPackage(id, name, version, entry, icon, root)
        }
    }
}
