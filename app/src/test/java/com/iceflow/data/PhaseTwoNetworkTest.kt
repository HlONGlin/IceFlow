package com.iceflow.data

import com.iceflow.data.model.*
import com.iceflow.data.repository.SubscriptionDownload
import com.iceflow.data.security.SecureCredentialStore
import java.io.ByteArrayOutputStream
import java.net.URI
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class PhaseTwoNetworkTest {
    private fun parse(text: String) = ShareLinkParser.parseMany(text).single()

    @Test fun singBoxAndXray() {
        val sing = parse("""{"outbounds":[{"type":"direct"},{"type":"vless","server":"a","server_port":443,"uuid":"u","tls":{"enabled":true,"server_name":"s","reality":{"enabled":true,"public_key":"pk"}},"transport":{"type":"ws","path":"/x"}}]}""")
        assertEquals("pk", sing.publicKey)
        assertEquals("reality", sing.tls)
        assertEquals("/x", sing.path)
        val xray = parse("""{"outbounds":[{"protocol":"vmess","settings":{"vnext":[{"address":"h","port":82,"users":[{"id":"abc"}]}]},"streamSettings":{"network":"grpc","grpcSettings":{"serviceName":"svc"}}}]}""")
        assertEquals("abc", xray.uuid)
        assertEquals("svc", xray.serviceName)
    }

    @Test fun sip008AndV2rayN() {
        val ss = parse("""{"servers":[{"server":"a","server_port":1,"method":"aes-128-gcm","password":"secret","plugin":"x","plugin_opts":"tls"}]}""")
        assertEquals("x;tls", ss.protocolOptions["plugin"])
        val item = parse("""[{"configType":5,"address":"a","port":"443","id":"u","remarks":"test","streamSecurity":"tls"}]""")
        assertEquals(Protocol.VLESS, item.protocol)
        assertEquals("u", item.uuid)
    }

    @Test fun wireguardAndLines() {
        val wg = parse("[Interface]\nPrivateKey = secret=\nAddress = 10.2.2.1/32\n[Peer]\nPublicKey = public=\nEndpoint = [::1]:88")
        assertEquals("secret=", wg.protocolOptions["private-key"])
        assertEquals("::1", wg.address)
        assertEquals("pass", parse("foo = ss, a.example, 443, encrypt-method=aes-128-gcm, password=pass").password)
        assertEquals("demo", parse("shadowsocks=h:123, method=aes-128-gcm, password=xxx, tag=demo").name)
    }

    @Test fun headerAndOriginValidation() {
        val url = URI("https://EXAMPLE.com/sub")
        assertTrue(HttpsDownload.sameOrigin(url, URI("https://example.com:443/next")))
        assertFalse(HttpsDownload.sameOrigin(url, URI("https://example.com:444/")))
        assertFalse(HttpsDownload.sameOrigin(url, URI("https://sub.example.com/")))
        assertThrows(IllegalArgumentException::class.java) { HttpsDownload.validateHeaders(mapOf("Host" to "other")) }
        assertThrows(IllegalArgumentException::class.java) { HttpsDownload.validateHeaders(mapOf("X" to "a\r\nb")) }
        val meta = SubscriptionDownload("", "TOTAL = 1024; expire=99", 0)
        assertEquals(1024L, meta.totalBytes)
        assertEquals(99L, meta.expireAt)
    }

    @Test fun chunkedDownloadIsBounded() {
        val response = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n0\r\n\r\n"
        val out = ByteArrayOutputStream()
        HttpsDownload().readResponse(response.byteInputStream(), out, 3)
        assertEquals("abc", out.toString())
        assertThrows(IllegalArgumentException::class.java) { HttpsDownload().readResponse(response.byteInputStream(), out, 2) }
    }

    @Test fun checksumBindsExactFileAndTokenStaysAtGithub() {
        val bytes = MessageDigest.getInstance("SHA-256").digest("file".toByteArray())
        val hash = bytes.joinToString("") { "%02x".format(it) }
        val sums = "$hash *foo.apk"
        assertEquals(hash, UpdateChecker.parseSha256Sums(sums, "foo.apk"))
        assertNull(UpdateChecker.parseSha256Sums(sums, "oo.apk"))
        ApkUpdater.checkDigest(hash, bytes)
        assertThrows(IllegalStateException::class.java) { ApkUpdater.checkDigest(hash, ByteArray(32)) }
        assertFalse("Authorization" in UpdateChecker.headers("https://example.com/", "token", true))
    }

    @Test fun rejectsDowngradePackageOrSignerMismatch() {
        val installed = ApkUpdater.PackageIdentity("ice", 2, setOf("a"))
        val candidate = installed.copy(versionCode = 3)
        ApkUpdater.verifyUpgrade(installed, candidate)
        for (other in listOf(installed, installed.copy(versionCode = 1), candidate.copy(name = "other"),
            candidate.copy(signers = setOf("b")), candidate.copy(signers = emptySet()))) {
            assertThrows(IllegalStateException::class.java) { ApkUpdater.verifyUpgrade(installed, other) }
        }
    }

    @Test fun credentialMigrationAndTamperRejection() {
        val store = SecureCredentialStore()
        var encoded = ""
        assertEquals("secret", store.read("secret") { encoded = it })
        assertTrue(encoded.startsWith("enc:v1:"))
        assertEquals("secret", SecureCredentialStore().read(encoded))
        assertNotEquals(encoded, store.encrypt("secret"))
        assertEquals("", store.read(encoded.dropLast(5)))
        assertEquals("", store.read("enc:v2:future"))
    }
}
