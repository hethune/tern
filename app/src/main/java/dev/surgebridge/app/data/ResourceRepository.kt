package dev.surgebridge.app.data

import java.net.URL
import javax.net.ssl.HttpsURLConnection
import dev.surgebridge.core.ResourceResolver

/** Transaction-local fetches. Caller commits the resulting cache only after profile validation. */
class ResourceRepository(
    initial: Map<String, CachedResource>,
    private val refresh: Boolean = false
) : ResourceResolver {
    val cache = initial.toMutableMap()
    val failures = mutableListOf<String>()
    override fun read(reference: String): String? {
        val old = cache[reference]
        if (!refresh && old != null) return old.text
        if (!reference.startsWith("https://", ignoreCase = true)) return old?.text
        return try {
            val text = fetch(URL(reference), 0)
            cache[reference] = CachedResource(text, System.currentTimeMillis())
            text
        } catch (_: Exception) {
            // URLs can contain access tokens; never include them or exception messages in logs.
            failures += if (old == null) "远程依赖下载失败，且没有缓存" else "远程依赖更新失败，继续使用缓存"
            old?.text
        }
    }
    private fun fetch(url: URL, redirects: Int): String {
        require(url.protocol == "https" && redirects <= 4) { "仅允许 HTTPS 资源" }
        val connection = url.openConnection() as HttpsURLConnection
        connection.connectTimeout = 10_000
        connection.readTimeout = 15_000
        connection.instanceFollowRedirects = false
        return try {
            when (connection.responseCode) {
                in 300..399 -> fetch(URL(url, connection.getHeaderField("Location") ?: error("无重定向地址")), redirects + 1)
                in 200..299 -> connection.inputStream.use {
                    val bytes = it.readBytesLimited(8 * 1024 * 1024)
                    bytes.toString(Charsets.UTF_8)
                }
                else -> error("资源服务器返回错误")
            }
        } finally { connection.disconnect() }
    }
}

fun java.io.InputStream.readBytesLimited(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        require(out.size() + n <= limit) { "文件超过允许大小" }
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}
