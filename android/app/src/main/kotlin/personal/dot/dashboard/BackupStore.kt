package personal.dot.dashboard

import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipException
import java.util.zip.ZipOutputStream

internal class BackupStore(private val packages: PackageStore, private val data: DataStore, private val cache: File) {
    fun write(output: OutputStream, id: String?, includeData: Boolean) {
        val apps = if (id == null) packages.list() else listOf(packages.get(id) ?: throw IOException("应用未安装"))
        if (id != null && apps.single().builtIn) throw IOException("内置应用随控制台提供。")
        if (id != null && !includeData) {
            packages.writeZip(apps.single(), output)
            return
        }

        ZipOutputStream(output).use { zip ->
            val manifest = JSONObject().put("format", "dot-dashboard-backup").put("version", 1)
            zip.putNextEntry(ZipEntry(MANIFEST))
            zip.write(manifest.toString().toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(DATA))
            data.export(zip, id, apps.map(AppPackage::id))
            zip.closeEntry()
            val temporary = File.createTempFile("dot-export-", ".zip", cache)
            try {
                for (app in apps.filterNot(AppPackage::builtIn)) {
                    temporary.outputStream().use { packages.writeZip(app, it) }
                    val entry = ZipEntry("apps/" + app.id + ".zip")
                    entry.method = ZipEntry.STORED
                    val crc = java.util.zip.CRC32()
                    temporary.inputStream().use { input ->
                        val buffer = ByteArray(32768)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            crc.update(buffer, 0, count)
                        }
                    }
                    entry.size = temporary.length()
                    entry.crc = crc.value
                    zip.putNextEntry(entry)
                    temporary.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            finally {
                temporary.delete()
            }
        }
    }

    fun inspect(input: InputStream, allowLegacyData: Boolean): Import {
        val source = input.buffered()
        source.mark(4)
        val first = source.read()
        val second = source.read()
        val third = source.read()
        val fourth = source.read()
        source.reset()
        val legacy = allowLegacyData && first == '{'.code
        val zip = first == 'P'.code && second == 'K'.code &&
            (third == 3 && fourth == 4 || third == 5 && fourth == 6)
        if (!legacy && !zip) {
            throw IOException("文件不是有效的 Dot 网页应用包或备份。")
        }
        if (legacy) return Restore(emptyList(), data.readBackup(source))
        val temporary = File.createTempFile("dot-import-", ".zip", cache)
        try {
            temporary.outputStream().use { Formats.copy(source, it, 8L * 1024 * Formats.MIB) }
            ZipFile(temporary).use { zip ->
                if (zip.getEntry(MANIFEST) != null && zip.getEntry(Formats.MANIFEST) == null) {
                    return inspectBackup(zip)
                }
            }
            return Install(packages.prepare(temporary))
        }
        catch (e: ZipException) {
            throw IOException("文件不是有效的 Dot 网页应用包或备份。", e)
        }
        finally {
            temporary.delete()
        }
    }

    private fun inspectBackup(zip: ZipFile): Restore {
        val entries = zip.entries().asSequence().toList()
        if (entries.size > 10002 || entries.distinctBy { it.name }.size != entries.size) {
            throw IOException("备份文件包含重复或超量条目")
        }
        val manifest = zip.getInputStream(requireNotNull(zip.getEntry(MANIFEST))).use { Formats.json(Formats.read(it, 4096)) }
        if (manifest.opt("format") != "dot-dashboard-backup" || Formats.integer(manifest, "version") != 1) {
            throw IOException("ZIP 备份格式或版本无效")
        }
        val payload = zip.getEntry(DATA) ?: throw IOException("备份缺少用户数据清单")
        val values = zip.getInputStream(payload).use(data::readBackup)
        val prepared = ArrayList<PackageStore.PendingInstall>()
        var expanded = 0L
        try {
            for (entry in entries) {
                if (entry.name == MANIFEST || entry.name == DATA) continue
                if (!entry.name.startsWith("apps/") || !entry.name.endsWith(".zip")) throw IOException("备份中有无效条目")
                val id = Formats.id(entry.name.removePrefix("apps/").removeSuffix(".zip"))
                expanded += entry.size
                if (entry.size !in 1..128L * Formats.MIB || expanded > 8L * 1024 * Formats.MIB) {
                    throw IOException("备份超过大小限制")
                }
                val app = zip.getInputStream(entry).use(packages::prepare)
                prepared.add(app)
                if (app.app.id != id) throw IOException("备份内的应用 ID 不一致")
            }
            return Restore(prepared, values)
        }
        catch (e: Exception) {
            prepared.forEach { it.close() }
            throw e
        }
    }

    sealed interface Import : Closeable {
        fun requireSingleApp(expected: String?) {
            val ids = when (this) {
                is Install -> listOf(pending.app.id)
                is Restore -> apps.map { it.app.id }
            }
            val id = ids.singleOrNull() ?: throw IOException("请选择单个应用的 .destiny 包。")
            if (expected != null && expected != id) throw IOException("此 .destiny 包属于其他应用。")
            if (this is Restore && values.keys().asSequence().any { it != id }) {
                throw IOException("备份中包含其他应用的数据。")
            }
        }
    }
    class Install(val pending: PackageStore.PendingInstall) : Import {
        override fun close() = pending.close()
    }
    class Restore(val apps: List<PackageStore.PendingInstall>, val values: JSONObject) : Import {
        override fun close() = apps.forEach { it.close() }
    }

    private companion object {
        const val MANIFEST = "dot-backup.json"
        const val DATA = "data.json"
    }
}
