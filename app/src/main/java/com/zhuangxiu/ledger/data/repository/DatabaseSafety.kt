package com.zhuangxiu.ledger.data.repository

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.zhuangxiu.ledger.data.db.AppDatabase
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** 仅在建立 Room 单例前或关闭数据库后调用；单进程应用的恢复日志。 */
object DatabaseSafety {
    private val lock = Any()
    private val SIDECAR_SUFFIXES = listOf("-wal", "-shm", "-journal")

    private fun root(context: Context) = File(context.filesDir, "database_safety")
    fun rollbackDir(context: Context) = File(root(context), "pending_restore")

    /**
     * 包装 Room 的 [SupportSQLiteOpenHelper.Factory]，把启动恢复检查延迟到首次实际打开数据库时
     * 在 Room 后台线程执行，既保证先于 SQLite 打开前完成恢复，又避免阻塞应用主线程。
     */
    fun wrapFactory(
        context: Context,
        delegate: SupportSQLiteOpenHelper.Factory,
    ): SupportSQLiteOpenHelper.Factory = SupportSQLiteOpenHelper.Factory { config ->
        val appContext = context.applicationContext
        val inner = delegate.create(config)
        object : SupportSQLiteOpenHelper by inner {
            @Volatile
            private var prepared = false

            private fun ensurePrepared() {
                if (!prepared) {
                    synchronized(this) {
                        if (!prepared) {
                            prepare(appContext)
                            prepared = true
                        }
                    }
                }
            }

            override val writableDatabase: SupportSQLiteDatabase
                get() {
                    ensurePrepared()
                    return inner.writableDatabase
                }

            override val readableDatabase: SupportSQLiteDatabase
                get() {
                    ensurePrepared()
                    return inner.readableDatabase
                }
        }
    }

    fun prepare(context: Context) = synchronized(lock) {
        recoverInterruptedRestore(context)
        val db = context.getDatabasePath(AppDatabase.DB_NAME)
        if (!db.exists()) return@synchronized
        val version = SQLiteDatabase.openDatabase(db.path, null, SQLiteDatabase.OPEN_READONLY).use { it.version }
        if (version in 1..2) {
            val dest = File(root(context), "before-upgrade-v$version")
            if (!File(dest, "complete").exists()) {
                val staging = File(root(context), "before-upgrade-v$version.staging")
                staging.deleteRecursively()
                staging.mkdirs()
                try {
                    // 在任何 Room / Worker 连接创建之前保存主库与 WAL；不修改源库。
                    copySynced(db, File(staging, AppDatabase.DB_NAME))
                    File(db.path + "-wal").takeIf { it.exists() }?.let {
                        copySynced(it, File(staging, AppDatabase.DB_NAME + "-wal"))
                    }
                    syncWrite(File(staging, "complete"), version.toString())
                    dest.deleteRecursively()
                    movePath(staging, dest)
                } finally {
                    staging.deleteRecursively()
                }
            }
        }
    }

    fun armRestore(context: Context, snapshot: File) = synchronized(lock) {
        val dir = rollbackDir(context)
        val staging = File(root(context), "pending_restore.staging")
        staging.deleteRecursively()
        staging.mkdirs()
        try {
            val sourceDb = File(snapshot, BackupZip.DB_ENTRY)
            require(sourceDb.isFile) { "回滚快照缺少数据库" }
            copySynced(sourceDb, File(staging, BackupZip.DB_ENTRY))
            val stagedReceipts = File(staging, BackupZip.RECEIPTS_DIR).apply { mkdirs() }
            copySafeReceipts(File(snapshot, BackupZip.RECEIPTS_DIR), stagedReceipts)
            syncWrite(File(staging, "pending"), "rollback on next startup")
            val old = File(root(context), "pending_restore.previous")
            old.deleteRecursively()
            if (dir.exists()) movePath(dir, old)
            try {
                movePath(staging, dir)
            } catch (error: Exception) {
                if (old.exists() && !dir.exists()) runCatching { movePath(old, dir) }
                throw error
            }
            old.deleteRecursively()
        } finally {
            staging.deleteRecursively()
        }
    }

    fun commitRestore(context: Context) = synchronized(lock) {
        val dir = rollbackDir(context)
        val marker = File(dir, "pending")
        if (marker.exists() && !marker.delete()) throw IOException("无法完成恢复日志，请重启应用")
        dir.deleteRecursively()
    }

    fun recoverInterruptedRestore(context: Context) = synchronized(lock) {
        recoverOrphanedSwap(context)
        val dir = rollbackDir(context)
        if (!File(dir, "pending").exists()) {
            cleanupTempArtifacts(context)
            return@synchronized
        }
        replace(context, dir)
        commitRestore(context)
    }

