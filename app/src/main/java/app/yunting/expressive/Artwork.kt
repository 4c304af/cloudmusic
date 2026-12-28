package app.yunting.expressive

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.media.ThumbnailUtils
import android.net.Uri
import android.util.LruCache
import androidx.annotation.OptIn
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection

internal object CoverCache {
    private const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
    private const val MAX_EDGE = 1024
    private data class ImageKey(val url: String, val edge: Int)

    private val entries = object : LruCache<ImageKey, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: ImageKey, value: Bitmap) = value.allocationByteCount
    }
    private val encoded = object : LruCache<String, ByteArray>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray) = value.size
    }
    private val requests = ConcurrentHashMap<String, CompletableDeferred<ByteArray?>>()
    private val downloads = Semaphore(3)
    private val decoder = Mutex()

    fun cached(url: String, maxDimension: Int): Bitmap? = entries.get(ImageKey(url, bucket(maxDimension)))

    suspend fun load(url: String, maxDimension: Int = MAX_EDGE): Bitmap? {
        val key = ImageKey(url, bucket(maxDimension))
        entries.get(key)?.let { return it }
        if (Uri.parse(url).scheme != "https") return null
        val bytes = imageBytes(url) ?: return null
        return decoder.withLock {
            entries.get(key) ?: withContext(Dispatchers.Default) {
                decode(bytes, key.edge)?.also { entries.put(key, it) }
            }
        }
    }

    private suspend fun imageBytes(url: String): ByteArray? {
        while (true) {
            encoded.get(url)?.let { return it }
            val request = CompletableDeferred<ByteArray?>()
            val shared = requests.putIfAbsent(url, request)
            if (shared != null) {
                try {
                    return shared.await()
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            try {
                val bytes = downloads.withPermit {
                    encoded.get(url) ?: withContext(Dispatchers.IO) { download(url) }
                        ?.also { encoded.put(url, it) }
                }
                request.complete(bytes)
                return bytes
            } catch (failure: Throwable) {
                request.completeExceptionally(failure)
                throw failure
            } finally {
                requests.remove(url, request)
            }
        }
    }

    private suspend fun download(url: String): ByteArray? {
        currentCoroutineContext().ensureActive()
        val connection = try {
            URL(url).openConnection() as HttpsURLConnection
        } catch (_: IOException) {
            return null
        }
        return try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 7_000
            if (connection.contentLengthLong > MAX_IMAGE_BYTES) return null
            connection.inputStream.use { input ->
                ByteArrayOutputStream().use { output ->
                    val buffer = ByteArray(8 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (output.size() + count > MAX_IMAGE_BYTES) return null
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray().takeIf { it.isNotEmpty() }
                }
            }
        } catch (_: IOException) {
            null
        } finally {
            connection.disconnect()
        }
    }

    private fun decode(bytes: ByteArray, edge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longest / sample > edge * 2) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        val decodedEdge = maxOf(bitmap.width, bitmap.height)
        if (decodedEdge <= edge) return bitmap
        val scaled = Bitmap.createScaledBitmap(bitmap, maxOf(1, bitmap.width * edge / decodedEdge),
            maxOf(1, bitmap.height * edge / decodedEdge), true)
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }

    private fun bucket(size: Int): Int = when {
        size <= 128 -> 128
        size <= 256 -> 256
        size <= 512 -> 512
        else -> MAX_EDGE
    }
}

internal data class Artwork(val session: ByteArray?, val widget: Bitmap, val notification: Bitmap)

internal fun prepareArtwork(bitmap: Bitmap): Artwork {
    val edge = minOf(bitmap.width, bitmap.height, 192)
    val widget = ThumbnailUtils.extractThumbnail(bitmap, edge, edge)
    val notifyEdge = minOf(bitmap.width, bitmap.height, 512)
    val notification = if (notifyEdge == edge) widget else ThumbnailUtils.extractThumbnail(bitmap, notifyEdge, notifyEdge)
    // Publish the full image. Each media surface crops it to its own bounds.
    var candidate = bitmap
    val longest = maxOf(candidate.width, candidate.height)
    if (longest > 1024) {
        candidate = Bitmap.createScaledBitmap(candidate, maxOf(1, candidate.width * 1024 / longest),
            maxOf(1, candidate.height * 1024 / longest), true)
    }
    ByteArrayOutputStream().use { padded ->
        for (quality in listOf(92, 82, 72)) {
            padded.reset()
            if (candidate.compress(Bitmap.CompressFormat.JPEG, quality, padded) && padded.size() in 1..262_144) {
                return Artwork(padded.toByteArray(), widget, notification)
            }
        }
    }
    return Artwork(null, widget, notification)
}

internal fun createBrandArtwork(size: Int = 256): Artwork {
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, size.toFloat(), size.toFloat(),
            intArrayOf(0xFF2B2246.toInt(), 0xFF1F1930.toInt()),
            null,
            Shader.TileMode.CLAMP,
        )
    }
    canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bgPaint)
    val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD8CDFF.toInt() }
    val scale = size / 108f
    val bars = listOf(
        RectF(24f * scale, 51f * scale, 38f * scale, 68f * scale),
        RectF(47f * scale, 28f * scale, 61f * scale, 80f * scale),
        RectF(70f * scale, 40f * scale, 84f * scale, 72f * scale),
    )
    val radius = 7f * scale
    for (bar in bars) canvas.drawRoundRect(bar, radius, radius, barPaint)
    val encoded = ByteArrayOutputStream().use { out ->
        bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
        out.toByteArray()
    }
    return Artwork(encoded, bitmap, bitmap)
}

@OptIn(UnstableApi::class)
internal class ArtworkPlayer(private val source: Player) : ForwardingSimpleBasePlayer(source) {
    private var artworkKey: Pair<String, String?>? = null
    private var bytes: ByteArray? = null

    fun publish(key: Pair<String, String?>?, artwork: ByteArray?) {
        artworkKey = key
        bytes = artwork
        invalidateState()
    }

    fun republish() {
        invalidateState()
    }

    fun hasArtworkFor(key: Pair<String, String?>?): Boolean = artworkKey == key && bytes != null

    override fun getState(): State {
        val state = super.getState()
        val image = bytes ?: return state
        val current = source.currentMediaItem ?: return state
        if (artworkKey != (current.mediaId to source.mediaMetadata.artworkUri?.toString())) return state
        val metadata = state.currentMetadata.buildUpon().setArtworkData(image, MediaMetadata.PICTURE_TYPE_FRONT_COVER).build()
        return state.buildUpon().setPlaylist(state.timeline, state.currentTracks, metadata).build()
    }
}
