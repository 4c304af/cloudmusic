package app.yunting.expressive

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.JsPromptResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.Keep
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.Charset
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher

internal data class JsSourceInfo(
    val id: String,
    val name: String,
    val format: String,
    val detail: String,
    val canSearch: Boolean = true,
    val canLyric: Boolean = false,
    val sources: List<String> = emptyList(),
)

/** Imported code sees a purpose-built JS host, not the app's accounts or Android objects. */
internal object JsMusicSources {
    private const val MAX_SCRIPT_BYTES = 2 * 1024 * 1024
    private const val MAX_NETWORK_BYTES = 4 * 1024 * 1024
    private const val TIMEOUT_SECONDS = 25L
    private val main = Handler(Looper.getMainLooper())
    private val engineLock = Any()
    private val engines = LinkedHashMap<String, ScriptEngine>(4, .75f, true)
    private val mediaHeaders = ConcurrentHashMap<String, Map<String, String>>()
    private val network = Executors.newFixedThreadPool(3) { task ->
        Thread(task, "YuntingScriptNetwork").apply { isDaemon = true }
    }
    @Volatile private var application: Context? = null
    private val context: Context get() = application ?: throw IOException("音源管理尚未初始化")
    private val prefs get() = context.getSharedPreferences("imported-music-sources", Context.MODE_PRIVATE)
    private val folder get() = File(context.filesDir, "music-sources").apply { mkdirs() }

    fun initialize(context: Context) { application = context.applicationContext }

    fun list(): List<JsSourceInfo> = runCatching {
        val entries = JSONArray(prefs.getString("scripts", "[]"))
        (0 until entries.length()).mapNotNull { index ->
            val item = entries.optJSONObject(index) ?: return@mapNotNull null
            val id = item.optString("id")
            if (!validId(id) || !File(folder, "$id.js").isFile) return@mapNotNull null
            JsSourceInfo(id, item.optString("name"), item.optString("format"), item.optString("detail"),
                item.optBoolean("canSearch"), item.optBoolean("canLyric"), item.optJSONArray("sources").strings())
        }
    }.getOrDefault(emptyList())

    fun active(): JsSourceInfo? = list().find { it.id == prefs.getString("active", null) }

    fun select(id: String) {
        if (list().none { it.id == id }) throw IOException("这个音源已被移除，请重新导入")
        prefs.edit().putString("active", id).apply()
        closeRuntimes()
    }

    fun `import`(uri: Uri): JsSourceInfo = importScript(uri)

