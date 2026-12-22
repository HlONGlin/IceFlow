package com.iceflow.data

import com.iceflow.data.model.AppSettings
import com.iceflow.data.model.LoadBalanceStrategy
import com.iceflow.data.model.LocalGroup
import com.iceflow.data.model.Protocol
import com.iceflow.data.model.ProxyComposition
import com.iceflow.data.model.ProxyCompositionKind
import com.iceflow.data.model.RouteAction
import com.iceflow.data.model.RoutingMode
import com.iceflow.data.model.RoutingRule
import com.iceflow.data.model.ServerProfile
import com.iceflow.data.model.ServerStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IceCoreConfigBuilderTest {

    private val uuid = "b831381d-6324-4d53-ad4f-8cda48b30811"

    private fun parse(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun emitsValidCoreConfigForVlessRealityWithPqAndRules() {
        val profile = ServerProfile(
            name = "vless-reality",
            protocol = Protocol.VLESS,
            address = "example.com",
            port = 443,
            uuid = uuid,
            flow = "xtls-rprx-vision",
            tls = "reality",
            sni = "www.microsoft.com",
            fingerprint = "chrome",
            publicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            shortId = "0102",
            supportX25519Mlkem768 = true,
            spiderX = "/probe",
        )
        val settings = AppSettings(
            socksPort = 10808,
            httpEnabled = true,
            httpPort = 10809,
            fakeDns = true,
            ipv6Enabled = true,
            routingMode = RoutingMode.RULE,
        )
        val cfg = parse(IceCoreConfigBuilder.build(profile, settings, tunnelPort = 23456, tunnelAuth = "u" to "p"))
        assertEquals("RULE", cfg["mode"]!!.jsonPrimitive.content)
        assertEquals("proxy", cfg["default_proxy"]!!.jsonPrimitive.content)
        val inbound = cfg["inbound"]!!.jsonObject
        assertEquals("127.0.0.1", inbound["listen"]!!.jsonPrimitive.content)
        assertEquals(23456, inbound["mixed_port"]!!.jsonPrimitive.int)
        assertEquals(10808, inbound["socks_port"]!!.jsonPrimitive.int)
        assertEquals(10809, inbound["http_port"]!!.jsonPrimitive.int)

        val proxy = cfg["outbounds"]!!.jsonArray
            .map { it.jsonObject }
            .single { it["name"]!!.jsonPrimitive.content == "proxy" }
        assertEquals("vless", proxy["type"]!!.jsonPrimitive.content)
        val reality = proxy["tls"]!!.jsonObject["reality"]!!.jsonObject
        assertTrue(reality["support_x25519_mlkem768"]!!.jsonPrimitive.boolean)
        assertEquals("/probe", reality["spider_x"]!!.jsonPrimitive.content)

        val rules = cfg["rules"]!!.jsonArray.map { it.jsonObject }
        assertTrue(rules.any { it["kind"]!!.jsonPrimitive.content == "GEO-SITE" && it["value"]!!.jsonPrimitive.content == "cn" })
        assertTrue(rules.any { it["kind"]!!.jsonPrimitive.content == "GEO-IP" && it["value"]!!.jsonPrimitive.content == "cn" })
        assertEquals("MATCH", rules.last()["kind"]!!.jsonPrimitive.content)
    }

    @Test
    fun emitsKebabCaseOutboundTypesForAllExtendedProtocols() {
        val cases = listOf(
            ServerProfile(
                name = "wg", protocol = Protocol.WIREGUARD, address = "1.2.3.4", port = 51820,
                publicKey = "peer-key", protocolOptions = mapOf("private-key" to "priv-key", "ip" to "10.0.0.2/32"),
            ) to "wire-guard",
            ServerProfile(
                name = "ssr", protocol = Protocol.SHADOWSOCKSR, address = "1.2.3.4", port = 8388,
                password = "secret", security = "aes-256-cfb",
            ) to "shadowsocks-r",
            ServerProfile(
                name = "anytls", protocol = Protocol.ANYTLS, address = "example.com", port = 443,
                password = "secret", sni = "example.com",
            ) to "any-tls",
            ServerProfile(
                name = "hy2", protocol = Protocol.HYSTERIA2, address = "example.com", port = 443,
                password = "secret", protocolOptions = mapOf("up" to "50 Mbps", "down" to "200 Mbps"),
            ) to "hysteria2",
            ServerProfile(
                name = "tuic", protocol = Protocol.TUIC, address = "example.com", port = 443,
                uuid = uuid, password = "secret",
            ) to "tuic",
            ServerProfile(
                name = "mieru", protocol = Protocol.MIERU, address = "example.com", port = 2012,
                username = "alice", password = "secret", protocolOptions = mapOf("transport" to "TCP"),
            ) to "mieru",
            ServerProfile(
                name = "sudoku", protocol = Protocol.SUDOKU, address = "example.com", port = 443,
                password = "key",
            ) to "sudoku",
        )
        for ((profile, expectedType) in cases) {
            val outbound = IceCoreConfigBuilder.buildOutbound(profile, "proxy", dialerProxy = null)
            assertEquals("Expected $expectedType for ${profile.protocol}", expectedType, outbound["type"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun buildsProxyChainsAndLoadBalanceGroupsWithGracefulStrategyMapping() {
        val hop0 = ServerProfile(id = "h0", name = "Front", protocol = Protocol.SOCKS, address = "10.0.0.1", port = 1080)
        val hop1 = ServerProfile(id = "h1", name = "Mid", protocol = Protocol.HTTP, address = "10.0.0.2", port = 8080, groupId = "g1")
        val hop2 = ServerProfile(id = "h2", name = "Exit", protocol = Protocol.SHADOWSOCKS, address = "10.0.0.3", port = 8388, password = "pw")
        val chainStore = ServerStore(
            servers = listOf(hop0, hop1, hop2),
            localGroups = listOf(LocalGroup(id = "g1", name = "G", frontNodeId = "h0", landingNodeId = "h2")),
        )
        val chainCfg = parse(IceCoreConfigBuilder.build(hop1, AppSettings(), store = chainStore))
        val chainOuts = chainCfg["outbounds"]!!.jsonArray.map { it.jsonObject }.associateBy { it["name"]!!.jsonPrimitive.content }
        assertEquals("chain-0", chainOuts["chain-1"]!!["dialer_proxy"]!!.jsonPrimitive.content)
        assertEquals("chain-1", chainOuts["proxy"]!!["dialer_proxy"]!!.jsonPrimitive.content)

        val lbNode = ServerProfile(
            id = "lb", name = "LB", protocol = Protocol.SOCKS, address = "127.0.0.1", port = 1080,
            composition = ProxyComposition(
                kind = ProxyCompositionKind.BALANCE,
                serverIds = listOf("h0", "h2"),
                strategy = LoadBalanceStrategy.LEAST_LOAD,
            ),
        )
        val lbStore = ServerStore(servers = listOf(hop0, hop2, lbNode))
        val lbCfg = parse(IceCoreConfigBuilder.build(lbNode, AppSettings(), store = lbStore))
        val proxyGroup = lbCfg["outbounds"]!!.jsonArray.map { it.jsonObject }.single { it["name"]!!.jsonPrimitive.content == "proxy" }
        assertEquals("url-test", proxyGroup["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun normalizesH3DnsAndMapsMultiConditionRules() {
        val profile = ServerProfile(name = "p", protocol = Protocol.SOCKS, address = "127.0.0.1", port = 1080)
        val settings = AppSettings(
            remoteDns = "h3://dns.google/dns-query",
            domesticDns = "223.5.5.5",
            ipv6Enabled = false,
            routingRules = listOf(
                RoutingRule(
                    id = "r1",
                    name = "UDP 443 block",
                    action = RouteAction.BLOCK,
                    domains = listOf("domain:example.com"),
                    port = "443",
                    network = "udp",
                ),
            ),
        )
        val cfg = parse(IceCoreConfigBuilder.build(profile, settings))
        val dns = cfg["dns"]!!.jsonObject
        assertEquals("https://dns.google/dns-query", dns["nameservers"]!!.jsonArray.first().jsonPrimitive.content)
        assertFalse(dns["fake_ip_v6_cidr"]?.let { it !is kotlinx.serialization.json.JsonNull } == true)
        val rules = cfg["rules"]!!.jsonArray.map { it.jsonObject }
        val andRule = rules.single { it["kind"]!!.jsonPrimitive.content == "AND" }
        assertEquals("REJECT", andRule["target"]!!.jsonPrimitive.content)
        val expr = andRule["value"]!!.jsonPrimitive.content
        assertTrue(expr.contains("DOMAIN-SUFFIX=example.com"))
        assertTrue(expr.contains("DST-PORT=443"))
        assertTrue(expr.contains("NETWORK=udp"))
    }

    @Test
    fun compilesAppLockWithFailClosedBrokenBindingsAndActiveRoutingProfile() {
        val activeNode = ServerProfile(id = "n1", name = "Active", protocol = Protocol.SOCKS, address = "127.0.0.1", port = 1080)
        val targetNode = ServerProfile(id = "n2", name = "Target", protocol = Protocol.SOCKS, address = "127.0.0.2", port = 1081)
        val store = ServerStore(servers = listOf(activeNode, targetNode), selectedId = activeNode.id)
        val customProfile = com.iceflow.data.model.RoutingProfile(
            id = "prof-1",
            name = "Work",
            mode = RoutingMode.RULE,
            rules = listOf(
                RoutingRule(
                    id = "work-r1",
                    name = "Work Direct",
                    action = RouteAction.DIRECT,
                    domains = listOf("domain:corp.internal"),
                ),
            ),
        )
        val settings = AppSettings(
            routingProfiles = listOf(customProfile),
            activeRoutingProfileId = customProfile.id,
            appLock = com.iceflow.data.model.AppLockConfig(
                enabled = true,
                closeConnections = true,
                strictUnknown = true,
                rules = listOf(
                    com.iceflow.data.model.AppLockRule(
                        id = "l1",
                        packageName = "com.example.chat",
                        action = com.iceflow.data.model.AppLockAction.PROXY_ONLY,
                        targetOutboundId = "node:n2",
                    ),
                    com.iceflow.data.model.AppLockRule(
                        id = "l2",
                        packageName = "com.example.broken",
                        action = com.iceflow.data.model.AppLockAction.PROXY_ONLY,
                        targetOutboundId = "node:deleted-id",
                    ),
                    com.iceflow.data.model.AppLockRule(
                        id = "l3",
                        packageName = "com.example.bank",
                        action = com.iceflow.data.model.AppLockAction.DIRECT_ONLY,
                    ),
                ),
            ),
        )

        val cfg = parse(IceCoreConfigBuilder.build(activeNode, settings, store = store))
        assertTrue(cfg["find_process"]!!.jsonPrimitive.content == "true")
        val appLock = cfg["app_lock"]!!.jsonObject
        assertEquals("true", appLock["enabled"]!!.jsonPrimitive.content)
        assertEquals("true", appLock["strictUnknownProcess"]!!.jsonPrimitive.content)
        val compiledRules = appLock["rules"]!!.jsonArray.map { it.jsonObject }
        assertEquals(3, compiledRules.size)
        assertEquals("android_package", compiledRules[0]["matcher"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("proxy_only", compiledRules[0]["action"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertTrue(compiledRules[0]["action"]!!.jsonObject["outbound"]!!.jsonPrimitive.content.startsWith("rule-target-"))
        // Fail-Closed: deleted targetOutboundId MUST compile to block, never direct_only or default proxy
        assertEquals("block", compiledRules[1]["action"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("direct_only", compiledRules[2]["action"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        // Active routing profile rules should be compiled
        val routeRules = cfg["rules"]!!.jsonArray.map { it.jsonObject }
        assertTrue(routeRules.any { it["value"]!!.jsonPrimitive.content == "corp.internal" && it["target"]!!.jsonPrimitive.content == "DIRECT" })
    }
}
