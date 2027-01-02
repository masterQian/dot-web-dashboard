package personal.dot.dashboard

import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

internal data class AppPackage(
    val id: String,
    val name: String,
    val version: Int,
    val entry: String,
    val icon: String,
    val root: File?,
    private val manifest: JSONObject,
    val link: String? = null,
    val builtIn: Boolean = false,
    val pwaId: String? = null,
    val iconModifiedAt: Long = 0L
) {
    val canRename: Boolean get() = link != null && pwaId == null && !builtIn
    val kind: String
        get() = when {
            builtIn -> "builtIn"
            pwaId != null -> "pwa"
            link != null -> "link"
            else -> "package"
        }

    fun details(): JSONObject {
        val fields = JSONObject()
        manifest.keys().forEach { key -> fields.put(key, manifest.get(key)) }
        fields.put("id", id).put("name", name).put("version", version).put("entry", entry).put("icon", icon)
        if (link != null || builtIn) fields.remove("entry")
        if (builtIn) fields.put("implementation", if (link == null) "Android 原生" else "在线网页")
        if (link != null) fields.put("url", link)
        return JSONObject().put("manifest", fields)
    }

    companion object {
        const val BUILTIN_PREFIX = "dot.builtin."
        private const val LINK_PREFIX = "dot.link."

        fun native(id: String, name: String, version: Int, icon: String): AppPackage =
            AppPackage(id, name, version, "", icon, null, JSONObject(), builtIn = true)

        fun displayName(input: String): String {
            val name = input.trim()
            if (name.isEmpty() || name.length > 80 || name.any(Char::isISOControl)) throw IOException("请输入 1 至 80 个字符的名称。")
            return name
        }

        fun website(input: String): String {
            val value = input.trim()
            val parsed = try {
                URI(value)
            } catch (_: java.net.URISyntaxException) {
                throw IOException("请输入有效的 HTTP 或 HTTPS 网页链接。")
            }
            val uri = Uri.parse(parsed.toString()).normalizeScheme()
            if (value.length > 4096 || uri.scheme !in setOf("http", "https") ||
                parsed.host.isNullOrEmpty() || parsed.rawUserInfo != null ||
                parsed.port !in -1..65535 || parsed.port == 0 || OfflineWeb.isLocalHost(parsed.host)) {
                throw IOException("请输入有效的 HTTP 或 HTTPS 网页链接。")
            }
            return uri.toString()
        }

        fun linkManifest(url: String, title: String, icon: String, id: String = linkId(url)): JSONObject = JSONObject()
            .put("manifestVersion", 1)
            .put("id", id)
            .put("name", title)
            .put("version", 1)
            .put("entry", "index.html")
            .put("icon", icon)
            .put("url", url)

        fun linkId(url: String): String {
            val uri = URI(url)
            val host = uri.host.lowercase(Locale.ROOT).trimEnd('.')
            val reverse = host.split('.').asReversed().joinToString(".") { label ->
                val clean = label.replace(Regex("[^a-z0-9-]"), "-").trim('-')
                if (clean.firstOrNull()?.isLetter() == true) clean else "h-" + clean
            }.take(72).trimEnd('.', '-')
            val path = uri.rawPath.ifEmpty { "/" }
            val location = listOf(host, uri.scheme, uri.port.toString(), path, uri.rawQuery, uri.rawFragment).joinToString("\n")
            return LINK_PREFIX + reverse + ".page-" + digest(location).take(24)
        }

        fun legacyLinkId(url: String): String = LINK_PREFIX + "site-" + digest(url)

        fun pwaPackageId(id: String): String = LINK_PREFIX + "pwa-" + digest(id)

        fun sameOrigin(first: String, second: String): Boolean = runCatching {
            val a = java.net.URL(website(first))
            val b = java.net.URL(website(second))
            a.protocol.equals(b.protocol, true) && a.host.equals(b.host, true) &&
                (if (a.port == -1) a.defaultPort else a.port) == (if (b.port == -1) b.defaultPort else b.port)
        }.getOrDefault(false)

        private fun digest(text: String): String = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray()).joinToString("") { "%02x".format(Locale.ROOT, it) }

        fun read(root: File): AppPackage {
            val json = File(root, Formats.MANIFEST).inputStream().use { Formats.json(Formats.read(it, 16 * 1024)) }
            if (Formats.integer(json, "manifestVersion") != 1) throw IOException("当前控制台不支持此清单版本")
            val id = Formats.id(Formats.string(json, "id"))
            val name = displayName(Formats.string(json, "name"))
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
            var pwaId: String? = null
            val link = if (id.startsWith(LINK_PREFIX)) {
                val url = website(Formats.string(json, "url"))
                if (id.startsWith(LINK_PREFIX + "pwa-")) {
                    val identity = website(Formats.string(json, "pwaId"))
                    val scope = website(Formats.string(json, "pwaScope"))
                    if (id != pwaPackageId(identity) || !sameOrigin(url, identity) || !sameOrigin(url, scope)) {
                        throw IOException("PWA 应用信息无效")
                    }
                    pwaId = identity
                } else if (id != linkId(url) && id != legacyLinkId(url)) throw IOException("网页链接包的应用 ID 无效")
                url
            } else null
            return AppPackage(id, name, version, entry, icon, root, json, link, pwaId = pwaId,
                iconModifiedAt = image.lastModified())
        }
    }
}
