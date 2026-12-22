package com.iceflow.data

import com.iceflow.data.model.AppLockAction
import com.iceflow.data.model.AppLockConfig
import com.iceflow.data.model.AppSettings
import com.iceflow.data.model.LoadBalanceStrategy
import com.iceflow.data.model.Protocol
import com.iceflow.data.model.ProxyCompositionKind
import com.iceflow.data.model.RouteAction
import com.iceflow.data.model.RoutingMode
import com.iceflow.data.model.RoutingOutboundTargets
import com.iceflow.data.model.RoutingRule
import com.iceflow.data.model.ServerProfile
import com.iceflow.data.model.ServerStore
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Translates IceFlow [ServerProfile] + [AppSettings] into pure-Rust `icecore` CoreConfig JSON.
 */
internal object IceCoreConfigBuilder {
    const val PROXY_TAG = "proxy"
    const val DIRECT_TAG = "DIRECT"
    const val REJECT_TAG = "REJECT"

    private val PRIVATE_CIDRS = listOf(
        "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
        "172.16.0.0/12", "192.168.0.0/16", "224.0.0.0/4",
        "::1/128", "fc00::/7", "fe80::/10",
    )

    fun connectedProxyAuth(settings: AppSettings, tunnelAuth: Pair<String, String>): Pair<String, String> = when {
        settings.socksUsername.isNotBlank() && settings.socksPassword.isNotBlank() ->
            settings.socksUsername to settings.socksPassword
        !settings.socksEnabled && !settings.httpEnabled -> tunnelAuth
        else -> "" to ""
    }

    fun build(
        profile: ServerProfile,
        settings: AppSettings,
        includeInbound: Boolean = true,
        store: ServerStore? = null,
        tunnelPort: Int? = null,
        tunnelAuth: Pair<String, String>? = null,
    ): String {
        val effective = settings.effectiveSettings()
        effective.validate()
        require(
            tunnelPort == null || (
                tunnelPort in 1..65535 &&
                    (!effective.socksEnabled || tunnelPort != effective.socksPort) &&
                    (!effective.httpEnabled || tunnelPort != effective.httpPort)
                )
        ) { "内部代理端口冲突" }

        val composition = profile.composition
        val localGroup = store?.localGroups?.firstOrNull { composition == null && it.id == profile.groupId }
        val subscription = store?.subscriptions?.firstOrNull { composition == null && it.id == profile.subscriptionId }
        val frontId = subscription?.frontNodeId ?: localGroup?.frontNodeId
        val landingId = subscription?.landingNodeId ?: localGroup?.landingNodeId
        val balanceStrategy = composition?.takeIf { it.kind == ProxyCompositionKind.BALANCE }?.strategy
            ?: localGroup?.balanceStrategy

        fun resolveHop(id: String?, label: String): ServerProfile? = id?.let { selected ->
            requireNotNull(store?.servers?.firstOrNull { it.id == selected }) {
                "${label}已失效，请在分组设置中重新选择"
            }
        }

        val chain = when {
            composition != null -> ProxyCompositions.resolve(profile, store)
            balanceStrategy == null -> listOfNotNull(
                resolveHop(frontId, "前置节点"),
                profile,
                resolveHop(landingId, "落地节点"),
            )
            else -> {
                require(frontId == null && landingId == null) {
                    "chaining and load balancing cannot be enabled together"
                }
                val group = requireNotNull(localGroup)
                val groupMembers = requireNotNull(store).servers.filter {
                    it.groupId == group.id && it.composition == null
                }
                val members = if (group.balanceNodeIds.isEmpty()) groupMembers
                else groupMembers.filter { it.id in group.balanceNodeIds }
                require(members.size >= 2) { "load balancing requires at least two nodes" }
                members
            }
        }
        require(chain.map { it.id }.distinct().size == chain.size) { "代理链包含重复节点，请调整分组设置" }

        val outbounds = mutableListOf<JsonObject>()
        outbounds += buildJsonObject { put("type", "direct"); put("name", DIRECT_TAG) }
        outbounds += buildJsonObject { put("type", "reject"); put("name", REJECT_TAG) }

        if (balanceStrategy != null) {
            val memberTags = chain.indices.map { "lb-$it" }
            chain.forEachIndexed { index, node ->
                outbounds += buildOutbound(node, memberTags[index], dialerProxy = null)
            }
            val probeUrl = (composition?.testUrl ?: localGroup?.balanceTestUrl)
                ?.takeIf { it.isNotBlank() } ?: effective.testUrl
            val probeInterval = (composition?.intervalSeconds ?: localGroup?.balanceIntervalSeconds ?: 300).toLong()
            outbounds += buildGroupOutbound(PROXY_TAG, memberTags, balanceStrategy, probeUrl, probeInterval)
        } else {
            val tags = chain.indices.map { if (it == chain.lastIndex) PROXY_TAG else "chain-$it" }
            chain.forEachIndexed { index, node ->
                val dialer = if (index > 0) tags[index - 1] else null
                outbounds += buildOutbound(node, tags[index], dialerProxy = dialer)
            }
        }

        val appLockActive = effective.appLock.enabled && effective.appLock.rules.any { it.enabled }
        val appLockTargetIds = if (appLockActive) {
            effective.appLock.rules.asSequence()
                .filter { it.enabled && it.action == AppLockAction.PROXY_ONLY }
                .mapNotNull { it.targetOutboundId }
                .toList()
        } else emptyList()
        val ruleTargets = (
            RoutingOutboundTargets.referenced(effective, store) +
                appLockTargetIds.mapNotNull { RoutingOutboundTargets.resolve(it, store) }
            ).distinctBy { it.id }
        val targetTags = mutableMapOf<String, String>()
        ruleTargets.forEach { target ->
            val memberFinals = target.members.mapIndexed { memberIndex, hops ->
                val hopTags = hops.indices.map { hopIndex -> "${target.tag}-$memberIndex-$hopIndex" }
                hops.forEachIndexed { hopIndex, node ->
                    val dialer = if (hopIndex > 0) hopTags[hopIndex - 1] else null
                    outbounds += buildOutbound(node, hopTags[hopIndex], dialerProxy = dialer)
                }
                hopTags.last()
            }
            if (target.group && memberFinals.size > 1) {
                targetTags[target.id] = target.tag
                val probeUrl = target.testUrl.takeIf { it.isNotBlank() } ?: effective.testUrl
                outbounds += buildGroupOutbound(
                    name = target.tag,
                    proxies = memberFinals,
                    strategy = target.strategy ?: LoadBalanceStrategy.ROUND_ROBIN,
                    probeUrl = probeUrl,
                    intervalSecs = target.intervalSeconds.toLong(),
                )
            } else {
                targetTags[target.id] = memberFinals.first()
            }
        }

        val defaultProxy = if (effective.routingMode == RoutingMode.DIRECT) DIRECT_TAG else PROXY_TAG
        val mode = when (effective.routingMode) {
            RoutingMode.RULE -> "RULE"
            RoutingMode.GLOBAL -> "GLOBAL"
            RoutingMode.DIRECT -> "DIRECT"
        }

        val inboundAuth = if (includeInbound) {
            val (u, p) = connectedProxyAuth(effective, tunnelAuth ?: ("" to ""))
            if (u.isNotBlank() && p.isNotBlank()) u to p else null
        } else null

        val ruleSets = mutableMapOf<String, JsonArray>()
        val rules = if (effective.routingMode == RoutingMode.RULE) {
            buildRules(effective, targetTags, ruleSets)
        } else {
            emptyList()
        }

        return buildJsonObject {
            put("find_process", appLockActive)
            if (appLockActive) {
                put("app_lock", buildAppLock(effective.appLock, targetTags))
            } else {
                put("app_lock", JsonNull)
            }
            put("mode", mode)
            putJsonObject("inbound") {
                put("listen", if (includeInbound && effective.allowLan) "0.0.0.0" else "127.0.0.1")
                if (includeInbound && tunnelPort != null) put("mixed_port", tunnelPort)
                else put("mixed_port", JsonNull)
                if (includeInbound && effective.socksEnabled) put("socks_port", effective.socksPort)
                else put("socks_port", JsonNull)
                if (includeInbound && effective.httpEnabled) put("http_port", effective.httpPort)
                else put("http_port", JsonNull)
                if (inboundAuth != null) {
                    putJsonObject("auth") {
                        put("username", inboundAuth.first)
                        put("password", inboundAuth.second)
                    }
                } else {
                    put("auth", JsonNull)
                }
                put("max_connections", 1024)
                put("override_destination", true)
            }
            put("default_proxy", defaultProxy)
            put("outbounds", JsonArray(outbounds))
            put("rules", JsonArray(rules))
            if (ruleSets.isNotEmpty()) {
                put("rule_sets", JsonObject(ruleSets))
            }
            put("dns", buildDns(effective))
            // TUN is attached in Phase 2 after VpnService.Builder.establish().
            put("tun", JsonNull)
        }.toString()
    }

