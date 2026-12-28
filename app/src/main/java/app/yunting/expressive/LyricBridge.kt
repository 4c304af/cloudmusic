package app.yunting.expressive

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SharedMemory
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import io.github.proify.lyricon.provider.IProviderBinder
import io.github.proify.lyricon.provider.IProviderService
import io.github.proify.lyricon.provider.IRemotePlayer
import io.github.proify.lyricon.provider.IRemoteService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.UUID
import java.util.zip.Deflater
import kotlin.math.abs

internal enum class LyricBridgeMode {
    Disabled,
    NotInstalled,
    Connecting,
    NativeAidl,
    CloudBridge,
}

internal object LyricBridgeStatus {
    const val LYRICON_PACKAGE = "io.github.proify.lyricon"
    const val CLOUD_BRIDGE_AUTHORITY = "io.github.proify.lyricon.cloudbridge"

    private val _mode = MutableStateFlow(LyricBridgeMode.Disabled)
    val mode: StateFlow<LyricBridgeMode> = _mode.asStateFlow()

    internal fun update(newMode: LyricBridgeMode) {
        _mode.value = newMode
    }

    fun isLyriconInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(LYRICON_PACKAGE, 0)
        true
    }.getOrDefault(false)

    fun hasCloudBridge(context: Context): Boolean =
        context.packageManager.resolveContentProvider(CLOUD_BRIDGE_AUTHORITY, 0) != null

    fun launchIntent(context: Context): Intent? =
        runCatching { context.packageManager.getLaunchIntentForPackage(LYRICON_PACKAGE) }.getOrNull()
}

