package com.iceflow.data.parser

import com.iceflow.data.model.Protocol
import com.iceflow.data.model.ServerProfile
import kotlinx.serialization.json.*

/** Import outbound records only. Never execute foreign configuration or scripts. */
object ForeignFormatParsers {
    private val empty = JsonObject(emptyMap())
    private fun JsonObject.obj(key: String) = get(key) as? JsonObject ?: empty
    private fun JsonObject.objects(key: String) = (get(key) as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()
    private fun JsonObject.str(vararg names: String): String = names.firstNotNullOfOrNull { key ->
        when (val v = get(key)) {
            null, JsonNull -> null
            is JsonPrimitive -> v.content
            is JsonArray -> v.joinToString(",") { it.jsonPrimitive.content }
            else -> null
        }
    }.orEmpty()

    fun parse(text: String): List<ServerProfile> {
        val input = text.trim()
        if (input.startsWith("[Interface]", true)) return wireGuard(input)
        if (input.startsWith("{") || input.startsWith("[")) {
            val root = runCatching { Json.parseToJsonElement(input) }.getOrNull()
            val list = when (root) {
                is JsonArray -> root.filterIsInstance<JsonObject>()
                is JsonObject -> listOf("outbounds", "servers", "vmess", "profiles", "Profiles")
                    .firstOrNull { root[it] is JsonArray }?.let { root.objects(it) } ?: listOf(root)
                else -> emptyList()
            }
            if (root != null) return list.flatMap { runCatching { records(it) }.getOrDefault(emptyList()) }
        }
        return input.lineSequence().mapNotNull { runCatching { line(it) }.getOrNull() }.toList()
    }

    private fun records(obj: JsonObject): List<ServerProfile> {
        val settings = obj.obj("settings")
        val endpoints = settings.objects("vnext") + settings.objects("servers")
        return endpoints.ifEmpty { listOf(obj) }.flatMap { endpoint ->
            endpoint.objects("users").ifEmpty { listOf(endpoint) }.mapNotNull { user ->
                runCatching { node(obj, endpoint, user) }.getOrNull()
            }
        }
    }

    private fun node(raw: JsonObject, endpoint: JsonObject, user: JsonObject): ServerProfile {
        val obj = JsonObject(raw + endpoint + user)
        val config = obj.str("configType", "ConfigType")
        val kind = config.ifBlank { obj.str("protocol", "type") }.lowercase()
        val protocol = when (kind) {
            "1", "vmess" -> Protocol.VMESS
            "3", "ss", "shadowsocks" -> Protocol.SHADOWSOCKS
            "4", "socks", "socks5" -> Protocol.SOCKS
            "5", "vless" -> Protocol.VLESS
            "6", "trojan" -> Protocol.TROJAN
            "7", "hysteria2", "hy2" -> Protocol.HYSTERIA2
            "8", "tuic" -> Protocol.TUIC
            "9", "wireguard" -> Protocol.WIREGUARD
            "11" -> Protocol.ANYTLS
            "10", "http", "https" -> Protocol.HTTP
            "" -> if ("method" in obj) Protocol.SHADOWSOCKS else error("Unknown outbound")
            else -> Protocol.valueOf(kind.uppercase())
        }
        val address = obj.str("address", "Address", "server", "add").removeSurrounding("[", "]")
        val port = obj.str("port", "Port", "server_port").toInt()
        require(address.isNotBlank() && port in 1..65535)
        val stream = obj.obj("streamSettings")
        val transport = obj.obj("transport")
        val network = stream.str("network").ifBlank { transport.str("type") }
            .ifBlank { obj.str("network", "Network", "net") }.ifBlank { "tcp" }
        val tr = JsonObject(stream.obj(network + "Settings") + transport)
        val tls = obj.obj("tls")
        val reality = tls.obj("reality")
        val security = stream.str("security").ifBlank { obj.str("streamSecurity", "StreamSecurity", "tls") }
        val mode = when {
            reality.str("enabled") == "true" || security == "reality" -> "reality"
            tls.str("enabled") == "true" || security in listOf("tls", "true") || kind in listOf("https", "trojan", "6") -> "tls"
            else -> "none"
        }
        val ssl = JsonObject(stream.obj(mode + "Settings") + tls + reality)
        val id = obj.str("id", "Id")
        val uuidAuth = protocol in listOf(Protocol.VLESS, Protocol.VMESS, Protocol.TUIC)
        val options = buildMap {
            for (key in listOf("plugin", "plugin_opts", "private_key", "local_address", "pre_shared_key", "mtu",
                "reserved", "obfs", "obfs-password", "congestion_control")) {
                val value = obj.str(key)
                if (value.isNotEmpty()) put(key.replace('_','-'), value)
            }
            if (obj.str("plugin").isNotBlank() && obj.str("plugin_opts").isNotBlank())
                put("plugin", obj.str("plugin") + ";" + obj.str("plugin_opts"))
            if (protocol == Protocol.WIREGUARD && id.isNotEmpty()) put("private-key", id)
        }
        return ServerProfile(
            name = obj.str("tag", "remarks", "Remarks", "ps", "name").ifBlank { address },
            protocol = protocol, address = address, port = port,
            uuid = obj.str("uuid").ifBlank { if (uuidAuth) id else "" },
            username = obj.str("username", "user"), password = obj.str("password", "pass").ifBlank { if (uuidAuth) "" else id },
            alterId = obj.str("alterId", "AlterId", "alter_id", "aid").toIntOrNull() ?: 0,
            security = obj.str("method", "security", "Security", "scy").ifBlank { "auto" },
            flow = obj.str("flow", "Flow"), encryption = obj.str("encryption").ifBlank { "none" },
            network = network, headerType = obj.str("headerType", "HeaderType").ifBlank { "none" },
            path = tr.str("path").ifBlank { obj.str("path", "Path") },
            host = tr.obj("headers").str("Host", "host").ifBlank { tr.str("host") }.ifBlank { obj.str("host", "requestHost", "RequestHost") },
            serviceName = tr.str("service_name", "serviceName").ifBlank { if (network == "grpc") obj.str("path", "Path") else "" },
            tls = mode, sni = ssl.str("serverName", "server_name").ifBlank { obj.str("sni", "Sni") },
            publicKey = ssl.str("public_key", "publicKey", "password").ifBlank { obj.str("peer_public_key", "publicKey", "PublicKey") },
            shortId = ssl.str("shortId", "short_id").ifBlank { obj.str("shortId", "ShortId") },
            alpn = ssl.str("alpn").ifBlank { obj.str("alpn", "Alpn") },
            allowInsecure = ssl.str("insecure", "allowInsecure").ifBlank { obj.str("allowInsecure", "AllowInsecure") }.toBoolean(),
            fingerprint = ssl.obj("utls").str("fingerprint").ifBlank { ssl.str("fingerprint") }.ifBlank { obj.str("fingerprint", "Fingerprint") },
            protocolOptions = options,
        )
    }

    private fun wireGuard(input: String): List<ServerProfile> {
        val sections = input.split(Regex("(?im)^\\s*\\[Peer]\\s*$"))
        fun fields(text: String) = text.lineSequence().map { it.substringBefore('#') }
            .filter { '=' in it }.associate { it.substringBefore('=').trim().lowercase() to it.substringAfter('=').trim() }
        val local = fields(sections.first())
        return sections.drop(1).mapNotNull { section ->
            val peer = fields(section)
            val endpoint = peer["endpoint"] ?: return@mapNotNull null
            val address = endpoint.substringBeforeLast(':').removeSurrounding("[", "]")
            val port = endpoint.substringAfterLast(':').toIntOrNull()?.takeIf { it in 1..65535 } ?: return@mapNotNull null
            ServerProfile(name = address, protocol = Protocol.WIREGUARD, address = address, port = port,
                publicKey = peer["publickey"] ?: return@mapNotNull null,
                protocolOptions = buildMap {
                    put("private-key", local.getValue("privatekey"))
                    put("address", local.getValue("address"))
                    local["mtu"]?.let { put("mtu", it) }
                    peer["presharedkey"]?.let { put("pre-shared-key", it) }
                    peer["persistentkeepalive"]?.let { put("keepalive", it) }
                })
        }
    }

    private fun line(text: String): ServerProfile? {
        if ('=' !in text || ',' !in text || "://" in text || text.trimStart().startsWith("#")) return null
        val left = text.substringBefore('=').trim()
        val args = text.substringAfter('=').split(',').map { it.trim().trim('"') }
        val opts = args.drop(1).filter { '=' in it }.associate {
            it.substringBefore('=').trim().lowercase() to it.substringAfter('=').trim().trim('"')
        }
        val qx = ':' in args.first()
        val type = (if (qx) left else args.first()).lowercase()
        val ss = type in listOf("ss", "shadowsocks")
        val auth = opts["password"] ?: opts["username"] ?: args.getOrNull(if (ss) 4 else 3).orEmpty()
        val raw = buildJsonObject {
            put("type", type)
            put("tag", if (qx) opts["tag"].orEmpty() else left)
            put("address", if (qx) args.first().substringBeforeLast(':') else args[1])
            put("port", if (qx) args.first().substringAfterLast(':') else args[2])
            put("method", opts["method"] ?: opts["encrypt-method"] ?: if (ss) args[3] else "auto")
            if (type in listOf("vmess", "vless")) put("uuid", auth) else {
                put("password", opts["password"] ?: args.getOrNull(4) ?: auth)
                put("username", opts["username"] ?: if (type in listOf("http", "https", "socks5") && !qx) args.getOrNull(3).orEmpty() else "")
            }
            put("sni", opts["sni"] ?: opts["tls-host"].orEmpty())
            put("tls", opts["tls"] == "true" || opts["over-tls"] == "true" || opts["obfs"] == "wss")
            put("allowInsecure", opts["skip-cert-verify"] == "true" || opts["tls-verification"] == "false")
            if (opts["ws"] == "true" || opts["obfs"] in listOf("ws", "wss")) put("network", "ws")
            put("path", opts["ws-path"] ?: opts["obfs-uri"].orEmpty())
            put("host", opts["obfs-host"].orEmpty())
        }
        return node(raw, raw, raw)
    }
}
