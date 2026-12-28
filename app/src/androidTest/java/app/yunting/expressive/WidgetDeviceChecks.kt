package app.yunting.expressive

import android.app.Instrumentation
import android.content.ComponentName
import android.os.SystemClock
import android.view.View
import android.widget.FrameLayout
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

internal object WidgetDeviceChecks {
    fun run(test: Instrumentation): List<String> {
        val checks = mutableListOf<String>()
        fun verify(ok: Boolean, message: String) { check(ok) { message }; checks += message }
        val context = test.targetContext
        val density = context.resources.displayMetrics.density
        val content = PlaybackWidgetContent("Widget fixture", "Test artist", null,
            "A long lyric fixture", "Translation fixture", false, "循环", 300, mediaId = "fixture")
        var widget: View? = null
        for ((height, compact) in listOf(96 to true, 112 to true, 136 to false, 180 to false)) {
            test.runOnMainSync {
                val view = playbackWidgetViews(context, content, compact = compact).apply(context, FrameLayout(context))
                val w = (320 * density).toInt(); val h = (height * density).toInt()
                view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, w, h)
                val controls = view.findViewById<View>(R.id.widget_controls)
                verify(controls.height >= 48 * density - 1 && controls.bottom <= h, "${height}dp widget keeps a full visible 48dp control row")
                for (id in listOf(R.id.widget_previous, R.id.widget_toggle, R.id.widget_next, R.id.widget_mode)) {
                    val button = view.findViewById<View>(id)
                    verify(button.hasOnClickListeners() && button.width > 0 && button.height >= 48 * density - 1,
                        "${height}dp control $id has a real click target")
                    button.setOnClickListener(null)
                }
                playbackWidgetViews(context, content, previous = content, compact = compact).reapply(context, view)
                verify(view.findViewById<View>(R.id.widget_mode).hasOnClickListeners(), "${height}dp partial update restores a lost listener")
                if (height == 112) widget = view
            }
        }
        fun toggle(state: Int, ready: Boolean): List<String> {
            val calls = mutableListOf<String>()
            val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
                when (method.name) {
                    "getMediaItemCount" -> 2
                    "getPlaybackState" -> state
                    "getPlayWhenReady" -> ready
                    "prepare", "play", "pause", "seekToDefaultPosition" -> { calls += method.name; null }
                    else -> when (method.returnType) { Boolean::class.javaPrimitiveType -> false; Int::class.javaPrimitiveType -> 0; Long::class.javaPrimitiveType -> 0L; else -> null }
                }
            } as Player
            applyWidgetControlAction(player, "toggle")
            return calls
        }
        verify(toggle(Player.STATE_IDLE, true) == listOf("prepare", "play"), "failed IDLE playback retries on the first tap despite stale playWhenReady")
        verify(toggle(Player.STATE_ENDED, true) == listOf("seekToDefaultPosition", "play"), "ended playback restarts on the first tap")
        verify(toggle(Player.STATE_BUFFERING, true) == listOf("pause"), "buffering playback responds to its pause icon")
        verify(toggle(Player.STATE_READY, false) == listOf("play"), "paused playback responds to play")

        var future: com.google.common.util.concurrent.ListenableFuture<MediaController>? = null
        test.runOnMainSync { future = MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java))).buildAsync() }
        val controller = requireNotNull(future).get(12, TimeUnit.SECONDS)
        var originalRepeat = 0
        var originalShuffle = false
        var originalIndex = -1
        var originalPosition = 0L
        var count = 0
        test.runOnMainSync {
            originalRepeat = controller.repeatMode; originalShuffle = controller.shuffleModeEnabled
            originalIndex = controller.currentMediaItemIndex; originalPosition = controller.currentPosition; count = controller.mediaItemCount
        }
        fun await(message: String, predicate: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 6000
            while (true) {
                var ok = false
                test.runOnMainSync { ok = predicate() }
                if (ok) { verify(true, message); return }
                check(SystemClock.elapsedRealtime() < deadline) { message }
                SystemClock.sleep(80)
            }
        }
        try {
            test.runOnMainSync { requireNotNull(widget).findViewById<View>(R.id.widget_mode).performClick() }
            await("RemoteViews button sends its real PendingIntent to registered WidgetControls") {
                controller.repeatMode != originalRepeat || controller.shuffleModeEnabled != originalShuffle
            }
            test.runOnMainSync { controller.shuffleModeEnabled = false; controller.repeatMode = Player.REPEAT_MODE_ALL }
            await("test player enters a deterministic mode") { !controller.shuffleModeEnabled && controller.repeatMode == Player.REPEAT_MODE_ALL }
            if (count > 1 && originalIndex >= 0) {
                SystemClock.sleep(650)
                test.runOnMainSync { requireNotNull(widget).findViewById<View>(R.id.widget_next).performClick() }
                await("widget next button changes the real media-session selection") { controller.currentMediaItemIndex != originalIndex }
                SystemClock.sleep(650)
                test.runOnMainSync { requireNotNull(widget).findViewById<View>(R.id.widget_previous).performClick() }
                await("widget previous button returns to the original queue item") { controller.currentMediaItemIndex == originalIndex }
            }
        } finally {
            test.runOnMainSync {
                controller.repeatMode = originalRepeat; controller.shuffleModeEnabled = originalShuffle
                if (originalIndex >= 0 && controller.mediaItemCount == count) controller.seekTo(originalIndex, originalPosition)
            }
            test.runOnMainSync { MediaController.releaseFuture(requireNotNull(future)) }
        }
        return checks
    }
}
