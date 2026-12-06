package com.zhuangxiu.ledger

import com.zhuangxiu.ledger.data.repository.BackupZip
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 备份压缩包的打包与解包 */
class BackupZipTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val sqliteHeader = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    /** 打包后解包 数据库和图片内容完全一致 */
    @Test
    fun zipThenUnzip_restoresDatabaseAndImages() {
        val dbBytes = sqliteHeader + ByteArray(2048) { (it % 251).toByte() }
        val dbFile = temp.newFile("renovation.db").apply { writeBytes(dbBytes) }
        val receipts = temp.newFolder("receipts")
        File(receipts, "a.jpg").writeBytes(byteArrayOf(1, 2, 3))
        File(receipts, "b.png").writeBytes(ByteArray(5000) { 7 })

        val zipped = ByteArrayOutputStream()
        BackupZip.zip(dbFile, receipts, zipped)
        val out = temp.newFolder("out")
        BackupZip.unzip(ByteArrayInputStream(zipped.toByteArray()), out)

        assertTrue(BackupZip.isValidBackup(out))
        assertArrayEquals(dbBytes, File(out, BackupZip.DB_ENTRY).readBytes())
        assertArrayEquals(byteArrayOf(1, 2, 3), File(out, "receipts/a.jpg").readBytes())
        assertEquals(5000L, File(out, "receipts/b.png").length())
    }

    /** 没有图片时也能正常备份 */
    @Test
    fun backupWorksWithoutImages() {
        val dbFile = temp.newFile("renovation.db").apply { writeBytes(sqliteHeader) }
        val zipped = ByteArrayOutputStream()
        BackupZip.zip(dbFile, File(temp.root, "not-exist"), zipped)
        val out = temp.newFolder("out")
        BackupZip.unzip(ByteArrayInputStream(zipped.toByteArray()), out)
        assertTrue(BackupZip.isValidBackup(out))
    }

    /** 不是备份的压缩包校验不通过 */
    @Test
    fun nonBackupZipFailsValidation() {
        val zipped = ByteArrayOutputStream()
        ZipOutputStream(zipped).use { zip ->
            // 路径对了但内容不是 SQLite 数据库
            zip.putNextEntry(ZipEntry(BackupZip.DB_ENTRY))
            zip.write("this is not a database".toByteArray())
            zip.closeEntry()
        }
        val out = temp.newFolder("out")
        BackupZip.unzip(ByteArrayInputStream(zipped.toByteArray()), out)
        assertFalse(BackupZip.isValidBackup(out))
    }

    /** 拒绝包含越界路径的恶意压缩包 */
    @Test
    fun rejectsZipSlipEntries() {
        val zipped = ByteArrayOutputStream()
        ZipOutputStream(zipped).use { zip ->
            zip.putNextEntry(ZipEntry("../evil.txt"))
            zip.write("x".toByteArray())
            zip.closeEntry()
        }
        val out = temp.newFolder("out")
        assertThrows(IOException::class.java) {
            BackupZip.unzip(ByteArrayInputStream(zipped.toByteArray()), out)
        }
        assertFalse(File(temp.root, "evil.txt").exists())
    }

    /** 拒绝条目数量超限的 Zip-Bomb */
    @Test
    fun rejectsTooManyZipEntries() {
        val zipped = ByteArrayOutputStream()
        ZipOutputStream(zipped).use { zip ->
            repeat(6) { index ->
                zip.putNextEntry(ZipEntry("receipts/img_$index.jpg"))
                zip.write(byteArrayOf(1, 2, 3))
                zip.closeEntry()
            }
        }
        val out = temp.newFolder("out-many")
        assertThrows(IOException::class.java) {
            BackupZip.unzip(ByteArrayInputStream(zipped.toByteArray()), out, maxEntries = 5)
        }
    }

    /** 拒绝单条目或总解压体积超限的 Zip-Bomb，并清理不完整输出文件 */
    @Test
    fun rejectsOversizedUncompressedPayload() {
        val zipped = ByteArrayOutputStream()
        ZipOutputStream(zipped).use { zip ->
            zip.putNextEntry(ZipEntry("receipts/huge.jpg"))
            zip.write(ByteArray(4096) { 0 })
            zip.closeEntry()
        }
        val out = temp.newFolder("out-huge")
        assertThrows(IOException::class.java) {
            BackupZip.unzip(ByteArrayInputStream(zipped.toByteArray()), out, maxSingleEntryBytes = 1024L)
        }
        assertFalse(File(out, "receipts/huge.jpg").exists())
    }

    /** 拒绝高压缩比全零 Zip-Bomb */
    @Test
    fun rejectsAbnormalCompressionRatio() {
        val zipped = ByteArrayOutputStream()
        ZipOutputStream(zipped).use { zip ->
            zip.putNextEntry(ZipEntry("receipts/zeros.jpg"))
            zip.write(ByteArray(256 * 1024) { 0 })
            zip.closeEntry()
        }
        val out = temp.newFolder("out-ratio")
        assertThrows(IOException::class.java) {
            BackupZip.unzip(
                ByteArrayInputStream(zipped.toByteArray()),
                out,
                maxCompressionRatio = 50L,
                ratioCheckThresholdBytes = 64 * 1024L,
            )
        }
        assertFalse(File(out, "receipts/zeros.jpg").exists())
    }

    /** 拒绝重复条目或反斜杠路径 */
    @Test
    fun rejectsDuplicateEntriesAndBackslashPaths() {
        val dupZip = ByteArrayOutputStream()
        ZipOutputStream(dupZip).use { zip ->
            zip.putNextEntry(ZipEntry("receipts/a.jpg"))
            zip.write(byteArrayOf(1))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("receipts/./a.jpg"))
            zip.write(byteArrayOf(2))
            zip.closeEntry()
        }
        assertThrows(IOException::class.java) {
            BackupZip.unzip(ByteArrayInputStream(dupZip.toByteArray()), temp.newFolder("out-dup"))
        }

        val backslashZip = ByteArrayOutputStream()
        ZipOutputStream(backslashZip).use { zip ->
            zip.putNextEntry(ZipEntry("receipts\\..\\evil.jpg"))
            zip.write(byteArrayOf(1))
            zip.closeEntry()
        }
        assertThrows(IOException::class.java) {
            BackupZip.unzip(ByteArrayInputStream(backslashZip.toByteArray()), temp.newFolder("out-bs"))
        }
    }

    /** 拒绝 WAL/SHM 及非白名单文件条目 */
    @Test
    fun rejectsWalSidecarsAndUnexpectedEntries() {
        val walZip = ByteArrayOutputStream()
        ZipOutputStream(walZip).use { zip ->
            zip.putNextEntry(ZipEntry(BackupZip.DB_ENTRY))
            zip.write(sqliteHeader)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("database/renovation.db-wal"))
            zip.write(byteArrayOf(1, 2, 3))
            zip.closeEntry()
        }
        val walOut = temp.newFolder("out-wal")
        assertThrows(IOException::class.java) {
            BackupZip.unzip(ByteArrayInputStream(walZip.toByteArray()), walOut)
        }
        assertFalse(File(walOut, "database/renovation.db-wal").exists())

        val extraZip = ByteArrayOutputStream()
        ZipOutputStream(extraZip).use { zip ->
            zip.putNextEntry(ZipEntry(BackupZip.DB_ENTRY))
            zip.write(sqliteHeader)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("extra/unexpected.txt"))
            zip.write("bad".toByteArray())
            zip.closeEntry()
        }
        val extraOut = temp.newFolder("out-extra")
        assertThrows(IOException::class.java) {
            BackupZip.unzip(ByteArrayInputStream(extraZip.toByteArray()), extraOut)
        }
        assertFalse(File(extraOut, "extra/unexpected.txt").exists())
    }
}
