package app.yunting.expressive

import android.content.Context
import android.net.Uri
import java.io.IOException

internal enum class MusicSourceMode(val id: String, val label: String, val website: String?) {
    Netease("netease", "网易云音乐", "https://music.163.com/"),
    QQ("qq", "QQ音乐", "https://y.qq.com/"),
    Kugou("kugou", "酷狗音乐", "https://www.kugou.com/"),
    Qishui("qishui", "汽水音乐", "https://www.qishui.com/"),
    Imported("imported", "导入音源", null);

    val searchKinds: List<SearchKind>
        get() = when (this) {
            Netease, QQ, Kugou -> SearchKind.entries
            else -> listOf(SearchKind.Songs)
        }

    fun accepts(song: Song): Boolean = song.localUri != null || when (this) {
        Netease -> song.id.toLongOrNull()?.let { it > 0 } == true
        QQ -> song.id.startsWith("qq:")
        Kugou -> song.id.startsWith("kugou:")
        Qishui -> song.id.startsWith("qishui:")
        Imported -> song.id.startsWith("js:")
    }

    companion object {
        fun load(context: Context): MusicSourceMode {
            val id = context.getSharedPreferences("library", Context.MODE_PRIVATE).getString("musicSourceMode", null)
            return entries.find { it.id == id } ?: Netease
        }
    }
}

internal data class SourceSongComment(
    val id: String,
    val author: String,
    val avatar: String,
    val content: String,
    val timeMs: Long,
    val likes: Int = 0,
    val quote: String? = null,
)

internal data class SourceSongComments(
    val recent: List<SourceSongComment>,
    val popular: List<SourceSongComment> = emptyList(),
    val total: Int = 0,
    val nextCursor: String? = null,
)

/** A queue item retains its provider, regardless of the current browsing mode. */
internal object SourceCatalog {
    fun initialize(context: Context) {
        PlatformCatalog.initialize(context.applicationContext)
        JsMusicSources.initialize(context.applicationContext)
    }

    fun onlineId(id: String): Boolean = id.length <= 4096 && !id.contains('\u0000') &&
        (id.toLongOrNull()?.let { it > 0 } == true ||
            listOf("qq:", "kugou:", "qishui:", "js:").any { id.startsWith(it) && id.length > it.length })

    fun source(id: String): MusicSourceMode? = when {
        id.toLongOrNull()?.let { it > 0 } == true -> MusicSourceMode.Netease
        id.startsWith("qq:") -> MusicSourceMode.QQ
        id.startsWith("kugou:") -> MusicSourceMode.Kugou
        id.startsWith("qishui:") -> MusicSourceMode.Qishui
        id.startsWith("js:") -> MusicSourceMode.Imported
        else -> null
    }

    fun hasSongComments(id: String): Boolean = source(id) in
        setOf(MusicSourceMode.Netease, MusicSourceMode.QQ, MusicSourceMode.Qishui)

    fun songComments(id: String, limit: Int, cursor: String? = null): SourceSongComments = when (source(id)) {
        MusicSourceMode.QQ -> QqMusicBackend.comments(id, limit, cursor)
        MusicSourceMode.Qishui -> QishuiMusicBackend.comments(id, limit, cursor)
        else -> throw IOException("当前音源未提供歌曲评论接口")
    }

    fun search(mode: MusicSourceMode, query: String, kind: SearchKind): SearchResultPage {
        if (kind !in mode.searchKinds) return SearchResultPage(error = "当前模式仅支持歌曲搜索")
        return when (mode) {
            MusicSourceMode.Netease -> Catalog.search(query, kind)
            MusicSourceMode.QQ -> QqMusicBackend.search(query, kind)
            MusicSourceMode.Kugou -> PlatformCatalog.searchKugouByKind(query, kind)
            MusicSourceMode.Imported -> SearchResultPage(songs = JsMusicSources.search(query))
            else -> SearchResultPage(songs = PlatformCatalog.search(mode, query))
        }
    }

