package app.yunting.expressive

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken

abstract class YuntingWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        withPlayer(context, pending) { refreshWidgetSnapshot(context, it) }
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        val pending = goAsync()
        withPlayer(context, pending) { refreshWidgetSnapshot(context, it) }
    }
}

class NowPlayingWidget : YuntingWidget()
class CurrentLyricsWidget : YuntingWidget()
class RecentPlaybackWidget : YuntingWidget()

class WidgetControls : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in CONTROL_ACTIONS) return
        val pending = goAsync()
        withPlayer(context, pending) { player -> applyWidgetControlAction(player, action) }
    }
}

private val CONTROL_ACTIONS = setOf("previous", "toggle", "next", "mode")

internal fun applyWidgetControlAction(player: Player, action: String) {
    when (action) {
        "previous" -> player.seekToPreviousMediaItem()
        "toggle" -> when {
            player.mediaItemCount == 0 -> Unit
            player.playbackState == Player.STATE_IDLE -> {
                player.prepare()
                player.play()
            }
            player.playbackState == Player.STATE_ENDED -> {
                player.seekToDefaultPosition()
                player.play()
            }
            player.playWhenReady -> player.pause()
            else -> player.play()
        }
        "next" -> player.seekToNextMediaItem()
        "mode" -> when {
            player.shuffleModeEnabled -> {
                player.shuffleModeEnabled = false
                player.repeatMode = Player.REPEAT_MODE_ONE
            }
            player.repeatMode == Player.REPEAT_MODE_ONE -> {
                player.shuffleModeEnabled = false
                player.repeatMode = Player.REPEAT_MODE_ALL
            }
            else -> {
                player.repeatMode = Player.REPEAT_MODE_ALL
                player.shuffleModeEnabled = true
            }
        }
    }
}

private fun withPlayer(context: Context, pending: BroadcastReceiver.PendingResult, action: (Player) -> Unit) {
    // onReceive supplies ReceiverRestrictedContext: it cannot bind a MediaSession service.
    val appContext = context.applicationContext
    val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
    val future = try {
        MediaController.Builder(appContext, token).buildAsync()
    } catch (error: Exception) {
        Log.w("YuntingWidget", "Could not create playback connection", error)
        pending.finish()
        return
    }
    val handler = Handler(Looper.getMainLooper())
    var finished = false
    fun finish() {
        if (finished) return
        finished = true
        MediaController.releaseFuture(future)
        pending.finish()
    }
    val timeout = Runnable { finish() }
    handler.postDelayed(timeout, 6_000)
    future.addListener({
        if (!finished) {
            try {
                action(future.get())
            } catch (e: Exception) {
                Log.w("YuntingWidget", "Could not connect to playback", e)
            } finally {
                handler.removeCallbacks(timeout)
                finish()
            }
        }
    }, ContextCompat.getMainExecutor(appContext))
}

private val widgetLayouts = mapOf(
    NowPlayingWidget::class.java to R.layout.now_playing_widget,
    CurrentLyricsWidget::class.java to R.layout.current_lyrics_widget,
    RecentPlaybackWidget::class.java to R.layout.recent_playback_widget,
)

internal fun hasWidgets(context: Context): Boolean = widgetLayouts.keys.any {
    AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, it)).isNotEmpty()
}

internal data class PlaybackWidgetContent(
    val title: String,
    val artist: String,
    val cover: Bitmap?,
    val lyric: String,
    val translation: String,
    val playing: Boolean,
    val mode: String,
    val progress: Int,
    val mediaId: String = "",
    val hasItems: Boolean = true,
    val prevLyric: String = "",
    val nextLyric: String = "",
    val showContextLyrics: Boolean = false,
)

private data class LyricsWidgetContent(
    val title: String,
    val prevLyric: String,
    val lyric: String,
    val translation: String,
    val nextLyric: String,
    val mediaId: String,
)

private data class RecentWidgetContent(val labels: List<String>)
private data class RenderedWidget(val layouts: Map<Int, Int>, val content: Any)

