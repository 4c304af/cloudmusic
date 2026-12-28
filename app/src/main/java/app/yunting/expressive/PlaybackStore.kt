package app.yunting.expressive

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import org.json.JSONArray
import org.json.JSONObject

internal data class PlayedSong(val song: Song, val playedAt: Long = 0L)

internal class PlaybackStore(context: Context) {
    private val prefs = context.getSharedPreferences("playback", Context.MODE_PRIVATE)
    private data class SavedPlayback(val index: Int, val position: Long, val repeat: Int, val shuffle: Boolean)
    private data class EntryCache(val encoded: String, val entries: List<PlayedSong>)
    private val entryCache = mutableMapOf<String, EntryCache>()
    private var lastSaved = SavedPlayback(
        prefs.getInt("index", 0), prefs.getLong("position", 0),
        prefs.getInt("repeat", Player.REPEAT_MODE_ALL), prefs.getBoolean("shuffle", false),
    )

    fun restore(player: Player) {
        val items = readEntries("queue").map { it.song.mediaItem() }
        if (items.isEmpty()) return
        player.setMediaItems(items, prefs.getInt("index", 0).coerceIn(items.indices), prefs.getLong("position", 0))
        player.repeatMode = prefs.getInt("repeat", Player.REPEAT_MODE_ALL)
        player.shuffleModeEnabled = prefs.getBoolean("shuffle", false)
    }

    fun save(player: Player, queueChanged: Boolean = false) {
        val current = SavedPlayback(
            player.currentMediaItemIndex,
            player.currentPosition.coerceAtLeast(0),
            player.repeatMode,
            player.shuffleModeEnabled,
        )
        val queue = if (queueChanged) {
            encodeEntries(List(player.mediaItemCount) { PlayedSong(player.getMediaItemAt(it).toSong(), 0L) })
        } else null
        val changedQueue = queue?.takeIf { it != prefs.getString("queue", "[]") }
        if (current == lastSaved && changedQueue == null) return
        val edit = prefs.edit()
        if (current.index != lastSaved.index) edit.putInt("index", current.index)
        if (current.position != lastSaved.position) edit.putLong("position", current.position)
        if (current.repeat != lastSaved.repeat) edit.putInt("repeat", current.repeat)
        if (current.shuffle != lastSaved.shuffle) edit.putBoolean("shuffle", current.shuffle)
        changedQueue?.let { edit.putString("queue", it) }
        edit.apply()
        lastSaved = current
    }

    fun record(item: MediaItem) {
        val existing = readEntries("recent")
        val track = item.toSong()
        val previous = existing.find { it.song.id == track.id }?.song
        val song = if (track.artists.isEmpty() && previous != null) track.copy(artists = previous.artists) else track
        val now = System.currentTimeMillis()
        // Avoid rewriting on repeated metadata ticks for the same top song within 15 seconds.
        val head = existing.firstOrNull()
        if (head != null && head.song.id == song.id && head.song.artists == song.artists && (now - head.playedAt) < 15_000L) {
            return
        }
        val updated = (listOf(PlayedSong(song, now)) + existing.filterNot { it.song.id == song.id }).take(MAX_RECENT_ENTRIES)
        prefs.edit().putString("recent", encodeEntries(updated)).apply()
    }

    fun recent(): List<Song> = readEntries("recent").map(PlayedSong::song)

    fun recentEntries(): List<PlayedSong> =
        readEntries("recent").sortedByDescending(PlayedSong::playedAt)

    fun clearRecent() {
        prefs.edit().putString("recent", "[]").apply()
    }

    private fun readEntries(key: String): List<PlayedSong> {
        val encoded = prefs.getString(key, "[]").orEmpty()
        entryCache[key]?.takeIf { it.encoded == encoded }?.let { return it.entries }
        val entries = runCatching {
            val rows = JSONArray(encoded)
            List(rows.length()) { index ->
                val json = rows.getJSONObject(index)
                val song = Song(
                    id = json.getString("id"),
                    title = json.getString("title"),
                    artist = json.getString("artist"),
                    album = json.optString("album"),
                    cover = json.optString("cover"),
                    localUri = json.optString("local").takeIf(String::isNotBlank),
                    artistId = json.optLong("artistId"),
                    albumId = json.optLong("albumId"),
                    artists = parseSongArtists(json.optJSONArray("artists")),
                    artistKey = json.optString("artistKey"),
                    albumKey = json.optString("albumKey"),
                )
                PlayedSong(song = song, playedAt = json.optLong("playedAt", 0L))
            }
        }.getOrDefault(emptyList())
        entryCache[key] = EntryCache(encoded, entries)
        return entries
    }

    private fun encodeEntries(entries: List<PlayedSong>): String = JSONArray().apply {
        entries.forEach { entry ->
            val it = entry.song
            val artists = JSONArray().apply {
                it.artists.forEach { artist ->
                    put(JSONObject().put("id", artist.id).put("name", artist.name).put("key", artist.key))
                }
            }
            val obj = JSONObject()
                .put("id", it.id)
                .put("title", it.title)
                .put("artist", it.artist)
                .put("album", it.album)
                .put("cover", it.cover)
                .put("local", it.localUri.orEmpty())
                .put("artistId", it.artistId)
                .put("albumId", it.albumId)
                .put("artists", artists)
                .put("artistKey", it.artistKey)
                .put("albumKey", it.albumKey)
            if (entry.playedAt > 0L) obj.put("playedAt", entry.playedAt)
            put(obj)
        }
    }.toString()

    private companion object {
        const val MAX_RECENT_ENTRIES = 200
    }
}

internal fun MediaItem.toSong(): Song {
    val extras = mediaMetadata.extras
    val artistIds = extras?.getLongArray("artistIds") ?: longArrayOf()
    val artistNames = extras?.getStringArray("artistNames").orEmpty()
    val artistKeys = extras?.getStringArray("artistKeys").orEmpty()
    val artists = artistNames.indices.mapNotNull { index ->
        val id = artistIds.getOrNull(index) ?: 0L
        val key = artistKeys.getOrNull(index)?.takeIf(String::isNotBlank) ?: id.takeIf { it > 0 }?.toString() ?: return@mapNotNull null
        val name = artistNames.getOrNull(index)?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        SongArtist(id.coerceAtLeast(0L), name, key)
    }.distinctBy(SongArtist::key)
    return Song(
        id = mediaId,
        title = mediaMetadata.title?.toString().orEmpty(),
        artist = mediaMetadata.artist?.toString().orEmpty(),
        album = mediaMetadata.albumTitle?.toString().orEmpty(),
        cover = mediaMetadata.artworkUri?.toString().orEmpty(),
        localUri = mediaId.takeIf { it.startsWith("content://") },
        artistId = extras?.getLong("artistId") ?: 0,
        albumId = extras?.getLong("albumId") ?: 0,
        artists = artists,
        artistKey = extras?.getString("artistKey").orEmpty(),
        albumKey = extras?.getString("albumKey").orEmpty(),
    )
}
