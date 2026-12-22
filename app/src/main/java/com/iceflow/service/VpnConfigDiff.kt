package com.iceflow.service

import com.iceflow.data.model.AppSettings
import com.iceflow.data.model.ServerStore

/**
 * 配置差分决策结果（移植自 IceDesk `app/diff.rs`）。
 *
 * 将“无变化”、“仅 App Lock 热更新”、“核心配置热重载（不断 TUN）”与
 * “必须重建 Android TUN（捕获范围/MTU/IPv6/TUN DNS 变更）”清晰分离。
 */
internal enum class ReloadAction {
    NONE,
    HOT_RELOAD_KEEP_CONNECTIONS,
    HOT_RELOAD_CLOSE_CONNECTIONS,
    REBUILD_TUN_AND_CORE,
}

internal data class TunCaptureSignature(
    val tunMtu: Int,
    val ipv6Enabled: Boolean,
    val tunDnsIps: List<String>,
    val appRoutingEnabled: Boolean,
    val appProxyMode: Boolean,
    val proxyAppsOnly: Boolean,
    val bypassApps: Set<String>,
    val lockedPackages: Set<String>,
)

internal object VpnConfigDiff {

    private val IPV4_REGEX = Regex("^(\\d{1,3}\\.){3}\\d{1,3}$")

    /**
     * `VpnService.Builder.addDnsServer` 仅接受纯 IPv4/IPv6 字面量，绝不能传入
     * `https://` / `tls://` / `quic://` URI，否则会直接抛 IllegalArgumentException。
     */
    fun extractTunDnsIps(dnsServers: List<String>, ipv6Enabled: Boolean): List<String> {
        val ips = dnsServers.map { it.trim() }.filter { isPlainIp(it) && (ipv6Enabled || ':' !in it) }.distinct()
        return ips.ifEmpty { listOf("1.1.1.1") }
    }

    fun isPlainIp(value: String): Boolean {
        val text = value.trim()
        if (text.isEmpty() || "://" in text) return false
        if (IPV4_REGEX.matches(text)) {
            return text.split('.').all { it.toIntOrNull() in 0..255 }
        }
        return ':' in text && text.matches(Regex("[0-9a-fA-F:]+")) &&
            runCatching { java.net.InetAddress.getByName(text) }.isSuccess
    }

    fun lockedPackagesOf(settings: AppSettings): Set<String> =
        if (!settings.appLock.enabled) emptySet()
        else settings.appLock.rules.asSequence()
            .filter { it.enabled }
            .map { it.packageName.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    fun tunSignature(settings: AppSettings, lockedPackages: Set<String> = lockedPackagesOf(settings)): TunCaptureSignature =
        TunCaptureSignature(
            tunMtu = settings.tunMtu,
            ipv6Enabled = settings.ipv6Enabled,
            tunDnsIps = extractTunDnsIps(settings.dnsServers, settings.ipv6Enabled),
            appRoutingEnabled = settings.appRoutingEnabled,
            appProxyMode = settings.appProxyMode,
            proxyAppsOnly = settings.proxyAppsOnly,
            bypassApps = settings.bypassApps.toSet(),
            lockedPackages = lockedPackages,
        )

    fun classify(
        previousTun: TunCaptureSignature?,
        nextTun: TunCaptureSignature,
        previousCoreConfig: String?,
        nextCoreConfig: String,
        previousServerId: String?,
        nextServerId: String?,
        previousRoutingKey: String?,
        nextRoutingKey: String?,
        supportsHotReload: Boolean,
        closeExistingHint: Boolean = false,
    ): ReloadAction {
        if (previousTun == null || previousCoreConfig == null) {
            return ReloadAction.REBUILD_TUN_AND_CORE
        }
        if (previousTun != nextTun) {
            return ReloadAction.REBUILD_TUN_AND_CORE
        }
        if (previousCoreConfig == nextCoreConfig) {
            return ReloadAction.NONE
        }
        if (!supportsHotReload) {
            return ReloadAction.REBUILD_TUN_AND_CORE
        }
        val proxyOrRoutingChanged = previousServerId != nextServerId || previousRoutingKey != nextRoutingKey
        return if (proxyOrRoutingChanged || closeExistingHint) {
            ReloadAction.HOT_RELOAD_CLOSE_CONNECTIONS
        } else {
            ReloadAction.HOT_RELOAD_KEEP_CONNECTIONS
        }
    }

    fun routingKey(settings: AppSettings, store: ServerStore): String {
        val eff = settings.effectiveSettings()
        return buildString {
            append(eff.routingMode.name)
            append('|')
            append(eff.bypassLan)
            append('|')
            append(eff.routingRules.hashCode())
            append('|')
            append(eff.expandedRemoteRules.hashCode())
            append('|')
            append(eff.appLock.hashCode())
            append('|')
            append(store.selected?.id.orEmpty())
        }
    }
}