private val renderedWidgets = mutableMapOf<Class<out YuntingWidget>, RenderedWidget>()
private var playbackFlipSlot = 0
private var lyricsFlipSlot = 0

internal fun clearWidgetRenderCache() {
    renderedWidgets.clear()
    playbackFlipSlot = 0
    lyricsFlipSlot = 0
}

private fun refreshWidgetSnapshot(context: Context, player: Player) {
    val old = renderedWidgets[NowPlayingWidget::class.java]?.content as? PlaybackWidgetContent
    val sameSong = old?.mediaId == player.currentMediaItem?.mediaId
    val oldLyrics = renderedWidgets[CurrentLyricsWidget::class.java]?.content as? LyricsWidgetContent
    val lyric = if (sameSong) old?.lyric else oldLyrics?.takeIf { it.mediaId == player.currentMediaItem?.mediaId }?.lyric
    val translation = if (sameSong) old?.translation else oldLyrics?.takeIf { it.mediaId == player.currentMediaItem?.mediaId }?.translation
    val prevLyric = if (sameSong) old?.prevLyric else oldLyrics?.takeIf { it.mediaId == player.currentMediaItem?.mediaId }?.prevLyric
    val nextLyric = if (sameSong) old?.nextLyric else oldLyrics?.takeIf { it.mediaId == player.currentMediaItem?.mediaId }?.nextLyric
    val delay = context.getSharedPreferences("library", 0).getInt("lyricDelay", 0)
    val lyrics = buildList {
        if (!prevLyric.isNullOrBlank()) add(LyricLine(0L, prevLyric))
        if (!lyric.isNullOrBlank()) add(LyricLine(player.currentPosition - delay, lyric, translation.orEmpty()))
        if (!nextLyric.isNullOrBlank()) add(LyricLine(player.currentPosition - delay + 60_000L, nextLyric))
    }
    renderWidget(
        context,
        player,
        lyrics,
        delay,
        if (sameSong) old?.cover else null,
        PlaybackStore(context).recent(),
        force = true,
    )
}

private fun widgetLayout(manager: AppWidgetManager, id: Int, provider: Class<out YuntingWidget>, fallback: Int): Int {
    if (provider != NowPlayingWidget::class.java) return fallback
    val height = manager.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 112)
    return if (height < 136) R.layout.now_playing_widget_compact else fallback
}

private fun playbackModeLabel(player: Player): String = when {
    player.shuffleModeEnabled -> "随机"
    player.repeatMode == Player.REPEAT_MODE_ONE -> "单曲"
    else -> "循环"
}

private fun playbackModeIcon(mode: String): Int = when (mode) {
    "随机" -> R.drawable.ic_widget_shuffle
    "单曲" -> R.drawable.ic_widget_repeat_one
    else -> R.drawable.ic_widget_repeat
}

private fun formatRecentLabel(song: Song?, index: Int): String {
    if (song == null) return if (index == 0) "暂无记录" else ""
    return if (song.artist.isBlank()) song.title else "${song.title} · ${song.artist}"
}

