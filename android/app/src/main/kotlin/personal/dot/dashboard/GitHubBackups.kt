package personal.dot.dashboard

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import android.util.Base64OutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class GitHubBackups(context: Context) {
    private val stored = AtomicFile(File(context.noBackupFilesDir, "github-cloud.bin"))

    fun repository(): String? = load()?.repository

    fun configure(repository: String, token: String): String {
        val credentials = Credentials(repository.trim(), token.trim().ifEmpty { load()?.token.orEmpty() })
        Client(credentials).verifyPrivate()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret(create = true))
        val content = JSONObject().put("repository", credentials.repository).put("token", credentials.token)
        Formats.atomicWrite(stored, cipher.iv + cipher.doFinal(content.toString().toByteArray()))
        return credentials.repository
    }

    fun disconnect() = stored.delete()

    fun connect(): Client {
        val credentials = load() ?: throw IOException("请在内置「GitHub」配置仓库和 Fine-grained PAT")
        return Client(credentials).apply { verifyPrivate() }
    }

    private fun load(): Credentials? {
        if (!stored.baseFile.isFile && !File(stored.baseFile.path + ".bak").isFile) return null
        try {
            val bytes = stored.openRead().use { Formats.read(it, 4096) }
            if (bytes.size <= IV_LENGTH) throw IOException("GitHub 凭据无法读取")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secret(create = false), GCMParameterSpec(128, bytes, 0, IV_LENGTH))
            val json = Formats.json(cipher.doFinal(bytes, IV_LENGTH, bytes.size - IV_LENGTH))
            return Credentials(Formats.string(json, "repository"), Formats.string(json, "token"))
        } catch (error: Exception) {
            throw IOException("无法读取 GitHub 凭据，请清除后重新配置", error)
        }
    }

    private fun secret(create: Boolean): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        if (!create) throw IOException("GitHub 凭据密钥不存在")
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }

    internal class Credentials(val repository: String, val token: String)
    data class Backup(val name: String, val timestamp: Long)

    internal class Client(private val credentials: Credentials) {
        private val parts = credentials.repository.split('/')
        private lateinit var branch: String

        init {
            if (parts.size != 2 || parts.any { it in setOf(".", "..") || !REPO_PART.matches(it) }) {
                throw IOException("请填写 所有者/仓库名")
            }
            if (!TOKEN.matches(credentials.token)) throw IOException("请输入 GitHub Fine-grained PAT")
        }

        fun verifyPrivate() {
            val repo = getJson(emptyList()) as? JSONObject ?: throw IOException("GitHub 仓库响应无效")
            if (!repo.optBoolean("private") || repo.optString("visibility", "private") != "private") {
                throw IOException("云备份只能写入 GitHub 私有仓库")
            }
            branch = repo.optString("default_branch").ifEmpty { throw IOException("无法确定仓库默认分支") }
        }

        fun apps(): List<String> = children(ROOT, true)
            .filter { !it.startsWith(AppPackage.BUILTIN_PREFIX) && runCatching { Formats.id(it) }.isSuccess }
            .sorted().toList()

        fun versions(id: String): List<Int> {
            val prefix = "$id-v"
            return children(directory(id, "packages"), false)
                .filter { it.startsWith(prefix) && it.endsWith(Formats.EXTENSION) }
                .mapNotNull { it.removePrefix(prefix).removeSuffix(Formats.EXTENSION).toIntOrNull() }
                .filter { it > 0 }.distinct().sortedDescending().toList()
        }

        fun list(id: String): List<Backup> = children(directory(id, "backups"), false)
            .mapNotNull(::backup).sortedByDescending(Backup::name).take(10).toList()

        private fun children(path: List<String>, directories: Boolean): Sequence<String> {
            val listing = getJson(listOf("contents") + path, allowMissing = true,
                limit = 8 * Formats.MIB) ?: return emptySequence()
            val entries = listing as? JSONArray ?: throw IOException("GitHub 备份目录格式无效")
            return if (entries.length() < 1000) names(entries, "type", if (directories) "dir" else "file", "name") else {
                var reference = branch
                for (part in path) {
                    val children = tree(reference)
                    val child = (0 until children.length()).asSequence().mapNotNull(children::optJSONObject)
                        .firstOrNull { it.optString("type") == "tree" && it.optString("path") == part }
                        ?: throw IOException("GitHub 备份目录已变化，请重试")
                    reference = child.optString("sha")
                    if (!SHA.matches(reference)) throw IOException("GitHub 目录标识无效")
                }
                names(tree(reference), "type", if (directories) "tree" else "blob", "path")
            }
        }

        fun downloadPackage(id: String, version: Int, output: OutputStream) {
            if (version <= 0) throw IOException("应用版本无效")
            val connection = connection(packagePath(id, version), "application/vnd.github.raw+json")
            try {
                checkStatus(connection.responseCode)
                connection.inputStream.use { Formats.copy(it, output, PACKAGE_LIMIT) }
            } finally { connection.disconnect() }
        }

        fun hasPackage(id: String, version: Int): Boolean = exists(packagePath(id, version))

        fun uploadPackage(id: String, version: Int, file: File) {
            if (file.length() > PACKAGE_LIMIT) throw IOException("应用包超过 GitHub 单文件上传限制")
            putNew(packagePath(id, version), "Dot package $id v$version", file.length(), true, file::inputStream)
        }

        fun uploadData(id: String, bytes: ByteArray) {
            if (bytes.size > DATA_LIMIT) throw IOException("用户数据超过云备份大小限制")
            val name = System.currentTimeMillis().toString().padStart(13, '0') + "-" + UUID.randomUUID() + ".json"
            putNew(backupPath(id, name), "Dot backup $id", bytes.size.toLong(), false, bytes::inputStream)
        }

        fun downloadData(id: String, name: String): ByteArray {
            val connection = connection(backupPath(id, name), "application/vnd.github.raw+json")
            try {
                checkStatus(connection.responseCode)
                return connection.inputStream.use { Formats.read(it, DATA_LIMIT) }
            } finally { connection.disconnect() }
        }

        private fun exists(path: List<String>): Boolean {
            val result = getJson(path, "application/vnd.github.object+json", true) ?: return false
            if ((result as? JSONObject)?.optString("type") != "file") throw IOException("云端同名路径不是应用包文件")
            return true
        }

        private fun packagePath(id: String, version: Int) =
            listOf("contents") + directory(id, "packages") + "$id-v$version.destiny"

        private fun backupPath(id: String, name: String): List<String> {
            if (backup(name) == null) throw IOException("备份文件名无效")
            return listOf("contents") + directory(id, "backups") + name
        }

        private fun directory(id: String, type: String) = ROOT + listOf(Formats.id(id), type)

        private fun names(entries: JSONArray, type: String, expected: String, field: String): Sequence<String> =
            (0 until entries.length()).asSequence().mapNotNull(entries::optJSONObject)
                .filter { it.optString(type) == expected }.map { it.optString(field) }

        private fun tree(reference: String): JSONArray {
            val value = getJson(listOf("git", "trees", reference), limit = 32 * Formats.MIB) as? JSONObject
                ?: throw IOException("GitHub 目录响应无效")
            if (value.optBoolean("truncated")) throw IOException("GitHub 备份目录过大，无法完整读取")
            return value.optJSONArray("tree") ?: throw IOException("GitHub 目录响应无效")
        }

        private fun putNew(path: List<String>, message: String, size: Long, allowExisting: Boolean, open: () -> InputStream) {
            val prefix = ("{\"message\":" + JSONObject.quote(message) + ",\"content\":\"").toByteArray()
            val suffix = "\"}".toByteArray()
            repeat(3) { attempt ->
                val connection = connection(path, "application/vnd.github+json")
                val status = try {
                    connection.requestMethod = "PUT"
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json")
                    connection.setFixedLengthStreamingMode(prefix.size + ((size + 2) / 3) * 4 + suffix.size)
                    connection.outputStream.use { output ->
                        output.write(prefix)
                        Base64OutputStream(output, Base64.NO_WRAP or Base64.NO_CLOSE).use { encoded ->
                            open().use { it.copyTo(encoded) }
                        }
                        output.write(suffix)
                    }
                    connection.responseCode
                } finally { connection.disconnect() }
                if (status in setOf(409, 422) && allowExisting && exists(path)) return
                if (status == 409 && attempt < 2) Thread.sleep((attempt + 1) * 300L)
                else {
                    checkStatus(status)
                    return
                }
            }
        }

        private fun getJson(path: List<String>, media: String = "application/vnd.github+json",
                            allowMissing: Boolean = false, limit: Int = 4 * Formats.MIB): Any? {
            val connection = connection(path, media)
            try {
                val status = connection.responseCode
                if (status == 404 && allowMissing) return null
                checkStatus(status)
                val raw = connection.inputStream.use { Formats.read(it, limit) }
                val json = JSONTokener(raw.toString(Charsets.UTF_8))
                val result = json.nextValue()
                if (json.nextClean() != '\u0000') throw IOException("GitHub API 响应格式无效")
                return result
            } finally { connection.disconnect() }
        }

        private fun connection(path: List<String>, media: String): HttpURLConnection {
            val builder = Uri.Builder().scheme("https").authority("api.github.com").appendPath("repos")
            (parts + path).forEach { builder.appendPath(it) }
            return (URL(builder.build().toString()).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15000
                readTimeout = 45000
                setRequestProperty("Authorization", "Bearer " + credentials.token)
                setRequestProperty("Accept", media)
                setRequestProperty("X-GitHub-Api-Version", "2026-03-10")
                setRequestProperty("User-Agent", "Dot-Console")
            }
        }

        private fun checkStatus(status: Int) {
            if (status in 200..299) return
            throw IOException(when (status) {
                401 -> "GitHub 令牌无效或已过期"
                403, 429 -> "GitHub 拒绝请求，请检查仓库权限或稍后重试"
                404 -> "找不到 GitHub 仓库或文件，请检查令牌授权"
                409 -> "GitHub 仓库有并发写入，请重试"
                413 -> "GitHub 拒绝超出大小限制的文件"
                422 -> "GitHub 无法提交文件，请检查默认分支的写入规则"
                else -> "GitHub API 返回 HTTP $status"
            })
        }
    }

    companion object {
        private const val IV_LENGTH = 12
        private const val KEY_ALIAS = "personal.dot.dashboard.github.backup"
        private const val PACKAGE_LIMIT = 100000000L
        private const val DATA_LIMIT = DataStore.APP_LIMIT + 4096
        private val ROOT = listOf("dot-console", "v1", "apps")
        private val REPO_PART = Regex("[a-zA-Z0-9_.-]{1,100}")
        private val TOKEN = Regex("github_pat_[A-Za-z0-9_]{1,2037}")
        private val SHA = Regex("[a-fA-F0-9]{40}")
        private val BACKUP_NAME = Regex("([0-9]{13})-[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}\\.json")

        private fun backup(name: String): Backup? =
            BACKUP_NAME.matchEntire(name)?.groupValues?.get(1)?.toLongOrNull()?.let { Backup(name, it) }
    }
}
