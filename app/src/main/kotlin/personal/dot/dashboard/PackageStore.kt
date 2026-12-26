package personal.dot.dashboard

import android.util.AtomicFile
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.Locale
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.CheckedOutputStream
import java.util.zip.ZipFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal class PackageStore(files: File) {
    private val packages = File(files, "packages")
    private val staging = File(files, "installing")
    private val transaction = File(files, "library-transaction")

    fun get(id: String): AppPackage? {
        val dir = File(packages, Formats.id(id))
        val pointer = AtomicFile(File(dir, "active"))
        if (!pointer.baseFile.isFile && !File(dir, "active.bak").isFile) return null
        val version = pointer.openRead().use { Formats.read(it, 12).toString(Charsets.UTF_8) }
        if (!version.matches(Regex("[1-9][0-9]{0,9}"))) throw IOException("应用安装记录损坏")
        val app = AppPackage.read(File(dir, version))
        if (app.id != id || version != app.version.toString()) throw IOException("应用清单与安装记录不一致")
        return app
    }

    fun list(): List<AppPackage> = packages.listFiles(File::isDirectory).orEmpty().mapNotNull { dir ->
        try {
            get(dir.name)
        }
        catch (_: IOException) {
            null
        }
    }.sortedWith(compareBy(AppPackage::name, AppPackage::id))

    fun prepare(input: InputStream): PendingInstall {
        val expiresBefore = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        staging.listFiles(File::isDirectory).orEmpty().filter { it.lastModified() < expiresBefore }
            .forEach { it.deleteRecursively() }
        val work = File(staging, UUID.randomUUID().toString())
        Formats.mkdir(work)
        try {
            val archive = File(work, "input.zip")
            archive.outputStream().use { Formats.copy(input, it, 128L * Formats.MIB) }
            val extracted = File(work, "site")
            Formats.mkdir(extracted)
            unzip(archive, extracted)
            archive.delete()
            if (!File(extracted, Formats.MANIFEST).isFile) throw IOException("ZIP 根目录缺少 " + Formats.MANIFEST)

            val candidate = AppPackage.read(extracted)
            return PendingInstall(candidate, get(candidate.id)?.version, work)
        }
        catch (e: Exception) {
            work.deleteRecursively()
            throw e
        }
    }

    fun install(pending: PendingInstall, data: DataStore): AppPackage = pending.use { prepared ->
        val candidate = prepared.app
        recover(data)
        val currentVersion = get(candidate.id)?.version
        if (currentVersion != prepared.installedVersion) throw IOException("已安装版本发生变化，请重新导入确认")
        requireSupportedVersion(candidate, currentVersion)
        replace(mapOf(candidate.id to candidate), data) {}
        candidate.copy(root = File(File(packages, candidate.id), candidate.version.toString()))
    }

    private fun requireSupportedVersion(candidate: AppPackage, installedVersion: Int?) {
        if (installedVersion != null && candidate.version < installedVersion) {
            throw IOException(candidate.name + "已安装版本 " + installedVersion + "，导入版本不得更低")
        }
    }

    fun copyForTab(app: AppPackage, destination: File): AppPackage {
        try {
            for (original in app.root.walkTopDown()) {
                val output = File(destination, original.relativeTo(app.root).path)
                if (original.isDirectory) Formats.mkdir(output)
                else {
                    try {
                        Files.createLink(output.toPath(), original.toPath())
                    }
                    catch (_: IOException) {
                        original.copyTo(output)
                    }
                    catch (_: UnsupportedOperationException) {
                        original.copyTo(output)
                    }
                }
            }
            return app.copy(root = destination)
        }
        catch (e: Exception) {
            destination.deleteRecursively()
            throw e
        }
    }

    fun writeZip(app: AppPackage, destination: OutputStream) {
        ZipOutputStream(destination).use { zip ->
            zip.setLevel(java.util.zip.Deflater.BEST_COMPRESSION)
            for (file in app.root.walkTopDown().drop(1)) {
                val path = file.relativeTo(app.root).invariantSeparatorsPath
                zip.putNextEntry(ZipEntry(if (file.isDirectory) path + "/" else path))
                if (file.isFile) file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    fun restore(prepared: List<PendingInstall>, data: DataStore, values: JSONObject) {
        recover(data)
        for (entry in prepared) requireSupportedVersion(entry.app, get(entry.app.id)?.version)
        replace(prepared.associate { it.app.id to it.app }, data) { data.restore(values) }
    }

    fun delete(id: String, data: DataStore) {
        recover(data)
        if (get(id) == null) throw IOException("应用未安装")
        replace(mapOf(id to null), data) { data.remove(id) }
    }

    private fun replace(replacements: Map<String, AppPackage?>, data: DataStore, saveData: () -> Unit) {
        recover(data)
        if (replacements.isEmpty()) {
            saveData()
            return
        }
        Formats.mkdir(packages)
        Formats.mkdir(transaction)
        val originals = File(transaction, "originals")
        Formats.mkdir(originals)
        val changes = JSONObject()
        for (id in replacements.keys) changes.put(id, File(packages, id).exists())
        try {
            Formats.atomicWrite(AtomicFile(File(transaction, "state")), data.checkpoint())
            Formats.atomicWrite(AtomicFile(File(transaction, "changes")), changes.toString().toByteArray())

            for ((id, app) in replacements) {
                val destination = File(packages, id)
                if (destination.exists() && !destination.renameTo(File(originals, id))) {
                    throw IOException("无法移动已安装应用")
                }
                if (app != null) {
                    Formats.mkdir(destination)
                    val version = app.version.toString()
                    if (!app.root.renameTo(File(destination, version))) throw IOException("无法恢复应用资源")
                    Formats.atomicWrite(AtomicFile(File(destination, "active")), version.toByteArray())
                }
            }
            saveData()
            Formats.atomicWrite(AtomicFile(File(transaction, "complete")), byteArrayOf(1))
        }
        catch (e: Exception) {
            try {
                recover(data)
            }
            catch (recovery: Exception) {
                e.addSuppressed(recovery)
                throw IOException("操作失败，未能自动恢复原有应用及数据", e)
            }
            throw e
        }
        clearTransaction()
    }

    fun recover(data: DataStore) {
        if (!transaction.exists()) return
        val changesFile = File(transaction, "changes")
        if (changesFile.isFile && !File(transaction, "complete").isFile) {
            val changes = changesFile.inputStream().use { Formats.json(Formats.read(it, Formats.MIB)) }
            val originals = File(transaction, "originals")
            for (key in changes.keys()) {
                val id = Formats.id(key)
                val previous = File(originals, id)
                if (changes.getBoolean(id) && !previous.exists()) continue
                val destination = File(packages, id)
                if (!destination.deleteRecursively() || (previous.exists() && !previous.renameTo(destination))) {
                    throw IOException("未能自动恢复原有应用文件")
                }
            }
            File(transaction, "state").inputStream().use(data::recover)
        }
        clearTransaction()
    }

    private fun clearTransaction() {
        Formats.mkdir(staging)
        val discarded = File(staging, "finished-" + UUID.randomUUID())
        if (!transaction.renameTo(discarded)) throw IOException("无法清理已结束的恢复操作")
        discarded.deleteRecursively()
    }

    class PendingInstall internal constructor(
        val app: AppPackage,
        val installedVersion: Int?,
        private val work: File
    ) : Closeable {
        override fun close() {
            work.deleteRecursively()
        }
    }

    private fun unzip(archive: File, root: File) {
        ZipFile(archive).use { zip ->
            if (zip.size() !in 1..10000) throw IOException("ZIP 条目数量无效")
            var remaining = 512L * Formats.MIB
            val names = HashSet<String>()
            val directories = HashMap<String, String>()
            for (entry in zip.entries()) {
                val name = Formats.path(if (entry.isDirectory) entry.name.dropLast(1) else entry.name)
                val normalized = name.lowercase(Locale.ROOT)
                if (normalized == "_dot" || normalized.startsWith("_dot/") || !names.add(normalized)) {
                    throw IOException("ZIP 中有重复或保留路径")
                }
                val parts = name.split('/')
                val directoryCount = if (entry.isDirectory) parts.size else parts.lastIndex
                for (count in 1..directoryCount) {
                    val dir = parts.take(count).joinToString("/")
                    val previous = directories.putIfAbsent(dir.lowercase(Locale.ROOT), dir)
                    if (previous != null && previous != dir) throw IOException("ZIP 目录大小写不一致")
                }

                val output = File(root, name)
                if (entry.isDirectory) {
                    if (entry.size != 0L) throw IOException("ZIP 目录条目含有数据")
                    Formats.mkdir(output)
                    continue
                }
                Formats.mkdir(requireNotNull(output.parentFile))
                val limit = if (name == Formats.MANIFEST) 16L * 1024 else 128L * Formats.MIB
                if (entry.size < 0 || entry.size > minOf(remaining, limit)) throw IOException("ZIP 解压体积超过限制")
                if (output.exists()) throw IOException("ZIP 文件与目录路径冲突")
                val crc = CRC32()
                zip.getInputStream(entry).use { source ->
                    CheckedOutputStream(output.outputStream(), crc).use { target ->
                        val copied = Formats.copy(source, target, entry.size)
                        if (copied != entry.size || crc.value != entry.crc) throw IOException("ZIP 文件校验失败")
                        remaining -= copied
                    }
                }
            }
        }
    }
}