private fun buildLaunchIntent(context: Context, requestCode: Int, action: String): PendingIntent =
    PendingIntent.getActivity(
        context,
        requestCode,
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

private data class LyricWindow(
    val prev: String,
    val current: String,
    val translation: String,
    val next: String,
)

private fun resolveLyricWindow(lyrics: List<LyricLine>, positionMs: Long, delayMs: Int): LyricWindow {
    if (lyrics.isEmpty()) return LyricWindow("", "", "", "")
    val index = lyrics.indexOfLast { it.timeMs + delayMs <= positionMs }
    return if (index < 0) {
        LyricWindow(prev = "", current = "", translation = "", next = lyrics.first().text)
    } else {
        LyricWindow(
            prev = if (index > 0) lyrics[index - 1].text else "",
            current = lyrics[index].text,
            translation = lyrics[index].translation,
            next = lyrics.getOrNull(index + 1)?.text.orEmpty(),
        )
    }
}

private fun needsFullPlaybackUpdate(prev: PlaybackWidgetContent?, cur: PlaybackWidgetContent): Boolean =
    prev == null ||
        prev.mediaId != cur.mediaId ||
        prev.title != cur.title ||
        prev.artist != cur.artist ||
        prev.cover !== cur.cover ||
        prev.playing != cur.playing ||
        prev.mode != cur.mode ||
        prev.hasItems != cur.hasItems ||
        prev.showContextLyrics != cur.showContextLyrics

internal fun renderWidget(
    context: Context,
    player: Player,
    lyrics: List<LyricLine>,
    lyricDelay: Int,
    cover: Bitmap? = null,
    recent: List<Song> = emptyList(),
    force: Boolean = false,
) {
    val manager = AppWidgetManager.getInstance(context)
    val window = resolveLyricWindow(lyrics, player.currentPosition, lyricDelay)
    val title = player.mediaMetadata.title?.toString() ?: "云听"
    val isPlaying = player.playWhenReady &&
        player.playbackState != Player.STATE_IDLE &&
        player.playbackState != Player.STATE_ENDED
    val progress = if (player.duration <= 0) 0
    else (player.currentPosition.toDouble() / player.duration * 1000).toInt().coerceIn(0, 1000)

    for ((provider, defaultLayout) in widgetLayouts) {
        val ids = manager.getAppWidgetIds(ComponentName(context, provider))
        if (ids.isEmpty()) {
            renderedWidgets.remove(provider)
            continue
        }
        val previous = renderedWidgets[provider]
        val layouts = ids.associateWith { widgetLayout(manager, it, provider, defaultLayout) }
        val forceFull = force || previous?.layouts != layouts

        if (provider == NowPlayingWidget::class.java) {
            val grouped = layouts.entries.groupBy({ it.value }, { it.key })
            var latestContent: PlaybackWidgetContent? = null
            for ((selectedLayout, group) in grouped) {
                val options = manager.getAppWidgetOptions(group.first())
                val minHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 112)
                val compact = selectedLayout == R.layout.now_playing_widget_compact
                val content = PlaybackWidgetContent(
                    title = title,
                    artist = player.mediaMetadata.artist?.toString().orEmpty(),
                    cover = cover,
                    lyric = window.current,
                    translation = window.translation,
                    playing = isPlaying,
                    mode = playbackModeLabel(player),
                    progress = progress,
                    mediaId = player.currentMediaItem?.mediaId.orEmpty(),
                    hasItems = player.mediaItemCount > 0,
                    prevLyric = window.prev,
                    nextLyric = window.next,
                    showContextLyrics = !compact && minHeight >= 156,
                )
                latestContent = content
                val prevContent = if (forceFull) null else previous?.content as? PlaybackWidgetContent
                if (prevContent == content) continue
                val sendFull = needsFullPlaybackUpdate(prevContent, content)
                val lyricChanged = prevContent != null && (
                    prevContent.lyric != content.lyric ||
                        prevContent.translation != content.translation ||
                        prevContent.prevLyric != content.prevLyric ||
                        prevContent.nextLyric != content.nextLyric
                    )
                // Avoid 1s progress-only IPC updates: ColorOS Launcher re-inflates the whole widget
                // on every partiallyUpdateAppWidget and replays ViewFlipper animations (flickering lyrics).
                // Update progress together with lyric changes, play/pause, seeks (>= 2%), or 5% steps when lyric-less.
                val hasLyrics = lyrics.isNotEmpty()
                val progressJump = prevContent != null && kotlin.math.abs(content.progress - prevContent.progress) >= if (hasLyrics) 40 else 50
                if (!sendFull && !lyricChanged && !progressJump) continue
                // On ColorOS Launcher, ANY partiallyUpdateAppWidget triggers inflateAsync and replays
                // whatever setDisplayedChild sits in the merged RemoteViews. Use partial ONLY on lyric
                // flips (so the scroll animation plays once); use a quiet full update (animateFirstView=false)
                // for progress-only jumps so lyrics never replay or flicker mid-line.
                val usePartial = !sendFull && lyricChanged
                val views = playbackWidgetViews(context, content, if (usePartial) prevContent else null, compact)
                if (usePartial) manager.partiallyUpdateAppWidget(group.toIntArray(), views)
                else manager.updateAppWidget(group.toIntArray(), views)
                renderedWidgets[provider] = RenderedWidget(layouts, content)
            }
            if (forceFull && latestContent != null) renderedWidgets[provider] = RenderedWidget(layouts, latestContent)
            continue
        }

        val content: Any = when (provider) {
            CurrentLyricsWidget::class.java -> LyricsWidgetContent(
                title = title,
                prevLyric = window.prev,
                lyric = window.current.ifBlank { "暂无歌词" },
                translation = window.translation,
                nextLyric = window.next,
                mediaId = player.currentMediaItem?.mediaId.orEmpty(),
            )
            else -> RecentWidgetContent(List(3) { index -> formatRecentLabel(recent.getOrNull(index), index) })
        }
        if (!forceFull && previous?.content == content) continue

        for ((selectedLayout, group) in layouts.entries.groupBy({ it.value }, { it.key })) {
            when (content) {
                is LyricsWidgetContent -> {
                    val prevLyrics = if (forceFull) null else previous?.content as? LyricsWidgetContent
                    val sendFull = prevLyrics == null || prevLyrics.mediaId != content.mediaId || prevLyrics.title != content.title
                    val views = lyricsWidgetViews(context, selectedLayout, content, if (sendFull) null else prevLyrics)
                    if (sendFull) manager.updateAppWidget(group.toIntArray(), views)
                    else manager.partiallyUpdateAppWidget(group.toIntArray(), views)
                }
                is RecentWidgetContent -> manager.updateAppWidget(
                    group.toIntArray(),
                    recentWidgetViews(context, selectedLayout, content),
                )
            }
        }
        renderedWidgets[provider] = RenderedWidget(layouts, content)
    }
}

