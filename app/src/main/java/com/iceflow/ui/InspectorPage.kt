package com.iceflow.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.iceflow.core.CoreVariantBridge
import com.iceflow.data.model.AppLockAction
import com.iceflow.data.model.ServerStore
import com.iceflow.service.LogEntry
import com.iceflow.service.TrafficSnapshot
import com.iceflow.service.VpnState
import com.iceflow.ui.component.IceEmptyState
import com.iceflow.ui.component.IcePillTone
import com.iceflow.ui.component.IceStatusPill
import com.iceflow.ui.component.IceTopBar
import com.iceflow.ui.component.SegmentedSelector
import com.iceflow.ui.theme.IceFlowTheme
import com.iceflow.ui.theme.IceRadius
import com.iceflow.util.formatBytes
import kotlinx.coroutines.launch

/**
 * 统一连接与运行状态监视器（实时连接 / 策略组 / 环形日志）。
 *
 * - 统一 64dp [IceTopBar] 与语义色出口胶囊（PROXY 蓝 / DIRECT 绿 / BLOCK 红）；
 * - 仅在页面可见时通过 [onVisibleChange] 激活内核快照采样，离开即停；
 * - 日志页智能贴底检测，离底浏览时不强制打断并提供「回到底部」悬浮按钮。
 */
