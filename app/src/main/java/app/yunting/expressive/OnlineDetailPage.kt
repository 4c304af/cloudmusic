@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package app.yunting.expressive

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.LocalDate

internal data class DetailLink(val title: String, val route: String, val cover: String = "")
internal data class OnlineDetail(
    val title: String,
    val subtitle: String = "",
    val cover: String = "",
    val songs: List<Song> = emptyList(),
    val links: List<DetailLink> = emptyList(),
    val download: Song? = null,
)

@Composable
internal fun OnlineDetailPage(
    route: String, ready: Boolean, now: Song?, onBack: () -> Unit,
    onOpen: (String) -> Unit, onChoose: (List<Song>, Int) -> Unit,
) {
    val parts = route.split('/')
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val downloads = remember(context) { DownloadStore(context) }
    var feedback by remember(route) { mutableStateOf<String?>(null) }
    var saving by remember(route) { mutableStateOf(false) }
    val detail = rememberRequest(route) { loadDetail(parts, now) }
    val bottomContentPadding = LocalFloatingDockPadding.current
    Column(Modifier.fillMaxSize()) {
        PageHeading(detail.value?.title ?: "详情", onBack)
        RequestContent(detail) { item ->
            val songKeys = remember(item.songs) { item.songs.itemKeys() }
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = detailListPadding(bottomContentPadding, top = 0.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (item.cover.isNotBlank() || item.subtitle.isNotBlank()) item {
                    Card(shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            if (item.cover.isNotBlank()) Cover(item.cover, Modifier.size(72.dp), 20)
                            if (item.subtitle.isNotBlank()) {
                                Text(item.subtitle, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
                item.download?.let { song ->
                    item {
                        FilledTonalButton(onClick = {
                            saving = true
                            feedback = null
                            scope.launch {
                                try {
                                    feedback = downloads.enqueue(song) ?: "已提交下载，可在下载管理查看"
                                } finally {
                                    saving = false
                                }
                            }
                        }, enabled = !saving) { Text(if (saving) "正在获取音源" else "下载歌曲") }
                        feedback?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    }
                }
                items(item.links, key = { it.route }) { link ->
                    OutlinedCard(onClick = { onOpen(link.route) }, modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            if (link.cover.isNotBlank()) Cover(link.cover, Modifier.size(40.dp), 16, Icons.Rounded.Person)
                            Text(link.title, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
                if (item.songs.isNotEmpty()) {
                    item { Text("歌曲", style = MaterialTheme.typography.titleLarge) }
                    itemsIndexed(item.songs, key = { index, _ -> songKeys[index] }, contentType = { _, _ -> "song" }) { index, song ->
                        SongCard(song, now?.id == song.id, ready) { onChoose(item.songs, index) }
                    }
                }
                if (item.links.isEmpty() && item.songs.isEmpty() && item.download == null) item {
                    Text("暂无可展示的内容", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

private fun loadDetail(parts: List<String>, now: Song?): OnlineDetail {
    val rawKey = android.net.Uri.decode(parts.drop(1).joinToString("/")).takeIf(String::isNotBlank) ?: throw IOException()
    return when (parts.first()) {
        "playlist" -> SourceCatalog.playlistDetail(rawKey)
        "album" -> SourceCatalog.albumDetail(rawKey)
        "profile" -> {
            val id = rawKey.toLongOrNull()?.takeIf { it > 0 } ?: throw IOException()
            val profile = Catalog.request("/api/v1/user/detail/$id").getJSONObject("profile")
            val playlists = runCatching { Catalog.userPlaylists(id) }.getOrDefault(emptyList())
            OnlineDetail(profile.optString("nickname"), profile.text("signature"), cover(profile, "avatarUrl"),
                links = listOf(
                    DetailLink("关注 · ${profile.optInt("follows")}", "following/$id"),
                    DetailLink("粉丝 · ${profile.optInt("followeds")}", "followers/$id"),
                ) + playlists.map { DetailLink(it.title, it.route, it.cover) })
        }
        "following", "followers" -> {
            val id = rawKey.toLongOrNull()?.takeIf { it > 0 } ?: throw IOException()
            val follows = parts.first() == "following"
            val response = Catalog.request("/api/user/${if (follows) "getfollows" else "getfolloweds"}/$id",
                "limit" to "50", "offset" to "0")
            val users = response.optJSONArray(if (follows) "follow" else "followeds").objects()
            OnlineDetail(if (follows) "关注" else "粉丝", links = users.mapNotNull {
                val uid = it.optLong("userId").takeIf { value -> value > 0 } ?: return@mapNotNull null
                DetailLink(it.optString("nickname"), "profile/$uid", cover(it, "avatarUrl"))
            }.distinctBy(DetailLink::route))
        }
        "song" -> {
            val neteaseId = rawKey.toLongOrNull()?.takeIf { it > 0 }
            val song = when {
                neteaseId != null -> runCatching {
                    Catalog.songs(Catalog.request("/api/song/detail", "ids" to "[$neteaseId]").optJSONArray("songs")).firstOrNull()
                }.getOrNull() ?: now?.takeIf { it.id == rawKey }
                rawKey.startsWith("qq:") -> runCatching { QqMusicBackend.songDetail(rawKey) }.getOrNull()
                    ?: now?.takeIf { it.id == rawKey }
                rawKey.startsWith("kugou:") -> runCatching { PlatformCatalog.kugouSongDetail(rawKey) }.getOrNull()
                    ?: now?.takeIf { it.id == rawKey }
                rawKey.startsWith("qishui:") -> runCatching { QishuiMusicBackend.songDetail(rawKey) }.getOrNull()
                    ?: now?.takeIf { it.id == rawKey }
                else -> now?.takeIf { it.id == rawKey }
            } ?: throw IOException()
            val sourceLabel = SourceCatalog.source(song.id)?.label
            val subtitle = listOfNotNull(song.artist.takeIf(String::isNotBlank), song.album.takeIf(String::isNotBlank), sourceLabel)
                .joinToString(" · ")
            val albumRoute = when {
                song.albumKey.isNotBlank() -> "album/${android.net.Uri.encode(song.albumKey)}"
                song.albumId > 0 -> "album/${song.albumId}"
                else -> null
            }
            val links = buildList {
                addAll(song.creditsOrLegacy().map(::artistLink))
                if (albumRoute != null) add(DetailLink(song.album.takeIf(String::isNotBlank)?.let { "专辑 · $it" } ?: "查看专辑", albumRoute))
                if (SourceCatalog.hasSongComments(song.id)) {
                    add(DetailLink("评论", "song-comments/${android.net.Uri.encode(song.id)}"))
                }
            }
            OnlineDetail(
                title = song.title,
                subtitle = subtitle,
                cover = song.cover,
                links = links,
                download = song.takeIf { SourceCatalog.onlineId(it.id) && it.localUri == null && !it.id.startsWith("js:") },
            )
        }
        else -> throw IOException()
    }
}

private fun artistLink(artist: SongArtist) = DetailLink("歌手 · ${artist.name}", "artist/${android.net.Uri.encode(artist.key)}")

private fun Song.creditsOrLegacy(): List<SongArtist> = artists.ifEmpty {
    when {
        artistKey.isNotBlank() && artist.isNotBlank() -> listOf(SongArtist(0L, artist.substringBefore(" / "), artistKey))
        artistId > 0L -> listOf(SongArtist(artistId, artist.substringBefore(" / ").ifBlank { "歌手" }))
        else -> emptyList()
    }
}

@Composable
internal fun SongArtistsPage(songId: String, now: Song?, onBack: () -> Unit, onOpenArtist: (String) -> Unit) {
    val bottomContentPadding = LocalFloatingDockPadding.current
    val matchingSong = now?.takeIf { it.id == songId }
    val request = rememberRequest(songId) {
        matchingSong?.artists?.takeIf { it.isNotEmpty() } ?: try {
            val seed = matchingSong ?: Song(songId, "", "")
            SourceCatalog.songCredits(seed).ifEmpty { matchingSong?.creditsOrLegacy().orEmpty() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            matchingSong?.creditsOrLegacy().orEmpty().ifEmpty { throw failure }
        }
    }
    Column(Modifier.fillMaxSize()) {
        PageHeading("查看歌手", onBack)
        RequestContent(request) { artists ->
            if (artists.isEmpty()) {
                Text("这首歌暂无可查看的歌手", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = detailListPadding(bottomContentPadding, top = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(artists, key = SongArtist::key) { artist ->
                        OutlinedCard(onClick = { onOpenArtist(artist.key) }, modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large) {
                            Row(
                                Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Icon(Icons.Rounded.Person, null, tint = MaterialTheme.colorScheme.primary)
                                Text(artist.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun DailyHistoryPage(
    account: Account?, date: String?, ready: Boolean, selected: String?, onBack: () -> Unit,
    onDate: (String) -> Unit, onChoose: (List<Song>, Int) -> Unit,
) {
    val bottomContentPadding = LocalFloatingDockPadding.current
    Column(Modifier.fillMaxSize()) {
        PageHeading(date ?: "历史推荐", onBack)
        if (account == null) {
            Text("登录后可查看历史推荐", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else if (date == null) {
            val dates = rememberRequest(account.id) {
                val values = Catalog.weapi("/weapi/discovery/recommend/songs/history/recent").getJSONObject("data")
                    .getJSONArray("dates")
                (0 until values.length()).mapNotNull { index ->
                    runCatching { LocalDate.parse(values.getString(index)) }.getOrNull()
                }.distinct().sortedDescending()
            }
            RequestContent(dates) { days ->
                if (days.isEmpty()) {
                    Text("暂无可查看的历史推荐", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = detailListPadding(bottomContentPadding, top = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(days, key = { it.toString() }) { day ->
                            OutlinedCard(onClick = { onDate(day.toString()) }, modifier = Modifier.fillMaxWidth()) {
                                Text(day.toString(), Modifier.padding(16.dp), style = MaterialTheme.typography.titleMedium)
                            }
                        }
                    }
                }
            }
        } else {
            val tracks = rememberRequest(account.id to date) {
                val body = JSONObject().put("date", LocalDate.parse(date).toString())
                Catalog.songs(Catalog.weapi("/weapi/discovery/recommend/songs/history/detail", body)
                    .getJSONObject("data").optJSONArray("songs"))
            }
            RequestContent(tracks) { songs ->
                Songs(songs, selected, ready, false, null, "当天暂无推荐曲目", bottomContentPadding) { onChoose(songs, it) }
            }
        }
    }
}

@Composable
internal fun ListeningPage(
    account: Account?,
    onBack: () -> Unit,
    bottomContentPadding: Dp = 0.dp,
    onLogin: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        PageHeading("听歌数据", onBack)
        if (account == null) {
            FilledTonalButton(onClick = onLogin, modifier = Modifier.padding(horizontal = 16.dp)) { Text("登录后查看") }
            return@Column
        }

        var period by rememberSaveable(account.id) { mutableStateOf(ListeningPeriod.History) }
        var weekRequested by rememberSaveable(account.id) { mutableStateOf(false) }
        val duration = rememberRequest(account.id) { Catalog.listeningDuration() }
        val profile = rememberRequest(account.id) { Catalog.profileStats(account.id) }
        val history = rememberRequest(account.id) { Catalog.listeningCounts(account.id) }
        val week = if (weekRequested || period == ListeningPeriod.Week) rememberRequest(account.id) {
            Catalog.listeningCounts(account.id, period = ListeningPeriod.Week)
        } else null
        val ranking = if (period == ListeningPeriod.Week) requireNotNull(week) else history
        val tracks = remember(ranking.value) {
            ranking.value.orEmpty().sortedByDescending(ListeningCount::count)
        }
        val playCount = remember(tracks) { tracks.sumOf(ListeningCount::count) }
        val topArtists = remember(tracks) {
            tracks.flatMap { record -> record.song.artists.map { artist -> artist to record.count } }
                .groupBy { it.first.id }.values.map { credits ->
                    credits.first().first.name to credits.sumOf { it.second }
                }
                .sortedByDescending { it.second }
                .take(3)
        }

        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = detailListPadding(bottomContentPadding),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item("listening-duration") {
                ListeningMetric("累计收听时长", duration) { seconds ->
                    "${seconds / 3_600} 小时 ${seconds / 60 % 60} 分钟"
                }
            }
            item("listening-total") {
                ListeningMetric("累计听歌", profile) { stats ->
                    stats.listenedSongs?.let { "$it 首" } ?: "暂无统计"
                }
            }
            item("listening-range") {
                Text("收听榜单", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 8.dp))
                SecondaryTabRow(selectedTabIndex = period.ordinal) {
                    ListeningPeriod.entries.forEach { range ->
                        Tab(
                            selected = period == range,
                            onClick = {
                                if (range == ListeningPeriod.Week) weekRequested = true
                                period = range
                            },
                            text = { Text(range.label) },
                        )
                    }
                }
            }
            if (ranking.value == null) {
                item("listening-ranking-status") { ListeningRequestStatus(ranking, "暂时无法加载收听榜单") }
            } else if (tracks.isEmpty()) {
                item("listening-empty") {
                    Text("这一时段暂无收听记录", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                item("listening-ranking-summary") {
                    Text(
                        "榜单包含 ${tracks.size} 首歌，共收听 $playCount 次",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                item("listening-top-songs") {
                    Text("最常听的歌曲", style = MaterialTheme.typography.titleMedium)
                }
                items(tracks.take(8), key = { entry -> "${period.name}:${entry.song.id}" }) { entry ->
                    ListItem(
                        headlineContent = { Text(entry.song.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        supportingContent = { Text(entry.song.artist, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingContent = { Cover(entry.song.cover, Modifier.size(40.dp), 10, Icons.Rounded.MusicNote) },
                        trailingContent = { Text("${entry.count} 次") },
                        modifier = Modifier.animateItem(),
                    )
                }
                if (topArtists.isNotEmpty()) item("listening-top-artists") {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("榜单中最常听的歌手", style = MaterialTheme.typography.titleMedium)
                        topArtists.forEach { (name, count) ->
                            ListItem(
                                headlineContent = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                trailingContent = { Text("$count 次") },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun <T : Any> ListeningMetric(
    title: String,
    request: RequestState<T>,
    display: (T) -> String,
) {
    Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            val value = request.value
            if (value == null) ListeningRequestStatus(request, "暂时无法读取$title")
            else Text(display(value), style = MaterialTheme.typography.headlineSmall)
        }
    }
}

@Composable
private fun ListeningRequestStatus(request: RequestState<*>, failure: String) {
    if (request.failed) {
        Text(failure, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = request.retry) { Text("重试") }
    } else {
        LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 6.dp))
    }
}

private fun detailListPadding(bottomContentPadding: Dp, top: Dp = 8.dp) =
    PaddingValues(start = 16.dp, top = top, end = 16.dp, bottom = 16.dp + bottomContentPadding)

internal data class RequestState<T>(val value: T?, val failed: Boolean, val retry: () -> Unit)

@Composable
internal fun <T : Any> rememberRequest(key: Any, load: () -> T): RequestState<T> {
    var value by remember(key) { mutableStateOf<T?>(null) }
    var failed by remember(key) { mutableStateOf(false) }
    var attempt by remember(key) { mutableIntStateOf(0) }
    val request by rememberUpdatedState(load)
    LaunchedEffect(key, attempt) {
        failed = false
        try {
            value = withContext(Dispatchers.IO) { request() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    return RequestState(value, failed) { attempt++ }
}

@Composable
private fun <T : Any> RequestContent(result: RequestState<T>, content: @Composable (T) -> Unit) {
    val value = result.value
    when {
        value != null -> content(value)
        result.failed -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("暂时无法加载此页面", color = MaterialTheme.colorScheme.error)
            FilledTonalButton(onClick = result.retry) { Text("重试") }
        }
        else -> LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
    }
}

private fun JSONArray?.objects() = (0 until (this?.length() ?: 0)).mapNotNull { this?.optJSONObject(it) }
private fun JSONObject.text(key: String) = if (isNull(key)) "" else optString(key)
private fun cover(data: JSONObject, key: String) = Catalog.httpsUri(data.text(key))?.toString().orEmpty()
