package app.yunting.expressive

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** First-party PC authorization and catalog API, with the public song-share fallback. */
internal object QishuiMusicBackend {
    private const val API = "https://api.qishui.com"
    private const val WEB = "https://www.qishui.com/"
    private const val PC_AGENT = "LunaPC/3.0.0(290101097)"
    private const val WEB_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val MAX_TRACKS = 300
    private const val DEFAULT_DISCOVERY_SEED = "7688990083363162121"
    private val officialShareHosts = setOf("qishui.com", "www.qishui.com", "qishui.douyin.com", "music.douyin.com",
        "www.douyin.com", "v.douyin.com", "luna.douyin.com", "beta-luna.douyin.com")
    private val tracks = LinkedHashMap<String, String>()
    private val cacheLock = Any()
    @Volatile private var preferences: SharedPreferences? = null
    private val sessions = ConcurrentHashMap<String, LoginSession>()
    private val connections = ConcurrentHashMap<String, HttpURLConnection>()

    private class LoginSession(val token: String, var cookies: String, val expiresAt: Long) {
        @Volatile var cancelled = false
    }

    fun initialize(context: Context) = synchronized(cacheLock) {
        if (preferences != null) return@synchronized
        preferences = context.applicationContext.getSharedPreferences("qishui-music-backend", Context.MODE_PRIVATE)
        val legacy = context.getSharedPreferences("platform-catalog", Context.MODE_PRIVATE).getString("tracks", "[]")
        val encoded = preferences?.getString("tracks", null) ?: legacy
        runCatching {
            val rows = JSONArray(encoded)
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val id = row.optString("id")
                val data = row.optJSONObject("data") ?: continue
                if (id.startsWith("qishui:")) tracks[id] = data.toString()
            }
        }
        if (preferences?.getString("deviceId", null).isNullOrBlank()) {
            preferences?.edit()?.putString("deviceId", numericId())?.putString("installId", numericId())?.apply()
        }
    }

    fun loginUrl(): String = WEB

    /** Tokens and passport cookies stay in this object, never in the UI result. */
    fun beginLogin(): JSONObject {
        sessions.keys.toList().forEach(::cancelLogin)
        val localId = UUID.randomUUID().toString()
        val query = passportQuery().apply {
            put("next", API); put("need_logo", "false"); put("need_short_url", "false"); put("is_new_login", "1")
        }
        val result = request("$API/passport/web/get_qrcode/", query = query, agent = WEB_AGENT, requestId = localId,
            cookies = "", saveCookies = false)
        val body = result.body
        val data = body.optJSONObject("data") ?: body
        if (body.optString("message") == "error" || data.optInt("error_code", 0) != 0) {
            throw IOException("汽水二维码暂时无法生成，请稍后重试")
        }
        val token = data.optString("token").takeIf(String::isNotBlank) ?: throw IOException("汽水未返回二维码授权信息")
        val image = data.optString("qrcode")
        if (!image.startsWith("data:image/png;base64,") || image.length > 256 * 1024) {
            throw IOException("汽水返回的二维码图片无效")
        }
        val now = System.currentTimeMillis()
        val rawExpiry = data.optLong("expire_time", 0)
        val expiryMillis = if (rawExpiry > 10_000_000_000L) rawExpiry else rawExpiry * 1000
        val serverNow = result.serverDate.takeIf { it > 0 } ?: now
        val lifetime = (expiryMillis - serverNow).takeIf { it in 20_000L..600_000L } ?: 180_000L
        val expiresAt = now + lifetime
        sessions[localId] = LoginSession(token, cookieHeader(result.setCookies), expiresAt)
        return JSONObject().put("id", localId).put("imageData", image).put("expiresAt", expiresAt)
            .put("scanApp", "douyin").put("description", "请使用已登录的抖音 App 扫码，并在抖音中确认授权")
    }

    fun cancelLogin(id: String) {
        sessions.remove(id)?.let { session -> session.cancelled = true }
        connections.remove(id)?.disconnect()
    }

    fun pollLogin(id: String): JSONObject {
        val session = sessions[id] ?: return loginResult("expired", "二维码已失效，请刷新")
        if (System.currentTimeMillis() >= session.expiresAt) {
            cancelLogin(id)
            return loginResult("expired", "二维码已过期，请刷新")
        }
        val query = passportQuery().apply { put("iid", installId()) }
        val form = linkedMapOf("need_logo" to "false", "need_short_url" to "false", "is_frontier" to "true",
            "token" to session.token, "is_new_login" to "1", "next" to API)
        val result = request("$API/passport/web/check_qrconnect/", query, method = "POST", form = form,
            agent = WEB_AGENT, cookies = session.cookies, saveCookies = false, requestId = id)
        val data = result.body.optJSONObject("data") ?: result.body
        val rawState = data.optString("status").lowercase()
        val state = when (rawState) {
            "new", "waiting", "wait" -> "new"
            "scanned", "scaned", "scan" -> "scanned"
            "confirmed", "success", "confirmed_login" -> "confirmed"
            "expired", "expire" -> "expired"
            "cancelled", "canceled", "cancel" -> "cancelled"
            else -> if (data.optInt("error_code", 0) != 0) "error" else "new"
        }
        synchronized(session) {
            if (session.cancelled || sessions[id] !== session) return loginResult("cancelled", "已取消二维码登录")
            session.cookies = mergeCookies(session.cookies, result.setCookies)
            if (state == "confirmed") {
                // Only confirmed official responses may establish the app's authenticated cookie jar.
                storeCookies(result.setCookies)
                if (result.setCookies.none { it.substringBefore(';').trim().startsWith("sessionid=") }) {
                    val established = cookieValue(session.cookies, "sessionid")
                    if (established.isNotBlank()) storeCookies(listOf("sessionid=$established; Path=/; Secure; HttpOnly"))
                }
                val status = accountStatus(id)
                if (session.cancelled || sessions[id] !== session) return loginResult("cancelled", "已取消二维码登录")
                if (status.optBoolean("loggedIn") && status.optBoolean("verified")) {
                    sessions.remove(id)
                    return status.put("state", "confirmed")
                }
                return status.put("state", "confirmed").put("message", "已完成扫码，正在等待平台验证登录状态；请稍后重试验证")
            }
        }
        if (state == "expired" || state == "cancelled") cancelLogin(id)
        return loginResult(state, when (state) {
            "scanned" -> "已扫码，请在抖音中确认授权"
            "expired" -> "二维码已过期，请刷新"
            "cancelled" -> "已取消二维码登录"
            "error" -> "平台未完成二维码授权，请刷新后重试"
            else -> "等待抖音扫码"
        })
    }

    /** A real account response, not the presence of session-looking cookies, decides this state. */
    fun accountStatus(): JSONObject = accountStatus(null)

    private fun accountStatus(requestId: String?): JSONObject {
        return try {
            val body = request("$API/luna/pc/me", linkedMapOf("aid" to "386088"), agent = PC_AGENT, requestId = requestId).body
            val statusCode = body.optInt("status_code", 0)
            val data = body.optJSONObject("data") ?: body
            val profile = data.optJSONObject("my_info") ?: data.optJSONObject("user") ?: data.optJSONObject("user_info")
            val userId = profile?.optString("id").orEmpty().ifBlank { profile?.optString("user_id").orEmpty() }
            if (statusCode == 0 && userId.isNotBlank() && userId != "0") {
                val avatar = avatarUrl(
                    profile?.optJSONObject("medium_avatar_url") ?: profile?.optJSONObject("thumb_avatar_url"),
                ).ifBlank {
                    listOf("avatar_url", "avatar", "head_url").firstNotNullOfOrNull { key ->
                        profile?.optString(key)?.takeIf { it.startsWith("https://") }
                    }.orEmpty()
                }
                JSONObject().put("loggedIn", true).put("verified", true)
                    .put("name", profile?.optString("nickname").orEmpty().ifBlank { profile?.optString("name").orEmpty() })
                    .put("avatar", avatar)
                    .put("message", "汽水账号已通过平台验证")
            } else {
                JSONObject().put("loggedIn", false).put("verified", statusCode == 1000016)
                    .put("name", "").put("avatar", "").put("message", if (statusCode == 1000016) "尚未登录汽水音乐，或授权已过期" else "平台尚未确认账号状态，请重试验证")
            }
        } catch (_: IOException) {
            JSONObject().put("loggedIn", false).put("verified", false).put("name", "").put("avatar", "")
                .put("message", "暂时无法验证汽水登录状态，请检查网络后重试")
        }
    }

    fun sourceTrack(id: String): JSONObject? = synchronized(cacheLock) {
        tracks[id]?.let { runCatching { JSONObject(it) }.getOrNull() }
    }

    fun search(query: String): List<Song> {
        val term = query.trim()
        if (term.isBlank()) return emptyList()
        val shared = shareTrackId(term)
        if (shared != null) {
            val response = trackDetail(shared)
            val track = extractTrack(response) ?: throw IOException("汽水未返回这首歌曲的资料")
            val song = parseSong(track) ?: throw IOException("汽水歌曲资料不完整")
            remember(listOf(song.id to track))
            return listOf(song)
        }
        val response = try {
            request("$API/luna/pc/search/track", searchQuery(term), agent = PC_AGENT).body
        } catch (_: IOException) {
            throw IOException("汽水关键词搜索未向当前客户端返回数据；请先完成扫码登录，或粘贴歌曲分享链接／ID")
        }
        if (response.optInt("status_code", 0) != 0) {
            throw IOException("汽水暂未允许当前账号搜索，请检查登录状态，或使用歌曲分享链接／ID")
        }
        val found = mutableListOf<Pair<Song, JSONObject>>()
        val payload = response.optJSONObject("data") ?: response
        collectTracks(payload, 0, found)
        if (found.isEmpty() && !listOf("result_groups", "tracks", "items", "results").any(payload::has)) {
            throw IOException("汽水没有返回可识别的搜索结果；可验证登录状态，或使用歌曲分享链接／ID")
        }
        remember(found.map { it.first.id to it.second })
        return found.map { it.first }.distinctBy(Song::id)
    }

    fun comments(id: String, limit: Int, cursor: String? = null): SourceSongComments {
        val tid = trackId(id)
        if (!cursor.isNullOrBlank()) return SourceSongComments(emptyList(), total = 0, nextCursor = null)
        val response = seoTrack(tid)
        val block = response.optJSONObject("comments")
        val rows = block?.optJSONArray("comments")
        val parsed = (0 until (rows?.length() ?: 0)).mapNotNull { index ->
            val row = rows?.optJSONObject(index) ?: return@mapNotNull null
            val cid = row.optString("id").takeIf(String::isNotBlank) ?: return@mapNotNull null
            val content = row.optString("content").trim().takeIf(String::isNotBlank) ?: return@mapNotNull null
            val user = row.optJSONObject("user")
            val author = user?.optString("nickname").orEmpty()
                .ifBlank { user?.optString("public_name").orEmpty() }
                .ifBlank { "汽水音乐用户" }
            val avatar = avatarUrl(user?.optJSONObject("thumb_avatar_url") ?: user?.optJSONObject("medium_avatar_url"))
            val timeRaw = row.optLong("time_created")
            val timeMs = if (timeRaw > 10_000_000_000L) timeRaw else timeRaw * 1000L
            SourceSongComment(
                id = cid,
                author = author,
                avatar = avatar,
                content = content,
                timeMs = timeMs,
                likes = row.optInt("count_digged").coerceAtLeast(0),
            )
        }.distinctBy(SourceSongComment::id).take(limit.coerceIn(1, 50))
        val total = block?.optInt("count", parsed.size)?.coerceAtLeast(parsed.size) ?: parsed.size
        val popular = parsed.sortedByDescending(SourceSongComment::likes).take(5).filter { it.likes > 0 }
        return SourceSongComments(recent = parsed, popular = popular, total = total, nextCursor = null)
    }

    fun discoveryTracks(): List<Song> {
        val seed = synchronized(cacheLock) {
            tracks.keys.firstOrNull { it.startsWith("qishui:") }?.removePrefix("qishui:")
        }?.takeIf { it.matches(Regex("[0-9]{10,24}")) } ?: DEFAULT_DISCOVERY_SEED
        val response = seoTrack(seed)
        val found = mutableListOf<Pair<Song, JSONObject>>()
        for (key in listOf("chart_tracks", "artist_tracks")) {
            val rows = response.optJSONArray(key) ?: continue
            for (index in 0 until rows.length()) {
                val entry = rows.optJSONObject(index) ?: continue
                val track = entry.optJSONObject("track") ?: entry
                parseSong(track)?.let { found += it to track }
            }
        }
        remember(found.map { it.first.id to it.second })
        return found.map { it.first }.distinctBy(Song::id)
    }

    fun similarSongs(song: Song): List<Song> {
        val tid = trackId(song.id)
        val response = seoTrack(tid)
        val found = mutableListOf<Pair<Song, JSONObject>>()
        for (key in listOf("artist_tracks", "chart_tracks")) {
            val rows = response.optJSONArray(key) ?: continue
            for (index in 0 until rows.length()) {
                val entry = rows.optJSONObject(index) ?: continue
                val track = entry.optJSONObject("track") ?: entry
                parseSong(track)?.takeIf { it.id != song.id }?.let { found += it to track }
            }
        }
        remember(found.map { it.first.id to it.second })
        return found.map { it.first }.distinctBy(Song::id).take(15)
    }

    fun songDetail(id: String): Song? {
        val cached = sourceTrack(id)?.let(::parseSong)
        if (cached != null && cached.artists.isNotEmpty()) return cached
        val tid = runCatching { trackId(id) }.getOrNull() ?: return cached
        val track = runCatching { extractTrack(trackDetail(tid)) }.getOrNull() ?: return cached
        return parseSong(track)?.also { remember(listOf(it.id to track)) } ?: cached
    }

    fun songCredits(id: String): List<SongArtist> = songDetail(id)?.artists.orEmpty()

    fun artistProfile(artistId: String): ArtistProfile {
        val targetKey = "qishui:$artistId"
        val cachedSongs = synchronized(cacheLock) {
            tracks.values.mapNotNull { runCatching { JSONObject(it) }.getOrNull()?.let(::parseSong) }
        }
        val seedTrack = cachedSongs.firstOrNull { song ->
            song.artistKey == targetKey || song.artists.any { it.key == targetKey }
        }
        val extraSongs = seedTrack?.let { runCatching { similarSongs(it) }.getOrDefault(emptyList()) }.orEmpty()
        val matching = (listOfNotNull(seedTrack) + extraSongs + cachedSongs)
            .filter { song -> song.artistKey == targetKey || song.artists.any { it.key == targetKey } }
            .distinctBy(Song::id)
        val name = matching.firstNotNullOfOrNull { song ->
            song.artists.firstOrNull { it.key == targetKey }?.name
        } ?: seedTrack?.artist?.substringBefore(" / ")?.takeIf(String::isNotBlank)
            ?: throw IOException("暂无该汽水歌手的详细资料")
        val cover = matching.firstOrNull { it.cover.isNotBlank() }?.cover.orEmpty()
        return ArtistProfile(
            name = name, cover = cover, aliases = emptyList(), biography = "",
            songCount = matching.size.takeIf { it > 0 }, albumCount = null, hotSongs = matching,
        )
    }

    private fun avatarUrl(value: JSONObject?): String {
        if (value == null) return ""
        val urls = value.optJSONArray("urls") ?: return ""
        return (0 until urls.length()).map { urls.optString(it) }
            .firstOrNull { it.startsWith("https://") }
            .orEmpty()
    }

    fun lyrics(id: String): List<LyricLine> {
        val initial = trackDetail(trackId(id))
        val response = if (initial.optJSONObject("lyric")?.optString("content").isNullOrBlank()) seoTrack(trackId(id)) else initial
        val original = response.optJSONObject("lyric")?.optString("content").orEmpty()
        val translated = response.optJSONObject("translation_lyric")?.optString("content").orEmpty()
        val translation = parseLyrics(translated).associate { it.timeMs to it.text }
        return parseLyrics(original).map { it.copy(translation = translation[it.timeMs].orEmpty()) }
    }

    fun playbackUri(id: String, quality: PlaybackQuality, requireFull: Boolean): Uri {
        val response = trackDetail(trackId(id))
        val track = extractTrack(response)
        val player = response.optJSONObject("track_player") ?: response.optJSONObject("player_info")
            ?: response.optJSONArray("player_infos")?.optJSONObject(0)
            ?: throw IOException("汽水未返回可播放内容，请确认账号权限")
        val infoUrl = player.optString("url_player_info")
        val streams = if (infoUrl.isNotBlank()) {
            val parsed = https(infoUrl)
            if (parsed.host != "vod-luna.douyin.com") throw IOException("汽水播放信息地址无效")
            request(infoUrl, cookies = "").body.optJSONObject("Result")?.optJSONObject("Data")?.optJSONArray("PlayInfoList")
        } else null
        if (streams != null) {
            val candidates = (0 until streams.length()).mapNotNull { streams.optJSONObject(it) }
                .filter { it.optString("EncryptionMethod").isBlank() && it.optString("MainPlayUrl").isNotBlank() }
                .sortedBy { it.optLong("Bitrate") }
            val chosen = if (quality == PlaybackQuality.Default || quality == PlaybackQuality.Standard) candidates.firstOrNull() else candidates.lastOrNull()
            if (chosen != null) {
                if (requireFull) {
                    val full = (track?.optLong("duration", 0) ?: 0) / 1000.0
                    val actual = chosen.optDouble("Duration", 0.0)
                    if (full <= 0 || actual <= 0 || actual + 2 < full * .95) throw IOException("汽水试听片段不支持完整下载")
                }
                return https(chosen.optString("MainPlayUrl"))
            }
        }
        throw IOException("汽水未授予可直接播放的音频，请确认账号权限；当前客户端不处理加密音频")
    }

    private fun trackDetail(id: String): JSONObject {
        // Authenticated PC details may include rights-dependent playback information.
        if (cookieValue(cookieJar(), "sessionid").isNotBlank()) {
            val pc = runCatching { request("$API/luna/pc/track_v2", linkedMapOf("track_id" to id, "media_type" to "track", "queue_type" to ""), agent = PC_AGENT).body }.getOrNull()
            val payload = pc?.optJSONObject("data") ?: pc
            if (pc != null && pc.optInt("status_code", 0) == 0 && payload != null && extractTrack(payload) != null
                && (payload.has("track_player") || payload.has("player_info") || payload.has("player_infos"))) return payload
        }
        return seoTrack(id)
    }

    private fun seoTrack(id: String): JSONObject = request("https://beta-luna.douyin.com/luna/h5/seo_track",
        linkedMapOf("track_id" to id, "device_platform" to "web"), cookies = "").body

    private fun extractTrack(response: JSONObject): JSONObject? = response.optJSONObject("seo_track")?.optJSONObject("track")
        ?: response.optJSONObject("track") ?: response.optJSONObject("data")?.optJSONObject("track")

    private fun trackId(id: String): String = id.removePrefix("qishui:").takeIf { it.matches(Regex("[0-9]{10,24}")) }
        ?: throw IOException("汽水歌曲编号无效")

    private fun collectTracks(value: Any?, depth: Int, result: MutableList<Pair<Song, JSONObject>>) {
        if (depth > 12 || result.size >= 80) return
        when (value) {
            is JSONObject -> {
                if (value.has("artists") && (value.has("name") || value.has("trackName")) && value.has("id")) {
                    parseSong(value)?.let { result += it to value }
                } else value.keys().forEach { collectTracks(value.opt(it), depth + 1, result) }
            }
            is JSONArray -> for (index in 0 until value.length()) collectTracks(value.opt(index), depth + 1, result)
        }
    }

    private fun parseSong(track: JSONObject): Song? {
        val id = track.optString("id").takeIf { it.matches(Regex("[0-9]{10,24}")) } ?: return null
        val name = track.optString("name").ifBlank { track.optString("trackName") }.takeIf(String::isNotBlank) ?: return null
        val artistsArray = track.optJSONArray("artists")
        val parsedArtists = (0 until (artistsArray?.length() ?: 0)).mapNotNull { index ->
            val artist = artistsArray?.optJSONObject(index) ?: return@mapNotNull null
            val artistName = artist.optString("name").ifBlank { artist.optJSONObject("user_info")?.optString("nickname").orEmpty() }
                .trim().takeIf(String::isNotBlank) ?: return@mapNotNull null
            val aid = artist.optString("id").takeIf { it.matches(Regex("[0-9]{1,24}")) } ?: return@mapNotNull null
            SongArtist(0L, artistName, "qishui:$aid")
        }.distinctBy(SongArtist::key)
        val singer = parsedArtists.joinToString(" / ") { it.name }.ifBlank {
            (0 until (artistsArray?.length() ?: 0)).mapNotNull { index ->
                val artist = artistsArray?.optJSONObject(index)
                artist?.optString("name")?.ifBlank { artist.optJSONObject("user_info")?.optString("nickname").orEmpty() }?.takeIf(String::isNotBlank)
            }.distinct().joinToString(" / ")
        }
        val album = track.optJSONObject("album")
        return Song(
            id = "qishui:$id",
            title = name,
            artist = singer,
            album = album?.optString("name").orEmpty(),
            cover = cover(album?.optJSONObject("url_cover")),
            artists = parsedArtists,
            artistKey = parsedArtists.firstOrNull()?.key.orEmpty(),
        )
    }

    private fun cover(value: JSONObject?): String {
        if (value == null) return ""
        val urls = value.optJSONArray("urls") ?: return ""
        val base = (0 until urls.length()).map { urls.optString(it) }.firstOrNull { it.startsWith("https://") } ?: return ""
        val uri = value.optString("uri")
        val path = if (!base.endsWith("/img/") || uri.isBlank()) base else
            "$base$uri~${value.optString("template_prefix").ifBlank { "tplv-b829550vbb" }}:400:400.jpg"
        return runCatching { https(path).toString() }.getOrDefault("")
    }

    private fun shareTrackId(query: String): String? {
        if (query.matches(Regex("[0-9]{10,24}"))) return query
        val link = Regex("https://[^\\s<>\"，。]+", RegexOption.IGNORE_CASE).find(query)?.value?.trimEnd('.', ')', '）', '!', '！') ?: return null
        val uri = https(link)
        if (uri.host?.lowercase() !in officialShareHosts) throw IOException("请使用汽水官方歌曲分享链接")
        fun fromUri(value: Uri): String? = (value.getQueryParameter("track_id") ?: value.getQueryParameter("trackId"))
            ?.takeIf { it.matches(Regex("[0-9]{10,24}")) }
            ?: Regex("/(?:track|song)/([0-9]{10,24})(?:/|$)").find(value.path.orEmpty())?.groupValues?.get(1)
        fromUri(uri)?.let { return it }
        val result = request(link, cookies = "", allowedHosts = officialShareHosts, expectJson = false)
        return fromUri(Uri.parse(result.finalUrl)) ?: Regex("(?:track_id[=\"':\\s]+|/track/)([0-9]{10,24})")
            .find(Uri.decode(result.text))?.groupValues?.get(1)
            ?: throw IOException("这个官方链接中没有找到歌曲编号，请分享具体歌曲")
    }

    internal fun parseLyrics(value: String): List<LyricLine> {
        val lrc = Regex("\\[(\\d+):(\\d+)(?:[.:](\\d{1,3}))?]")
        val word = Regex("<\\d+,\\d+(?:,\\d+)?>")
        val lineStamp = Regex("^\\[(\\d+),(\\d+)]")
        return value.lineSequence().flatMap { row ->
            val stamped = lineStamp.find(row)
            if (stamped != null) {
                val line = word.replace(row.substring(stamped.range.last + 1), "").trim()
                if (line.isBlank()) emptySequence() else sequenceOf(LyricLine(stamped.groupValues[1].toLong(), line))
            } else {
                val times = lrc.findAll(row).toList()
                val line = times.lastOrNull()?.let { row.substring(it.range.last + 1).trim() }.orEmpty()
                if (line.isBlank()) emptySequence() else times.asSequence().map {
                    val (minute, second, fraction) = it.destructured
                    LyricLine((minute.toLong() * 60 + second.toLong()) * 1000 + fraction.padEnd(3, '0').toLong(), line)
                }
            }
        }.distinctBy(LyricLine::timeMs).sortedBy(LyricLine::timeMs).toList()
    }

    private fun searchQuery(term: String): LinkedHashMap<String, String> = linkedMapOf(
        "aid" to "386088", "app_name" to "luna_pc", "region" to "cn", "geo_region" to "cn", "os_region" to "cn",
        "sim_region" to "", "device_id" to deviceId(), "cdid" to "", "iid" to installId(), "version_name" to "3.0.0",
        "version_code" to "30000000", "channel" to "official", "build_mode" to "master", "network_carrier" to "",
        "ac" to "wifi", "tz_name" to "Asia/Shanghai", "resolution" to "", "device_platform" to "windows", "device_type" to "Windows",
        "os_version" to "Windows 11", "fp" to deviceId(), "q" to term, "cursor" to "0", "search_id" to "",
        "search_method" to "input", "debug_params" to "", "from_search_id" to "", "search_scene" to "")

    private fun passportQuery() = linkedMapOf("passport_jssdk_version" to "2.4.13", "passport_jssdk_type" to "normal",
        "is_from_ttaccountsdk" to "1", "aid" to "386088")

    private fun deviceId() = preferences?.getString("deviceId", null) ?: throw IOException("汽水模块尚未初始化")
    private fun installId() = preferences?.getString("installId", null) ?: throw IOException("汽水模块尚未初始化")
    private fun numericId(): String = buildString { val random = SecureRandom(); append(random.nextInt(9) + 1); repeat(15) { append(random.nextInt(10)) } }
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
    private fun encoded(values: Map<String, String>) = values.entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }

    private fun remember(values: List<Pair<String, JSONObject>>) = synchronized(cacheLock) {
        values.forEach { (id, data) -> tracks.remove(id); tracks[id] = data.toString() }
        while (tracks.size > MAX_TRACKS) tracks.remove(tracks.keys.first())
        preferences?.edit()?.putString("tracks", JSONArray().apply {
            tracks.forEach { (id, data) -> put(JSONObject().put("id", id).put("data", JSONObject(data))) }
        }.toString())?.apply()
    }

    private fun loginResult(state: String, message: String) = JSONObject().put("state", state)
        .put("loggedIn", false).put("verified", false).put("name", "").put("message", message)

    private fun cookieJar(): String = runCatching { CookieManager.getInstance().getCookie("$API/").orEmpty() }.getOrDefault("")
    private fun cookieValue(header: String, name: String) = header.split(';').map(String::trim)
        .firstOrNull { it.startsWith("$name=") }?.substringAfter('=').orEmpty()
    private fun cookieHeader(headers: List<String>): String = headers.map { it.substringBefore(';').trim() }.filter { it.contains('=') }.joinToString("; ")
    private fun mergeCookies(old: String, incoming: List<String>): String {
        val values = linkedMapOf<String, String>()
        (old.split(';') + incoming.map { it.substringBefore(';') }).forEach { raw ->
            val part = raw.trim(); val split = part.indexOf('=')
            if (split > 0) values[part.substring(0, split)] = part.substring(split + 1)
        }
        return values.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }
    private fun storeCookies(values: List<String>) {
        if (values.isEmpty()) return
        val manager = CookieManager.getInstance()
        values.forEach { value -> manager.setCookie("$API/", value) }
        manager.flush()
    }

    private fun https(value: String): Uri {
        val normalized = if (value.startsWith("http://")) "https://" + value.removePrefix("http://") else value
        return Uri.parse(normalized).takeIf { it.scheme == "https" && !it.host.isNullOrBlank() && it.userInfo == null }
            ?: throw IOException("汽水返回的 HTTPS 地址无效")
    }

    private data class Response(val body: JSONObject, val setCookies: List<String>, val serverDate: Long, val finalUrl: String, val text: String)

    private fun request(
        endpoint: String, query: Map<String, String> = emptyMap(), method: String = "GET", form: Map<String, String>? = null,
        agent: String = WEB_AGENT, cookies: String? = null, saveCookies: Boolean = true, requestId: String? = null,
        allowedHosts: Set<String>? = null, expectJson: Boolean = true,
    ): Response {
        var target = endpoint + if (query.isEmpty()) "" else (if (endpoint.contains('?')) "&" else "?") + encoded(query)
        val jar = mutableListOf<String>()
        repeat(5) {
            val parsed = https(target)
            if (allowedHosts != null && parsed.host?.lowercase() !in allowedHosts) throw IOException("汽水分享链接跳转到了非官方地址")
            // Passport authorizations must never forward their token/body to a different origin.
            if (method == "POST" && parsed.host != "api.qishui.com") throw IOException("汽水授权跳转地址无效")
            val connection = URL(parsed.toString()).openConnection() as HttpURLConnection
            if (requestId != null) connections[requestId] = connection
            try {
                connection.connectTimeout = 12_000; connection.readTimeout = 18_000
                connection.instanceFollowRedirects = false; connection.requestMethod = method
                connection.setRequestProperty("User-Agent", agent)
                connection.setRequestProperty("Referer", WEB)
                connection.setRequestProperty("Accept", "application/json,text/html;q=0.8,*/*;q=0.5")
                val ownCookie = if (parsed.host == "api.qishui.com") cookies ?: cookieJar() else ""
                if (ownCookie.isNotBlank()) connection.setRequestProperty("Cookie", ownCookie)
                if (form != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    connection.outputStream.use { it.write(encoded(form).toByteArray(Charsets.UTF_8)) }
                }
                val status = connection.responseCode
                val setCookies = connection.headerFields.entries.filter { it.key?.equals("Set-Cookie", true) == true }.flatMap { it.value.orEmpty() }
                if (parsed.host == "api.qishui.com") jar.addAll(setCookies)
                if (status in setOf(301, 302, 303, 307, 308)) {
                    val location = connection.getHeaderField("Location") ?: throw IOException("汽水链接缺少跳转地址")
                    val next = https(URL(URL(parsed.toString()), location).toString())
                    if (parsed.host == "api.qishui.com" && next.host != "api.qishui.com") throw IOException("汽水授权跳转到了不同来源")
                    if (method != "GET") throw IOException("汽水授权需要重新打开登录页确认")
                    target = next.toString()
                    return@repeat
                }
                if (status !in 200..299) throw IOException("汽水服务暂时不可用（HTTP $status）")
                val bytes = connection.inputStream.use { stream ->
                    val output = ByteArrayOutputStream(); val buffer = ByteArray(8192)
                    while (true) {
                        val count = stream.read(buffer); if (count < 0) break
                        if (output.size() + count > MAX_BYTES) throw IOException("汽水返回的数据过大")
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }
                val text = String(bytes, Charsets.UTF_8).trim()
                val body = if (!expectJson) JSONObject() else if (text.isBlank()) throw IOException("汽水未向当前客户端返回数据") else
                    try { JSONObject(text) } catch (_: Exception) { throw IOException("汽水响应不是有效数据") }
                if (saveCookies && parsed.host == "api.qishui.com") storeCookies(jar)
                return Response(body, jar, connection.date, parsed.toString(), text)
            } finally {
                if (requestId != null) connections.remove(requestId, connection)
                connection.disconnect()
            }
        }
        throw IOException("汽水链接跳转次数过多")
    }
}