    /**
     * 编译 Android 应用锁策略到 `icecore::AppLockConfig` JSON。
     *
     * 重要安全不变量（Fail-Closed）：若某条 `PROXY_ONLY` 规则绑定的 `targetOutboundId`
     * 已失效（节点或分组被删除），绝不静默退回直连或默认代理，而是编译为 `block` 阻断，
     * 同时原规则保留在配置中供界面展示失效提醒。
     */
    internal fun buildAppLock(config: AppLockConfig, targetTags: Map<String, String>): JsonObject = buildJsonObject {
        put("enabled", config.enabled)
        put("closeConnections", config.closeConnections)
        put("strictUnknownProcess", config.strictUnknown)
        putJsonArray("rules") {
            config.rules.forEach { rule ->
                addJsonObject {
                    put("id", rule.id)
                    put("enabled", rule.enabled)
                    put("includeChildren", false)
                    putJsonObject("matcher") {
                        put("type", "android_package")
                        put("value", rule.packageName.trim().lowercase())
                    }
                    putJsonObject("action") {
                        when (rule.action) {
                            AppLockAction.PROXY_ONLY -> {
                                val targetId = rule.targetOutboundId
                                if (targetId == null) {
                                    put("type", "proxy_only")
                                    put("outbound", PROXY_TAG)
                                } else {
                                    val resolvedTag = targetTags[targetId]
                                    if (resolvedTag != null) {
                                        put("type", "proxy_only")
                                        put("outbound", resolvedTag)
                                    } else {
                                        // Fail-Closed: 失效绑定严格阻断，防止流量泄漏
                                        put("type", "block")
                                    }
                                }
                            }
                            AppLockAction.DIRECT_ONLY -> put("type", "direct_only")
                            AppLockAction.BLOCK -> put("type", "block")
                        }
                    }
                }
            }
        }
    }