    fun importScript(uri: Uri): JsSourceInfo {
        requireWorker()
        val bytes = context.contentResolver.openInputStream(uri)?.use { readLimited(it, MAX_SCRIPT_BYTES) }
            ?: throw IOException("无法读取所选 JS 文件")
        if (bytes.isEmpty()) throw IOException("音源文件为空")
        val script = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        } catch (_: Exception) { throw IOException("请使用 UTF-8 编码的 JS 音源文件") }
        val id = hash(bytes).take(24)
        val previous = list()
        if (previous.none { it.id == id } && previous.size >= 20) throw IOException("最多保存 20 个音源，请先移除不使用的音源")
        val metadata = ScriptEngine(id, script).use { it.metadata() }
        val sources = metadata.optJSONArray("sources").strings()
        val fallbackSearch = metadata.optString("format") == "LX" && sources.any { it in setOf("tx", "kg", "wy") }
        val info = JsSourceInfo(id, metadata.optString("name").ifBlank { "未命名音源" }.take(100),
            metadata.optString("format"), metadata.optString("detail").take(300),
            metadata.optBoolean("search") || fallbackSearch, metadata.optBoolean("lyric"), sources)
        File(folder, "$id.js").writeText(script, Charsets.UTF_8)
        saveList(previous.filterNot { it.id == id } + info)
        select(id)
        return info
    }

    fun remove(id: String) {
        if (!validId(id)) return
        synchronized(engineLock) { engines.remove(id)?.close() }
        File(folder, "$id.js").delete()
        val tracks = File(folder, "tracks/$id")
        if (tracks.canonicalPath.startsWith(folder.canonicalPath + File.separator)) tracks.deleteRecursively()
        mediaHeaders.keys.filter { it.startsWith("js:$id:") }.forEach(mediaHeaders::remove)
        val remaining = list().filterNot { it.id == id }
        saveList(remaining)
        if (prefs.getString("active", null) == id) {
            prefs.edit().putString("active", remaining.firstOrNull()?.id).apply()
        }
    }

    fun search(query: String): List<Song> {
        requireWorker()
        val info = active() ?: throw IOException("请先在设置中导入并选择 JS 音源")
        val engine = engine(info.id)
        if (info.format == "LX" && !engine.metadata().optBoolean("search")) return searchLx(info, query)
        val value = engine.call("search", JSONArray().put(query).put(1).put("music"))
        val data = when (value) {
            is JSONArray -> value
            is JSONObject -> value.optJSONArray("data") ?: value.optJSONArray("songs") ?: value.optJSONArray("list")
            else -> null
        } ?: throw IOException("音源没有返回有效的歌曲列表")
        return (0 until minOf(data.length(), 80)).mapNotNull { index ->
            val raw = data.optJSONObject(index) ?: return@mapNotNull null
            val title = text(raw, "title", "name", "songName", "songname")
            if (title.isBlank()) return@mapNotNull null
            val originalId = text(raw, "id", "songmid", "hash").ifBlank { hash(raw.toString().toByteArray()).take(24) }
            val id = songId(info.id, originalId)
            val track = JSONObject().put("item", raw)
            if (info.format == "LX") {
                val source = text(raw, "source").ifBlank { info.sources.singleOrNull().orEmpty() }
                if (source !in info.sources) throw IOException("洛雪音源的搜索结果缺少有效的平台 source 字段")
                track.put("source", source).put("nativeId", text(raw, "nativeId", "songId", "id"))
            }
            saveTrack(info.id, id, track)
            Song(id, title, text(raw, "artist", "singer", "author").ifBlank { artistNames(raw) },
                text(raw, "album", "albumName"), secureUrl(text(raw, "artwork", "cover", "picUrl", "img"))?.toString().orEmpty())
        }.distinctBy(Song::id)
    }

    private fun searchLx(info: JsSourceInfo, query: String): List<Song> {
        val songs = mutableListOf<Song>()
        var failure: Exception? = null
        for (source in info.sources.filter { it in setOf("tx", "kg", "wy") }) {
            try {
                val found = when (source) {
                    "tx" -> PlatformCatalog.search(MusicSourceMode.QQ, query)
                    "kg" -> PlatformCatalog.search(MusicSourceMode.Kugou, query)
                    else -> Catalog.search(query)
                }
                found.take(35).forEach { song ->
                    val id = songId(info.id, "$source:${song.id}")
                    val raw = if (source == "wy") JSONObject() else PlatformCatalog.sourceTrack(song.id) ?: JSONObject()
                    val item = lxTrack(source, song, raw)
                    saveTrack(info.id, id, JSONObject().put("item", item).put("source", source).put("nativeId", song.id))
                    songs += song.copy(id = id)
                }
            } catch (error: Exception) { failure = error }
        }
        if (songs.isEmpty() && failure != null) throw IOException("音源检索失败：${failure.message.orEmpty().take(100)}", failure)
        if (songs.isEmpty() && info.sources.none { it in setOf("tx", "kg", "wy") }) {
            throw IOException("该 LX 脚本仅提供播放解析；暂不支持它声明的平台搜索")
        }
        return songs.distinctBy(Song::id)
    }

    fun playbackUri(id: String, quality: PlaybackQuality): Uri {
        requireWorker()
        val pluginId = pluginId(id)
        val track = readTrack(pluginId, id)
        val engine = engine(pluginId)
        val item = track.getJSONObject("item")
        val value = if (engine.metadata().optString("format") == "LX") {
            engine.call("lx", JSONArray().put(track.getString("source")).put("musicUrl").put(
                JSONObject().put("type", lxQuality(quality)).put("musicInfo", item)))
        } else {
            engine.call("getMediaSource", JSONArray().put(item).put(musicFreeQuality(quality)))
        }
        val url = if (value is String) value else (value as? JSONObject)?.optString("url").orEmpty()
        val result = secureUrl(url) ?: throw IOException("音源没有返回可播放的 HTTPS 地址")
        val headers = (value as? JSONObject)?.optJSONObject("headers")?.let { fields ->
            fields.keys().asSequence().mapNotNull { key ->
                val entry = fields.opt(key) as? String ?: return@mapNotNull null
                if (key.contains('\n') || key.contains('\r') || entry.contains('\n') || entry.contains('\r')) null else key to entry
            }.toMap()
        }.orEmpty().toMutableMap()
        (value as? JSONObject)?.optString("userAgent")?.takeIf(String::isNotBlank)?.let { headers["User-Agent"] = it }
        mediaHeaders[id] = headers
        return result
    }

    fun playbackHeaders(id: String): Map<String, String> = mediaHeaders[id].orEmpty()

    fun lyrics(id: String): List<LyricLine> {
        requireWorker()
        val pluginId = pluginId(id)
        val track = readTrack(pluginId, id)
        val engine = engine(pluginId)
        val item = track.getJSONObject("item")
        val value = if (engine.metadata().optString("format") == "LX") {
            val source = track.getString("source")
            if (!engine.metadata().optJSONArray("lyricSources").strings().contains(source)) {
                val native = track.optString("nativeId")
                return if (source == "wy") Catalog.lyrics(native) else PlatformCatalog.lyrics(native)
            }
            engine.call("lx", JSONArray().put(source).put("lyric").put(JSONObject().put("musicInfo", item)))
        } else engine.call("getLyric", JSONArray().put(item))
        val raw = if (value is String) value else (value as? JSONObject)?.let { text(it, "rawLrc", "lyric", "lrc") }.orEmpty()
        val translation = (value as? JSONObject)?.let { text(it, "translation", "tlyric", "trans") }.orEmpty()
        return parseLyrics(raw, translation)
    }

    private fun parseLyrics(raw: String, translation: String): List<LyricLine> {
        val stamps = Regex("\\[(\\d+):(\\d{1,2})(?:[.:](\\d{1,3}))?]")
        fun parse(lrc: String): List<Pair<Long, String>> = lrc.lineSequence().flatMap { row ->
            val matches = stamps.findAll(row).toList()
            val line = matches.lastOrNull()?.let { row.substring(it.range.last + 1).trim() }.orEmpty()
            matches.asSequence().filter { line.isNotBlank() }.map { match ->
                val (m, s, f) = match.destructured
                (m.toLong() * 60_000 + s.toLong() * 1_000 + f.padEnd(3, '0').toLong()) to line
            }
        }.toList()
        val translated = parse(translation).toMap()
        return parse(raw).distinctBy { it.first }.sortedBy { it.first }.map { (time, line) -> LyricLine(time, line, translated[time].orEmpty()) }
    }

    private fun lxTrack(source: String, song: Song, raw: JSONObject): JSONObject {
        val pieces = song.id.split(':')
        val native = pieces.getOrNull(1) ?: song.id
        val album = raw.optJSONObject("album")
        return JSONObject(raw.toString()).apply {
            put("name", song.title); put("singer", song.artist); put("albumName", song.album); put("img", song.cover)
            put("source", source)
            when (source) {
                "tx" -> {
                    put("songmid", raw.optLong("id").takeIf { it > 0 } ?: native)
                    put("strMediaMid", raw.optJSONObject("file")?.optString("media_mid").orEmpty().ifBlank { native })
                    put("songId", native); put("mid", native)
                    put("albumId", album?.opt("mid") ?: album?.opt("id") ?: "")
                }
                "kg" -> { put("songmid", native); put("hash", native); put("albumId", pieces.getOrNull(2).orEmpty()) }
                else -> { put("songmid", song.id); put("id", song.id); put("albumId", song.albumId) }
            }
        }
    }

    private fun musicFreeQuality(quality: PlaybackQuality) = when (quality) {
        PlaybackQuality.Standard -> "low"
        PlaybackQuality.High -> "standard"
        PlaybackQuality.Lossless -> "high"
        PlaybackQuality.HiRes, PlaybackQuality.Master -> "super"
        else -> "standard"
    }
    private fun lxQuality(quality: PlaybackQuality) = when (quality) {
        PlaybackQuality.Standard -> "128k"
        PlaybackQuality.Lossless -> "flac"
        PlaybackQuality.HiRes, PlaybackQuality.Master -> "flac24bit"
        else -> "320k"
    }

    private fun saveList(sources: List<JsSourceInfo>) {
        val entries = JSONArray().apply { sources.forEach { item ->
            put(JSONObject().put("id", item.id).put("name", item.name).put("format", item.format).put("detail", item.detail)
                .put("canSearch", item.canSearch).put("canLyric", item.canLyric).put("sources", JSONArray(item.sources)))
        } }
        prefs.edit().putString("scripts", entries.toString()).apply()
    }
    private fun saveTrack(plugin: String, id: String, data: JSONObject) {
        val content = data.toString()
        if (content.toByteArray().size > 256 * 1024) throw IOException("音源返回的单曲资料过大")
        trackFile(plugin, id).writeText(content, Charsets.UTF_8)
    }
    private fun readTrack(plugin: String, id: String): JSONObject = try {
        JSONObject(trackFile(plugin, id).readText(Charsets.UTF_8))
    } catch (_: Exception) { throw IOException("这首歌的音源资料已移除，请重新搜索") }
    private fun trackFile(plugin: String, id: String): File {
        if (!validId(plugin)) throw IOException("音源编号无效")
        return File(File(folder, "tracks/$plugin").apply { mkdirs() }, hash(id.toByteArray()) + ".json")
    }
    private fun songId(plugin: String, native: String) = "js:$plugin:" + Base64.encodeToString(native.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    private fun pluginId(id: String): String = id.split(':').getOrNull(1)?.takeIf(::validId) ?: throw IOException("音源编号无效")
    private fun validId(id: String) = id.matches(Regex("[0-9a-f]{24}"))
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun JSONArray?.strings() = (0 until (this?.length() ?: 0)).mapNotNull { this?.opt(it) as? String }
    private fun text(item: JSONObject, vararg fields: String) = fields.firstNotNullOfOrNull { (item.opt(it) as? String)?.takeIf(String::isNotBlank) }.orEmpty()
    private fun artistNames(item: JSONObject): String {
        val entries = item.optJSONArray("artists") ?: item.optJSONArray("singers") ?: return ""
        return (0 until entries.length()).mapNotNull { index -> entries.optJSONObject(index)?.optString("name") }.joinToString(" / ")
    }
    private fun secureUrl(url: String): Uri? = runCatching { Uri.parse(url).takeIf { it.scheme == "https" && !it.host.isNullOrBlank() && it.userInfo == null } }.getOrNull()
    private fun requireWorker() { if (Looper.myLooper() == Looper.getMainLooper()) throw IOException("音源操作需要在后台执行") }
    private fun closeRuntimes() = synchronized(engineLock) { engines.values.forEach(ScriptEngine::close); engines.clear() }
    private fun engine(id: String): ScriptEngine {
        requireWorker()
        return synchronized(engineLock) {
            if (engines[id]?.isClosed() == true) engines.remove(id)
            engines[id] ?: run {
                if (list().none { it.id == id }) throw IOException("歌曲所用的 JS 音源已被移除")
                if (engines.size >= 2) engines.remove(engines.keys.first())?.close()
                ScriptEngine(id, File(folder, "$id.js").readText(Charsets.UTF_8)).also { engines[id] = it }
            }
        }
    }

    private class ScriptEngine(private val id: String, script: String) : AutoCloseable {
        private val pending = ConcurrentHashMap<String, CompletableFuture<Any?>>()
        private val sequence = AtomicLong()
        private val requests = ConcurrentHashMap<String, HttpURLConnection>()
        private val initialized = CompletableFuture<Any?>()
        @Volatile private var closed = false
        @Volatile private var view: WebView? = null
        private val metadata: JSONObject

        fun isClosed(): Boolean = closed

        init {
            pending["init"] = initialized
            val header = Regex("@name\\s+([^\\r\\n*]+)").find(script)?.groupValues?.get(1)?.trim().orEmpty()
            val scriptInfo = JSONObject().put("name", header).put("description", "").put("version", "1.0").put("author", "")
            val code = Base64.encodeToString(script.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val crypto = context.assets.open("music-source/crypto-js-4.2.0.min.js").bufferedReader().use { it.readText() }
            val host = context.assets.open("music-source/host.js").bufferedReader().use { it.readText() }
            val document = "<!doctype html><html><head><meta charset='utf-8'><meta http-equiv='Content-Security-Policy' content=\"default-src 'none'; script-src 'unsafe-inline' 'unsafe-eval'; connect-src 'none';\"></head><body><script>$crypto</script><script>$host</script></body></html>"
            main.post { create(document, code, scriptInfo) }
            metadata = try { await(initialized) as? JSONObject ?: throw IOException("JS 音源未返回初始化信息") }
            catch (error: Exception) { close(); throw error }
        }

        fun metadata(): JSONObject = metadata

        fun call(name: String, args: JSONArray): Any? {
            requireWorker()
            if (closed) throw IOException("音源已切换，请重试")
            val key = sequence.incrementAndGet().toString()
            val completion = CompletableFuture<Any?>()
            pending[key] = completion
            main.post {
                if (closed) completion.completeExceptionally(IOException("音源已切换，请重试"))
                else view?.evaluateJavascript("__cloudCall(${JSONObject.quote(key)},${JSONObject.quote(name)},$args)", null)
            }
            return try { await(completion) }
            catch (error: IOException) { if (error.cause is TimeoutException) close(); throw error }
            finally { pending.remove(key) }
        }

        private fun await(future: CompletableFuture<Any?>): Any? = try {
            future.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (error: TimeoutException) { throw IOException("JS 音源响应超时，请更换音源或重试", error) }
        catch (error: ExecutionException) { throw IOException(error.cause?.message ?: "JS 音源运行失败", error.cause) }
        catch (error: InterruptedException) { Thread.currentThread().interrupt(); throw IOException("音源请求已取消", error) }

        @SuppressLint("SetJavaScriptEnabled")
        private fun create(document: String, code: String, info: JSONObject) {
            if (closed) return
            try {
                view = WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.domStorageEnabled = false
                    settings.databaseEnabled = false
                    settings.blockNetworkLoads = true
                    settings.blockNetworkImage = true
                    settings.javaScriptCanOpenWindowsAutomatically = false
                    settings.setSupportMultipleWindows(false)
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    @Suppress("DEPRECATION")
                    settings.allowFileAccessFromFileURLs = false
                    @Suppress("DEPRECATION")
                    settings.allowUniversalAccessFromFileURLs = false
                    addJavascriptInterface(SourceBridge(), "__sourceNative")
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?) = true
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse =
                            WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                        override fun onPageFinished(view: WebView?, url: String?) {
                            if (!closed) view?.evaluateJavascript("__cloudLoad(${JSONObject.quote(code)},${JSONObject.quote(info.toString())})", null)
                        }
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean { result?.cancel(); return true }
                        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean { result?.cancel(); return true }
                        override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?): Boolean { result?.cancel(); return true }
                    }
                    loadDataWithBaseURL("https://$id.source.invalid/", document, "text/html", "UTF-8", null)
                }
            } catch (error: Exception) { initialized.completeExceptionally(IOException("无法启动 JS 运行环境，请检查 Android System WebView", error)) }
        }

        @Keep
        private inner class SourceBridge {
            @JavascriptInterface fun complete(key: String, value: String) {
                val completion = pending.remove(key) ?: return
                if (value.length > MAX_NETWORK_BYTES) { completion.completeExceptionally(IOException("音源返回的数据过大")); return }
                try {
                    val response = JSONObject(value)
                    if (response.optBoolean("ok")) completion.complete(response.opt("value").takeUnless { it == JSONObject.NULL })
                    else completion.completeExceptionally(IOException(response.optString("error", "音源执行失败").take(300)))
                } catch (_: Exception) { completion.completeExceptionally(IOException("音源返回的数据无法解析")) }
            }

            @JavascriptInterface fun request(key: String, input: String) {
                if (closed || input.length > MAX_SCRIPT_BYTES) return
                network.execute {
                    val envelope = try {
                        val response = requestJson(JSONObject(input), key, requests)
                        JSONObject().put("ok", true).put("value", response)
                    } catch (error: Exception) { JSONObject().put("ok", false).put("error", error.message?.take(200) ?: "音源网络请求失败") }
                    if (!closed) main.post { if (!closed) view?.evaluateJavascript("__cloudNetwork(${JSONObject.quote(key)},${JSONObject.quote(envelope.toString())})", null) }
                }
            }

            @JavascriptInterface fun cancel(key: String) { requests.remove(key)?.disconnect() }

            /** Pure byte transforms only; no Android/account/file object crosses the bridge. */
            @JavascriptInterface fun crypto(operation: String, input: String, key: String): String = try {
                when (operation) {
                    "random" -> Base64.encodeToString(ByteArray(input.toInt().coerceIn(0, 65536)).apply { SecureRandom().nextBytes(this) }, Base64.NO_WRAP)
                    "rsa" -> {
                        val pem = key.replace(Regex("-----[^-]+-----|\\s"), "")
                        val publicKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.decode(pem, Base64.DEFAULT)))
                        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding").apply { init(Cipher.ENCRYPT_MODE, publicKey) }
                        Base64.encodeToString(cipher.doFinal(Base64.decode(input, Base64.DEFAULT)), Base64.NO_WRAP)
                    }
                    else -> throw IOException("暂不支持该加密方法")
                }
            } catch (_: Exception) { "" }
        }

        override fun close() {
            if (closed) return
            closed = true
            pending.values.forEach { it.completeExceptionally(IOException("音源运行环境已关闭")) }
            pending.clear()
            requests.values.forEach { runCatching { it.disconnect() } }
            requests.clear()
            main.post { view?.apply { removeJavascriptInterface("__sourceNative"); stopLoading(); destroy() }; view = null }
        }
    }

    private fun requestJson(input: JSONObject, id: String, active: ConcurrentHashMap<String, HttpURLConnection>): JSONObject {
        var url = URL(input.getString("url"))
        var headers = input.optJSONObject("headers") ?: JSONObject()
        var method = input.optString("method", "GET").uppercase()
        var body = input.optString("body", "")
        val timeout = input.optInt("timeout", 15000).coerceIn(1000, 20000)
        repeat(6) { attempt ->
            if (url.protocol != "https" || url.host.isBlank() || url.userInfo != null) throw IOException("音源网络请求只支持 HTTPS 地址")
            val connection = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = timeout; readTimeout = timeout; requestMethod = method; instanceFollowRedirects = false
                setRequestProperty("User-Agent", "Yunting-Music-Source/1.0")
                headers.keys().forEach { key ->
                    val value = headers.optString(key)
                    if (!key.contains('\r') && !key.contains('\n') && !value.contains('\r') && !value.contains('\n')
                        && key.lowercase() !in setOf("host", "content-length", "connection")) setRequestProperty(key, value)
                }
                if (method !in setOf("GET", "HEAD") && body.isNotEmpty()) {
                    doOutput = true
                    if (getRequestProperty("Content-Type") == null) setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            active[id] = connection
            try {
                if (connection.doOutput) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = connection.responseCode
                if (code in setOf(301, 302, 303, 307, 308)) {
                    val next = connection.getHeaderField("Location") ?: throw IOException("音源返回了无效跳转")
                    val redirected = URL(url, next)
                    if (!url.host.equals(redirected.host, ignoreCase = true)) {
                        headers = JSONObject(headers.toString()).apply { keys().asSequence().filter { it.lowercase() in setOf("authorization", "cookie") }.toList().forEach { remove(it) } }
                    }
                    url = redirected
                    if (code == 303 || ((code == 301 || code == 302) && method == "POST")) { method = "GET"; body = "" }
                    if (attempt == 5) throw IOException("音源跳转次数过多")
                } else {
                    val stream = if (code in 200..399) connection.inputStream else connection.errorStream
                    val bytes = stream?.use { readLimited(it, MAX_NETWORK_BYTES) } ?: ByteArray(0)
                    val contentType = connection.contentType.orEmpty()
                    val charsetName = Regex("charset=([^; ]+)", RegexOption.IGNORE_CASE).find(contentType)?.groupValues?.get(1)?.trim('"')
                    val charset = runCatching { charsetName?.let(Charset::forName) }.getOrNull() ?: Charsets.UTF_8
                    val responseHeaders = JSONObject().apply { connection.headerFields.forEach { (name, values) -> if (name != null) put(name.lowercase(), values.joinToString(", ")) } }
                    return JSONObject().put("status", code).put("headers", responseHeaders).put("body", bytes.toString(charset))
                        .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP)).put("url", url.toString())
                }
            } finally { active.remove(id); connection.disconnect() }
        }
        throw IOException("音源网络请求失败")
    }

    private fun readLimited(input: java.io.InputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return output.toByteArray()
            if (output.size() + count > limit) throw IOException("音源文件或响应超过大小限制")
            output.write(buffer, 0, count)
        }
    }
}
