package app.yunting.expressive

import android.os.Bundle
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp

/** Visual QA with synthetic data; this test-only activity never opens a user account or audio. */
class LayoutSmokeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        enableEdgeToEdge()
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val requested = intent.getStringExtra("page") ?: "home"
        val scale = intent.getFloatExtra("fontScale", 1f)
        setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, scale)) {
                YuntingTheme {
                    CompositionLocalProvider(LocalWindowAdaptiveInfo provides rememberAdaptiveInfo()) {
                    if (requested == "login-qq" || requested == "login-qishui") {
                        PhoneLoginDialog(if (requested == "login-qq") MusicSourceMode.QQ else MusicSourceMode.Qishui,
                            { finish() }, { finish() })
                        return@CompositionLocalProvider
                    }
                    val songs = remember { List(14) { Song("${it + 100}", "横屏适配示例歌曲 ${it + 1} · 较长的歌曲标题",
                        "示例歌手 / 合作歌手", "示例专辑") } }
                    var page by remember { mutableStateOf(requested) }
                    var history by remember { mutableStateOf(requested == "search") }
                    var state by remember { mutableStateOf(PlayerState(ready = true, recent = songs.take(2), discovery = songs.take(4),
                        searchHistory = List(12) { "sample${it + 1}" })) }
                    Row(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(
                        WindowInsetsSides.Top + WindowInsetsSides.Horizontal))) {
                        Column(Modifier.width(92.dp).padding(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(onClick = { page = "home" }) { Text("首页") }
                            FilledTonalButton(onClick = { history = true; page = "search" }) { Text("搜索") }
                            FilledTonalButton(onClick = { finish() }) { Text("完成") }
                        }
                        Box(Modifier.weight(1f).fillMaxHeight()) {
                            if (page == "home") ExpressiveHomePage(state, {}, {}, { history = true; page = "search" }, {}, {}, { _, _ -> }, {}, {}, 16.dp)
                            else ExpressiveSearchPage(state, true, false, 0,
                                onSearch = { query, kind, _, _ -> state = state.copy(searchQuery = query,
                                    searchResults = state.searchResults + (kind to SearchResultPage(songs = songs))) },
                                onChoose = { _, _ -> }, onOpenResult = {}, onRemoveHistory = {}, onClearHistory = {},
                                historyOpen = history, onHistoryOpenChange = { history = it }, onBack = { page = "home" },
                                onPlaylist = {}, onStyles = {}, onRecognition = {}, onVoiceConsumed = {}, onFocusConsumed = {},
                                bottomContentPadding = with(LocalDensity.current) { WindowInsets.ime.getBottom(this).toDp() })
                        }
                    }
                    }
                }
            }
        }
    }
}
