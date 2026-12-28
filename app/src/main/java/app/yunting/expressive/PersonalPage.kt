@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package app.yunting.expressive

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private enum class PersonalTab(val label: String) {
    Playlists("歌单"),
    Listening("收听次数"),
    History("曾经播放"),
}

private fun formatPlayedTime(timestampMs: Long): String {
    if (timestampMs <= 0L) return "更早播放"
    val now = System.currentTimeMillis()
    val diffMs = (now - timestampMs).coerceAtLeast(0L)
    val minutes = diffMs / 60_000L
    if (minutes < 1L) return "刚刚"
    if (minutes < 60L) return "${minutes} 分钟前"
    val nowCal = java.util.Calendar.getInstance().apply { timeInMillis = now }
    val itemCal = java.util.Calendar.getInstance().apply { timeInMillis = timestampMs }
    val sameYear = nowCal.get(java.util.Calendar.YEAR) == itemCal.get(java.util.Calendar.YEAR)
    val dayDiff = nowCal.get(java.util.Calendar.DAY_OF_YEAR) - itemCal.get(java.util.Calendar.DAY_OF_YEAR)
    val timeText = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(timestampMs))
    return when {
        sameYear && dayDiff == 0 -> "今天 $timeText"
        sameYear && dayDiff == 1 -> "昨天 $timeText"
        sameYear -> java.text.SimpleDateFormat("M月d日 HH:mm", java.util.Locale.getDefault()).format(java.util.Date(timestampMs))
        else -> java.text.SimpleDateFormat("yyyy年M月d日", java.util.Locale.getDefault()).format(java.util.Date(timestampMs))
    }
}

