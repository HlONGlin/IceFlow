package com.iceflow.ui

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.iceflow.core.CoreVariantBridge
import com.iceflow.data.model.AppLockAction
import com.iceflow.data.model.AppLockConfig
import com.iceflow.data.model.AppLockRule
import com.iceflow.data.model.RoutingOutboundTargets
import com.iceflow.data.model.ServerStore
import com.iceflow.ui.component.IceEmptyState
import com.iceflow.ui.component.IcePillTone
import com.iceflow.ui.component.IceStatusPill
import com.iceflow.ui.component.IceTopBar
import com.iceflow.ui.component.SegmentedSelector
import com.iceflow.ui.theme.IceFlowTheme
import com.iceflow.ui.theme.IceRadius
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class InstalledAppEntry(
    val packageName: String,
    val label: String,
    val icon: Bitmap?,
    val isSystemApp: Boolean,
)

/**
 * Android 应用锁（App Lock）管理页：
 * - 统一 64dp 顶栏、4 格微指标诊断卡、带真实应用图标与彩色策略胶囊的规则卡；
 * - 添加应用升级为对齐「选择应用」的全屏多选应用选择器（异步加载图标、搜索、系统应用开关、分段筛选、批量添加）。
 */
@Composable
internal fun AppLockPage(
    appLock: AppLockConfig,
    store: ServerStore,
    diagnostics: AppLockDiagnostics?,
    sharedPackagesFor: (String) -> List<String>,
    onUpdateAppLock: ((AppLockConfig) -> AppLockConfig) -> Unit,
    onBack: () -> Unit,
    vpnConnected: Boolean = false,
) {
    val context = LocalContext.current
    var installedApps by remember { mutableStateOf<List<InstalledAppEntry>>(emptyList()) }
    var appsLoading by remember { mutableStateOf(true) }
    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    var targetPickingRuleId by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            runCatching {
                pm.getInstalledApplications(PackageManager.GET_META_DATA)
                    .filter { it.packageName != context.packageName }
                    .map { info ->
                        InstalledAppEntry(
                            packageName = info.packageName,
                            label = pm.getApplicationLabel(info).toString(),
                            icon = runCatching { pm.getApplicationIcon(info).toBitmap(96, 96) }.getOrNull(),
                            isSystemApp = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                        )
                    }
                    .sortedBy { it.label.lowercase() }
            }.getOrDefault(emptyList())
        }
        installedApps = loaded
        appsLoading = false
    }

    if (pickerOpen) {
        val existingPkgs = remember(appLock.rules) { appLock.rules.map { it.packageName }.toSet() }
        AppLockAppPickerScreen(
            apps = installedApps,
            loading = appsLoading,
            existingLockedPackages = existingPkgs,
            sharedPackagesFor = sharedPackagesFor,
            onConfirmAdd = { packages, defaultAction ->
                pickerOpen = false
                if (packages.isNotEmpty()) {
                    onUpdateAppLock { cfg ->
                        val existing = cfg.rules.map { it.packageName }.toSet()
                        val added = packages.filter { it !in existing }
                            .map { pkg -> AppLockRule(packageName = pkg, action = defaultAction) }
                        cfg.copy(enabled = true, rules = cfg.rules + added)
                    }
                }
            },
            onBack = { pickerOpen = false },
        )
        return
    }

    val targetPickingRule = remember(targetPickingRuleId, appLock.rules) {
        targetPickingRuleId?.let { id -> appLock.rules.firstOrNull { it.id == id } }
    }
    if (targetPickingRule != null) {
        val isBroken = targetPickingRule.targetOutboundId != null &&
            runCatching { RoutingOutboundTargets.resolve(targetPickingRule.targetOutboundId, store) }.getOrNull() == null
        AppLockTargetPickerScreen(
            currentTargetId = targetPickingRule.targetOutboundId,
            isBrokenCurrent = isBroken,
            store = store,
            onSelect = { newTargetId ->
                onUpdateAppLock { cfg ->
                    cfg.copy(
                        rules = cfg.rules.map {
                            if (it.id == targetPickingRule.id) it.copy(targetOutboundId = newTargetId) else it
                        },
                    )
                }
                targetPickingRuleId = null
            },
            onBack = { targetPickingRuleId = null },
        )
        return
    }

    BackHandler(onBack = onBack)

    val appInfoMap = remember(installedApps) { installedApps.associateBy { it.packageName } }
    val brokenBindings = remember(appLock, store) { appLock.invalidBindings(store) }
    val brokenIds = remember(brokenBindings) { brokenBindings.map { it.id }.toSet() }
    val activeBrokenCount = remember(brokenBindings) { brokenBindings.count { it.enabled } }
    var deletingRule by remember { mutableStateOf<AppLockRule?>(null) }
    val enforcingInCore = CoreVariantBridge.supportsAppLock && appLock.enabled && vpnConnected

    val targetOptions = remember(store.servers, store.localGroups, store.subscriptions) {
        buildList<Pair<String?, String>> {
            add(null to "跟随当前代理节点")
            store.servers.forEach { node ->
                val id = "node:${node.id}"
                if (RoutingOutboundTargets.resolve(id, store) != null) {
                    add(id to "节点: ${node.name}")
                }
            }
            (store.localGroups.map { it.id to it.name } + store.subscriptions.map { it.id to it.name }).forEach { (gid, gname) ->
                val id = "group:$gid"
                if (RoutingOutboundTargets.resolve(id, store) != null) {
                    add(id to "分组: $gname")
                }
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding(),
    ) {
        IceTopBar(
            title = "应用锁",
            onBack = onBack,
            actions = {
                IconButton(onClick = { pickerOpen = true }) {
                    Icon(Icons.Default.Add, "添加应用规则", tint = MaterialTheme.colorScheme.primary)
                }
            },
        )

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!CoreVariantBridge.supportsAppLock) {
                item {
                    NoticeBanner(
                        text = "当前内核不支持内核级应用锁（仅 IceCore 通道支持）。",
                        isError = true,
                    )
                }
            }

            if (brokenBindings.isNotEmpty()) {
                item {
                    val bannerText = when {
                        !CoreVariantBridge.supportsAppLock ->
                            "有 ${brokenBindings.size} 条应用锁规则绑定的出口已删除（当前内核不支持应用锁，暂未生效）。请重新选择出口或删除规则。"
                        enforcingInCore && activeBrokenCount > 0 ->
                            "有 $activeBrokenCount 条启用中的应用锁规则绑定出口已删除，内核已自动切换为「阻断保护（Fail-Closed）」防止泄漏，请重新选择出口。"
                        else ->
                            "有 ${brokenBindings.size} 条应用锁规则绑定的出口已删除（当前未生效；启用应用锁并连接 VPN 后将自动阻断保护），请重新选择出口。"
                    }
                    NoticeBanner(text = bannerText, isError = true)
                }
            }

            item {
                Surface(
                    shape = RoundedCornerShape(IceRadius.row),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("启用内核级应用锁", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "受控应用将自动纳入 VPN TUN 捕获范围，由内核强制执行出口策略。",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = appLock.enabled,
                                onCheckedChange = { enabled -> onUpdateAppLock { it.copy(enabled = enabled) } },
                            )
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("收紧策略时关闭旧连接", style = MaterialTheme.typography.bodySmall)
                                Text(
                                    "规则收紧时立即断开受影响应用的既有长连接。",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = appLock.closeConnections,
                                onCheckedChange = { v -> onUpdateAppLock { it.copy(closeConnections = v) } },
                            )
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("未知归属连接严格阻断", style = MaterialTheme.typography.bodySmall)
                                Text(
                                    "当 Android 无法归属连接 UID 时直接阻断（高安全模式）。",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = appLock.strictUnknown,
                                onCheckedChange = { v -> onUpdateAppLock { it.copy(strictUnknown = v) } },
                            )
                        }
                    }
                }
            }

            if (diagnostics != null && appLock.enabled) {
                item {
                    val ext = IceFlowTheme.extColors
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        DiagKpiCard("活跃规则", diagnostics.activeRuleCount.toString(), MaterialTheme.colorScheme.onSurface, Modifier.weight(1f))
                        DiagKpiCard("代理锁定", diagnostics.lockedProxyHits.toString(), MaterialTheme.colorScheme.primary, Modifier.weight(1f))
                        DiagKpiCard("直连放行", diagnostics.lockedDirectHits.toString(), ext.success, Modifier.weight(1f))
                        DiagKpiCard("严格阻断", diagnostics.lockedProxyBlocked.toString(), MaterialTheme.colorScheme.error, Modifier.weight(1f))
                    }
                }
            }

            item {
                NoticeBanner(
                    text = "能力边界：应用锁在 VPN 运行期间于内核生效；若 VPN 断开或被系统回收，内核无法兜底。如需系统级断网保护，请在 Android 系统 VPN 设置中开启「始终开启 VPN」与「阻断未使用 VPN 的连接」。",
                    isError = false,
                )
            }

            if (appLock.rules.isEmpty()) {
                item {
                    IceEmptyState(
                        icon = Icons.Default.Lock,
                        title = "尚未添加应用锁规则",
                        subtitle = "可为特定应用强制指定代理节点、仅直连或严格阻断。",
                        actionLabel = "＋ 添加应用",
                        onAction = { pickerOpen = true },
                    )
                }
            } else {
                items(appLock.rules, key = { it.id }) { rule ->
                    val appEntry = appInfoMap[rule.packageName]
                    val label = appEntry?.label ?: rule.packageName
                    val sharedPeers = remember(rule.packageName) { sharedPackagesFor(rule.packageName) }
                    val isBroken = rule.id in brokenIds
                    AppLockRuleCard(
                        rule = rule,
                        appLabel = label,
                        appIcon = appEntry?.icon,
                        sharedPeers = sharedPeers,
                        isBrokenBinding = isBroken,
                        enforcingInCore = enforcingInCore && rule.enabled,
                        targetLabel = if (isBroken) {
                            if (enforcingInCore && rule.enabled) "出口失效（已阻断保护）" else "出口失效（启用后阻断）"
                        } else {
                            targetOptions.firstOrNull { it.first == rule.targetOutboundId }?.second ?: "跟随当前代理节点"
                        },
                        onUpdate = { updated ->
                            onUpdateAppLock { cfg ->
                                cfg.copy(rules = cfg.rules.map { if (it.id == updated.id) updated else it })
                            }
                        },
                        onPickTarget = { targetPickingRuleId = rule.id },
                        onDelete = { deletingRule = rule },
                    )
                }
            }
        }
    }

    deletingRule?.let { rule ->
        val label = appInfoMap[rule.packageName]?.label ?: rule.packageName
        AlertDialog(
            onDismissRequest = { deletingRule = null },
            title = { Text("删除应用锁规则？") },
            text = { Text("确定移除「$label」（${rule.packageName}）的应用锁策略吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onUpdateAppLock { cfg -> cfg.copy(rules = cfg.rules.filterNot { it.id == rule.id }) }
                        deletingRule = null
                    },
                ) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deletingRule = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun DiagKpiCard(label: String, value: String, valueColor: Color, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Column(
            modifier = Modifier.padding(vertical = 10.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(value, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = valueColor)
            Spacer(Modifier.height(2.dp))
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
}

@Composable
private fun AppLockRuleCard(
    rule: AppLockRule,
    appLabel: String,
    appIcon: Bitmap?,
    sharedPeers: List<String>,
    isBrokenBinding: Boolean,
    enforcingInCore: Boolean,
    targetLabel: String,
    onUpdate: (AppLockRule) -> Unit,
    onPickTarget: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(IceRadius.row),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            1.dp,
            if (isBrokenBinding) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outlineVariant,
        ),
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AppIconBadge(icon = appIcon, size = 38)
                Column(Modifier.weight(1f)) {
                    Text(appLabel, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(rule.packageName, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(38.dp)) {
                    Icon(Icons.Default.Delete, "删除", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                }
                Switch(
                    checked = rule.enabled,
                    onCheckedChange = { enabled -> onUpdate(rule.copy(enabled = enabled)) },
                )
            }

            if (sharedPeers.size > 1) {
                Text(
                    "共享 UID：与 ${sharedPeers.filter { it != rule.packageName }.joinToString(", ")} 共享 UID，策略将同时生效。",
                    style = MaterialTheme.typography.labelSmall,
                    color = IceFlowTheme.extColors.warning,
                )
            }

            // 一键分段切换策略：仅走代理 / 仅直连 / 阻断（无需弹出下拉菜单）
            SegmentedSelector(
                options = listOf("仅走代理", "仅直连", "严格阻断"),
                selectedIndex = when (rule.action) {
                    AppLockAction.PROXY_ONLY -> 0
                    AppLockAction.DIRECT_ONLY -> 1
                    AppLockAction.BLOCK -> 2
                },
                onSelect = { idx ->
                    val nextAction = when (idx) {
                        0 -> AppLockAction.PROXY_ONLY
                        1 -> AppLockAction.DIRECT_ONLY
                        else -> AppLockAction.BLOCK
                    }
                    if (nextAction != rule.action) onUpdate(rule.copy(action = nextAction))
                },
                modifier = Modifier.fillMaxWidth(),
            )

            // 仅走代理时展示精致的出口选择条，点按进入全屏可搜索的节点/分组选择页
            if (rule.action == AppLockAction.PROXY_ONLY) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (isBrokenBinding) MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f) else MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onPickTarget),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = if (isBrokenBinding) Icons.Default.Warning else Icons.Default.Hub,
                            contentDescription = null,
                            tint = if (isBrokenBinding) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "代理出口",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isBrokenBinding) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            text = targetLabel,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = if (isBrokenBinding) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(2f, fill = false),
                        )
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = "选择出口",
                            tint = if (isBrokenBinding) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * 全屏可搜索的代理出口选择页（供应用锁选择「跟随当前代理节点 / 指定分组 / 指定节点」）。
 */
@Composable
private fun AppLockTargetPickerScreen(
    currentTargetId: String?,
    isBrokenCurrent: Boolean,
    store: ServerStore,
    onSelect: (String?) -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    var query by rememberSaveable { mutableStateOf("") }
    val q = query.trim().lowercase()

    val groups = remember(store.localGroups, store.subscriptions, q) {
        (store.localGroups.map { it.id to it.name } + store.subscriptions.map { it.id to it.name })
            .filter { (gid, name) ->
                RoutingOutboundTargets.resolve("group:$gid", store) != null &&
                    (q.isEmpty() || name.lowercase().contains(q))
            }
    }
    val nodes = remember(store.servers, q) {
        store.servers.filter { node ->
            RoutingOutboundTargets.resolve("node:${node.id}", store) != null &&
                (q.isEmpty() || node.name.lowercase().contains(q) || node.protocol.label.lowercase().contains(q))
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding(),
    ) {
        IceTopBar(title = "选择代理出口", onBack = onBack, isModal = true)

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("搜索节点或分组名称…", style = MaterialTheme.typography.bodySmall) },
            leadingIcon = { Icon(Icons.Default.Search, null, Modifier.size(18.dp)) },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { query = "" }) {
                        Icon(Icons.Default.Close, "清除", Modifier.size(16.dp))
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        )

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (isBrokenCurrent) {
                item(key = "broken_banner") {
                    NoticeBanner(
                        text = "当前绑定的出口节点或分组已删除，请在下方重新选择一个有效出口。",
                        isError = true,
                    )
                }
            }

            if (q.isEmpty() || "跟随当前代理节点".contains(q)) {
                item(key = "target:default") {
                    TargetOptionRow(
                        title = "跟随当前代理节点",
                        subtitle = "自动使用主页当前选中的代理节点",
                        badge = "默认",
                        selected = currentTargetId == null,
                        icon = Icons.Default.Hub,
                        onClick = { onSelect(null) },
                    )
                }
            }

            if (groups.isNotEmpty()) {
                item(key = "header:groups") {
                    Text(
                        "分组 / 策略组",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp, start = 4.dp),
                    )
                }
                items(groups, key = { "group:${it.first}" }) { (gid, name) ->
                    val id = "group:$gid"
                    val count = store.servers.count { it.groupId == gid || it.subscriptionId == gid }
                    TargetOptionRow(
                        title = name,
                        subtitle = "$count 个节点",
                        badge = "分组",
                        selected = currentTargetId == id,
                        icon = Icons.Default.Folder,
                        onClick = { onSelect(id) },
                    )
                }
            }

            if (nodes.isNotEmpty()) {
                item(key = "header:nodes") {
                    Text(
                        "指定节点",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp, bottom = 2.dp, start = 4.dp),
                    )
                }
                items(nodes, key = { "node:${it.id}" }) { node ->
                    val id = "node:${node.id}"
                    val latency = node.latencyMs?.let { if (it > 0) "${it} ms" else "超时" }
                    TargetOptionRow(
                        title = node.name,
                        subtitle = listOfNotNull(node.protocol.label, latency).joinToString(" · "),
                        badge = node.protocol.label,
                        selected = currentTargetId == id,
                        icon = Icons.Default.Public,
                        onClick = { onSelect(id) },
                    )
                }
            }

            if (groups.isEmpty() && nodes.isEmpty() && q.isNotEmpty()) {
                item(key = "empty") {
                    IceEmptyState(
                        icon = Icons.Default.Search,
                        title = "未找到匹配的节点或分组",
                        actionLabel = "清除搜索",
                        onAction = { query = "" },
                    )
                }
            }
        }
    }
}

