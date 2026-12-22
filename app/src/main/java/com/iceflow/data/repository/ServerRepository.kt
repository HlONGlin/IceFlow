package com.iceflow.data.repository

import com.iceflow.data.model.ServerProfile
import com.iceflow.data.model.ServerStore
import com.iceflow.data.model.Subscription
import com.iceflow.data.model.LocalGroup
import com.iceflow.data.model.GroupConfiguration
import com.iceflow.data.model.GroupSort
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import java.io.File
import com.iceflow.data.NodeProbeMetric
import com.iceflow.data.storage.*
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.AtomicMoveNotSupportedException
import java.util.concurrent.Executors
import java.util.logging.Level
import java.util.logging.Logger

/** Use the context constructor in production. File-only mode supports legacy tools and JVM tests. */
class ServerRepository(private val file: File, private val sqlite: IceFlowSqliteStore? = null) {
    constructor(context: android.content.Context) : this(File(context.filesDir, "servers.json"), IceFlowSqliteStore.shared(context))

    private val traffic = TrafficDeltaBuffer { sqlite!!.recordTraffic(it) }
    private var trafficDate = LocalDate.now()
    private var flushTask: java.util.concurrent.ScheduledFuture<*>? = null
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val persistenceLock = Any()
    private var stateVersion = 0L
    private var persistedVersion = 0L
    private var persistenceScheduled = false
    private val ioExecutor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ServerRepo-IO").also { it.isDaemon = true } }
    private val backup = File(file.path + ".bak")
    var recoveryMessage: String? = null
        private set
    private var unreadable = false
    private val _store = MutableStateFlow(load())
    val store: StateFlow<ServerStore> = _store.asStateFlow()

    val selected: ServerProfile? get() = _store.value.selected

    fun addServers(servers: List<ServerProfile>) = mutate { s ->
        s.copy(servers = s.servers + servers, selectedId = s.selectedId ?: servers.firstOrNull()?.id)
    }

    /** Save a new manual node in an existing group, including subscription groups. */
    fun addManualServer(server: ServerProfile) = mutate { s ->
        require(s.servers.none { it.id == server.id }) { "Node already exists" }
        val groups = s.orderedGroups
        val preferred = server.subscriptionId ?: server.groupId
        val target = groups.firstOrNull { it.id == preferred }
            ?: groups.firstOrNull { it.id == s.selectedGroupId }
            ?: groups.firstOrNull()
        val subscription = s.subscriptions.any { it.id == target?.id }
        val added = server.copy(
            manuallyAdded = true,
            groupId = target?.id?.takeUnless { subscription },
            subscriptionId = target?.id?.takeIf { subscription },
        )
        s.copy(servers = s.servers + added, selectedId = s.selectedId ?: added.id,
            selectedGroupId = target?.id)
    }

    fun updateServer(server: ServerProfile) = mutate { s -> s.copy(servers = s.servers.map { if (it.id == server.id) server.withHistory(it).copy(manuallyAdded = it.manuallyAdded) else it }) }

    fun addTraffic(id: String, upload: Long, download: Long) {
        require(upload >= 0 && download >= 0)
        val day = LocalDate.now()
        fun apply(s: ServerStore): ServerStore {
            val rollover = day != trafficDate
            val nodes = s.servers.map { node ->
                val current = if (rollover) node.copy(todayUploadBytes = 0, todayDownloadBytes = 0) else node
                if (node.id != id) current else current.copy(
                    uploadBytes = Math.addExact(current.uploadBytes, upload),
                    downloadBytes = Math.addExact(current.downloadBytes, download),
                    todayUploadBytes = Math.addExact(current.todayUploadBytes, upload),
                    todayDownloadBytes = Math.addExact(current.todayDownloadBytes, download))
            }
            trafficDate = day
            return s.copy(servers = nodes)
        }
        if (sqlite == null) return mutateAndPersist(::apply)
        synchronized(lock) {
            if (_store.value.servers.none { it.id == id }) return
            _store.value = apply(_store.value)
            // Once accepted, the buffer owns retries. Do not ask the sampler for the same delta twice.
            runCatching { traffic.add(id, day, upload, download) }.onFailure(::logFlushFailure)
            scheduleFlush()
        }
    }