@Composable
internal fun PersonalPage(
    state: PlayerState,
    onLogin: () -> Unit,
    onLogout: () -> Unit,
    onSettings: () -> Unit,
    onOpen: (String) -> Unit,
    onChoose: (List<Song>, Int) -> Unit,
    onRefreshPlaylists: () -> Unit,
    bottomContentPadding: Dp,
) {
    val account = state.account
    var tab by rememberSaveable(account?.id) { mutableStateOf(PersonalTab.Playlists) }
    var animateTabSwitch by remember(account?.id) { mutableStateOf(false) }
    var listeningRequested by rememberSaveable(account?.id) { mutableStateOf(false) }
    var confirmLogout by rememberSaveable(account?.id) { mutableStateOf(false) }
    val stats = account?.let { rememberRequest(it.id) { Catalog.profileStats(it.id) } }
    val duration = account?.let { rememberRequest(it.id) { Catalog.listeningDuration() } }
    val listening = if (account != null && (listeningRequested || tab == PersonalTab.Listening)) {
        rememberRequest(account.id) { Catalog.listeningCounts(account.id) }
    } else null
    val colors = MaterialTheme.colorScheme
    val listState = rememberLazyListState()
    val contentOpacity = remember(account?.id, tab) { Animatable(if (animateTabSwitch) 0f else 1f) }
    LaunchedEffect(contentOpacity) {
        if (contentOpacity.value < 1f) contentOpacity.animateTo(1f, tween(200))
    }
    val tabContent = Modifier.graphicsLayer { alpha = contentOpacity.value }
    val rowGutter = Modifier.padding(horizontal = 16.dp).then(tabContent)

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = bottomContentPadding + 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        item("profile") {
            PersonalHeader(
                account, stats?.value, duration?.value, onLogin, onSettings, onOpen,
                onRequestLogout = { confirmLogout = true },
            )
        }
        stickyHeader("tabs") {
            PrimaryTabRow(
                selectedTabIndex = tab.ordinal,
                containerColor = colors.background,
                indicator = {
                    TabRowDefaults.PrimaryIndicator(
                        Modifier.tabIndicatorOffset(tab.ordinal, matchContentSize = false).padding(horizontal = 12.dp),
                        width = Dp.Unspecified,
                    )
                },
                divider = { HorizontalDivider(color = colors.outlineVariant) },
            ) {
                PersonalTab.entries.forEach { entry ->
                    Tab(selected = tab == entry, onClick = {
                        if (tab != entry) {
                            animateTabSwitch = true
                            tab = entry
                            if (entry == PersonalTab.Listening) listeningRequested = true
                            if (listState.firstVisibleItemIndex > 1) listState.requestScrollToItem(1)
                        }
                    }, text = { Text(entry.label, style = MaterialTheme.typography.titleSmall) })
                }
            }
        }
        item("list-gap") { Spacer(Modifier.height(12.dp)) }
        when {
            tab == PersonalTab.History -> {
                val historyEntries = state.recentEntries
                if (historyEntries.isEmpty()) item("history-empty") {
                    PersonalStatus("暂无播放记录", modifier = tabContent)
                } else {
                    val queue = historyEntries.map(PlayedSong::song)
                    itemsIndexed(historyEntries, key = { _, entry -> "history-${entry.song.id}-${entry.playedAt}" }, contentType = { _, _ -> "profile-row" }) { index, entry ->
                        val song = entry.song
                        val subtitle = listOf(song.artist, formatPlayedTime(entry.playedAt))
                            .filter(String::isNotBlank)
                            .joinToString(" · ")
                        ExpressiveListRow(
                            title = song.title,
                            subtitle = subtitle,
                            first = index == 0,
                            last = index == historyEntries.lastIndex,
                            onClick = { onChoose(queue, index) },
                            modifier = rowGutter,
                            active = song.id == state.now?.id,
                            enabled = state.ready,
                            leadingContent = {
                                Cover(song.cover, Modifier.size(40.dp), radius = 10, emptyIcon = Icons.Rounded.MusicNote)
                            },
                        )
                    }
                }
            }
            account == null -> item("login-hint") {
                PersonalStatus("登录后查看${tab.label}", modifier = tabContent)
            }
            tab == PersonalTab.Playlists -> {
                val playlists = state.userPlaylists
                if (state.userPlaylistsError != null) item("playlists-error") {
                    PersonalStatus(state.userPlaylistsError, modifier = tabContent, onRetry = onRefreshPlaylists)
                } else if (state.loadingUserPlaylists && playlists.isEmpty()) item("playlists-loading") {
                    LinearWavyProgressIndicator(Modifier.fillMaxWidth().then(rowGutter))
                } else if (playlists.isEmpty()) item("playlists-empty") {
                    PersonalStatus("暂无歌单", modifier = tabContent)
                }
                itemsIndexed(playlists, key = { _, list -> "playlist-${list.id}" }, contentType = { _, _ -> "profile-row" }) { index, list ->
                    ExpressiveListRow(
                        title = list.title,
                        subtitle = "${list.size} 首",
                        first = index == 0,
                        last = index == playlists.lastIndex,
                        onClick = { onOpen("playlist/${list.id}") },
                        modifier = rowGutter,
                        leadingContent = {
                            Cover(list.cover, Modifier.size(40.dp), radius = 10, emptyIcon = Icons.AutoMirrored.Rounded.QueueMusic)
                        },
                    )
                }
            }
            else -> {
                val records = listening?.value
                when {
                    listening?.failed == true -> item("counts-error") {
                        PersonalStatus("暂时无法加载收听次数", modifier = tabContent, onRetry = listening.retry)
                    }
                    records == null -> item("counts-loading") {
                        LinearWavyProgressIndicator(Modifier.fillMaxWidth().then(rowGutter))
                    }
                    records.isEmpty() -> item("counts-empty") {
                        PersonalStatus("暂无收听记录", modifier = tabContent)
                    }
                    else -> itemsIndexed(records, key = { _, record -> "listen-${record.song.id}" }, contentType = { _, _ -> "profile-row" }) { index, record ->
                        val song = record.song
                        val subtitle = listOf(song.artist, "收听 ${record.count} 次").filter(String::isNotBlank).joinToString(" · ")
                        ExpressiveListRow(
                            title = song.title,
                            subtitle = subtitle,
                            first = index == 0,
                            last = index == records.lastIndex,
                            onClick = { onChoose(records.map(ListeningCount::song), index) },
                            modifier = rowGutter,
                            active = song.id == state.now?.id,
                            enabled = state.ready,
                            leadingContent = {
                                Cover(song.cover, Modifier.size(40.dp), radius = 10, emptyIcon = Icons.Rounded.MusicNote)
                            },
                        )
                    }
                }
            }
        }
    }
    if (confirmLogout && account != null) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text("退出当前账号？") },
            confirmButton = {
                TextButton(onClick = {
                    confirmLogout = false
                    onLogout()
                }) { Text("退出登录") }
            },
            dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun PersonalHeader(
    account: Account?,
    stats: ProfileStats?,
    seconds: Long?,
    onLogin: () -> Unit,
    onSettings: () -> Unit,
    onOpen: (String) -> Unit,
    onRequestLogout: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.large
    val avatarAction = if (account == null) {
        Modifier.clickable(onClickLabel = "登录网易云音乐", onClick = onLogin)
    } else Modifier
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.fillMaxWidth().padding(top = 44.dp, bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Cover(
                url = account?.avatar.orEmpty(),
                modifier = Modifier.widthIn(max = 182.dp).fillMaxWidth().aspectRatio(1f)
                    .clip(shape).then(avatarAction),
                emptyIcon = Icons.Rounded.Image,
                placeholderColor = colors.surfaceContainerHighest,
                placeholderIconColor = colors.onSurfaceVariant,
                placeholderIconFraction = 0.21f,
            )
            Text(
                account?.name?.takeIf(String::isNotBlank) ?: if (account == null) "未登录" else "网易云音乐账号",
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, top = 12.dp, end = 16.dp),
                style = MaterialTheme.typography.headlineMedium,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            if (account == null) {
                FilledTonalButton(onClick = onLogin) { Text("登录网易云音乐") }
            } else {
                PersonalStatsRow(account.id, stats, seconds, onOpen)
            }
        }
        Box(Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 12.dp)) {
            PersonalActions(account != null, onSettings, onOpen, onRequestLogout)
        }
    }
}

