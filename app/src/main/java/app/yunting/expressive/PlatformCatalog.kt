package app.yunting.expressive

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.text.Html
import android.util.Base64
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** First-party web catalog adapters. Streams are limited to the rights granted by each service. */
internal object PlatformCatalog {
    private const val CACHE_LIMIT = 300
    private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
    private val cacheLock = Any()
    private val tracks = LinkedHashMap<String, String>()
    private var preferences: SharedPreferences? = null
    private val lrcStamp = Regex("""\[(\d+):(\d+)(?:[.:](\d{1,3}))?]""")
    private val qishuiStamp = Regex("""^\[(\d+),(\d+)]""")
    private val wordStamp = Regex("""<\d+,\d+(?:,\d+)?>""")
    private val officialQishuiHosts = setOf(
        "qishui.com", "www.qishui.com", "qishui.douyin.com", "music.douyin.com",
        "www.douyin.com", "luna.douyin.com", "beta-luna.douyin.com",
    )

    fun initialize(context: Context) {
        QqMusicBackend.initialize(context)
        QishuiMusicBackend.initialize(context)
        QqPhoneLoginBackend.initialize(context)
        QishuiPhoneLoginBackend.initialize(context)
        synchronized(cacheLock) {
            if (preferences != null) return
            preferences = context.applicationContext.getSharedPreferences("platform-catalog", Context.MODE_PRIVATE)
            runCatching {
                val rows = JSONArray(preferences?.getString("tracks", "[]"))
                for (index in 0 until minOf(rows.length(), CACHE_LIMIT)) {
                    val row = rows.optJSONObject(index) ?: continue
                    val id = row.optString("id").takeIf(String::isNotBlank) ?: continue
                    val data = row.optJSONObject("data") ?: continue
                    tracks[id] = data.toString()
                }
            }
        }
    }

    /** Original public catalog metadata for the imported-script compatibility adapter. */
    fun sourceTrack(id: String): JSONObject? = synchronized(cacheLock) {
        when {
            id.startsWith("qq:") -> QqMusicBackend.sourceTrack(id)
            id.startsWith("qishui:") -> QishuiMusicBackend.sourceTrack(id)
            else -> tracks[id]?.let { runCatching { JSONObject(it) }.getOrNull() }
        }
    }

    private fun remember(entries: List<Pair<String, JSONObject>>) {
        if (entries.isEmpty()) return
        synchronized(cacheLock) {
            entries.forEach { (id, data) ->
                tracks.remove(id)
                tracks[id] = data.toString()
            }
            while (tracks.size > CACHE_LIMIT) tracks.remove(tracks.keys.first())
            val rows = JSONArray()
            tracks.forEach { (id, data) -> rows.put(JSONObject().put("id", id).put("data", JSONObject(data))) }
            preferences?.edit()?.putString("tracks", rows.toString())?.apply()
        }
    }

    fun search(mode: MusicSourceMode, query: String): List<Song> = when (mode) {
        MusicSourceMode.QQ -> QqMusicBackend.search(query.trim())
        MusicSourceMode.Kugou -> searchKugou(query.trim())
        MusicSourceMode.Qishui -> QishuiMusicBackend.search(query.trim())
        else -> throw IOException("当前平台不由此接口提供")
    }

    fun playbackUri(id: String, quality: PlaybackQuality, requireFull: Boolean = false): Uri = when {
        id.startsWith("qq:") -> QqMusicBackend.playbackUri(id, quality, requireFull)
        id.startsWith("kugou:") -> kugouPlayback(id, quality, requireFull)
        id.startsWith("qishui:") -> QishuiMusicBackend.playbackUri(id, quality, requireFull)
        else -> throw IOException("无法识别歌曲所属平台")
    }

    fun lyrics(id: String): List<LyricLine> = when {
        id.startsWith("qq:") -> QqMusicBackend.lyrics(id)
        id.startsWith("kugou:") -> kugouLyrics(id)
        id.startsWith("qishui:") -> QishuiMusicBackend.lyrics(id)
        else -> emptyList()
    }