    private fun scheduleFlush() {
        if (flushTask != null) return
        flushTask = ioExecutor.schedule({
            synchronized(lock) {
                flushTask = null
                runCatching { traffic.forceFlush() }.onFailure { logFlushFailure(it); scheduleFlush() }
            }
        }, 30, TimeUnit.SECONDS)
    }

    private fun logFlushFailure(error: Throwable) {
        Logger.getLogger(ServerRepository::class.java.name).log(Level.WARNING, "Traffic write pending retry", error)
    }

    fun flushTrafficBuffer() = synchronized(lock) { traffic.forceFlush() }

    fun updateProbeMetricsBatch(updates: Map<String, NodeProbeMetric>) = mutateAsync { s ->
        s.copy(servers = s.servers.map { updates[it.id]?.applyTo(it) ?: it })
    }

    fun select(id: String) = mutateAsync { it.copy(selectedId = id) }

    fun delete(id: String) = mutate { s ->
        val remaining = s.servers.filterNot { it.id == id }
        s.copy(
            servers = remaining,
            selectedId = if (s.selectedId == id) remaining.firstOrNull()?.id else s.selectedId,
        )
    }

    fun updateLatency(id: String, latencyMs: Int) = mutateAsync { s ->
        s.copy(servers = s.servers.map { if (it.id == id) it.copy(latencyMs = latencyMs) else it })
    }

    /** 按延迟升序排序：正常测速结果在前，失败（-1）次之，未测速最后。 */
    fun sortByLatency() = mutate { s ->
        s.copy(servers = s.servers.sortedWith(compareBy(
            { when { it.latencyMs == null -> 2; it.latencyMs < 0 -> 1; else -> 0 } },
            { it.latencyMs ?: 0 },
        )))
    }

    /** 按完整连接配置去重，忽略显示名、所属分组和测速结果。 */
    private fun ServerProfile.identity() = cold().copy(
        id = "", name = "", subscriptionId = null, groupId = null, manuallyAdded = false)

    private fun ServerProfile.withHistory(old: ServerProfile) = copy(
        id = old.id, uploadBytes = old.uploadBytes, downloadBytes = old.downloadBytes,
        todayUploadBytes = old.todayUploadBytes, todayDownloadBytes = old.todayDownloadBytes,
        latencyMs = old.latencyMs, udpLatencyMs = old.udpLatencyMs, speedMbps = old.speedMbps,
        lastLatencyKind = old.lastLatencyKind, exitIpInfo = old.exitIpInfo)

    fun dedupe(): Int {
        var removed = 0
        mutate { s ->
            val kept = linkedMapOf<ServerProfile, ServerProfile>()
            var selected = s.selectedId
            for (node in s.servers) {
                val first = kept.getOrPut(node.identity()) { node }
                if (node.id == selected) selected = first.id
            }
            removed = s.servers.size - kept.size
            s.copy(servers = kept.values.toList(), selectedId = selected)
        }
        return removed
    }

    fun pauseSubscriptionToLocalGroup(id: String) = mutate { s ->
        val sub = s.subscriptions.first { it.id == id }
        val group = LocalGroup(id, sub.name, sub.sort, sub.frontNodeId, sub.landingNodeId,
            managedNodeIds = s.servers.filter { it.subscriptionId == id && !it.manuallyAdded }.map { it.id },
            pausedSubscription = sub.copy(enabled = false))
        s.copy(subscriptions = s.subscriptions - sub, localGroups = s.localGroups + group,
            servers = s.servers.map { if (it.subscriptionId == id) it.copy(subscriptionId = null, groupId = id) else it })
    }

    fun saveSubscriptionOptions(subscription: Subscription) = mutate { s ->
        com.iceflow.data.HttpsDownload.validateHeaders(subscription.customHeaders)
        com.iceflow.data.model.SubscriptionUrl.requireHttpsUri(subscription.url)
        listOf(subscription.includeRegex, subscription.excludeRegex).forEach { Regex(it) }
        s.copy(subscriptions = s.subscriptions.map { if (it.id == subscription.id) subscription else it })
    }

