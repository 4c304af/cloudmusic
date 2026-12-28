@file:OptIn(
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class,
)

package app.yunting.expressive

import android.os.Build
import android.os.Bundle
import android.content.Intent
import android.net.Uri
import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Comment
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    private var widgetDestination by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SourceCatalog.initialize(this)
        enableEdgeToEdge()
        applyImmersiveStatusBar(window)
        widgetDestination = intent.action
        setContent { YuntingTheme { MusicWorkspace(widgetDestination, { widgetDestination = null }) } }
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveStatusBar(window)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveStatusBar(window)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        widgetDestination = intent.action
        applyImmersiveStatusBar(window)
    }
}

internal fun applyImmersiveStatusBar(window: Window) {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }
    WindowCompat.getInsetsController(window, window.decorView).apply {
        systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        hide(WindowInsetsCompat.Type.systemBars())
    }
    window.decorView.post {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }
}

@Composable
internal fun ImmersiveDialogWindow() {
    val view = LocalView.current
    SideEffect {
        (view.parent as? DialogWindowProvider)?.window?.let(::applyImmersiveStatusBar)
    }
}

private enum class Destination(val label: String, val icon: ImageVector) {
    Discover("首页", Icons.Rounded.Home),
    Search("搜索", Icons.Rounded.Search),
    Personal("个人", Icons.Rounded.Person),
    Library("歌单", Icons.Rounded.QueueMusic),
}

private enum class Page {
    Discover, Search, Personal, Library, Daily, Recent, Settings, Player, Login, Detail
}