private fun RemoteViews.bindLyricSlot(
    slot: Int,
    prev: String,
    current: String,
    translation: String,
    next: String,
    showContext: Boolean,
) {
    val prevId = if (slot == 0) R.id.widget_lyric_prev else R.id.widget_lyric_prev_alt
    val curId = if (slot == 0) R.id.widget_lyric else R.id.widget_lyric_alt
    val transId = if (slot == 0) R.id.widget_translation else R.id.widget_translation_alt
    val nextId = if (slot == 0) R.id.widget_lyric_next else R.id.widget_lyric_next_alt

    setTextViewText(prevId, prev)
    setViewVisibility(prevId, if (showContext && prev.isNotBlank()) View.VISIBLE else View.GONE)
    setTextViewText(curId, current)
    setTextViewText(transId, translation)
    setViewVisibility(transId, if (translation.isBlank()) View.GONE else View.VISIBLE)
    setTextViewText(nextId, next)
    setViewVisibility(nextId, if (showContext && next.isNotBlank()) View.VISIBLE else View.GONE)
}

private fun lyricsWidgetViews(
    context: Context,
    layout: Int,
    content: LyricsWidgetContent,
    previous: LyricsWidgetContent?,
): RemoteViews = RemoteViews(context.packageName, layout).apply {
    if (previous == null) {
        setOnClickPendingIntent(R.id.widget_card, buildLaunchIntent(context, layout, "app.yunting.PLAYER"))
        setTextViewText(R.id.widget_title, content.title)
        lyricsFlipSlot = 0
        bindLyricSlot(0, content.prevLyric, content.lyric, content.translation, content.nextLyric, showContext = true)
        setDisplayedChild(R.id.widget_lyric_flipper, 0)
    } else if (previous.lyric != content.lyric || previous.translation != content.translation ||
        previous.prevLyric != content.prevLyric || previous.nextLyric != content.nextLyric
    ) {
        val nextSlot = 1 - lyricsFlipSlot
        lyricsFlipSlot = nextSlot
        bindLyricSlot(nextSlot, content.prevLyric, content.lyric, content.translation, content.nextLyric, showContext = true)
        setDisplayedChild(R.id.widget_lyric_flipper, nextSlot)
    }
}

