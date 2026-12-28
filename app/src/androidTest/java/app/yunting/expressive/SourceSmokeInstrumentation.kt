package app.yunting.expressive

import android.app.Activity
import android.app.Instrumentation
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import org.json.JSONArray
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Device-only protocol checks. Returned example.invalid URIs are never played. */
class SourceSmokeInstrumentation : Instrumentation() {
    private val checks = mutableListOf<String>()
    private var platformOnly = false
    private var accountOnly = false
    private var widgetOnly = false
    private var phoneOnly = false
    private val notes = mutableListOf<String>()

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        platformOnly = arguments?.getString("platformOnly") == "true"
        accountOnly = arguments?.getString("accountOnly") == "true"
        widgetOnly = arguments?.getString("widgetOnly") == "true"
        phoneOnly = arguments?.getString("phoneOnly") == "true"
        start()
    }

    override fun onStart() {
        val result = Bundle()
        val suite = when { phoneOnly -> "phone authorization"; widgetOnly -> "widget controls"; accountOnly -> "platform authorization"; platformOnly -> "platform network"; else -> "JS source" }
        try {
            if (phoneOnly) checks += PhoneLoginDeviceChecks.run(this)
            else if (widgetOnly) checks += WidgetDeviceChecks.run(this)
            else if (accountOnly) verifyAccounts() else if (platformOnly) verifyPlatforms() else verifySources()
            result.putString("stream", "PASS $suite smoke: ${checks.size} checks.\n")
            result.putString("checks", JSONArray(checks).toString())
            result.putBoolean("passed", true)
            result.putString("notes", JSONArray(notes).toString())
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("stream", "FAIL $suite smoke after ${checks.size} checks: ${error.message}\n")
            result.putString("checks", JSONArray(checks).toString())
            result.putString("exception", error.stackTraceToString().take(5000))
            result.putBoolean("passed", false)
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun verifyAccounts() {
        runOnMainSync { SourceCatalog.initialize(targetContext) }
        val basicQq = QqMusicBackend.inspectCredential("uin=o123456; skey=browser-session")
        verify(!basicQq.optBoolean("musicReady"), "QQ website cookie alone cannot authenticate the music account")
        val qq = QqMusicBackend.inspectCredential("qqmusic_uin=123456; qm_keyst=fixture-music-ticket")
        verify(qq.optBoolean("musicReady"), "QQ music-specific ticket is recognized")
        verify(qq.optInt("loginType") == 2, "QQ music tickets use the QQ login type")
        val wx = QqMusicBackend.inspectCredential("musicid=0; str_musicid=123456; qm_keyst=W_X_fixture; login_type=1")
        verify(wx.optString("uid") == "123456" && wx.optInt("loginType") == 1 && wx.optBoolean("musicReady"),
            "WeChat music ticket recognizes str_musicid and does not reuse the browser login_type")
        verify(!QqMusicBackend.inspectProfile(org.json.JSONObject("{}"), "123456").optBoolean("verified"),
            "empty QQ response cannot verify an account")
        verify(!QqMusicBackend.inspectProfile(org.json.JSONObject("{\"banner\":{\"title\":\"promotion\"}}"), "123456").optBoolean("verified"),
            "QQ banners cannot impersonate a signed-in profile")
        verify(QqMusicBackend.inspectProfile(org.json.JSONObject("{\"info\":{\"nick\":\"fixture user\",\"logo\":\"https://pic6.y.qq.com/qqmusic/avatar/fixture/140\"}}"), "123456").optBoolean("verified"),
            "actual QQ info/nick profile shape is accepted")
        verify(!QqMusicBackend.inspectProfile(org.json.JSONObject("{\"musicid\":654321,\"info\":{\"nick\":\"other account\"}}"), "123456").optBoolean("verified"),
            "mismatched QQ identity cannot verify the current ticket")
        val qs = QishuiMusicBackend.accountStatus()
        verify(!qs.optBoolean("loggedIn") || qs.optBoolean("verified"), "Qishui logged-in state requires server verification")
        val qr = QishuiMusicBackend.beginLogin()
        val id = qr.getString("id")
        try {
            verify(!qr.has("token") && !qr.has("cookies"), "Qishui QR response keeps passport secrets inside backend")
            val data = android.util.Base64.decode(qr.getString("imageData").substringAfter(','), android.util.Base64.DEFAULT)
            verify(android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size) != null, "official Qishui QR image decodes")
            verify(qr.getLong("expiresAt") > System.currentTimeMillis(), "Qishui login expiry is normalized to the device clock")
            val waiting = QishuiMusicBackend.pollLogin(id)
            verify(waiting.optString("state") in setOf("new", "scanned", "confirmed", "expired", "cancelled", "error"),
                "Qishui official poll returns a supported login state")
            verify(!waiting.optBoolean("loggedIn") || waiting.optBoolean("verified"), "QR confirmation alone cannot claim account verification")
        } finally { QishuiMusicBackend.cancelLogin(id) }
        verify(QishuiMusicBackend.pollLogin(id).optString("state") == "expired", "cancelled Qishui login sessions are removed")
    }

    private fun verifyPlatforms() {
        runOnMainSync { SourceCatalog.initialize(targetContext) }
        try {
            val qq = PlatformCatalog.search(MusicSourceMode.QQ, "周杰伦")
            verify(qq.isNotEmpty() && qq.all { it.id.startsWith("qq:") }, "QQ official search returns namespaced songs")
            verify(PlatformCatalog.sourceTrack(qq.first().id) != null, "QQ raw metadata is available to LX adapters")
            val qqComments = SourceCatalog.songComments(qq.first().id, 5)
            verify(qqComments.recent.isNotEmpty() || qqComments.popular.isNotEmpty(), "QQ song comments load through SourceCatalog")
            val qqDiscovery = SourceCatalog.discover(MusicSourceMode.QQ)
            verify(qqDiscovery.isNotEmpty(), "QQ mode discovery returns toplist songs")
            val qqFeatured = SourceCatalog.featuredPicks(MusicSourceMode.QQ)
            verify(qqFeatured.isNotEmpty(), "QQ mode featured picks return toplists")
            val qqArtists = SourceCatalog.search(MusicSourceMode.QQ, "周杰伦", SearchKind.Artists)
            verify(qqArtists.entries.isNotEmpty(), "QQ artist search returns results")
            val qqAlbums = SourceCatalog.search(MusicSourceMode.QQ, "叶惠美", SearchKind.Albums)
            verify(qqAlbums.entries.isNotEmpty(), "QQ album search returns results")
            verify(QqMusicBackend.curatedCategories().isNotEmpty(), "QQ curated playlist categories load")
        } catch (unavailable: IOException) { notes += "QQ search unavailable on this device without a verified authorized session" }
        val kg = PlatformCatalog.search(MusicSourceMode.Kugou, "稻香")
        verify(kg.isNotEmpty() && kg.all { it.id.startsWith("kugou:") }, "Kugou official search returns namespaced songs")
        verify(SourceCatalog.discover(MusicSourceMode.Kugou).isNotEmpty(), "Kugou mode discovery returns rank songs")
        verify(SourceCatalog.featuredPicks(MusicSourceMode.Kugou).isNotEmpty(), "Kugou mode featured picks return playlists")
        verify(SourceCatalog.search(MusicSourceMode.Kugou, "周杰伦", SearchKind.Artists).entries.isNotEmpty(), "Kugou artist search returns results")
        verify(SourceCatalog.search(MusicSourceMode.Kugou, "魔杰座", SearchKind.Albums).entries.isNotEmpty(), "Kugou album search returns results")
        verify(PlatformCatalog.kugouArtistProfile("3520").hotSongs.isNotEmpty(), "Kugou artist profile loads hot songs")
        verify(PlatformCatalog.kugouAlbumDetail("960399").songs.isNotEmpty(), "Kugou album detail loads tracks")
        verify(PlatformCatalog.kugouCuratedCategories().isNotEmpty(), "Kugou curated playlist categories load")
        val freeId = "kugou:5126B551BD6C3E4C82E64474E223C94B:0"
        val kgUri = SourceCatalog.playbackUri(freeId)
        verify(kgUri.scheme == "https", "Kugou free sample returns a secure stream")
        val qs = PlatformCatalog.search(MusicSourceMode.Qishui, "7688990083363162121")
        verify(qs.size == 1 && qs.single().id == "qishui:7688990083363162121", "Qishui public song ID returns its own metadata")
        val qsUri = SourceCatalog.playbackUri(qs.single().id)
        verify(qsUri.scheme == "https", "Qishui free sample returns an unencrypted secure stream")
        verify(SourceCatalog.lyrics(qs.single().id).isNotEmpty(), "Qishui lyrics parse to timestamped native lines")
        verify(SourceCatalog.songComments(qs.single().id, 5).recent.isNotEmpty(), "Qishui song comments load through SourceCatalog")
        verify(SourceCatalog.discover(MusicSourceMode.Qishui).isNotEmpty(), "Qishui mode discovery returns chart tracks")
        listOf(kgUri, qsUri).forEach { uri ->
            val connection = java.net.URL(uri.toString()).openConnection() as java.net.HttpURLConnection
            try {
                connection.connectTimeout = 15000
                connection.readTimeout = 15000
                connection.setRequestProperty("Range", "bytes=0-1023")
                val status = connection.responseCode
                verify(status in listOf(200, 206), "platform stream responds to media range request")
                connection.inputStream.use { verify(it.read(ByteArray(1024)) > 0, "platform stream delivers audio bytes") }
            } finally { connection.disconnect() }
        }
    }

    private fun verifySources() {
        runOnMainSync { SourceCatalog.initialize(targetContext) }
        val originalIds = JsMusicSources.list().map(JsSourceInfo::id).toSet()
        val preferences = targetContext.getSharedPreferences("imported-music-sources", 0)
        val originalActive = preferences.getString("active", null)
        val added = mutableSetOf<String>()
        val temporaryFiles = mutableListOf<File>()
        val nonce = UUID.randomUUID().toString()
        require(originalIds.size <= 17) { "At least three spare source slots are required; no user source was removed." }

        fun file(name: String, bytes: ByteArray): File = File(targetContext.cacheDir, "source-smoke-$nonce-$name.js").also {
            it.writeBytes(bytes)
            temporaryFiles += it
        }
        fun install(name: String, text: String): JsSourceInfo {
            val source = JsMusicSources.importScript(Uri.fromFile(file(name, text.toByteArray(Charsets.UTF_8))))
            require(source.id !in originalIds) { "Fixture unexpectedly collides with a pre-existing source" }
            added += source.id
            return source
        }
        fun reject(name: String, action: () -> Unit) {
            val error = runCatching(action).exceptionOrNull()
            verify(error is IOException, "$name is rejected with an IO error")
        }

        try {
            reject("empty JS") { JsMusicSources.importScript(Uri.fromFile(file("empty", byteArrayOf()))) }
            reject("invalid UTF-8") { JsMusicSources.importScript(Uri.fromFile(file("encoding", byteArrayOf(0xff.toByte())))) }
            reject("oversized JS") { JsMusicSources.importScript(Uri.fromFile(file("oversize", ByteArray(2 * 1024 * 1024 + 1) { 32 }))) }
            reject("syntax error") { install("syntax", "module.exports = {") }
            reject("unknown source contract") { install("unknown", "module.exports = {notASource: true}; // $nonce") }
            reject("unsupported dependency") { install("dependency", "require('not-a-supported-module'); // $nonce") }
            verify(JsMusicSources.list().map(JsSourceInfo::id).toSet() == originalIds, "invalid imports do not register sources")

            var mainThreadError: Throwable? = null
            runOnMainSync {
                mainThreadError = runCatching { JsMusicSources.importScript(Uri.EMPTY) }.exceptionOrNull()
            }
            verify(mainThreadError is IOException && mainThreadError?.message?.contains("后台") == true,
                "blocking source operations reject the UI thread")

            val musicFree = install("musicfree", musicFreeFixture(nonce))
            verify(musicFree.format == "MusicFree", "MusicFree metadata is detected")
            verify(musicFree.canSearch && musicFree.canLyric, "MusicFree search and lyric capabilities are detected")
            verify(JsMusicSources.active()?.id == musicFree.id, "import selects the new source")
            val songs = JsMusicSources.search("roundtrip")
            verify(songs.size == 1 && songs.single().title == "Smoke roundtrip", "async MusicFree search returns native songs")
            val song = songs.single()
            verify(song.id.startsWith("js:${musicFree.id}:"), "MusicFree song IDs retain the script namespace")
            verify(song.artist == "Protocol fixture" && song.album == "Test album", "song metadata is preserved")
            verify(song.mediaItem().localConfiguration?.uri?.lastPathSegment == song.id, "Media3 URI preserves namespaced IDs")
            verify(SourceCatalog.onlineId(song.id), "queue resolver accepts the namespaced source ID")

            val stream = JsMusicSources.playbackUri(song.id, PlaybackQuality.High)
            verify(stream.host == "example.invalid" && stream.getQueryParameter("quality") == "standard", "MusicFree source resolution maps quality")
            verify(JsMusicSources.playbackHeaders(song.id)["X-Source-Smoke"] == "fixture", "media request headers cross the bridge")
            verify(JsMusicSources.playbackHeaders(song.id)["User-Agent"] == "Yunting-Smoke-Fixture", "media User-Agent is retained")
            verify("X-Unsafe" !in JsMusicSources.playbackHeaders(song.id), "CRLF media header values are removed")
            val lyrics = JsMusicSources.lyrics(song.id)
            verify(lyrics.map(LyricLine::timeMs) == listOf(0L, 1500L, 3000L), "LRC timestamps are sorted and deduplicated")
            verify(lyrics.first().translation == "translation zero" && lyrics[1].text == "line one", "lyric translation and text survive the bridge")

            verify(JsMusicSources.search("axios").single().title == "Smoke axios", "axios promise uses the native bridge and rejects HTTP before network access")
            verify(JsMusicSources.search("fetch").single().title == "Smoke fetch", "fetch rejects file URLs through the restricted bridge")
            val insecure = JsMusicSources.search("insecure").single()
            reject("non-HTTPS media URI") { JsMusicSources.playbackUri(insecure.id, PlaybackQuality.Default) }

            val pool = Executors.newFixedThreadPool(2)
            try {
                val first = pool.submit<List<Song>> { JsMusicSources.search("parallel-a") }
                val second = pool.submit<List<Song>> { JsMusicSources.search("parallel-b") }
                verify(first.get(15, TimeUnit.SECONDS).single().title == "Smoke parallel-a" &&
                    second.get(15, TimeUnit.SECONDS).single().title == "Smoke parallel-b", "parallel JS responses are matched to their own calls")
            } finally { pool.shutdownNow() }
            val timeoutStarted = SystemClock.elapsedRealtime()
            val timeoutError = runCatching { JsMusicSources.search("timeout") }.exceptionOrNull()
            verify(timeoutError is IOException && timeoutError.message?.contains("超时") == true,
                "a non-resolving JS promise fails with a timeout IO error")
            verify(SystemClock.elapsedRealtime() - timeoutStarted in 20_000L..45_000L,
                "the source timeout remains bounded near the configured 25 seconds")
            verify(JsMusicSources.search("roundtrip").single().title == "Smoke roundtrip",
                "a regular retry recreates the timed-out runtime without manual source selection")
            JsMusicSources.select(musicFree.id)
            verify(JsMusicSources.playbackUri(song.id, PlaybackQuality.Standard).getQueryParameter("quality") == "low",
                "track metadata persists when its runtime is recreated")

            val lx = install("lx", lxFixture(nonce))
            verify(lx.format == "LX" && lx.sources.toSet() == setOf("tx", "kg"), "LX initialized sources are detected")
            val lxSong = JsMusicSources.search("roundtrip").single()
            verify(lxSong.id.startsWith("js:${lx.id}:"), "LX search retains the script namespace")
            val lxStream = JsMusicSources.playbackUri(lxSong.id, PlaybackQuality.Lossless)
            verify(lxStream.getQueryParameter("source") == "tx" && lxStream.getQueryParameter("quality") == "128k",
                "LX request receives the track source and supported-quality fallback")
            val lxLyrics = JsMusicSources.lyrics(lxSong.id)
            verify(lxLyrics.single().text == "LX lyric" && lxLyrics.single().translation == "LX translation", "LX lyric requests and translations roundtrip")
            reject("undeclared LX source") { JsMusicSources.search("unknown-source") }
            reject("missing source in a multi-source LX search") { JsMusicSources.search("missing-source") }

            val asynchronous = install("lx-async", asyncLxFixture(nonce))
            verify(asynchronous.format == "LX" && asynchronous.sources == listOf("tx"), "standard LX asynchronous initialization completes")
            verify(asynchronous.canSearch, "standard LX source declares the native search fallback")

            JsMusicSources.remove(asynchronous.id)
            verify(JsMusicSources.list().none { it.id == asynchronous.id }, "removing a source updates the source inventory")
            reject("removed source selection") { JsMusicSources.select(asynchronous.id) }
            JsMusicSources.select(musicFree.id)
            verify(JsMusicSources.playbackUri(song.id, PlaybackQuality.High).host == "example.invalid", "other script tracks remain resolvable after source switches")
        } finally {
            added.forEach { id -> if (id !in originalIds) JsMusicSources.remove(id) }
            temporaryFiles.forEach { it.delete() }
            if (originalActive != null && JsMusicSources.list().any { it.id == originalActive }) {
                JsMusicSources.select(originalActive)
            } else if (originalActive == null) {
                preferences.edit().remove("active").commit()
            }
            check(JsMusicSources.list().map(JsSourceInfo::id).toSet() == originalIds) { "Original source inventory was not restored" }
            check(preferences.getString("active", null) == originalActive) { "Original active source was not restored" }
        }
        verify(true, "original source inventory and active selection are restored")
    }

    private fun verify(condition: Boolean, label: String) {
        check(condition) { label }
        checks += label
    }

    private fun musicFreeFixture(nonce: String) = """
        /* @name Source smoke MusicFree $nonce */
        const axios = require('axios');
        const crypto = require('crypto-js');
        const qs = require('qs');
        const Bytes = require('buffer').Buffer;
        if (crypto.MD5('abc').toString() !== '900150983cd24fb0d6963f7d28e17f72') throw new Error('crypto-js MD5 failed');
        if (Bytes.from(Bytes.from('云听😀').toString('base64'), 'base64').toString() !== '云听😀') throw new Error('Buffer UTF-8/base64 failed');
        if (Bytes.from('ff0080', 'hex').toString('hex') !== 'ff0080') throw new Error('Buffer hex failed');
        if (qs.parse(qs.stringify({a: 'a b', b: '中文'})).b !== '中文') throw new Error('querystring failed');
        if (typeof axios.create !== 'function' || typeof axios.get !== 'function') throw new Error('axios host missing');
        if (typeof Android !== 'undefined' || typeof java !== 'undefined' || typeof __sourceNative.getClass !== 'undefined') throw new Error('unexpected Android reflection API');
        if (document.cookie !== '') throw new Error('source origin unexpectedly contains cookies');
        module.exports = {
          platform: 'Source smoke MusicFree $nonce', version: '1.0.0',
          async search(query, page, type) {
            if (page !== 1 || type !== 'music') throw new Error('invalid search arguments');
            if (query === 'timeout') return new Promise(() => {});
            if (query === 'axios') {
              let denied = false;
              try { await axios.create({baseURL: 'http://example.invalid'}).get('/private', {params: {q:'smoke'}}); }
              catch (error) { denied = /HTTPS/.test(String(error.message)); }
              if (!denied) throw new Error('HTTP bridge did not deny request');
            }
            if (query === 'fetch') {
              let denied = false;
              try { await fetch('file:///data/local/tmp/source-smoke-do-not-read'); }
              catch (error) { denied = /HTTPS/.test(String(error.message)); }
              if (!denied) throw new Error('file bridge did not deny request');
            }
            await new Promise(resolve => setTimeout(resolve, 15));
            return {data:[{id:'track/with:separators/' + query, title:'Smoke ' + query, artist:'Protocol fixture', album:'Test album', artwork:'', insecure:query === 'insecure'}], isEnd:true};
          },
          async getMediaSource(item, quality) {
            return {url:item.insecure ? 'file:///data/local/tmp/not-media' : 'https://example.invalid/audio.mp3?quality=' + quality,
              headers:{'X-Source-Smoke':'fixture', 'X-Unsafe':'bad\r\nheader'}, userAgent:'Yunting-Smoke-Fixture'};
          },
          async getLyric() {
            return {rawLrc:'[00:03.000]line three\n[00:00.000]line zero\n[00:01.500]line one\n[00:01.500]duplicate',
              translation:'[00:00.000]translation zero\n[00:01.500]translation one'};
          }
        };
    """.trimIndent()

    private fun lxFixture(nonce: String) = """
        /* @name Source smoke LX $nonce */
        const {EVENT_NAMES, on, send, utils} = lx;
        if (utils.crypto.md5('abc') !== '900150983cd24fb0d6963f7d28e17f72') throw new Error('LX crypto host failed');
        if (utils.buffer.bufToString(utils.buffer.from('中文'), 'utf8') !== '中文') throw new Error('LX buffer failed');
        on(EVENT_NAMES.request, async ({source, action, info}) => {
          if (source !== 'tx' || info.musicInfo.id !== 'lx-track') throw new Error('LX track metadata/source missing');
          if (action === 'musicUrl') return 'https://example.invalid/lx.mp3?source=' + source + '&quality=' + info.type;
          if (action === 'lyric') return {lyric:'[00:01.000]LX lyric', tlyric:'[00:01.000]LX translation'};
          throw new Error('unexpected LX action');
        });
        send(EVENT_NAMES.inited, {sources:{
          tx:{name:'fixture tx',type:'music',actions:['musicUrl','lyric'],qualitys:['128k']},
          kg:{name:'fixture kg',type:'music',actions:['musicUrl','lyric'],qualitys:['128k']}
        }});
        module.exports = {search: async (query) => ({data:[Object.assign({id:'lx-track',title:'LX song',artist:'LX fixture'},
          query === 'missing-source' ? {} : {source:query === 'unknown-source' ? 'undeclared' : 'tx'})], isEnd:true})};
    """.trimIndent()

    private fun asyncLxFixture(nonce: String) = """
        /* @name Source smoke asynchronous LX $nonce */
        lx.on(lx.EVENT_NAMES.request, async () => 'https://example.invalid/lx.mp3');
        setTimeout(() => lx.send(lx.EVENT_NAMES.inited, {sources:{
          tx:{name:'fixture tx',type:'music',actions:['musicUrl'],qualitys:['128k']}
        }}), 30);
    """.trimIndent()
}