    fun discover(mode: MusicSourceMode): List<Song> = when (mode) {
        MusicSourceMode.Netease -> Catalog.dailyRecommendations()
        MusicSourceMode.QQ -> QqMusicBackend.toplistTracks(26, 30)
        MusicSourceMode.Kugou -> PlatformCatalog.kugouRankTracks(8888)
        MusicSourceMode.Qishui -> QishuiMusicBackend.discoveryTracks()
        MusicSourceMode.Imported -> emptyList()
    }

    fun featuredPicks(mode: MusicSourceMode): List<FeaturedPick> = when (mode) {
        MusicSourceMode.Netease -> HomeCatalog.featuredPicks()
        MusicSourceMode.QQ -> QqMusicBackend.featuredToplists()
        MusicSourceMode.Kugou -> PlatformCatalog.kugouFeaturedPicks()
        MusicSourceMode.Qishui, MusicSourceMode.Imported -> emptyList()
    }

    fun userPlaylists(mode: MusicSourceMode, neteaseAccountId: Long?): List<Playlist> = when (mode) {
        MusicSourceMode.Netease -> neteaseAccountId?.let(Catalog::userPlaylists).orEmpty()
        MusicSourceMode.QQ -> QqMusicBackend.userPlaylists()
        else -> emptyList()
    }

    fun playlistTracks(playlist: Playlist): List<Song> {
        if (playlist.isNetease) return Catalog.playlistTracks(playlist.id)
        val key = playlist.route.removePrefix("playlist/")
        return playlistDetail(key).songs
    }

    fun playlistDetail(key: String): OnlineDetail = when {
        key.startsWith("qq-top:") -> QqMusicBackend.toplistDetail(
            key.removePrefix("qq-top:").toIntOrNull() ?: throw IOException("QQ 榜单编号无效"),
        )
        key.startsWith("qq:") -> QqMusicBackend.playlistDetail(key.removePrefix("qq:"))
        key.startsWith("kugou-rank:") -> PlatformCatalog.kugouRankDetail(
            key.removePrefix("kugou-rank:").toIntOrNull() ?: throw IOException("酷狗榜单编号无效"),
        )
        key.startsWith("kugou:") -> PlatformCatalog.kugouPlaylistDetail(key.removePrefix("kugou:"))
        else -> {
            val id = key.toLongOrNull()?.takeIf { it > 0 } ?: throw IOException("歌单编号无效")
            val response = Catalog.request("/api/playlist/detail", "id" to id.toString())
            val list = (response.optJSONObject("playlist") ?: response.optJSONObject("result")) ?: throw IOException()
            val cover = Catalog.httpsUri(if (list.isNull("coverImgUrl")) "" else list.optString("coverImgUrl"))?.toString().orEmpty()
            val desc = if (list.isNull("description")) "" else list.optString("description")
            OnlineDetail(
                title = list.optString("name"),
                subtitle = desc,
                cover = cover,
                songs = Catalog.songs(list.optJSONArray("tracks")),
                links = listOf(DetailLink("评论", "comments/A_PL_0_/$id")),
            )
        }
    }

    fun albumDetail(key: String): OnlineDetail = when {
        key.startsWith("qq:") -> QqMusicBackend.albumDetail(key.removePrefix("qq:"))
        key.startsWith("kugou:") -> PlatformCatalog.kugouAlbumDetail(key.removePrefix("kugou:"))
        else -> {
            val id = key.toLongOrNull()?.takeIf { it > 0 } ?: throw IOException("专辑编号无效")
            val data = Catalog.request("/api/v1/album/$id")
            val album = data.getJSONObject("album")
            val artists = parseSongArtists(album.optJSONArray("artists")).ifEmpty {
                parseSongArtists(org.json.JSONArray().put(album.optJSONObject("artist")))
            }
            val cover = Catalog.httpsUri(if (album.isNull("picUrl")) "" else album.optString("picUrl"))?.toString().orEmpty()
            val desc = if (album.isNull("description")) "" else album.optString("description")
            OnlineDetail(
                title = album.optString("name"),
                subtitle = desc,
                cover = cover,
                songs = Catalog.songs(data.optJSONArray("songs") ?: album.optJSONArray("songs")),
                links = artists.map { DetailLink("歌手 · ${it.name}", "artist/${Uri.encode(it.key)}") } +
                    DetailLink("评论", "comments/R_AL_3_/$id"),
            )
        }
    }

