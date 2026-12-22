package com.iceflow.ui.component

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import android.widget.Toast
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.text.style.TextOverflow
import com.iceflow.i18n.LocalLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.iceflow.data.ShareLinkParser
import com.iceflow.data.model.ServerProfile
import com.iceflow.i18n.T
import com.iceflow.i18n.Tf

@Composable
fun ShareNodeDialog(
    node: ServerProfile,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val shareLink = remember(node) { ShareLinkParser.encodeV2rayN(node) }
    var showQrCode by remember(shareLink) { mutableStateOf(true) }
    val copied = T("misc.copied")
    val lang = LocalLanguage.current.tag
    val linkTab = when (lang) { "en" -> "Share link"; "zh-TW" -> "分享連結"; else -> "分享链接" }
    val title = Tf("share.title", node.name)
    val qrDescription = T("share.qrDescription")
    val scanHint = T("share.scanHint")
    val qrCode = T("share.qrCode")
    val copyLink = T("share.copyLink")
    val linkLabel = T("share.linkLabel")
    val close = T("common.close")

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                SegmentedSelector(listOf(qrCode, linkTab), if (showQrCode) 0 else 1, { showQrCode = it == 0 })
                if (showQrCode) {
                    key(shareLink) {
                        val result by produceState<Result<Bitmap?>?>(null) {
                            value = withContext(Dispatchers.Default) { runCatching { generateQRCode(shareLink, 768) } }
                        }
                        val bitmap = result?.getOrNull()
                        when {
                            result == null -> CircularProgressIndicator()
                            bitmap == null -> Text(when (lang) {
                                "en" -> "QR code unavailable. Use the share link."
                                "zh-TW" -> "無法產生二維碼，請使用分享連結。"
                                else -> "无法生成二维码，请使用分享链接。"
                            }, color = MaterialTheme.colorScheme.error)
                            else -> {
                                Image(bitmap.asImageBitmap(), qrDescription,
                                    Modifier.widthIn(max = 280.dp).fillMaxWidth().aspectRatio(1f),
                                    filterQuality = FilterQuality.None)
                                Text(scanHint, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                } else {
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Text(shareLink, Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState()).padding(12.dp),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newPlainText(linkLabel, shareLink)
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    clip.description.extras = android.os.PersistableBundle().apply {
                        putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
                }
                clipboard.setPrimaryClip(clip)
                if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(context, copied, Toast.LENGTH_SHORT).show()
            }) { Text(copyLink) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(close)
            }
        }
    )
}

private fun generateQRCode(text: String, size: Int): Bitmap? {
    return try {
        val writer = QRCodeWriter()
        val bitMatrix = writer.encode(text, BarcodeFormat.QR_CODE, size, size)
        val width = bitMatrix.width
        val height = bitMatrix.height
        val pixels = IntArray(width * height) { i ->
            if (bitMatrix[i % width, i / width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        }
        Bitmap.createBitmap(pixels, width, height, Bitmap.Config.RGB_565)
    } catch (e: Exception) {
        null
    }
}
