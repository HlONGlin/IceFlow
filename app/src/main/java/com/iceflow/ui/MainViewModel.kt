package com.iceflow.ui

import android.app.Application
import com.iceflow.BuildConfig
import com.iceflow.IceFlowApp
import com.iceflow.core.RustBridge
import com.iceflow.core.ConnectionProbe
import com.iceflow.core.CoreVariantBridge
import com.iceflow.core.XrayBridge
import com.iceflow.data.BackupCodec
import com.iceflow.data.BoundedTextReader
import com.iceflow.data.DeepLinkError
import com.iceflow.data.DeepLinkRequest
import com.iceflow.service.VpnState
import com.iceflow.data.ShareLinkParser
import com.iceflow.data.UpdateChecker
import com.iceflow.data.model.AppLanguage
import com.iceflow.i18n.stringsOf
import com.iceflow.data.UpdateInfo
import com.iceflow.data.model.AppSettings
import com.iceflow.data.model.GroupConfiguration
import com.iceflow.data.model.GroupSort
import com.iceflow.data.model.ServerProfile
import com.iceflow.data.repository.SubscriptionFetcher
import com.iceflow.service.VpnController
import com.iceflow.service.SubscriptionScheduler
import com.iceflow.service.RemoteRuleSetScheduler
import com.iceflow.service.AppLog
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

data class ConnectionTestState(val testing: Boolean = false, val latencyMs: Int? = null)
internal data class NodeTestState(
    val serverId: String? = null,
    val name: String = "",
    val testing: Boolean = false,
    val latencyMs: Int? = null,
    val failure: NodeTestFailure? = null,
)
data class BulkTestState(val testing: Boolean = false, val nodes: List<ServerProfile> = emptyList(), val currentId: String? = null, val completed: Int = 0, val results: Map<String, Int> = emptyMap())

/** 单个订阅的加载状态，用于添加订阅时的预览流程。 */
sealed interface SubscriptionLoadState {
    data object Idle : SubscriptionLoadState
    data object Loading : SubscriptionLoadState
    data class Preview(val name: String, val servers: List<ServerProfile>) : SubscriptionLoadState
    data class Failure(val message: String) : SubscriptionLoadState
}

/** 深链接/分享导入的待确认内容。确认前不落库、不连接。 */
sealed interface DeepLinkPrompt {
    /** [existingName] 不为 null 表示已存在相同地址的订阅，只提示、不重复添加。 */
    data class Subscription(val url: String, val name: String?, val existingName: String?) : DeepLinkPrompt

    /** 分享文本 / 配置文件解析出的节点摘要。 */
    data class Nodes(val count: Int, val summary: List<String>, val request: DeepLinkRequest.ImportText) : DeepLinkPrompt
}

/** 检查更新的界面状态。 */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class Available(val info: UpdateInfo) : UpdateState
    data class UpToDate(val version: String) : UpdateState
    data class Failed(val message: String) : UpdateState
}