    fun addLocalGroup(name: String) = mutate { s -> s.copy(localGroups = s.localGroups + LocalGroup(name = name.trim())) }

    /** 导入节点到指定本地分组；分组缺失（或传入的是订阅分组）时自动新建并选中。 */
    fun importServers(servers: List<ServerProfile>, preferredGroupId: String?): LocalGroup {
        var targetId: String? = null
        mutate { s ->
            val existing = s.localGroups.firstOrNull { it.id == preferredGroupId }
            val group = existing ?: LocalGroup(name = nextGroupName(s))
            targetId = group.id
            s.copy(
                localGroups = if (existing == null) s.localGroups + group else s.localGroups,
                servers = s.servers + servers.map { it.copy(groupId = group.id, subscriptionId = null) },
                selectedId = s.selectedId ?: servers.firstOrNull()?.id,
                selectedGroupId = group.id,
            )
        }
        return store.value.localGroups.first { it.id == targetId }
    }

    /** 把未分组节点整理成一个新的本地分组。 */
    fun createGroupFromUngrouped(name: String): LocalGroup {
        var targetId: String? = null
        mutate { s ->
            val group = LocalGroup(name = name.trim())
            targetId = group.id
            s.copy(
                localGroups = s.localGroups + group,
                servers = s.servers.map {
                    if (it.subscriptionId == null && it.groupId == null) it.copy(groupId = group.id) else it
                },
                selectedGroupId = group.id,
            )
        }
        return store.value.localGroups.first { it.id == targetId }
    }

    /** 清空未分组节点。 */
    fun deleteUngroupedServers() = mutate { s ->
        val remaining = s.servers.filterNot { it.subscriptionId == null && it.groupId == null }
        s.copy(
            servers = remaining,
            selectedId = s.selectedId?.takeIf { id -> remaining.any { it.id == id } } ?: remaining.firstOrNull()?.id,
        )
    }

    private fun nextGroupName(store: ServerStore): String {
        val used = (store.localGroups.map { it.name } + store.subscriptions.map { it.name }).toSet()
        if ("新分组" !in used) return "新分组"
        var index = 2
        while ("新分组 $index" in used) index++
        return "新分组 $index"
    }

