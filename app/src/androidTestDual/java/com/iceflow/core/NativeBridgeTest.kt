package com.iceflow.core

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.iceflow.data.IceCoreConfigBuilder
import com.iceflow.data.model.AppSettings
import com.iceflow.data.model.LocalGroup
import com.iceflow.data.model.Protocol
import com.iceflow.data.model.RouteAction
import com.iceflow.data.model.RoutingMode
import com.iceflow.data.model.RoutingRule
import com.iceflow.data.model.ServerProfile
import com.iceflow.data.model.ServerStore
import com.iceflow.data.repository.RoutingResources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * IceCore (dual upgrade channel) native instrumentation contracts for libiceflow_core.so.
 */
@RunWith(AndroidJUnit4::class)
class NativeBridgeTest {

    private val uuid = "b831381d-6324-4d53-ad4f-8cda48b30811"

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    @Test
    fun iceCoreLoadsAndValidatesAllSupportedProtocolConfigs() {
        assertTrue("libiceflow_core.so 未加载", IceCoreBridge.isAvailable)
        assertTrue("IceCore version missing", IceCoreBridge.version().orEmpty().startsWith("IceCore"))
        assertFalse(IceCoreBridge.isCoreRunning())
        assertFalse(IceCoreBridge.isHealthy())
        assertEquals(2, IceCoreBridge.stats().size)
        IceCoreBridge.stopTun()
        IceCoreBridge.stop()

        val profiles = listOf(
            ServerProfile(
                name = "vmess-ws-tls", protocol = Protocol.VMESS, address = "example.com", port = 443,
                uuid = uuid, network = "ws", host = "cdn.example.com", path = "/ws", tls = "tls", alpn = "h2,http/1.1",
            ),
            ServerProfile(
                name = "vless-reality", protocol = Protocol.VLESS, address = "example.com", port = 443,
                uuid = uuid, flow = "xtls-rprx-vision", tls = "reality", sni = "www.microsoft.com",
                publicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", shortId = "0102",
                supportX25519Mlkem768 = true,
            ),
            ServerProfile(
                name = "trojan", protocol = Protocol.TROJAN, address = "example.com", port = 443,
                password = "secret", tls = "tls", sni = "example.com",
            ),
            ServerProfile(
                name = "ss", protocol = Protocol.SHADOWSOCKS, address = "example.com", port = 8388,
                password = "secret", security = "aes-256-gcm",
            ),
            ServerProfile(
                name = "hy2", protocol = Protocol.HYSTERIA2, address = "example.com", port = 443,
                password = "secret", sni = "example.com",
            ),
            ServerProfile(
                name = "tuic", protocol = Protocol.TUIC, address = "example.com", port = 443,
                uuid = uuid, password = "secret", sni = "example.com",
            ),
            ServerProfile(
                name = "wg", protocol = Protocol.WIREGUARD, address = "1.2.3.4", port = 51820,
                publicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
                protocolOptions = mapOf(
                    "private-key" to "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
                    "ip" to "10.0.0.2/32",
                ),
            ),
            ServerProfile(
                name = "anytls", protocol = Protocol.ANYTLS, address = "example.com", port = 443,
                password = "secret", sni = "example.com",
            ),
            ServerProfile(
                name = "mieru", protocol = Protocol.MIERU, address = "example.com", port = 2012,
                username = "alice", password = "secret", protocolOptions = mapOf("transport" to "TCP"),
            ),
            ServerProfile(
                name = "sudoku", protocol = Protocol.SUDOKU, address = "example.com", port = 443,
                password = "secret",
            ),
        )
        for (profile in profiles) {
            val cfg = IceCoreConfigBuilder.build(profile, AppSettings(socksPort = freePort()))
            IceCoreBridge.validateConfig(cfg)
        }
    }