    private fun buildGroupOutbound(
        name: String,
        proxies: List<String>,
        strategy: LoadBalanceStrategy,
        probeUrl: String,
        intervalSecs: Long,
    ): JsonObject = when (strategy) {
        LoadBalanceStrategy.LEAST_PING, LoadBalanceStrategy.LEAST_LOAD -> buildJsonObject {
            put("type", "url-test")
            put("name", name)
            putJsonArray("proxies") { proxies.forEach { add(it) } }
            put("url", probeUrl)
            put("interval_secs", intervalSecs.coerceIn(10L, 86400L))
            put("tolerance_ms", 50)
            put("lazy", true)
        }
        LoadBalanceStrategy.RANDOM,
        LoadBalanceStrategy.ROUND_ROBIN,
        LoadBalanceStrategy.CONSISTENT_HASHING,
        LoadBalanceStrategy.STICKY_SESSIONS,
        -> buildJsonObject {
            put("type", "load-balance")
            put("name", name)
            putJsonArray("proxies") { proxies.forEach { add(it) } }
            put(
                "strategy",
                when (strategy) {
                    LoadBalanceStrategy.RANDOM -> "random"
                    LoadBalanceStrategy.CONSISTENT_HASHING,
                    LoadBalanceStrategy.STICKY_SESSIONS,
                    -> "consistent-hashing"
                    else -> "round-robin"
                },
            )
        }
    }

    private fun buildDns(settings: AppSettings): JsonObject {
        val remote = normalizeDnsEndpoint(settings.remoteDns)
        val domestic = normalizeDnsEndpoint(settings.domesticDns)
        val extra = settings.dnsServers.map(::normalizeDnsEndpoint)
        val nameservers = (listOf(remote) + extra).filter { it.isNotBlank() }.distinct()
            .ifEmpty { listOf("1.1.1.1") }

        return buildJsonObject {
            putJsonArray("nameservers") { nameservers.forEach { add(it) } }
            if (settings.routingMode == RoutingMode.RULE && domestic.isNotBlank()) {
                val directDomains = settings.effectiveRoutingRules
                    .filter { it.enabled && it.action == RouteAction.DIRECT && it.outboundTargetId == null }
                    .flatMap { it.domains }
                    .mapNotNull(::toDnsPolicyKey)
                    .distinct()
                putJsonObject("nameserver_policy") {
                    putJsonArray("geosite:cn") { add(domestic) }
                    directDomains.forEach { key ->
                        if (key != "geosite:cn") {
                            putJsonArray(key) { add(domestic) }
                        }
                    }
                }
            }
            put("fake_ip", settings.fakeDns)
            put("fake_ip_cidr", "198.18.0.0/15")
            if (settings.ipv6Enabled) put("fake_ip_v6_cidr", "fc00::/18")
            else put("fake_ip_v6_cidr", JsonNull)
        }
    }

    private fun toDnsPolicyKey(raw: String): String? {
        val v = raw.trim()
        return when {
            v.startsWith("geosite:", ignoreCase = true) -> v.lowercase()
            v.startsWith("full:", ignoreCase = true) -> v.substring(5).trim().lowercase().takeIf { it.isNotEmpty() }
            v.startsWith("domain:", ignoreCase = true) -> v.substring(7).trim().lowercase().takeIf { it.isNotEmpty() }?.let { "+.$it" }
            else -> null
        }
    }

