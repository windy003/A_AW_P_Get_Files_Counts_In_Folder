package com.dirhttp.wear

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.util.Locale

/**
 * 只读取计数接口中的文件数量，不进入子目录，也不显示 JSON 原文。
 */
object CountFetcher {

    private const val MAX_RESPONSE_BYTES = 256 * 1024
    private val COUNT_KEYS = listOf("fileCount", "count", "totalFileCount")
    private val COUNT_LINE = Regex("^.*[:：]\\s*(-?\\d+)\\s*$")
    private val INTEGER_ONLY = Regex("^[-+]?\\d+$")

    fun fetch(apiUrl: String): Long {
        val url = try {
            URL(apiUrl)
        } catch (_: Exception) {
            throw IOException("API 地址无效")
        }

        val scheme = url.protocol.lowercase(Locale.US)
        if (scheme !in setOf("http", "https") || url.host.isNullOrBlank()) {
            throw IOException("API 地址无效")
        }

        val connection = url.openConnection() as HttpURLConnection
        connection.connectTimeout = 3_500
        connection.readTimeout = 4_500
        connection.instanceFollowRedirects = true
        connection.requestMethod = "GET"
        connection.setRequestProperty(
            "Accept",
            "application/json, text/plain;q=0.9, */*;q=0.7"
        )
        connection.setRequestProperty("User-Agent", "DirHTTP-Wear/1.0")

        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code")
            }
            val charset = charsetFor(connection.contentType)
            val body = connection.inputStream.use { readLimited(it) }
            val text = String(body, charset).trim()
            return extractCountFromBody(text)
                ?: throw IOException("响应中没有可识别的文件数量")
        } finally {
            connection.disconnect()
        }
    }

    private fun readLimited(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream(minOf(8192, MAX_RESPONSE_BYTES))
        val buffer = ByteArray(8192)
        var total = 0
        while (total <= MAX_RESPONSE_BYTES) {
            val read = input.read(
                buffer,
                0,
                minOf(buffer.size, MAX_RESPONSE_BYTES + 1 - total)
            )
            if (read < 0) break
            output.write(buffer, 0, read)
            total += read
        }
        if (total > MAX_RESPONSE_BYTES) {
            throw IOException("响应内容过大")
        }
        return output.toByteArray()
    }

    private fun charsetFor(contentType: String?): Charset {
        if (contentType != null) {
            val match = Regex(
                "charset\\s*=\\s*\"?([^\\s;\"]+)",
                RegexOption.IGNORE_CASE
            ).find(contentType)
            val name = match?.groupValues?.getOrNull(1)
            if (!name.isNullOrBlank()) {
                try {
                    return Charset.forName(name)
                } catch (_: Exception) {
                    // 回退到 UTF-8。
                }
            }
        }
        return Charsets.UTF_8
    }

    private fun extractCountFromBody(trimmed: String): Long? {
        if (trimmed.isEmpty()) return null

        if (trimmed.startsWith("{")) {
            try {
                val json = JSONObject(trimmed)
                val roots = json.optJSONArray("roots")
                if (roots != null) {
                    var sum = 0L
                    var found = false
                    for (i in 0 until roots.length()) {
                        val item = roots.optJSONObject(i) ?: continue
                        val count = countFromObject(item) ?: continue
                        sum += count
                        found = true
                    }
                    if (found) return sum
                }
                countFromObject(json)?.let { return it }
            } catch (_: Exception) {
                // 不是合法 JSON，继续尝试文本格式。
            }
        } else if (trimmed.startsWith("[")) {
            try {
                val roots = JSONArray(trimmed)
                var sum = 0L
                var found = false
                for (i in 0 until roots.length()) {
                    val item = roots.optJSONObject(i) ?: continue
                    val count = countFromObject(item) ?: continue
                    sum += count
                    found = true
                }
                if (found) return sum
            } catch (_: Exception) {
                // 不是合法 JSON，继续尝试文本格式。
            }
        }

        if (INTEGER_ONLY.matches(trimmed)) {
            return trimmed.toLongOrNull()
        }

        var sum = 0L
        var found = false
        trimmed.lineSequence().forEach { line ->
            val match = COUNT_LINE.matchEntire(line.trim())
                ?: return@forEach
            val count = match.groupValues[1].toLongOrNull()
                ?: return@forEach
            sum += count
            found = true
        }
        return if (found) sum else null
    }

    private fun countFromObject(json: JSONObject): Long? {
        for (key in COUNT_KEYS) {
            if (!json.has(key) || json.isNull(key)) continue
            when (val value = json.opt(key)) {
                is Number -> return value.toLong()
                is String -> value.trim().toLongOrNull()?.let { return it }
            }
        }
        return null
    }
}
