@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.yunting.expressive

import android.content.ContentValues
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.MediaStore
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

@Composable
internal fun QishuiQrLoginDialog(onClose: () -> Unit, onOpenWebsite: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var sessionId by remember { mutableStateOf<String?>(null) }
    var imageBytes by remember { mutableStateOf<ByteArray?>(null) }
    var message by remember { mutableStateOf("正在获取官方登录二维码…") }
    var description by remember { mutableStateOf("请使用已登录的抖音 App 扫码，并由你本人确认登录。") }
    var loading by remember { mutableStateOf(true) }
    var verified by remember { mutableStateOf(false) }
    var saveMessage by remember { mutableStateOf<String?>(null) }

    val saveDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val bytes = imageBytes
        if (uri != null && bytes != null) scope.launch {
            saveMessage = withContext(Dispatchers.IO) { runCatching {
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("无法保存图片")
                "二维码已保存，可在抖音扫一扫中从相册识别"
            }.getOrDefault("保存失败，请重试") }
        }
    }

    LaunchedEffect(revision) {
        loading = true
        verified = false
        sessionId = null
        imageBytes = null
        saveMessage = null
        try {
            val result = withContext(Dispatchers.IO) { QishuiMusicBackend.beginLogin() }
            val data = result.getString("imageData")
            val bytes = Base64.decode(data.substringAfter(','), Base64.DEFAULT)
            if (BitmapFactory.decodeByteArray(bytes, 0, bytes.size) == null) error("官方二维码图片无效")
            imageBytes = bytes
            description = result.optString("description").ifBlank { description }
            sessionId = result.getString("id")
            message = "等待抖音扫码确认"
        } catch (_: Exception) { message = "暂时无法获取二维码，请检查网络后刷新" }
        finally { loading = false }
    }
    LaunchedEffect(sessionId) {
        val id = sessionId ?: return@LaunchedEffect
        try {
            while (isActive) {
                delay(3_000)
                val status = try { withContext(Dispatchers.IO) { QishuiMusicBackend.pollLogin(id) } }
                catch (_: Exception) { message = "暂时无法检查授权，正在重试…"; continue }
                message = status.optString("message").ifBlank { "等待扫码确认" }
                if (status.optBoolean("loggedIn") && status.optBoolean("verified")) {
                    verified = true
                    message = "汽水音乐登录已验证${status.optString("name").takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()}"
                    break
                }
                if (status.optString("state") in setOf("expired", "cancelled", "error")) break
            }
        } finally { withContext(NonCancellable + Dispatchers.IO) { QishuiMusicBackend.cancelLogin(id) } }
    }
    val bitmap = remember(imageBytes) { imageBytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() } }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        ImmersiveDialogWindow()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                PageHeading("汽水音乐登录", onClose) { TextButton(onClick = onClose) { Text("返回云听") } }
                Text(message, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium,
                    color = if (verified) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                if (loading) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val qrSize = minOf(300.dp, maxWidth - 40.dp, maxHeight - 40.dp).coerceAtLeast(80.dp)
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    bitmap?.let {
                        Image(it, "汽水音乐官方登录二维码", Modifier.size(qrSize), filterQuality = FilterQuality.None)
                    }
                    Text(description, style = MaterialTheme.typography.bodyLarge)
                    Text("在同一台手机上可保存二维码，再到抖音扫一扫中尝试从相册识别。",
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { revision++ }, enabled = !loading) { Text("刷新二维码") }
                        OutlinedButton(onClick = {
                            val bytes = imageBytes ?: return@OutlinedButton
                            if (Build.VERSION.SDK_INT < 29) saveDocument.launch("云听-汽水登录二维码.png")
                            else scope.launch {
                                saveMessage = withContext(Dispatchers.IO) {
                                    val resolver = context.contentResolver
                                    var uri: android.net.Uri? = null
                                    try {
                                        val destination = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                                            put(MediaStore.Images.Media.DISPLAY_NAME, "云听-汽水登录-${System.currentTimeMillis()}.png")
                                            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                                            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Yunting")
                                            put(MediaStore.Images.Media.IS_PENDING, 1)
                                        }) ?: error("无法保存图片")
                                        uri = destination
                                        resolver.openOutputStream(destination)?.use { it.write(bytes) } ?: error("无法保存图片")
                                        resolver.update(destination, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                                        "二维码已保存到相册"
                                    } catch (_: Exception) {
                                        uri?.let { runCatching { resolver.delete(it, null, null) } }
                                        "保存失败，请重试"
                                    }
                                }
                            }
                        }, enabled = imageBytes != null && !verified) { Text("保存二维码") }
                        OutlinedButton(onClick = {
                            val launch = context.packageManager.getLaunchIntentForPackage("com.ss.android.ugc.aweme")
                                ?: context.packageManager.getLaunchIntentForPackage("com.ss.android.ugc.aweme.lite")
                            if (launch == null) saveMessage = "未检测到抖音，可在另一台已登录抖音的设备上扫码"
                            else runCatching { context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                .onFailure { saveMessage = "无法打开抖音，请手动打开" }
                        }) { Text("打开抖音") }
                        TextButton(onClick = onOpenWebsite) { Text("打开官方网页") }
                    }
                    saveMessage?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium) }
                }
                }
            }
        }
    }
}
