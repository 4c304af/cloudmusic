@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package app.yunting.expressive

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun MusicSourcePreference(
    mode: MusicSourceMode,
    onModeChange: (MusicSourceMode) -> Unit,
    onSourcesChanged: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var scripts by remember { mutableStateOf<List<JsSourceInfo>>(emptyList()) }
    var activeId by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var login by remember { mutableStateOf<MusicSourceMode?>(null) }
    var removal by remember { mutableStateOf<JsSourceInfo?>(null) }
    var accountRevision by remember { mutableIntStateOf(0) }

    suspend fun refresh() {
        val snapshot = withContext(Dispatchers.IO) { JsMusicSources.list() to JsMusicSources.active()?.id }
        scripts = snapshot.first
        activeId = snapshot.second
    }
    LaunchedEffect(Unit) { refresh() }

    val chooseScript = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            message = null
            try {
                val source = withContext(Dispatchers.IO) {
                    JsMusicSources.importScript(uri).also { JsMusicSources.select(it.id) }
                }
                refresh()
                onModeChange(MusicSourceMode.Imported)
                onSourcesChanged()
                message = "已导入 ${source.name}"
            } catch (error: Exception) {
                message = error.message?.take(240) ?: "导入失败，请检查 JS 文件"
            } finally { busy = false }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("音乐模式", style = MaterialTheme.typography.titleLarge)
        Text("切换首页和搜索使用的平台，当前播放继续。", style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        MusicSourceMode.entries.forEach { item ->
            Surface(
                modifier = Modifier.fillMaxWidth().clickable(enabled = !busy) { onModeChange(item) },
                shape = RoundedCornerShape(20.dp),
                color = if (item == mode) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = item == mode, onClick = { onModeChange(item) }, enabled = !busy)
                    Text(item.label, Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
        if (mode.website != null) {
            PlatformAccountSummary(mode, accountRevision)
            OutlinedButton(onClick = { login = mode }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.Language, null)
                Spacer(Modifier.width(8.dp))
                Text(if (mode in setOf(MusicSourceMode.QQ, MusicSourceMode.Qishui)) "登录${mode.label}" else "打开${mode.label}官网 / 登录")
            }
            if (mode == MusicSourceMode.QQ || mode == MusicSourceMode.Qishui) {
                TextButton(onClick = {
                    PlatformAccounts.clear(mode)
                    accountRevision++
                    onSourcesChanged()
                }) { Text("退出${mode.label}登录") }
            }
            if (mode != MusicSourceMode.Netease) Text(
                "可播放范围取决于平台返回的地址及账号权限；平台账号歌单暂不与网易云歌单混用。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (mode == MusicSourceMode.Qishui) Text(
            "支持歌曲分享链接和歌曲 ID；登录后的搜索与播放能力以平台实际返回为准。",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        Text("JS 音源", style = MaterialTheme.typography.titleMedium)
        Text("支持 MusicFree 插件和洛雪音源；脚本支持的歌曲、音质和接口会显示在导入结果中。",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FilledTonalButton(
            onClick = { chooseScript.launch(arrayOf("application/javascript", "text/javascript", "text/plain", "application/octet-stream", "*/*")) },
            enabled = !busy,
        ) {
            Icon(Icons.Rounded.Add, null)
            Spacer(Modifier.width(8.dp))
            Text(if (busy) "正在处理音源" else "导入 JS 音源")
        }
        if (busy) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
        if (scripts.isEmpty()) Text("尚未导入音源", style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        scripts.forEach { script ->
            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = script.id == activeId, enabled = !busy, onClick = {
                        scope.launch {
                            busy = true
                            try {
                                withContext(Dispatchers.IO) { JsMusicSources.select(script.id) }
                                refresh()
                                onModeChange(MusicSourceMode.Imported)
                                onSourcesChanged()
                                message = "已选择 ${script.name}"
                            } catch (error: Exception) { message = error.message?.take(240) ?: "切换失败" }
                            finally { busy = false }
                        }
                    })
                    Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                        Text(script.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("${script.format} · ${script.detail}", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { removal = script }, enabled = !busy) {
                        Icon(Icons.Rounded.DeleteOutline, "删除 ${script.name}")
                    }
                }
            }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary) }
    }
    removal?.let { script ->
        AlertDialog(onDismissRequest = { removal = null }, title = { Text("删除音源") },
            text = { Text("移除云听中的 ${script.name}，原始 JS 文件会保留。") },
            confirmButton = { TextButton(onClick = {
                removal = null
                scope.launch {
                    busy = true
                    try {
                        withContext(Dispatchers.IO) { JsMusicSources.remove(script.id) }
                        refresh()
                        onSourcesChanged()
                        message = "已删除音源"
                    } catch (error: Exception) { message = error.message?.take(240) ?: "删除失败" }
                    finally { busy = false }
                }
            }) { Text("删除") } },
            dismissButton = { TextButton(onClick = { removal = null }) { Text("取消") } })
    }
    login?.let { selected ->
        SourceWebsite(selected) { login = null; accountRevision++; onSourcesChanged() }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun SourceWebsite(mode: MusicSourceMode, onClose: () -> Unit) {
    SourceLoginDialog(mode, onClose)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourcePersonalPage(
    state: PlayerState,
    onSettings: () -> Unit,
    onOpenEqualizer: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenRecent: () -> Unit,
    onOpenPlaylist: (Playlist) -> Unit,
    onSourcesChanged: () -> Unit,
    bottomPadding: Dp,
) {
    val mode = state.sourceMode
    var website by remember(mode) { mutableStateOf(false) }
    var accountRevision by remember(mode) { mutableIntStateOf(0) }
    val verified = state.platformAccount?.takeIf { it.loggedIn && it.verified }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(
        start = 24.dp, end = 24.dp, top = 24.dp, bottom = 24.dp + bottomPadding),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            if (verified != null && verified.avatar.isNotBlank()) {
                Cover(verified.avatar, Modifier.size(64.dp), radius = 32, emptyIcon = Icons.Rounded.Person)
            } else if (verified != null) {
                Surface(Modifier.size(64.dp), shape = RoundedCornerShape(32.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Person, null, Modifier.size(30.dp),
                            tint = MaterialTheme.colorScheme.onSecondaryContainer)
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(verified?.name?.takeIf(String::isNotBlank) ?: mode.label,
                    style = MaterialTheme.typography.headlineLarge)
                if (verified != null && verified.name.isNotBlank()) {
                    Text(mode.label, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (mode.website != null) PlatformAccountSummary(mode, accountRevision)
        Text(if (mode == MusicSourceMode.Imported) "管理 JS 音源，在首页和搜索中寻找音乐。"
            else "正在使用${mode.label}曲库。可在此登录账号、管理下载或切换音乐模式。",
            style = MaterialTheme.typography.bodyLarge)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (mode.website != null) FilledTonalButton(onClick = { website = true }) {
                Icon(Icons.Rounded.Language, null); Spacer(Modifier.width(8.dp))
                Text(if (mode in setOf(MusicSourceMode.QQ, MusicSourceMode.Qishui)) "登录${mode.label}" else "打开官网 / 登录")
            }
            OutlinedButton(onClick = onOpenDownloads) {
                Icon(Icons.Rounded.Download, null); Spacer(Modifier.width(8.dp)); Text("下载管理")
            }
            OutlinedButton(onClick = onOpenRecent) {
                Icon(Icons.Rounded.History, null); Spacer(Modifier.width(8.dp)); Text("曾经播放")
            }
            OutlinedButton(onClick = onOpenEqualizer) {
                Icon(Icons.Rounded.GraphicEq, null); Spacer(Modifier.width(8.dp)); Text("均衡器 EQ")
            }
            OutlinedButton(onClick = onSettings) {
                Icon(Icons.Rounded.Settings, null); Spacer(Modifier.width(8.dp)); Text("模式与音源设置")
            }
            if (mode in setOf(MusicSourceMode.QQ, MusicSourceMode.Qishui) && state.platformAccount?.loggedIn == true) {
                TextButton(onClick = {
                    PlatformAccounts.clear(mode)
                    accountRevision++
                    onSourcesChanged()
                }) { Text("退出${mode.label}登录") }
            }
        }
        if (state.userPlaylists.isNotEmpty()) {
            Text("账号歌单", style = MaterialTheme.typography.titleLarge)
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                state.userPlaylists.forEachIndexed { index, list ->
                    ExpressiveListRow(
                        title = list.title,
                        subtitle = "${list.size} 首",
                        first = index == 0,
                        last = index == state.userPlaylists.lastIndex,
                        onClick = { onOpenPlaylist(list) },
                        leadingContent = {
                            Cover(list.cover, Modifier.size(40.dp), radius = 10, emptyIcon = Icons.AutoMirrored.Rounded.QueueMusic)
                        },
                    )
                }
            }
        }
    }
    if (website) SourceWebsite(mode) {
        website = false
        accountRevision++
        onSourcesChanged()
    }
}