@Composable
private fun MusicWorkspace(widgetDestination: String?, consumeDestination: () -> Unit, model: PlayerModel = viewModel()) {
    val state by model.state.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableStateOf(Destination.Discover) }
    var about by rememberSaveable { mutableStateOf(false) }
    var overlay by rememberSaveable { mutableStateOf<Page?>(null) }
    var returnTo by rememberSaveable { mutableStateOf<Page?>(null) }
    var focusSearch by rememberSaveable { mutableStateOf(false) }
    var searchHistoryOpen by rememberSaveable { mutableStateOf(false) }
    var voiceRequest by rememberSaveable { mutableIntStateOf(0) }
    var details by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var playingOverDetails by rememberSaveable { mutableStateOf(false) }
    var playerReturnDepths by rememberSaveable { mutableStateOf(arrayListOf<Int>()) }
    var playerShowsLyrics by rememberSaveable { mutableStateOf(false) }
    val saveablePages = rememberSaveableStateHolder()
    val detail = details.lastOrNull()
    val current = when {
        playingOverDetails -> Page.Player
        detail != null -> Page.Detail
        else -> overlay ?: Page.valueOf(page.name)
    }
    val searchingHistory = current == Page.Search && searchHistoryOpen
    val showNav = current != Page.Player && current != Page.Login && detail != "login" && !searchingHistory

    fun openDetail(route: String) {
        playingOverDetails = false
        if (details.lastOrNull() != route) details = ArrayList(details + route)
    }

    fun openDetailFromPlayer(route: String) {
        if (playingOverDetails) {
            playerReturnDepths = ArrayList(playerReturnDepths + details.size)
            details = ArrayList(details + route)
            playingOverDetails = false
        } else {
            openDetail(route)
        }
    }

    fun openSongArtist(song: Song) {
        val singleKey = song.artists.singleOrNull()?.key
            ?: song.artistKey.takeIf { song.artists.isEmpty() && !song.artist.contains(" / ") && it.isNotBlank() }
            ?: song.artistId.takeIf { song.artists.isEmpty() && !song.artist.contains(" / ") && it > 0L }?.toString()
        if (singleKey != null) {
            openDetailFromPlayer("artist/${Uri.encode(singleKey)}")
        } else if (SourceCatalog.onlineId(song.id)) {
            openDetailFromPlayer("song-artists/${Uri.encode(song.id)}")
        }
    }

    fun goBack() {
        when {
            current == Page.Player && playerShowsLyrics -> playerShowsLyrics = false
            playingOverDetails -> playingOverDetails = false
            details.isNotEmpty() -> {
                details = ArrayList(details.dropLast(1))
                if (playerReturnDepths.lastOrNull() == details.size) {
                    playerReturnDepths = ArrayList(playerReturnDepths.dropLast(1))
                    playingOverDetails = true
                }
            }
            overlay != null -> {
                overlay = returnTo
                returnTo = null
            }
            page == Destination.Library && state.playlist != null -> model.closePlaylist()
            else -> page = Destination.Discover
        }
    }

    fun finishLogin(account: Account) {
        model.completeLogin(account)
        goBack()
    }

    fun navigate(target: Destination) {
        if (target == Destination.Library && target == page) model.closePlaylist()
        focusSearch = false
        searchHistoryOpen = false
        voiceRequest = 0
        overlay = null
        returnTo = null
        details = arrayListOf()
        playingOverDetails = false
        playerReturnDepths = arrayListOf()
        playerShowsLyrics = false
        page = target
    }

    fun search(voice: Boolean) {
        navigate(Destination.Search)
        if (voice) {
            voiceRequest = 1
        } else {
            searchHistoryOpen = true
            focusSearch = true
        }
    }

    LaunchedEffect(widgetDestination) {
        when (widgetDestination) {
            "app.yunting.RECENT" -> {
                model.closePlaylist()
                navigate(Destination.Library)
                overlay = Page.Recent
            }
            "app.yunting.PLAYER" -> {
                if (details.isNotEmpty()) playingOverDetails = true else if (overlay != Page.Player) {
                    returnTo = overlay
                    overlay = Page.Player
                }
            }
        }
        if (widgetDestination != null) consumeDestination()
    }
    BackHandler(details.isNotEmpty() || overlay != null || page != Destination.Discover) { goBack() }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { model.importAudio(it) }
    val chooseSong: (List<Song>, Int) -> Unit = { songs, index ->
        model.play(songs, index)
        if (details.isNotEmpty()) {
            playingOverDetails = true
        } else if (overlay != Page.Player) {
            returnTo = overlay
            overlay = Page.Player
        }
    }
    val showPlayer = {
        if (details.isNotEmpty()) {
            playingOverDetails = true
        } else {
            returnTo = overlay
            overlay = Page.Player
        }
    }

    val adaptiveInfo = rememberAdaptiveInfo()
    val safeArea = WindowInsets.safeDrawing
    val bottomInsets = WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Bottom)
    val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val navType = adaptiveInfo.navType
    val showSideNav = navType != AdaptiveNavType.Bar && showNav && !keyboardVisible
    val wide = adaptiveInfo.isMediumWidthOrLarger || adaptiveInfo.isCompactHeight
    CompositionLocalProvider(LocalWindowAdaptiveInfo provides adaptiveInfo) {
    Box(
        Modifier.fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        Row(Modifier.fillMaxSize()) {
            if (showSideNav) {
                val sideInsets = Modifier
                    .windowInsetsPadding(safeArea.only(WindowInsetsSides.Top + WindowInsetsSides.Start))
                when (navType) {
                    AdaptiveNavType.PermanentDrawer -> PermanentAdaptiveDrawer(page, ::navigate, sideInsets)
                    AdaptiveNavType.Rail -> FloatingNavigationRail(page, ::navigate, sideInsets.align(Alignment.CenterVertically))
                    AdaptiveNavType.Bar -> Unit
                }
            }
            Scaffold(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                containerColor = MaterialTheme.colorScheme.background,
                contentWindowInsets = safeArea.only(WindowInsetsSides.Bottom),
                bottomBar = {
                    if (showNav && !keyboardVisible) {
                        Column(Modifier.fillMaxWidth().windowInsetsPadding(bottomInsets)) {
                            NowPlayingBar(state, showPlayer, model::toggle)
                            if (!showSideNav) FloatingNavigationBar(page, ::navigate)
                        }
                    }
                },
            ) { padding ->
                val dockPadding = padding.calculateBottomPadding()
                AnimatedContent(
                    targetState = Triple(current, detail.takeIf { current == Page.Detail },
                        state.playlist?.route.takeIf { current == Page.Library }),
                    modifier = Modifier.fillMaxSize().consumeWindowInsets(padding),
                    transitionSpec = {
                        val direction = if (targetState.first.ordinal > initialState.first.ordinal) 1 else -1
                        (slideInHorizontally(tween(230)) { it / 10 * direction } + fadeIn(tween(180)))
                            .togetherWith(slideOutHorizontally(tween(230)) { -it / 10 * direction } + fadeOut(tween(170)))
                    },
                    label = "page navigation",
                ) { (screen, route, playlistRoute) ->
                    saveablePages.SaveableStateProvider(route ?: playlistRoute?.let { "library/$it" } ?: screen.name) {
                        val fullScreen = screen == Page.Player || screen == Page.Login || route == "login"
                        val fullBleed = screen == Page.Player
                        val horizontalSides = if (showSideNav) WindowInsetsSides.End else WindowInsetsSides.Horizontal
                        CompositionLocalProvider(LocalFloatingDockPadding provides if (fullScreen) 0.dp else dockPadding) {
                            Box(
                                Modifier.fillMaxSize()
                                    .padding(bottom = if (fullScreen) dockPadding else 0.dp)
                                    .then(
                                        if (fullBleed) Modifier
                                        else Modifier.windowInsetsPadding(safeArea.only(WindowInsetsSides.Top + horizontalSides)),
                                    ),
                            ) {
                                when (screen) {
                                    Page.Discover -> ExpressiveHomePage(
                                        state,
                                        onAccount = { if (state.sourceMode != MusicSourceMode.Netease) navigate(Destination.Personal)
                                            else if (state.account == null) overlay = Page.Login else navigate(Destination.Personal) },
                                        onSettings = { overlay = Page.Settings },
                                        onSearch = { search(false) },
                                        onVoiceSearch = { search(true) },
                                        onDaily = { overlay = if (state.sourceMode != MusicSourceMode.Netease) Page.Daily
                                            else if (state.account == null) Page.Login else Page.Daily },
                                        onSong = chooseSong,
                                        onFeatured = { openDetail(it.route) },
                                        onRefreshFeatured = model::loadFeatured,
                                        bottomContentPadding = dockPadding,
                                    )
                                    Page.Search -> ExpressiveSearchPage(
                                        state, current == Page.Search, focusSearch, voiceRequest, model::search,
                                        onChoose = chooseSong,
                                        onOpenResult = ::openDetail,
                                        onRemoveHistory = model::removeSearchHistory,
                                        onClearHistory = model::clearSearchHistory,
                                        historyOpen = searchHistoryOpen,
                                        onHistoryOpenChange = { searchHistoryOpen = it },
                                        onBack = ::goBack,
                                        onPlaylist = { openDetail(it.route) },
                                        onStyles = { openDetail("styles") },
                                        onRecognition = { openDetail("recognition") },
                                        onVoiceConsumed = { voiceRequest = 0 },
                                        onFocusConsumed = { focusSearch = false },
                                        bottomContentPadding = dockPadding,
                                    )
                                    Page.Personal -> if (state.sourceMode != MusicSourceMode.Netease) {
                                        SourcePersonalPage(
                                            state = state,
                                            onSettings = { overlay = Page.Settings },
                                            onOpenEqualizer = { openDetail("equalizer") },
                                            onOpenDownloads = { openDetail("downloads") },
                                            onOpenRecent = { overlay = Page.Recent },
                                            onOpenPlaylist = { openDetail(it.route) },
                                            onSourcesChanged = { model.reloadSource() },
                                            bottomPadding = dockPadding,
                                        )
                                    } else PersonalPage(
                                        state, onLogin = { overlay = Page.Login }, onLogout = model::logout,
                                        onSettings = { overlay = Page.Settings },
                                        onOpen = ::openDetail,
                                        onChoose = chooseSong,
                                        onRefreshPlaylists = model::refreshUserPlaylists,
                                        bottomContentPadding = dockPadding,
                                    )
                                    Page.Library -> {
                                        var librarySnapshot by remember(playlistRoute, state.sourceRevision) { mutableStateOf(state) }
                                        var sourceLoginMode by remember { mutableStateOf<MusicSourceMode?>(null) }
                                        val matchingLibrary = state.playlist?.route == playlistRoute
                                        SideEffect { if (matchingLibrary) librarySnapshot = state }
                                        LibraryPage(
                                            if (matchingLibrary) state else librarySnapshot,
                                            model::openPlaylist, model::closePlaylist,
                                            onImport = { files.launch(arrayOf("audio/*")) },
                                            onChoose = chooseSong,
                                            onLogin = {
                                                if (state.sourceMode == MusicSourceMode.Netease) overlay = Page.Login
                                                else sourceLoginMode = state.sourceMode
                                            },
                                            onComments = { openDetail("comments/A_PL_0_/${it.id}") },
                                            onManage = { openDetail(if (it == null) "playlist-manage" else "playlist-manage/${it.id}") },
                                            bottomContentPadding = dockPadding,
                                        )
                                        sourceLoginMode?.let { mode ->
                                            SourceLoginDialog(mode) {
                                                sourceLoginMode = null
                                                model.reloadSource()
                                            }
                                        }
                                    }
                                    Page.Daily -> Column(Modifier.fillMaxSize()) {
                                        PageHeading(if (state.sourceMode == MusicSourceMode.Netease) "每日推荐" else "发现音乐", ::goBack)
                                        FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            FilledTonalButton(onClick = model::discover, enabled = !state.discovering) { Text("刷新") }
                                            if (state.sourceMode == MusicSourceMode.Netease) {
                                                TextButton(onClick = { openDetail("daily-history") }) { Text("历史推荐") }
                                            }
                                        }
                                        Songs(state.discovery, state.now?.id, state.ready, state.discovering,
                                            state.discoveryError, "暂无推荐曲目", dockPadding) { chooseSong(state.discovery, it) }
                                    }
                                    Page.Recent -> Column(Modifier.fillMaxSize()) {
                                        PageHeading("最近播放", ::goBack)
                                        Songs(state.recent, state.now?.id, state.ready, false, null, "暂无播放记录", dockPadding) {
                                            chooseSong(state.recent, it)
                                        }
                                    }
                                    Page.Settings -> SettingsPage(
                                        onBack = ::goBack, onAbout = { about = true },
                                        onOpenEqualizer = { openDetail("equalizer") },
                                        lyricDelay = state.lyricDelay, onLyricDelayChange = model::setLyricDelay,
                                        sourceMode = state.sourceMode, onSourceModeChange = model::setSourceMode,
                                        onSourcesChanged = { model.reloadSource() },
                                    )
                                    Page.Player -> PlayerColorTheme(state.now?.cover) {
                                        PlaybackPage(
                                            state = state,
                                            model = model,
                                            wide = wide,
                                            lyricsExpanded = playerShowsLyrics,
                                            onOpenLyrics = { playerShowsLyrics = true },
                                            browse = { search(false) },
                                            onCollapse = ::goBack,
                                            onDetails = { openDetailFromPlayer("song/${Uri.encode(it)}") },
                                            onAlbum = { openDetailFromPlayer("album/${Uri.encode(it)}") },
                                            onArtist = { openDetailFromPlayer("artist/${Uri.encode(it)}") },
                                            onArtistCredits = ::openSongArtist,
                                            onComments = { openDetailFromPlayer("song-comments/${Uri.encode(it)}") },
                                            onLogin = { openDetailFromPlayer("login") },
                                        )
                                    }
                                    Page.Login -> LoginPage(current == Page.Login, ::goBack, ::finishLogin)
                                    Page.Detail -> when (route?.substringBefore('/')) {
                                        "comments" -> {
                                            val parts = route.split('/')
                                            if (parts.size == 3) parts[2].toLongOrNull()?.let { id ->
                                                CommentsPage(parts[1], id, ::goBack, dockPadding) { openDetail("profile/$it") }
                                            }
                                        }
                                        "song-comments" -> {
                                            val encoded = route.substringAfter('/', "")
                                            val songId = Uri.decode(encoded).takeIf(String::isNotBlank)
                                            if (songId != null) {
                                                SongCommentsPage(songId, ::goBack, dockPadding) { openDetail("profile/$it") }
                                            }
                                        }
                                        "artist" -> {
                                            val artistKey = Uri.decode(route.substringAfter('/', "")).takeIf(String::isNotBlank)
                                            if (artistKey != null) {
                                                ArtistPage(artistKey, state.ready, state.now, ::goBack,
                                                    onOpenAlbum = { openDetail("album/${Uri.encode(it)}") },
                                                    onSongComments = { openDetail("song-comments/${Uri.encode(it)}") },
                                                    onChoose = chooseSong)
                                            }
                                        }
                                        "song-artists" -> {
                                            val songId = Uri.decode(route.substringAfter('/', "")).takeIf(String::isNotBlank)
                                            if (songId != null) {
                                                SongArtistsPage(songId, state.now, ::goBack) { openDetail("artist/${Uri.encode(it)}") }
                                            }
                                        }
                                        "styles" -> StylesPage(::goBack, state.ready, chooseSong)
                                        "recognition" -> RecognitionPage(::goBack, state.ready, chooseSong)
                                        "playlist-manage" -> PlaylistManagementPage(
                                            state.account, route.substringAfter('/', "").toLongOrNull(), ::goBack, model::refreshUserPlaylists,
                                        )
                                        "daily-history" -> DailyHistoryPage(
                                            state.account, route.substringAfter('/', "").takeIf(String::isNotEmpty),
                                            state.ready, state.now?.id, ::goBack, { openDetail("daily-history/$it") }, chooseSong,
                                        )
                                        "cloud" -> CloudPage(state.account, state.ready, ::goBack,
                                            onLogin = { openDetail("login") }, onChoose = chooseSong)
                                        "equalizer" -> EqualizerPage(::goBack)
                                        "downloads" -> DownloadsPage(::goBack, state.ready, chooseSong)
                                        "listening" -> ListeningPage(state.account, ::goBack, dockPadding) { openDetail("login") }
                                        "login" -> LoginPage(current == Page.Detail && detail == "login", ::goBack, ::finishLogin)
                                        else -> OnlineDetailPage(
                                            route = route.orEmpty(), ready = state.ready, now = state.now,
                                            onBack = ::goBack, onOpen = ::openDetail, onChoose = chooseSong,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    }
    if (about) {
        val context = LocalContext.current
        val statement = remember(context) { context.assets.open("云听声明.txt").bufferedReader().use { it.readText() } }
        AlertDialog(
            onDismissRequest = { about = false },
            title = { Text("云听 1.0.0") },
            text = { Text(statement) },
            confirmButton = { TextButton(onClick = { about = false }) { Text("完成") } },
        )
    }
}

@Composable
private fun PermanentAdaptiveDrawer(
    selected: Destination,
    onNavigate: (Destination) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.width(240.dp).fillMaxHeight().padding(start = 12.dp, top = 12.dp, bottom = 12.dp),
        shape = RoundedCornerShape(32.dp),
        color = colors.surfaceContainerHigh,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.5f)),
    ) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "云听",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
            Destination.entries.forEach { destination ->
                NavigationDrawerItem(
                    selected = selected == destination,
                    onClick = { onNavigate(destination) },
                    icon = { Icon(destination.icon, contentDescription = null) },
                    label = { Text(destination.label, maxLines = 1) },
                    colors = NavigationDrawerItemDefaults.colors(unselectedContainerColor = Color.Transparent),
                )
            }
        }
    }
}

@Composable
private fun FloatingNavigationRail(selected: Destination, onNavigate: (Destination) -> Unit, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.width(92.dp).fillMaxHeight(), contentAlignment = Alignment.Center) {
        val railHeight = minOf((maxHeight - 16.dp).coerceAtLeast(0.dp), 360.dp)
        val showLabels = railHeight >= 304.dp
        Surface(Modifier.padding(horizontal = 8.dp).fillMaxWidth().height(railHeight),
            shape = RoundedCornerShape(36.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
            shadowElevation = 4.dp) {
            Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.SpaceEvenly) {
                Destination.entries.forEach { destination ->
                    NavigationRailItem(selected = selected == destination, onClick = { onNavigate(destination) },
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        icon = { Icon(destination.icon, destination.label) },
                        label = if (showLabels) ({ Text(destination.label, maxLines = 1) }) else null,
                        alwaysShowLabel = showLabels)
                }
            }
        }
    }
}

@Composable
private fun FloatingNavigationBar(selected: Destination, onNavigate: (Destination) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 2.dp, bottom = 8.dp),
        contentAlignment = Alignment.Center) {
        Surface(
            modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(),
            shape = CircleShape,
            color = colors.surfaceContainerHigh,
            border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.65f)),
            shadowElevation = 4.dp,
        ) {
            NavigationBar(containerColor = Color.Transparent, windowInsets = WindowInsets(0, 0, 0, 0)) {
                Destination.entries.forEach { destination ->
                    NavigationBarItem(selected = destination == selected, onClick = { onNavigate(destination) },
                        icon = { Icon(destination.icon, contentDescription = null) }, label = { Text(destination.label) })
                }
            }
        }
    }
}

