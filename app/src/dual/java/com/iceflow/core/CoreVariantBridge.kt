package com.iceflow.core

import android.net.VpnService
import com.iceflow.BuildConfig
import com.iceflow.data.IceCoreConfigBuilder
import com.iceflow.data.XrayStats
import com.iceflow.data.model.AppLanguage
import com.iceflow.data.model.AppSettings
import com.iceflow.data.model.ServerProfile
import com.iceflow.data.model.ServerStore
import com.iceflow.service.AndroidUidResolver
import com.iceflow.service.VpnErrorType
import java.io.File

/**
 * Pure-Rust IceCore variant bridge (shipped on the `dual` upgrade channel so
 * existing dual-variant installations update directly in-place).
 */
internal object CoreVariantBridge {
    private const val TUN_IPV4_CIDR = "172.19.0.1/30"
    private const val TUN_IPV6_CIDR = "fdfe:dcba:9876::1/126"

    val variantName: String get() = BuildConfig.CORE_VARIANT
    /** 用户可见的核心名称，与实际运行的核心保持一致。 */
    val coreDisplayName: String get() = "IceCore"
    val coreVersionLabel: String? get() = IceCoreBridge.version()
    /** TUN 转发层标签，用于诊断日志。 */
    val tunLabel: String get() = "IceCore"
    val isReady: Boolean get() = IceCoreBridge.isAvailable
    val stopFailureName: String get() = "IceCore"
    val supportsMieruProtobuf: Boolean get() = IceCoreBridge.isAvailable
    val supportsHotReload: Boolean get() = IceCoreBridge.isAvailable
    val supportsAppLock: Boolean get() = IceCoreBridge.isAvailable
    val supportsLiveConnections: Boolean get() = IceCoreBridge.isAvailable

    fun registerVpnService(service: VpnService?) {
        IceCoreBridge.setVpnService(service)
    }

    fun registerUidResolver(resolver: AndroidUidResolver?) {
        IceCoreBridge.setUidResolver(resolver)
    }

    fun onNetworkChange() {
        IceCoreBridge.onNetworkChange()
    }

    fun connectedProxyAuth(settings: AppSettings, tunnelAuth: Pair<String, String>): Pair<String, String> =
        IceCoreConfigBuilder.connectedProxyAuth(settings, tunnelAuth)

    fun stop() = IceCoreBridge.stop()

    fun stopForReconnect() = stop()

    fun prepareAssets(dir: String) {
        // Clean up obsolete Xray MPH cache files from pre-1.0.0 dual installations.
        runCatching {
            File(dir).listFiles()?.forEach { file ->
                if (file.isFile && (file.name.endsWith(".mph") || file.name.startsWith("mph-"))) {
                    file.delete()
                }
            }
        }
        IceCoreBridge.prepareAssets(dir)
    }

    fun validateRoutingAsset(path: String, name: String) {
        IceCoreBridge.validateAsset(path, name)
    }

    fun normalizeMieruLink(link: String): String = IceCoreBridge.normalizeMieruLink(link)

    fun buildConfig(
        profile: ServerProfile,
        settings: AppSettings,
        includeInbound: Boolean = true,
        store: ServerStore? = null,
        tunnelPort: Int? = null,
        tunnelAuth: Pair<String, String>? = null,
    ): String = IceCoreConfigBuilder.build(profile, settings, includeInbound, store, tunnelPort, tunnelAuth)
        .also { if (includeInbound) IceCoreBridge.validateConfig(it) }

    fun isCoreRunning(): Boolean = IceCoreBridge.isCoreRunning()

    /** Phase 1: start IceCore engine before VpnService establishes TUN. */
    fun start(config: String) = IceCoreBridge.start(config)

    /** Zero-downtime hot reload preserving Android's TUN descriptor. */
    fun reload(config: String, closeExisting: Boolean) = IceCoreBridge.reload(config, closeExisting)

    fun updateAppLocksJson(configJson: String): String = IceCoreBridge.updateAppLocks(configJson)

    fun appLockDiagnosticsJson(): String = IceCoreBridge.appLockDiagnostics()

    fun connectionsSnapshotJson(): String = IceCoreBridge.connectionsSnapshot()

    fun closeConnection(id: String): Boolean = IceCoreBridge.closeConnection(id)

    fun closeConnections(filterKind: String, filterValue: String = ""): String =
        IceCoreBridge.closeConnections(filterKind, filterValue)

    /**
     * Phase 2: attach Android VpnService TUN fd to the running IceCore engine.
     * Borrows [fd] (native calls libc::dup and owns only its duplicate); the service
     * remains the sole owner of the original ParcelFileDescriptor.
     */
    fun attachTun(fd: Int, mtu: Int, proxyUrl: String, settings: AppSettings) {
        IceCoreBridge.attachTun(
            fd = fd,
            mtu = mtu,
            ipv4 = TUN_IPV4_CIDR,
            ipv6 = if (settings.ipv6Enabled) TUN_IPV6_CIDR else "",
            dnsHijack = settings.dnsProxyEnabled,
            overrideDestination = true,
        )
    }

    /** Stops TUN forwarding while leaving the IceCore engine running for fast reconnect. */
    fun stopTun() = IceCoreBridge.stopTun()

    fun isHealthy(): Boolean = IceCoreBridge.isHealthy()

    /** Session cumulative [uplink bytes, downlink bytes], never reset-on-read. */
    fun stats(): LongArray = IceCoreBridge.stats()

    /** Per-outbound cumulative counters formatted identically to XrayStats. */
    fun queryStats(): XrayStats = XrayStats.parse(
        IceCoreBridge.queryStats()
            .replace("outbound>>>DIRECT>>>", "outbound>>>direct>>>")
            .replace("outbound>>>REJECT>>>", "outbound>>>block>>>"),
    )

    /**
     * Stateless delay probe: works even while VPN is connected because IceCore's
     * OutboundRegistry is non-singleton and inherits the registered VpnService protector.
     */
    fun measureDelay(
        profile: ServerProfile,
        settings: AppSettings,
        store: ServerStore?,
        url: String,
        timeoutMs: Long,
    ): Int {
        val config = buildConfig(profile, settings, includeInbound = false, store = store)
        return IceCoreBridge.measureDelay(config, IceCoreConfigBuilder.PROXY_TAG, url, timeoutMs)
    }

    fun probeUdp(
        profile: ServerProfile,
        settings: AppSettings,
        store: ServerStore?,
        dnsHost: String = "1.1.1.1",
        dnsPort: Int = 53,
        timeoutMs: Long = 4_000L,
    ): Int {
        val config = buildConfig(profile, settings, includeInbound = false, store = store)
        return IceCoreBridge.probeUdp(config, IceCoreConfigBuilder.PROXY_TAG, dnsHost, dnsPort, timeoutMs)
    }

    fun failureMessage(type: VpnErrorType, language: AppLanguage): String? = null

    fun shortLabel(type: VpnErrorType, language: AppLanguage): String? = null
}