    fun saveGroup(config: GroupConfiguration) = mutate { s ->
        require(config.validationError() == null) { config.validationError().orEmpty() }
        require(config.balanceStrategy == null || !config.subscription) { "Load balancing is supported on local groups only" }
        val groupNodes = s.servers.filter { it.groupId == config.id && it.composition == null }
        val balanceNodes = if (config.balanceNodeIds.isEmpty()) groupNodes else groupNodes.filter { it.id in config.balanceNodeIds }
        require(config.balanceStrategy == null || balanceNodes.size >= 2) { "Load balancing requires at least two selected nodes in this group" }
        require(config.balanceNodeIds.distinct().size == config.balanceNodeIds.size && config.balanceNodeIds.all { id -> groupNodes.any { it.id == id } }) { "Load balancing nodes must belong to this group" }
        require(config.balanceTestUrl.isBlank() || runCatching { java.net.URI(config.balanceTestUrl.trim()).let { it.scheme in setOf("http", "https") && !it.host.isNullOrBlank() } }.getOrDefault(false)) { "Invalid load-balancing test URL" }
        require(!config.subscription || s.subscriptions.none { it.id != config.id && it.url == config.url.trim() }) { "该订阅链接已存在" }
        listOfNotNull(config.frontNodeId, config.landingNodeId).forEach { nodeId ->
            val node = s.servers.firstOrNull { it.id == nodeId }
            require(node != null) { "所选代理节点已删除，请重新选择" }
            require(node.subscriptionId != config.id && node.groupId != config.id) { "请选择本分组以外的前置或落地节点" }
        }
        val old = s.subscriptions.firstOrNull { it.id == config.id }
        val localGroup = s.localGroups.firstOrNull { it.id == config.id }
        val paused = localGroup?.pausedSubscription
        val subscription = if (config.subscription) (old ?: paused?.takeIf { it.url == config.url.trim() }?.copy(enabled = true) ?: Subscription(id = config.id, name = config.name.trim(), url = config.url.trim())).copy(
            name = config.name.trim(), url = config.url.trim(), updateIntervalHours = config.intervalHours, sort = config.sort,
            frontNodeId = config.frontNodeId, landingNodeId = config.landingNodeId,
            updatedAt = if (old?.url == config.url.trim()) old.updatedAt else 0,
            customHeaders = old?.takeIf { it.url == config.url.trim() }?.customHeaders
                ?: paused?.takeIf { it.url == config.url.trim() }?.customHeaders.orEmpty(),
        ) else null
        val locals = if (subscription == null) {
            if (s.localGroups.any { it.id == config.id }) s.localGroups.map { if (it.id == config.id) it.copy(name = config.name.trim(), sort = config.sort, frontNodeId = config.frontNodeId, landingNodeId = config.landingNodeId, balanceStrategy = config.balanceStrategy, balanceNodeIds = config.balanceNodeIds, balanceTestUrl = config.balanceTestUrl.trim(), balanceIntervalSeconds = config.balanceIntervalSeconds) else it }
            else s.localGroups + LocalGroup(config.id, config.name.trim(), config.sort, config.frontNodeId, config.landingNodeId, config.balanceStrategy, config.balanceNodeIds, config.balanceTestUrl.trim(), config.balanceIntervalSeconds)
        } else s.localGroups.filterNot { it.id == config.id }
        val subscriptions = if (subscription != null) {
            if (old != null) s.subscriptions.map { if (it.id == config.id) subscription else it } else s.subscriptions + subscription
        } else s.subscriptions.filterNot { it.id == config.id }
        s.copy(localGroups = locals, subscriptions = subscriptions, servers = s.servers.map { server ->
            when {
                subscription != null && server.groupId == config.id -> server.copy(
                    groupId = null, subscriptionId = config.id, manuallyAdded = server.manuallyAdded ||
                        (paused != null && server.id !in localGroup.managedNodeIds))
                subscription == null && server.subscriptionId == config.id -> server.copy(subscriptionId = null, groupId = config.id)
                else -> server
            }
        })
    }

    fun renameLocalGroup(id: String, name: String) = mutate { s -> s.copy(localGroups = s.localGroups.map { if (it.id == id) it.copy(name = name.trim()) else it }) }

    fun deleteLocalGroup(id: String) = mutate { s ->
        val fallback: String? = null
        s.copy(localGroups = s.localGroups.filterNot { it.id == id }, selectedGroupId = if (s.selectedGroupId == id) fallback else s.selectedGroupId, servers = s.servers.map { if (it.groupId == id) it.copy(groupId = fallback) else it })
    }

    fun updateSubscription(id: String, name: String, updateIntervalHours: Int) = mutate { s ->
        s.copy(subscriptions = s.subscriptions.map { if (it.id == id) it.copy(name = name.trim(), updateIntervalHours = updateIntervalHours.coerceIn(0, 720)) else it })
    }

    fun deleteSubscription(id: String) = mutate { s ->
        val remaining = s.servers.filterNot { it.subscriptionId == id }
        s.copy(subscriptions = s.subscriptions.filterNot { it.id == id }, servers = remaining, selectedGroupId = s.selectedGroupId?.takeUnless { it == id }, selectedId = s.selectedId?.takeIf { selected -> remaining.any { it.id == selected } } ?: remaining.firstOrNull()?.id)
    }

    fun moveServerToLocalGroup(serverId: String, groupId: String?) = mutate { s -> s.copy(servers = s.servers.map { if (it.id == serverId) it.copy(groupId = groupId) else it }) }

    /** 设置指定分组（本地分组或订阅）的排序方式；groupId 为 null 时表示未分组节点。 */
    fun setGroupSort(groupId: String?, sort: GroupSort) = mutateAsync { s ->
        if (groupId == null) s.copy(localSort = sort)
        else s.copy(
            localGroups = s.localGroups.map { if (it.id == groupId) it.copy(sort = sort) else it },
            subscriptions = s.subscriptions.map { if (it.id == groupId) it.copy(sort = sort) else it },
        )
    }