    /**
     * 先在同文件系统临时目录完整暂存数据库和凭证目录，再按两阶段原子替换；
     * 任一步骤失败时完整回滚数据库、日志伴随文件及凭证目录。
     */
    fun replace(context: Context, snapshot: File) = synchronized(lock) {
        val dest = context.getDatabasePath(AppDatabase.DB_NAME)
        dest.parentFile?.mkdirs()
        val source = File(snapshot, BackupZip.DB_ENTRY)
        require(source.isFile) { "恢复副本缺少数据库" }

        val stagedDb = File(dest.path + ".replacement")
        val oldDb = File(dest.path + ".previous")
        val images = File(context.filesDir, "receipts")
        val stagedReceipts = File(context.filesDir, "receipts.replacement")
        val oldReceipts = File(context.filesDir, "receipts.previous")

        stagedDb.delete()
        oldDb.delete()
        stagedReceipts.deleteRecursively()
        oldReceipts.deleteRecursively()
        for (suffix in SIDECAR_SUFFIXES) {
            File(dest.path + suffix + ".previous").delete()
        }

        val movedSidecars = ArrayList<Pair<File, File>>()
        var dbSwapped = false
        var oldDbMoved = false
        var receiptsMoved = false
        var receiptsSwapped = false

        try {
            // 第一阶段：先完整准备并刷盘所有目标文件，不改动现有数据。
            copySynced(source, stagedDb)
            stagedReceipts.mkdirs()
            copySafeReceipts(File(snapshot, BackupZip.RECEIPTS_DIR), stagedReceipts)

            // 第二阶段：备份现有文件再原子切换，任何失败都完整回滚。
            for (suffix in SIDECAR_SUFFIXES) {
                val sidecar = File(dest.path + suffix)
                if (sidecar.exists()) {
                    val backup = File(dest.path + suffix + ".previous")
                    movePath(sidecar, backup)
                    movedSidecars += sidecar to backup
                }
            }
            if (dest.exists()) {
                movePath(dest, oldDb)
                oldDbMoved = true
            }
            movePath(stagedDb, dest)
            dbSwapped = true

            if (images.exists()) {
                movePath(images, oldReceipts)
                receiptsMoved = true
            }
            movePath(stagedReceipts, images)
            receiptsSwapped = true
        } catch (error: Exception) {
            rollbackSwap(
                dest = dest,
                oldDb = oldDb,
                dbSwapped = dbSwapped,
                oldDbMoved = oldDbMoved,
                movedSidecars = movedSidecars,
                images = images,
                oldReceipts = oldReceipts,
                receiptsMoved = receiptsMoved,
                receiptsSwapped = receiptsSwapped,
            )
            stagedDb.delete()
            stagedReceipts.deleteRecursively()
            if (error is IOException) throw error
            throw IOException("替换账本数据失败，已恢复原数据", error)
        }

        // 第三阶段：全部切换成功后再清理旧备份。
        oldDb.delete()
        movedSidecars.forEach { (_, backup) -> backup.delete() }
        oldReceipts.deleteRecursively()
    }

    private fun rollbackSwap(
        dest: File,
        oldDb: File,
        dbSwapped: Boolean,
        oldDbMoved: Boolean,
        movedSidecars: List<Pair<File, File>>,
        images: File,
        oldReceipts: File,
        receiptsMoved: Boolean,
        receiptsSwapped: Boolean,
    ) {
        if (receiptsSwapped) {
            runCatching { images.deleteRecursively() }
        }
        if (receiptsMoved && oldReceipts.exists() && !images.exists()) {
            runCatching { movePath(oldReceipts, images) }
        }
        if (dbSwapped) {
            runCatching { dest.delete() }
        }
        if (oldDbMoved && oldDb.exists() && !dest.exists()) {
            runCatching { movePath(oldDb, dest) }
        }
        for ((original, backup) in movedSidecars) {
            if (backup.exists() && !original.exists()) {
                runCatching { movePath(backup, original) }
            }
        }
    }

    private fun recoverOrphanedSwap(context: Context) {
        val dest = context.getDatabasePath(AppDatabase.DB_NAME)
        val oldDb = File(dest.path + ".previous")
        if (!dest.exists() && oldDb.exists()) {
            runCatching { movePath(oldDb, dest) }
            for (suffix in SIDECAR_SUFFIXES) {
                val backup = File(dest.path + suffix + ".previous")
                val original = File(dest.path + suffix)
                if (backup.exists() && !original.exists()) {
                    runCatching { movePath(backup, original) }
                }
            }
        }
        val images = File(context.filesDir, "receipts")
        val oldReceipts = File(context.filesDir, "receipts.previous")
        if (!images.exists() && oldReceipts.exists()) {
            runCatching { movePath(oldReceipts, images) }
        }
    }

    private fun cleanupTempArtifacts(context: Context) {
        val dest = context.getDatabasePath(AppDatabase.DB_NAME)
        File(dest.path + ".replacement").delete()
        File(dest.path + ".previous").delete()
        for (suffix in SIDECAR_SUFFIXES) {
            File(dest.path + suffix + ".previous").delete()
        }
        File(context.filesDir, "receipts.replacement").deleteRecursively()
        File(context.filesDir, "receipts.previous").deleteRecursively()
        File(root(context), "pending_restore.staging").deleteRecursively()
        File(root(context), "pending_restore.previous").deleteRecursively()
    }

    private fun copySafeReceipts(sourceDir: File, destDir: File) {
        if (!sourceDir.isDirectory) return
        sourceDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            if (!ImageStore.isValidFileName(file.name)) {
                throw IOException("恢复副本包含非法的凭证文件名：${file.name}")
            }
            copySynced(file, File(destDir, file.name))
        }
    }

    private fun copySynced(source: File, target: File) {
        target.parentFile?.mkdirs()
        source.inputStream().use { input ->
            FileOutputStream(target).use { output ->
                input.copyTo(output)
                output.flush()
                output.fd.sync()
            }
        }
    }

    private fun movePath(source: File, target: File) {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun syncWrite(file: File, text: String) {
        file.parentFile?.mkdirs()
        FileOutputStream(file).use {
            it.write(text.toByteArray())
            it.flush()
            it.fd.sync()
        }
    }
}

class RestoreRestartRequired(cause: Throwable) : IOException("恢复未完成，原数据已保留。请关闭并重新打开应用后再试。", cause)
