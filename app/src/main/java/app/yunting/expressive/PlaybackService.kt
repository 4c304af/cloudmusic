package app.yunting.expressive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

internal const val SLEEP_TIMER_DEADLINE_KEY = "sleepTimerDeadline"
internal const val PLAYBACK_QUALITY_KEY = "playbackQuality"

internal fun SharedPreferences.sleepTimerRemaining(): Long =
    (getLong(SLEEP_TIMER_DEADLINE_KEY, 0) - System.currentTimeMillis()).coerceAtLeast(0)

@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private lateinit var store: PlaybackStore
    private lateinit var downloads: DownloadStore
    private lateinit var settings: SharedPreferences
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var lyricBridge: LyricBridge
    private val settingChanged = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "lyricBridge" || key == "lyricBridgeTranslation" || key == "lyricDelay") {
            if (key == "lyricBridge") lyricBridge.setEnabled(settings.getBoolean("lyricBridge", false))
            session?.player?.let { updateWidget(it) }
        }
        if (key == SLEEP_TIMER_DEADLINE_KEY) scheduleSleepTimer()
        if (key == PLAYBACK_QUALITY_KEY) reloadStreamQuality()
    }
    private var widgetLyrics = emptyList<LyricLine>()
    private var lyricMediaId: String? = null
    private var widgetLyricJob: Job? = null
    private var qualityReloadJob: Job? = null
    private var artworkJob: Job? = null
    private var artworkKey: Pair<String, String?>? = null
    private var widgetCover: Bitmap? = null
    private var notificationCover: Bitmap? = null
    private val fallbackArtwork by lazy { createBrandArtwork() }
    private var wasPlaying = false
    private var lastNavigationAt = -NAVIGATION_COOLDOWN_MS
    private val handler = Handler(Looper.getMainLooper())
    private val sleepTimer = Runnable {
        if (settings.sleepTimerRemaining() > 0L) {
            scheduleSleepTimer()
        } else if (settings.contains(SLEEP_TIMER_DEADLINE_KEY)) {
            session?.player?.pause()
            settings.edit().remove(SLEEP_TIMER_DEADLINE_KEY).apply()
        }
    }
    private val updateWidget = object : Runnable {
        override fun run() {
            val player = session?.player ?: return
            updateWidget(player)
        }
    }
    private val saveProgress = object : Runnable {
        override fun run() {
            val player = session?.player ?: return
            if (!player.isPlaying) return
            store.save(player)
            handler.postDelayed(this, 5_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        SourceCatalog.initialize(this)
        EqualizerStore.initialize(this)
        ensureMediaNotificationChannel()
        setMediaNotificationProvider(createBrandedNotificationProvider())
        settings = getSharedPreferences("library", MODE_PRIVATE)
        settings.registerOnSharedPreferenceChangeListener(settingChanged)
        lyricBridge = LyricBridge(this, scope)
        lyricBridge.setEnabled(settings.getBoolean("lyricBridge", false))
        downloads = DownloadStore(this)
        val source = ResolvingDataSource.Factory(DefaultDataSource.Factory(this)) { spec ->
            if (spec.uri.scheme != "yunting") return@Factory spec
            val id = checkNotNull(spec.uri.lastPathSegment)
            val quality = PlaybackQuality.fromLevel(settings.getString(PLAYBACK_QUALITY_KEY, null))
            val offline = downloads.offlineUri(id)
            if (offline != null) spec.withUri(offline) else {
                val uri = SourceCatalog.playbackUri(id, quality = quality)
                spec.withUri(uri).withRequestHeaders(spec.httpRequestHeaders + SourceCatalog.headers(id))
            }
        }
        val eqProcessor = EqualizerAudioProcessor()
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf(eqProcessor))
                .build()
        }
        val player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(source))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .build().apply { repeatMode = Player.REPEAT_MODE_ALL }
        store = PlaybackStore(this)
        store.restore(player)
        scope.launch {
            PlaybackOutput.preferred.collect { player.setPreferredAudioDevice(it) }
        }
        val artworkPlayer = ArtworkPlayer(player)
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(
                        Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION,
                        Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_PLAY_WHEN_READY_CHANGED,
                        Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_REPEAT_MODE_CHANGED,
                        Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                    )) {
                    store.save(player, events.contains(Player.EVENT_TIMELINE_CHANGED))
                }
                if (player.isPlaying && events.containsAny(
                        Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_MEDIA_METADATA_CHANGED,
                    )) {
                    player.currentMediaItem?.let(store::record)
                }
                if (events.contains(Player.EVENT_IS_PLAYING_CHANGED)) {
                    handler.removeCallbacks(saveProgress)
                    if (player.isPlaying) handler.postDelayed(saveProgress, 5_000)
                    handler.removeCallbacks(updateWidget)
                }
                val itemOrMetadataChanged = events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_MEDIA_METADATA_CHANGED,
                )
                val resumedPlayback = (player.isPlaying && !wasPlaying) ||
                    (events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) && player.playWhenReady)
                wasPlaying = player.isPlaying
                if (itemOrMetadataChanged) {
                    loadArtwork(player, artworkPlayer)
                } else if (resumedPlayback) {
                    val key = currentArtworkKey(player)
                    if (key != null && !artworkPlayer.hasArtworkFor(key)) {
                        loadArtwork(player, artworkPlayer, force = true)
                    } else {
                        artworkPlayer.republish()
                    }
                    refreshMediaNotification(startInForeground = player.playWhenReady)
                }
                updateWidget(player)
            }
        })
        val launch = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaSession.Builder(this, artworkPlayer)
            .setId(SESSION_ID)
            .setSessionActivity(launch)
            .setCallback(object : MediaSession.Callback {
                override fun onPlayerCommandRequest(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    playerCommand: Int,
                ): Int {
                    if (playerCommand !in NAVIGATION_COMMANDS || mayNavigate()) return SessionResult.RESULT_SUCCESS
                    return SessionResult.RESULT_ERROR_BAD_VALUE
                }

                override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
                    if (controller.packageName == packageName) updateWidget(player, forceWidgets = true)
                }

                override fun onAddMediaItems(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    mediaItems: List<MediaItem>,
                ): ListenableFuture<List<MediaItem>> {
                    if (controller.packageName != packageName) return Futures.immediateFuture(emptyList())
                    return Futures.immediateFuture(mediaItems.mapNotNull { item ->
                        val id = item.mediaId
                        val uri = when {
                            SourceCatalog.onlineId(id) -> Uri.Builder().scheme("yunting").authority("song").appendPath(id).build()
                            id.startsWith("content://") -> Uri.parse(id)
                            else -> return@mapNotNull null
                        }
                        item.buildUpon().setUri(uri).build()
                    })
                }
            }).build()
        loadArtwork(player, artworkPlayer)
        scheduleSleepTimer()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    private fun reloadStreamQuality() {
        qualityReloadJob?.cancel()
        val player = session?.player ?: return
        val song = player.currentMediaItem ?: return
        if (!SourceCatalog.onlineId(song.mediaId)) return
        qualityReloadJob = scope.launch {
            val hasOfflineFile = withContext(Dispatchers.IO) { downloads.offlineUri(song.mediaId) != null }
            if (hasOfflineFile || player.currentMediaItem != song) return@launch
            if (player.playbackState !in setOf(Player.STATE_READY, Player.STATE_BUFFERING)) return@launch

            val itemIndex = player.currentMediaItemIndex
            val position = player.currentPosition
            val shouldPlay = player.playWhenReady
            player.stop()
            player.seekTo(itemIndex, position)
            player.playWhenReady = shouldPlay
            player.prepare()
        }
    }

    private fun scheduleSleepTimer() {
        handler.removeCallbacks(sleepTimer)
        if (settings.contains(SLEEP_TIMER_DEADLINE_KEY)) {
            handler.postDelayed(sleepTimer, settings.sleepTimerRemaining())
        }
    }

    private fun mayNavigate(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastNavigationAt < NAVIGATION_COOLDOWN_MS) return false
        lastNavigationAt = now
        return true
    }

    private fun updateWidget(player: Player, forceWidgets: Boolean = false) {
        handler.removeCallbacks(updateWidget)
        val desktop = hasWidgets(this)
        val bridge = settings.getBoolean("lyricBridge", false)
        val bridgeTranslation = settings.getBoolean("lyricBridgeTranslation", true)
        if (!desktop && !bridge) {
            clearWidgetRenderCache()
            widgetLyricJob?.cancel()
            lyricMediaId = null
            widgetLyrics = emptyList()
            lyricBridge.publish(null, emptyList(), 0, 0, 0, false, bridgeTranslation)
            return
        }
        val id = player.currentMediaItem?.mediaId
        if (lyricMediaId != id) {
            lyricMediaId = id
            widgetLyrics = emptyList()
            widgetLyricJob?.cancel()
            if (id != null && SourceCatalog.onlineId(id)) {
                widgetLyricJob = scope.launch {
                    val lines = withContext(Dispatchers.IO) { runCatching { SourceCatalog.lyrics(id) }.getOrDefault(emptyList()) }
                    if (lyricMediaId == id) {
                        widgetLyrics = lines
                        updateWidget(player)
                    }
                }
            }
        }
        val delayMs = settings.getInt("lyricDelay", 0)
        if (desktop) renderWidget(this, player, widgetLyrics, delayMs, widgetCover, store.recent().take(3), forceWidgets)
        else clearWidgetRenderCache()
        lyricBridge.publish(
            if (bridge) player.currentMediaItem?.toSong() else null,
            widgetLyrics,
            delayMs,
            player.duration,
            player.currentPosition,
            player.isPlaying,
            bridgeTranslation,
        )
        if (player.isPlaying) {
            val nextLyricDelay = widgetLyrics
                .firstOrNull { it.timeMs + delayMs > player.currentPosition }
                ?.let { (it.timeMs + delayMs - player.currentPosition).coerceAtLeast(180L) }
            val delay = when {
                bridge -> nextLyricDelay?.coerceAtMost(1_000L) ?: 1_000L
                nextLyricDelay != null -> nextLyricDelay
                else -> 5_000L
            }
            handler.postDelayed(updateWidget, delay)
        }
    }

    private fun ensureMediaNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        // Remove stale notification left under Media3's legacy default id (1001) to avoid OEM card collisions.
        manager.cancel(LEGACY_DEFAULT_NOTIFICATION_ID)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.media_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    private fun createBrandedNotificationProvider(): MediaNotification.Provider {
        val delegate = DefaultMediaNotificationProvider.Builder(this)
            .setNotificationId(NOTIFICATION_ID)
            .setChannelId(CHANNEL_ID)
            .setChannelName(R.string.media_channel_name)
            .build()
            .apply { setSmallIcon(R.drawable.ic_media_notification) }
        val smallIcon = Icon.createWithResource(this, R.drawable.ic_media_notification)
        fun brand(source: MediaNotification): MediaNotification {
            val cover = notificationCover ?: fallbackArtwork.notification
            val notification = runCatching {
                Notification.Builder.recoverBuilder(this, source.notification)
                    .setChannelId(CHANNEL_ID)
                    .setSmallIcon(smallIcon)
                    .setLargeIcon(cover)
                    .setColor(NOTIFICATION_ACCENT_COLOR)
                    .setColorized(false)
                    .setOnlyAlertOnce(true)
                    .setGroup(NOTIFICATION_GROUP)
                    .setCategory(Notification.CATEGORY_TRANSPORT)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .build()
            }.getOrDefault(source.notification)
            return MediaNotification(NOTIFICATION_ID, notification)
        }
        return object : MediaNotification.Provider {
            override fun createNotification(
                mediaSession: MediaSession,
                mediaButtonPreferences: ImmutableList<CommandButton>,
                actionFactory: MediaNotification.ActionFactory,
                onNotificationChangedCallback: MediaNotification.Provider.Callback,
            ): MediaNotification {
                val wrapped = MediaNotification.Provider.Callback { updated ->
                    onNotificationChangedCallback.onNotificationChanged(brand(updated))
                }
                return brand(delegate.createNotification(mediaSession, mediaButtonPreferences, actionFactory, wrapped))
            }

            override fun handleCustomCommand(session: MediaSession, action: String, extras: Bundle): Boolean =
                delegate.handleCustomCommand(session, action, extras)

            override fun getNotificationChannelInfo(): MediaNotification.Provider.NotificationChannelInfo =
                MediaNotification.Provider.NotificationChannelInfo(CHANNEL_ID, getString(R.string.media_channel_name))
        }
    }

    private fun refreshMediaNotification(startInForeground: Boolean) {
        val activeSession = session ?: return
        if (!isSessionAdded(activeSession)) return
        onUpdateNotification(activeSession, startInForeground)
        triggerNotificationUpdate()
    }

    private fun currentArtworkKey(player: Player): Pair<String, String?>? =
        player.currentMediaItem?.let { it.mediaId to player.mediaMetadata.artworkUri?.toString() }

    private fun loadArtwork(player: Player, published: ArtworkPlayer, force: Boolean = false) {
        val key = currentArtworkKey(player)
        if (!force && artworkKey == key) return
        artworkKey = key
        widgetCover = null
        notificationCover = null
        artworkJob?.cancel()
        val url = key?.second
        if (url == null) {
            published.publish(key, fallbackArtwork.session)
            refreshMediaNotification(startInForeground = player.playWhenReady)
            return
        }
        // Keep session metadata free of stale art from another app while loading the current track cover.
        published.publish(key, fallbackArtwork.session)
        artworkJob = scope.launch {
            val artwork = withContext(Dispatchers.IO) { CoverCache.load(url)?.let(::prepareArtwork) } ?: return@launch
            if (artworkKey != key) return@launch
            widgetCover = artwork.widget
            notificationCover = artwork.notification
            published.publish(key, artwork.session ?: fallbackArtwork.session)
            refreshMediaNotification(startInForeground = player.playWhenReady)
            updateWidget(player)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(saveProgress)
        handler.removeCallbacks(updateWidget)
        handler.removeCallbacks(sleepTimer)
        settings.unregisterOnSharedPreferenceChangeListener(settingChanged)
        session?.player?.let { store.save(it) }
        clearWidgetRenderCache()
        lyricBridge.release()
        scope.cancel()
        session?.let { it.player.release(); it.release() }
        session = null
        super.onDestroy()
    }

    private companion object {
        const val SESSION_ID = "yunting_media_session"
        const val CHANNEL_ID = "yunting_playback_media"
        const val NOTIFICATION_GROUP = "yunting_media_group"
        const val NOTIFICATION_ID = 20841
        const val LEGACY_DEFAULT_NOTIFICATION_ID = 1001
        const val NOTIFICATION_ACCENT_COLOR = 0xFF252139.toInt()
        const val NAVIGATION_COOLDOWN_MS = 280L
        val NAVIGATION_COMMANDS = setOf(
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        )
    }
}