    private fun searchQq(query: String): List<Song> {
        if (query.isBlank()) return emptyList()
        val primary = runCatching {
            qqRpc("music.search.SearchCgiService", "DoSearchForQQMusicDesktop", JSONObject()
                .put("grp", 1).put("query", query).put("page_num", 1).put("num_per_page", 20).put("search_type", 0))
                .optJSONObject("body")?.optJSONObject("song")?.optJSONArray("list")
        }.getOrNull()
        val rows = if (primary != null && primary.length() > 0) primary else {
            val fallback = jsonGet("https://c.y.qq.com/soso/fcgi-bin/client_search_cp?w=${encode(query)}&p=1&n=20&format=json&new_json=1",
                "https://y.qq.com/")
            if (fallback.optInt("code", 0) != 0) throw IOException("QQ 音乐搜索暂时不可用，可在设置中打开官网后重试")
            fallback.optJSONObject("data")?.optJSONObject("song")?.optJSONArray("list") ?: primary ?: JSONArray()
        }
        val metadata = mutableListOf<Pair<String, JSONObject>>()
        val result = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val mid = row.optString("mid").takeIf { it.matches(Regex("[A-Za-z0-9]+")) } ?: return@mapNotNull null
            val title = plain(row.optString("title").ifBlank { row.optString("name") }).takeIf(String::isNotBlank)
                ?: return@mapNotNull null
            val album = row.optJSONObject("album")
            val albumMid = album?.optString("mid").orEmpty()
            val id = "qq:$mid"
            metadata += id to row
            Song(id, title, names(row.optJSONArray("singer")), album?.optString("title")?.ifBlank { album.optString("name") }.orEmpty(),
                cover = if (albumMid.matches(Regex("[A-Za-z0-9]+"))) "https://y.gtimg.cn/music/photo_new/T002R500x500M000$albumMid.jpg" else "")
        }.distinctBy(Song::id)
        remember(metadata)
        return result
    }

    private fun qqRpc(module: String, method: String, param: JSONObject): JSONObject {
        val cookies = platformCookie("https://y.qq.com/")
        val uin = cookie(cookies, "uin")?.removePrefix("o")?.toLongOrNull()?.toString()
            ?: cookie(cookies, "wxuin")?.toLongOrNull()?.toString() ?: "0"
        val key = cookie(cookies, "qqmusic_key") ?: cookie(cookies, "p_skey") ?: cookie(cookies, "skey").orEmpty()
        var token = 5381
        key.forEach { token += (token shl 5) + it.code }
        val webPlayback = module == "vkey.GetVkeyServer"
        val payload = JSONObject().put("comm", JSONObject().put("ct", if (webPlayback) 24 else 19).put("cv", if (webPlayback) 0 else 1859)
            .put("uin", uin).put("format", "json").put("g_tk", token and 0x7fffffff))
            .put("req", JSONObject().put("module", module).put("method", method).put("param", param))
        val response = jsonGet("https://u.y.qq.com/cgi-bin/musicu.fcg?data=${encode(payload.toString())}", "https://y.qq.com/")
        val request = response.optJSONObject("req") ?: throw IOException("QQ 音乐未返回有效数据")
        if (response.optInt("code", 0) != 0 || request.optInt("code", 0) != 0) {
            throw IOException("QQ 音乐暂时无法完成请求，请在设置中登录官方账号后重试")
        }
        return request.optJSONObject("data") ?: throw IOException("QQ 音乐返回的数据为空")
    }

    private fun qqPlayback(id: String, quality: PlaybackQuality, requireFull: Boolean): Uri {
        val mid = id.substringAfter(':').takeIf { it.matches(Regex("[A-Za-z0-9]+")) }
            ?: throw IOException("QQ 音乐歌曲编号无效")
        val raw = sourceTrack(id)
        val mediaMid = raw?.optJSONObject("file")?.optString("media_mid").orEmpty().ifBlank { mid }
        val cookies = platformCookie("https://y.qq.com/")
        val uin = cookie(cookies, "uin")?.removePrefix("o")?.toLongOrNull()?.toString()
            ?: cookie(cookies, "wxuin")?.toLongOrNull()?.toString() ?: "0"
        val guid = cookie(cookies, "pgv_pvid")?.takeIf { it.matches(Regex("[0-9]{1,20}")) }
            ?: (System.currentTimeMillis() % 10_000_000_000L).toString()
        val param = JSONObject().put("guid", guid)
            .put("songmid", JSONArray().put(mid)).put("songtype", JSONArray().put(0))
            .put("uin", uin).put("loginflag", if (uin == "0") 0 else 1).put("platform", "20")
        when (quality) {
            PlaybackQuality.High -> param.put("filename", JSONArray().put("M800$mediaMid.mp3"))
            PlaybackQuality.Lossless, PlaybackQuality.HiRes, PlaybackQuality.Master -> param.put("filename", JSONArray().put("F000$mediaMid.flac"))
            PlaybackQuality.Standard -> param.put("filename", JSONArray().put("M500$mediaMid.mp3"))
            PlaybackQuality.Default -> Unit
        }
        val data = qqRpc("vkey.GetVkeyServer", "CgiGetVkey", param)
        val item = data.optJSONArray("midurlinfo")?.optJSONObject(0)
        val path = item?.optString("purl").orEmpty()
        if (path.isBlank()) throw IOException("QQ 音乐未授予这首歌的播放地址，请先登录并确认账号播放权限")
        if (requireFull && (item?.optString("filename").orEmpty().startsWith("RS") || path.substringAfterLast('/').startsWith("RS"))) {
            throw IOException("QQ 音乐试听片段不支持下载")
        }
        if (path.startsWith("https://") || path.startsWith("http://")) return https(path)
        val servers = data.optJSONArray("sip") ?: JSONArray()
        val server = (0 until servers.length()).map { servers.optString(it) }
            .firstOrNull { it.startsWith("https://") || it.startsWith("http://") }
            ?: throw IOException("QQ 音乐未返回可用的播放服务器")
        return https(server.trimEnd('/') + "/" + path.trimStart('/'))
    }

    private fun qqLyrics(mid: String): List<LyricLine> {
        if (!mid.matches(Regex("[A-Za-z0-9]+"))) return emptyList()
        val data = jsonGet("https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=${encode(mid)}&format=json&nobase64=1", "https://y.qq.com/")
        if (data.optInt("code", 0) != 0) return emptyList()
        val original = decodeLyrics(data.optString("lyric"))
        val translated = parseLyrics(decodeLyrics(data.optString("trans"))).associate { it.timeMs to it.text }
        return parseLyrics(original).map { it.copy(translation = translated[it.timeMs].orEmpty()) }
    }

    private fun searchKugou(query: String): List<Song> {
        if (query.isBlank()) return emptyList()
        val data = jsonGet("https://songsearch.kugou.com/song_search_v2?keyword=${encode(query)}&page=1&pagesize=35&platform=WebFilter&filter=2&privilege_filter=0&iscorrection=1&format=json", "https://www.kugou.com/")
        if (data.optInt("status") != 1) throw IOException("酷狗音乐搜索暂时不可用，请在设置中登录后重试")
        val rows = data.optJSONObject("data")?.optJSONArray("lists") ?: JSONArray()
        val metadata = mutableListOf<Pair<String, JSONObject>>()
        val result = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            parseKugouSearchSong(row)?.also { metadata += it.id to row }
        }.distinctBy(Song::id)
        remember(metadata)
        return result
    }

    fun searchKugouByKind(query: String, kind: SearchKind): SearchResultPage = when (kind) {
        SearchKind.Songs -> SearchResultPage(songs = searchKugou(query))
        SearchKind.Artists -> SearchResultPage(entries = searchKugouArtists(query))
        SearchKind.Albums -> SearchResultPage(entries = searchKugouAlbums(query))
    }

    private fun searchKugouArtists(query: String): List<SearchEntry> {
        val term = query.trim()
        if (term.isBlank()) return emptyList()
        val data = jsonGet(
            "https://mobiles.kugou.com/api/v3/search/singer?keyword=${encode(term)}&page=1&pagesize=20&version=9108",
            "https://m.kugou.com/",
        )
        val rows = data.optJSONArray("data") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val sid = row.optLong("singerid").takeIf { it > 0 } ?: return@mapNotNull null
            val name = plain(row.optString("singername")).takeIf(String::isNotBlank) ?: return@mapNotNull null
            val cover = image(row.optString("imgurl"))
            SearchEntry(name, "酷狗歌手", cover, "artist/kugou:$sid")
        }.distinctBy(SearchEntry::route)
    }

    private fun searchKugouAlbums(query: String): List<SearchEntry> {
        val term = query.trim()
        if (term.isBlank()) return emptyList()
        val data = jsonGet(
            "https://mobiles.kugou.com/api/v3/search/album?keyword=${encode(term)}&page=1&pagesize=20&version=9108",
            "https://m.kugou.com/",
        )
        val rows = data.optJSONObject("data")?.optJSONArray("info") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val aid = row.optLong("albumid").takeIf { it > 0 } ?: return@mapNotNull null
            val title = plain(row.optString("albumname")).takeIf(String::isNotBlank) ?: return@mapNotNull null
            val singer = plain(row.optString("singername"))
            val count = row.optInt("songcount", -1).takeIf { it > 0 }?.let { "$it 首" }.orEmpty()
            val subtitle = listOf(singer, count).filter(String::isNotBlank).joinToString(" · ")
            SearchEntry(title, subtitle, image(row.optString("imgurl")), "album/kugou:$aid")
        }.distinctBy(SearchEntry::route)
    }

    fun kugouAlbumDetail(albumId: String): OnlineDetail {
        if (!albumId.matches(Regex("[1-9][0-9]{0,18}"))) throw IOException("酷狗专辑编号无效")
        val info = runCatching {
            jsonGet("https://mobiles.kugou.com/api/v3/album/info?albumid=$albumId&version=9108", "https://m.kugou.com/")
                .optJSONObject("data")
        }.getOrNull()
        val title = plain(info?.optString("albumname").orEmpty()).ifBlank { "专辑详情" }
        val desc = plain(info?.optString("intro").orEmpty())
        val cover = image(info?.optString("imgurl").orEmpty())
        val singerId = info?.optLong("singerid")?.takeIf { it > 0 }
        val singerName = plain(info?.optString("singername").orEmpty())
        val links = if (singerId != null && singerName.isNotBlank()) {
            listOf(DetailLink("歌手 · $singerName", "artist/kugou:$singerId"))
        } else emptyList()
        val songRows = jsonGet(
            "https://mobiles.kugou.com/api/v3/album/song?albumid=$albumId&page=1&pagesize=80&version=9108",
            "https://m.kugou.com/",
        ).optJSONObject("data")?.optJSONArray("info")
        val songs = parseKugouMobileSongs(songRows)
        return OnlineDetail(title = title, subtitle = desc, cover = cover, songs = songs, links = links)
    }

    fun kugouArtistProfile(singerId: String): ArtistProfile {
        if (!singerId.matches(Regex("[1-9][0-9]{0,18}"))) throw IOException("酷狗歌手编号无效")
        val info = runCatching {
            jsonGet("https://mobiles.kugou.com/api/v3/singer/info?singerid=$singerId&version=9108", "https://m.kugou.com/")
                .optJSONObject("data")
        }.getOrNull()
        val songsData = jsonGet(
            "https://mobiles.kugou.com/api/v3/singer/song?singerid=$singerId&page=1&pagesize=30&sorttype=2&version=9108",
            "https://m.kugou.com/",
        ).optJSONObject("data")
        val hotSongs = parseKugouMobileSongs(songsData?.optJSONArray("info"))
        val name = plain(info?.optString("singername").orEmpty()).ifBlank {
            throw IOException("无法加载酷狗歌手资料")
        }
        return ArtistProfile(
            name = name,
            cover = image(info?.optString("imgurl").orEmpty()),
            aliases = emptyList(),
            biography = plain(info?.optString("profile").orEmpty()),
            songCount = info?.optInt("songcount", -1)?.takeIf { it >= 0 },
            albumCount = info?.optInt("albumcount", -1)?.takeIf { it >= 0 },
            hotSongs = hotSongs,
        )
    }

    fun kugouArtistAlbums(singerId: String, offset: Int): ArtistAlbumPage {
        if (!singerId.matches(Regex("[1-9][0-9]{0,18}"))) throw IOException("酷狗歌手编号无效")
        val pageSize = 20
        val page = (offset / pageSize) + 1
        val data = jsonGet(
            "https://mobiles.kugou.com/api/v3/singer/album?singerid=$singerId&page=$page&pagesize=$pageSize&version=9108",
            "https://m.kugou.com/",
        ).optJSONObject("data") ?: return ArtistAlbumPage(emptyList(), null)
        val rows = data.optJSONArray("info") ?: JSONArray()
        val albums = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val aid = row.optLong("albumid").takeIf { it > 0 } ?: return@mapNotNull null
            val name = plain(row.optString("albumname")).takeIf(String::isNotBlank) ?: return@mapNotNull null
            val year = row.optString("publishtime").take(4).toIntOrNull()?.takeIf { it in 1000..9999 }
            val count = row.optInt("songcount", -1).takeIf { it > 0 }
            ArtistAlbum(aid, name, image(row.optString("imgurl")), year, count, key = "kugou:$aid")
        }.distinctBy(ArtistAlbum::key)
        val total = data.optInt("total", 0)
        val next = (offset + rows.length()).takeIf { rows.length() >= pageSize && (total <= 0 || offset + rows.length() < total) }
        return ArtistAlbumPage(albums, next)
    }

    fun kugouArtistBiography(singerId: String): ArtistBiography {
        if (!singerId.matches(Regex("[1-9][0-9]{0,18}"))) return ArtistBiography("", emptyList())
        val profile = runCatching {
            jsonGet("https://mobiles.kugou.com/api/v3/singer/info?singerid=$singerId&version=9108", "https://m.kugou.com/")
                .optJSONObject("data")?.optString("profile").orEmpty()
        }.getOrDefault("")
        return ArtistBiography(plain(profile), emptyList())
    }

    fun kugouSongDetail(id: String): Song? {
        val cached = sourceTrack(id)?.let(::parseKugouSearchSong)
        if (cached != null) return cached
        val hash = id.split(':').getOrNull(1)?.takeIf { it.matches(Regex("[A-Fa-f0-9]{32}")) } ?: return null
        val albumId = id.split(':').getOrNull(2)?.takeIf { it.toLongOrNull() != null } ?: "0"
        val info = runCatching { kugouInfo(hash, albumId) }.getOrNull() ?: return null
        val title = plain(info.optString("songName").ifBlank { info.optString("fileName").substringAfter(" - ") })
            .takeIf(String::isNotBlank) ?: return null
        val artist = plain(info.optString("singerName"))
        val singerId = info.optLong("singerId").takeIf { it > 0 }
        val artists = if (singerId != null && artist.isNotBlank()) listOf(SongArtist(0L, artist, "kugou:$singerId")) else emptyList()
        return Song(
            id = id,
            title = title,
            artist = artist,
            cover = image(info.optString("imgUrl").ifBlank { info.optString("album_img") }),
            artists = artists,
            artistKey = artists.firstOrNull()?.key.orEmpty(),
            albumKey = albumId.takeIf { it != "0" }?.let { "kugou:$it" }.orEmpty(),
        )
    }

    fun kugouSongCredits(id: String): List<SongArtist> = kugouSongDetail(id)?.artists.orEmpty()

    fun kugouCuratedCategories(): List<CuratedCategory> {
        val data = jsonGet(
            "https://mobiles.kugou.com/api/v3/tag/list?pid=0&apiver=2&plat=0",
            "https://m.kugou.com/",
        ).optJSONObject("data") ?: return emptyList()
        val rows = data.optJSONArray("info") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val tid = row.optInt("id").takeIf { it > 0 } ?: return@mapNotNull null
            val name = plain(row.optString("name")).takeIf(String::isNotBlank) ?: return@mapNotNull null
            CuratedCategory(name, image(row.optString("icon")), tid.toString())
        }.distinctBy(CuratedCategory::title)
    }

    fun kugouCuratedPlaylists(categoryKey: String, cursor: Long): CuratedPlaylistPage {
        val tid = categoryKey.toIntOrNull()?.takeIf { it >= 0 } ?: 0
        val pageSize = 24
        val page = cursor.coerceAtLeast(1L).toInt()
        val data = jsonGet(
            "https://mobiles.kugou.com/api/v3/tag/specialList?tagid=$tid&plat=0&sort=2&page=$page&pagesize=$pageSize",
            "https://m.kugou.com/",
        ).optJSONObject("data") ?: return CuratedPlaylistPage(emptyList(), null)
        val rows = data.optJSONArray("info") ?: JSONArray()
        val playlists = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val sid = row.optLong("specialid").takeIf { it > 0 } ?: return@mapNotNull null
            val title = plain(row.optString("specialname")).takeIf(String::isNotBlank) ?: return@mapNotNull null
            Playlist(
                id = -sid,
                title = title,
                size = row.optInt("songcount").coerceAtLeast(0),
                cover = image(row.optString("imgurl")),
                route = "playlist/kugou:$sid",
            )
        }.distinctBy(Playlist::route)
        val total = data.optInt("total", 0)
        val next = (page + 1L).takeIf { rows.length() >= pageSize && (total <= 0 || page * pageSize < total) }
        return CuratedPlaylistPage(playlists, next)
    }

    private fun parseKugouSearchSong(row: JSONObject): Song? {
        val hash = row.optString("FileHash").uppercase().takeIf { it.matches(Regex("[A-F0-9]{32}")) } ?: return null
        val albumId = row.optString("AlbumID").takeIf { it.toLongOrNull() != null }.orEmpty().ifBlank { "0" }
        val id = "kugou:$hash:$albumId"
        val title = plain(row.optString("SongName").ifBlank { row.optString("FileName").substringAfter(" - ") })
            .takeIf(String::isNotBlank) ?: return null
        val singersArr = row.optJSONArray("Singers")
        val singerIdsArr = row.optJSONArray("SingerId")
        val parsedArtists = if (singersArr != null && singersArr.length() > 0) {
            (0 until singersArr.length()).mapNotNull { i ->
                val s = singersArr.optJSONObject(i) ?: return@mapNotNull null
                val sid = s.optLong("id").takeIf { it > 0 } ?: return@mapNotNull null
                val sname = plain(s.optString("name")).takeIf(String::isNotBlank) ?: return@mapNotNull null
                SongArtist(0L, sname, "kugou:$sid")
            }.distinctBy(SongArtist::key)
        } else {
            val sid = singerIdsArr?.optLong(0)?.takeIf { it > 0 }
            val sname = plain(row.optString("SingerName"))
            if (sid != null && sname.isNotBlank() && "、" !in sname && " / " !in sname) {
                listOf(SongArtist(0L, sname, "kugou:$sid"))
            } else emptyList()
        }
        val artistText = parsedArtists.joinToString(" / ") { it.name }.ifBlank { plain(row.optString("SingerName")) }
        val cover = image(
            row.optJSONObject("trans_param")?.optString("union_cover").orEmpty()
                .ifBlank { row.optString("AlbumImage") }
                .ifBlank { row.optString("Image") },
        )
        return Song(
            id = id,
            title = title,
            artist = artistText,
            album = plain(row.optString("AlbumName")),
            cover = cover,
            artists = parsedArtists,
            artistKey = parsedArtists.firstOrNull()?.key.orEmpty(),
            albumKey = albumId.takeIf { it != "0" }?.let { "kugou:$it" }.orEmpty(),
        )
    }

    fun kugouRankTracks(rankId: Int = 8888): List<Song> {
        val data = jsonGet("https://m.kugou.com/rank/info/?rankid=$rankId&page=1&json=true", "https://m.kugou.com/")
        val rows = data.optJSONObject("songs")?.optJSONArray("list") ?: return emptyList()
        return parseKugouMobileSongs(rows)
    }

    fun kugouRankDetail(rankId: Int): OnlineDetail {
        val data = jsonGet("https://m.kugou.com/rank/info/?rankid=$rankId&page=1&json=true", "https://m.kugou.com/")
        val info = data.optJSONObject("info")
        val title = plain(info?.optString("rankname").orEmpty()).ifBlank { "酷狗榜单" }
        val desc = plain(info?.optString("intro").orEmpty())
        val cover = image(info?.optString("imgurl").orEmpty().ifBlank { info?.optString("banner7url").orEmpty() })
        val songs = parseKugouMobileSongs(data.optJSONObject("songs")?.optJSONArray("list"))
        return OnlineDetail(title = title, subtitle = desc, cover = cover, songs = songs)
    }

    fun kugouFeaturedPicks(): List<FeaturedPick> {
        val picks = mutableListOf<FeaturedPick>()
        runCatching {
            val data = jsonGet("https://m.kugou.com/plist/index&json=true", "https://m.kugou.com/")
            val rows = data.optJSONObject("plist")?.optJSONObject("list")?.optJSONArray("info") ?: JSONArray()
            for (index in 0 until minOf(rows.length(), 8)) {
                val row = rows.optJSONObject(index) ?: continue
                val sid = row.optInt("specialid").takeIf { it > 0 } ?: continue
                val title = plain(row.optString("specialname")).takeIf(String::isNotBlank) ?: continue
                val cover = image(row.optString("imgurl"))
                picks += FeaturedPick("playlist/kugou:$sid", title, cover)
            }
        }
        if (picks.isEmpty()) {
            runCatching {
                val data = jsonGet("https://m.kugou.com/rank/list&json=true", "https://m.kugou.com/")
                val rows = data.optJSONObject("rank")?.optJSONArray("list") ?: JSONArray()
                for (index in 0 until minOf(rows.length(), 6)) {
                    val row = rows.optJSONObject(index) ?: continue
                    val rid = row.optInt("rankid").takeIf { it > 0 } ?: continue
                    val title = plain(row.optString("rankname")).takeIf(String::isNotBlank) ?: continue
                    val cover = image(row.optString("imgurl"))
                    picks += FeaturedPick("playlist/kugou-rank:$rid", title, cover)
                }
            }
        }
        return picks.distinctBy(FeaturedPick::route)
    }

    fun kugouPlaylistDetail(specialId: String): OnlineDetail {
        if (!specialId.matches(Regex("[1-9][0-9]{0,18}"))) throw IOException("酷狗歌单编号无效")
        val data = jsonGet("https://m.kugou.com/plist/list/$specialId?json=true", "https://m.kugou.com/")
        val info = data.optJSONObject("info")?.optJSONObject("list")
        val title = plain(info?.optString("specialname").orEmpty()).ifBlank { "酷狗歌单" }
        val desc = plain(info?.optString("intro").orEmpty())
        val cover = image(info?.optString("imgurl").orEmpty())
        val rows = data.optJSONObject("list")?.optJSONObject("list")?.optJSONArray("info")
        val songs = parseKugouMobileSongs(rows)
        return OnlineDetail(title = title, subtitle = desc, cover = cover, songs = songs)
    }

    fun kugouSimilarSongs(song: Song): List<Song> {
        val keyword = song.artist.substringBefore(" / ").trim()
        val found = if (keyword.isNotBlank()) {
            runCatching { searchKugou(keyword) }.getOrDefault(emptyList()).filterNot { it.id == song.id }
        } else emptyList()
        return found.ifEmpty {
            runCatching { kugouRankTracks(8888) }.getOrDefault(emptyList()).filterNot { it.id == song.id }
        }.distinctBy(Song::id).take(15)
    }

    private fun parseKugouMobileSongs(rows: JSONArray?): List<Song> {
        if (rows == null) return emptyList()
        val metadata = mutableListOf<Pair<String, JSONObject>>()
        val result = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val hash = row.optString("hash").uppercase().takeIf { it.matches(Regex("[A-F0-9]{32}")) } ?: return@mapNotNull null
            val albumId = row.optString("album_id").takeIf { it.toLongOrNull() != null }.orEmpty().ifBlank { "0" }
            val filename = plain(row.optString("filename"))
            val parts = filename.split(" - ", limit = 2)
            val artist = if (parts.size == 2) parts[0].trim() else ""
            val title = (if (parts.size == 2) parts[1].trim() else filename).takeIf(String::isNotBlank) ?: return@mapNotNull null
            val id = "kugou:$hash:$albumId"
            val cover = image(row.optJSONObject("trans_param")?.optString("union_cover").orEmpty()
                .ifBlank { row.optString("album_sizable_cover") }.ifBlank { row.optString("imgurl") })
            val normalized = JSONObject(row.toString()).apply {
                put("FileHash", hash)
                put("AlbumID", albumId)
                if (!has("Duration") && has("duration")) put("Duration", optLong("duration"))
                if (!has("HQFileHash") && has("320hash")) put("HQFileHash", optString("320hash"))
                if (!has("SQFileHash") && has("sqhash")) put("SQFileHash", optString("sqhash"))
            }
            metadata += id to normalized
            Song(id, title, artist, plain(row.optString("remark")), cover = cover)
        }.distinctBy(Song::id)
        remember(metadata)
        return result
    }

    private fun kugouInfo(hash: String, albumId: String): JSONObject = jsonGet(
        "https://m.kugou.com/app/i/getSongInfo.php?cmd=playInfo&hash=${encode(hash)}&album_id=${encode(albumId)}", "https://www.kugou.com/")

    private fun kugouPlayback(id: String, quality: PlaybackQuality, requireFull: Boolean): Uri {
        val parts = id.split(':')
        val hash = parts.getOrNull(1)?.takeIf { it.matches(Regex("[A-Fa-f0-9]{32}")) } ?: throw IOException("酷狗音乐歌曲编号无效")
        val album = parts.getOrNull(2)?.takeIf { it.toLongOrNull() != null } ?: "0"
        val raw = sourceTrack(id)
        val preferred = when (quality) {
            PlaybackQuality.High -> raw?.optString("HQFileHash")
            PlaybackQuality.Lossless, PlaybackQuality.HiRes, PlaybackQuality.Master -> raw?.optString("SQFileHash")
            else -> null
        }?.takeIf { it.matches(Regex("[A-Fa-f0-9]{32}")) }
        val response = if (preferred != null && preferred != hash) {
            val higher = runCatching { kugouInfo(preferred, album) }.getOrNull()
            higher?.takeIf { it.optInt("status") == 1 && it.optString("url").isNotBlank() } ?: kugouInfo(hash, album)
        } else kugouInfo(hash, album)
        val url = response.optString("url")
        if (response.optInt("status") != 1 || url.isBlank()) {
            throw IOException("酷狗音乐未授予这首歌的播放地址，请先登录并确认账号播放权限")
        }
        if (requireFull) {
            val duration = raw?.optLong("Duration", 0) ?: 0
            val actual = response.optLong("timeLength", 0)
            if (actual <= 0 || (duration > 0 && actual + 2 < duration * 0.95)) throw IOException("酷狗音乐试听片段不支持下载")
        }
        return https(url)
    }

    private fun kugouLyrics(id: String): List<LyricLine> {
        val hash = id.split(':').getOrNull(1)?.takeIf { it.matches(Regex("[A-Fa-f0-9]{32}")) } ?: return emptyList()
        val data = jsonGet("https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&hash=${encode(hash)}", "https://www.kugou.com/")
        val first = data.optJSONArray("candidates")?.optJSONObject(0) ?: return emptyList()
        val lyricId = first.optString("id")
        val access = first.optString("accesskey")
        if (lyricId.isBlank() || access.isBlank()) return emptyList()
        val lyric = jsonGet("https://lyrics.kugou.com/download?ver=1&client=pc&id=${encode(lyricId)}&accesskey=${encode(access)}&fmt=lrc&charset=utf8", "https://www.kugou.com/")
        return parseLyrics(runCatching { String(Base64.decode(lyric.optString("content"), Base64.DEFAULT), Charsets.UTF_8) }.getOrDefault(""))
    }

    private fun searchQishui(query: String): List<Song> {
        if (query.isBlank()) return emptyList()
        val sharedId = qishuiTrackId(query)
        if (sharedId != null) {
            val response = qishuiDetail(sharedId)
            val track = response.optJSONObject("seo_track")?.optJSONObject("track") ?: response.optJSONObject("track")
                ?: throw IOException("汽水音乐未返回这首歌的资料")
            return listOfNotNull(qishuiSong(track)).also {
                remember(it.map { song -> song.id to track })
            }
        }
        val response = try {
            jsonGet("https://api.qishui.com/luna/search/track?q=${encode(query)}&cursor=0&count=35&device_platform=android&aid=386088&version_code=10070000", "https://www.qishui.com/")
        } catch (_: IOException) {
            throw IOException("当前汽水关键词接口不可用，请在搜索框粘贴官方歌曲分享链接或歌曲编号")
        }
        if (response.optInt("status_code", 0) != 0) throw IOException("当前汽水关键词接口不可用，请粘贴官方歌曲分享链接或歌曲编号")
        val metadata = mutableListOf<Pair<String, JSONObject>>()
        val songs = mutableListOf<Song>()
        fun collect(value: Any?, depth: Int) {
            if (depth > 9) return
            when (value) {
                is JSONObject -> {
                    if (value.has("id") && value.has("name") && value.has("artists") && value.has("duration")) {
                        qishuiSong(value)?.let { songs += it; metadata += it.id to value }
                    } else value.keys().forEach { collect(value.opt(it), depth + 1) }
                }
                is JSONArray -> for (index in 0 until value.length()) collect(value.opt(index), depth + 1)
            }
        }
        collect(response.optJSONArray("result_groups") ?: response.optJSONObject("data") ?: response, 0)
        remember(metadata)
        return songs.distinctBy(Song::id)
    }

    private fun qishuiTrackId(query: String): String? {
        if (query.matches(Regex("[0-9]{10,24}"))) return query
        val link = Regex("https://[^\\s<>\"，。]+", RegexOption.IGNORE_CASE).find(query)?.value ?: return null
        var uri = Uri.parse(link)
        if (uri.host?.lowercase() !in officialQishuiHosts) throw IOException("请使用汽水音乐官方分享链接")
        fun findId(uri: Uri): String? = uri.getQueryParameter("track_id")?.takeIf { it.matches(Regex("[0-9]{10,24}")) }
            ?: Regex("/(?:track|song)/([0-9]{10,24})(?:/|$)").find(uri.path.orEmpty())?.groupValues?.get(1)
        findId(uri)?.let { return it }
        if (!Regex("/(?:s|share|track|song)/").containsMatchIn(uri.path.orEmpty())) {
            throw IOException("请粘贴汽水歌曲的分享链接，或直接输入歌曲编号")
        }
        val page = textGet(link, "https://www.qishui.com/", redirectHosts = officialQishuiHosts)
        uri = Uri.parse(page.finalUrl)
        return findId(uri) ?: Regex("(?:track_id[=\"':\\s]+|/track/)([0-9]{10,24})").find(page.text)?.groupValues?.get(1)
            ?: throw IOException("分享链接中未找到汽水歌曲编号")
    }

    private fun qishuiDetail(trackId: String): JSONObject {
        if (!trackId.matches(Regex("[0-9]{10,24}"))) throw IOException("汽水音乐歌曲编号无效")
        return jsonGet("https://beta-luna.douyin.com/luna/h5/seo_track?track_id=$trackId&device_platform=web", "https://www.qishui.com/")
    }

    private fun qishuiSong(track: JSONObject): Song? {
        val id = track.optString("id").takeIf { it.matches(Regex("[0-9]{10,24}")) } ?: return null
        val title = track.optString("name").takeIf(String::isNotBlank) ?: return null
        val album = track.optJSONObject("album")
        return Song("qishui:$id", title, names(track.optJSONArray("artists")), album?.optString("name").orEmpty(),
            cover = qishuiImage(album?.optJSONObject("url_cover")))
    }

    private fun qishuiImage(value: JSONObject?): String {
        if (value == null) return ""
        val urls = value.optJSONArray("urls") ?: return ""
        val base = (0 until urls.length()).map { urls.optString(it) }.firstOrNull { it.startsWith("https://") } ?: return ""
        val uri = value.optString("uri")
        if (!base.endsWith("/img/") || uri.isBlank()) return image(base)
        val template = value.optString("template_prefix").ifBlank { "tplv-b829550vbb" }
        return image("$base$uri~$template:400:400.jpg")
    }

    private fun qishuiPlayback(id: String, quality: PlaybackQuality, requireFull: Boolean): Uri {
        val response = qishuiDetail(id.substringAfter(':'))
        val player = response.optJSONObject("track_player") ?: throw IOException("汽水音乐未返回可播放内容")
        val track = response.optJSONObject("seo_track")?.optJSONObject("track") ?: response.optJSONObject("track")
        val infoUrl = player.optString("url_player_info")
        val streams = if (infoUrl.isNotBlank()) {
            val uri = Uri.parse(infoUrl)
            if (uri.scheme != "https" || uri.host != "vod-luna.douyin.com") throw IOException("汽水播放信息地址无效")
            jsonGet(infoUrl, "https://www.qishui.com/").optJSONObject("Result")?.optJSONObject("Data")?.optJSONArray("PlayInfoList")
        } else null
        if (streams != null) {
            val candidates = (0 until streams.length()).mapNotNull { streams.optJSONObject(it) }
                .filter { it.optString("EncryptionMethod").isBlank() && it.optString("MainPlayUrl").isNotBlank() }
                .sortedBy { it.optLong("Bitrate") }
            val chosen = when (quality) {
                PlaybackQuality.Default, PlaybackQuality.Standard -> candidates.firstOrNull()
                else -> candidates.lastOrNull()
            }
            if (chosen != null) {
                if (requireFull) {
                    val full = (track?.optLong("duration", 0) ?: 0) / 1000.0
                    val actual = chosen.optDouble("Duration", 0.0)
                    if (full <= 0 || actual <= 0 || actual + 2 < full * 0.95) throw IOException("汽水音乐试听片段不支持下载")
                }
                return https(chosen.optString("MainPlayUrl"))
            }
        }
        throw IOException("汽水音乐暂未授予可直接播放的音频，请在官方页面确认账号权限，或使用你导入的 JS 音源")
    }

    internal fun parseLyrics(value: String): List<LyricLine> = value.lineSequence().flatMap { row ->
        val qishui = qishuiStamp.find(row)
        if (qishui != null) {
            val text = wordStamp.replace(row.substring(qishui.range.last + 1), "").trim()
            if (text.isBlank()) emptySequence() else sequenceOf(LyricLine(qishui.groupValues[1].toLong(), text))
        } else {
            val times = lrcStamp.findAll(row).toList()
            val text = times.lastOrNull()?.let { row.substring(it.range.last + 1).trim() }.orEmpty()
            if (text.isBlank()) emptySequence() else times.asSequence().map {
                val (minute, second, fraction) = it.destructured
                LyricLine((minute.toLong() * 60 + second.toLong()) * 1000 + fraction.padEnd(3, '0').toLong(), text)
            }
        }
    }.distinctBy { it.timeMs }.sortedBy { it.timeMs }.toList()

    private fun decodeLyrics(value: String): String {
        // Decode entities per line: HTML whitespace folding must not merge separate LRC timestamps.
        val decoded = value.lineSequence().joinToString("\n") { plain(it) }
        if (decoded.contains('[') || decoded.isBlank()) return decoded
        return runCatching { String(Base64.decode(decoded, Base64.DEFAULT), Charsets.UTF_8) }.getOrDefault(decoded)
    }

    private fun names(rows: JSONArray?): String = (0 until (rows?.length() ?: 0))
        .mapNotNull { rows?.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank) }.distinct().joinToString(" / ")

    private fun plain(value: String): String = Html.fromHtml(value, Html.FROM_HTML_MODE_LEGACY).toString().trim()
    private fun image(value: String): String = runCatching { https(value.replace("{size}", "400")).toString() }.getOrDefault("")
    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")
    private fun cookie(value: String, key: String): String? = value.split(';').map(String::trim)
        .firstOrNull { it.startsWith("$key=") }?.substringAfter('=')?.takeIf(String::isNotBlank)

    private fun platformCookie(url: String): String = runCatching { CookieManager.getInstance().getCookie(url).orEmpty() }.getOrDefault("")

    private fun https(value: String): Uri {
        val normalized = if (value.startsWith("http://")) "https://" + value.removePrefix("http://") else value
        val uri = Uri.parse(normalized)
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) throw IOException("平台没有返回有效的 HTTPS 地址")
        return uri
    }

    private fun jsonGet(url: String, referer: String): JSONObject {
        var text = textGet(url, referer).text.trim()
        if (text.isBlank()) throw IOException("平台未返回数据，请在设置中登录官方账号或稍后重试")
        if (!text.startsWith('{')) {
            val start = text.indexOf('(')
            val end = text.lastIndexOf(')')
            if (start > 0 && end > start && text.substring(0, start).matches(Regex("[A-Za-z_$][A-Za-z0-9_$.]*"))) text = text.substring(start + 1, end)
        }
        return try { JSONObject(text) } catch (_: Exception) { throw IOException("平台响应不是有效的音乐数据") }
    }

    private data class Response(val finalUrl: String, val text: String)

    private fun textGet(url: String, referer: String, redirectHosts: Set<String>? = null): Response {
        var target = url
        repeat(6) {
            val parsed = https(target)
            if (redirectHosts != null && parsed.host?.lowercase() !in redirectHosts) throw IOException("分享链接跳转到了非官方地址")
            val connection = URL(parsed.toString()).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 12_000
                connection.readTimeout = 20_000
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36")
                connection.setRequestProperty("Referer", referer)
                connection.setRequestProperty("Accept", "application/json,text/html;q=0.8,*/*;q=0.5")
                // Only use the selected service's first-party cookies; never share the NetEase session.
                val host = parsed.host.orEmpty().lowercase()
                val cookies = when {
                    host == "qq.com" || host.endsWith(".qq.com") -> platformCookie(parsed.toString()).ifBlank { platformCookie("https://y.qq.com/") }
                    host == "kugou.com" || host.endsWith(".kugou.com") -> platformCookie(parsed.toString()).ifBlank { platformCookie("https://www.kugou.com/") }
                    host == "api.qishui.com" -> platformCookie(parsed.toString()).ifBlank { platformCookie("https://www.qishui.com/") }
                    else -> ""
                }
                if (cookies.isNotBlank()) connection.setRequestProperty("Cookie", cookies)
                val status = connection.responseCode
                if (status in setOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location") ?: throw IOException("官方链接缺少跳转地址")
                    target = URL(URL(parsed.toString()), location).toString()
                    return@repeat
                }
                if (status !in 200..299) throw IOException("音乐平台暂时不可用（HTTP $status）")
                val bytes = connection.inputStream.use { stream ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        if (output.size() + count > MAX_RESPONSE_BYTES) throw IOException("音乐平台返回的数据过大")
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
                return Response(parsed.toString(), String(bytes, Charsets.UTF_8))
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("分享链接跳转次数过多")
    }
}
