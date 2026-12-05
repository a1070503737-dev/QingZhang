package com.zhuangxiu.ledger.data.repository

import android.content.ContentResolver
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID

/**
 * 凭证图片的文件存储。所有图片都放在 App 私有目录 [dir] 下，
 * 数据库里只保存文件名。
 */
class ImageStore(val dir: File) {

    init {
        dir.mkdirs()
    }

    /** 生成一个新的空文件（拍照时作为输出文件） */
    fun newFile(extension: String = "jpg"): File {
        dir.mkdirs()
        val ext = sanitizeExtension(extension)
        return resolveSafe("IMG_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.$ext")
    }

    /** 按文件名定位凭证图片；拒绝任何目录穿越或非法文件名。 */
    fun file(fileName: String): File = resolveSafe(fileName)

    /** 把输入流里的图片以原子写入保存到私有目录，返回文件名 */
    fun importFrom(input: InputStream, extension: String = "jpg"): String {
        dir.mkdirs()
        val ext = sanitizeExtension(extension)
        val target = newFile(ext)
        val temp = File.createTempFile(".tmp_img_", ".$ext", dir)
        try {
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            FileOutputStream(temp).use { output ->
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    total += read
                    if (total > MAX_IMAGE_BYTES) {
                        throw IOException("凭证图片超过大小限制")
                    }
                    output.write(buffer, 0, read)
                }
                output.flush()
                output.fd.sync()
            }
            moveAtomically(temp, target)
            return target.name
        } catch (error: Exception) {
            temp.delete()
            target.delete()
            throw error
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /** 从相册选图后，把图片复制进私有目录；失败返回 null */
    fun importFromUri(resolver: ContentResolver, uri: Uri): String? = try {
        val extension = when (resolver.getType(uri)) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/heic" -> "heic"
            "image/heif" -> "heif"
            else -> "jpg"
        }
        resolver.openInputStream(uri)?.use { importFrom(it, extension) }
    } catch (_: Exception) {
        null
    }

    fun delete(fileName: String) {
        if (!isValidFileName(fileName)) return
        runCatching { resolveSafe(fileName).delete() }
    }

    /** 清空全部图片（恢复备份前使用） */
    fun clearAll() {
        dir.listFiles()?.forEach { it.delete() }
    }

    private fun resolveSafe(fileName: String): File {
        require(isValidFileName(fileName)) { "非法的凭证文件名" }
        val root = dir.canonicalFile
        val resolved = File(root, fileName).canonicalFile
        require(resolved.parentFile == root) { "非法的凭证文件路径" }
        return resolved
    }

    private fun moveAtomically(source: File, target: File) {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        private const val MAX_IMAGE_BYTES = 50L * 1024 * 1024
        private val ALLOWED_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif")

        internal fun isValidFileName(fileName: String): Boolean =
            fileName.isNotBlank() &&
                !fileName.startsWith(".") &&
                !fileName.contains('/') &&
                !fileName.contains('\\') &&
                !fileName.contains('\u0000')

        private fun sanitizeExtension(extension: String): String {
            val clean = extension.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }
            return clean.takeIf { it in ALLOWED_EXTENSIONS } ?: "jpg"
        }
    }
}
