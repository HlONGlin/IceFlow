package com.iceflow.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.iceflow.IceFlowApp
import com.iceflow.MainActivity
import com.iceflow.R
import com.iceflow.core.CoreVariantBridge
import com.iceflow.data.model.AppSettings
import com.iceflow.data.model.ServerStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlin.math.min
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import java.net.InetAddress
import java.net.ServerSocket

/**
 * VPN 前台服务。
 *
 * 核心启动与 TUN 交接委托给 flavor bridge；dual 保持 Xray → 建立 TUN → Rust 的顺序。
 * 服务持有并关闭原始 TUN fd，bridge 仅借用；本应用出站排除规则保持不变。
 */
class IceFlowVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.iceflow.action.START"
        const val ACTION_STOP = "com.iceflow.action.STOP"
        const val ACTION_SWITCH = "com.iceflow.action.SWITCH"
        const val ACTION_RETRY = "com.iceflow.action.RETRY"
        const val CHANNEL_ID = "vpn"

        private const val TAG = "IceFlowVpnService"
        private const val NOTIFICATION_ID = 1
        private const val TUN_ADDRESS_V4 = "172.19.0.1"
        private const val TUN_ADDRESS_V6 = "fdfe:dcba:9876::1"
    }

    private sealed interface Command {
        data object Start : Command
        data class Stop(val startId: Int? = null) : Command
        data class Switch(val force: Boolean = false) : Command
        data object CoreFailed : Command
        /** 用户在"等待网络恢复"时手动点击重试 */
        data object RetryNow : Command
        data class Retry(val generation: Long) : Command
        data class Available(val network: Network) : Command
        data class Lost(val network: Network) : Command
    }

    private data class ConnectionConfiguration(val serverId: String?, val settings: AppSettings, val config: String?) {
        fun matches(other: ConnectionConfiguration): Boolean =
            serverId == other.serverId && settings.hasSameConnection(other.settings) && config == other.config
    }

    // A single consumer also serializes commands across retry delays.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val operationLock = Any()
    private var tun: ParcelFileDescriptor? = null
    private var statsJob: Job? = null
    private var retryJob: Job? = null
    private val desiredController = DesiredRunningController()
    private val desiredRunning: Boolean get() = desiredController.desiredRunning
    private var activeServerId: String? = null
    // 缓存当前连接的 tunnel 配置，用于复用 xray 时保持一致
    private var activeTunnelPort: Int = 0
    private var activeTunnelUser: String = ""
    private var activeTunnelPass: String = ""
    // 当前运行中核心实际应用的配置；仅在配置一致时才允许复用，防止沿用旧配置
    @Volatile private var activeCoreConfig: String? = null
    private var activeConfiguration: ConnectionConfiguration? = null
    private var activeTunSignature: TunCaptureSignature? = null
    private var activeRoutingKey: String? = null
    private var uidResolver: AndroidUidResolver? = null
    private var persistedUp = 0L
    private var persistedDown = 0L
    private var persistedAt = 0L
    @Volatile private var destroyed = false
    private var activeDefaultNetwork: Network? = null
    private var networkCallbackRegistered = false
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { commands.trySend(Command.Available(network)) }
        override fun onLost(network: Network) { commands.trySend(Command.Lost(network)) }
    }

    private fun hasUnderlyingNetwork(): Boolean {
        if (activeDefaultNetwork != null) return true
        val network = connectivity.activeNetwork ?: return false
        val capabilities = connectivity.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }

    @OptIn(FlowPreview::class)
    override fun onCreate() {
        super.onCreate()
        CoreVariantBridge.registerVpnService(this)
        uidResolver = AndroidUidResolver(this).also { CoreVariantBridge.registerUidResolver(it) }
        Log.i(TAG, "[TIMING] service.onCreate")
        AppLog.write(this, "INFO", "[计时] service.onCreate")
        scope.launch {
            for (command in commands) synchronized(operationLock) {
                if (!destroyed) handle(command)
            }
        }
        scope.launch {
            val container = (application as IceFlowApp).container
            combine(container.settings.settings, container.servers.store) { settings, store ->
                connectionConfiguration(settings, store)
            }
                .distinctUntilChanged(ConnectionConfiguration::matches)
                // 配置变更时快速重连：debounce 从 400ms 降至 150ms，减少等待时间
                .debounce(150)
                .collect { commands.send(Command.Switch()) }
        }
        runCatching { connectivity.registerDefaultNetworkCallback(networkCallback) }
            .onSuccess { networkCallbackRegistered = true }
            .onFailure { AppLog.write(this, "WARN", "无法监听默认网络变化：${it.message}") }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "[TIMING] service.onStartCommand action=${intent?.action}")
        AppLog.write(this, "INFO", "[计时] service.onStartCommand action=${intent?.action}")
        val requestedAction = intent?.action
        val startedAsForeground = requestedAction == ACTION_START || requestedAction == null
        if (startedAsForeground) {
            // Android 8+ 严格契约：通过 startForegroundService 启动后，无论后续是否提前返回，
            // 必须先满足 startForeground()，杜绝 ForegroundServiceDidNotStartInTimeException。
            val connected = VpnController.state.value as? VpnState.Connected
            val text = if (connected != null) getString(R.string.notification_connected, connected.serverName)
            else getString(R.string.notification_connecting)
            startForegroundCompat(buildNotification(text))
        }
        val command = when (requestedAction) {
            ACTION_STOP -> Command.Stop(startId)
            ACTION_START, null -> Command.Start
            ACTION_SWITCH -> Command.Switch(force = true)
            ACTION_RETRY -> Command.RetryNow
            else -> Command.Start
        }
        if (command !is Command.Stop && !VpnController.canStartConnection()) {
            if (startedAsForeground) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }
        if (!startedAsForeground && command !is Command.Stop) {
            val connected = VpnController.state.value as? VpnState.Connected
            val text = if (connected != null) getString(R.string.notification_connected, connected.serverName)
            else getString(R.string.notification_connecting)
            startForegroundCompat(buildNotification(text))
        }
        commands.trySend(command)
        return if (command is Command.Stop) START_NOT_STICKY else START_STICKY
    }

    override fun onRevoke() {
        commands.trySend(Command.Stop())
    }

    override fun onDestroy() {
        destroyed = true
        if (networkCallbackRegistered) runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        commands.close()
        scope.cancel()
        synchronized(operationLock) {
            desiredController.userStop()
            val primaryError = (VpnController.state.value as? VpnState.Error)?.presentation?.type
            val release = releaseResources(closeTun = true, stopXray = true)
            if (!release.succeeded) {
                AppLog.write(this, "ERROR", "VPN resource cleanup failed: ${release.failures.joinToString()}")
            }
            val error = VpnFailurePolicy.afterCleanup(primaryError, release.succeeded)
            if (error == null) VpnController.setState(VpnState.Idle) else publishError(error)
        }
        uidResolver?.clearCache()
        uidResolver = null
        CoreVariantBridge.registerUidResolver(null)
        CoreVariantBridge.registerVpnService(null)
        AppLog.flushSync()
        super.onDestroy()
    }

    private fun handle(command: Command) {
        if (command !is Command.Stop && !VpnController.canStartConnection()) return
        Log.i(TAG, "[CMD] $command desiredRunning=$desiredRunning state=${VpnController.state.value.javaClass.simpleName}")
        AppLog.write(this, "INFO", "[CMD] $command desiredRunning=$desiredRunning")
        when (command) {
            is Command.Stop -> stopVpn(command.startId)
            Command.Start -> {
                if (desiredRunning && VpnController.state.value is VpnState.Connected) return
                VpnErrorNotifier.dismiss(this)
                desiredController.userConnect()
                retryJob?.cancel()
                retryJob = null
                startVpn()
            }
            is Command.Switch -> if (desiredController.shouldReconnectForConfigurationChange(VpnController.state.value)) {
                handleConfigurationSwitch(command.force)
            }
            Command.RetryNow -> if (desiredController.manualRetry(VpnController.state.value)) {
                // 用户手动重试：立即尝试，不再等待退避计时器
                retryJob?.cancel()
                retryJob = null
                val container = (application as IceFlowApp).container
                val sameNode = container.servers.selected?.id == activeServerId
                releaseResources(closeTun = false, stopXray = !sameNode)
                startVpn()
            }
            is Command.Retry -> if (desiredController.acceptsRetryToken(command.generation)) {
                // 自动重试时尝试复用 xray-core（节点未变的情况）
                val container = (application as IceFlowApp).container
                val sameNode = container.servers.selected?.id == activeServerId
                releaseResources(closeTun = false, stopXray = !sameNode)
                startVpn()
            }
            Command.CoreFailed -> if (desiredRunning && VpnController.state.value is VpnState.Connected) {
                AppLog.write(this, "ERROR", "流量核心已退出，正在恢复连接")
                // 核心崩溃时必须完全清理，不能复用
                releaseResources(closeTun = false, stopXray = true)
                scheduleRetry()
            }
            is Command.Available -> {
                val previous = activeDefaultNetwork
                activeDefaultNetwork = command.network
                if (!desiredRunning) return
                // 首次注册回调上报当前已连接的默认网络时，不拆毁刚建立的隧道。
                if (previous == null && VpnController.state.value is VpnState.Connected) return
                if (previous == command.network) return
                resetRetry()
                runCatching { CoreVariantBridge.onNetworkChange() }
                if (VpnController.state.value == VpnState.WaitingNetwork || !CoreVariantBridge.isHealthy()) {
                    val container = (application as IceFlowApp).container
                    val sameNode = container.servers.selected?.id == activeServerId
                    releaseResources(closeTun = false, stopXray = !sameNode)
                    scheduleRetry(100)
                }
            }
            is Command.Lost -> {
                if (activeDefaultNetwork != command.network) return
                activeDefaultNetwork = null
                if (!desiredRunning) return
                resetRetry()
                runCatching { CoreVariantBridge.onNetworkChange() }
                if (hasUnderlyingNetwork()) {
                    scheduleRetry(150)
                } else {
                    val container = (application as IceFlowApp).container
                    val sameNode = container.servers.selected?.id == activeServerId
                    releaseResources(closeTun = false, stopXray = !sameNode)
                    VpnController.setState(VpnState.WaitingNetwork)
                    updateNotification("等待网络恢复")
                }
            }
        }
    }

    private fun resetRetry() {
        desiredController.invalidateRetries()
        retryJob?.cancel()
        retryJob = null
    }

    private fun connectionConfiguration(settings: AppSettings, store: ServerStore): ConnectionConfiguration {
        val container = (application as IceFlowApp).container
        val effective = settings.effectiveSettings()
        val runtimeSettings = effective.copy(
            expandedRemoteRules = container.routingRuleSets.loadEnabled(effective.remoteRuleSets),
        )
        val profile = store.selected
        val config = runCatching {
            profile?.let { CoreVariantBridge.buildConfig(it, runtimeSettings, includeInbound = false, store = store) }
        }.getOrElse { "invalid:${it.message}" }
        return ConnectionConfiguration(profile?.id, runtimeSettings, config)
    }

    private fun scheduleRetry(delayMs: Long? = null) {
        if (!desiredRunning || destroyed) return
        if (delayMs == null && desiredController.retryExhausted(5)) {
            val errorType = if (!hasUnderlyingNetwork()) VpnErrorType.NETWORK_UNAVAILABLE else VpnErrorType.RETRIES_EXHAUSTED
            desiredController.terminateWithCleanup(
                cleanup = {
                    retryJob?.cancel()
                    retryJob = null
                    releaseResources(closeTun = true, stopXray = true)
                },
                publishError = { release ->
                    if (!release.succeeded) {
                        AppLog.write(this, "ERROR", "Retry exhaustion cleanup failed: ${release.failures.joinToString()}")
                    }
                    publishError(requireNotNull(VpnFailurePolicy.afterCleanup(errorType, release.succeeded)))
                },
            )
            return
        }
        // 优化重试策略：200ms / 500ms / 1s / 2s / 3s，总计不超过 7 秒
        // 早期失败往往是瞬时问题（网络切换、DNS 波动），快速重试可以大幅降低感知耗时
        val waitMs = delayMs ?: when (desiredController.nextRetryDelayIndex()) {
            0 -> 200L   // 第一次重试立即进行
            1 -> 500L   // 第二次稍作等待
            2 -> 1000L  // 第三次 1 秒
            3 -> 2000L  // 第四次 2 秒
            else -> 3000L // 最后一次 3 秒
        }
        val expectedGeneration = desiredController.issueRetryToken()
        retryJob?.cancel()
        // 底层网络还没回来时，明确告诉界面"在等网络"，而不是显示"正在连接"。
        if (!hasUnderlyingNetwork()) {
            VpnController.setState(VpnState.WaitingNetwork)
            updateNotification("等待网络恢复")
        } else {
            VpnController.setState(VpnState.Connecting)
            updateNotification("正在恢复连接")
        }
        retryJob = scope.launch {
            delay(waitMs)
            commands.send(Command.Retry(expectedGeneration))
        }
    }

    private fun startVpn() {
        if (!desiredRunning || destroyed) return
        val hasUnderlyingNetworkAtStart = hasUnderlyingNetwork()
        val t0 = SystemClock.elapsedRealtime()
        fun mark(stage: String) {
            val dt = SystemClock.elapsedRealtime() - t0
            AppLog.write(this, "INFO", "[计时] $stage: ${dt}ms")
            Log.i(TAG, "[TIMING] $stage: ${dt}ms")
        }
        startForegroundCompat(buildNotification(getString(R.string.notification_connecting)))
        VpnController.setState(VpnState.Connecting)
        AppLog.write(this, "INFO", "开始连接 VPN")
        mark("foreground")

        val container = (application as IceFlowApp).container
        val store = container.servers.store.value
        val profile = store.selected ?: return fail(VpnErrorType.CONFIGURATION_OR_SUBSCRIPTION)
        val settings = container.settings.settings.value
        if (!CoreVariantBridge.isReady) return fail(VpnErrorType.CORE_START_FAILED)

        var failureType = VpnErrorType.CONFIGURATION_OR_SUBSCRIPTION
        try {
            settings.validate()
            AppLog.write(this, "INFO", "准备连接节点：${profile.name} [${profile.protocol.label}] ${profile.address}:${profile.port}")
            container.routingResources.prepare()
            mark("routingResources.prepare")
            val appProxyMode = if (settings.appRoutingEnabled) settings.appProxyMode else settings.proxyAppsOnly
            AppLog.write(this, "INFO", "代理方案：${CoreVariantBridge.coreDisplayName} 核心 + TUN 转发，DNS=${settings.dnsServers.joinToString(",")}, IPv6=${settings.ipv6Enabled}, MTU=${settings.tunMtu}, 分应用代理=$appProxyMode")
            if (settings.bypassApps.isNotEmpty()) AppLog.write(this, "INFO", "应用策略包数量：${settings.bypassApps.size}")
            CoreVariantBridge.prepareAssets(filesDir.absolutePath)
            mark("validate+readSettings")

            // 快速重连优化：核心在运行、节点未变且配置一致时才复用
            val coreAlreadyRunning = CoreVariantBridge.isCoreRunning() && profile.id == activeServerId
            val tunnelPort: Int
            val tunnelUser: String
            val tunnelPass: String

            if (coreAlreadyRunning && activeTunnelPort > 0) {
                // 复用已有配置
                tunnelPort = activeTunnelPort
                tunnelUser = activeTunnelUser
                tunnelPass = activeTunnelPass
                mark("config.reuse")
            } else {
                // 生成新配置
                tunnelPort = generateSequence {
                    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
                }.first { !settings.socksEnabled || it != settings.socksPort }
                tunnelUser = java.util.UUID.randomUUID().toString().take(16)
                tunnelPass = java.util.UUID.randomUUID().toString()
                mark("config.generate")
            }

            val tunnelAuth = tunnelUser to tunnelPass

            failureType = VpnErrorType.CONFIGURATION_OR_SUBSCRIPTION
            val configuration = connectionConfiguration(settings, store)
            val cfg = CoreVariantBridge.buildConfig(
                profile, configuration.settings,
                store = store,
                tunnelPort = tunnelPort,
                tunnelAuth = tunnelAuth
            )
            mark("buildConfig")

            if (!CoreReusePolicy.shouldReuse(coreAlreadyRunning, activeTunnelPort > 0, activeCoreConfig, cfg)) {
                if (coreAlreadyRunning) {
                    // 配置已变化（如公共 SOCKS 端口/认证），必须停止并按新配置重启核心
                    AppLog.write(this, "INFO", "连接配置已变化，重启 ${CoreVariantBridge.coreDisplayName} 核心以应用新配置")
                    runCatching { CoreVariantBridge.stopForReconnect() }
                        .onFailure { Log.w(TAG, "core stop on config change: $it") }
                    CoreVariantBridge.stopTun()
                }
                failureType = VpnErrorType.CORE_START_FAILED
                CoreVariantBridge.start(cfg)
                mark("core.start")
                // 保存配置供后续复用
                activeTunnelPort = tunnelPort
                activeTunnelUser = tunnelUser
                activeTunnelPass = tunnelPass
                activeCoreConfig = cfg
            } else {
                mark("core.reuse (already running)")
                AppLog.write(this, "INFO", "复用已运行的 ${CoreVariantBridge.coreDisplayName} 进程")
            }

            failureType = VpnErrorType.CONFIGURATION_OR_SUBSCRIPTION
            val tunDnsIps = VpnConfigDiff.extractTunDnsIps(settings.dnsServers, settings.ipv6Enabled)
            val builder = Builder()
                .setSession(profile.name)
                .setMtu(settings.tunMtu)
                .addAddress(TUN_ADDRESS_V4, 30)
                .addRoute("0.0.0.0", 0)
                // 同时接管 IPv6，防止 IPv6 流量绕过隧道泄漏
            tunDnsIps.forEach { builder.addDnsServer(it) }
            if (settings.ipv6Enabled) {
                builder.addAddress(TUN_ADDRESS_V6, 126).addRoute("::", 0)
            }
            val lockedPackages = VpnConfigDiff.lockedPackagesOf(settings)
            if ((settings.appRoutingEnabled || settings.proxyAppsOnly) && appProxyMode) {
                val installed = packageManager.getInstalledApplications(0).map { it.packageName }.toSet()
                // 受应用锁控制的应用必须进入 VPN TUN，内核才具备拦截与策略执行能力。
                val allowed = (settings.bypassApps + lockedPackages)
                    .filter { it != packageName && it in installed }
                    .distinct()
                require(allowed.isNotEmpty()) { "分应用代理模式下请至少选择一个已安装的应用" }
                allowed.forEach { builder.addAllowedApplication(it) }
            } else {
                builder.addDisallowedApplication(packageName)
                if (settings.appRoutingEnabled) settings.bypassApps
                    .filter { it != packageName && it !in lockedPackages }
                    .forEach { runCatching { builder.addDisallowedApplication(it) } }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)

            mark("vpnBuilder.prepare")
            failureType = VpnErrorType.VPN_AUTHORIZATION_DENIED
            val pfd = builder.establish() ?: throw IllegalStateException("VPN authorization unavailable")
            mark("vpn.establish")
            failureType = VpnErrorType.CORE_START_FAILED
            val previousTun = tun
            tun = pfd
            previousTun?.close()

            CoreVariantBridge.attachTun(
                fd = pfd.fd,
                mtu = settings.tunMtu,
                proxyUrl = "socks5://$tunnelUser:$tunnelPass@127.0.0.1:$tunnelPort",
                settings = settings,
            )
            mark("tun.startTun")

            if (destroyed) { releaseResources(closeTun = true, stopXray = true); return }
            activeServerId = profile.id
            activeConfiguration = configuration
            activeTunSignature = VpnConfigDiff.tunSignature(settings)
            activeRoutingKey = VpnConfigDiff.routingKey(configuration.settings, store)
            persistedUp = 0
            persistedDown = 0
            persistedAt = SystemClock.elapsedRealtime()
            val (connectedUser, connectedPass) = CoreVariantBridge.connectedProxyAuth(settings, tunnelUser to tunnelPass)
            val connectedState = VpnState.Connected(profile.name, System.currentTimeMillis(), tunnelPort, connectedUser, connectedPass, profile.id)
            val nextState = VpnNetworkPolicy.stateAfterStartup(connectedState, hasUnderlyingNetworkAtStart)
            VpnController.setState(nextState)
            if (nextState is VpnState.Connected) {
                getSystemService(NotificationManager::class.java).notify(
                    NOTIFICATION_ID,
                    buildNotification(getString(R.string.notification_connected, profile.name)),
                )
                statsJob = scope.launch { statsLoop() }
            } else {
                updateNotification("等待网络恢复")
            }
            Log.i(TAG, "VPN started: ${profile.name}")
            AppLog.write(this, "INFO", "VPN 已连接: ${profile.name}")
            // 端到端感知耗时：从用户点击「连接」到此刻（含调度、xray 启动、TUN 建立）
            val clickedAt = VpnController.clickAt
            if (clickedAt > 0) {
                val total = SystemClock.elapsedRealtime() - clickedAt
                Log.i(TAG, "[TIMING] end-to-end from click: ${total}ms")
                AppLog.write(this, "INFO", "[计时] 点击→已连接：$total ms")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "start failed", t)
            AppLog.write(this, "ERROR", "VPN 连接失败：${t.message}")
            releaseResources(closeTun = false, stopXray = true)
            val classifiedFailure = if (failureType == VpnErrorType.CORE_START_FAILED && !hasUnderlyingNetwork()) {
                VpnErrorType.NETWORK_UNAVAILABLE
            } else failureType
            if (tun == null || classifiedFailure == VpnErrorType.CONFIGURATION_OR_SUBSCRIPTION || classifiedFailure == VpnErrorType.VPN_AUTHORIZATION_DENIED) {
                fail(classifiedFailure)
            } else scheduleRetry()
        }
    }

    private fun stopVpn(startId: Int? = null) {
        desiredController.userStop()
        resetRetry()
        VpnController.setState(VpnState.Stopping)
        updateNotification("正在断开…")
        val release = releaseResources(closeTun = true, stopXray = true)
        if (!release.succeeded) {
            AppLog.write(this, "ERROR", "VPN stop cleanup failed: ${release.failures.joinToString()}")
        }
        val error = VpnFailurePolicy.afterCleanup(primaryError = null, cleanupSucceeded = release.succeeded)
        if (error == null) VpnController.setState(VpnState.Idle) else publishError(error)
        if (release.succeeded) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (startId == null) stopSelf() else stopSelf(startId)
    }

    private fun fail(type: VpnErrorType) {
        resetRetry()
        desiredController.terminateWithCleanup(
            cleanup = { releaseResources(closeTun = true, stopXray = true) },
            publishError = { result ->
                if (!result.succeeded) {
                    AppLog.write(this, "ERROR", "VPN startup cleanup failed: ${result.failures.joinToString()}")
                }
                publishError(requireNotNull(VpnFailurePolicy.afterCleanup(type, result.succeeded)))
            },
        )
        AppLog.write(this, "ERROR", "VPN startup failed: $type")
        stopSelf()
    }

    private fun publishError(type: VpnErrorType) {
        val language = com.iceflow.data.model.AppLanguage.fromTag(
            (application as IceFlowApp).container.settings.settings.value.language,
        )
        val presentation = VpnErrorCatalog.presentation(type, language)
        VpnController.setState(VpnState.Error(presentation))
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        VpnErrorNotifier.show(this, presentation)
    }

    /** 释放顺序：统计 → tun2proxy（不持有 fd）→ xray-core → 关闭 TUN fd。
     *  @param closeTun 是否关闭 TUN，重连场景保持 TUN 可减少延迟
     *  @param stopXray 是否停止 xray-core，重连时如果节点未变可以复用
     */
    private fun releaseResources(closeTun: Boolean = true, stopXray: Boolean = true): ResourceReleaseResult {
        val startedAt = SystemClock.elapsedRealtime()
        VpnController.setState(VpnState.Stopping)
        val requestId = VpnController.beginResourceRelease()
        val failures = mutableListOf<String>()
        statsJob?.cancel()
        statsJob = null
        runCatching { persistTraffic(force = true) }
            .onFailure { failures += "Persist traffic: ${it.message}"; Log.w(TAG, "persist traffic: $it") }
        val trafficSavedAt = SystemClock.elapsedRealtime()
        runCatching { CoreVariantBridge.stopTun() }.onFailure {
            failures += "${CoreVariantBridge.tunLabel} stopTun: ${it.message}"
            Log.w(TAG, "stopTun: $it")
        }
        val forwardingStoppedAt = SystemClock.elapsedRealtime()
        if (stopXray) {
            activeServerId = null
            activeConfiguration = null
            activeTunSignature = null
            activeRoutingKey = null
            activeTunnelPort = 0
            activeTunnelUser = ""
            activeTunnelPass = ""
            activeCoreConfig = null
            val stopFailureName = CoreVariantBridge.stopFailureName
            runCatching {
                if (closeTun) CoreVariantBridge.stop() else CoreVariantBridge.stopForReconnect()
            }.onFailure {
                failures += "$stopFailureName stop: ${it.message}"
                Log.w(TAG, "${stopFailureName.lowercase()} stop: $it")
            }
        }
        if (closeTun) {
            runCatching { tun?.close() }.onFailure { failures += "TUN close: ${it.message}" }
            tun = null
        }
        VpnController.setTraffic(TrafficSnapshot())
        val result = ResourceReleaseResult(requestId, failures.toList())
        VpnController.completeResourceRelease(requestId, result.failures)
        val finishedAt = SystemClock.elapsedRealtime()
        Log.i(TAG, "[TIMING] releaseResources closeTun=$closeTun stopCore=$stopXray: ${finishedAt - startedAt}ms " +
            "(traffic=${trafficSavedAt - startedAt}ms forwarding=${forwardingStoppedAt - trafficSavedAt}ms remaining=${finishedAt - forwardingStoppedAt}ms)")
        return result
    }
    private suspend fun statsLoop() {
        val initial = CoreVariantBridge.stats()
        val sampler = TrafficSampler(initial[0], initial[1], SystemClock.elapsedRealtime())
        while (true) {
            delay(1000)
            synchronized(operationLock) {
                if (!CoreVariantBridge.isHealthy()) {
                    commands.trySend(Command.CoreFailed)
                    return
                }
                val stats = CoreVariantBridge.stats()

                // 查询核心详细统计
                val xrayStats = runCatching {
                    CoreVariantBridge.queryStats()
                }.getOrNull()

                val byOutbound = xrayStats?.let { xs ->
                    buildMap {
                        xs.outboundUplink.keys.union(xs.outboundDownlink.keys).forEach { tag ->
                            val up = xs.outboundUplink[tag] ?: 0
                            val down = xs.outboundDownlink[tag] ?: 0
                            put(tag, up to down)
                        }
                    }
                } ?: emptyMap()

                VpnController.setTraffic(
                    sampler.sample(stats[0], stats[1], SystemClock.elapsedRealtime())
                        .copy(byOutbound = byOutbound)
                )
                persistTraffic()
                val session = VpnController.state.value as? VpnState.Connected
                if (session != null && System.currentTimeMillis() - session.since >= 30_000) desiredController.markConnected()
            }
        }
    }

    private fun persistTraffic(force: Boolean = false) {
        val id = activeServerId ?: return
        if (!force && SystemClock.elapsedRealtime() - persistedAt < 30_000) return
        runCatching {
            // 优先使用按出站拆分的 proxy 流量，避免把 DIRECT / REJECT 流量计入代理节点。
            val proxyStats = runCatching { CoreVariantBridge.queryStats() }.getOrNull()
            val totalUp: Long
            val totalDown: Long
            if (proxyStats != null && (proxyStats.outboundUplink.containsKey("proxy") || proxyStats.outboundDownlink.containsKey("proxy"))) {
                totalUp = proxyStats.outboundUplink["proxy"] ?: 0L
                totalDown = proxyStats.outboundDownlink["proxy"] ?: 0L
            } else {
                val stats = CoreVariantBridge.stats()
                totalUp = stats[0]
                totalDown = stats[1]
            }
            val up = (totalUp - persistedUp).coerceAtLeast(0)
            val down = (totalDown - persistedDown).coerceAtLeast(0)
            val servers = (application as IceFlowApp).container.servers
            if (up > 0 || down > 0) servers.addTraffic(id, up, down)
            if (force) servers.flushTrafficBuffer()
            persistedUp = totalUp
            persistedDown = totalDown
            persistedAt = SystemClock.elapsedRealtime()
        }.onFailure { AppLog.write(this, "WARN", "流量统计保存失败：${it.message}") }
    }

    private fun handleConfigurationSwitch(force: Boolean) {
        val container = (application as IceFlowApp).container
        val store = container.servers.store.value
        val settings = container.settings.settings.value
        val nextConfiguration = connectionConfiguration(settings, store)
        if (!force && activeConfiguration?.matches(nextConfiguration) == true) return
        resetRetry()

        val profile = store.selected
        val nextTun = VpnConfigDiff.tunSignature(settings)
        val nextRoutingKey = VpnConfigDiff.routingKey(nextConfiguration.settings, store)
        val canTryHotReload = profile != null &&
            CoreVariantBridge.supportsHotReload &&
            CoreVariantBridge.isHealthy() &&
            activeTunnelPort > 0 &&
            tun != null

        if (canTryHotReload) {
            val hotResult = runCatching {
                val cfg = CoreVariantBridge.buildConfig(
                    profile!!,
                    nextConfiguration.settings,
                    store = store,
                    tunnelPort = activeTunnelPort,
                    tunnelAuth = activeTunnelUser to activeTunnelPass,
                )
                val action = VpnConfigDiff.classify(
                    previousTun = activeTunSignature,
                    nextTun = nextTun,
                    previousCoreConfig = activeCoreConfig,
                    nextCoreConfig = cfg,
                    previousServerId = activeServerId,
                    nextServerId = profile.id,
                    previousRoutingKey = activeRoutingKey,
                    nextRoutingKey = nextRoutingKey,
                    supportsHotReload = true,
                    closeExistingHint = settings.appLock.enabled && settings.appLock.closeConnections &&
                        activeConfiguration?.settings?.appLock != settings.appLock,
                )
                when (action) {
                    ReloadAction.NONE -> true
                    ReloadAction.HOT_RELOAD_KEEP_CONNECTIONS, ReloadAction.HOT_RELOAD_CLOSE_CONNECTIONS -> {
                        persistTraffic(force = true)
                        CoreVariantBridge.reload(cfg, closeExisting = action == ReloadAction.HOT_RELOAD_CLOSE_CONNECTIONS)
                        activeCoreConfig = cfg
                        activeConfiguration = nextConfiguration
                        activeRoutingKey = nextRoutingKey
                        if (activeServerId != profile.id) {
                            activeServerId = profile.id
                            persistedUp = 0
                            persistedDown = 0
                            persistedAt = SystemClock.elapsedRealtime()
                        }
                        val (connectedUser, connectedPass) = CoreVariantBridge.connectedProxyAuth(
                            settings,
                            activeTunnelUser to activeTunnelPass,
                        )
                        val connectedState = VpnState.Connected(
                            profile.name,
                            System.currentTimeMillis(),
                            activeTunnelPort,
                            connectedUser,
                            connectedPass,
                            profile.id,
                        )
                        VpnController.setState(connectedState)
                        updateNotification(getString(R.string.notification_connected, profile.name))
                        AppLog.write(this, "INFO", "零断流热重载完成：${profile.name} (closeExisting=${action == ReloadAction.HOT_RELOAD_CLOSE_CONNECTIONS})")
                        true
                    }
                    ReloadAction.REBUILD_TUN_AND_CORE -> false
                }
            }.onFailure {
                AppLog.write(this, "WARN", "热重载回退为完整重建：${it.message}")
            }.getOrDefault(false)
            if (hotResult) return
        }

        val sameNode = profile?.id == activeServerId
        releaseResources(closeTun = false, stopXray = !sameNode)
        startVpn()
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val entryPoint = VpnEntryPoint.NOTIFICATION
        val state = VpnController.state.value
        val primary = VpnEntryPolicy.primary(state, entryPoint)
        val secondary = VpnEntryPolicy.secondary(state, entryPoint)
        fun pendingAction(operation: VpnUserOperation, requestCode: Int): PendingIntent = PendingIntent.getService(
            this,
            requestCode,
            Intent(this, IceFlowVpnService::class.java).setAction(
                when (operation) {
                    VpnUserOperation.CONNECT -> ACTION_START
                    VpnUserOperation.CANCEL, VpnUserOperation.STOP -> ACTION_STOP
                    VpnUserOperation.RETRY -> ACTION_RETRY
                    VpnUserOperation.IGNORE -> ACTION_STOP
                },
            ),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (primary != VpnUserOperation.IGNORE) {
            val label = when (primary) {
                VpnUserOperation.CONNECT -> getString(R.string.notification_connect)
                VpnUserOperation.CANCEL -> getString(R.string.notification_cancel)
                VpnUserOperation.RETRY -> getString(R.string.notification_retry)
                VpnUserOperation.STOP -> getString(R.string.notification_disconnect)
                VpnUserOperation.IGNORE -> ""
            }
            builder.addAction(0, label, pendingAction(primary, 1))
        }
        if (secondary != null) builder.addAction(0, getString(R.string.notification_disconnect), pendingAction(secondary, 2))
        return builder.build()
    }

    private fun startForegroundCompat(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }
}