    @Test
    fun packagedRoutingResourcesValidateAndMalformedUpdatesAreRejected() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        RoutingResources(context).prepare()
        for (name in listOf("geosite.dat", "geoip.dat")) {
            CoreVariantBridge.validateRoutingAsset(File(context.filesDir, name).absolutePath, name)
            val invalid = File(context.cacheDir, "invalid-$name")
            try {
                invalid.writeText("<html>not a database</html>")
                assertTrue(runCatching { CoreVariantBridge.validateRoutingAsset(invalid.absolutePath, name) }.isFailure)
            } finally {
                invalid.delete()
            }
        }
    }

    @Test
    fun routingRulesBlockBypassAndHonorDisabledState() {
        val rule = RoutingRule(name = "Local route", action = RouteAction.DIRECT, ips = listOf("127.0.0.1/32"))
        val unreachable = ServerProfile(name = "Unreachable", protocol = Protocol.HTTP, address = "127.0.0.1", port = freePort())
        val socksPort = freePort()
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { target ->
            target.soTimeout = 7000
            val failure = AtomicReference<Throwable?>()
            val worker = thread {
                try {
                    target.accept().use { socket ->
                        socket.soTimeout = 5000
                        val reader = socket.getInputStream().bufferedReader()
                        assertTrue(reader.readLine().startsWith("GET /custom-check"))
                        while (!reader.readLine().isNullOrEmpty()) {}
                        socket.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                    }
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }
            val url = "http://127.0.0.1:${target.localPort}/custom-check"
            fun start(rules: List<RoutingRule>) {
                IceCoreBridge.stop()
                IceCoreBridge.start(
                    IceCoreConfigBuilder.build(
                        unreachable,
                        AppSettings(socksPort = socksPort, bypassLan = false, routingRules = rules),
                    )
                )
            }
            try {
                val block = rule.copy(id = "block", action = RouteAction.BLOCK)
                start(listOf(block, rule))
                assertTrue(runCatching { ConnectionProbe.measure(socksPort, url = url, timeoutMs = 1500) }.isFailure)
                start(listOf(block.copy(enabled = false), rule))
                assertTrue(ConnectionProbe.measure(socksPort, url = url, timeoutMs = 3000) > 0)
                worker.join(5000)
                failure.get()?.let { throw AssertionError(it) }
                assertFalse(worker.isAlive)
                start(emptyList())
                assertTrue(runCatching { ConnectionProbe.measure(socksPort, url = url, timeoutMs = 1500) }.isFailure)
            } finally {
                IceCoreBridge.stop()
                target.close()
                worker.join(2000)
            }
        }
    }

    @Test
    fun directModeBypassesUnavailableProxyWhileGlobalModeFailsClosed() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { target ->
            target.soTimeout = 5000
            val worker = thread {
                target.accept().use { socket ->
                    socket.soTimeout = 5000
                    val reader = socket.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) {}
                    socket.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                }
            }
            val profile = ServerProfile(name = "unavailable", protocol = Protocol.SOCKS, address = "127.0.0.1", port = freePort())
            val port = freePort()
            val url = "http://127.0.0.1:${target.localPort}/generate_204"
            try {
                IceCoreBridge.start(IceCoreConfigBuilder.build(profile, AppSettings(socksPort = port, routingMode = RoutingMode.DIRECT)))
                assertTrue(ConnectionProbe.measure(port, url = url) > 0)
                worker.join(6000)
                IceCoreBridge.stop()
                IceCoreBridge.start(IceCoreConfigBuilder.build(profile, AppSettings(socksPort = port, routingMode = RoutingMode.GLOBAL)))
                try {
                    ConnectionProbe.measure(port, url = url, timeoutMs = 500)
                    fail("Global mode must not bypass an unavailable proxy")
                } catch (_: Exception) {
                }
            } finally {
                IceCoreBridge.stop()
            }
        }
    }

    @Test
    fun groupChainForwardsThroughFrontMiddleAndLanding() {
        val listeners = List(3) { ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 6000 } }
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        val failure = AtomicReference<Throwable?>()
        val workers = listeners.mapIndexed { index, listener ->
            thread {
                try {
                    listener.accept().use { socket ->
                        socket.soTimeout = 6000
                        fun header(): String {
                            val data = ByteArrayOutputStream()
                            while (data.size() < 8192) {
                                val value = socket.getInputStream().read()
                                check(value >= 0)
                                data.write(value)
                                if (data.size() >= 4 && data.toString("UTF-8").endsWith("\r\n\r\n")) {
                                    return data.toString("UTF-8")
                                }
                            }
                            error("Oversized CONNECT header")
                        }
                        val connect = header().lineSequence().first()
                        assertTrue(connect.startsWith("CONNECT "))
                        val destination = connect.split(' ')[1]
                        seen.add("$index:$destination")
                        socket.getOutputStream().write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                        if (index == 2) {
                            assertTrue(header().startsWith("GET /generate_204"))
                            socket.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                        } else {
                            Socket("127.0.0.1", listeners[index + 1].localPort).use { next ->
                                next.soTimeout = 6000
                                val outbound = thread(isDaemon = true) {
                                    runCatching {
                                        socket.getInputStream().copyTo(next.getOutputStream())
                                        next.shutdownOutput()
                                    }
                                }
                                next.getInputStream().copyTo(socket.getOutputStream())
                                socket.shutdownOutput()
                                outbound.join(1000)
                            }
                        }
                    }
                } catch (error: Throwable) {
                    failure.compareAndSet(null, error)
                }
            }
        }
        try {
            val nodes = listeners.mapIndexed { index, listener ->
                ServerProfile(
                    id = "hop-$index", name = "Hop $index", protocol = Protocol.HTTP,
                    address = "127.0.0.1", port = listener.localPort,
                    groupId = if (index == 1) "chain-group" else null,
                )
            }
            val store = ServerStore(
                servers = nodes,
                localGroups = listOf(LocalGroup(id = "chain-group", name = "Chain", frontNodeId = nodes[0].id, landingNodeId = nodes[2].id)),
            )
            assertTrue(CoreVariantBridge.measureDelay(nodes[1], AppSettings(), store, "http://chain.invalid/generate_204", 5000) > 0)
            workers.forEach { it.join(7000) }
            failure.get()?.let { throw AssertionError("Group chain failed", it) }
            assertEquals(
                listOf("0:127.0.0.1:${listeners[1].localPort}", "1:127.0.0.1:${listeners[2].localPort}", "2:chain.invalid:80"),
                seen.toList(),
            )
        } finally {
            listeners.forEach { it.close() }
            IceCoreBridge.stop()
        }
    }

    @Test
    fun attachTunRespondsToFakeIpDnsAndLeavesCallerFdOpen() {
        val tun = FileDescriptor()
        val peer = FileDescriptor()
        Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_DGRAM, 0, tun, peer)
        val profile = ServerProfile(name = "p", protocol = Protocol.SOCKS, address = "127.0.0.1", port = freePort())
        try {
            val settings = AppSettings(socksPort = freePort(), fakeDns = true, dnsProxyEnabled = true)
            IceCoreBridge.start(IceCoreConfigBuilder.build(profile, settings))
            ParcelFileDescriptor.dup(tun).use { descriptor ->
                CoreVariantBridge.attachTun(descriptor.fd, 1500, "", settings)
                try {
                    assertTrue(CoreVariantBridge.isHealthy())
                    val dns = "123401000001000000000000076578616d706c6503636f6d0000010001"
                        .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                    val packet = ByteArray(28 + dns.size)
                    fun word(offset: Int, value: Int) {
                        packet[offset] = (value shr 8).toByte()
                        packet[offset + 1] = value.toByte()
                    }
                    packet[0] = 0x45; word(2, packet.size); packet[8] = 64; packet[9] = 17
                    byteArrayOf(172.toByte(), 19, 0, 2, 1, 1, 1, 1).copyInto(packet, 12)
                    word(20, 12345); word(22, 53); word(24, 8 + dns.size)
                    dns.copyInto(packet, 28)
                    var checksum = 0
                    for (i in 0 until 20 step 2) {
                        checksum += ((packet[i].toInt() and 255) shl 8) or (packet[i + 1].toInt() and 255)
                    }
                    while (checksum shr 16 != 0) checksum = (checksum and 65535) + (checksum shr 16)
                    word(10, checksum.inv() and 65535)

                    Os.write(peer, packet, 0, packet.size)
                    val poll = StructPollfd().apply { fd = peer; events = OsConstants.POLLIN.toShort() }
                    assertEquals("FakeIP DNS did not respond through TUN", 1, Os.poll(arrayOf(poll), 5000))
                    val response = ByteArray(1500)
                    val count = Os.read(peer, response, 0, response.size)
                    assertTrue(count > packet.size)
                } finally {
                    CoreVariantBridge.stopTun()
                    assertFalse(CoreVariantBridge.isHealthy())
                    assertTrue(CoreVariantBridge.isCoreRunning())
                }
            }
        } finally {
            IceCoreBridge.stop()
            Os.close(tun)
            Os.close(peer)
        }
    }
}