    fun songCredits(song: Song): List<SongArtist> {
        if (song.artists.isNotEmpty()) return song.artists
        return when (source(song.id)) {
            MusicSourceMode.Netease -> song.id.toLongOrNull()?.takeIf { it > 0 }?.let(Catalog::songCredits).orEmpty()
            MusicSourceMode.QQ -> QqMusicBackend.songCredits(song.id)
            MusicSourceMode.Kugou -> PlatformCatalog.kugouSongCredits(song.id)
            MusicSourceMode.Qishui -> QishuiMusicBackend.songCredits(song.id)
            else -> emptyList()
        }.ifEmpty {
            when {
                song.artistKey.isNotBlank() && song.artist.isNotBlank() ->
                    listOf(SongArtist(0L, song.artist.substringBefore(" / "), song.artistKey))
                song.artistId > 0L ->
                    listOf(SongArtist(song.artistId, song.artist.substringBefore(" / ").ifBlank { "歌手" }))
                else -> emptyList()
            }
        }
    }

    fun similarSongs(song: Song): List<Song> = when (source(song.id)) {
        MusicSourceMode.Netease -> song.id.toLongOrNull()?.takeIf { it > 0 }?.let(Catalog::similarSongs).orEmpty()
        MusicSourceMode.QQ -> QqMusicBackend.similarSongs(song)
        MusicSourceMode.Kugou -> PlatformCatalog.kugouSimilarSongs(song)
        MusicSourceMode.Qishui -> QishuiMusicBackend.similarSongs(song)
        else -> emptyList()
    }

    fun hasSimilarSongs(id: String): Boolean = source(id) in
        setOf(MusicSourceMode.Netease, MusicSourceMode.QQ, MusicSourceMode.Kugou, MusicSourceMode.Qishui)

    fun shareUrl(song: Song): String? = when (source(song.id)) {
        MusicSourceMode.Netease -> "https://music.163.com/song?id=${song.id}"
        MusicSourceMode.QQ -> "https://y.qq.com/n/ryqq/songDetail/${song.id.removePrefix("qq:")}"
        MusicSourceMode.Qishui -> "https://music.douyin.com/qishui/share/track?track_id=${song.id.removePrefix("qishui:")}"
        MusicSourceMode.Kugou -> song.id.split(':').getOrNull(1)?.takeIf(String::isNotBlank)
            ?.let { "https://www.kugou.com/song/#hash=$it" }
        else -> null
    }

    fun playbackUri(id: String, requireFull: Boolean = false, quality: PlaybackQuality = PlaybackQuality.Default): Uri = when {
        id.toLongOrNull()?.let { it > 0 } == true -> Catalog.playbackUri(id, requireFull, quality)
        id.startsWith("js:") -> {
            if (requireFull) throw IOException("导入音源暂不提供完整曲目下载校验")
            JsMusicSources.playbackUri(id, quality)
        }
        onlineId(id) -> PlatformCatalog.playbackUri(id, quality, requireFull)
        else -> throw IOException("曲目来源无效")
    }

    fun headers(id: String): Map<String, String> = when {
        id.startsWith("js:") -> JsMusicSources.playbackHeaders(id)
        id.startsWith("qq:") -> mapOf("Referer" to "https://y.qq.com/")
        id.startsWith("kugou:") -> mapOf("Referer" to "https://www.kugou.com/")
        id.startsWith("qishui:") -> mapOf("Referer" to "https://www.qishui.com/")
        else -> emptyMap()
    }

    fun lyrics(id: String): List<LyricLine> = when {
        id.toLongOrNull()?.let { it > 0 } == true -> Catalog.lyrics(id)
        id.startsWith("js:") -> JsMusicSources.lyrics(id)
        onlineId(id) -> PlatformCatalog.lyrics(id)
        else -> emptyList()
    }
}