    fun selectGroup(groupId: String?) = mutateAsync { it.copy(selectedGroupId = groupId) }

    /** 按 [ids] 的顺序重排分组内节点，并把分组排序切回“原始”，使手动顺序生效。 */
    fun reorderServers(groupId: String?, ids: List<String>) = mutate { s ->
        fun inGroup(server: ServerProfile) =
            if (groupId == null) server.subscriptionId == null && server.groupId == null
            else server.groupId == groupId || server.subscriptionId == groupId
        val members = s.servers.filter(::inGroup).associateBy { it.id }
        val ordered = (ids.filter { it in members } + members.keys).distinct().map { members.getValue(it) }.iterator()
        s.copy(
            servers = s.servers.map { if (inGroup(it)) ordered.next() else it },
            localSort = if (groupId == null) GroupSort.ORIGINAL else s.localSort,
            localGroups = s.localGroups.map { if (it.id == groupId) it.copy(sort = GroupSort.ORIGINAL) else it },
            subscriptions = s.subscriptions.map { if (it.id == groupId) it.copy(sort = GroupSort.ORIGINAL) else it },
        )
    }

    fun reorderGroups(keys: List<String>) = mutate { s ->
        val valid = s.orderedGroups.map { it.key }
        s.copy(groupOrder = (keys + valid).distinct().filter { it in valid })
    }

    /** 新增或更新订阅，并用新节点替换该订阅下的旧节点。 */
    fun upsertSubscription(url: String, name: String, servers: List<ServerProfile>, expectedId: String? = null, userInfo: String? = null, downloadedBytes: Long = 0) = mutate { s ->
        val existing = s.subscriptions.firstOrNull { it.url == url && (expectedId == null || it.id == expectedId) }
        if (expectedId != null && existing?.enabled != true) return@mutate s
        val sub = (existing ?: Subscription(name = name, url = url)).copy(
            updatedAt = System.currentTimeMillis(),
            uploadBytes = trafficHeader(userInfo, "upload"),
            downloadBytes = trafficHeader(userInfo, "download"),
            downloadedConfigBytes = downloadedBytes,
            totalBytes = trafficHeader(userInfo, "total"),
            expireAt = trafficHeader(userInfo, "expire"),
        )
        val previous = s.servers.filter { it.subscriptionId == sub.id && !it.manuallyAdded }
        val include = sub.includeRegex.takeIf { it.isNotBlank() }?.toRegex()
        val exclude = sub.excludeRegex.takeIf { it.isNotBlank() }?.toRegex()
        fun ServerProfile.endpoint() = listOf(name, protocol, address, port)
        val identities = previous.groupBy { it.identity() }
        val endpoints = previous.groupBy { it.endpoint() }
        val used = hashSetOf<String>()
        val tagged = servers.filter {
            include?.containsMatchIn(it.name) != false && exclude?.containsMatchIn(it.name) != true
        }.map { incoming ->
            val match = identities[incoming.identity()]?.singleOrNull()
                ?: endpoints[incoming.endpoint()]?.singleOrNull()
            val node = if (match != null && used.add(match.id)) incoming.withHistory(match) else incoming
            node.copy(subscriptionId = sub.id, groupId = null, manuallyAdded = false)
        }
        val others = s.servers.filterNot { it.subscriptionId == sub.id && !it.manuallyAdded }
        val all = others + tagged
        s.copy(
            servers = all,
            subscriptions = if (existing == null) s.subscriptions + sub else s.subscriptions.map { if (it.id == sub.id) sub else it },
            selectedId = s.selectedId?.takeIf { id -> all.any { it.id == id } } ?: all.firstOrNull()?.id,
        )
    }

