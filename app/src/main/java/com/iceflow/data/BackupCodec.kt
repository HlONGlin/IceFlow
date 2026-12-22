package com.iceflow.data

import com.iceflow.data.model.AppSettings
import com.iceflow.data.model.ServerStore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
data class BackupDocument(
    val format: String = "IceFlow",
    val version: Int = 1,
    val store: ServerStore,
    val settings: AppSettings,
)

data class DecodedBackup(val document: BackupDocument, val warnings: List<String>)

object BackupCodec {
    const val MAX_BYTES = 16 * 1024 * 1024
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true; prettyPrint = true }

    fun encode(store: ServerStore, settings: AppSettings): String =
        json.encodeToString(BackupDocument.serializer(), BackupDocument(
            version = if (settings.appLock != com.iceflow.data.model.AppLockConfig() ||
                settings.routingProfiles.isNotEmpty() || store.localGroups.any { it.pausedSubscription != null }) 2 else 1,
            store = store, settings = settings))
            .also { require(it.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "备份不能超过 16 MiB" } }

    /**
     * 应用路由只按包名备份。恢复时过滤掉本机未安装的应用，
     * 保证恢复后选择列表里不会残留无法生效的包名。
     */
    fun filterInstalledApps(apps: List<String>, installedPackages: Set<String>): List<String> =
        apps.filter { it in installedPackages }

    fun decode(text: String): BackupDocument = decodeWithWarnings(text).document

    fun decodeWithWarnings(text: String): DecodedBackup {
        val warnings = mutableListOf<String>()
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "备份不能超过 16 MiB" }
        val backup = json.decodeFromString<BackupDocument>(text)
        require(backup.format == "IceFlow" && backup.version in 1..2) { "不支持的备份格式或版本" }
        backup.settings.validate()
        val store = backup.store
        val ids = store.servers.map { it.id }
        val nodeIds = ids.toHashSet()
        require(ids.all { it.isNotBlank() } && ids.distinct().size == ids.size) { "节点 ID 无效或重复" }
        val groups = store.localGroups.map { it.id } + store.subscriptions.map { it.id }
        require(groups.all { it.isNotBlank() } && groups.distinct().size == groups.size) { "分组 ID 无效或重复" }
        require(store.selectedId == null || store.selectedId in ids) { "所选节点不存在" }
        require(store.selectedGroupId == null || store.selectedGroupId in groups) { "所选分组不存在" }
        store.servers.forEach { node ->
            NodeEditing.validate(node, store)
            require(node.todayUploadBytes in 0..node.uploadBytes && node.todayDownloadBytes in 0..node.downloadBytes)
            require(node.groupId == null || store.localGroups.any { it.id == node.groupId }) { "节点所属分组不存在" }
            require(node.subscriptionId == null || store.subscriptions.any { it.id == node.subscriptionId }) { "节点所属订阅不存在" }
        }
        store.subscriptions.forEach {
            com.iceflow.data.repository.SubscriptionFetcher.requireHttpsUri(it.url)
            require(it.updateIntervalHours in 0..720) { "订阅更新间隔无效" }
        }
        // Deleted subscription nodes may leave chain references. Preserve them so
        // connection validation still asks the user to repair the original chain.
        require(store.groupOrder.all { it in groups } && store.groupOrder.distinct() == store.groupOrder)
        for (group in store.localGroups) {
            require(group.managedNodeIds.all { id -> store.servers.any { it.id == id && it.groupId == group.id } })
            group.pausedSubscription?.let {
                require(it.id == group.id && !it.enabled)
                com.iceflow.data.model.SubscriptionUrl.requireHttpsUri(it.url)
            }
        }
        for (sub in store.subscriptions) {
            HttpsDownload.validateHeaders(sub.customHeaders)
            Regex(sub.includeRegex)
            Regex(sub.excludeRegex)
        }
        val settings = backup.settings
        settings.appLock.invalidBindings(store).forEach { warnings.add("Unresolved AppLock binding (blocked): ${it.id}") }
        val routes = settings.routingRules + settings.routingProfiles.flatMap { it.rules }
        for (target in routes.mapNotNull { it.outboundTargetId }.distinct()) {
            if (com.iceflow.data.model.RoutingOutboundTargets.resolve(target, store) == null)
                warnings.add("Unresolved route: $target")
        }
        val chains = store.localGroups.flatMap { listOfNotNull(it.frontNodeId, it.landingNodeId) + it.balanceNodeIds } +
            store.subscriptions.flatMap { listOfNotNull(it.frontNodeId, it.landingNodeId) }
        chains.filterNot { it in nodeIds }.forEach { warnings.add("Unresolved node: $it") }

        fun compare(raw: JsonElement, known: JsonElement, path: String) {
            when {
                raw is JsonObject && known is JsonObject -> for ((key, value) in raw) {
                    val child = known[key]
                    if (child == null) warnings.add("Ignored field: $path.$key")
                    else compare(value, child, "$path.$key")
                }
                raw is JsonArray && known is JsonArray -> raw.indices.forEach { index ->
                    known.getOrNull(index)?.let { compare(raw[index], it, "$path[$index]") }
                }
            }
        }
        compare(json.parseToJsonElement(text), json.encodeToJsonElement(BackupDocument.serializer(), backup), "backup")
        return DecodedBackup(backup, warnings)
    }
}