@Composable
private fun PersonalStatsRow(id: Long, stats: ProfileStats?, seconds: Long?, onOpen: (String) -> Unit) {
    val duration = seconds?.takeIf { it >= 0 }?.let {
        val hours = it / 3_600
        val minutes = it / 60 % 60
        if (hours == 0L && minutes > 0L) "${minutes} 分钟" else "${hours} 小时"
    }
    val entries = listOf(
        "粉丝：${stats?.followers ?: "—"}" to "followers/$id",
        "关注：${stats?.following ?: "—"}" to "following/$id",
        (stats?.level?.let { "Lv.$it" } ?: "Lv.—") to null,
        "听歌时长：${duration ?: "—"}" to "listening",
    )
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            entries.forEachIndexed { index, (label, route) ->
                val start = if (index == 0) 16.dp else 4.dp
                val end = if (index == entries.lastIndex) 16.dp else 4.dp
                val shape = RoundedCornerShape(topStart = start, topEnd = end, bottomStart = start, bottomEnd = end)
                if (route == null) {
                    Surface(shape = shape, color = colors.surfaceContainerLow, contentColor = colors.onSurfaceVariant) {
                        Box(Modifier.heightIn(min = 32.dp).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
                            Text(label, maxLines = 1, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                } else {
                    AssistChip(
                        onClick = { onOpen(route) },
                        label = { Text(label, maxLines = 1) },
                        shape = shape,
                        colors = AssistChipDefaults.assistChipColors(
                            containerColor = colors.surfaceContainerLow,
                            labelColor = colors.onSurfaceVariant,
                        ),
                        border = null,
                    )
                }
            }
        }
    }
}

@Composable
private fun PersonalActions(
    signedIn: Boolean,
    onSettings: () -> Unit,
    onOpen: (String) -> Unit,
    onRequestLogout: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    IconButton(onClick = { expanded = true }) { Icon(Icons.Rounded.MoreVert, "个人页菜单") }
    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
        for ((label, route) in listOf(
            "均衡器 EQ" to "equalizer",
            "音乐云盘" to "cloud",
            "下载管理" to "downloads",
            "听歌数据" to "listening",
        )) {
            DropdownMenuItem(text = { Text(label) }, onClick = {
                expanded = false
                onOpen(route)
            })
        }
        DropdownMenuItem(text = { Text("设置") }, onClick = {
            expanded = false
            onSettings()
        })
        if (signedIn) DropdownMenuItem(text = { Text("退出登录") }, onClick = {
            expanded = false
            onRequestLogout()
        })
    }
}

@Composable
private fun PersonalStatus(text: String, modifier: Modifier = Modifier, onRetry: (() -> Unit)? = null) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyMedium)
        if (onRetry != null) FilledTonalButton(onClick = onRetry) { Text("重试") }
    }
}