    private fun load(): ServerStore {
        if (sqlite != null) {
            try {
                sqlite.migrateFromLegacyJsonIfNeeded(file, backup)
            } catch (e: InvalidLegacyStore) {
                unreadable = true
                recoveryMessage = e.message
                return ServerStore()
            }
            val original = sqlite.load()
            val converted = migrateLegacyAnyTls(original)
            if (converted != original) sqlite.save(converted)
            return if (converted.selectedGroupId == null && converted.localGroups.isNotEmpty())
                converted.copy(selectedGroupId = converted.localGroups.first().id) else converted
        }
        val primary = runCatching { json.decodeFromString<ServerStore>(file.readText()) }.getOrNull()
        val recovered = if (primary == null) runCatching { json.decodeFromString<ServerStore>(backup.readText()) }.getOrNull() else null
        if (recovered != null) recoveryMessage = "节点文件读取失败，已从上一次有效副本恢复"
        if (primary == null && recovered == null && (file.length() > 0 || backup.exists())) {
            unreadable = true
            recoveryMessage = "节点文件及恢复副本读取失败，已保护原文件，请从备份恢复"
        }
        val decoded = primary ?: recovered ?: ServerStore()
        val migrated = migrateLegacyAnyTls(decoded)
        if (primary != null && migrated != decoded) {
            // Commit the compatibility migration while the source file is known to be valid.
            // A failed migration write must not prevent the app from opening the old data.
            runCatching {
                val content = json.encodeToString(ServerStore.serializer(), migrated)
                writeAtomic(backup, content)
                writeAtomic(file, content)
            }
        }
        return if (migrated.selectedGroupId == null && migrated.localGroups.isNotEmpty()) migrated.copy(selectedGroupId = migrated.localGroups.first().id) else migrated
    }

    private fun migrateLegacyAnyTls(store: ServerStore): ServerStore {
        var changed = false
        val servers = store.servers.map { server ->
            if (server.protocol != com.iceflow.data.model.Protocol.ANYTLS) return@map server
            val options = server.protocolOptions.toMutableMap()
            val legacyAllowInsecure = listOf("insecure", "allowInsecure", "skip-cert-verify")
                .any { options[it]?.lowercase() in setOf("1", "true") }
            listOf("security", "tls", "type", "headerType", "insecure", "allowInsecure", "skip-cert-verify")
                .forEach(options::remove)
            val migrated = server.copy(
                allowInsecure = server.allowInsecure || legacyAllowInsecure,
                protocolOptions = options,
            )
            if (migrated != server) changed = true
            migrated
        }
        return if (changed) store.copy(servers = servers) else store
    }

    fun replace(store: ServerStore) {
        synchronized(persistenceLock) {
            synchronized(lock) {
                val wasUnreadable = unreadable
                if (wasUnreadable) {
                    val suffix = ".corrupt-${System.currentTimeMillis()}"
                    listOf(file, backup).filter { it.exists() }.forEach {
                        Files.copy(it.toPath(), File(it.path + suffix).toPath())
                    }
                }
                unreadable = false
                try {
                    mutate(force = true) { store }
                    recoveryMessage = null
                } catch (error: Exception) {
                    unreadable = wasUnreadable
                    throw error
                }
            }
        }
    }

