package com.zhuangxiu.ledger.update

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.util.Locale

object UpdateSource {
    const val REPOSITORY = "a1070503737-dev/QingZhang"
    const val RELEASES_URL = "https://github.com/$REPOSITORY/releases"
    const val LATEST_URL = "https://api.github.com/repos/$REPOSITORY/releases/latest"
    const val MANIFEST_URL = "$RELEASES_URL/latest/download/update.json"
    const val MAX_APK_BYTES = 150L * 1024 * 1024
}

/** Compare numeric components: 1.0.10 must be newer than 1.0.9. */
data class AppVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<AppVersion> {
    override fun compareTo(other: AppVersion): Int =
        compareValuesBy(this, other, AppVersion::major, AppVersion::minor, AppVersion::patch)

    override fun toString() = "$major.$minor.$patch"

    companion object {
        fun parse(value: String): AppVersion? {
            val match = Regex("v?(\\d+)\\.(\\d+)\\.(\\d+)").matchEntire(value) ?: return null
            val parts = match.groupValues.drop(1).map { it.toIntOrNull() ?: return null }
            return AppVersion(parts[0], parts[1], parts[2])
        }
    }
}

data class AppRelease(
    val version: AppVersion,
    val notes: String,
    val assetId: Long,
    val size: Long,
    val sha256: String,
    val versionCode: Long? = null,
    val delta: ApkDelta? = null,
) {
    val downloadUrl: String get() = if (versionCode != null) {
        "${UpdateSource.RELEASES_URL}/download/v$version/renovation-ledger-$version-signed.apk"
    } else {
        "https://api.github.com/repos/${UpdateSource.REPOSITORY}/releases/assets/$assetId"
    }

    companion object {
        /** Public release files do not use the REST API's anonymous request quota. */
        fun parseManifest(json: String): AppRelease {
            val root = try {
                JSONObject(json)
            } catch (error: JSONException) {
                throw IOException("更新文件格式无效，请稍后重试", error)
            }
            if (root.optInt("schemaVersion") != 1 || root.optString("packageName") != "com.zhuangxiu.ledger") {
                throw IOException("更新文件与当前应用不匹配，请联系维护者")
            }
            val version = AppVersion.parse(root.optString("versionName"))
                ?: throw IOException("更新文件的版本号无效")
            val code = root.optLong("versionCode")
            val apk = root.optJSONObject("apk") ?: throw IOException("更新文件缺少安装包信息")
            val size = apk.optLong("size")
            val sha256 = apk.optString("sha256").lowercase(Locale.ROOT)
            if (code !in 1..Int.MAX_VALUE.toLong() || size !in 1..UpdateSource.MAX_APK_BYTES ||
                !sha256.matches(Regex("[a-f0-9]{64}")) ||
                apk.optString("fileName") != "renovation-ledger-$version-signed.apk") {
                throw IOException("更新文件的安装包校验信息无效")
            }
            // The URL is derived from the trusted repository, numeric version and fixed name;
            // no arbitrary URL from an unsigned metadata file can select another download host.
            val notes = if (root.isNull("notes")) "" else root.optString("notes").take(12_000)
            val delta = root.optJSONObject("delta")?.let { ApkDelta.parse(it, version, code, size) }
            return AppRelease(version, notes, 0, size, sha256, code, delta)
        }

        fun parse(json: String): AppRelease? {
            return try {
                val release = JSONObject(json)
                if (release.optBoolean("draft") || release.optBoolean("prerelease")) return null
                val version = AppVersion.parse(release.optString("tag_name"))
                    ?: throw IOException("发行版的版本信息不完整，请稍后重试")
                val expectedName = "renovation-ledger-$version-signed.apk"
                val assets = release.optJSONArray("assets") ?: throw IOException("此版本尚未提供安装包")
                val matches = (0 until assets.length()).map { assets.getJSONObject(it) }
                    .filter { it.optString("name") == expectedName && it.optString("state") == "uploaded" }
                val asset = matches.singleOrNull() ?: throw IOException("此版本尚未提供可用的正式安装包")
                val id = asset.optLong("id")
                val size = asset.optLong("size")
                val digest = asset.optString("digest").removePrefix("sha256:").lowercase(Locale.ROOT)
                if (id <= 0 || size !in 1..UpdateSource.MAX_APK_BYTES ||
                    !asset.optString("digest").startsWith("sha256:") || !digest.matches(Regex("[a-f0-9]{64}"))) {
                    throw IOException("安装包校验信息不完整，请等待维护者重新发布")
                }
                val notes = if (release.isNull("body")) "" else release.optString("body").take(12_000)
                AppRelease(version, notes, id, size, digest)
            } catch (error: IOException) {
                throw error
            } catch (error: JSONException) {
                throw IOException("更新文件格式无效，请稍后重试", error)
            }
        }
    }
}

data class ApkDelta(
    val baseVersionCode: Long,
    val baseSha256: String,
    val fileName: String,
    val size: Long,
    val sha256: String,
) {
    internal fun downloadUrl(version: AppVersion) = "${UpdateSource.RELEASES_URL}/download/v$version/$fileName"

    companion object {
        internal fun parse(json: JSONObject, version: AppVersion, code: Long, apkSize: Long): ApkDelta? {
            val baseCode = json.optLong("baseVersionCode")
            val baseDigest = json.optString("baseSha256").lowercase()
            val digest = json.optString("sha256").lowercase()
            val size = json.optLong("size")
            val name = "renovation-ledger-$version-from-$baseCode.qzpatch"
            val sha256 = Regex("[a-f0-9]{64}")
            if (baseCode !in 1 until code || size !in 1 until apkSize ||
                !baseDigest.matches(sha256) || !digest.matches(sha256) || json.optString("fileName") != name) return null
            return ApkDelta(baseCode, baseDigest, name, size, digest)
        }
    }
}

/** Follow only GitHub's HTTPS asset redirects; never forward credentials to an asset host. */
internal object UpdateUrlPolicy {
    private val encodedTraversal = Regex("%(?:2e|2f|5c)", RegexOption.IGNORE_CASE)

    fun allowed(url: String): Boolean = runCatching {
        if (url.contains('\\')) return false
        val rawUri = URI(url)
        val rawPath = rawUri.rawPath ?: return false
        if (encodedTraversal.containsMatchIn(rawPath)) return false
        val uri = rawUri.normalize()
        if (uri.scheme?.lowercase(java.util.Locale.ROOT) != "https" || uri.userInfo != null || uri.port !in listOf(-1, 443)) {
            return false
        }
        val path = uri.path ?: return false
        if (path.contains('\\') || path.split('/').any { it == "." || it == ".." }) return false
        val normalizedRawPath = uri.rawPath ?: return false
        if (encodedTraversal.containsMatchIn(normalizedRawPath)) return false
        when (uri.host?.lowercase(java.util.Locale.ROOT)) {
            "api.github.com" -> path.startsWith("/repos/${UpdateSource.REPOSITORY}/") &&
                normalizedRawPath.startsWith("/repos/${UpdateSource.REPOSITORY}/")
            "github.com" -> path.startsWith("/${UpdateSource.REPOSITORY}/releases/") &&
                normalizedRawPath.startsWith("/${UpdateSource.REPOSITORY}/releases/")
            "release-assets.githubusercontent.com", "objects.githubusercontent.com" -> true
            else -> false
        }
    }.getOrDefault(false)

    fun canAuthorize(url: String): Boolean = allowed(url) &&
        runCatching { URI(url).host?.lowercase(java.util.Locale.ROOT) == "api.github.com" }.getOrDefault(false)
}
