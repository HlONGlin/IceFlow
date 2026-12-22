package com.iceflow.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.vector.ImageVector
import com.iceflow.ui.theme.IceRadius
import com.iceflow.ui.component.IceTopBar
import com.iceflow.i18n.LocalLanguage
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material3.*
import com.iceflow.i18n.T
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.iceflow.data.BackupCodec
import com.iceflow.data.DecodedBackup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun BackupPage(export: suspend () -> String, restore: suspend (String) -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cannotWrite = T("backup.cannotWrite")
    val exportDone = T("backup.exportDone")
    val exportFailed = T("backup.exportFailed")
    val cannotRead = T("backup.cannotRead")
    val tooLarge = T("backup.tooLarge")
    val readFailed = T("backup.readFailed")
    val importDone = T("backup.importDone")
    val importFailed = T("backup.importFailed")
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<Pair<String, DecodedBackup>?>(null) }
    BackHandler { if (!busy) onBack() }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            busy = true
            message = runCatching {
                val text = export()
                withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openOutputStream(uri, "wt")) { cannotWrite }
                        .bufferedWriter(Charsets.UTF_8).use { it.write(text) }
                }
                exportDone
            }.getOrElse { String.format(exportFailed, it.message ?: "") }
            busy = false
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            runCatching {
                withContext(Dispatchers.IO) {
                    val text = checkNotNull(context.contentResolver.openInputStream(uri)) { cannotRead }.use { input ->
                        val output = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            require(output.size() + count <= BackupCodec.MAX_BYTES) { tooLarge }
                            output.write(buffer, 0, count)
                        }
                        output.toString("UTF-8")
                    }
                    text to BackupCodec.decodeWithWarnings(text)
                }
            }.onSuccess { pending = it }.onFailure { message = String.format(readFailed, it.message ?: "") }
            busy = false
        }
    }
    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        IceTopBar(T("backup.title"), onBack, backEnabled = !busy)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(T("backup.description"), style = MaterialTheme.typography.bodyMedium)
            val lang = LocalLanguage.current.tag
            BackupAction(Icons.Default.FileDownload, T("backup.export"), when (lang) {
                "en" -> "Includes credentials. Keep the file private."
                "zh-TW" -> "備份含有憑據，請妥善保管檔案。"
                else -> "备份含有凭据，请妥善保管文件。"
            }, !busy) { save.launch("IceFlow-backup.json") }
            BackupAction(Icons.Default.FileUpload, T("backup.import"), when (lang) {
                "en" -> "Review the backup before replacing current settings."
                "zh-TW" -> "先預覽備份，確認後覆蓋目前設定。"
                else -> "先预览备份，确认后覆盖当前设置。"
            }, !busy) { open.launch(arrayOf("application/json", "text/*", "application/octet-stream")) }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
    }
    pending?.let { (text, decoded) ->
        val backup = decoded.document
        val lang = LocalLanguage.current.tag
        AlertDialog(
            onDismissRequest = { if (!busy) pending = null },
            title = { Text(T("backup.importTitle")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(String.format(T("backup.importText"), backup.store.servers.size,
                        backup.store.subscriptions.size, backup.settings.bypassApps.size))
                    if (decoded.warnings.isNotEmpty()) {
                        val locks = remember(decoded) { backup.settings.appLock.invalidBindings(backup.store) }
                        if (locks.isNotEmpty()) {
                            Text(when (lang) {
                                "en" -> "Missing App Lock targets. Active rules will block these apps until repaired."
                                "zh-TW" -> "應用鎖出口失效，已啟用的規則將阻擋以下應用，請修復綁定。"
                                else -> "应用锁出口失效，已启用的规则将阻断以下应用，请修复绑定。"
                            }, color = MaterialTheme.colorScheme.error)
                            Text(locks.take(5).joinToString { it.packageName })
                        }
                        val warnings = decoded.warnings.filterNot { it.startsWith("Unresolved AppLock binding") }
                        if (warnings.isNotEmpty()) {
                            Text(when (lang) {
                                "en" -> "Ignored fields or unresolved references"
                                "zh-TW" -> "忽略的欄位或失效的引用"
                                else -> "忽略的字段或失效的引用"
                            } + " (${warnings.size})", color = MaterialTheme.colorScheme.error)
                            Text(warnings.take(12).joinToString("\n") { it.substringAfter(": ").take(160) },
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
            confirmButton = { TextButton(enabled = !busy, onClick = {
                scope.launch {
                    busy = true
                    message = runCatching { restore(text); importDone }.getOrElse { String.format(importFailed, it.message ?: "") }
                    pending = null
                    busy = false
                }
            }) { Text(T("backup.restore")) } },
            dismissButton = { TextButton(enabled = !busy, onClick = { pending = null }) { Text(T("common.cancel")) } },
        )
    }
}

@Composable
private fun BackupAction(icon: ImageVector, title: String, hint: String, enabled: Boolean, action: () -> Unit) {
    OutlinedCard(onClick = action, enabled = enabled, modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(IceRadius.row)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
