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
import java.security.SecureRandom

/** First-party QQ web requests. Music authorization is independent of the QQ website session. */
internal object QqMusicBackend {
    private const val ROOT = "https://y.qq.com/"
    private const val GATEWAY = "https://u.y.qq.com/cgi-bin/musicu.fcg"
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val CACHE_SIZE = 300
    private val lock = Any()
    private val tracks = LinkedHashMap<String, String>()
    private var preferences: SharedPreferences? = null
    private val apiHosts = setOf("u.y.qq.com", "c.y.qq.com", "c6.y.qq.com", "y.qq.com", "i.y.qq.com")
    private val desktopAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

    fun initialize(context: Context) = synchronized(lock) {
        if (preferences != null) return@synchronized
        val app = context.applicationContext
        val prefs = app.getSharedPreferences("qq-music-backend", Context.MODE_PRIVATE)
        preferences = prefs
        fun restore(value: String?) {
            runCatching {
                val data = JSONArray(value ?: "[]")
                for (index in 0 until data.length()) {
                    val row = data.optJSONObject(index) ?: continue
                    val id = row.optString("id")
                    val raw = row.optJSONObject("data") ?: continue
                    if (id.startsWith("qq:")) tracks[id] = raw.toString()
                }
            }
        }
        restore(app.getSharedPreferences("platform-catalog", Context.MODE_PRIVATE).getString("tracks", null))
        restore(prefs.getString("tracks", null))
        while (tracks.size > CACHE_SIZE) tracks.remove(tracks.keys.first())
    }

    fun loginUrl(): String = "https://y.qq.com/n/ryqq/profile"
    fun desktopLogin(): Boolean = true

    fun sourceTrack(id: String): JSONObject? = synchronized(lock) {
        tracks[id]?.let { runCatching { JSONObject(it) }.getOrNull() }
    }

    private fun remember(entries: List<Pair<String, JSONObject>>) = synchronized(lock) {
        entries.forEach { (id, raw) -> tracks.remove(id); tracks[id] = raw.toString() }
        while (tracks.size > CACHE_SIZE) tracks.remove(tracks.keys.first())
        val saved = JSONArray()
        tracks.forEach { (id, raw) -> saved.put(JSONObject().put("id", id).put("data", JSONObject(raw))) }
        preferences?.edit()?.putString("tracks", saved.toString())?.apply()
    }

    /** The returned status never includes tickets, cookies, user IDs or raw server responses. */
    fun accountStatus(): JSONObject {
        val auth = credential()
        if (!auth.musicReady) return status(false, false, "", if (auth.browserReady)
            "检测到 QQ 网页会话信息，但尚未获得音乐播放授权，请在官方页面完成音乐账号登录"
            else "尚未登录 QQ 音乐，请在官方页面完成授权")
        return try {
            val data = rpc("music.UserInfo.userInfoServer", "GetLoginUserInfo", JSONObject(), auth, desktop = true)
            if (data.has("code") && data.optInt("code") != 0) {
                status(false, false, "", "QQ 音乐登录已失效，请重新在官方页面授权")
            } else if (!verifiedProfile(data, auth.uid)) {
                status(false, false, "", "服务器尚未确认 QQ 音乐登录，请完成授权后重试")
            } else {
                status(
                    true, true,
                    profileName(data).ifBlank { "QQ 音乐账号" },
                    "QQ 音乐登录已由服务器确认",
                    profileAvatar(data),
                )
            }
        } catch (error: QqError) {
            status(false, false, "", if (error.code in setOf(1000, 104400, 104401, 104003))
                "QQ 音乐登录或播放票据已失效，请重新授权" else "暂时无法确认 QQ 音乐登录，请稍后重试")
        } catch (_: IOException) { status(false, false, "", "暂时无法连接 QQ 音乐，登录状态尚未验证") }
    }

    private fun status(loggedIn: Boolean, verified: Boolean, name: String, message: String, avatar: String = "") = JSONObject()
        .put("loggedIn", loggedIn).put("verified", verified).put("name", name)
        .put("avatar", avatar).put("message", message)

    /** GetLoginUserInfo can return only portals/banners; those do not identify a signed-in user. */
    private fun verifiedProfile(data: JSONObject, expectedUid: String): Boolean {
        if (listOf("code", "result", "error_code").any { data.has(it) && data.optInt(it) != 0 }) return false
        val profile = data.optJSONObject("profile") ?: data.optJSONObject("data")?.optJSONObject("profile") ?: data
        val info = profile.optJSONObject("info") ?: profile.optJSONObject("userInfo") ?: profile.optJSONObject("userinfo")
        val ids = listOfNotNull(profile, info).flatMap { row ->
            listOf("str_musicid", "musicid", "uin", "uid").map { row.optString(it) }
        }.filter { it.toLongOrNull()?.let { value -> value > 0 } == true }
        if (ids.isNotEmpty()) return expectedUid in ids
        if (info == null) return false
        val name = profileName(info)
        val avatar = info.optString("logo").let { runCatching { Uri.parse(it) }.getOrNull() }
        return (name.isNotBlank() && name !in setOf("未登录", "游客")) ||
            (avatar?.scheme == "https" && avatar.host?.let { it == "y.qq.com" || it.endsWith(".y.qq.com") || it.endsWith(".qq.com") } == true)
    }

    internal fun inspectProfile(data: JSONObject, expectedUid: String): JSONObject = JSONObject()
        .put("verified", verifiedProfile(data, expectedUid)).put("name", profileName(data))

    private fun profileName(root: JSONObject): String {
        fun read(value: Any?, depth: Int): String {
            if (depth > 5) return ""
            if (value is JSONObject) {
                for (key in listOf("nickname", "nickName", "nick", "name")) {
                    (value.opt(key) as? String)?.takeIf(String::isNotBlank)?.let { return it.take(80) }
                }
                for (key in listOf("data", "userInfo", "userinfo", "baseInfo", "profile", "info")) {
                    read(value.opt(key), depth + 1).takeIf(String::isNotBlank)?.let { return it }
                }
            }
            return ""
        }
        return read(root, 0)
    }