@Composable
private fun LibraryPage(
    state: PlayerState,
    openPlaylist: (Playlist) -> Unit,
    closePlaylist: () -> Unit,
    onImport: () -> Unit,
    onChoose: (List<Song>, Int) -> Unit,
    onLogin: () -> Unit,
    onComments: (Playlist) -> Unit,
    onManage: (Playlist?) -> Unit,
    bottomContentPadding: Dp,
) {
    val adaptiveInfo = LocalWindowAdaptiveInfo.current
    val margin = adaptiveInfo.horizontalMargin
    val twoPane = adaptiveInfo.isExpandedWidthOrLarger
    val selected = state.playlist
    if (!twoPane && selected != null) {
        SongShelf(selected.title, "${selected.size} 首", state.playlistSongs,
            state.loadingPlaylist, state.playlistError, "歌单暂无曲目", state.now?.id, state.ready,
            action = {
                TextButton(onClick = closePlaylist) { Text("返回") }
                if (selected.isNetease) {
                    TextButton(onClick = { onComments(selected) }) { Text("评论") }
                    if (state.account != null) TextButton(onClick = { onManage(selected) }) { Text("管理") }
                }
            },
            onChoose = { onChoose(state.playlistSongs, it) }, bottomContentPadding = bottomContentPadding)
        return
    }
    val playlistCardHeight = with(LocalDensity.current) {
        (MaterialTheme.typography.titleMedium.lineHeight.toDp() * 2 + 116.dp).coerceAtLeast(176.dp)
    }
    val grid: @Composable (Modifier) -> Unit = { gridModifier ->
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = if (adaptiveInfo.isLargeWidthOrLarger) 180.dp else 156.dp),
            modifier = gridModifier,
            contentPadding = PaddingValues(start = margin, end = margin, top = 12.dp, bottom = 12.dp + bottomContentPadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalArrangement = Arrangement.spacedBy(if (adaptiveInfo.isMediumWidthOrLarger) 16.dp else 12.dp),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("我的歌单", Modifier.weight(1f), style = MaterialTheme.typography.headlineLarge)
                    if (state.sourceMode == MusicSourceMode.Netease && state.account != null) {
                        FilledTonalIconButton(onClick = { onManage(null) }) { Icon(Icons.Rounded.Edit, "歌单管理") }
                    }
                }
            }
            val needsPlatformLogin = state.sourceMode == MusicSourceMode.QQ &&
                state.platformAccount?.let { it.loggedIn && it.verified } != true
            if ((state.account == null && state.sourceMode == MusicSourceMode.Netease) || needsPlatformLogin) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    FilledTonalButton(onClick = onLogin) {
                        Text(if (state.sourceMode == MusicSourceMode.Netease) "登录后查看歌单" else "登录${state.sourceMode.label}查看歌单")
                    }
                }
            } else if (state.userPlaylists.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(state.userPlaylistsError ?: if (state.loadingUserPlaylists) "正在加载歌单" else "暂无歌单",
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                items(state.userPlaylists, key = { it.route }) { list ->
                    Card(
                        onClick = { openPlaylist(list) },
                        modifier = Modifier.fillMaxWidth().height(playlistCardHeight),
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(
                            containerColor = if (twoPane && selected?.route == list.route) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHighest
                            },
                        ),
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            Cover(list.cover, Modifier.matchParentSize(), 0, Icons.Rounded.QueueMusic)
                            Surface(
                                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                                color = MaterialTheme.colorScheme.surfaceContainer,
                            ) {
                                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                    Text(list.title, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.titleMedium)
                                    Text("${list.size} 首", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("本地音乐", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    FilledTonalButton(onClick = onImport) { Text("导入") }
                }
            }
            if (state.library.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text("导入音频文件即可开始播放", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            state.library.forEachIndexed { index, song ->
                item(span = { GridItemSpan(maxLineSpan) }) {
                    SongCard(song, song.id == state.now?.id, state.ready) { onChoose(state.library, index) }
                }
            }
            if (state.recent.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text("最近播放", Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleLarge)
                }
                state.recent.forEachIndexed { index, song ->
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        SongCard(song, song.id == state.now?.id, state.ready) { onChoose(state.recent, index) }
                    }
                }
            }
        }
    }
    if (twoPane) {
        // Canonical Material 3 list-detail layout on Expanded/Large/Extra-Large windows
        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(adaptiveInfo.paneSpacing),
        ) {
            grid(Modifier.weight(1f).fillMaxHeight())
            Box(Modifier.weight(1.1f).fillMaxHeight()) {
                if (selected != null) {
                    SongShelf(selected.title, "${selected.size} 首", state.playlistSongs,
                        state.loadingPlaylist, state.playlistError, "歌单暂无曲目", state.now?.id, state.ready,
                        action = {
                            TextButton(onClick = closePlaylist) { Text("关闭") }
                            if (selected.isNetease) {
                                TextButton(onClick = { onComments(selected) }) { Text("评论") }
                                if (state.account != null) TextButton(onClick = { onManage(selected) }) { Text("管理") }
                            }
                        },
                        onChoose = { onChoose(state.playlistSongs, it) }, bottomContentPadding = bottomContentPadding)
                } else {
                    Box(Modifier.fillMaxSize().padding(bottom = bottomContentPadding), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Rounded.QueueMusic, null, Modifier.size(48.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
                            Text("选择一个歌单查看曲目", color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
            }
        }
    } else {
        grid(Modifier.fillMaxSize())
    }
}

@Composable
private fun SongShelf(
    title: String, subtitle: String, songs: List<Song>, busy: Boolean, error: String?, empty: String,
    selected: String?, enabled: Boolean, action: @Composable () -> Unit, onChoose: (Int) -> Unit,
    bottomContentPadding: Dp,
) {
    Column(Modifier.fillMaxSize()) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            shape = RoundedCornerShape(30.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 6.dp),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold,
                    maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { action() }
            }
        }
        Songs(songs, selected, enabled, busy, error, empty, bottomContentPadding, onChoose)
    }
}

@Composable
internal fun Songs(
    songs: List<Song>, selected: String?, enabled: Boolean, busy: Boolean, error: String?, empty: String,
    bottomContentPadding: Dp = LocalFloatingDockPadding.current, onChoose: (Int) -> Unit,
) {
    if (busy) {
        Box(Modifier.fillMaxSize().padding(bottom = bottomContentPadding), contentAlignment = Alignment.Center) { LoadingIndicator() }
    } else if (songs.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(bottom = bottomContentPadding).padding(22.dp), contentAlignment = Alignment.Center) {
            Text(error ?: empty, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } else {
        val itemKeys = remember(songs) { songs.itemKeys() }
        LazyColumn(contentPadding = PaddingValues(start = 22.dp, end = 22.dp, top = 10.dp, bottom = 10.dp + bottomContentPadding),
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            itemsIndexed(songs, key = { index, _ -> itemKeys[index] }, contentType = { _, _ -> "song" }) { index, song ->
                SongCard(song, song.id == selected, enabled) { onChoose(index) }
            }
        }
    }
}

@Composable
internal fun SongCard(
    song: Song, active: Boolean, enabled: Boolean, onComments: (() -> Unit)? = null, click: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val background by animateColorAsState(
        if (active) colors.secondaryContainer else colors.surfaceContainerLow,
        label = "track selection",
    )
    val foreground = if (active) colors.onSecondaryContainer else colors.onSurface
    Surface(color = background, contentColor = foreground, shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).clickable(enabled = enabled, onClick = click)) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Cover(song, Modifier.size(48.dp), 12)
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                Text(song.artist, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (active) foreground else colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            if (active || onComments == null) {
                Icon(if (active) Icons.Rounded.GraphicEq else Icons.Rounded.PlayArrow, null,
                    tint = if (active) foreground else colors.primary, modifier = Modifier.padding(horizontal = 8.dp))
            }
            if (onComments != null) {
                IconButton(onClick = onComments) {
                    Icon(Icons.AutoMirrored.Rounded.Comment, "查看《${song.title}》评论", tint = colors.primary)
                }
            }
        }
    }
}

