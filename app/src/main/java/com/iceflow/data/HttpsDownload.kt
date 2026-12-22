package com.iceflow.data

import com.iceflow.core.ConnectionProbe
import com.iceflow.data.model.SubscriptionUrl
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Per-request SOCKS credentials; no process-wide Authenticator or proxy changes. */
internal class HttpsDownload(
    private val socksPort: Int? = null,
    private val socksUser: String = "",
    private val socksPass: String = "",
) {
    data class Response(val status: Int, val headers: Map<String, String>, val bytes: Long)

    companion object {
        fun sameOrigin(a: URI, b: URI) = a.scheme.equals(b.scheme, true) && a.host.equals(b.host, true) &&
            a.effectivePort() == b.effectivePort()
        private fun URI.effectivePort() = if (port < 0) 443 else port

        fun validateHeaders(headers: Map<String, String>) {
            require(headers.keys.distinctBy { it.lowercase() }.size == headers.size)
            for ((key, value) in headers) {
                require(key.matches(Regex("[A-Za-z0-9_-]+")) && value.none { it.isISOControl() })
                require(key.lowercase() !in setOf("host", "connection", "transfer-encoding", "content-length",
                    "accept-encoding", "proxy-authorization", "upgrade", "te", "expect"))
            }
        }
    }

    fun get(url: String, headers: Map<String, String>, maxBytes: Long, output: OutputStream,
            rejectCrossOrigin: Boolean = false): Response {
        validateHeaders(headers)
        var current = SubscriptionUrl.requireHttpsUri(url)
        var sent = headers
        repeat(6) {
            val response = request(current, sent, maxBytes, output)
            if (response.status !in listOf(301, 302, 303, 307, 308)) return response
            val next = SubscriptionUrl.requireHttpsUri(current.resolve(response.headers.getValue("location")).toString())
            if (!sameOrigin(current, next)) {
                require(!rejectCrossOrigin) { "Cross-origin subscription redirect with custom headers" }
                sent = sent.filterKeys { it.lowercase() in setOf("user-agent", "accept") }
            }
            current = next
        }
        error("Too many HTTPS redirects")
    }

    private fun request(uri: URI, headers: Map<String, String>, limit: Long, out: OutputStream): Response {
        val port = uri.effectivePort()
        val host = uri.host.removeSurrounding("[", "]")
        val endpoint = if (socksPort != null) InetSocketAddress("127.0.0.1", socksPort) else InetSocketAddress(host, port)
        Socket().use { socket ->
            socket.soTimeout = 15000
            socket.connect(endpoint, 10000)
            if (socksPort != null) ConnectionProbe.negotiateSocks5(socket.getInputStream(), socket.getOutputStream(),
                socksUser, socksPass, host, port)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            (factory.createSocket(socket, host, port, true) as SSLSocket).use { tls ->
                tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                tls.startHandshake()
                val target = URI(uri.toASCIIString())
                val path = target.rawPath.ifEmpty { "/" } + (target.rawQuery?.let { "?$it" } ?: "")
                val request = buildString {
                    append("GET $path HTTP/1.1\r\nHost: ").append(uri.rawAuthority)
                    append("\r\nConnection: close\r\nAccept-Encoding: identity\r\n")
                    headers.forEach { (key, value) -> append("$key: $value\r\n") }
                    append("\r\n")
                }
                tls.outputStream.write(request.toByteArray())
                tls.outputStream.flush()
                return readResponse(tls.inputStream.buffered(), out, limit)
            }
        }
    }

    internal fun readResponse(input: InputStream, out: OutputStream, limit: Long): Response {
        fun line(): String {
            val data = ByteArrayOutputStream()
            while (data.size() < 16384) {
                val b = input.read()
                check(b >= 0) { "Truncated response" }
                if (b == '\n'.code) return data.toString("ISO-8859-1").trimEnd('\r')
                data.write(b)
            }
            error("Header too long")
        }
        val status = line().split(' ')[1].toInt()
        val headers = mutableMapOf<String, String>()
        var bytes = 0
        while (true) {
            val s = line()
            if (s.isEmpty()) break
            bytes += s.length
            check(bytes <= 65536)
            headers[s.substringBefore(':').lowercase()] = s.substringAfter(':').trim()
        }
        if (status !in 200..299) return Response(status, headers, 0)
        val buffer = ByteArray(32768)
        var size = 0L
        fun copy(count: Long?, allowEof: Boolean = false) {
            if (count != null) require(count in 0..(limit - size))
            var left = count ?: (limit - size + 1)
            while (left > 0) {
                val n = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (allowEof && n < 0) break
                check(n > 0) { "Truncated body" }
                size += n
                check(size <= limit) { "Download too large" }
                out.write(buffer, 0, n)
                left -= n
            }
        }
        if (headers["transfer-encoding"].equals("chunked", true)) {
            while (true) {
                val n = line().substringBefore(';').trim().toLong(16)
                if (n == 0L) break
                copy(n)
                check(line().isEmpty())
            }
        } else {
            val length = headers["content-length"]?.toLong()
            copy(length, length == null)
        }
        return Response(status, headers, size)
    }
}
