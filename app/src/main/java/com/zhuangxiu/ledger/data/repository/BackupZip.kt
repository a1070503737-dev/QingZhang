package com.zhuangxiu.ledger.data.repository

import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 备份压缩包的打包 / 解包（不依赖 Android，便于单元测试）。
 *
 * 压缩包结构：
 * ```
 * database/renovation.db   数据库文件
 * receipts/xxx.jpg         凭证图片
 * ```
 */
object BackupZip {
    const val DB_ENTRY = "database/renovation.db"
    const val RECEIPTS_DIR = "receipts"

    internal const val MAX_ENTRIES = 10_000
    internal const val MAX_DB_ENTRY_BYTES = 256L * 1024 * 1024
    internal const val MAX_SINGLE_ENTRY_BYTES = 64L * 1024 * 1024
    internal const val MAX_TOTAL_UNCOMPRESSED_BYTES = 512L * 1024 * 1024
    internal const val MAX_COMPRESSION_RATIO = 100L
    internal const val RATIO_CHECK_THRESHOLD_BYTES = 1L * 1024 * 1024

    /** SQLite 数据库文件固定的文件头 */
    private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    /** 把数据库文件和图片目录打包写入 [output] */
    fun zip(dbFile: File, receiptsDir: File, output: OutputStream) {
        ZipOutputStream(output.buffered()).use { zip ->
            zip.putNextEntry(ZipEntry(DB_ENTRY))
            dbFile.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
            receiptsDir.listFiles()
                ?.filter { it.isFile && ImageStore.isValidFileName(it.name) }
                ?.sortedBy { it.name }
                ?.forEach { image ->
                    zip.putNextEntry(ZipEntry("$RECEIPTS_DIR/${image.name}"))
                    image.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
        }
    }

    /**
     * 把压缩包解压到 [destDir]。
     * 仅允许解压主数据库文件及凭证图片，拒绝 sidecar（-wal/-journal/-shm）及任意其他条目，
     * 同时防止路径穿越（Zip Slip）、重复条目，并限制条目数量、解压体积及压缩比（防 Zip-Bomb）。
     */
    fun unzip(input: InputStream, destDir: File) = unzip(
        input = input,
        destDir = destDir,
        maxEntries = MAX_ENTRIES,
        maxDbEntryBytes = MAX_DB_ENTRY_BYTES,
        maxSingleEntryBytes = MAX_SINGLE_ENTRY_BYTES,
        maxTotalBytes = MAX_TOTAL_UNCOMPRESSED_BYTES,
        maxCompressionRatio = MAX_COMPRESSION_RATIO,
        ratioCheckThresholdBytes = RATIO_CHECK_THRESHOLD_BYTES,
    )

    internal fun unzip(
        input: InputStream,
        destDir: File,
        maxEntries: Int = MAX_ENTRIES,
        maxDbEntryBytes: Long = MAX_DB_ENTRY_BYTES,
        maxSingleEntryBytes: Long = MAX_SINGLE_ENTRY_BYTES,
        maxTotalBytes: Long = MAX_TOTAL_UNCOMPRESSED_BYTES,
        maxCompressionRatio: Long = MAX_COMPRESSION_RATIO,
        ratioCheckThresholdBytes: Long = RATIO_CHECK_THRESHOLD_BYTES,
    ) {
        destDir.mkdirs()
        val root = destDir.canonicalFile
        val rootPrefix = root.path + File.separator
        val seenPaths = HashSet<String>()
        var entryCount = 0
        var totalBytes = 0L
        val buffer = ByteArray(64 * 1024)
        val counting = CountingInputStream(input.buffered())

        ZipInputStream(counting).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entryCount++
                if (entryCount > maxEntries) {
                    throw IOException("备份文件包含过多条目，已拒绝解压")
                }
                val entryName = entry.name
                if (entryName.isBlank() || entryName.contains('\\') || entryName.contains('\u0000') || entryName.startsWith("/")) {
                    throw IOException("备份文件包含非法路径：$entryName")
                }
                if (entryName.split('/').any { it == ".." }) {
                    throw IOException("备份文件包含非法路径：$entryName")
                }
                if (!isAllowedEntry(entryName, entry.isDirectory)) {
                    throw IOException("备份文件包含不受支持的条目：$entryName")
                }
                val target = File(root, entryName).canonicalFile
                if (!target.path.startsWith(rootPrefix)) {
                    throw IOException("备份文件包含非法路径：$entryName")
                }
                if (!entry.isDirectory && !seenPaths.add(target.path)) {
                    throw IOException("备份文件包含重复条目：$entryName")
                }
                if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    val entryLimit = if (entryName == DB_ENTRY) maxDbEntryBytes else maxSingleEntryBytes
                    if (entry.size > entryLimit) {
                        throw IOException("备份文件条目过大，已拒绝解压")
                    }
                    target.parentFile?.mkdirs()
                    val compressedStart = counting.bytesRead
                    var entryBytes = 0L
                    try {
                        target.outputStream().use { out ->
                            while (true) {
                                val read = zip.read(buffer)
                                if (read == -1) break
                                entryBytes += read
                                totalBytes += read
                                if (entryBytes > entryLimit || totalBytes > maxTotalBytes) {
                                    throw IOException("备份文件解压后体积超过安全上限，已拒绝解压")
                                }
                                if (entryBytes >= ratioCheckThresholdBytes) {
                                    val streamCompressed = counting.bytesRead - compressedStart
                                    val observedCompressed = maxOf(
                                        if (entry.compressedSize > 0) entry.compressedSize else 0L,
                                        streamCompressed,
                                        PUSHBACK_MARGIN_BYTES,
                                    )
                                    if (entryBytes / observedCompressed > maxCompressionRatio) {
                                        throw IOException("备份文件压缩率异常，已拒绝解压")
                                    }
                                }
                                out.write(buffer, 0, read)
                            }
                        }
                    } catch (error: IOException) {
                        target.delete()
                        throw error
                    }
                    val compressed = entry.compressedSize
                    if (compressed > 0 && entryBytes >= ratioCheckThresholdBytes && entryBytes / compressed > maxCompressionRatio) {
                        target.delete()
                        throw IOException("备份文件压缩率异常，已拒绝解压")
                    }
                }
                zip.closeEntry()
            }
        }
    }

    /** 检查解压出来的内容是不是一份有效的备份（包含合法的 SQLite 数据库） */
    fun isValidBackup(extractedDir: File): Boolean {
        val db = File(extractedDir, DB_ENTRY)
        if (!db.isFile || db.length() < SQLITE_HEADER.size) return false
        val header = ByteArray(SQLITE_HEADER.size)
        db.inputStream().use { if (it.read(header) != header.size) return false }
        return header.contentEquals(SQLITE_HEADER)
    }

    private fun isAllowedEntry(entryName: String, isDirectory: Boolean): Boolean {
        if (isDirectory) {
            return entryName == "database" ||
                entryName == "database/" ||
                entryName == RECEIPTS_DIR ||
                entryName == "$RECEIPTS_DIR/"
        }
        if (entryName == DB_ENTRY) return true
        if (entryName.startsWith("$RECEIPTS_DIR/")) {
            val fileName = entryName.removePrefix("$RECEIPTS_DIR/")
            return ImageStore.isValidFileName(fileName)
        }
        return false
    }

    private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val value = super.read()
            if (value != -1) bytesRead++
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val count = super.read(b, off, len)
            if (count > 0) bytesRead += count
            return count
        }

        override fun skip(n: Long): Long {
            val skipped = super.skip(n)
            if (skipped > 0) bytesRead += skipped
            return skipped
        }
    }

    private const val PUSHBACK_MARGIN_BYTES = 512L
}
