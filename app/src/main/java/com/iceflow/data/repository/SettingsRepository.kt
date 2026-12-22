package com.iceflow.data.repository

import android.content.Context
import com.iceflow.data.model.AppLockConfig
import com.iceflow.data.model.RoutingProfile
import com.iceflow.data.model.AppSettings
import com.iceflow.data.model.RoutingRules
import com.iceflow.data.model.AppLanguage
import com.iceflow.data.model.AppTheme
import com.iceflow.data.model.NightMode
import com.iceflow.data.model.TextSize
import com.iceflow.data.model.RemoteRoutingRuleSet
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class SettingsRepository(context: Context) {

    private val sqlite = com.iceflow.data.storage.IceFlowSqliteStore.shared(context)
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    @Synchronized
    fun update(transform: (AppSettings) -> AppSettings) {
        val current = _settings.value
        val changed = transform(current)
        val next = if (current.activeRoutingProfileId != changed.activeRoutingProfileId ||
            current.effectiveSettings().remoteRuleSets != changed.effectiveSettings().remoteRuleSets)
            changed.copy(expandedRemoteRules = emptyList()) else changed
        next.validate()
        sqlite.saveSettings(next)
        _settings.value = next
    }

    private fun load(): AppSettings {
        sqlite.loadSettings()?.let { return it }
        // Until the first transaction succeeds the original SharedPreferences remain authoritative.
        val d = AppSettings()
        val bypassApps = prefs.getStringSet("bypass_apps", emptySet())?.toList().orEmpty()
        val legacyProxyAppsOnly = prefs.getBoolean("proxy_apps_only", false)
        val legacy = AppSettings(
            appLock = prefs.getString("app_lock", null)?.let { Json.decodeFromString<AppLockConfig>(it) } ?: d.appLock,
            routingProfiles = prefs.getString("profiles", null)?.let { Json.decodeFromString<List<RoutingProfile>>(it) }.orEmpty(),
            activeRoutingProfileId = prefs.getString("active_profile", null),
            speedTestConcurrency = prefs.getInt("probe_concurrency", d.speedTestConcurrency),
            checkUpdateViaProxy = prefs.getBoolean("update_proxy", d.checkUpdateViaProxy),
            floatingBubbleEnabled = prefs.getBoolean("bubble", d.floatingBubbleEnabled),
            socksPort = prefs.getInt(KEY_SOCKS_PORT, d.socksPort),
            remoteDns = prefs.getString(KEY_REMOTE_DNS, d.remoteDns) ?: d.remoteDns,
            domesticDns = prefs.getString(KEY_DOMESTIC_DNS, d.domesticDns) ?: d.domesticDns,
            bypassLan = prefs.getBoolean(KEY_BYPASS_LAN, d.bypassLan),
            fakeDns = prefs.getBoolean(KEY_FAKE_DNS, d.fakeDns),
            testUrl = prefs.getString("test_url", d.testUrl) ?: d.testUrl,
            routingRules = prefs.getString("routing_rules", null)?.let { runCatching { RoutingRules.decode(it, preserveIds = true) }.getOrNull() } ?: RoutingRules.defaults(prefs.getBoolean(KEY_BYPASS_LAN, true)),
            remoteRuleSets = prefs.getString("routing_rule_sets", null)?.let { runCatching { Json.decodeFromString(ListSerializer(RemoteRoutingRuleSet.serializer()), it) }.getOrNull() }.orEmpty(),
            bypassApps = bypassApps,
            proxyAppsOnly = legacyProxyAppsOnly,
            ipv6Enabled = prefs.getBoolean("ipv6_enabled", true),
            tunMtu = prefs.getInt(KEY_TUN_MTU, d.tunMtu).takeIf { it in AppSettings.TUN_MTU_RANGE } ?: d.tunMtu,
            dnsServers = prefs.getString("dns_servers", d.dnsServers.joinToString("\n"))!!.lines().map { it.trim() }.filter { it.isNotEmpty() }.ifEmpty { d.dnsServers },
            socksEnabled = prefs.getBoolean("socks_enabled", true),
            socksUdp = prefs.getBoolean("socks_udp", true),
            socksUsername = prefs.getString("socks_username", "") ?: "",
            socksPassword = prefs.getString("socks_password", "") ?: "",
            httpEnabled = prefs.getBoolean("http_enabled", d.httpEnabled),
            httpPort = prefs.getInt("http_port", d.httpPort),
            allowLan = prefs.getBoolean("allow_lan", d.allowLan),
            dnsProxyEnabled = prefs.getBoolean("dns_proxy_enabled", true),
            theme = runCatching { AppTheme.valueOf(prefs.getString("theme", d.theme.name)!!) }.getOrDefault(d.theme),
            nightMode = runCatching { NightMode.valueOf(prefs.getString("night_mode", d.nightMode.name)!!) }.getOrDefault(d.nightMode),
            textSize = runCatching { TextSize.valueOf(prefs.getString("text_size", d.textSize.name)!!) }.getOrDefault(d.textSize),
            routingMode = runCatching { com.iceflow.data.model.RoutingMode.valueOf(prefs.getString("routing_mode", d.routingMode.name)!!) }.getOrDefault(d.routingMode),
            showTrafficStats = prefs.getBoolean("show_traffic_stats", false),
            showNodeLatency = prefs.getBoolean("show_node_latency", false),
            showPublicIp = prefs.getBoolean("show_public_ip", false),
            logRetentionDays = prefs.getInt("log_retention_days", 3),
            appProxyMode = prefs.getBoolean("app_proxy_mode", legacyProxyAppsOnly),
            appRoutingEnabled = prefs.getBoolean("app_routing_enabled", legacyProxyAppsOnly || bypassApps.isNotEmpty()),
            language = AppLanguage.fromTag(prefs.getString("language", d.language)).tag,
        )
        sqlite.saveSettings(legacy)
        return legacy
    }

    private companion object {
        const val KEY_TUN_MTU = "tun_mtu"
        const val KEY_SOCKS_PORT = "socks_port"
        const val KEY_REMOTE_DNS = "remote_dns"
        const val KEY_DOMESTIC_DNS = "domestic_dns"
        const val KEY_BYPASS_LAN = "bypass_lan"
        const val KEY_FAKE_DNS = "fake_dns"
    }
}
