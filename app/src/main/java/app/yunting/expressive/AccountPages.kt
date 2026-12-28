package app.yunting.expressive

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@Composable
internal fun PageHeading(title: String, onBack: () -> Unit, actions: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FilledTonalIconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回") }
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
        actions()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsPage(
    onBack: () -> Unit,
    onAbout: () -> Unit,
    onOpenEqualizer: () -> Unit,
    lyricDelay: Int,
    onLyricDelayChange: (Int) -> Unit,
    sourceMode: MusicSourceMode,
    onSourceModeChange: (MusicSourceMode) -> Unit,
    onSourcesChanged: () -> Unit,
) {
    val context = LocalContext.current
    val widgetManager = remember(context) { AppWidgetManager.getInstance(context) }
    val settings = remember(context) { context.getSharedPreferences("library", 0) }
    val eqState by EqualizerStore.state.collectAsState()
    var lyricBridge by remember { mutableStateOf(settings.getBoolean("lyricBridge", false)) }
    var lyricBridgeTranslation by remember { mutableStateOf(settings.getBoolean("lyricBridgeTranslation", true)) }
    val lyricBridgeMode by LyricBridgeStatus.mode.collectAsState()
    val lyriconInstalled = remember(context) { LyricBridgeStatus.isLyriconInstalled(context) }
    Column(Modifier.fillMaxSize()) {
        PageHeading("设置", onBack)
        Column(
            Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 16.dp + LocalFloatingDockPadding.current),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MusicSourcePreference(sourceMode, onSourceModeChange, onSourcesChanged)
            HorizontalDivider()
            PlaybackColorPreference(settings)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("均衡器 EQ", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (eqState.enabled) "已开启 · ${eqState.activePresetName} · ${eqState.bands.size} 段"
                        else "未开启 · 支持导入 EqualizerAPO / AutoEQ / JSON",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                OutlinedButton(onClick = onOpenEqualizer) { Text("调节") }
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("词幕状态栏歌词", style = MaterialTheme.typography.titleMedium)
                        val statusText = when {
                            !lyricBridge -> if (lyriconInstalled) "已检测到词幕（支持原生协议与 Cloud Bridge）" else "未检测到词幕应用"
                            lyricBridgeMode == LyricBridgeMode.NativeAidl -> "已连接 · 原生词幕协议（含图标与逐行同步）"
                            lyricBridgeMode == LyricBridgeMode.CloudBridge -> "已连接 · Cloud Bridge v1"
                            lyricBridgeMode == LyricBridgeMode.NotInstalled -> "未检测到词幕应用，安装后自动连接"
                            else -> "正在连接词幕服务…（请确认词幕模块已在系统界面生效）"
                        }
                        Text(statusText, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = lyricBridge, onCheckedChange = {
                        lyricBridge = it
                        settings.edit().putBoolean("lyricBridge", it).apply()
                    })
                }
                if (lyricBridge) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("向词幕推送歌词翻译", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = lyricBridgeTranslation, onCheckedChange = {
                            lyricBridgeTranslation = it
                            settings.edit().putBoolean("lyricBridgeTranslation", it).apply()
                        })
                    }
                }
                if (lyriconInstalled) {
                    OutlinedButton(onClick = {
                        LyricBridgeStatus.launchIntent(context)?.let { intent ->
                            runCatching { context.startActivity(intent) }
                        }
                    }) { Text("打开词幕") }
                }
            }
            Column {
                Text("歌词延迟", style = MaterialTheme.typography.titleMedium)
                val delayLabel = when {
                    lyricDelay < 0 -> "提前 ${-lyricDelay.toLong()} 毫秒"
                    lyricDelay > 0 -> "延后 $lyricDelay 毫秒"
                    else -> "0 毫秒"
                }
                Text(delayLabel, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { onLyricDelayChange(lyricDelay - 100) }) { Text("提前 100 毫秒") }
                    TextButton(onClick = { onLyricDelayChange(lyricDelay + 100) }) { Text("延后 100 毫秒") }
                    TextButton(onClick = { onLyricDelayChange(0) }, enabled = lyricDelay != 0) { Text("重置") }
                }
            }
            if (widgetManager.isRequestPinAppWidgetSupported) {
                Text("桌面小组件", style = MaterialTheme.typography.titleLarge)
                val providers = listOf(
                    NowPlayingWidget::class.java to "播放控制",
                    CurrentLyricsWidget::class.java to "当前歌词",
                    RecentPlaybackWidget::class.java to "最近播放",
                )
                for ((provider, label) in providers) {
                    OutlinedButton(onClick = {
                        widgetManager.requestPinAppWidget(ComponentName(context, provider), null, null)
                    }) { Text("添加${label}小组件") }
                }
            }
            TextButton(onClick = onAbout) { Text("关于云听") }
        }
    }
}