@Composable
private fun TargetOptionRow(
    title: String,
    subtitle: String,
    badge: String,
    selected: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(IceRadius.row),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(IceRadius.row)).clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IceStatusPill(badge, if (selected) IcePillTone.PRIMARY else IcePillTone.MUTED)
            if (selected) {
                Icon(Icons.Default.Check, "已选中", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun AppIconBadge(icon: Bitmap?, size: Int) {
    if (icon != null) {
        Image(
            bitmap = icon.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.size(size.dp).clip(RoundedCornerShape(10.dp)),
        )
    } else {
        Box(
            modifier = Modifier
                .size(size.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Default.Apps, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size((size * 0.55f).dp))
        }
    }
}

@Composable
private fun NoticeBanner(text: String, isError: Boolean) {
    Surface(
        shape = RoundedCornerShape(IceRadius.row),
        color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (isError) {
                Icon(Icons.Default.Warning, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
            }
            Text(
                text,
                style = MaterialTheme.typography.labelSmall,
                color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 对齐 [com.iceflow.ui.screen.AppSelectorScreen] 设计的全屏应用锁多选器：
 * - 真实应用图标 + 搜索 + 系统应用开关 + 「全部 / 未锁定 / 已锁定」分段筛选；
 * - 顶部可选默认锁定策略（仅走代理 / 仅直连 / 严格阻断）；
 * - 支持多选后一键批量添加。
 */
@Composable
private fun AppLockAppPickerScreen(
    apps: List<InstalledAppEntry>,
    loading: Boolean,
    existingLockedPackages: Set<String>,
    sharedPackagesFor: (String) -> List<String>,
    onConfirmAdd: (List<String>, AppLockAction) -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var showSystemApps by rememberSaveable { mutableStateOf(false) }
    var filterIndex by rememberSaveable { mutableIntStateOf(0) } // 0=全部 1=未锁定 2=已锁定
    var selectedPackages by remember { mutableStateOf<Set<String>>(emptySet()) }
    var defaultAction by remember { mutableStateOf(AppLockAction.PROXY_ONLY) }

    val filtered = remember(apps, searchQuery, showSystemApps, filterIndex, existingLockedPackages) {
        val q = searchQuery.trim().lowercase()
        apps.filter { app ->
            (showSystemApps || !app.isSystemApp) &&
                when (filterIndex) {
                    1 -> app.packageName !in existingLockedPackages
                    2 -> app.packageName in existingLockedPackages
                    else -> true
                } &&
                (q.isEmpty() || app.label.lowercase().contains(q) || app.packageName.lowercase().contains(q))
        }
    }

    val actionLabel = when (defaultAction) {
        AppLockAction.PROXY_ONLY -> "仅走代理"
        AppLockAction.DIRECT_ONLY -> "仅直连"
        AppLockAction.BLOCK -> "严格阻断"
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding(),
    ) {
        IceTopBar(
            title = "添加应用锁",
            onBack = onBack,
            isModal = true,
            actions = {
                TextButton(
                    enabled = selectedPackages.isNotEmpty(),
                    onClick = { onConfirmAdd(selectedPackages.toList(), defaultAction) },
                ) {
                    Text(
                        if (selectedPackages.isEmpty()) "完成" else "添加 (${selectedPackages.size})",
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
        )

        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("搜索应用名或包名…", style = MaterialTheme.typography.bodySmall) },
                leadingIcon = { Icon(Icons.Default.Search, null, Modifier.size(18.dp)) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Default.Close, "清除", Modifier.size(16.dp))
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "已选 ${selectedPackages.size} · 共 ${filtered.size} 个应用",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("系统应用", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(6.dp))
                    Switch(checked = showSystemApps, onCheckedChange = { showSystemApps = it })
                }
            }

            SegmentedSelector(
                options = listOf("全部", "未锁定", "已锁定"),
                selectedIndex = filterIndex,
                onSelect = { filterIndex = it },
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("默认策略:", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                listOf(
                    AppLockAction.PROXY_ONLY to "仅走代理",
                    AppLockAction.DIRECT_ONLY to "仅直连",
                    AppLockAction.BLOCK to "阻断",
                ).forEach { (act, label) ->
                    FilterChip(
                        selected = defaultAction == act,
                        onClick = { defaultAction = act },
                        label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                    )
                }
            }
        }

        if (loading) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else if (filtered.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                IceEmptyState(
                    icon = Icons.Default.Search,
                    title = "未找到匹配的应用",
                    subtitle = if (showSystemApps) "试试更换搜索关键词" else "可尝试开启右上角「系统应用」开关",
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(filtered, key = { it.packageName }) { app ->
                    val alreadyLocked = app.packageName in existingLockedPackages
                    val checked = app.packageName in selectedPackages
                    val sharedCount = remember(app.packageName) { sharedPackagesFor(app.packageName).size }
                    Surface(
                        shape = RoundedCornerShape(IceRadius.row),
                        color = if (checked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f) else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(
                            1.dp,
                            if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !alreadyLocked) {
                                selectedPackages = if (checked) selectedPackages - app.packageName else selectedPackages + app.packageName
                            },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            AppIconBadge(icon = app.icon, size = 38)
                            Column(Modifier.weight(1f)) {
                                Text(app.label, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        app.packageName,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (sharedCount > 1) {
                                        IceStatusPill("共享 UID", IcePillTone.WARNING)
                                    }
                                }
                            }
                            if (alreadyLocked) {
                                IceStatusPill("已锁定", IcePillTone.MUTED)
                            } else {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = { isChecked ->
                                        selectedPackages = if (isChecked) selectedPackages + app.packageName else selectedPackages - app.packageName
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        if (selectedPackages.isNotEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shadowElevation = 6.dp,
            ) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Button(
                        onClick = { onConfirmAdd(selectedPackages.toList(), defaultAction) },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                    ) {
                        Text("添加 ${selectedPackages.size} 个应用（$actionLabel）", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}