    private fun normalizeDnsEndpoint(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("h3://", ignoreCase = true)) {
            "https://" + trimmed.substring(5)
        } else {
            trimmed
        }
    }

    private fun buildRules(
        settings: AppSettings,
        targetTags: Map<String, String>,
        ruleSets: MutableMap<String, JsonArray>,
    ): List<JsonObject> {
        val out = mutableListOf<JsonObject>()
        val enabled = settings.effectiveRoutingRules.filter { it.enabled }

        if (settings.bypassLan && enabled.none { it.action == RouteAction.DIRECT && it.ips.any { ip -> ip.equals("geoip:private", true) } }) {
            PRIVATE_CIDRS.forEach { cidr ->
                out += ruleObj("IP-CIDR", cidr, DIRECT_TAG)
            }
        }

        enabled.forEachIndexed { ruleIndex, rule ->
            val target = rule.outboundTargetId?.let { targetTags[it] } ?: when (rule.action) {
                RouteAction.PROXY -> PROXY_TAG
                RouteAction.DIRECT -> DIRECT_TAG
                RouteAction.BLOCK -> REJECT_TAG
            }
            emitRoutingRule(ruleIndex, rule, target, out, ruleSets)
        }
        out += ruleObj("MATCH", "", PROXY_TAG)
        return out
    }

    private fun emitRoutingRule(
        ruleIndex: Int,
        rule: RoutingRule,
        target: String,
        out: MutableList<JsonObject>,
        ruleSets: MutableMap<String, JsonArray>,
    ) {
        val domainPreds = rule.domains.mapNotNull(::parseDomainPredicate)
        val ipPreds = rule.ips.flatMap(::parseIpPredicates)
        val srcPreds = rule.source.mapNotNull { normalizeCidr(it)?.let { c -> "SRC-IP-CIDR" to c } }
        val portPreds = parsePortList(rule.port).map { "DST-PORT" to it }
        val srcPortPreds = parsePortList(rule.sourcePort).map { "SRC-PORT" to it }
        val netPreds = when (rule.network.lowercase()) {
            "tcp" -> listOf("NETWORK" to "tcp")
            "udp" -> listOf("NETWORK" to "udp")
            else -> emptyList()
        }

        val groups = listOf(domainPreds, ipPreds, srcPreds, portPreds, srcPortPreds, netPreds)
            .filter { it.isNotEmpty() }
        if (groups.isEmpty()) {
            require(rule.protocols.isEmpty()) {
                "规则「${rule.name}」仅包含嗅探协议条件（${rule.protocols.joinToString(",")}），IceCore 暂不支持纯协议嗅探规则"
            }
            return
        }

        if (groups.size == 1) {
            groups.first().forEach { (kind, value) -> out += ruleObj(kind, value, target) }
            return
        }

        // Exact O(N+M) multi-dimension AND using IceCore RULE-SETs: zero Cartesian explosion, zero condition loss.
        val andTerms = groups.mapIndexed { dimIndex, group ->
            if (group.size == 1) {
                val (kind, value) = group.first()
                "$kind=$value"
            } else {
                val setName = "__iceflow_r${ruleIndex}_d${dimIndex}"
                ruleSets[setName] = JsonArray(group.map { (kind, value) -> ruleObj(kind, value, target) })
                "RULE-SET=$setName"
            }
        }
        out += ruleObj("AND", andTerms.joinToString("\n"), target)
    }

    private fun parseDomainPredicate(raw: String): Pair<String, String>? {
        val v = raw.trim()
        if (v.isEmpty() || v.startsWith("ext:", ignoreCase = true)) return null
        return when {
            v.startsWith("geosite:", ignoreCase = true) -> {
                val tag = v.substring(8).trim()
                if (tag.isEmpty()) null else "GEO-SITE" to tag
            }
            v.startsWith("full:", ignoreCase = true) -> {
                val host = v.substring(5).trim()
                if (host.isEmpty()) null else "DOMAIN" to host
            }
            v.startsWith("domain:", ignoreCase = true) -> {
                val suffix = v.substring(7).trim()
                if (suffix.isEmpty()) null else "DOMAIN-SUFFIX" to suffix
            }
            v.startsWith("regexp:", ignoreCase = true) -> {
                val pattern = v.substring(7).trim()
                if (pattern.isEmpty()) null else "DOMAIN-REGEX" to pattern
            }
            v.startsWith("keyword:", ignoreCase = true) -> {
                val kw = v.substring(8).trim()
                if (kw.isEmpty()) null else "DOMAIN-KEYWORD" to kw
            }
            else -> "DOMAIN-KEYWORD" to v
        }
    }

    private fun parseIpPredicates(raw: String): List<Pair<String, String>> {
        val v = raw.trim()
        if (v.isEmpty() || v.startsWith("ext:", ignoreCase = true)) return emptyList()
        if (v.equals("geoip:private", ignoreCase = true)) {
            return PRIVATE_CIDRS.map { "IP-CIDR" to it }
        }
        if (v.startsWith("geoip:", ignoreCase = true)) {
            val tag = v.substring(6).trim()
            return if (tag.isEmpty()) emptyList() else listOf("GEO-IP" to tag)
        }
        val cidr = normalizeCidr(v) ?: return emptyList()
        return listOf("IP-CIDR" to cidr)
    }

    private fun normalizeCidr(raw: String): String? {
        val v = raw.trim()
        if (v.isEmpty()) return null
        if ('/' in v) return v
        return if (':' in v) "$v/128" else "$v/32"
    }

    private fun parsePortList(raw: String): List<String> =
        raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private fun ruleObj(kind: String, value: String, target: String): JsonObject = buildJsonObject {
        put("kind", kind)
        put("value", value)
        put("target", target)
    }

    internal fun buildOutbound(
        profile: ServerProfile,
        name: String,
        dialerProxy: String?,
    ): JsonObject {
        require(profile.address.isNotBlank() && profile.port in 1..65535) { "服务器地址或端口无效" }
        val clash = profile.clashConfig?.let { runCatching { ClashYamlParser.config(profile) }.getOrNull() }
        val server = unbracket(clash?.str("server")?.ifBlank { null } ?: profile.address.trim())
        val port = clash?.int("port") ?: profile.port
        val opts = profile.protocolOptions

        fun opt(vararg keys: String): String {
            for (key in keys) {
                opts[key]?.takeIf { it.isNotEmpty() }?.let { return it }
                clash?.str(key)?.takeIf { it.isNotEmpty() }?.let { return it }
            }
            return ""
        }

        fun optInt(vararg keys: String): Int? = opt(*keys).let { parseLeadingInt(it) }
        fun optBool(vararg keys: String): Boolean {
            for (key in keys) {
                opts[key]?.lowercase()?.let { if (it in setOf("1", "true")) return true; if (it in setOf("0", "false")) return false }
                clash?.bool(key)?.let { return it }
            }
            return false
        }

        val alpnList: List<String> = buildList {
            if (profile.alpn.isNotBlank()) {
                profile.alpn.split(',').map(String::trim).filter(String::isNotEmpty).forEach(::add)
            } else {
                clash?.get("alpn")?.let { el ->
                    if (el is JsonArray) el.mapNotNull { it.jsonPrimitive.content.takeIf(String::isNotBlank) }.forEach(::add)
                }
            }
        }

        val sni = profile.sni.ifBlank { opt("servername", "sni") }.takeIf { it.isNotBlank() }
        val skipCertVerify = profile.allowInsecure || optBool("skip-cert-verify", "insecure", "allowInsecure")
        val fingerprint = profile.fingerprint.ifBlank { opt("client-fingerprint", "fp", "fingerprint") }.takeIf { it.isNotBlank() }
        val echConfig = opt("ech", "ech-config").ifBlank {
            clash?.get("ech-opts")?.let { el ->
                if (el is JsonObject && el["enable"]?.jsonPrimitive?.booleanOrNull == true) {
                    el.str("config")
                } else ""
            }.orEmpty()
        }.takeIf { it.isNotBlank() }

        fun tlsObject(includeReality: Boolean = false): JsonObject = buildJsonObject {
            if (sni != null) put("server_name", sni) else put("server_name", JsonNull)
            put("skip_cert_verify", skipCertVerify)
            putJsonArray("alpn") { alpnList.forEach { add(it) } }
            if (fingerprint != null) put("fingerprint", fingerprint) else put("fingerprint", JsonNull)
            if (echConfig != null) put("ech_config", echConfig) else put("ech_config", JsonNull)
            if (includeReality && profile.tls.equals("reality", true)) {
                val realityOpts = clash?.get("reality-opts") as? JsonObject
                val pubKey = profile.publicKey.ifBlank { realityOpts?.str("public-key").orEmpty() }
                require(pubKey.isNotBlank()) { "REALITY 缺少公钥 (public_key)" }
                val shortId = profile.shortId.ifBlank { realityOpts?.str("short-id").orEmpty() }
                val pq = profile.supportX25519Mlkem768 ||
                    (realityOpts?.bool("support-x25519mlkem768") == true) ||
                    optBool("support-x25519mlkem768", "pqv")
                putJsonObject("reality") {
                    put("public_key", pubKey)
                    put("short_id", shortId)
                    put("support_x25519_mlkem768", pq)
                    val spider = profile.spiderX.takeIf { it.isNotBlank() }
                    if (spider != null) put("spider_x", spider) else put("spider_x", JsonNull)
                }
            } else {
                put("reality", JsonNull)
            }
        }

        fun transportObject(): JsonObject? {
            val net = (clash?.str("network")?.ifBlank { null } ?: profile.network).lowercase()
            return when (net) {
                "", "tcp", "raw" -> {
                    if (profile.headerType.equals("http", true)) {
                        buildJsonObject {
                            put("type", "http")
                            put("path", profile.path.ifBlank { "/" })
                            putJsonArray("hosts") {
                                profile.host.split(',').map(String::trim).filter(String::isNotEmpty).forEach { add(it) }
                            }
                        }
                    } else null
                }
                "ws" -> {
                    val wsOpts = clash?.get("ws-opts") as? JsonObject
                    val path = wsOpts?.str("path")?.ifBlank { null } ?: profile.path.ifBlank { "/" }
                    val headers = mutableMapOf<String, String>()
                    wsOpts?.get("headers")?.let { h ->
                        if (h is JsonObject) h.forEach { (k, v) -> headers[k] = v.jsonPrimitive.content }
                    }
                    if (profile.host.isNotBlank() && headers.keys.none { it.equals("Host", true) }) {
                        headers["Host"] = profile.host
                    }
                    val maxEarlyData = wsOpts?.int("max-early-data") ?: optInt("max-early-data", "ed") ?: 0
                    val earlyHeader = wsOpts?.str("early-data-header-name")?.ifBlank { null }
                        ?: opt("early-data-header-name").takeIf { it.isNotBlank() }
                    buildJsonObject {
                        put("type", "ws")
                        put("path", path)
                        putJsonObject("headers") { headers.forEach { (k, v) -> put(k, v) } }
                        put("max_early_data", maxEarlyData)
                        if (earlyHeader != null) put("early_data_header_name", earlyHeader)
                        else put("early_data_header_name", JsonNull)
                    }
                }
                "httpupgrade" -> {
                    val headers = mutableMapOf<String, String>()
                    if (profile.host.isNotBlank()) headers["Host"] = profile.host
                    buildJsonObject {
                        put("type", "http-upgrade")
                        put("path", profile.path.ifBlank { "/" })
                        putJsonObject("headers") { headers.forEach { (k, v) -> put(k, v) } }
                        put("fast_open", optBool("fast-open"))
                    }
                }
                "grpc" -> {
                    val grpcOpts = clash?.get("grpc-opts") as? JsonObject
                    val svc = grpcOpts?.str("grpc-service-name")?.ifBlank { null }
                        ?: profile.serviceName.ifBlank { profile.path.trimStart('/') }
                    val authority = profile.host.takeIf { it.isNotBlank() }
                    buildJsonObject {
                        put("type", "grpc")
                        put("service_name", svc)
                        put("multi_mode", opt("mode").equals("multi", true))
                        if (authority != null) put("authority", authority) else put("authority", JsonNull)
                    }
                }
                "xhttp", "splithttp" -> {
                    val xOpts = (clash?.get("xhttp-opts") ?: clash?.get("splithttp-opts")) as? JsonObject
                    val path = xOpts?.str("path")?.ifBlank { null } ?: profile.path.ifBlank { "/" }
                    val host = xOpts?.str("host")?.ifBlank { null } ?: profile.host.takeIf { it.isNotBlank() }
                    val mode = xOpts?.str("mode")?.ifBlank { null } ?: opt("mode").takeIf { it.isNotBlank() }
                    buildJsonObject {
                        put("type", "xhttp")
                        put("path", path)
                        if (host != null) put("host", host) else put("host", JsonNull)
                        if (mode != null) put("mode", mode) else put("mode", JsonNull)
                    }
                }
                "h2" -> {
                    val h2Opts = clash?.get("h2-opts") as? JsonObject
                    val path = h2Opts?.str("path")?.ifBlank { null } ?: profile.path.ifBlank { "/" }
                    val hosts = buildList {
                        h2Opts?.get("host")?.let { el ->
                            if (el is JsonArray) el.forEach { add(it.jsonPrimitive.content) }
                        }
                        if (isEmpty() && profile.host.isNotBlank()) {
                            profile.host.split(',').map(String::trim).filter(String::isNotEmpty).forEach(::add)
                        }
                    }
                    buildJsonObject {
                        put("type", "h2")
                        put("path", path)
                        putJsonArray("hosts") { hosts.forEach { add(it) } }
                    }
                }
                "http" -> {
                    val httpOpts = clash?.get("http-opts") as? JsonObject
                    val path = httpOpts?.get("path")?.let { el ->
                        when (el) {
                            is JsonArray -> el.firstOrNull()?.jsonPrimitive?.content
                            is JsonPrimitive -> el.content
                            else -> null
                        }
                    } ?: profile.path.ifBlank { "/" }
                    buildJsonObject {
                        put("type", "http")
                        put("path", path)
                        putJsonArray("hosts") {
                            profile.host.split(',').map(String::trim).filter(String::isNotEmpty).forEach { add(it) }
                        }
                    }
                }
                else -> null
            }
        }

        val hasTls = profile.tls.equals("tls", true) || profile.tls.equals("reality", true) ||
            (clash?.bool("tls") == true)

        return when (profile.protocol) {
            Protocol.VLESS -> {
                require(profile.uuid.isNotBlank()) { "VLESS 需要 UUID" }
                val flow = profile.flow.ifBlank { opt("flow") }.takeIf { it.isNotBlank() }
                val enc = profile.encryption.takeIf { it.isNotBlank() && !it.equals("none", true) }
                val packetEnc = opt("packet-encoding", "packetEncoding").takeIf { it.isNotBlank() }
                buildJsonObject {
                    put("type", "vless")
                    put("name", name)
                    put("server", server)
                    put("port", port)
                    put("uuid", profile.uuid)
                    putOpt("flow", flow)
                    putOpt("encryption", enc)
                    putOpt("packet_encoding", packetEnc)
                    if (hasTls) put("tls", tlsObject(includeReality = true)) else put("tls", JsonNull)
                    transportObject()?.let { put("transport", it) }
                    putOpt("dialer_proxy", dialerProxy)
                }
            }
            Protocol.VMESS -> {
                require(profile.uuid.isNotBlank()) { "VMess 需要 UUID" }
                val packetEnc = opt("packet-encoding", "packetEncoding").takeIf { it.isNotBlank() }
                buildJsonObject {
                    put("type", "vmess")
                    put("name", name)
                    put("server", server)
                    put("port", port)
                    put("uuid", profile.uuid)
                    put("alter_id", profile.alterId)
                    put("security", profile.security.ifBlank { "auto" })
                    put("global_padding", optBool("global-padding"))
                    put("authenticated_length", optBool("authenticated-length"))
                    putOpt("packet_encoding", packetEnc)
                    if (hasTls) put("tls", tlsObject()) else put("tls", JsonNull)
                    transportObject()?.let { put("transport", it) }
                    putOpt("dialer_proxy", dialerProxy)
                }
            }
            Protocol.TROJAN -> {
                require(profile.password.isNotBlank()) { "Trojan 需要密码" }
                buildJsonObject {
                    put("type", "trojan")
                    put("name", name)
                    put("server", server)
                    put("port", port)
                    put("password", profile.password)
                    put("tls", tlsObject())
                    transportObject()?.let { put("transport", it) }
                    putOpt("dialer_proxy", dialerProxy)
                }
            }
            Protocol.SHADOWSOCKS -> {
                require(profile.password.isNotBlank()) { "Shadowsocks 需要密码" }
                val cipher = profile.security.ifBlank { clash?.str("cipher").orEmpty() }.ifBlank { "aes-256-gcm" }
                val plugin = opt("plugin").takeIf { it.isNotBlank() }
                val pluginOpts = opt("plugin-opts").takeIf { it.isNotBlank() }
                buildJsonObject {
                    put("type", "shadowsocks")
                    put("name", name)
                    put("server", server)
                    put("port", port)
                    put("cipher", cipher)
                    put("password", profile.password)
                    putOpt("plugin", plugin)
                    putOpt("plugin_opts", pluginOpts)
                    put("udp_over_tcp", optBool("udp-over-tcp", "uot"))
                    putOpt("dialer_proxy", dialerProxy)
                }
            }
            Protocol.HYSTERIA2 -> {
                require(profile.password.isNotBlank()) { "Hysteria2 需要密码" }
                val obfs = opt("obfs").takeIf { it.isNotBlank() }
                val obfsPass = opt("obfs-password", "obfsParam").takeIf { it.isNotBlank() }
                val ports = opt("ports", "mport").takeIf { it.isNotBlank() }
                val hop = optInt("hop-interval", "hopInterval")
                val pin = opt("pinSHA256", "fingerprint").takeIf { it.length == 64 || it.contains(':') || it.endsWith("=") }
                buildJsonObject {
                    put("type", "hysteria2")
                    put("name", name)
                    put("server", server)
                    put("port", port)
                    put("password", profile.password)
                    putOpt("obfs", obfs)
                    putOpt("obfs_password", obfsPass)
                    putOpt("ports", ports)
                    if (hop != null) put("hop_interval_secs", hop)
                    putOpt("pin_sha256", pin)
                    put("up_mbps", optInt("up", "upmbps") ?: 0)
                    put("down_mbps", optInt("down", "downmbps") ?: 0)
                    put("tls", tlsObject())
                    putOpt("dialer_proxy", dialerProxy)
                }
            }
            Protocol.HYSTERIA -> {
                val up = optInt("up", "upmbps") ?: 50
                val down = optInt("down", "downmbps") ?: 100
                val obfsRaw = opt("obfs")
                val obfs = if (obfsRaw == "xplus") opt("obfsParam", "obfs-password").takeIf { it.isNotBlank() }
                else obfsRaw.takeIf { it.isNotBlank() }
                val proto = opt("protocol").takeIf { it.isNotBlank() }
                val ports = opt("ports", "mport").takeIf { it.isNotBlank() }
                val hop = optInt("hop-interval", "hopInterval")
                buildJsonObject {
                    put("type", "hysteria")
                    put("name", name)
                    put("server", server)
                    put("port", port)
                    put("auth", profile.password.ifBlank { opt("auth-str", "auth") })
                    putOpt("obfs", obfs)
                    putOpt("protocol", proto)
                    putOpt("ports", ports)
                    if (hop != null) put("hop_interval_secs", hop)
                    put("fast_open", optBool("fast-open"))
                    put("up_mbps", up)
                    put("down_mbps", down)
                    put("tls", tlsObject())
                    putOpt("dialer_proxy", dialerProxy)
                }
            }
            Protocol.TUIC -> {
                val token = if (profile.uuid.isBlank()) profile.password.ifBlank { opt("token") }.takeIf { it.isNotBlank() } else null
                require(profile.uuid.isNotBlank() || token != null) { "TUIC 需要 UUID/密码或 v4 Token" }
                val cc = opt("congestion-controller", "congestion_control").takeIf { it.isNotBlank() }
                val udpMode = opt("udp-relay-mode", "udp_relay_mode").takeIf { it.isNotBlank() }
                val hb = optInt("heartbeat-interval", "heartbeat")
                val maxUdp = optInt("max-udp-relay-packet-size")
                buildJsonObject {
                    put("type", "tuic")
                    put("name", name)
                    put("server", server)
                    put("port", port)
                    put("uuid", profile.uuid)
                    put("password", profile.password)
                    putOpt("token", token)
                    putOpt("congestion_control", cc)
                    putOpt("udp_relay_mode", udpMode)
                    put("reduce_rtt", optBool("reduce-rtt", "reduce_rtt"))
                    put("disable_sni", optBool("disable-sni", "disable_sni"))
                    if (hb != null) put("heartbeat_interval_ms", hb)
                    if (maxUdp != null) put("max_udp_relay_packet_size", maxUdp)
                    put("tls", tlsObject())
                    putOpt("dialer_proxy", dialerProxy)
                }
            }
            Protocol.ANYTLS -> {
                require(profile.password.isNotBlank()) { "AnyTLS 需要密码" }
                val checkInt = optInt("idle-session-check-interval", "idleSessionCheckInterval")
                val timeout = optInt("idle-session-timeout", "idleSessionTimeout")
                val minIdle = optInt("min-idle-session", "minIdleSession")
                buildJsonObject {
                    put("type", "any-tls")
                    put("name", name)
                    put("server", server)
                    put("port", port)
                    put("password", profile.password)
                    if (checkInt != null) put("idle_session_check_interval_secs", checkInt)
                    if (timeout != null) put("idle_session_timeout_secs", timeout)
                    if (minIdle != null) put("min_idle_session", minIdle)
                    put("tls", tlsObject())
                    putOpt("dialer_proxy", dialerProxy)
                }
            }
            Protocol.WIREGUARD -> {
                val privKey = opt("private-key")
                val pubKey = profile.publicKey.ifBlank { opt("public-key", "publickey") }
                require(privKey.isNotBlank() && pubKey.isNotBlank()) { "WireGuard 需要私钥和对端公钥" }
                val addrs = opt("address", "local-address", "ip")
                    .split(',').map(String::trim).filter(String::isNotEmpty)
                val localV4 = addrs.firstOrNull { ':' !in it }.orEmpty()
                val localV6 = (addrs.firstOrNull { ':' in it } ?: opt("ipv6")).takeIf { it.isNotBlank() }
                val primaryAddr = localV4.ifBlank { localV6.orEmpty() }
                require(primaryAddr.isNotBlank()) { "WireGuard 需要本地隧道地址" }
                val psk = opt("pre-shared-key", "preshared-key", "presharedkey").takeIf { it.isNotBlank() }
                val mtu = optInt("mtu")
                val keepalive = optInt("persistent-keepalive", "keepalive")
                val reservedRaw = opt("reserved").removeSurrounding("[", "]")
                val reservedBytes = if (reservedRaw.isNotBlank()) {
                    reservedRaw.split(',').mapNotNull { it.trim().toIntOrNull() }.takeIf { it.size == 3 }
                } else null
                buildJsonObject {
                    put("type", "wire-guard")
                    put("name", name)
                    put("server", server)
                    put("port", port)
                    put("private_key", privKey)
                    put("peer_public_key", pubKey)
                    putOpt("preshared_key", psk)
                    put("local_address", primaryAddr)
                    putOpt("local_ipv6", if (localV4.isNotBlank()) localV6 else null)
                    if (mtu != null) put("mtu", mtu)
                    if (reservedBytes != null) {
                        putJsonArray("reserved") { reservedBytes.forEach { add(it) } }
                    }
                    if (keepalive != null) put("keepalive_secs", keepalive)
                    putOpt("dialer_proxy", dialerProxy)
                }
            }
            Protocol.SHADOWSOCKSR -> {
                require(profile.password.isNotBlank()) { "SSR 需要密码" }
                buildJsonObject {
                    put("type", "shadowsocks-r")
                    put("name", name)
                    put("server", server)
                    put("port", port)
                    put("cipher", profile.security.ifBlank { "aes-256-cfb" })
                    put("password", profile.password)
                    put("protocol", opt("protocol").ifBlank { "origin" })
                    putOpt("protocol_param", opt("protocol-param", "protoparam").takeIf { it.isNotBlank() })
                    put("obfs", opt("obfs").ifBlank { "plain" })
                    putOpt("obfs_param", opt("obfs-param", "obfsparam").takeIf { it.isNotBlank() })
                    putOpt("dialer_proxy", dialerProxy)
                }
            }
            Protocol.MIERU -> {
                require(profile.username.isNotBlank() && profile.password.isNotBlank()) { "mieru 需要用户名和密码" }
                val transport = opt("transport").ifBlank { "TCP" }.uppercase()
                val portRange = opt("port-range").takeIf { it.isNotBlank() }
                val mtu = optInt("mtu")?.takeIf { it > 0 }
                val mux = opt("multiplexing").takeIf { it.isNotBlank() }
                val handshake = opt("handshake-mode").takeIf { it.isNotBlank() }
                val pattern = opt("traffic-pattern").takeIf { it.isNotBlank() }
                buildJsonObject {
                    put("type", "mieru")
                    put("name", name)
                    put("server", server)
                    put("port", port)
                    putOpt("port_range", portRange)
                    put("transport", transport)
                    put("username", profile.username)
                    put("password", profile.password)
                    if (mtu != null) put("mtu", mtu)
                    putOpt("multiplexing", mux)
                    putOpt("handshake_mode", handshake)
                    putOpt("traffic_pattern", pattern)
                    putOpt("dialer_proxy", dialerProxy)
                }
            }
            Protocol.SUDOKU -> {
                require(profile.password.isNotBlank()) { "Sudoku 需要密钥" }
                val aead = opt("aead-method", "aeadMethod").ifBlank { "aes-128-gcm" }
                val padMin = optInt("padding-min", "paddingMin")
                val padMax = optInt("padding-max", "paddingMax")
                val tableType = opt("table-type", "tableType").takeIf { it.isNotBlank() }
                val maskMode = opt("http-mask-mode", "httpMaskMode").takeIf { it.isNotBlank() }
                val maskPath = opt("path-root", "pathRoot").takeIf { it.isNotBlank() }
                val customTables = buildList {
                    opt("custom-tables", "customTables").split(',').map(String::trim).filter(String::isNotEmpty).forEach(::add)
                    opt("custom-table", "customTable").takeIf { it.isNotBlank() }?.let { if (it !in this) add(it) }
                }
                buildJsonObject {
                    put("type", "sudoku")
                    put("name", name)
                    put("server", server)
                    put("port", port)
                    put("key", profile.password)
                    put("aead_method", aead)
                    if (padMin != null) put("padding_min", padMin)
                    if (padMax != null) put("padding_max", padMax)
                    putOpt("table_type", tableType)
                    putOpt("http_mask_mode", maskMode)
                    putOpt("http_mask_path", maskPath)
                    if (customTables.isNotEmpty()) putJsonArray("custom_tables") { customTables.forEach { add(it) } }
                    putOpt("dialer_proxy", dialerProxy)
                }
            }
            Protocol.SOCKS -> buildJsonObject {
                put("type", "socks5")
                put("name", name)
                put("server", server)
                put("port", port)
                putOpt("username", profile.username.takeIf { it.isNotBlank() })
                putOpt("password", profile.password.takeIf { it.isNotBlank() })
                put("version", 5)
                if (hasTls) put("tls", tlsObject()) else put("tls", JsonNull)
                putOpt("dialer_proxy", dialerProxy)
            }
            Protocol.HTTP -> buildJsonObject {
                put("type", "http")
                put("name", name)
                put("server", server)
                put("port", port)
                putOpt("username", profile.username.takeIf { it.isNotBlank() })
                putOpt("password", profile.password.takeIf { it.isNotBlank() })
                if (hasTls) put("tls", tlsObject()) else put("tls", JsonNull)
                putOpt("dialer_proxy", dialerProxy)
            }
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putOpt(key: String, value: String?) {
        if (value != null) put(key, value) else put(key, JsonNull)
    }

    private fun unbracket(host: String): String = host.removeSurrounding("[", "]")

    private fun parseLeadingInt(value: String): Int? =
        Regex("\\d+").find(value)?.value?.toIntOrNull()

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { !it.isString || it.content.isNotEmpty() }?.content

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}
