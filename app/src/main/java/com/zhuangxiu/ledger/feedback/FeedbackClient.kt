package com.zhuangxiu.ledger.feedback

import com.zhuangxiu.ledger.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder

private const val CONFIRMATION = "已收到你的反馈，谢谢！"
private const val MAX_RESPONSE_BYTES = 512 * 1024
internal const val MAX_FEEDBACK_CHARS = 2_000
internal const val MAX_CONTACT_CHARS = 200

internal class FeedbackClient(
    private val connect: (String) -> HttpURLConnection = { URI(it).toURL().openConnection() as HttpURLConnection },
) {
    val available: Boolean get() = BuildConfig.FEEDBACK_SUBMIT_URL.isNotEmpty()

    suspend fun submit(feedback: String, contact: String): Unit = withContext(Dispatchers.IO) {
        check(available)
        val trimmedFeedback = feedback.trim()
        val trimmedContact = contact.trim()
        require(trimmedFeedback.isNotEmpty() && trimmedFeedback.length <= MAX_FEEDBACK_CHARS) { "反馈内容过长或为空" }
        require(trimmedContact.length <= MAX_CONTACT_CHARS) { "联系方式过长" }
        val body = buildList {
            add("entry.${BuildConfig.FEEDBACK_CONTENT_ENTRY}=${URLEncoder.encode(trimmedFeedback, "UTF-8")}")
            if (trimmedContact.isNotEmpty()) {
                add("entry.${BuildConfig.FEEDBACK_CONTACT_ENTRY}=${URLEncoder.encode(trimmedContact, "UTF-8")}")
            }
            add("fvv=1")
            add("pageHistory=0")
        }.joinToString("&").toByteArray(Charsets.UTF_8)

        val connection = connect(BuildConfig.FEEDBACK_SUBMIT_URL)
        try {
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            connection.setRequestProperty("Accept", "text/html")
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("反馈服务未接受提交")

            val response = connection.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    if (out.size() + count > MAX_RESPONSE_BYTES) throw IOException("反馈服务响应过大")
                    out.write(buffer, 0, count)
                }
                out.toString(Charsets.UTF_8.name())
            }
            // The responder form also lists the confirmation text inside its setup script.
            if (CONFIRMATION !in stripHiddenHtml(response)) throw IOException("反馈服务未确认提交")
        } finally {
            connection.disconnect()
        }
    }
}

internal fun stripHiddenHtml(html: String): String {
    val result = StringBuilder(html.length)
    var index = 0
    while (index < html.length) {
        when {
            html.startsWith("<!--", index) -> {
                val end = html.indexOf("-->", index + 4)
                index = if (end < 0) html.length else end + 3
            }
            html.hasOpenTag("script", index) -> index = skipAfterCloseTag(html, "script", index + 7)
            html.hasOpenTag("style", index) -> index = skipAfterCloseTag(html, "style", index + 6)
            else -> {
                result.append(html[index])
                index++
            }
        }
    }
    return result.toString()
}

private fun String.hasOpenTag(tag: String, start: Int): Boolean {
    if (start >= length || this[start] != '<') return false
    if (!regionMatches(start + 1, tag, 0, tag.length, ignoreCase = true)) return false
    val after = getOrNull(start + 1 + tag.length) ?: return false
    return after.isWhitespace() || after == '>' || after == '/'
}

private fun skipAfterCloseTag(html: String, tag: String, from: Int): Int {
    val openEnd = html.indexOf('>', from)
    if (openEnd < 0) return html.length
    val closePrefix = "</$tag"
    var search = openEnd + 1
    while (search < html.length) {
        val candidate = html.indexOf(closePrefix, search, ignoreCase = true)
        if (candidate < 0) return html.length
        val after = html.indexOf('>', candidate + closePrefix.length)
        if (after < 0) return html.length
        val between = html.substring(candidate + closePrefix.length, after)
        if (between.all(Char::isWhitespace)) return after + 1
        search = candidate + closePrefix.length
    }
    return html.length
}
