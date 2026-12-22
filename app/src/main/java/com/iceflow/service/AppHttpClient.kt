package com.iceflow.service

import com.iceflow.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Authenticator
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.URI
import java.net.URL

data class SocksProxyEndpoint(
    val port: Int,
    val username: String = "",
    val password: String = "",
)

data class HttpFetchResponse(
    val statusCode: Int,
    val body: ByteArray,
    val headers: Map<String, List<String>>,
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
}

/**
 * 统一的代理感知 HTTP 客户端（供订阅、远程规则集、GeoDat、GitHub 自更新复用）。
 *
 * - 支持在 VPN 已连接时经本地 SOCKS5 入站加速/穿透受限网络；
 * - 严格限制仅 HTTPS 跳转（最多 5 次）；
 * - 携带自定义请求头或 Authorization 时拒绝跨源重定向，防止凭据泄漏。
 */
object AppHttpClient {

    private const val MAX_REDIRECTS = 5

    fun activeProxyOrNull(): SocksProxyEndpoint? {
        val state = VpnController.state.value as? VpnState.Connected ?: return null
        if (state.socksPort !in 1..65535) return null
        return SocksProxyEndpoint(state.socksPort, state.tunnelUser, state.tunnelPass)
    }

    fun get(
        url: String,
        maxBytes: Int,
        headers: Map<String, String> = emptyMap(),
        userAgent: String = "IceFlow/${BuildConfig.VERSION_NAME}",
        proxy: SocksProxyEndpoint? = null,
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 20_000,
        allowNon2xxBody: Boolean = false,
    ): HttpFetchResponse {
        var current = requireHttps(url.trim())
        val initialOrigin = originOf(current)
        val hasSensitiveHeaders = headers.isNotEmpty()
        repeat(MAX_REDIRECTS + 1) { redirectIndex ->
            val conn = openConnection(current, proxy)
            conn.instanceFollowRedirects = false
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("User-Agent", userAgent.ifBlank { "IceFlow/${BuildConfig.VERSION_NAME}" })
            headers.forEach { (k, v) ->
                if (k.isNotBlank() && '\r' !in k && '\n' !in k && '\r' !in v && '\n' !in v) {
                    conn.setRequestProperty(k.trim(), v.trim())
                }
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    check(redirectIndex < MAX_REDIRECTS) { "重定向次数过多" }
                    val location = conn.getHeaderField("Location")
                    check(!location.isNullOrBlank()) { "重定向缺少目标地址" }
                    val resolved = requireHttps(current.resolve(location.trim()).toString())
                    if (hasSensitiveHeaders && originOf(resolved) != initialOrigin) {
                        error("携带自定义请求头时拒绝跨源重定向：${resolved.host}")
                    }
                    current = resolved
                } else {
                    if (!allowNon2xxBody) check(code in 200..299) { "HTTP $code" }
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val bytes = stream?.use { it.readBounded(maxBytes) } ?: ByteArray(0)
                    val responseHeaders = conn.headerFields
                        .filterKeys { it != null }
                        .mapKeys { it.key!! }
                    return HttpFetchResponse(code, bytes, responseHeaders)
                }
            } finally {
                conn.disconnect()
            }
        }
        error("重定向次数过多")
    }

    /**
     * 流式下载到目标文件（适用于 GeoDat / APK 等大文件，避免整包读入堆内存）。
     */
    fun downloadToFile(
        url: String,
        targetFile: java.io.File,
        maxBytes: Long,
        headers: Map<String, String> = emptyMap(),
        userAgent: String = "IceFlow/${BuildConfig.VERSION_NAME}",
        proxy: SocksProxyEndpoint? = null,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 30_000,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): Long {
        var current = requireHttps(url.trim())
        val initialOrigin = originOf(current)
        val hasSensitiveHeaders = headers.isNotEmpty()
        repeat(MAX_REDIRECTS + 1) { redirectIndex ->
            val conn = openConnection(current, proxy)
            conn.instanceFollowRedirects = false
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("User-Agent", userAgent.ifBlank { "IceFlow/${BuildConfig.VERSION_NAME}" })
            headers.forEach { (k, v) ->
                if (k.isNotBlank() && '\r' !in k && '\n' !in k && '\r' !in v && '\n' !in v) {
                    conn.setRequestProperty(k.trim(), v.trim())
                }
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    check(redirectIndex < MAX_REDIRECTS) { "重定向次数过多" }
                    val location = conn.getHeaderField("Location")
                    check(!location.isNullOrBlank()) { "重定向缺少目标地址" }
                    val resolved = requireHttps(current.resolve(location.trim()).toString())
                    if (hasSensitiveHeaders && originOf(resolved) != initialOrigin) {
                        error("携带自定义请求头时拒绝跨源重定向：${resolved.host}")
                    }
                    current = resolved
                } else {
                    check(code in 200..299) { "下载失败：HTTP $code" }
                    val total = conn.contentLengthLong
                    conn.inputStream.use { input ->
                        targetFile.outputStream().use { out ->
                            val buf = ByteArray(32768)
                            var size = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                size += n
                                check(size <= maxBytes) { "文件体积超过限制（上限 ${maxBytes / (1024 * 1024)} MiB）" }
                                out.write(buf, 0, n)
                                onProgress?.invoke(size, total)
                            }
                            return size
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }
        }
        error("重定向次数过多")
    }

    private fun openConnection(uri: URI, proxy: SocksProxyEndpoint?): HttpURLConnection {
        if (proxy == null) {
            return URL(uri.toString()).openConnection() as HttpURLConnection
        }
        if (proxy.username.isNotEmpty()) {
            Authenticator.setDefault(object : Authenticator() {
                override fun getPasswordAuthentication(): PasswordAuthentication? {
                    if (requestorType == RequestorType.PROXY || requestingPort == proxy.port) {
                        return PasswordAuthentication(proxy.username, proxy.password.toCharArray())
                    }
                    return null
                }
            })
        }
        val javaProxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", proxy.port))
        return URL(uri.toString()).openConnection(javaProxy) as HttpURLConnection
    }

    private fun requireHttps(raw: String): URI {
        val uri = URI(raw)
        require(uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank() && uri.userInfo == null) {
            "仅支持有效的 HTTPS 地址：$raw"
        }
        return uri
    }

    private fun originOf(uri: URI): String {
        val port = if (uri.port > 0) uri.port else 443
        return "${uri.scheme.lowercase()}://${uri.host.lowercase()}:$port"
    }

    private fun InputStream.readBounded(limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = read(buf, 0, minOf(buf.size, limit + 1 - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
            check(out.size() <= limit) { "响应体积超过限制（上限 ${limit / 1024} KiB）" }
        }
        return out.toByteArray()
    }
}