internal class LyricBridge(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val cloudEndpoint = Uri.parse("content://${LyricBridgeStatus.CLOUD_BRIDGE_AUTHORITY}")
    private val sessionId = UUID.randomUUID().toString()

    private data class Update(
        val song: Song,
        val lines: List<LyricLine>,
        val delay: Int,
        val duration: Long,
        val position: Long,
        val playing: Boolean,
        val showTranslation: Boolean,
    )

    private data class SongVersion(
        val song: Song,
        val lines: List<LyricLine>,
        val delay: Int,
        val duration: Long,
        val showTranslation: Boolean,
    )

    private val updates = Channel<Update?>(Channel.CONFLATED)

    @Volatile private var enabled = false
    @Volatile private var lastUpdate: Update? = null
    @Volatile private var nativeSentVersion: SongVersion? = null
    @Volatile private var nativeLastPosition = -1L
    @Volatile private var nativeLastPlaying: Boolean? = null
    @Volatile private var nativeLastTranslation: Boolean? = null

    private var nativeClient: NativeLyriconClient? = null
    private var cloudSent: SongVersion? = null
    private var cloudAcceptedUpdate: Update? = null
    private var workerJob: Job? = null

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            nativeClient = NativeLyriconClient(appContext, scope) { connected ->
                if (connected) {
                    nativeSentVersion = null
                    nativeLastPosition = -1L
                    nativeLastPlaying = null
                    nativeLastTranslation = null
                    LyricBridgeStatus.update(LyricBridgeMode.NativeAidl)
                    // Re-queue latest state so the newly connected central service syncs immediately.
                    lastUpdate?.let { updates.trySend(it) }
                } else if (enabled) {
                    val fallback = if (cloudSent != null) LyricBridgeMode.CloudBridge else {
                        if (LyricBridgeStatus.isLyriconInstalled(appContext)) LyricBridgeMode.Connecting
                        else LyricBridgeMode.NotInstalled
                    }
                    LyricBridgeStatus.update(fallback)
                    lastUpdate?.let { updates.trySend(it) }
                }
            }
        }
        workerJob = scope.launch(Dispatchers.IO) {
            for (update in updates) {
                processUpdate(update)
            }
        }
    }

    fun setEnabled(value: Boolean) {
        if (enabled == value) return
        enabled = value
        if (value) {
            if (!LyricBridgeStatus.isLyriconInstalled(appContext)) {
                LyricBridgeStatus.update(LyricBridgeMode.NotInstalled)
            } else {
                LyricBridgeStatus.update(LyricBridgeMode.Connecting)
            }
            nativeClient?.start()
            lastUpdate?.let { updates.trySend(it) }
        } else {
            lastUpdate = null
            nativeSentVersion = null
            nativeLastPosition = -1L
            nativeLastPlaying = null
            nativeLastTranslation = null
            nativeClient?.stop()
            updates.trySend(null)
            LyricBridgeStatus.update(LyricBridgeMode.Disabled)
        }
    }

    fun publish(
        song: Song?,
        lines: List<LyricLine>,
        delay: Int,
        duration: Long,
        position: Long,
        playing: Boolean,
        showTranslation: Boolean = true,
    ) {
        val next = song?.let {
            Update(
                song = it,
                lines = lines,
                delay = delay,
                duration = duration.coerceAtLeast(0L),
                position = position.coerceAtLeast(0L),
                playing = playing,
                showTranslation = showTranslation,
            )
        }
        lastUpdate = next
        if (!enabled && next != null) return
        updates.trySend(next)
    }

    fun release() {
        enabled = false
        lastUpdate = null
        nativeClient?.close()
        nativeClient = null
        clearCloudBridge()
        workerJob?.cancel()
        workerJob = null
        LyricBridgeStatus.update(LyricBridgeMode.Disabled)
    }

    private fun processUpdate(update: Update?) {
        if (update == null) {
            nativeClient?.clearSong()
            nativeSentVersion = null
            nativeLastPosition = -1L
            nativeLastPlaying = null
            clearCloudBridge()
            return
        }

        val version = SongVersion(update.song, update.lines, update.delay, update.duration, update.showTranslation)
        val native = nativeClient
        if (native != null && native.isConnected) {
            // Native AIDL channel takes priority; clear CloudBridge once so both never fight.
            if (cloudSent != null) clearCloudBridge()
            if (nativeLastTranslation != update.showTranslation) {
                if (native.setDisplayTranslation(update.showTranslation)) {
                    nativeLastTranslation = update.showTranslation
                }
            }
            if (nativeSentVersion != version) {
                val compressed = encodeJson(version, allowLarge = true).toByteArray(Charsets.UTF_8).deflate()
                if (native.setSong(compressed)) {
                    nativeSentVersion = version
                    nativeLastPosition = -1L
                }
            }
            if (nativeLastPlaying != update.playing) {
                if (native.setPlaybackState(update.playing)) {
                    nativeLastPlaying = update.playing
                }
            }
            val jumped = nativeLastPosition < 0L || abs(update.position - nativeLastPosition) > 1_500L
            if (jumped) {
                native.seekTo(update.position)
            }
            native.setPosition(update.position)
            nativeLastPosition = update.position
            LyricBridgeStatus.update(LyricBridgeMode.NativeAidl)
            return
        }

        // Fallback to Cloud Bridge v1 ContentProvider when native SystemUI central service is absent/unconnected.
        if (update == cloudAcceptedUpdate) return
        if (!LyricBridgeStatus.hasCloudBridge(appContext)) {
            cloudSent = null
            cloudAcceptedUpdate = null
            if (enabled) {
                LyricBridgeStatus.update(
                    if (LyricBridgeStatus.isLyriconInstalled(appContext)) LyricBridgeMode.Connecting
                    else LyricBridgeMode.NotInstalled,
                )
            }
            return
        }
        val extras = Bundle().apply {
            putString("session", sessionId)
            putLong("stamp", SystemClock.elapsedRealtimeNanos())
            putInt("version", 1)
            putLong("position", update.position)
            putBoolean("playing", update.playing)
            if (cloudSent != version) {
                putString("song", encodeJson(version, allowLarge = false))
            }
        }
        val accepted = runCatching {
            resolver.call(cloudEndpoint, "update", null, extras)?.getBoolean("accepted") == true
        }.getOrDefault(false)
        if (accepted) {
            cloudSent = version
            cloudAcceptedUpdate = update
            if (enabled) LyricBridgeStatus.update(LyricBridgeMode.CloudBridge)
        } else {
            cloudSent = null
            cloudAcceptedUpdate = null
        }
    }

    private fun clearCloudBridge() {
        if (cloudSent == null && cloudAcceptedUpdate == null) return
        val extras = Bundle().apply {
            putString("session", sessionId)
            putLong("stamp", SystemClock.elapsedRealtimeNanos())
        }
        runCatching { resolver.call(cloudEndpoint, "clear", null, extras) }
        cloudSent = null
        cloudAcceptedUpdate = null
    }

    private fun encodeJson(version: SongVersion, allowLarge: Boolean): String {
        val base = JSONObject()
            .put("id", version.song.id)
            .put("name", version.song.title.take(512))
            .put("artist", version.song.artist.take(512))
            .put("duration", version.duration)

        val sorted = version.lines
            .asSequence()
            .filter { it.text.isNotBlank() }
            .sortedBy { it.timeMs }
            .take(2000)
            .toList()

        val rows = JSONArray()
        for (index in sorted.indices) {
            val line = sorted[index]
            val begin = (line.timeMs + version.delay).coerceAtLeast(0L)
            val nextBegin = (index + 1 until sorted.size)
                .asSequence()
                .map { (sorted[it].timeMs + version.delay).coerceAtLeast(0L) }
                .firstOrNull { it > begin }
            val end = nextBegin ?: maxOf(version.duration, begin + 5_000L)
            if (end <= begin) continue
            val row = JSONObject()
                .put("begin", begin)
                .put("end", end)
                .put("duration", end - begin)
                .put("text", line.text.take(if (allowLarge) 2000 else 500))
            if (version.showTranslation && line.translation.isNotBlank()) {
                row.put("translation", line.translation.take(if (allowLarge) 2000 else 500))
            }
            rows.put(row)
        }
        val packet = base.put("lyrics", rows).toString()
        if (allowLarge || packet.toByteArray(Charsets.UTF_8).size <= CLOUD_BRIDGE_MAX_BYTES) return packet
        return JSONObject()
            .put("id", version.song.id)
            .put("name", version.song.title.take(512))
            .put("artist", version.song.artist.take(512))
            .put("duration", version.duration)
            .put("lyrics", JSONArray())
            .toString()
    }

    private fun ByteArray.deflate(): ByteArray {
        if (isEmpty()) return byteArrayOf()
        val deflater = Deflater()
        return try {
            deflater.setInput(this)
            deflater.finish()
            ByteArrayOutputStream().use { out ->
                val buffer = ByteArray(4096)
                while (!deflater.finished()) {
                    out.write(buffer, 0, deflater.deflate(buffer))
                }
                out.toByteArray()
            }
        } finally {
            deflater.end()
        }
    }

    private companion object {
        const val CLOUD_BRIDGE_MAX_BYTES = 200_000
    }
}