    private fun profileAvatar(root: JSONObject): String {
        fun read(value: Any?, depth: Int): String {
            if (depth > 5) return ""
            if (value is JSONObject) {
                for (key in listOf("logo", "headurl", "headUrl", "avatar", "avatarUrl", "pic", "picurl")) {
                    val raw = value.opt(key) as? String ?: continue
                    val normalized = httpsOrEmpty(raw)
                    if (normalized.isNotBlank()) return normalized
                }
                for (key in listOf("data", "userInfo", "userinfo", "baseInfo", "profile", "info")) {
                    read(value.opt(key), depth + 1).takeIf(String::isNotBlank)?.let { return it }
                }
            }
            return ""
        }
        return read(root, 0)
    }

    fun curatedCategories(): List<CuratedCategory> {
        val data = get(
            "https://c.y.qq.com/splcloud/fcgi-bin/fcg_get_diss_tag_conf.fcg?format=json&inCharset=utf8&outCharset=utf-8",
            credential(),
        ).optJSONObject("data") ?: return emptyList()
        val groups = data.optJSONArray("categories") ?: return emptyList()
        val result = mutableListOf<CuratedCategory>()
        for (g in 0 until groups.length()) {
            val items = groups.optJSONObject(g)?.optJSONArray("items") ?: continue
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val id = item.optInt("categoryId").takeIf { it > 0 } ?: continue
                val name = plain(item.optString("categoryName")).takeIf { it.isNotBlank() && it != "全部" } ?: continue
                result += CuratedCategory(name, "", id.toString())
            }
        }
        return result.distinctBy(CuratedCategory::title).take(24)
    }

    fun curatedPlaylists(categoryKey: String, offset: Long): CuratedPlaylistPage {
        val catId = categoryKey.toIntOrNull()?.takeIf { it > 0 } ?: 10000000
        val start = offset.coerceAtLeast(0L).toInt()
        val pageSize = 24
        val data = get(
            "https://c.y.qq.com/splcloud/fcgi-bin/fcg_get_diss_by_tag.fcg?platform=yqq&categoryId=$catId&sortId=5&sin=$start&ein=${start + pageSize - 1}&format=json&inCharset=utf8&outCharset=utf-8",
            credential(),
        ).optJSONObject("data") ?: return CuratedPlaylistPage(emptyList(), null)
        val rows = data.optJSONArray("list") ?: JSONArray()
        val playlists = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val dissid = row.optString("dissid").takeIf { it.matches(Regex("[1-9][0-9]*")) } ?: return@mapNotNull null
            val title = plain(row.optString("dissname")).takeIf(String::isNotBlank) ?: return@mapNotNull null
            Playlist(
                id = -(dissid.toLongOrNull() ?: (index + 1L)),
                title = title,
                size = row.optInt("songnum").coerceAtLeast(0),
                cover = httpsOrEmpty(row.optString("imgurl")),
                route = "playlist/qq:$dissid",
            )
        }.distinctBy(Playlist::route)
        val total = data.optInt("sum", 0)
        val next = (start + rows.length()).toLong().takeIf { rows.length() >= pageSize && (total <= 0 || start + rows.length() < total) }
        return CuratedPlaylistPage(playlists, next)
    }

    fun search(query: String): List<Song> {
        val term = query.trim().take(500)
        if (term.isEmpty()) return emptyList()
        val auth = credential()
        val direct = runCatching {
            rpc("music.search.SearchCgiService", "DoSearchForQQMusicDesktop", JSONObject()
                .put("grp", 1).put("query", term).put("page_num", 1).put("num_per_page", 20).put("search_type", 0),
                auth, desktop = true).optJSONObject("body")?.optJSONObject("song")?.optJSONArray("list")
        }.getOrNull()
        val legacy = if (direct == null || direct.length() == 0) runCatching {
            val fallback = get("https://c.y.qq.com/soso/fcgi-bin/client_search_cp?w=${encode(term)}&p=1&n=20&format=json&new_json=1", auth)
            if (fallback.optInt("code", -1) == 0) fallback.optJSONObject("data")?.optJSONObject("song")?.optJSONArray("list") else null
        }.getOrNull() else null
        val rows = listOfNotNull(direct, legacy).firstOrNull { it.length() > 0 } ?: run {
            val quick = runCatching { get("https://c.y.qq.com/splcloud/fcgi-bin/smartbox_new.fcg?key=${encode(term)}", auth) }.getOrNull()
            if (quick?.optInt("code", -1) == 0) {
                quick.optJSONObject("data")?.optJSONObject("song")?.optJSONArray("itemlist") ?: JSONArray()
            } else direct ?: legacy ?: throw IOException("QQ 音乐搜索暂时不可用，请检查网络或登录状态后重试")
        }
        val saved = mutableListOf<Pair<String, JSONObject>>()
        val songs = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            parseSongRow(row)?.also { saved += it.id to row }
        }.distinctBy(Song::id)
        remember(saved)
        return songs
    }

    fun search(query: String, kind: SearchKind): SearchResultPage = when (kind) {
        SearchKind.Songs -> SearchResultPage(songs = search(query))
        SearchKind.Artists -> SearchResultPage(entries = searchArtists(query))
        SearchKind.Albums -> SearchResultPage(entries = searchAlbums(query))
    }

    private fun searchArtists(query: String): List<SearchEntry> {
        val term = query.trim().take(500)
        if (term.isEmpty()) return emptyList()
        val rows = rpc(
            "music.search.SearchCgiService", "DoSearchForQQMusicDesktop",
            JSONObject().put("grp", 1).put("query", term).put("page_num", 1).put("num_per_page", 20).put("search_type", 1),
            credential(), desktop = true,
        ).optJSONObject("body")?.optJSONObject("singer")?.optJSONArray("list") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val mid = string(row, "singerMID", "singer_mid", "mid").takeIf(::validMid) ?: return@mapNotNull null
            val name = plain(string(row, "singerName", "singer_name", "name")).takeIf(String::isNotBlank) ?: return@mapNotNull null
            val songCount = row.optInt("songNum", -1).takeIf { it > 0 }
            val albumCount = row.optInt("albumNum", -1).takeIf { it > 0 }
            val subtitle = listOfNotNull(songCount?.let { "$it 首歌曲" }, albumCount?.let { "$it 张专辑" }).joinToString(" · ")
            val pic = httpsOrEmpty(string(row, "singerPic"))
                .ifBlank { "https://y.gtimg.cn/music/photo_new/T001R300x300M000$mid.jpg" }
            SearchEntry(name, subtitle, pic, "artist/qq:$mid")
        }.distinctBy(SearchEntry::route)
    }

    private fun searchAlbums(query: String): List<SearchEntry> {
        val term = query.trim().take(500)
        if (term.isEmpty()) return emptyList()
        val rows = rpc(
            "music.search.SearchCgiService", "DoSearchForQQMusicDesktop",
            JSONObject().put("grp", 1).put("query", term).put("page_num", 1).put("num_per_page", 20).put("search_type", 2),
            credential(), desktop = true,
        ).optJSONObject("body")?.optJSONObject("album")?.optJSONArray("list") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val mid = string(row, "albumMID", "album_mid", "mid").takeIf(::validMid) ?: return@mapNotNull null
            val title = plain(string(row, "albumName", "album_name", "name")).takeIf(String::isNotBlank) ?: return@mapNotNull null
            val singer = plain(string(row, "singerName", "singer_name"))
            val date = string(row, "publicTime")
            val subtitle = listOf(singer, date).filter(String::isNotBlank).joinToString(" · ")
            val pic = httpsOrEmpty(string(row, "albumPic"))
                .ifBlank { "https://y.gtimg.cn/music/photo_new/T002R500x500M000$mid.jpg" }
            SearchEntry(title, subtitle, pic, "album/qq:$mid")
        }.distinctBy(SearchEntry::route)
    }

    fun toplistTracks(topId: Int, limit: Int = 30): List<Song> {
        val data = rpc(
            "musicToplist.ToplistInfoServer", "GetDetail",
            JSONObject().put("topId", topId).put("offset", 0).put("num", limit).put("period", ""),
            credential(), desktop = true,
        )
        val rows = data.optJSONArray("songInfoList") ?: return emptyList()
        val saved = mutableListOf<Pair<String, JSONObject>>()
        val songs = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            parseSongRow(row)?.also { saved += it.id to row }
        }.distinctBy(Song::id)
        remember(saved)
        return songs
    }

    fun toplistDetail(topId: Int): OnlineDetail {
        val data = rpc(
            "musicToplist.ToplistInfoServer", "GetDetail",
            JSONObject().put("topId", topId).put("offset", 0).put("num", 50).put("period", ""),
            credential(), desktop = true,
        )
        val info = data.optJSONObject("data")
        val title = plain(info?.optString("title").orEmpty()).ifBlank { "QQ 音乐榜单" }
        val desc = plain(info?.optString("intro").orEmpty().ifBlank { info?.optString("titleDetail").orEmpty() })
        val cover = httpsOrEmpty(info?.optString("frontPicUrl").orEmpty().ifBlank { info?.optString("headPicUrl").orEmpty() })
        val rows = data.optJSONArray("songInfoList") ?: JSONArray()
        val saved = mutableListOf<Pair<String, JSONObject>>()
        val songs = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            parseSongRow(row)?.also { saved += it.id to row }
        }.distinctBy(Song::id)
        remember(saved)
        return OnlineDetail(title = title, subtitle = desc, cover = cover, songs = songs)
    }

    fun featuredToplists(): List<FeaturedPick> {
        val data = rpc("musicToplist.ToplistInfoServer", "GetAll", JSONObject(), credential(), desktop = true)
        val groups = data.optJSONArray("group") ?: return emptyList()
        val picks = mutableListOf<FeaturedPick>()
        for (g in 0 until groups.length()) {
            val tops = groups.optJSONObject(g)?.optJSONArray("toplist") ?: continue
            for (i in 0 until tops.length()) {
                val top = tops.optJSONObject(i) ?: continue
                val topId = top.optInt("topId").takeIf { it > 0 && it != 201 } ?: continue
                val title = plain(top.optString("title")).takeIf(String::isNotBlank) ?: continue
                val cover = httpsOrEmpty(top.optString("frontPicUrl").ifBlank { top.optString("headPicUrl") })
                picks += FeaturedPick("playlist/qq-top:$topId", title, cover)
            }
        }
        return picks.distinctBy(FeaturedPick::route).take(8)
    }

    fun userPlaylists(): List<Playlist> {
        val auth = credential()
        if (!auth.musicReady) return emptyList()
        val data = get(
            "https://c.y.qq.com/rsc/fcgi-bin/fcg_get_profile_homepage.fcg?format=json&cid=205360838&reqfrom=1&userid=${encode(auth.uid)}",
            auth,
        ).optJSONObject("data") ?: return emptyList()
        val result = mutableListOf<Playlist>()
        val mymusic = data.optJSONArray("mymusic")
        for (index in 0 until (mymusic?.length() ?: 0)) {
            val row = mymusic?.optJSONObject(index) ?: continue
            val dissid = row.optString("id").takeIf { it.matches(Regex("[1-9][0-9]*")) } ?: continue
            val title = plain(row.optString("title")).ifBlank { "我喜欢" }
            val count = row.optString("num0").toIntOrNull() ?: row.optInt("songnum", 0)
            result += Playlist(
                id = -(dissid.toLongOrNull() ?: (index + 1L)),
                title = title,
                size = count,
                cover = httpsOrEmpty(row.optString("laypic").ifBlank { row.optString("picurl") }),
                route = "playlist/qq:$dissid",
            )
        }
        val mydiss = data.optJSONObject("mydiss")?.optJSONArray("list")
        for (index in 0 until (mydiss?.length() ?: 0)) {
            val row = mydiss?.optJSONObject(index) ?: continue
            val dissid = row.optString("dissid").takeIf { it.matches(Regex("[1-9][0-9]*")) } ?: continue
            val title = plain(row.optString("title")).takeIf(String::isNotBlank) ?: continue
            val count = Regex("\\d+").find(row.optString("subtitle"))?.value?.toIntOrNull() ?: 0
            result += Playlist(
                id = -(dissid.toLongOrNull() ?: (1000L + index)),
                title = title,
                size = count,
                cover = httpsOrEmpty(row.optString("picurl")),
                route = "playlist/qq:$dissid",
            )
        }
        return result.distinctBy(Playlist::route)
    }

    fun playlistDetail(disstid: String): OnlineDetail {
        if (!disstid.matches(Regex("[1-9][0-9]{0,24}"))) throw IOException("QQ 音乐歌单编号无效")
        val auth = credential()
        val cd = get(
            "https://c.y.qq.com/qzone/fcgi-bin/fcg_ucc_getcdinfo_byids_cp.fcg?type=1&json=1&utf8=1&onlysong=0&new_format=1&disstid=$disstid&format=json",
            auth,
        ).optJSONArray("cdlist")?.optJSONObject(0) ?: throw IOException("无法加载 QQ 音乐歌单")
        val title = plain(cd.optString("dissname")).ifBlank { "QQ 音乐歌单" }
        val desc = plain(cd.optString("desc"))
        val cover = httpsOrEmpty(cd.optString("logo"))
        val rows = cd.optJSONArray("songlist") ?: JSONArray()
        val saved = mutableListOf<Pair<String, JSONObject>>()
        val songs = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            parseSongRow(row)?.also { saved += it.id to row }
        }.distinctBy(Song::id)
        remember(saved)
        return OnlineDetail(title = title, subtitle = desc, cover = cover, songs = songs)
    }

    fun albumDetail(albumMid: String): OnlineDetail {
        if (!validMid(albumMid)) throw IOException("QQ 音乐专辑编号无效")
        val auth = credential()
        val detail = runCatching {
            rpc("music.musichallAlbum.AlbumInfoServer", "GetAlbumDetail", JSONObject().put("albumMid", albumMid), auth, desktop = true)
        }.getOrNull()
        val basic = detail?.optJSONObject("basicInfo")
        val title = plain(basic?.optString("albumName").orEmpty()).ifBlank { "专辑详情" }
        val desc = plain(basic?.optString("desc").orEmpty())
        val cover = "https://y.gtimg.cn/music/photo_new/T002R500x500M000$albumMid.jpg"
        val singers = detail?.optJSONObject("singer")?.optJSONArray("singerList")
        val links = (0 until (singers?.length() ?: 0)).mapNotNull { index ->
            val row = singers?.optJSONObject(index) ?: return@mapNotNull null
            val mid = string(row, "mid", "singerMid").takeIf(::validMid) ?: return@mapNotNull null
            val name = plain(string(row, "name", "singerName")).takeIf(String::isNotBlank) ?: return@mapNotNull null
            DetailLink("歌手 · $name", "artist/qq:$mid")
        }.distinctBy(DetailLink::route)
        val songRows = rpc(
            "music.musichallAlbum.AlbumSongList", "GetAlbumSongList",
            JSONObject().put("albumMid", albumMid).put("begin", 0).put("num", 80).put("order", 2),
            auth, desktop = true,
        ).optJSONArray("songList") ?: JSONArray()
        val saved = mutableListOf<Pair<String, JSONObject>>()
        val songs = (0 until songRows.length()).mapNotNull { index ->
            val info = songRows.optJSONObject(index)?.optJSONObject("songInfo") ?: return@mapNotNull null
            parseSongRow(info)?.also { saved += it.id to info }
        }.distinctBy(Song::id)
        remember(saved)
        return OnlineDetail(title = title, subtitle = desc, cover = cover, songs = songs, links = links)
    }

    fun artistProfile(singerMid: String): ArtistProfile {
        if (!validMid(singerMid)) throw IOException("QQ 音乐歌手编号无效")
        val auth = credential()
        val detail = runCatching {
            rpc(
                "music.musichallSinger.SingerInfoInter", "GetSingerDetail",
                JSONObject().put("singer_mids", JSONArray().put(singerMid)).put("ex_singer", 1).put("wiki_singer", 1).put("pic", 1),
                auth, desktop = true,
            ).optJSONArray("singer_list")?.optJSONObject(0)
        }.getOrNull()
        val basic = detail?.optJSONObject("basic_info")
        val ex = detail?.optJSONObject("ex_info")
        val pic = httpsOrEmpty(detail?.optJSONObject("pic")?.optString("pic").orEmpty())
            .ifBlank { "https://y.gtimg.cn/music/photo_new/T001R300x300M000$singerMid.jpg" }
        val songsData = rpc(
            "musichall.song_list_server", "GetSingerSongList",
            JSONObject().put("singerMid", singerMid).put("begin", 0).put("num", 30).put("order", 1),
            auth, desktop = true,
        )
        val rows = songsData.optJSONArray("songList") ?: JSONArray()
        val saved = mutableListOf<Pair<String, JSONObject>>()
        val hotSongs = (0 until rows.length()).mapNotNull { index ->
            val info = rows.optJSONObject(index)?.optJSONObject("songInfo") ?: return@mapNotNull null
            parseSongRow(info)?.also { saved += it.id to info }
        }.distinctBy(Song::id)
        remember(saved)
        val name = plain(basic?.optString("name").orEmpty())
            .ifBlank { hotSongs.firstOrNull()?.artists?.firstOrNull { it.key == "qq:$singerMid" }?.name.orEmpty() }
            .ifBlank { throw IOException("无法加载歌手资料") }
        val foreign = plain(ex?.optString("foreign_name").orEmpty())
        val aliases = listOf(foreign).filter { it.isNotBlank() && it != name }
        val desc = plain(ex?.optString("desc").orEmpty())
        val songTotal = songsData.optInt("totalNum", -1).takeIf { it >= 0 }
        return ArtistProfile(
            name = name, cover = pic, aliases = aliases, biography = desc,
            songCount = songTotal, albumCount = null, hotSongs = hotSongs,
        )
    }

    fun artistAlbums(singerMid: String, offset: Int): ArtistAlbumPage {
        if (!validMid(singerMid)) throw IOException("QQ 音乐歌手编号无效")
        val pageSize = 20
        val data = rpc(
            "music.musichallAlbum.AlbumListServer", "GetAlbumList",
            JSONObject().put("singerMid", singerMid).put("begin", offset).put("num", pageSize).put("order", 0),
            credential(), desktop = true,
        )
        val rows = data.optJSONArray("albumList") ?: JSONArray()
        val albums = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val mid = string(row, "albumMid", "album_mid").takeIf(::validMid) ?: return@mapNotNull null
            val name = plain(string(row, "albumName", "album_name")).takeIf(String::isNotBlank) ?: return@mapNotNull null
            val year = row.optString("publishDate").take(4).toIntOrNull()?.takeIf { it in 1000..9999 }
            val count = row.optInt("totalNum", -1).takeIf { it > 0 }
            ArtistAlbum(
                id = row.optLong("albumID").coerceAtLeast(0L),
                name = name,
                cover = "https://y.gtimg.cn/music/photo_new/T002R500x500M000$mid.jpg",
                year = year,
                songCount = count,
                key = "qq:$mid",
            )
        }.distinctBy(ArtistAlbum::key)
        val total = data.optInt("total", 0)
        val next = (offset + rows.length()).takeIf { rows.length() >= pageSize && (total <= 0 || offset + rows.length() < total) }
        return ArtistAlbumPage(albums, next)
    }

    fun artistBiography(singerMid: String): ArtistBiography {
        if (!validMid(singerMid)) return ArtistBiography("", emptyList())
        val detail = runCatching {
            rpc(
                "music.musichallSinger.SingerInfoInter", "GetSingerDetail",
                JSONObject().put("singer_mids", JSONArray().put(singerMid)).put("ex_singer", 1).put("wiki_singer", 1),
                credential(), desktop = true,
            ).optJSONArray("singer_list")?.optJSONObject(0)
        }.getOrNull() ?: return ArtistBiography("", emptyList())
        val exDesc = plain(detail.optJSONObject("ex_info")?.optString("desc").orEmpty())
        val wikiRaw = detail.optString("wiki")
        val wikiDesc = Regex("<desc><!\\[CDATA\\[(.*?)]]></desc>", RegexOption.DOT_MATCHES_ALL)
            .find(wikiRaw)?.groupValues?.get(1)?.trim().orEmpty()
        return ArtistBiography(wikiDesc.ifBlank { exDesc }, emptyList())
    }

    fun songDetail(id: String): Song? {
        val mid = id.removePrefix("qq:").takeIf(::validMid) ?: return null
        val cached = sourceTrack(id)?.let(::parseSongRow)
        if (cached != null && cached.artists.isNotEmpty() && cached.albumKey.isNotBlank()) return cached
        val detail = runCatching {
            rpc("music.pf_song_detail_svr", "get_song_detail_yqq", JSONObject().put("song_mid", mid), credential())
        }.getOrNull()
        val info = detail?.optJSONObject("track_info") ?: detail?.optJSONObject("songinfo")
        if (info != null) {
            remember(listOf(id to info))
            parseSongRow(info)?.let { return it }
        }
        return cached
    }

    fun songCredits(id: String): List<SongArtist> = songDetail(id)?.artists.orEmpty()

    fun similarSongs(song: Song): List<Song> {
        val detail = songDetail(song.id) ?: song
        val singerMid = (detail.artists.firstOrNull()?.key ?: detail.artistKey).removePrefix("qq:").takeIf(::validMid)
        val candidates = if (singerMid != null) {
            runCatching { artistProfile(singerMid).hotSongs }.getOrDefault(emptyList())
        } else emptyList()
        val list = candidates.filterNot { it.id == song.id }.ifEmpty {
            runCatching { toplistTracks(26, 20) }.getOrDefault(emptyList()).filterNot { it.id == song.id }
        }
        return list.distinctBy(Song::id).take(15)
    }

    fun comments(id: String, limit: Int, cursor: String? = null): SourceSongComments {
        val mid = id.removePrefix("qq:").takeIf(::validMid) ?: throw IOException("QQ 音乐歌曲编号无效")
        val auth = credential()
        val numericId = resolveNumericSongId(id, mid, auth) ?: throw IOException("无法获取 QQ 音乐歌曲评论编号")
        val page = cursor?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val size = limit.coerceIn(1, 30)
        val h5 = runCatching {
            get(
                "https://c.y.qq.com/base/fcgi-bin/fcg_global_comment_h5.fcg?biztype=1&topid=$numericId&cmd=8&pagenum=$page&pagesize=$size&format=json",
                auth,
            )
        }.getOrNull()
        if (h5 != null && h5.optInt("code", -1) == 0) {
            val recentObj = h5.optJSONObject("comment")
            val hotObj = h5.optJSONObject("hot_comment")
            val recent = parseH5Comments(recentObj?.optJSONArray("commentlist"))
            val popular = if (page == 0) parseH5Comments(hotObj?.optJSONArray("commentlist")) else emptyList()
            val total = recentObj?.optInt("commenttotal", 0)?.coerceAtLeast(0) ?: 0
            val hasMore = recent.size >= size && (total <= 0 || (page + 1) * size < total)
            return SourceSongComments(recent = recent, popular = popular, total = total, nextCursor = if (hasMore) (page + 1).toString() else null)
        }
        val rpcData = rpc(
            "music.globalComment.CommentReadServer", "GetNewCommentList",
            JSONObject().put("BizType", 1).put("BizId", numericId.toString()).put("LastCommentSeqNo", "")
                .put("PageSize", size).put("PageNum", page).put("FromCommentId", "").put("WithBottom", 1),
            auth, desktop = true,
        )
        val rows = rpcData.optJSONObject("CommentList")?.optJSONArray("Comments")
        val recent = parseRpcComments(rows)
        val total = rpcData.optInt("TotalCmNum", 0).coerceAtLeast(0)
        val hasMore = recent.size >= size && (total <= 0 || (page + 1) * size < total)
        return SourceSongComments(recent = recent, total = total, nextCursor = if (hasMore) (page + 1).toString() else null)
    }

    private fun resolveNumericSongId(id: String, mid: String, auth: Credential): Long? {
        val cached = sourceTrack(id)?.let { raw ->
            raw.optLong("id").takeIf { it > 0 } ?: raw.optLong("songid").takeIf { it > 0 }
        }
        if (cached != null) return cached
        val detail = runCatching {
            rpc("music.pf_song_detail_svr", "get_song_detail_yqq", JSONObject().put("song_mid", mid), auth)
        }.getOrNull()
        val info = detail?.optJSONObject("track_info") ?: detail?.optJSONObject("songinfo")
        if (info != null) {
            remember(listOf(id to info))
            return info.optLong("id").takeIf { it > 0 } ?: info.optLong("songid").takeIf { it > 0 }
        }
        return null
    }

    private fun parseH5Comments(rows: JSONArray?): List<SourceSongComment> {
        if (rows == null) return emptyList()
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val id = row.optString("commentid").ifBlank { row.optString("rootcommentid") }.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val content = plain(row.optString("rootcommentcontent")).takeIf(String::isNotBlank) ?: return@mapNotNull null
            val middle = row.optJSONArray("middlecommentcontent")?.optJSONObject(0)
            val replyText = middle?.optString("subcommentcontent")?.let(::plain)?.takeIf(String::isNotBlank)
            val body = replyText ?: content
            val quote = if (replyText != null) {
                val rootNick = plain(row.optString("rootcommentnick")).removePrefix("@")
                if (rootNick.isBlank()) content else "@$rootNick  $content"
            } else null
            val author = plain(middle?.optString("replynick").orEmpty().ifBlank { row.optString("nick") })
                .removePrefix("@").ifBlank { "QQ 音乐用户" }
            val timeSec = row.optLong("time")
            SourceSongComment(
                id = id,
                author = author,
                avatar = httpsOrEmpty(row.optString("avatarurl")),
                content = body,
                timeMs = if (timeSec > 10_000_000_000L) timeSec else timeSec * 1000L,
                likes = row.optInt("praisenum").coerceAtLeast(0),
                quote = quote,
            )
        }.distinctBy(SourceSongComment::id)
    }

    private fun parseRpcComments(rows: JSONArray?): List<SourceSongComment> {
        if (rows == null) return emptyList()
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val id = row.optString("CmId").takeIf(String::isNotBlank) ?: return@mapNotNull null
            val content = plain(row.optString("Content")).takeIf(String::isNotBlank) ?: return@mapNotNull null
            val timeSec = row.optLong("PubTime")
            SourceSongComment(
                id = id,
                author = plain(row.optString("Nick")).ifBlank { "QQ 音乐用户" },
                avatar = httpsOrEmpty(row.optString("Avatar")),
                content = content,
                timeMs = if (timeSec > 10_000_000_000L) timeSec else timeSec * 1000L,
                likes = row.optInt("PraiseNum").coerceAtLeast(0),
            )
        }.distinctBy(SourceSongComment::id)
    }

    private fun parseSongRow(row: JSONObject): Song? {
        val mid = string(row, "mid", "songmid").takeIf(::validMid) ?: return null
        val title = plain(string(row, "title", "name", "songname")).takeIf(String::isNotBlank) ?: return null
        val album = row.optJSONObject("album")
        val albumMid = album?.let { string(it, "mid") }.orEmpty().ifBlank { string(row, "albummid") }
        val albumName = plain(album?.let { string(it, "title", "name") }.orEmpty().ifBlank { string(row, "albumname") })
        val singerArray = row.optJSONArray("singer")
        val parsedArtists = (0 until (singerArray?.length() ?: 0)).mapNotNull { index ->
            val s = singerArray?.optJSONObject(index) ?: return@mapNotNull null
            val name = plain(string(s, "name", "title")).takeIf(String::isNotBlank) ?: return@mapNotNull null
            val sMid = string(s, "mid").takeIf(::validMid) ?: return@mapNotNull null
            SongArtist(0L, name, "qq:$sMid")
        }.distinctBy(SongArtist::key)
        val singerText = parsedArtists.joinToString(" / ") { it.name }
            .ifBlank { artistNames(singerArray).ifBlank { plain(string(row, "singer")) } }
        val cover = if (validMid(albumMid)) "https://y.gtimg.cn/music/photo_new/T002R500x500M000$albumMid.jpg"
            else httpsOrEmpty(string(row, "pic"))
        return Song(
            id = "qq:$mid",
            title = title,
            artist = singerText,
            album = albumName,
            cover = cover,
            artists = parsedArtists,
            artistKey = parsedArtists.firstOrNull()?.key.orEmpty(),
            albumKey = if (validMid(albumMid)) "qq:$albumMid" else "",
        )
    }

    private fun httpsOrEmpty(value: String): String {
        val trimmed = value.trim()
        if (trimmed.isBlank()) return ""
        val normalized = if (trimmed.startsWith("http://")) "https://" + trimmed.removePrefix("http://") else trimmed
        return runCatching {
            Uri.parse(normalized).takeIf { it.scheme == "https" && !it.host.isNullOrBlank() && it.userInfo == null }?.toString()
        }.getOrNull().orEmpty()
    }

    fun playbackUri(id: String, quality: PlaybackQuality, requireFull: Boolean): Uri {
        val mid = id.removePrefix("qq:").takeIf(::validMid) ?: throw IOException("QQ 音乐歌曲编号无效")
        val auth = credential()
        var raw = sourceTrack(id)
        var mediaMid = raw?.optJSONObject("file")?.optString("media_mid").orEmpty()
        if (!validMid(mediaMid)) {
            val detail = runCatching {
                rpc("music.pf_song_detail_svr", "get_song_detail_yqq", JSONObject().put("song_mid", mid), auth)
            }.getOrNull()
            val recovered = detail?.optJSONObject("track_info") ?: detail?.optJSONObject("songinfo")
            if (recovered != null) { raw = recovered; remember(listOf(id to recovered)) }
            mediaMid = raw?.optJSONObject("file")?.optString("media_mid").orEmpty()
        }
        // The normal service accepts the doubled song MID when its file MID has not been published.
        val fileMid = mediaMid.takeIf(::validMid) ?: (mid + mid)
        val formats = when (quality) {
            PlaybackQuality.Lossless, PlaybackQuality.HiRes, PlaybackQuality.Master -> listOf("F000" to ".flac", "M800" to ".mp3", "M500" to ".mp3")
            PlaybackQuality.High -> listOf("M800" to ".mp3", "M500" to ".mp3", "C400" to ".m4a")
            else -> listOf("M500" to ".mp3", "C400" to ".m4a")
        }
        val guid = guid()
        val cdns = runCatching {
            rpc("music.audioCdnDispatch.cdnDispatch", "GetCdnDispatch", JSONObject().put("guid", guid)
                .put("uid", auth.uid).put("use_new_domain", 1).put("use_ipv6", 1), auth).optJSONArray("sip")
        }.getOrNull()
        var denied = false
        var last: IOException? = null
        for ((prefix, extension) in formats) {
            val filename = prefix + fileMid + extension
            val param = JSONObject().put("uin", auth.uid).put("filename", JSONArray().put(filename)).put("guid", guid)
                .put("songmid", JSONArray().put(mid)).put("songtype", JSONArray().put(raw?.optInt("type", 0) ?: 0)).put("ctx", 0)
            // These are both ordinary, unencrypted first-party vkey flows. No encrypted-key fallback is used.
            for ((module, method) in listOf("music.vkey.GetVkey" to "UrlGetVkey", "vkey.GetVkeyServer" to "CgiGetVkey")) {
                try {
                    val fields = JSONObject(param.toString())
                    if (module == "vkey.GetVkeyServer") fields.put("loginflag", 1).put("platform", "20")
                    val data = rpc(module, method, fields, auth, desktop = module == "music.vkey.GetVkey")
                    val item = data.optJSONArray("midurlinfo")?.optJSONObject(0) ?: continue
                    val result = item.optInt("result", 0)
                    if (result in setOf(104003, 1000, 104400, 104401)) denied = true
                    if (result != 0) continue
                    val path = item.optString("purl")
                    if (path.isBlank()) continue
                    val effectiveFile = item.optString("filename").ifBlank { path.substringAfterLast('/').substringBefore('?') }
                    if (requireFull && (effectiveFile.startsWith("RS") || effectiveFile.startsWith("O802"))) {
                        throw IOException("QQ 音乐试听片段无法离线下载")
                    }
                    if (path.startsWith("http://") || path.startsWith("https://")) return secure(path)
                    val roots = listOfNotNull(data.optJSONArray("sip"), cdns)
                    for (list in roots) {
                        for (index in 0 until list.length()) {
                            val base = list.optString(index)
                            if (base.startsWith("https://") || base.startsWith("http://")) {
                                return secure(base.trimEnd('/') + "/" + path.trimStart('/'))
                            }
                        }
                    }
                    throw IOException("QQ 音乐未返回有效的音频服务器，请重试")
                } catch (error: QqError) { denied = denied || error.code in setOf(104003, 1000, 104400, 104401); last = error }
                catch (error: IOException) { last = error }
            }
            // An absent/expired music ticket cannot be fixed by trying more file qualities.
            if (denied && !auth.musicReady) break
        }
        if (denied || !auth.musicReady) throw IOException("QQ 音乐尚未授予这首歌的播放权限，请在设置中完成 QQ 音乐登录并确认音乐授权")
        throw IOException("QQ 音乐未返回可播放地址，请确认曲目权限或尝试标准音质", last)
    }

    fun lyrics(id: String): List<LyricLine> {
        val mid = id.removePrefix("qq:").takeIf(::validMid) ?: return emptyList()
        val data = get("https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=${encode(mid)}&format=json&nobase64=1", credential())
        if (data.optInt("code", 0) != 0) return emptyList()
        val translations = parseLrc(decodeLrc(data.optString("trans"))).associate { it.timeMs to it.text }
        return parseLrc(decodeLrc(data.optString("lyric"))).map { it.copy(translation = translations[it.timeMs].orEmpty()) }
    }

    private data class Credential(val uid: String, val musicKey: String, val loginType: Int, val cookie: String, val browserReady: Boolean) {
        val musicReady get() = uid != "0" && musicKey.isNotBlank()
    }

    private fun credential(): Credential {
        val fields = linkedMapOf<String, String>()
        for (host in listOf(ROOT, "https://u.y.qq.com/", "https://i.y.qq.com/", "https://c.y.qq.com/")) {
            val raw = runCatching { CookieManager.getInstance().getCookie(host) }.getOrNull().orEmpty()
            raw.split(';').forEach { part ->
                val name = part.substringBefore('=').trim()
                val value = part.substringAfter('=', "").trim()
                if (name.matches(Regex("[A-Za-z0-9_]+")) && value.isNotBlank() && !value.contains('\n') && !value.contains('\r')) {
                    fields.putIfAbsent(name, value)
                }
            }
        }
        return parseCredential(fields)
    }

    /** Pure synthetic-cookie test hook; never returns a key or full cookie. */
    internal fun inspectCredential(raw: String): JSONObject {
        val fields = raw.split(';').mapNotNull { part ->
            val key = part.substringBefore('=').trim()
            val value = part.substringAfter('=', "").trim()
            if (key.isBlank() || value.isBlank()) null else key to value
        }.toMap()
        val credential = parseCredential(fields)
        return JSONObject().put("uid", credential.uid).put("hasMusicKey", credential.musicKey.isNotBlank())
            .put("loginType", credential.loginType).put("musicReady", credential.musicReady).put("browserReady", credential.browserReady)
    }

    private fun parseCredential(values: Map<String, String>): Credential {
        fun find(vararg keys: String) = keys.firstNotNullOfOrNull { values[it]?.takeIf(String::isNotBlank) }.orEmpty()
        val musicKey = find("qm_keyst", "qqmusic_key", "music_key", "musickey", "wxskey")
        val uid = listOf("str_musicid", "musicid", "qqmusic_uin", "uin", "wxuin", "p_uin").firstNotNullOfOrNull { name ->
            values[name]?.removePrefix("o")?.trimStart('0')?.takeIf { it.matches(Regex("[1-9][0-9]{0,19}")) }
        } ?: "0"
        val type = find("tmeLoginType").toIntOrNull()?.takeIf { it in setOf(0, 1, 2, 6) }
            ?: if (musicKey.startsWith("W_X")) 1 else 2
        val header = values.toMutableMap()
        if (musicKey.isNotBlank()) { header["qm_keyst"] = musicKey; header["qqmusic_key"] = musicKey }
        if (uid != "0") { header["uin"] = values["uin"]?.takeIf(String::isNotBlank) ?: uid; header["qqmusic_uin"] = uid }
        val browserReady = uid != "0" || !find("p_skey", "skey", "wxuin").isBlank()
        return Credential(uid, musicKey, type, header.entries.joinToString("; ") { "${it.key}=${it.value}" }, browserReady)
    }

    private class QqError(val code: Int) : IOException(if (code in setOf(1000, 104003, 104400, 104401))
        "QQ 音乐授权已失效或没有此曲目的播放权限" else "QQ 音乐暂时无法完成请求")

    private fun rpc(module: String, method: String, param: JSONObject, auth: Credential, desktop: Boolean = false): JSONObject {
        var token = 5381
        auth.musicKey.forEach { token += (token shl 5) + it.code }
        token = token and 0x7fffffff
        val comm = JSONObject().put("ct", if (desktop) 19 else 24)
            .put("cv", if (!desktop) 0 else if (module == "music.search.SearchCgiService") 1859 else 2201)
            .put("uin", auth.uid).put("format", "json").put("g_tk", token).put("g_tk_new_20200303", token)
            .put("tmeAppID", "qqmusic").put("tmeLoginType", auth.loginType)
        if (auth.musicKey.isNotBlank()) comm.put("authst", auth.musicKey)
        val body = JSONObject().put("comm", comm).put("req", JSONObject().put("module", module).put("method", method).put("param", param))
        val response = try { request(GATEWAY, auth, body.toString()) } catch (_: IOException) {
            get("$GATEWAY?data=${encode(body.toString())}", auth)
        }
        if (response.optInt("code", 0) != 0) throw QqError(response.optInt("code"))
        val result = response.optJSONObject("req") ?: throw IOException("QQ 音乐未返回有效数据")
        if (result.optInt("code", 0) != 0) throw QqError(result.optInt("code"))
        return result.optJSONObject("data") ?: throw IOException("QQ 音乐返回的数据为空")
    }

    private fun get(url: String, auth: Credential) = request(url, auth, null)
    private fun request(url: String, auth: Credential, postBody: String?): JSONObject {
        val parsed = Uri.parse(url)
        if (parsed.scheme != "https" || parsed.host !in apiHosts) throw IOException("QQ 音乐接口地址无效")
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 12_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", desktopAgent)
            connection.setRequestProperty("Referer", ROOT)
            connection.setRequestProperty("Origin", ROOT.trimEnd('/'))
            connection.setRequestProperty("Accept", "application/json")
            if (auth.cookie.isNotBlank()) connection.setRequestProperty("Cookie", auth.cookie)
            if (postBody != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json;charset=utf-8")
                connection.outputStream.use { it.write(postBody.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            if (status !in 200..299) throw IOException("QQ 音乐连接暂不可用（HTTP $status）")
            val bytes = connection.inputStream.use { stream ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    if (out.size() + count > MAX_BYTES) throw IOException("QQ 音乐返回数据过大")
                    out.write(buffer, 0, count)
                }
                out.toByteArray()
            }
            var text = String(bytes, Charsets.UTF_8).trim()
            if (!text.startsWith('{')) {
                val start = text.indexOf('('); val end = text.lastIndexOf(')')
                if (start > 0 && end > start && text.substring(0, start).matches(Regex("[A-Za-z_$][A-Za-z0-9_$.]*"))) text = text.substring(start + 1, end)
            }
            return try { JSONObject(text) } catch (_: Exception) { throw IOException("QQ 音乐返回了无法识别的响应") }
        } finally { connection.disconnect() }
    }

    private fun guid(): String = synchronized(lock) {
        preferences?.getString("guid", null)?.takeIf { it.matches(Regex("[0-9]{10,20}")) } ?: run {
            val result = (SecureRandom().nextLong().ushr(1) % 9_000_000_000L + 1_000_000_000L).toString()
            preferences?.edit()?.putString("guid", result)?.apply()
            result
        }
    }

    private fun secure(value: String): Uri {
        val normalized = if (value.startsWith("http://")) "https://" + value.removePrefix("http://") else value
        val uri = Uri.parse(normalized)
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null) throw IOException("QQ 音乐音频地址无效")
        val file = uri.lastPathSegment.orEmpty().substringBefore('?')
        if (file.endsWith(".mflac") || file.endsWith(".mgg") || file.endsWith(".mmp4") || file.endsWith(".mnac")) {
            throw IOException("QQ 音乐返回了客户端加密音频，请在官方客户端播放此版本")
        }
        return uri
    }

    private fun validMid(value: String) = value.matches(Regex("[A-Za-z0-9]{5,64}"))
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
    private fun string(value: JSONObject, vararg names: String) = names.firstNotNullOfOrNull { (value.opt(it) as? String)?.takeIf(String::isNotBlank) }.orEmpty()
    private fun plain(value: String) = Html.fromHtml(value, Html.FROM_HTML_MODE_LEGACY).toString().trim()
    private fun artistNames(rows: JSONArray?) = (0 until (rows?.length() ?: 0)).mapNotNull { index ->
        rows?.optJSONObject(index)?.optString("name")?.takeIf(String::isNotBlank)
    }.joinToString(" / ")
    private fun decodeLrc(raw: String): String {
        val value = raw.lineSequence().joinToString("\n", transform = ::plain)
        if (value.contains('[') || value.isBlank()) return value
        return runCatching { String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8) }.getOrDefault(value)
    }
    private fun parseLrc(raw: String): List<LyricLine> {
        val stamp = Regex("""\[(\d+):(\d+)(?:[.:](\d{1,3}))?]""")
        return raw.lineSequence().flatMap { row ->
            val matches = stamp.findAll(row).toList()
            val text = matches.lastOrNull()?.let { row.substring(it.range.last + 1).trim() }.orEmpty()
            matches.asSequence().filter { text.isNotBlank() }.map {
                val (m, s, f) = it.destructured
                LyricLine(m.toLong() * 60_000 + s.toLong() * 1000 + f.padEnd(3, '0').toLong(), text)
            }
        }.distinctBy(LyricLine::timeMs).sortedBy(LyricLine::timeMs).toList()
    }
}
