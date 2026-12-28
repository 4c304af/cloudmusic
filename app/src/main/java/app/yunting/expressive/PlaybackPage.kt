@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package app.yunting.expressive

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowBackIos
import androidx.compose.material.icons.automirrored.rounded.ArrowForwardIos
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.abs

@Composable
internal fun PlaybackPage(
    state: PlayerState,
    model: PlayerModel,
    wide: Boolean,
    lyricsExpanded: Boolean,
    onOpenLyrics: () -> Unit,
    browse: () -> Unit,
    onCollapse: () -> Unit,
    onDetails: (String) -> Unit,
    onAlbum: (String) -> Unit,
    onArtist: (String) -> Unit,
    onArtistCredits: (Song) -> Unit,
    onComments: (String) -> Unit,
    onLogin: () -> Unit,
) {
    val song = state.now
    val songActions = rememberPlayerSongActions(song, state.account, model::refreshUserPlaylists, onLogin)
    var showQueue by rememberSaveable { mutableStateOf(false) }
    var showMiniLyrics by rememberSaveable { mutableStateOf(false) }
    var landscapePanel by rememberSaveable { mutableIntStateOf(0) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val position = remember(song?.id) { mutableLongStateOf(model.position()) }
    LaunchedEffect(song?.id, state.playing, state.seekRevision, lifecycle) {
        if (song == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            position.longValue = model.position()
            if (state.playing) {
                while (isActive) {
                    delay(120)
                    position.longValue = model.position()
                }
            }
        }
    }
    val openComments: (() -> Unit)? = song?.id?.takeIf(SourceCatalog::hasSongComments)?.let { id -> { onComments(id) } }
    val hasArtistTarget = song != null && (
        song.artists.isNotEmpty() || song.artistKey.isNotBlank() || song.artistId > 0L ||
            SourceCatalog.source(song.id) in setOf(
                MusicSourceMode.Netease, MusicSourceMode.QQ, MusicSourceMode.Kugou, MusicSourceMode.Qishui,
            )
        )
    val seek: (Long) -> Unit = remember(model, position, state.duration) {
        { target ->
            val clamped = target.coerceIn(0, state.duration)
            position.longValue = clamped
            model.seek(clamped)
        }
    }

    Column(
        Modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .semantics { paneTitle = if (lyricsExpanded) "全屏歌词" else "正在播放" },
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            FilledTonalIconButton(onClick = onCollapse, modifier = Modifier.size(56.dp)) {
                if (lyricsExpanded) Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回播放页")
                else Icon(Icons.Rounded.ArrowDownward, "收起播放页")
            }
            if (lyricsExpanded) {
                Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                    Text("歌词", style = MaterialTheme.typography.titleLarge)
                    song?.let {
                        Text(it.title, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            PlayerOverflowMenu(
                song = song,
                onOpenDetails = { song?.id?.takeIf(SourceCatalog::onlineId)?.let(onDetails) },
                onOpenQueue = { showQueue = true },
                onOpenLyrics = onOpenLyrics.takeUnless { lyricsExpanded },
                modifier = Modifier.size(56.dp),
                onOpenAlbum = onAlbum,
                onOpenArtist = if (hasArtistTarget) ({ onArtistCredits(song) }) else null,
                onAddToPlaylist = songActions.onAddToPlaylist.takeIf { songActions.addEnabled },
                onFavorite = songActions.onFavorite.takeIf { songActions.favoriteEnabled },
                isFavorite = songActions.isFavorite,
                onOpenComments = openComments,
                miniLyricsVisible = showMiniLyrics,
                onToggleMiniLyrics = { showMiniLyrics = !showMiniLyrics },
                onChooseSimilar = model::play,
                onInsertSimilar = model::insertSimilarNext,
                onStartSimilar = model::startSimilarRoaming,
            )
        }
        val adaptiveInfo = LocalWindowAdaptiveInfo.current
        val maxCoverSize = if (adaptiveInfo.isLargeWidthOrLarger) 420.dp else 350.dp
        val useSideBySide = wide || adaptiveInfo.isMediumWidthOrLarger || adaptiveInfo.isCompactHeight
        Crossfade(
            targetState = lyricsExpanded,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            animationSpec = tween(180),
            label = "full-screen lyrics",
        ) { showLyrics ->
            when {
                song == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Icon(Icons.Rounded.GraphicEq, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(state.playbackError ?: "播放队列为空", style = MaterialTheme.typography.titleLarge)
                        Button(onClick = browse) { Text("搜索歌曲") }
                    }
                }
                showLyrics -> FullScreenLyrics(song, state, position, model, seek)
                // Canonical foldable tabletop posture: artwork on top half, lyrics/queue on bottom half
                adaptiveInfo.isTabletopPosture -> Column(
                    Modifier.fillMaxSize().padding(horizontal = adaptiveInfo.horizontalMargin),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Row(
                        Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(adaptiveInfo.paneSpacing),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BoxWithConstraints(Modifier.weight(0.9f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                            val coverSize = minOf(maxWidth, maxHeight, 320.dp).coerceAtLeast(112.dp)
                            PlayerArtwork(song, showMiniLyrics, state, position, coverSize, onOpenLyrics)
                        }
                        Column(Modifier.weight(1.1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            PlayerMetadata(song, state, onArtist, Modifier.fillMaxWidth())
                            PlayerTimeline(song.id, position, state, seek, Modifier.fillMaxWidth())
                            PlayerTransport(state, model, 56.dp, Modifier.fillMaxWidth())
                        }
                    }
                    Column(Modifier.weight(1f).fillMaxWidth()) {
                        PanelTabs(landscapePanel) { landscapePanel = it }
                        Crossfade(landscapePanel, Modifier.weight(1f), animationSpec = tween(200), label = "tabletop player panel") { panel ->
                            PlayerPanel(panel, state, position, model, seek)
                        }
                    }
                }
                useSideBySide -> Row(
                    Modifier.fillMaxSize().padding(horizontal = adaptiveInfo.horizontalMargin),
                    horizontalArrangement = Arrangement.spacedBy(adaptiveInfo.paneSpacing),
                ) {
                    BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
                        val coverSize = minOf(maxWidth, maxCoverSize, (maxHeight - 185.dp).coerceAtLeast(112.dp))
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                            PlayerArtwork(song, showMiniLyrics, state, position, coverSize, onOpenLyrics)
                            PlayerMetadata(song, state, onArtist,
                                Modifier.widthIn(max = maxCoverSize).fillMaxWidth().padding(top = 6.dp))
                            PlayerTimeline(song.id, position, state, seek, Modifier.widthIn(max = maxCoverSize + 20.dp).fillMaxWidth())
                            PlayerTransport(state, model, if (adaptiveInfo.isExpandedHeightOrLarger) 72.dp else 56.dp,
                                Modifier.widthIn(max = maxCoverSize + 20.dp).fillMaxWidth())
                        }
                    }
                    Column(Modifier.weight(1.1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally) {
                        PanelTabs(landscapePanel) { landscapePanel = it }
                        Crossfade(landscapePanel, Modifier.weight(1f), animationSpec = tween(200), label = "player panel") { panel ->
                            PlayerPanel(panel, state, position, model, seek)
                        }
                    }
                }
                else -> BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    val coverWidth = (maxWidth - 40.dp).coerceIn(1.dp, maxCoverSize)
                    val textSpace = 100.dp * (LocalDensity.current.fontScale - 1f).coerceAtLeast(0f)
                    val coverSize = minOf(coverWidth, (maxHeight - 448.dp - textSpace).coerceAtLeast(128.dp))
                    val transportHeight = when {
                        adaptiveInfo.isExpandedHeightOrLarger -> 96.dp
                        !adaptiveInfo.isCompactHeight -> 72.dp
                        else -> 56.dp
                    }
                    Column(
                        Modifier.widthIn(max = 460.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                            .padding(start = 10.dp, end = 10.dp, top = 12.dp, bottom = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        PlayerArtwork(song, showMiniLyrics, state, position, coverSize, onOpenLyrics)
                        PlayerMetadata(song, state, onArtist,
                            Modifier.widthIn(max = 350.dp).fillMaxWidth().padding(top = 6.dp))
                        PlayerTimeline(song.id, position, state, seek,
                            Modifier.widthIn(max = 370.dp).fillMaxWidth())
                        PlayerTransport(state, model, transportHeight, Modifier.fillMaxWidth())
                        Spacer(Modifier.height(24.dp))
                        PlayerFeaturedComment(song.id, { openComments?.invoke() },
                            Modifier.widthIn(max = 360.dp).fillMaxWidth().heightIn(min = 92.dp))
                    }
                }
            }
        }
    }
    if (showQueue) {
        ModalBottomSheet(onDismissRequest = { showQueue = false }) {
            Column(Modifier.fillMaxWidth().fillMaxHeight(0.68f)) {
                PageHeading("播放队列", { showQueue = false })
                Box(Modifier.weight(1f)) { PlayerPanel(1, state, position, model, seek) }
            }
        }
    }
}

@Composable
private fun FullScreenLyrics(
    song: Song,
    state: PlayerState,
    position: State<Long>,
    model: PlayerModel,
    onSeek: (Long) -> Unit,
) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.weight(1f).widthIn(max = 820.dp).fillMaxWidth()) {
            PlayerPanel(0, state, position, model, onSeek, fullScreen = true)
        }
        Row(
            Modifier.widthIn(max = 620.dp).fillMaxWidth().padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FilledTonalIconButton(onClick = model::toggle) {
                Icon(if (state.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (state.playing) "暂停" else "播放")
            }
            PlayerTimeline(song.id, position, state, onSeek, Modifier.weight(1f))
        }
    }
}

@Composable
private fun PlayerArtwork(
    song: Song,
    showMiniLyrics: Boolean,
    state: PlayerState,
    position: State<Long>,
    side: Dp,
    onOpenLyrics: () -> Unit,
) {
    Box(
        Modifier.size(side).clip(RoundedCornerShape(32.dp))
            .clickable(role = Role.Button, onClickLabel = "显示全屏歌词", onClick = onOpenLyrics)
            .semantics { contentDescription = "专辑封面" },
    ) {
        Cover(song.cover, Modifier.fillMaxSize(), radius = 32, emptyIcon = Icons.Rounded.Image)
        val lineIndex by remember(state.lyrics, state.lyricDelay, position) {
            derivedStateOf { state.lyrics.indexAt(position.value, state.lyricDelay) }
        }
        val line = if (showMiniLyrics) state.lyrics.getOrNull(lineIndex) else null
        if (line != null) {
            Surface(
                modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp).fillMaxWidth(),
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
                shape = MaterialTheme.shapes.large,
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Text(line.text, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (line.translation.isNotBlank()) {
                        Text(line.translation, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerMetadata(song: Song, state: PlayerState, onArtist: (String) -> Unit, modifier: Modifier) {
    Column(modifier) {
        Text(song.title, fontSize = 28.sp, lineHeight = 36.sp)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            PlayerArtist(song, onArtist)
            PlayerOutputDevice(state.account)
        }
        state.playbackError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun PlayerTransport(state: PlayerState, model: PlayerModel, height: Dp, modifier: Modifier) {
    Row(modifier.height(height), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
        val dimensions = Modifier.weight(1f).fillMaxHeight()
        val size = if (height >= 90.dp) 28.dp else 24.dp
        PlayerGroupButton(0, 4, model::cycleMode, dimensions) {
            val labels = listOf("列表循环", "随机播放", "单曲循环")
            val icons = listOf(Icons.Rounded.Refresh, Icons.Rounded.Shuffle, Icons.Rounded.RepeatOne)
            Icon(icons[state.mode], labels[state.mode], Modifier.size(size))
        }
        PlayerGroupButton(1, 4, model::previous, dimensions) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBackIos, "上一首", Modifier.size(size))
        }
        PlayerGroupButton(2, 4, model::toggle, dimensions) {
            AnimatedContent(state.playing, label = "play or pause") { playing ->
                Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (playing) "暂停" else "播放", Modifier.size(size))
            }
        }
        PlayerGroupButton(3, 4, model::next, dimensions) {
            Icon(Icons.AutoMirrored.Rounded.ArrowForwardIos, "下一首", Modifier.size(size))
        }
    }
}

@Composable
private fun PlayerGroupButton(
    index: Int,
    count: Int,
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val shapes = when (index) {
        0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
        count - 1 -> ButtonGroupDefaults.connectedTrailingButtonShapes()
        else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
    }
    FilledTonalIconButton(
        onClick = onClick,
        shapes = IconButtonShapes(shapes.shape, shapes.pressedShape),
        modifier = modifier,
        enabled = enabled,
        content = content,
    )
}

@Composable
private fun PlayerTimeline(track: String, position: State<Long>, state: PlayerState, onSeek: (Long) -> Unit, modifier: Modifier) {
    var drag by remember(track) { mutableStateOf<Float?>(null) }
    var releasedSeek by remember(track) { mutableStateOf<Float?>(null) }
    val duration = state.duration
    val currentPosition = position.value
    val liveRatio = if (duration > 0L) (currentPosition.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val smoothRatio = animateFloatAsState(liveRatio, tween(140, easing = LinearEasing), label = "timeline progress")
    LaunchedEffect(releasedSeek) {
        if (releasedSeek != null) {
            delay(160)
            releasedSeek = null
        }
    }
    val seekRatio = drag ?: releasedSeek
    val slider = remember(track) { SliderState(value = liveRatio) }
    SideEffect { slider.value = seekRatio ?: liveRatio }
    val density = LocalDensity.current
    val stroke = remember(density) { with(density) { Stroke(width = 8.dp.toPx(), cap = StrokeCap.Round) } }
    val shownPosition = seekRatio?.let { (it * duration).toLong() } ?: currentPosition.coerceIn(0L, duration)
    val colors = MaterialTheme.colorScheme
    Column(modifier) {
        Slider(
            state = slider,
            onValueChange = { drag = it; releasedSeek = null },
            onValueChangeFinished = {
                drag?.let {
                    releasedSeek = it
                    onSeek((it * duration).toLong())
                }
                drag = null
            },
            enabled = duration > 0,
            modifier = Modifier.fillMaxWidth().height(48.dp).semantics {
                contentDescription = "歌曲进度"
                stateDescription = "${formatTime(shownPosition)} / ${formatTime(duration)}"
            },
            thumb = { Spacer(Modifier.size(8.dp)) },
            track = {
                LinearWavyProgressIndicator(
                    progress = { seekRatio ?: smoothRatio.value },
                    modifier = Modifier.fillMaxWidth().height(16.dp).clearAndSetSemantics { },
                    color = colors.primary,
                    trackColor = colors.secondaryContainer,
                    stroke = stroke,
                    trackStroke = stroke,
                    gapSize = 5.dp,
                    stopSize = 4.dp,
                    amplitude = { if (drag == null) 0.65f else 0f },
                    waveSpeed = if (state.playing) 32.dp else 0.dp,
                )
            },
        )
        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatTime(shownPosition), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            Text(formatTime(duration), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun PanelTabs(selected: Int, onChange: (Int) -> Unit) {
    SecondaryTabRow(selectedTabIndex = selected, containerColor = Color.Transparent) {
        Tab(selected == 0, { onChange(0) }, text = { Text("歌词") })
        Tab(selected == 1, { onChange(1) }, text = { Text("队列") })
    }
}

@Composable
private fun PlayerPanel(
    panel: Int,
    state: PlayerState,
    position: State<Long>,
    model: PlayerModel,
    onSeek: (Long) -> Unit,
    fullScreen: Boolean = false,
) {
    if (panel == 1) {
        Songs(state.queue, state.now?.id, state.ready, false, null, "播放队列为空", onChoose = model::select)
        return
    }
    val index by remember(state.lyrics, state.lyricDelay, position) {
        derivedStateOf { state.lyrics.indexAt(position.value, state.lyricDelay) }
    }
    val songId = state.now?.id
    val list = key(songId) { rememberLazyListState() }
    var followPlayback by rememberSaveable(songId) { mutableStateOf(true) }
    val manualScroll = remember(songId) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y != 0f) {
                    followPlayback = false
                }
                return Offset.Zero
            }
        }
    }
    LaunchedEffect(index, songId, state.lyrics.size, followPlayback) {
        if (followPlayback && state.lyrics.isNotEmpty()) {
            val target = (index - 1).coerceAtLeast(0)
            if (abs(target - list.firstVisibleItemIndex) > 8) list.scrollToItem(target)
            else list.animateScrollToItem(target)
        }
    }
    Box(Modifier.fillMaxSize()) {
        if (state.lyrics.isEmpty()) {
            Text("暂无同步歌词", Modifier.align(Alignment.Center))
        } else {
            val verticalPadding = if (fullScreen) 20.dp else 10.dp
            LazyColumn(
                state = list,
                modifier = Modifier.fillMaxSize().nestedScroll(manualScroll),
                contentPadding = PaddingValues(
                    start = 12.dp,
                    end = 12.dp,
                    top = verticalPadding,
                    bottom = if (followPlayback) verticalPadding else 64.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(if (fullScreen) 20.dp else 12.dp),
            ) {
                itemsIndexed(state.lyrics) { lineIndex, line ->
                    val active = lineIndex == index
                    val color by animateColorAsState(if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, label = "lyric line")
                    Column(Modifier.fillMaxWidth().clickable {
                        onSeek(line.timeMs + state.lyricDelay)
                        followPlayback = true
                    }) {
                        Text(line.text, color = color, fontSize = if (fullScreen) 25.sp else 21.sp,
                            lineHeight = if (fullScreen) 35.sp else 30.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
                        if (line.translation.isNotBlank()) {
                            Text(line.translation, fontSize = if (fullScreen) 16.sp else 13.sp,
                                lineHeight = if (fullScreen) 24.sp else 20.sp, color = color)
                        }
                    }
                }
            }
            if (!followPlayback) {
                FilledTonalButton(
                    onClick = { followPlayback = true },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp),
                ) {
                    Text("回到当前歌词")
                }
            }
        }
    }
}

private fun formatTime(ms: Long): String {
    val seconds = ms / 1_000
    return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
}
