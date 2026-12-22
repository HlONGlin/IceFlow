package com.iceflow.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.iceflow.ui.theme.IceRadius
import com.iceflow.ui.theme.IceFlowTheme
import com.iceflow.ui.component.IceTopBar
import com.iceflow.i18n.LocalLanguage
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import com.iceflow.data.model.*
import com.iceflow.data.repository.RoutingResources
import com.iceflow.data.repository.RemoteRoutingRuleSetRepository
import com.iceflow.service.RemoteRuleSetScheduler
import com.iceflow.i18n.T
import com.iceflow.i18n.Tf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable internal fun RoutingPage(
    settings: AppSettings,
    store: ServerStore,
    update: ((AppSettings) -> AppSettings) -> Unit,
    resources: RoutingResources,
    ruleSets: RemoteRoutingRuleSetRepository,
    editing: (Boolean) -> Unit,
    onSelectProfile: (String?) -> Unit = {},
    onCreateProfile: (String) -> Unit = {},
    onDeleteProfile: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val clipboard = remember { context.getSystemService(ClipboardManager::class.java) }
    var menu by remember { mutableStateOf(false) }
    var editor by rememberSaveable { mutableStateOf(false) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var resourcePage by rememberSaveable { mutableStateOf(false) }
    var ruleSetPage by rememberSaveable { mutableStateOf(false) }
    var pendingProfile by rememberSaveable { mutableStateOf<String?>(null) }
    var createProfileDialog by remember { mutableStateOf(false) }
    var newProfileName by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf<String?>(null) }
    var incoming by remember { mutableStateOf<List<RoutingRule>?>(null) }
    var deleting by remember { mutableStateOf<RoutingRule?>(null) }
    val activeProfile = settings.activeRoutingProfile
    val activeRules = activeProfile?.rules ?: settings.routingRules
    val addLabel = T("route.add")
    val actionsLabel = T("route.actions")
    val routeTitle = T("routes.rule")
    val importFailed = T("route.importFailed")
    val noImport = T("route.noImport")
    val copiedFormat = T("route.copied")
    val importText = T("route.importText")
    val description = T("route.description")
    val empty = T("route.empty")
    DisposableEffect(editor, resourcePage, ruleSetPage) { editing(editor || resourcePage || ruleSetPage); onDispose { editing(false) } }
    fun commit(rules: List<RoutingRule>) {
        update { current ->
            val currentProfile = current.activeRoutingProfile
            if (currentProfile != null) {
                current.copy(
                    routingProfiles = current.routingProfiles.map {
                        if (it.id == currentProfile.id) it.copy(rules = rules) else it
                    },
                    bypassLan = rules.firstOrNull { r -> r.id == "builtin:private" }?.enabled ?: current.bypassLan,
                )
            } else {
                current.copy(
                    routingRules = rules,
                    bypassLan = rules.firstOrNull { r -> r.id == "builtin:private" }?.enabled ?: true,
                )
            }
        }
    }
    if (resourcePage) { RoutingResourcePage(resources) { resourcePage = false }; return }
    if (ruleSetPage) { RoutingRuleSetPage(settings, update, ruleSets) { ruleSetPage = false }; return }
    if (editor) {
        val initial = remember(editingId, activeProfile?.id) { activeRules.firstOrNull { it.id == editingId } ?: RoutingRule(action = RouteAction.PROXY) }
        RuleEditor(initial, store, { editor = false }) { rule ->
            val list = activeRules.toMutableList(); val index = list.indexOfFirst { it.id == rule.id }
            if (index >= 0) list[index] = rule else list.add(0, rule)
            commit(list); editor = false
        }; return
    }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(
            Modifier.fillMaxWidth().height(68.dp).background(MaterialTheme.colorScheme.surface).padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 多路由方案快速切换栏（与右侧操作图标同行，节省纵向空间）
            androidx.compose.foundation.lazy.LazyRow(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                item(key = "profile:default") {
                    FilterChip(
                        selected = settings.activeRoutingProfileId == null,
                        onClick = { onSelectProfile(null) },
                        label = { Text("默认方案", style = MaterialTheme.typography.labelSmall) },
                    )
                }
                items(settings.routingProfiles.size, key = { settings.routingProfiles[it].id }) { idx ->
                    val prof = settings.routingProfiles[idx]
                    FilterChip(
                        selected = settings.activeRoutingProfileId == prof.id,
                        onClick = { onSelectProfile(prof.id) },
                        label = { Text(prof.name, style = MaterialTheme.typography.labelSmall) },
                        trailingIcon = {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = "删除方案",
                                modifier = Modifier.clickable { pendingProfile = prof.id }.padding(6.dp).size(16.dp),
                            )
                        },
                    )
                }
                item(key = "profile:add") {
                    AssistChip(
                        onClick = { newProfileName = ""; createProfileDialog = true },
                        leadingIcon = { Icon(Icons.Default.Add, null, Modifier.size(14.dp)) },
                        label = { Text("新建方案", style = MaterialTheme.typography.labelSmall) },
                    )
                }
            }
            Spacer(Modifier.width(4.dp))
            IconButton({ editingId = null; editor = true }) { Icon(Icons.Default.Add, addLabel, tint = MaterialTheme.colorScheme.primary) }
            Box {
                IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, actionsLabel, tint = MaterialTheme.colorScheme.primary) }
                IceDropdownMenu(menu, { menu = false }) {
                    IceMenuItem(T("route.disableAll"), Icons.Default.Close) { menu = false; commit(activeRules.map { it.copy(enabled = false) }) }
                    IceMenuItem(T("route.enableAll"), Icons.Default.Check) { menu = false; commit(activeRules.map { it.copy(enabled = true) }) }
                    HorizontalDivider(Modifier.padding(horizontal = 12.dp), color = MaterialTheme.colorScheme.outlineVariant)
                    IceMenuItem(T("route.importJson"), Icons.Default.Add) {
                        menu = false
                        runCatching { RoutingRules.decode(clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()) }.onSuccess { incoming = it }.onFailure { notice = it.message ?: importFailed }
                    }
                    IceMenuItem(T("route.importClash"), Icons.Default.Add) {
                        menu = false
                        runCatching {
                            val text = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                            com.iceflow.data.ClashYamlParser.parseRules(text)
                        }.onSuccess { rules ->
                            if (rules.isEmpty()) notice = noImport
                            else incoming = rules
                        }.onFailure { notice = it.message ?: importFailed }
                    }
                    IceMenuItem(T("route.export"), Icons.Default.Send) { menu = false; clipboard?.setPrimaryClip(ClipData.newPlainText(routeTitle, RoutingRules.encode(activeRules))); notice = String.format(copiedFormat, activeRules.size) }
                    IceMenuItem(T("route.resources"), Icons.Default.Settings) { menu = false; resourcePage = true }
                    IceMenuItem(T("route.ruleSets"), Icons.Default.List) { menu = false; ruleSetPage = true }
                }
            }
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
             item { Text(description, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(IceRadius.row)).padding(14.dp)) }
             if (activeRules.isEmpty()) item { Text(empty, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(16.dp)) }
            itemsIndexed(activeRules, key = { _, rule -> rule.id }) { index, rule ->
                 Surface(shape = RoundedCornerShape(IceRadius.row), color = MaterialTheme.colorScheme.surface, shadowElevation = 1.dp, border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                    Column(Modifier.fillMaxWidth().padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(rule.name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                              IconButton({ editingId = rule.id; editor = true }, Modifier.size(48.dp)) { Icon(Icons.Default.Edit, T("common.edit") + " " + rule.name, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp)) }
                            IconButton({ deleting = rule }, Modifier.size(48.dp)) { Icon(Icons.Default.Delete, T("common.delete") + " " + rule.name, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(17.dp)) }
                        }
                         Text(rule.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(vertical = 8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                             val targetName = rule.outboundTargetId?.let { id ->
                                 when {
                                     id.startsWith("node:") -> store.servers.firstOrNull { it.id == id.removePrefix("node:") }?.name
                                     id.startsWith("group:") -> (store.localGroups.firstOrNull { it.id == id.removePrefix("group:") }?.name ?: store.subscriptions.firstOrNull { it.id == id.removePrefix("group:") }?.name)
                                     else -> null
                                 }
                             }
                             val missingTarget = rule.outboundTargetId != null && (targetName == null || RoutingOutboundTargets.resolve(rule.outboundTargetId, store) == null)
                             val actionLabel = T(when (rule.action) { RouteAction.PROXY -> "route.targetProxy"; RouteAction.DIRECT -> "route.targetDirect"; RouteAction.BLOCK -> "route.targetBlock" })
                             Text(if (missingTarget) T("route.targetMissing") else targetName ?: actionLabel, color = if (missingTarget || rule.action == RouteAction.BLOCK) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                             TextButton(enabled = index > 0, onClick = { val list = activeRules.toMutableList(); java.util.Collections.swap(list, index, index - 1); commit(list) }, contentPadding = PaddingValues(4.dp)) { Text(T("route.moveUp"), style = MaterialTheme.typography.labelSmall) }
                             TextButton(enabled = index < activeRules.lastIndex, onClick = { val list = activeRules.toMutableList(); java.util.Collections.swap(list, index, index + 1); commit(list) }, contentPadding = PaddingValues(4.dp)) { Text(T("route.moveDown"), style = MaterialTheme.typography.labelSmall) }
                            Switch(rule.enabled, { enabled -> commit(activeRules.map { if (it.id == rule.id) it.copy(enabled = enabled) else it }) })
                        }
                    }
                }
            }
        }
    }
    settings.routingProfiles.firstOrNull { it.id == pendingProfile }?.let { profile ->
        val active = settings.activeRoutingProfileId == profile.id
        val lang = LocalLanguage.current.tag
        AlertDialog(
            onDismissRequest = { pendingProfile = null },
            icon = { Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error) },
            title = { Text(when (lang) {
                "en" -> "Delete routing profile?"
                "zh-TW" -> "刪除路由方案？"
                else -> "删除路由方案？"
            }) },
            text = {
                Text(when (lang) {
                    "en" -> "Delete “${profile.name}”?" + if (active) " Routing will switch to the default profile." else ""
                    "zh-TW" -> "確定刪除「${profile.name}」？" + if (active) "刪除後將切回預設方案。" else ""
                    else -> "确定删除「${profile.name}」？" + if (active) "删除后将切回默认方案。" else ""
                }, modifier = Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = {
                TextButton(onClick = { pendingProfile = null; onDeleteProfile(profile.id) }) {
                    Text(T("common.delete"), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { pendingProfile = null }) { Text(T("common.cancel")) } },
        )
    }
    if (createProfileDialog) {
        AlertDialog(
            onDismissRequest = { createProfileDialog = false },
            title = { Text("新建路由方案") },
            text = {
                OutlinedTextField(
                    value = newProfileName,
                    onValueChange = { newProfileName = it },
                    label = { Text("方案名称（将复制当前规则）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = newProfileName.isNotBlank(),
                    onClick = { onCreateProfile(newProfileName.trim()); createProfileDialog = false },
                ) { Text(T("common.ok")) }
            },
            dismissButton = { TextButton(onClick = { createProfileDialog = false }) { Text(T("common.cancel")) } },
        )
    }
    notice?.let { message -> AlertDialog(onDismissRequest = { notice = null }, title = { Text(routeTitle) }, text = { Text(message) }, confirmButton = { TextButton({ notice = null }) { Text(T("common.ok")) } }) }
    incoming?.let { rules -> AlertDialog(onDismissRequest = { incoming = null }, title = { Text(Tf("route.importTitle", rules.size)) }, text = { Text(importText) }, confirmButton = { TextButton({ commit(rules + activeRules); incoming = null }) { Text(T("route.append")) } }, dismissButton = { Row { TextButton({ incoming = null }) { Text(T("common.cancel")) }; TextButton({ commit(rules); incoming = null }) { Text(T("route.replace")) } } }) }
    deleting?.let { rule -> AlertDialog(onDismissRequest = { deleting = null }, title = { Text(T("route.deleteTitle")) }, text = { Text(rule.name) }, confirmButton = { TextButton({ commit(activeRules.filterNot { it.id == rule.id }); deleting = null }) { Text(T("common.delete")) } }, dismissButton = { TextButton({ deleting = null }) { Text(T("common.cancel")) } }) }
}

@Composable internal fun EditorHeader(title: String, onBack: () -> Unit, onSave: (() -> Unit)? = null) {
    IceTopBar(title, onBack, isModal = true) {
        if (onSave != null) IconButton(onSave) { Icon(Icons.Default.Check, T("common.save"), tint = MaterialTheme.colorScheme.primary) }
    }
}

@Composable internal fun EditorInput(
    label: String, value: String, change: (String) -> Unit, hint: String = "",
    multiline: Boolean = false, sensitive: Boolean = false,
) {
    var revealed by remember(label, sensitive) { mutableStateOf(false) }
    OutlinedTextField(
        value, change, modifier = Modifier.fillMaxWidth(),
        label = { Text(label, style = MaterialTheme.typography.bodySmall) },
        placeholder = { Text(hint, style = MaterialTheme.typography.bodySmall) },
        textStyle = MaterialTheme.typography.bodySmall,
        singleLine = !multiline, minLines = if (multiline) 3 else 1, maxLines = if (multiline) 8 else 1,
        shape = RoundedCornerShape(12.dp),
        keyboardOptions = if (sensitive) KeyboardOptions(keyboardType = KeyboardType.Password) else KeyboardOptions.Default,
        visualTransformation = if (sensitive && !revealed) PasswordVisualTransformation() else VisualTransformation.None,
        trailingIcon = if (!sensitive) null else ({
            IconButton(onClick = { revealed = !revealed }) {
                Icon(if (revealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                    when (LocalLanguage.current.tag) {
                        "en" -> if (revealed) "Hide $label" else "Show $label"
                        "zh-TW" -> if (revealed) "隱藏$label" else "顯示$label"
                        else -> if (revealed) "隐藏$label" else "显示$label"
                    })
            }
        }),
    )
}

@Composable internal fun EditorChoice(label: String, value: String, choices: List<String>, select: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.fillMaxWidth().clickable { expanded = true }.padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f)); Text(value, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall); Icon(Icons.Default.MoreVert, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
        }
        DropdownMenu(expanded, { expanded = false }, containerColor = MaterialTheme.colorScheme.surface) { choices.forEachIndexed { index, option -> DropdownMenuItem(text = { Text(option, style = MaterialTheme.typography.bodySmall) }, onClick = { expanded = false; select(index) }) } }
    }
}

@Composable internal fun RuleEditor(initial: RoutingRule, store: ServerStore, close: () -> Unit, save: (RoutingRule) -> Unit) {
    var name by rememberSaveable(initial.id) { mutableStateOf(initial.name) }
    var target by rememberSaveable(initial.id) { mutableStateOf(initial.outboundTargetId ?: ("action:" + initial.action.name)) }
    var domains by rememberSaveable(initial.id) { mutableStateOf(initial.domains.joinToString(10.toChar().toString())) }
    var ips by rememberSaveable(initial.id) { mutableStateOf(initial.ips.joinToString(10.toChar().toString())) }
    var port by rememberSaveable(initial.id) { mutableStateOf(initial.port) }
    var source by rememberSaveable(initial.id) { mutableStateOf(initial.source.joinToString(10.toChar().toString())) }
    var sourcePort by rememberSaveable(initial.id) { mutableStateOf(initial.sourcePort) }
    var network by rememberSaveable(initial.id) { mutableStateOf(initial.network) }
    var protocol by rememberSaveable(initial.id) { mutableStateOf(initial.protocols.joinToString(",")) }
    var error by remember { mutableStateOf<String?>(null) }
    var discard by remember { mutableStateOf(false) }
    fun lines(value: String) = value.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    val proxyLabel = T("route.targetProxy")
    val directLabel = T("route.targetDirect")
    val blockLabel = T("route.targetBlock")
    val nodeLabel = T("route.targetNode")
    val groupLabel = T("route.targetGroup")
    val missingLabel = T("route.targetMissing")
    val targetChoices = remember(
        store.servers,
        store.localGroups,
        store.subscriptions,
        initial.outboundTargetId,
        proxyLabel,
        directLabel,
        blockLabel,
        nodeLabel,
        groupLabel,
        missingLabel,
    ) {
        buildList {
            add("action:PROXY" to proxyLabel); add("action:DIRECT" to directLabel); add("action:BLOCK" to blockLabel)
            store.servers.forEach { node ->
                val id = "node:" + node.id
                if (RoutingOutboundTargets.resolve(id, store) != null) add(id to ("$nodeLabel: ${node.name}"))
            }
            (store.localGroups.map { it.id to it.name } + store.subscriptions.map { it.id to it.name }).forEach { (id, label) ->
                val targetId = "group:" + id
                if (RoutingOutboundTargets.resolve(targetId, store) != null) add(targetId to ("$groupLabel: $label"))
            }
            val exists = initial.outboundTargetId?.let { RoutingOutboundTargets.resolve(it, store) != null } ?: true
            if (!exists) add(initial.outboundTargetId!! to ("$missingLabel: ${initial.outboundTargetId}"))
        }
    }
    fun current(): RoutingRule {
        val selectedAction = target.takeIf { it.startsWith("action:") }?.removePrefix("action:")?.let(RouteAction::valueOf) ?: RouteAction.PROXY
        return initial.copy(name = name.trim(), action = selectedAction, outboundTargetId = target.takeUnless { it.startsWith("action:") }, domains = lines(domains), ips = lines(ips), port = port.trim(), source = lines(source), sourcePort = sourcePort.trim(), network = network.trim(), protocols = protocol.split(',').map { it.trim() }.filter { it.isNotEmpty() })
    }
    fun back() { if (current() == initial) close() else discard = true }
    BackHandler { back() }
    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        EditorHeader(if (initial.name.isEmpty()) T("route.editor.new") else T("route.editor.edit"), ::back) { runCatching { current().also { it.validate() } }.onSuccess(save).onFailure { error = it.message } }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            EditorInput(T("route.name"), name, { name = it })
            EditorChoice(T("route.target"), targetChoices.firstOrNull { it.first == target }?.second ?: T("route.targetMissing"), targetChoices.map { it.second }) { target = targetChoices[it].first }
            Text(T("route.conditionsHint"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            EditorInput(T("route.domain"), domains, { domains = it }, "domain:example.com / full:www.example.com / geosite:cn / regexp:…", true)
            EditorInput(T("route.ip"), ips, { ips = it }, "192.168.0.0/16 / geoip:cn", true)
            EditorInput(T("route.port"), port, { port = it }, "80,443,1000-2000")
            EditorChoice(T("route.network"), network.ifBlank { "全部" }, listOf("全部", "TCP", "UDP", "TCP + UDP")) { network = listOf("", "tcp", "udp", "tcp,udp")[it] }
            EditorInput(T("route.sourceIp"), source, { source = it }, multiline = true)
            EditorInput(T("route.sourcePort"), sourcePort, { sourcePort = it }, "1000-65535")
            EditorInput(T("route.sniffing"), protocol, { protocol = it }, "http,tls,bittorrent,quic")
        }
    }
    if (discard) AlertDialog(onDismissRequest = { discard = false }, title = { Text(T("route.discardTitle")) }, confirmButton = { TextButton(close) { Text(T("route.discard")) } }, dismissButton = { TextButton({ discard = false }) { Text(T("route.continue")) } })
}

@Composable private fun RoutingResourcePage(resources: RoutingResources, back: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }
    val successFormat = T("route.updateSuccess")
    val failureFormat = T("route.updateFailed")
    var refresh by remember { mutableIntStateOf(0) }
    BackHandler { if (busy == null) back() }
    Column(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        IceTopBar(T("route.resourceTitle"), back, backEnabled = busy == null)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(T("route.resourceDescription"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            resources.names.forEach { name ->
                var url by rememberSaveable(name) { mutableStateOf(resources.url(name)) }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (name == "geosite.dat") "域名数据库 · geosite.dat" else "IP 数据库 · geoip.dat", style = MaterialTheme.typography.bodySmall)
                    Text(remember(refresh) { resources.description(name) }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    EditorInput(T("route.downloadUrl"), url, { url = it })
                    TextButton(enabled = busy == null, onClick = {
                        busy = name
                        message = null
                        scope.launch {
                            try {
                                val result = withContext(Dispatchers.IO) { runCatching { resources.update(name, url) } }
                                failed = result.isFailure
                                message = result.fold(
                                    { String.format(successFormat, name) },
                                    { String.format(failureFormat, it.message.orEmpty()) },
                                )
                                refresh++
                            } finally {
                                busy = null
                            }
                        }
                    }) {
                        if (busy == name) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp) else Icon(Icons.Default.Refresh, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(if (busy == name) T("route.updating") else T("route.update"))
                    }
                }
            }
            message?.let {
                Text(it, style = MaterialTheme.typography.bodySmall,
                    color = if (failed) MaterialTheme.colorScheme.error else IceFlowTheme.extColors.success)
            }
        }
    }
}