/**
 * Lightweight client speaking the official Lyricon (词幕) SystemUI AIDL + SharedMemory protocol.
 * Compatible with upstream `io.github.proify.lyricon` and CloudBridge builds without requiring
 * Kotlin-version-locked SDK artifacts.
 */
@RequiresApi(Build.VERSION_CODES.O_MR1)
private class NativeLyriconClient(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onConnectionChanged: (Boolean) -> Unit,
) {
    private val lock = Any()
    private val processName: String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        Application.getProcessName()
    } else {
        context.packageName
    }
    private val providerInfoBytes: ByteArray by lazy {
        val svgBytes = BRAND_SVG.toByteArray(Charsets.UTF_8)
        val byteArray = JSONArray()
        for (b in svgBytes) byteArray.put(b.toInt())
        val logo = JSONObject()
            .put("data", byteArray)
            .put("type", LOGO_TYPE_SVG)
            .put("colorful", false)
        JSONObject()
            .put("providerPackageName", context.packageName)
            .put("playerPackageName", context.packageName)
            .put("processName", processName)
            .put("logo", logo)
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    @Volatile private var wantsConnection = false
    @Volatile private var remoteService: IRemoteService? = null
    @Volatile private var remotePlayer: IRemotePlayer? = null
    private var positionMemory: SharedMemory? = null
    private var positionBuffer: ByteBuffer? = null
    private var bootReceiverRegistered = false
    private var retryJob: Job? = null
    private var timeoutJob: Job? = null
    private var retryDelayMs = INITIAL_RETRY_MS
    private var deathRecipient: IBinder.DeathRecipient? = null

    val isConnected: Boolean
        get() = remotePlayer?.asBinder()?.isBinderAlive == true

    private val bootReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_CENTRAL_BOOT_COMPLETED && wantsConnection && !isConnected) {
                sendRegistrationBroadcast()
            }
        }
    }

    private val commandStub = object : IProviderService.Stub() {
        override fun onRunCommand(intent: Intent?): Bundle = Bundle()
    }

    private val binderStub = object : IProviderBinder.Stub() {
        override fun onRegistrationCallback(service: IRemoteService?) {
            timeoutJob?.cancel()
            timeoutJob = null
            if (!wantsConnection || service == null) {
                if (wantsConnection) scheduleRetry()
                return
            }
            val connected = attachService(service)
            if (connected) {
                retryJob?.cancel()
                retryJob = null
                retryDelayMs = INITIAL_RETRY_MS
                onConnectionChanged(true)
            } else {
                scheduleRetry()
            }
        }

        override fun getProviderService(): IProviderService = commandStub

        override fun getProviderInfo(): ByteArray = providerInfoBytes
    }

    fun start() {
        synchronized(lock) {
            wantsConnection = true
            retryDelayMs = INITIAL_RETRY_MS
            registerBootReceiver()
        }
        if (!isConnected) sendRegistrationBroadcast()
    }

    fun stop() {
        synchronized(lock) {
            wantsConnection = false
            retryJob?.cancel()
            retryJob = null
            timeoutJob?.cancel()
            timeoutJob = null
            detachLocked(notifyDisconnected = true, sendClear = true)
            unregisterBootReceiver()
        }
    }

    fun close() {
        stop()
    }

    fun setSong(compressedJson: ByteArray?): Boolean = callPlayer { it.setSong(compressedJson) }
    fun clearSong(): Boolean = callPlayer {
        it.setSong(null)
        it.setPlaybackState(false)
    }

    fun setPlaybackState(playing: Boolean): Boolean = callPlayer { it.setPlaybackState(playing) }
    fun seekTo(position: Long): Boolean = callPlayer { it.seekTo(position.coerceAtLeast(0L)) }
    fun setDisplayTranslation(show: Boolean): Boolean = callPlayer { it.setDisplayTranslation(show) }

    fun setPosition(position: Long): Boolean {
        val buffer = synchronized(lock) { positionBuffer } ?: return false
        return runCatching {
            buffer.putLong(0, position.coerceAtLeast(0L))
            true
        }.getOrDefault(false)
    }

    private inline fun callPlayer(block: (IRemotePlayer) -> Unit): Boolean {
        val player = synchronized(lock) { remotePlayer } ?: return false
        if (!player.asBinder().isBinderAlive) {
            handleRemoteLost()
            return false
        }
        return try {
            block(player)
            true
        } catch (error: Exception) {
            Log.w(TAG, "Lyricon AIDL call failed", error)
            handleRemoteLost()
            false
        }
    }

    private fun attachService(service: IRemoteService): Boolean {
        synchronized(lock) {
            detachLocked(notifyDisconnected = false, sendClear = false)
            val player = runCatching { service.player }.getOrNull() ?: return false
            val binder = player.asBinder()
            if (!binder.isBinderAlive) return false
            val recipient = IBinder.DeathRecipient { handleRemoteLost() }
            runCatching { binder.linkToDeath(recipient, 0) }
            val memory = runCatching { player.positionMemory }.getOrNull()
            val mapped = runCatching { memory?.mapReadWrite() }.getOrNull()
            if (mapped == null && memory != null) {
                runCatching { memory.close() }
            }
            remoteService = service
            remotePlayer = player
            deathRecipient = recipient
            positionMemory = if (mapped != null) memory else null
            positionBuffer = mapped
            return true
        }
    }

    private fun handleRemoteLost() {
        val shouldRetry: Boolean
        synchronized(lock) {
            detachLocked(notifyDisconnected = true, sendClear = false)
            shouldRetry = wantsConnection
        }
        if (shouldRetry) scheduleRetry()
    }

    private fun detachLocked(notifyDisconnected: Boolean, sendClear: Boolean) {
        val oldService = remoteService
        val oldPlayer = remotePlayer
        val oldRecipient = deathRecipient
        val wasConnected = oldPlayer != null
        if (sendClear && oldPlayer != null) {
            runCatching {
                oldPlayer.setSong(null)
                oldPlayer.setPlaybackState(false)
            }
        }
        if (oldRecipient != null && oldPlayer != null) {
            runCatching { oldPlayer.asBinder().unlinkToDeath(oldRecipient, 0) }
        }
        if (oldService != null && sendClear) {
            runCatching { oldService.disconnect() }
        }
        positionBuffer = null
        runCatching { positionMemory?.close() }
        positionMemory = null
        remotePlayer = null
        remoteService = null
        deathRecipient = null
        if (wasConnected && notifyDisconnected) {
            onConnectionChanged(false)
        }
    }

    private fun sendRegistrationBroadcast() {
        if (!wantsConnection) return
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            if (wantsConnection && !isConnected) scheduleRetry()
        }
        runCatching {
            val intent = Intent(ACTION_REGISTER_PROVIDER).apply {
                setPackage(SYSTEM_UI_PACKAGE)
                putExtra(EXTRA_BUNDLE, Bundle().apply { putBinder(EXTRA_BINDER, binderStub) })
            }
            context.sendBroadcast(intent)
        }.onFailure {
            Log.w(TAG, "Failed to broadcast Lyricon provider registration", it)
            scheduleRetry()
        }
    }

    private fun scheduleRetry() {
        if (!wantsConnection || isConnected) return
        retryJob?.cancel()
        val wait = retryDelayMs
        retryDelayMs = (retryDelayMs * 2L).coerceAtMost(MAX_RETRY_MS)
        retryJob = scope.launch {
            delay(wait)
            if (wantsConnection && !isConnected) sendRegistrationBroadcast()
        }
    }

    private fun registerBootReceiver() {
        if (bootReceiverRegistered) return
        runCatching {
            ContextCompat.registerReceiver(
                context,
                bootReceiver,
                IntentFilter(ACTION_CENTRAL_BOOT_COMPLETED),
                ContextCompat.RECEIVER_EXPORTED,
            )
            bootReceiverRegistered = true
        }
    }

    private fun unregisterBootReceiver() {
        if (!bootReceiverRegistered) return
        runCatching { context.unregisterReceiver(bootReceiver) }
        bootReceiverRegistered = false
    }

    private companion object {
        const val TAG = "LyricBridge"
        const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        const val ACTION_REGISTER_PROVIDER = "io.github.proify.lyricon.lyric.bridge.REGISTER_PROVIDER"
        const val ACTION_CENTRAL_BOOT_COMPLETED = "io.github.proify.lyricon.lyric.bridge.CENTRAL_BOOT_COMPLETED"
        const val EXTRA_BUNDLE = "bundle"
        const val EXTRA_BINDER = "binder"
        const val LOGO_TYPE_SVG = 1
        const val CONNECT_TIMEOUT_MS = 3_500L
        const val INITIAL_RETRY_MS = 2_000L
        const val MAX_RETRY_MS = 30_000L
        const val BRAND_SVG =
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108"><path fill="#FFFFFF" d="M21,54a8,8 0,0 1,16 0v10a8,8 0,0 1,-16 0zM46,26a8,8 0,0 1,16 0v56a8,8 0,0 1,-16 0zM71,40a8,8 0,0 1,16 0v28a8,8 0,0 1,-16 0z"/></svg>"""
    }
}
