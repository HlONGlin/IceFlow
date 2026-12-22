package com.iceflow.ui

import androidx.activity.compose.BackHandler
import android.graphics.Typeface
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.core.view.doOnNextLayout
import com.iceflow.ui.component.IceEmptyState
import com.iceflow.ui.component.IceTopBar
import com.iceflow.i18n.LocalLanguage
import kotlinx.coroutines.CancellationException
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.dp
import com.iceflow.i18n.T
import kotlinx.coroutines.delay

/** One selectable text block allows copying arbitrary ranges across log lines. */
@Composable
fun RuntimeLogPage(readLogs: suspend () -> String, onBack: () -> Unit, logRetentionDays: Int = 3, modifier: Modifier = Modifier) {
    var logs by remember { mutableStateOf<String?>(null) }
    var live by rememberSaveable { mutableStateOf(true) }
    var refresh by remember { mutableIntStateOf(0) }
    var selectionView by remember { mutableStateOf<TextView?>(null) }
    var scrollView by remember { mutableStateOf<ScrollView?>(null) }
    val logTextColor = MaterialTheme.colorScheme.onBackground.toArgb()
    val emptyLogs = T("logs.empty")
    val loadingLogs = T("logs.loading")
    var failed by remember { mutableStateOf(false) }
    var atBottom by remember { mutableStateOf(true) }
    val lang = LocalLanguage.current.tag
    val title = T("logs.title")
    val refreshLabel = T("logs.refresh")
    val keepForever = T("logs.keepForever")
    val keepDays = T("logs.keepDays")
    val copySelected = T("logs.copySelected")
    val liveLabel = T("logs.live")
    val pauseLabel = T("logs.pause")
    val hint = T("logs.hint")

    BackHandler(onBack = onBack)

    LaunchedEffect(live, refresh) {
        do {
            try {
                if (logs == null) failed = false
                val content = readLogs()
                if (selectionView == null) logs = content
                failed = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
                break
            }
            if (live) delay(2000)
        } while (live)
    }

    Column(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).navigationBarsPadding()) {
        IceTopBar(title, onBack) {
            IconButton(onClick = { refresh++ }) { Icon(Icons.Filled.Refresh, refreshLabel, tint = MaterialTheme.colorScheme.primary) }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                when (logRetentionDays) {
                    0 -> keepForever
                    else -> String.format(keepDays, logRetentionDays)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.weight(1f))
            if (selectionView != null) {
                TextButton(onClick = { selectionView?.onTextContextMenuItem(android.R.id.copy) }) {
                    Text(copySelected, color = MaterialTheme.colorScheme.primary)
                }
            }
            TextButton(onClick = { live = !live }) { Text(if (live) pauseLabel else liveLabel, color = MaterialTheme.colorScheme.primary) }
        }
        Text(
            hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
        )
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            val errorLabel = when (lang) {
                "en" -> "Could not read logs"
                "zh-TW" -> "無法讀取日誌"
                else -> "无法读取日志"
            }
            when {
                failed -> IceEmptyState(Icons.Default.ErrorOutline, errorLabel,
                    actionLabel = T("common.retry"), onAction = { refresh++ }, modifier = Modifier.align(Alignment.Center))
                logs == null -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Text(loadingLogs, Modifier.padding(top = 12.dp))
                }
                logs.isNullOrBlank() -> IceEmptyState(Icons.Default.Description, emptyLogs,
                    actionLabel = refreshLabel, onAction = { refresh++ }, modifier = Modifier.align(Alignment.Center))
                else -> {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { context ->
                            ScrollView(context).apply {
                                scrollView = this
                                setOnScrollChangeListener { _, _, _, _, _ -> atBottom = !canScrollVertically(1) }
                                addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> atBottom = !canScrollVertically(1) }
                                addView(TextView(context).apply {
                                    typeface = Typeface.MONOSPACE
                                    textSize = 12f
                                    setTextColor(logTextColor)
                                    setTextIsSelectable(true)
                                    val density = resources.displayMetrics.density
                                    val padding = (16 * density).toInt()
                                    setPadding(padding, padding, padding, padding)
                                    setLineSpacing(3 * density, 1f)
                                    val selectableView = this
                                    customSelectionActionModeCallback = object : ActionMode.Callback {
                                        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                                            live = false
                                            selectionView = selectableView
                                            return true
                                        }
                                        override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false
                                        override fun onActionItemClicked(mode: ActionMode, item: MenuItem) = false
                                        override fun onDestroyActionMode(mode: ActionMode) {
                                            if (selectionView === selectableView) selectionView = null
                                        }
                                    }
                                }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                            }
                        },
                        update = { scroll ->
                            val textView = scroll.getChildAt(0) as TextView
                            val text = logs.orEmpty()
                            textView.setTextColor(logTextColor)
                            if (selectionView == null && !textView.hasSelection() && textView.text.toString() != text) {
                                val follow = live && !scroll.canScrollVertically(1)
                                val previousY = scroll.scrollY
                                scroll.doOnNextLayout {
                                    if (follow && live && !textView.hasSelection() && scroll.scrollY == previousY) {
                                        scroll.scrollTo(0, textView.bottom)
                                    }
                                    atBottom = !scroll.canScrollVertically(1)
                                }
                                textView.text = text
                            }
                        },
                    )
                    if (!atBottom && selectionView == null) {
                        SmallFloatingActionButton(
                            onClick = { scrollView?.let { it.smoothScrollTo(0, it.getChildAt(0).bottom) } },
                            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                        ) {
                            Icon(Icons.Default.KeyboardArrowDown, when (lang) {
                                "en" -> "Back to bottom"
                                "zh-TW" -> "回到底部"
                                else -> "回到底部"
                            })
                        }
                    }
                }
            }
        }
    }
}