private fun recentWidgetViews(
    context: Context,
    layout: Int,
    content: RecentWidgetContent,
): RemoteViews = RemoteViews(context.packageName, layout).apply {
    setOnClickPendingIntent(R.id.widget_card, buildLaunchIntent(context, layout, "app.yunting.RECENT"))
    val rows = listOf(R.id.widget_recent_first, R.id.widget_recent_second, R.id.widget_recent_third)
    for ((index, id) in rows.withIndex()) {
        setTextViewText(id, content.labels[index])
    }
}

/** The same RemoteViews factory is used for full updates, partial updates and host-size verification. */
internal fun playbackWidgetViews(
    context: Context,
    content: PlaybackWidgetContent,
    previous: PlaybackWidgetContent? = null,
    compact: Boolean = false,
): RemoteViews = RemoteViews(
    context.packageName,
    if (compact) R.layout.now_playing_widget_compact else R.layout.now_playing_widget,
).apply {
    val open = buildLaunchIntent(context, R.layout.now_playing_widget, "app.yunting.PLAYER")
    setOnClickPendingIntent(R.id.widget_card, open)
    bindPlayback(context, content, previous, compact)
    if (!content.hasItems) setOnClickPendingIntent(R.id.widget_toggle, open)
    setBoolean(R.id.widget_previous, "setEnabled", content.hasItems)
    setBoolean(R.id.widget_next, "setEnabled", content.hasItems)
}

internal fun widgetControlPendingIntent(context: Context, action: String): PendingIntent {
    require(action in CONTROL_ACTIONS)
    return PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, WidgetControls::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

private fun RemoteViews.bindPlayback(
    context: Context,
    content: PlaybackWidgetContent,
    previous: PlaybackWidgetContent?,
    compact: Boolean,
) {
    if (previous?.title != content.title) setTextViewText(R.id.widget_title, content.title)
    if (previous?.artist != content.artist) setTextViewText(R.id.widget_artist, content.artist)
    if (previous == null || previous.cover !== content.cover) {
        if (content.cover == null) setImageViewResource(R.id.widget_cover, R.drawable.yunting_icon)
        else setImageViewBitmap(R.id.widget_cover, content.cover)
    }

    val lyricChanged = previous == null ||
        previous.lyric != content.lyric ||
        previous.translation != content.translation ||
        previous.prevLyric != content.prevLyric ||
        previous.nextLyric != content.nextLyric ||
        previous.showContextLyrics != content.showContextLyrics

    if (lyricChanged) {
        val nextSlot = if (previous == null) 0 else (1 - playbackFlipSlot)
        playbackFlipSlot = nextSlot
        if (compact) {
            val curId = if (nextSlot == 0) R.id.widget_lyric else R.id.widget_lyric_alt
            setTextViewText(curId, content.lyric)
            setTextViewText(R.id.widget_translation, content.translation)
        } else {
            bindLyricSlot(
                slot = nextSlot,
                prev = content.prevLyric,
                current = content.lyric,
                translation = content.translation,
                next = content.nextLyric,
                showContext = content.showContextLyrics,
            )
        }
        setDisplayedChild(R.id.widget_lyric_flipper, nextSlot)
    }

    if (previous?.playing != content.playing) {
        setImageViewResource(
            R.id.widget_toggle_icon,
            if (content.playing) R.drawable.ic_widget_pause else R.drawable.ic_widget_play,
        )
        setContentDescription(R.id.widget_toggle, if (content.playing) "暂停" else "播放")
    }
    if (previous?.mode != content.mode) {
        setTextViewText(R.id.widget_mode_label, content.mode)
        setImageViewResource(R.id.widget_mode_icon, playbackModeIcon(content.mode))
    }
    if (previous?.progress != content.progress) {
        setProgressBar(R.id.widget_progress, 1000, content.progress, false)
    }
    // Rebind on partial updates too. Launchers can re-inflate their host after an app update/resize.
    for ((id, action) in listOf(
        R.id.widget_previous to "previous",
        R.id.widget_toggle to "toggle",
        R.id.widget_next to "next",
        R.id.widget_mode to "mode",
    )) {
        setOnClickPendingIntent(id, widgetControlPendingIntent(context, action))
    }
}