@Composable
internal fun Cover(song: Song, modifier: Modifier, radius: Int = 32) =
    Cover(song.cover, modifier, radius)

@Composable
internal fun Cover(
    url: String,
    modifier: Modifier,
    radius: Int = 32,
    emptyIcon: ImageVector = Icons.Rounded.GraphicEq,
    placeholderColor: Color = MaterialTheme.colorScheme.secondaryContainer,
    placeholderIconColor: Color = MaterialTheme.colorScheme.onSecondaryContainer,
    placeholderIconFraction: Float = 0.35f,
) {
    Surface(modifier = modifier, shape = RoundedCornerShape(radius.dp), color = placeholderColor) {
        BoxWithConstraints(contentAlignment = Alignment.Center) {
            val imageEdge = maxOf(
                if (constraints.hasBoundedWidth) constraints.maxWidth else 0,
                if (constraints.hasBoundedHeight) constraints.maxHeight else 0,
            ).coerceIn(1, 1024)
            val bitmap = key(url, imageEdge) {
                produceState(CoverCache.cached(url, imageEdge)) {
                    if (url.isNotBlank()) value = CoverCache.load(url, imageEdge)
                }
            }.value
            val image = remember(bitmap) { bitmap?.asImageBitmap() }
            Crossfade(image, modifier = Modifier.fillMaxSize(), animationSpec = tween(200), label = "cover image") { visibleImage ->
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (visibleImage == null) {
                        Icon(emptyIcon, null, Modifier.fillMaxSize(placeholderIconFraction), tint = placeholderIconColor)
                    } else {
                        Image(visibleImage, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    }
                }
            }
        }
    }
}

@Composable
private fun NowPlayingBar(state: PlayerState, onOpen: () -> Unit, onToggle: () -> Unit) {
    val song = state.now ?: return
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
        Surface(
            modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth(),
            shape = CircleShape,
            color = colors.secondaryContainer,
            contentColor = colors.onSecondaryContainer,
            border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.65f)),
            shadowElevation = 4.dp,
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 64.dp)
                    .clickable(onClickLabel = "打开正在播放", onClick = onOpen)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Cover(song, Modifier.size(44.dp), radius = 22)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text(song.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (song.artist.isNotBlank()) {
                        Text(song.artist, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                FilledIconButton(onClick = onToggle, modifier = Modifier.size(48.dp)) { PlaybackIcon(state) }
            }
        }
    }
}

@Composable
private fun PlaybackIcon(state: PlayerState) {
    if (state.buffering) LoadingIndicator(Modifier.size(24.dp).semantics { contentDescription = "播放或暂停，正在缓冲" })
    else Icon(if (state.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (state.playing) "暂停" else "播放")
}