    private fun writeAtomic(target: File, content: String) {
        val tmp = File(target.path + ".tmp")
        FileOutputStream(tmp).use { output ->
            output.write(content.toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun mutate(force: Boolean = false, block: (ServerStore) -> ServerStore) {
        synchronized(persistenceLock) {
            synchronized(lock) {
                check(!unreadable) { recoveryMessage.orEmpty() }
                val current = _store.value
                val changed = block(current)
                val next = changed.copy(groupOrder = changed.orderedGroups.map { it.key },
                    localGroups = changed.localGroups.map { group ->
                        if (group.managedNodeIds.isEmpty()) group else group.copy(
                            managedNodeIds = group.managedNodeIds.filter { id -> changed.servers.any { it.id == id && it.groupId == group.id } })
                    })
                if (!force && next == current && (sqlite != null || file.exists())) return
                if (sqlite != null) {
                    traffic.forceFlush()
                    sqlite.save(next, replace = force)
                    _store.value = next
                    stateVersion++
                    persistedVersion = stateVersion
                    return
                }
                file.parentFile?.mkdirs()
                // Back up the decoded state, never a damaged primary file.
                writeAtomic(backup, json.encodeToString(ServerStore.serializer(), current))
                writeAtomic(file, json.encodeToString(ServerStore.serializer(), next))
                _store.value = next
                stateVersion++
                persistedVersion = stateVersion
            }
        }
    }

    private fun mutateAndPersist(block: (ServerStore) -> ServerStore) {
        val previous: ServerStore
        val requiredVersion: Long
        synchronized(lock) {
            check(!unreadable) { recoveryMessage.orEmpty() }
            previous = _store.value
            val changed = block(previous)
            val next = changed.copy(groupOrder = changed.orderedGroups.map { it.key })
            if (next == previous && file.exists()) return
            _store.value = next
            stateVersion++
            requiredVersion = stateVersion
        }
        persistThrough(requiredVersion, previous)
    }

    /**
     * Publish the new state immediately (so the UI responds on this call), then
     * persist asynchronously on the dedicated IO thread.  Use only for
     * high-frequency mutations where the UI should publish before the disk write,
     * including selection, latency results, sort preferences and traffic totals.
     */
    private fun mutateAsync(block: (ServerStore) -> ServerStore) {
        var schedulePersistence = false
        synchronized(lock) {
            check(!unreadable) { recoveryMessage.orEmpty() }
            val current = _store.value
            val changed = block(current)
            val next = changed.copy(groupOrder = changed.orderedGroups.map { it.key })
            if (next != current || (sqlite == null && !file.exists())) {
                _store.value = next
                stateVersion++
            }
            if (persistedVersion >= stateVersion) return
            if (!persistenceScheduled) {
                persistenceScheduled = true
                schedulePersistence = true
            }
        }
        if (schedulePersistence) ioExecutor.execute(::persistPendingChanges)
    }

    private fun persistThrough(requiredVersion: Long, previous: ServerStore) {
        synchronized(persistenceLock) {
            while (true) {
                val snapshot: ServerStore
                val snapshotVersion: Long
                synchronized(lock) {
                    if (persistedVersion >= requiredVersion) return
                    snapshot = _store.value
                    snapshotVersion = stateVersion
                }
                file.parentFile?.mkdirs()
                val content = json.encodeToString(ServerStore.serializer(), snapshot)
                val backupContent = if (snapshotVersion == requiredVersion) {
                    json.encodeToString(ServerStore.serializer(), previous)
                } else {
                    content
                }
                writeAtomic(backup, backupContent)
                writeAtomic(file, content)
                synchronized(lock) {
                    persistedVersion = maxOf(persistedVersion, snapshotVersion)
                }
            }
        }
    }

    private fun persistPendingChanges() {
        var attemptedVersion = Long.MIN_VALUE
        try {
            while (true) {
                synchronized(persistenceLock) {
                    val snapshot: ServerStore?
                    val snapshotVersion: Long
                    synchronized(lock) {
                        snapshotVersion = stateVersion
                        snapshot = if (persistedVersion < stateVersion) _store.value else null
                    }
                    if (snapshot != null) {
                        attemptedVersion = snapshotVersion
                        if (sqlite != null) sqlite.save(snapshot) else {
                            file.parentFile?.mkdirs()
                            val content = json.encodeToString(ServerStore.serializer(), snapshot)
                            writeAtomic(backup, content)
                            writeAtomic(file, content)
                        }
                        synchronized(lock) {
                            persistedVersion = maxOf(persistedVersion, snapshotVersion)
                        }
                    }
                }
                synchronized(lock) {
                    if (persistedVersion >= stateVersion) {
                        persistenceScheduled = false
                        return
                    }
                }
            }
        } catch (error: Exception) {
            val retryForNewerState = synchronized(lock) {
                persistenceScheduled = false
                if (stateVersion > attemptedVersion) {
                    persistenceScheduled = true
                    true
                } else {
                    false
                }
            }
            if (retryForNewerState) ioExecutor.execute(::persistPendingChanges)
            Logger.getLogger(ServerRepository::class.java.name).log(Level.WARNING, "Could not save server changes", error)
        }
    }
}