@Composable
internal fun InspectorPage(
    vpnState: VpnState,
    traffic: TrafficSnapshot,
    store: ServerStore,
    connections: List<LiveConnectionItem>,
    logs: List<LogEntry>,
    onVisibleChange: (Boolean) -> Unit,
    onCloseConnection: (String) -> Unit,
    onCloseAllConnections: () -> Unit,
    onQuickLockApp: (packageName: String, action: AppLockAction) -> Unit,
    onClearLogs: () -> Unit,
    onBack: () -> Unit,
) {
    DisposableEffect(Unit) {
        onVisibleChange(true)
        onDispose { onVisibleChange(false) }
    }
    BackHandler(onBack = onBack)

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var search by rememberSaveable { mutableStateOf("") }
    var logLevelFilter by rememberSaveable { mutableStateOf("ALL") }
    var confirmCloseAll by remember { mutableStateOf(false) }
    var confirmClearLogs by remember { mutableStateOf(false) }
    val context = LocalContext.current

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .navigationBarsPadding(),
    ) {
        IceTopBar(
            title = "连接与监视器",
            onBack = onBack,
            actions = {
                if (selectedTab == 0 && connections.isNotEmpty()) {
                    TextButton(onClick = { confirmCloseAll = true }) {
                        Text("全部断开", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Medium)
                    }
                } else if (selectedTab == 2) {
                    TextButton(
                        enabled = logs.isNotEmpty(),
                        onClick = {
                            val cm = context.getSystemService(ClipboardManager::class.java)
                            val body = logs.joinToString("\n") { it.formattedLine }
                            cm?.setPrimaryClip(ClipData.newPlainText("IceFlow Logs", body))
                            android.widget.Toast.makeText(context, "已复制 ${logs.size} 条日志", android.widget.Toast.LENGTH_SHORT).show()
                        },
                    ) { Text("复制") }
                    IconButton(enabled = logs.isNotEmpty(), onClick = { confirmClearLogs = true }) {
                        Icon(Icons.Default.Delete, "清空日志", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            },
        )

        SegmentedSelector(
            options = listOf("连接 (${connections.size})", "策略组", "日志 (${logs.size})"),
            selectedIndex = selectedTab,
            onSelect = { selectedTab = it },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
        )

        when (selectedTab) {
            0 -> ConnectionsTab(
                vpnState = vpnState,
                connections = connections,
                search = search,
                onSearchChange = { search = it },
                onCloseConnection = onCloseConnection,
                onQuickLockApp = onQuickLockApp,
                modifier = Modifier.weight(1f),
            )
            1 -> GroupsOverviewTab(
                traffic = traffic,
                store = store,
                modifier = Modifier.weight(1f),
            )
            else -> RingLogsTab(
                logs = logs,
                levelFilter = logLevelFilter,
                onLevelFilterChange = { logLevelFilter = it },
                search = search,
                onSearchChange = { search = it },
                modifier = Modifier.weight(1f),
            )
        }
    }

    if (confirmCloseAll) {
        AlertDialog(
            onDismissRequest = { confirmCloseAll = false },
            title = { Text("断开全部活跃连接？") },
            text = { Text("将立即中断当前 ${connections.size} 条活跃连接，正在进行的下载或长连接会被重置。") },
            confirmButton = {
                TextButton(onClick = { confirmCloseAll = false; onCloseAllConnections() }) {
                    Text("全部断开", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmCloseAll = false }) { Text("取消") } },
        )
    }

    if (confirmClearLogs) {
        AlertDialog(
            onDismissRequest = { confirmClearLogs = false },
            title = { Text("清空运行日志？") },
            text = { Text("确定清空当前内存和本地缓存中的运行日志吗？") },
            confirmButton = {
                TextButton(onClick = { confirmClearLogs = false; onClearLogs() }) {
                    Text("清空", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmClearLogs = false }) { Text("取消") } },
        )
    }
}

private fun outboundTone(outbound: String): IcePillTone = when {
    outbound.equals("DIRECT", ignoreCase = true) -> IcePillTone.SUCCESS
    outbound.equals("REJECT", ignoreCase = true) || outbound.equals("BLOCK", ignoreCase = true) -> IcePillTone.ERROR
    else -> IcePillTone.PRIMARY
}

@Composable
private fun ConnectionsTab(
    vpnState: VpnState,
    connections: List<LiveConnectionItem>,
    search: String,
    onSearchChange: (String) -> Unit,
    onCloseConnection: (String) -> Unit,
    onQuickLockApp: (String, AppLockAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val filtered = remember(connections, search) {
        val q = search.trim().lowercase()
        if (q.isEmpty()) connections
        else connections.filter { item ->
            item.host.lowercase().contains(q) ||
                item.outbound.lowercase().contains(q) ||
                item.rule.lowercase().contains(q) ||
                item.processPath.orEmpty().lowercase().contains(q)
        }
    }

    Column(modifier.fillMaxSize()) {
        OutlinedTextField(
            value = search,
            onValueChange = onSearchChange,
            placeholder = { Text("搜索域名 / 出站 / 应用包名…", style = MaterialTheme.typography.bodySmall) },
            leadingIcon = { Icon(Icons.Default.Search, null, modifier = Modifier.size(18.dp)) },
            trailingIcon = {
                if (search.isNotEmpty()) {
                    IconButton(onClick = { onSearchChange("") }) {
                        Icon(Icons.Default.Close, "清除", modifier = Modifier.size(16.dp))
                    }
                }
            },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
        )

        if (vpnState !is VpnState.Connected) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                IceEmptyState(
                    icon = Icons.Default.WifiOff,
                    title = "VPN 尚未连接",
                    subtitle = "连接 VPN 后将在此实时展示所有活跃连接、规则命中与流量统计。",
                )
            }
            return
        }
        if (!CoreVariantBridge.supportsLiveConnections) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                IceEmptyState(
                    icon = Icons.Default.Hub,
                    title = "当前内核不支持实时连接观测",
                    subtitle = "实时连接与单条断开仅在 IceCore 通道可用。",
                )
            }
            return
        }
        if (filtered.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                IceEmptyState(
                    icon = Icons.Default.Hub,
                    title = if (search.isBlank()) "暂无活跃连接" else "没有匹配的连接",
                    subtitle = if (search.isBlank()) "当设备产生网络请求时会实时出现在此列表。" else "试试清空搜索关键词。",
                    actionLabel = if (search.isNotBlank()) "清除搜索" else null,
                    onAction = if (search.isNotBlank()) ({ onSearchChange("") }) else null,
                )
            }
            return
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(filtered, key = { it.id }) { conn ->
                Surface(
                    shape = RoundedCornerShape(IceRadius.row),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                "${conn.host}:${conn.port}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            IceStatusPill(
                                text = conn.outbound.ifBlank { "PROXY" }.uppercase(),
                                tone = outboundTone(conn.outbound),
                            )
                            IconButton(
                                onClick = { onCloseConnection(conn.id) },
                                modifier = Modifier.size(40.dp),
                            ) {
                                Icon(Icons.Default.Close, "断开连接", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "${conn.network.uppercase()} · 规则: ${conn.rule.ifBlank { "MATCH" }}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                "↑${formatBytes(conn.uploadBytes)}  ↓${formatBytes(conn.downloadBytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        val pkg = conn.processPath?.substringBefore(',')?.trim().orEmpty()
                        if (pkg.isNotEmpty() || conn.processId != null) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                IceStatusPill(
                                    text = buildString {
                                        if (pkg.isNotEmpty()) append(pkg)
                                        if (conn.processId != null) append(" · UID ${conn.processId}")
                                    },
                                    tone = IcePillTone.MUTED,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Spacer(Modifier.weight(1f))
                                if (conn.appLockId != null) {
                                    IceStatusPill("已锁定", IcePillTone.SUCCESS, leadingIcon = Icons.Default.Lock)
                                } else if (pkg.isNotEmpty()) {
                                    IceStatusPill(
                                        text = "锁代理",
                                        tone = IcePillTone.PRIMARY,
                                        leadingIcon = Icons.Default.Lock,
                                        modifier = Modifier.clickable { onQuickLockApp(pkg, AppLockAction.PROXY_ONLY) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupsOverviewTab(
    traffic: TrafficSnapshot,
    store: ServerStore,
    modifier: Modifier = Modifier,
) {
    val compositeNodes = remember(store.servers) { store.servers.filter { it.composition != null } }
    val balancedGroups = remember(store.localGroups) { store.localGroups.filter { it.balanceStrategy != null } }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Text("活跃出站统计", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (traffic.byOutbound.isEmpty()) {
            item {
                IceEmptyState(
                    icon = Icons.Default.Hub,
                    title = "暂无出站流量统计",
                    subtitle = "连接后将自动拆分展示 proxy / direct / block 及自定义策略出口流量。",
                )
            }
        } else {
            items(traffic.byOutbound.entries.toList(), key = { it.key }) { (tag, bytes) ->
                Surface(
                    shape = RoundedCornerShape(IceRadius.row),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        IceStatusPill(tag.uppercase(), outboundTone(tag))
                        Spacer(Modifier.weight(1f))
                        Text(
                            "↑${formatBytes(bytes.first)}  ↓${formatBytes(bytes.second)}",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }

        if (compositeNodes.isNotEmpty() || balancedGroups.isNotEmpty()) {
            item {
                Spacer(Modifier.height(6.dp))
                Text("已配置策略组与链式组合", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            items(balancedGroups, key = { "grp:${it.id}" }) { group ->
                Surface(
                    shape = RoundedCornerShape(IceRadius.row),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(group.name, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            IceStatusPill(group.balanceStrategy?.name.orEmpty(), IcePillTone.PRIMARY)
                            IceStatusPill("成员 ${group.balanceNodeIds.size.takeIf { it > 0 } ?: "全部"}", IcePillTone.MUTED)
                        }
                    }
                }
            }
            items(compositeNodes, key = { "comp:${it.id}" }) { node ->
                val comp = node.composition!!
                Surface(
                    shape = RoundedCornerShape(IceRadius.row),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(node.name, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            IceStatusPill(comp.kind.name, IcePillTone.PRIMARY)
                            IceStatusPill(comp.strategy.name, IcePillTone.MUTED)
                            IceStatusPill("${comp.serverIds.size} 节点", IcePillTone.MUTED)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RingLogsTab(
    logs: List<LogEntry>,
    levelFilter: String,
    onLevelFilterChange: (String) -> Unit,
    search: String,
    onSearchChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val filtered = remember(logs, levelFilter, search) {
        val q = search.trim().lowercase()
        logs.filter { entry ->
            (levelFilter == "ALL" || entry.level.equals(levelFilter, ignoreCase = true)) &&
                (q.isEmpty() || entry.message.lowercase().contains(q))
        }
    }
    val isAtBottom by remember {
        derivedStateOf {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            val total = listState.layoutInfo.totalItemsCount
            total == 0 || lastVisible >= total - 2
        }
    }
    LaunchedEffect(filtered.size) {
        if (isAtBottom && filtered.isNotEmpty()) {
            listState.scrollToItem(filtered.lastIndex)
        }
    }

    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf("ALL", "INFO", "WARN", "ERROR").forEach { level ->
                    FilterChip(
                        selected = levelFilter == level,
                        onClick = { onLevelFilterChange(level) },
                        label = { Text(level, style = MaterialTheme.typography.labelSmall) },
                    )
                }
            }
            OutlinedTextField(
                value = search,
                onValueChange = onSearchChange,
                placeholder = { Text("过滤日志关键字…", style = MaterialTheme.typography.bodySmall) },
                leadingIcon = { Icon(Icons.Default.Search, null, Modifier.size(18.dp)) },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            )
            if (filtered.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    IceEmptyState(
                        icon = Icons.Default.Search,
                        title = "暂无日志记录",
                        subtitle = "运行事件与连接状态将实时缓存在内存中（最多 500 条）。",
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(filtered, key = { it.id }) { entry ->
                        val color = when (entry.level.uppercase()) {
                            "ERROR" -> MaterialTheme.colorScheme.error
                            "WARN" -> IceFlowTheme.extColors.warning
                            else -> MaterialTheme.colorScheme.onSurface
                        }
                        Text(
                            entry.formattedLine,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = color,
                        )
                    }
                }
            }
        }

        if (!isAtBottom && filtered.isNotEmpty()) {
            FloatingActionButton(
                onClick = { scope.launch { listState.animateScrollToItem(filtered.lastIndex) } },
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp)
                    .size(44.dp),
            ) {
                Icon(Icons.Default.ArrowDownward, "回到底部", modifier = Modifier.size(20.dp))
            }
        }
    }
}