/** 订阅预览的完整内容，确认后写入仓库。 */
data class SubscriptionPreview(
    val name: String,
    val url: String,
    val servers: List<ServerProfile>,
    val userInfo: String?,
    val downloadedBytes: Long,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val container = (app as IceFlowApp).container

    /** 按当前界面语言格式化的文案，用于非 Composable 环境下的提示。 */
    private fun s(key: String, vararg args: Any?): String =
        stringsOf(AppLanguage.fromTag(settings.value.language)).format(key, *args)

    val vpnState = VpnController.state
    val traffic = VpnController.traffic
    val store = container.servers.store
    val settings: StateFlow<AppSettings> = container.settings.settings
    val routingResources get() = container.routingResources
    val routingRuleSets get() = container.routingRuleSets
    val recoveryMessage get() = container.servers.recoveryMessage

    private val _testing = MutableStateFlow(false)
    val testing: StateFlow<Boolean> = _testing.asStateFlow()
    private val _nodeTest = MutableStateFlow(NodeTestState())
    internal val nodeTest: StateFlow<NodeTestState> = _nodeTest.asStateFlow()
    private val _bulkTest = MutableStateFlow(BulkTestState())
    val bulkTest: StateFlow<BulkTestState> = _bulkTest.asStateFlow()
    private val _refreshingSubscriptions = MutableStateFlow(false)
    val refreshingSubscriptions = _refreshingSubscriptions.asStateFlow()
    /** 正在刷新的订阅分组 ID，用于卡牌上的独立加载指示。 */
    private val _refreshingGroupIds = MutableStateFlow<Set<String>>(emptySet())
    val refreshingGroupIds = _refreshingGroupIds.asStateFlow()
    /** 添加订阅时的加载与预览状态。 */
    private val _subscriptionLoad = MutableStateFlow<SubscriptionLoadState>(SubscriptionLoadState.Idle)
    val subscriptionLoad = _subscriptionLoad.asStateFlow()
    /** 预览阶段的原始数据，确认后写入仓库。 */
    private var pendingPreview: SubscriptionPreview? = null
    /** 外部深链接/分享导入的待确认请求，用户确认前不产生任何写入。 */
    private val _deepLinkPrompt = MutableStateFlow<DeepLinkPrompt?>(null)
    val deepLinkPrompt = _deepLinkPrompt.asStateFlow()

    private val publicIpLookup = PublicIpLookup { failure ->
        android.util.Log.w("PublicIpLookup", "Public IP lookup failed", failure)
        AppLog.write(getApplication(), "WARN", "Public IP lookup failed: " + failure.stackTraceToString())
    }
    val publicIp: StateFlow<PublicIpState> = publicIpLookup.state

    // Core startup reports Connected before the first outbound is necessarily ready.
    private suspend fun lookupPublicIp(session: VpnState.Connected): String {
        var lastFailure: Throwable? = null
        for (attempt in 0 until 3) {
            try {
                return withContext(Dispatchers.IO) {
                    ConnectionProbe.publicIp(session.socksPort, session.tunnelUser, session.tunnelPass)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                lastFailure = failure
                if (attempt < 2) delay(1000L * (attempt + 1))
            }
        }
        throw requireNotNull(lastFailure)
    }

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    val appVersion: String = BuildConfig.VERSION_NAME
    val xrayVersion: String? by lazy { XrayBridge.version() }
    val coreVersion: String? by lazy { RustBridge.version() }
    private val _connectionTest = MutableStateFlow(ConnectionTestState())
    val connectionTest = _connectionTest.asStateFlow()
    private var connectionTestJob: Job? = null

    /** 检查更新状态与本地偏好（自动提醒、私有仓库令牌）。 */
    private val updatePrefs = container.updates
    private val _updateState = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val updateState: StateFlow<UpdateState> = _updateState.asStateFlow()
    private var updateJob: Job? = null

    init {
        viewModelScope.launch {
            while (true) {
                withContext(Dispatchers.IO) {
                    AppLog.cleanOldLogs(getApplication(), settings.value.logRetentionDays)
                }
                kotlinx.coroutines.delay(24 * 60 * 60 * 1000L)
            }
        }
        viewModelScope.launch {
            vpnState.collectLatest { session ->
                connectionTestJob?.cancel()
                _connectionTest.value = ConnectionTestState()
                publicIpLookup.reset()
                if (session is VpnState.Connected) {
                    publicIpLookup.query { lookupPublicIp(session) }
                }
            }
        }
        if (updatePrefs.autoRemind) viewModelScope.launch {
            kotlinx.coroutines.delay(1500)
            checkForUpdate(manual = false)
        }
    }

    /** 检查新版本；[manual] 为 false 时静默失败，不打扰用户。 */
    fun checkForUpdate(manual: Boolean = true) {
        if (updateJob?.isActive == true) return
        if (manual) _updateState.value = UpdateState.Checking
        updateJob = viewModelScope.launch {
            val result = UpdateChecker.check(appVersion, updatePrefs.githubToken)
            val info = result.info
            _updateState.value = when {
                info == null -> if (manual) UpdateState.Failed(result.error ?: "检查更新失败") else UpdateState.Idle
                UpdateChecker.isNewer(info.version, appVersion) -> UpdateState.Available(info)
                manual -> UpdateState.UpToDate(appVersion)
                else -> UpdateState.Idle
            }
        }
    }

    fun dismissUpdate() { _updateState.value = UpdateState.Idle }

    fun setUpdateToken(token: String) { updatePrefs.githubToken = token }

    fun setAutoRemind(enabled: Boolean) { updatePrefs.autoRemind = enabled }

    fun testRunningConnection() {
        val session = vpnState.value as? VpnState.Connected ?: run {
            android.util.Log.w("MainViewModel", "testRunningConnection: VPN未连接")
            return
        }
        if (_connectionTest.value.testing) {
            android.util.Log.w("MainViewModel", "testRunningConnection: 测速进行中，跳过")
            return
        }

        android.util.Log.i("MainViewModel", "testRunningConnection: 开始测速节点 ${session.serverName}, testUrl=${settings.value.testUrl}")
        _connectionTest.value = ConnectionTestState(testing = true)
        connectionTestJob = viewModelScope.launch {
            val startTime = System.currentTimeMillis()
            val latency = withContext(Dispatchers.IO) {
                runCatching {
                    ConnectionProbe.measure(session.socksPort, session.tunnelUser, session.tunnelPass, settings.value.testUrl, 5000)
                }.onSuccess { result ->
                    android.util.Log.i("MainViewModel", "测速成功: ${result}ms")
                }.onFailure { error ->
                    android.util.Log.e("MainViewModel", "测速失败: ${error.message}", error)
                }.getOrDefault(-1)
            }
            val elapsed = System.currentTimeMillis() - startTime
            android.util.Log.i("MainViewModel", "testRunningConnection: 测速完成, latency=${latency}ms, 耗时=${elapsed}ms")
            if (vpnState.value == session) {
                _connectionTest.value = ConnectionTestState(latencyMs = latency)
                // 启动栏的测速结果写回当前节点，覆盖节点卡片上的旧延迟
                store.value.selected?.let { server ->
                    container.servers.updateLatency(server.id, latency)
                }
                withContext(Dispatchers.IO) {
                    AppLog.write(getApplication(), "INFO", if (latency >= 0) "当前连接测速：$latency ms" else "当前连接测速失败或超时")
                }
            } else {
                android.util.Log.w("MainViewModel", "testRunningConnection: VPN会话已变更，丢弃测速结果")
            }
        }
    }

    fun canConnect(): Boolean {
        if (container.servers.selected == null) {
            _messages.tryEmit(s("misc.addNodeFirst"))
            return false
        }
        return true
    }

    fun select(id: String) {
        container.servers.select(id)
    }
    fun delete(id: String) = container.servers.delete(id)
    fun updateServer(server: ServerProfile) = container.servers.updateServer(server)
    fun saveServer(server: ServerProfile): String? = runCatching {
        val validated = com.iceflow.data.NodeEditing.validate(server, store.value)
        if (store.value.servers.any { it.id == validated.id }) container.servers.updateServer(validated)
        else container.servers.addManualServer(validated)
        null
    }.getOrElse { it.message ?: "保存节点失败" }
    fun addLocalGroup(name: String) = container.servers.addLocalGroup(name)
    fun renameLocalGroup(id: String, name: String) = container.servers.renameLocalGroup(id, name)
    fun deleteLocalGroup(id: String) = container.servers.deleteLocalGroup(id)
    fun createGroupFromUngrouped(name: String) = container.servers.createGroupFromUngrouped(name)
    fun deleteUngroupedServers() = container.servers.deleteUngroupedServers()
    fun moveServerToGroup(serverId: String, groupId: String?) = container.servers.moveServerToLocalGroup(serverId, groupId)
    fun selectGroup(groupId: String?) = container.servers.selectGroup(groupId)
    fun reorderGroups(keys: List<String>) = container.servers.reorderGroups(keys)

    fun reorderServers(groupId: String?, ids: List<String>) = container.servers.reorderServers(groupId, ids)
    fun updateSubscription(id: String, name: String, intervalHours: Int) {
        container.servers.updateSubscription(id, name, intervalHours)
        container.servers.store.value.subscriptions.firstOrNull { it.id == id }?.let { SubscriptionScheduler.schedule(getApplication(), it) }
    }
    fun deleteSubscription(id: String) {
        SubscriptionScheduler.cancel(getApplication(), id)
        container.servers.deleteSubscription(id)
    }

    fun saveGroup(config: GroupConfiguration): String? {
        val previous = store.value.subscriptions.firstOrNull { it.id == config.id }
        val isExisting = previous != null
        return runCatching {
            container.servers.saveGroup(config)
            if (config.subscription) {
                store.value.subscriptions.first { it.id == config.id }.let { SubscriptionScheduler.schedule(getApplication(), it) }
                // 编辑已有订阅且 URL 变化时自动刷新；新建订阅由调用方触发预览流程
                if (isExisting && previous?.url != config.url.trim()) viewModelScope.launch { refreshOne(config.url.trim(), config.name.trim(), config.id) }
            } else SubscriptionScheduler.cancel(getApplication(), config.id)
            null
        }.getOrElse { it.message ?: "保存分组失败" }
    }

    /**
     * 预览订阅内容但不落库。用于添加订阅分组时先展示节点数量与清单，
     * 用户确认后再调用 [commitSubscriptionPreview] 生成卡牌。
     */
    fun previewSubscription(url: String, name: String) = viewModelScope.launch {
        if (_subscriptionLoad.value is SubscriptionLoadState.Loading) return@launch
        _subscriptionLoad.value = SubscriptionLoadState.Loading
        runCatching {
            val download = SubscriptionFetcher.fetch(url)
            val servers = withContext(Dispatchers.Default) {
                ShareLinkParser.parseMany(download.body)
            }
            check(servers.isNotEmpty()) { "订阅中没有可识别的节点" }
            SubscriptionPreview(name, url, servers, download.userInfo, download.downloadedBytes)
        }.onSuccess { preview ->
            pendingPreview = preview
            _subscriptionLoad.value = SubscriptionLoadState.Preview(preview.name, preview.servers)
        }.onFailure { error ->
            _subscriptionLoad.value = SubscriptionLoadState.Failure(error.message ?: "订阅加载失败")
        }
    }

    /** 确认预览结果后写入订阅，卡牌随即生成。 */
    fun commitSubscriptionPreview(groupId: String) {
        val state = _subscriptionLoad.value
        if (state !is SubscriptionLoadState.Preview) return
        val preview = pendingPreview ?: return
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    container.servers.upsertSubscription(preview.url, preview.name, preview.servers, groupId, preview.userInfo, preview.downloadedBytes)
                    container.servers.store.value.subscriptions.firstOrNull { it.id == groupId }?.let { SubscriptionScheduler.schedule(getApplication(), it) }
                }
            }.onSuccess {
                _subscriptionLoad.value = SubscriptionLoadState.Idle
                pendingPreview = null
                _messages.tryEmit(s("sub.previewCount", preview.name, preview.servers.size))
            }.onFailure { error ->
                _subscriptionLoad.value = SubscriptionLoadState.Failure(error.message ?: "保存订阅失败")
            }
        }
    }

    fun dismissSubscriptionPreview() {
        pendingPreview = null
        _subscriptionLoad.value = SubscriptionLoadState.Idle
    }

    /** 刷新单个订阅分组，用于卡牌上的刷新按钮。 */
    fun refreshSubscription(id: String) = viewModelScope.launch {
        if (id in _refreshingGroupIds.value) return@launch
        val subscription = store.value.subscriptions.firstOrNull { it.id == id } ?: return@launch
        _refreshingGroupIds.value = _refreshingGroupIds.value + id
        try {
            refreshOne(subscription.url, subscription.name, id)
        } finally {
            _refreshingGroupIds.value = _refreshingGroupIds.value - id
        }
    }
    fun updateSettings(transform: (AppSettings) -> AppSettings) = container.settings.update(transform)

    fun setGroupSort(groupId: String?, sort: GroupSort) = container.servers.setGroupSort(groupId, sort)

    fun sortGroupByLatency(groupId: String?) {
        if (_testing.value || _nodeTest.value.testing) return
        val nodes = store.value.servers.filter { server ->
            if (groupId == null) server.subscriptionId == null && server.groupId == null
            else server.groupId == groupId || server.subscriptionId == groupId
        }
        if (nodes.isEmpty()) {
            container.servers.setGroupSort(groupId, GroupSort.LATENCY)
            return
        }
        _testing.value = true
        _bulkTest.value = BulkTestState(testing = true, nodes = nodes)
        viewModelScope.launch {
            val results = linkedMapOf<String, Int>()
            try {
                nodes.forEachIndexed { index, server ->
                    _bulkTest.value = BulkTestState(true, nodes, server.id, index, results.toMap())
                    val latency = measure(server)
                    results[server.id] = latency
                    container.servers.updateLatency(server.id, latency)
                    _bulkTest.value = BulkTestState(true, nodes, if (index + 1 < nodes.size) nodes[index + 1].id else null, index + 1, results.toMap())
                }
                container.servers.setGroupSort(groupId, GroupSort.LATENCY)
            } finally {
                _testing.value = false
                _bulkTest.value = BulkTestState(false, nodes, null, nodes.size, results.toMap())
            }
        }
    }

    fun dedupeServers() {
        val removed = container.servers.dedupe()
        _messages.tryEmit(if (removed > 0) s("sub.duplicatesRemoved", removed) else s("sub.noDuplicates"))
    }

    fun importText(text: String?, groupId: String? = null) {
        viewModelScope.launch {
            val parsed = withContext(Dispatchers.Default) {
                runCatching { ShareLinkParser.parseMany(text.orEmpty()) }
            }
            val servers = parsed.getOrElse {
                _messages.tryEmit(s("home.import.failed", it.message ?: ""))
                return@launch
            }
            if (servers.isEmpty()) {
                _messages.tryEmit(s("home.import.empty"))
            } else {
                val targetGroupId = groupId ?: store.value.selectedGroupId
                val group = withContext(Dispatchers.IO) {
                    container.servers.importServers(servers, targetGroupId)
                }
                _messages.tryEmit(s("home.import.done", servers.size, group.name))
            }
        }
    }

    fun addSubscription(url: String) = addSubscription(url, null)

    fun addSubscription(url: String, name: String?) = viewModelScope.launch {
        val label = name?.trim()?.takeIf { it.isNotEmpty() } ?: url.substringAfter("://").substringBefore('/')
        refreshOne(url, label)
    }

    /**
     * 外部深链接 / 分享导入入口：只准备确认对话框，绝不直接写入、绝不自动连接。
     * 用户确认后由 [confirmDeepLink] 复用现有导入路径。
     */
    fun submitDeepLink(request: DeepLinkRequest) {
        if (_deepLinkPrompt.value != null) {
            _messages.tryEmit(s("deeplink.busy"))
            return
        }
        when (request) {
            is DeepLinkRequest.Invalid -> _messages.tryEmit(s(request.reason.stringKey))
            is DeepLinkRequest.AddSubscription -> {
                val existing = store.value.subscriptions.firstOrNull { it.url == request.url }
                _deepLinkPrompt.value = DeepLinkPrompt.Subscription(request.url, request.name, existing?.name)
            }
            is DeepLinkRequest.ImportFile -> readImportFile(request)
            is DeepLinkRequest.ImportText -> prepareImportedNodes(request)
        }
    }

    /** 确认后才落库：订阅走 [addSubscription]，节点走 [importText]，两者都不触发连接。 */
    fun confirmDeepLink() {
        val prompt = _deepLinkPrompt.value ?: return
        _deepLinkPrompt.value = null
        when (prompt) {
            is DeepLinkPrompt.Subscription -> if (prompt.existingName == null) addSubscription(prompt.url, prompt.name)
            is DeepLinkPrompt.Nodes -> importText(prompt.request.text, store.value.selectedGroupId)
        }
    }

    fun dismissDeepLink() { _deepLinkPrompt.value = null }

    /** 读取外部打开的配置文件，沿用 [BoundedTextReader] 的 4 MiB 上限。 */
    private fun readImportFile(request: DeepLinkRequest.ImportFile) = viewModelScope.launch {
        val text = withContext(Dispatchers.IO) {
            runCatching {
                val resolver = getApplication<Application>().contentResolver
                resolver.openInputStream(android.net.Uri.parse(request.uri))?.use { BoundedTextReader.readUtf8(it) }
                    ?: error("无法读取所选文件")
            }
        }
        text.onSuccess { prepareImportedNodes(DeepLinkRequest.ImportText(it, request.displayName)) }
            .onFailure { _messages.tryEmit(s(DeepLinkError.READ_FAILED.stringKey)) }
    }

    /** 解析出节点摘要用于确认框，解析失败不弹框，只提示。 */
    private fun prepareImportedNodes(request: DeepLinkRequest.ImportText) = viewModelScope.launch {
        val servers = withContext(Dispatchers.IO) {
            runCatching { ShareLinkParser.parseMany(request.text) }.getOrDefault(emptyList())
        }
        if (servers.isEmpty()) {
            _messages.tryEmit(s("home.import.empty"))
            return@launch
        }
        _deepLinkPrompt.value = DeepLinkPrompt.Nodes(
            count = servers.size,
            summary = servers.take(3).map { "${it.name} · ${it.protocol.label}" },
            request = request,
        )
    }

    fun refreshSubscriptions() = viewModelScope.launch {
        if (_refreshingSubscriptions.value) return@launch
        _refreshingSubscriptions.value = true
        try {
            val subscriptions = store.value.subscriptions
            if (subscriptions.isEmpty()) _messages.emit(s("sub.noneToRefresh"))
            subscriptions.forEach { refreshOne(it.url, it.name, it.id) }
        } finally { _refreshingSubscriptions.value = false }
    }

    private suspend fun refreshOne(url: String, name: String, expectedId: String? = null) {
        runCatching {
            val download = SubscriptionFetcher.fetch(url)
            val servers = withContext(Dispatchers.Default) {
                ShareLinkParser.parseMany(download.body)
            }
            check(servers.isNotEmpty()) { "订阅中没有可识别的节点" }
            withContext(Dispatchers.IO) {
                container.servers.upsertSubscription(url, name, servers, expectedId, download.userInfo, download.downloadedBytes)
            }
            container.servers.store.value.subscriptions.firstOrNull { it.url == url }?.let { SubscriptionScheduler.schedule(getApplication(), it) }
            servers.size
        }.onSuccess { _messages.emit(s("sub.refreshDone", name, it)) }
            .onFailure { _messages.emit(s("sub.refreshFailed", name, it.message ?: "")) }
    }

    fun testAll() {
        if (_testing.value || _nodeTest.value.testing) return
        val nodes = store.value.servers.toList()
        if (nodes.isEmpty()) { _messages.tryEmit(s("node.test.empty")); return }
        val session = vpnState.value as? VpnState.Connected
        if (CoreVariantBridge.variantName == "single" && session != null && !NodeTestingPolicy.canTestAllWithConnectedSingleCore(session, nodes)) {
            _messages.tryEmit(s("node.test.singleConnected"))
            return
        }
        _testing.value = true
        _bulkTest.value = BulkTestState(testing = true, nodes = nodes)
        viewModelScope.launch {
            val results = linkedMapOf<String, Int>()
            nodes.forEachIndexed { index, server ->
                _bulkTest.value = BulkTestState(true, nodes, server.id, index, results.toMap())
                val latency = measure(server)
                results[server.id] = latency
                container.servers.updateLatency(server.id, latency)
                _bulkTest.value = BulkTestState(true, nodes, if (index + 1 < nodes.size) nodes[index + 1].id else null, index + 1, results.toMap())
            }
            _testing.value = false
            _bulkTest.value = BulkTestState(false, nodes, null, nodes.size, results.toMap())
        }
    }

    fun testOne(server: ServerProfile) {
        if (_nodeTest.value.testing || _testing.value) return
        val session = vpnState.value as? VpnState.Connected
        if (CoreVariantBridge.variantName == "single" && session != null && !NodeTestingPolicy.matchesConnectedServer(session, server)) {
            _messages.tryEmit(s("node.test.singleConnected"))
            return
        }
        _nodeTest.value = NodeTestState(server.id, server.name, testing = true)
        viewModelScope.launch {
            val result = try {
                NodeTestState(server.id, server.name, latencyMs = measureNode(server, manual = true))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                NodeTestState(server.id, server.name, failure = NodeTestFailure.from(error))
            }
            container.servers.updateLatency(server.id, result.failure?.storedLatency ?: requireNotNull(result.latencyMs))
            _nodeTest.value = result
            kotlinx.coroutines.delay(3500)
            if (_nodeTest.value === result) _nodeTest.value = NodeTestState()
        }
    }

    fun dismissBulkTest() {
        if (_bulkTest.value.testing) return
        _bulkTest.value = BulkTestState()
    }

    suspend fun readLogs(): String = withContext(Dispatchers.IO) { AppLog.read(getApplication()) }

    suspend fun exportBackup(): String = withContext(Dispatchers.IO) {
        BackupCodec.encode(store.value, settings.value)
    }

    suspend fun restoreBackup(text: String) {
        val backup = withContext(Dispatchers.IO) { BackupCodec.decode(text) }
        VpnController.duringBackupRestore(
            requestStop = { VpnController.stop(getApplication()) },
        ) {
            withContext(Dispatchers.IO) {
                val previousStore = store.value
                val previousSettings = settings.value
                // 应用路由备份的是包名，恢复时只保留本机仍安装的应用，缺失的自动跳过。
                val installedPackages = runCatching {
                    getApplication<Application>().packageManager
                        .getInstalledPackages(0)
                        .mapTo(HashSet()) { it.packageName }
                }.getOrNull()
                val restoredSettings = if (installedPackages == null) {
                    backup.settings
                } else {
                    backup.settings.copy(
                        bypassApps = BackupCodec.filterInstalledApps(backup.settings.bypassApps, installedPackages),
                    )
                }
                container.servers.replace(backup.store)
                try {
                    container.settings.update { restoredSettings }
                } catch (error: Exception) {
                    container.servers.replace(previousStore)
                    container.settings.update { previousSettings }
                    throw error
                }
                previousStore.subscriptions.forEach { SubscriptionScheduler.cancel(getApplication(), it.id) }
                backup.store.subscriptions.forEach { SubscriptionScheduler.schedule(getApplication(), it) }
                previousSettings.remoteRuleSets.filter { old -> backup.settings.remoteRuleSets.none { it == old } }.forEach {
                    RemoteRuleSetScheduler.cancel(getApplication(), it.id)
                    container.routingRuleSets.delete(it.id)
                }
                backup.settings.remoteRuleSets.forEach { RemoteRuleSetScheduler.schedule(getApplication(), it) }
            }
        }
    }

    fun cleanOldLogs() {
        viewModelScope.launch(Dispatchers.IO) {
            AppLog.cleanOldLogs(getApplication(), settings.value.logRetentionDays)
        }
    }

    private suspend fun measure(server: ServerProfile): Int = try {
        measureNode(server, manual = false)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        -1
    }

    private suspend fun measureNode(server: ServerProfile, manual: Boolean): Int = withContext(Dispatchers.IO) {
        val currentSettings = settings.value
        val url = currentSettings.testUrl
        val variant = CoreVariantBridge.variantName
        val timeoutMs = NodeTestingPolicy.timeoutMs(variant, url, manual)
        val session = vpnState.value as? VpnState.Connected
        if (variant == "single" && session != null && NodeTestingPolicy.matchesConnectedServer(session, server)) {
            ConnectionProbe.measure(session.socksPort, session.tunnelUser, session.tunnelPass, url, timeoutMs.toInt())
        } else {
            CoreVariantBridge.measureDelay(server, currentSettings, store.value, url, timeoutMs)
        }
    }
}
