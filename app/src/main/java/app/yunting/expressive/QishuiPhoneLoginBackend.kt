package app.yunting.expressive

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** User-initiated Passport SMS flow. A challenge is never treated as a successful login. */
internal object QishuiPhoneLoginBackend {
    private const val ORIGIN = "https://api.qishui.com"
    private const val AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val hosts = setOf("api.qishui.com", "bff-pc.qishui.com")
    private val challengeCookieNames = setOf("msToken", "__ac_nonce", "__ac_signature")
    private val revision = AtomicLong()
    private val connections = ConcurrentHashMap<Long, HttpURLConnection>()
    private val canceller = Executors.newSingleThreadExecutor { Thread(it, "QishuiLoginCancel").apply { isDaemon = true } }
    @Volatile private var preferences: SharedPreferences? = null
    @Volatile private var session: Session? = null
    private val cooldowns = ConcurrentHashMap<String, Long>()

    private data class Cookie(val origin: String, val name: String, val value: String, val domain: String, val path: String, val raw: String)
    private data class Pending(val fields: Map<String, String>, val key: String, val accounts: List<JSONObject>)
    private class Session(val revision: Long, val phoneKey: String, val expiresAt: Long) {
        val portrait = "${UUID.randomUUID()}.login"
        val cookies = linkedMapOf<String, Cookie>()
        var pending: Pending? = null
        var securitySnapshot: Map<String, String>? = null
    }

    fun initialize(context: Context) {
        if (preferences != null) return
        val store = context.applicationContext.getSharedPreferences("qishui-music-backend", Context.MODE_PRIVATE)
        for ((key, size) in listOf("deviceId" to 16, "installId" to 15)) {
            if (store.getString(key, null).isNullOrBlank()) store.edit().putString(key, digits(size)).apply()
        }
        preferences = store
    }

    /** Does not wait for a network operation or touch an already authenticated cookie jar. */
    fun cancelLogin() {
        revision.incrementAndGet()
        session?.pending = null
        session = null
        val open = connections.values.toList()
        connections.clear()
        if (open.isNotEmpty()) canceller.execute { open.forEach { runCatching { it.disconnect() } } }
    }

    @Synchronized fun sendCode(phone: String, countryCode: String): JSONObject = guarded {
        val mobile = normalizePhone(phone, countryCode)
        val key = digest("SHA-256", mobile)
        val now = System.currentTimeMillis()
        cooldowns.entries.removeIf { it.value <= now }
        val until = cooldowns[key] ?: 0L
        if (until > now) return@guarded result("limited", "请等待验证码发送倒计时结束后重试")
            .put("retryAfter", ((until - now + 999) / 1000).toInt()).put("retryAfterSeconds", ((until - now + 999) / 1000).toInt()).put("retryAt", until)
        val flow = session?.takeIf { it.phoneKey == key && it.expiresAt > now && it.revision == revision.get() }
            ?: Session(revision.incrementAndGet(), key, now + 600_000).also { session = it }
        flow.pending = null
        cooldowns[key] = now + 60_000
        val response = passport(flow, "/passport/web/send_code/", linkedMapOf("is6Digits" to "1", "mobile" to mobile, "type" to "24"), setOf("mobile", "type"))
        parse(response, false).also { rememberSecurity(flow, it) }
            .put("retryAfter", 60).put("retryAfterSeconds", 60).put("retryAt", now + 60_000)
    }

    @Synchronized fun authorize(phone: String, code: String, countryCode: String): JSONObject = guarded {
        val mobile = normalizePhone(phone, countryCode)
        val value = code.trim()
        require(value.matches(Regex("[0-9]{6}"))) { "请输入 6 位数字验证码" }
        val flow = session ?: throw IOException("请先获取本次登录验证码")
        require(flow.phoneKey == digest("SHA-256", mobile)) { "手机号已变化，请重新获取验证码" }
        active(flow)
        flow.pending = null
        login(flow, linkedMapOf("service" to ORIGIN, "mobile" to mobile, "code" to value, "login_only" to "true"))
    }

    @Synchronized fun selectAccount(choice: Int): JSONObject = guarded {
        val flow = session ?: throw IOException("登录已取消，请重新获取验证码")
        active(flow)
        val pending = flow.pending ?: throw IOException("请选择本次手机号验证返回的账号")
        val account = pending.accounts.getOrNull(choice) ?: throw IOException("账号选项无效")
        val fields = LinkedHashMap(pending.fields).apply {
            put("ignore_reused_mobile", "1"); put("sms_code_key", pending.key); put("sms_code_key_not_mix", "1")
            put("sec_uid", account.getString("sec_uid")); put("safe_mobile_register_to_login", "true")
        }
        login(flow, fields)
    }

    private fun login(flow: Session, fields: Map<String, String>): JSONObject {
        val response = passport(flow, "/passport/web/sms_login/", fields, setOf("mobile", "code"))
        val parsed = parse(response, true)
        rememberSecurity(flow, parsed)
        val data = response.optJSONObject("data") ?: response
        if (parsed.optString("state") == "select_account") {
            val accounts = accountRows(data)
            flow.pending = Pending(fields, data.getString("sms_code_key"), accounts)
            return parsed
        }
        if (parsed.optString("state") != "verify") return parsed
        active(flow)
        for (name in listOf("session_cookie", "cookie")) {
            val raw = data.optString(name)
            if (raw.isNotBlank()) raw.split(';').forEach { addCookies(flow, ORIGIN, listOf(it.trim() + "; Path=/; Secure")) }
        }
        val redirect = data.optString("redirect_url")
        if (!hasSession(flow) && redirect.isNotBlank()) request(flow, redirect, "GET", null, json = false)
        if (!hasSession(flow)) return result("error", "汽水已接受验证码，但尚未返回音乐登录会话，请重试")
        val profileResponse = request(flow, "$ORIGIN/luna/pc/me?aid=386088", "GET", null,
            agent = "LunaPC/3.0.0(290101097)")
        val payload = profileResponse.optJSONObject("data") ?: profileResponse
        val profile = payload.optJSONObject("my_info") ?: payload.optJSONObject("user") ?: payload.optJSONObject("user_info")
        val userId = profile?.optString("id").orEmpty().ifBlank { profile?.optString("user_id").orEmpty() }
        val statusCode = profileResponse.optJSONObject("status_info")?.optInt("status_code", 0)
            ?: profileResponse.optInt("status_code", 0)
        if (statusCode != 0 || userId.isBlank() || userId == "0") return result("error", "短信验证已完成，但平台尚未确认音乐账号登录，请重试")
        active(flow)
        commitCookies(flow)
        flow.pending = null
        session = null
        return result("confirmed", "汽水音乐登录已通过平台验证").put("loggedIn", true).put("verified", true)
            .put("name", profile?.optString("nickname").orEmpty().ifBlank { profile?.optString("name").orEmpty() }.take(80))
    }

    private fun parse(response: JSONObject, login: Boolean): JSONObject {
        val data = response.optJSONObject("data") ?: response
        val code = data.optInt("error_code", response.optInt("error_code", 0))
        if (login && code == 1454 && data.optString("sms_code_key").isNotBlank() && accountRows(data).isNotEmpty()) {
            return result("select_account", "请选择要登录的汽水账号").put("accounts", JSONArray().apply {
                accountRows(data).forEachIndexed { index, account -> put(JSONObject().put("choice", index)
                    .put("nickname", account.optString("nickname").ifBlank { account.optString("name") }.ifBlank { "账号 ${index + 1}" }.take(80))) }
            })
        }
        if (code in setOf(1105, 2032, 2046) || data.has("verify_center_decision_conf") || data.has("verify_center_secondary_decision_conf")) {
            val result = result("security", "汽水要求完成官方安全验证，当前短信验证尚未完成")
            val link = listOf("verify_url", "verifyUrl", "captcha_url", "redirect_url").firstNotNullOfOrNull { key ->
                data.optString(key).takeIf { value -> runCatching { validSecurityUrl(value) }.getOrDefault(false) }
            }
            if (link != null) result.put("securityUrl", link)
            return result
        }
        if (code == 7 || code == 429) return result("limited", "汽水限制了请求频率，请稍后重试").put("retryAfter", 60).put("retryAfterSeconds", 60)
        if (code == 16) return result("error", "汽水暂未向当前客户端开放手机号登录，请使用官方客户端完成登录")
        if (code != 0 || response.optString("message") != "success") return result("error",
            if (login) "汽水未接受验证码，请检查号码和验证码是否有效（$code）" else "汽水未确认验证码发送（$code），请稍后重试")
        return result(if (login) "verify" else "sent", if (login) "正在验证音乐账号" else "验证码已发送，请查看手机短信")
    }

    private fun accountRows(data: JSONObject): List<JSONObject> = data.optJSONArray("sub_account")?.let { rows ->
        (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.takeIf { row -> row.optString("sec_uid").isNotBlank() } }
    }.orEmpty()

    private fun passport(flow: Session, path: String, fields: Map<String, String>, mixed: Set<String>): JSONObject {
        mergeCompletedSecurityCookies(flow)
        val trace = UUID.randomUUID().toString().replace("-", "").take(16)
        val prefs = preferences ?: throw IOException("汽水登录模块尚未初始化")
        val query = linkedMapOf("passport_jssdk_version" to "2.4.13", "passport_jssdk_type" to "normal", "is_from_ttaccountsdk" to "1", "aid" to "386088",
            "language" to "zh", "account_sdk_source" to "web", "p_js_v" to "2.4.13", "p_js_t" to "pro", "p_zt" to "0", "p_ver" to "1.0.29",
            "request_host" to encode(ORIGIN), "p_bd" to "1.0.0.41", "biz_trace_id" to trace, "is_new_login" to "1", "is_from_iesaccountsaas" to "1",
            "device_id" to prefs.getString("deviceId", "").orEmpty(), "did" to prefs.getString("deviceId", "").orEmpty(),
            "install_id" to prefs.getString("installId", "").orEmpty(), "iid" to prefs.getString("installId", "").orEmpty(), "device_platform" to "PC", "version_code" to "3.7.0")
        return request(flow, ORIGIN + path + "?" + form(query), "POST", mixedForm(fields, mixed), trace = trace)
    }

    private fun request(flow: Session, url: String, method: String, body: String?, trace: String = "", json: Boolean = true, agent: String = AGENT): JSONObject {
        var target = url
        repeat(5) {
            active(flow)
            val uri = Uri.parse(target)
            if (uri.scheme != "https" || uri.userInfo != null || uri.host !in hosts || (method == "POST" && uri.host != "api.qishui.com")) throw IOException("汽水返回的登录地址无效")
            val connection = URL(target).openConnection() as HttpURLConnection
            connections[flow.revision] = connection
            try {
                connection.connectTimeout = 12_000; connection.readTimeout = 18_000
                connection.instanceFollowRedirects = false; connection.requestMethod = method
                connection.setRequestProperty("User-Agent", agent); connection.setRequestProperty("Accept", "application/json,text/html;q=0.8")
                val cookies = flow.cookies.values.filter { cookie ->
                    (uri.host == cookie.domain || uri.host?.endsWith("." + cookie.domain) == true) && uri.path.orEmpty().startsWith(cookie.path)
                }.joinToString("; ") { "${it.name}=${it.value}" }
                if (cookies.isNotBlank()) connection.setRequestProperty("Cookie", cookies)
                if (trace.isNotBlank()) {
                    connection.setRequestProperty("x-tt-passport-verify-portrait", flow.portrait)
                    connection.setRequestProperty("x-tt-passport-trace-id", trace)
                    flow.cookies.values.lastOrNull { cookie ->
                        cookie.name in setOf("passport_csrf_token", "passport_csrf_token_default") &&
                            (uri.host == cookie.domain || uri.host?.endsWith("." + cookie.domain) == true)
                    }?.value?.takeIf(String::isNotBlank)?.let { connection.setRequestProperty("x-tt-passport-csrf-token", it) }
                }
                if (body != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    connection.setRequestProperty("x-ss-stub", digest("MD5", body).uppercase())
                    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val status = connection.responseCode
                active(flow)
                addCookies(flow, "https://${uri.host}", connection.headerFields.entries.filter { it.key?.equals("Set-Cookie", true) == true }.flatMap { it.value.orEmpty() })
                if (status in setOf(301, 302, 303, 307, 308) && method == "GET") {
                    target = URL(URL(target), connection.getHeaderField("Location") ?: throw IOException("汽水缺少登录回调地址")).toString()
                    return@repeat
                }
                if (status == 429) return JSONObject().put("message", "error").put("data", JSONObject().put("error_code", 429))
                if (status !in 200..299) throw IOException("汽水登录服务暂不可用（HTTP $status）")
                if (!json) return JSONObject()
                val text = connection.inputStream.use { input ->
                    val output = ByteArrayOutputStream(); val buffer = ByteArray(8192)
                    while (true) { val count = input.read(buffer); if (count < 0) break; if (output.size() + count > 2 * 1024 * 1024) throw IOException("汽水登录数据过大"); output.write(buffer, 0, count) }
                    output.toString("UTF-8")
                }
                active(flow)
                return try { JSONObject(text) } catch (_: Exception) { throw IOException("汽水没有返回有效的登录数据，请稍后重试") }
            } finally { connections.remove(flow.revision, connection); connection.disconnect() }
        }
        throw IOException("汽水登录回调次数过多")
    }

    private fun addCookies(flow: Session, origin: String, headers: List<String>) {
        val host = Uri.parse(origin).host ?: return
        headers.forEach { raw ->
            val parts = raw.split(';').map(String::trim)
            val pair = parts.firstOrNull().orEmpty(); val split = pair.indexOf('=')
            if (split <= 0) return@forEach
            val name = pair.substring(0, split); val value = pair.substring(split + 1)
            if (!name.matches(Regex("[A-Za-z0-9_]+")) || value.contains('\r') || value.contains('\n')) return@forEach
            val domain = parts.firstOrNull { it.startsWith("Domain=", true) }?.substringAfter('=')?.trimStart('.')?.lowercase() ?: host
            if (domain != "qishui.com" && domain !in hosts) return@forEach
            if (host != domain && !host.endsWith(".$domain")) return@forEach
            val path = parts.firstOrNull { it.startsWith("Path=", true) }?.substringAfter('=')?.takeIf { it.startsWith('/') } ?: "/"
            val key = "$domain|$path|$name"
            if (value.isBlank() || parts.any { it.equals("Max-Age=0", true) }) flow.cookies.remove(key)
            else flow.cookies[key] = Cookie(origin, name, value, domain, path, raw)
        }
    }

    private fun commitCookies(flow: Session) {
        val latch = CountDownLatch(1)
        var committed = false
        val save = Runnable {
            try {
                if (session === flow && revision.get() == flow.revision) {
                    val manager = CookieManager.getInstance()
                    flow.cookies.values.forEach { manager.setCookie(it.origin + "/", it.raw) }
                    manager.flush(); committed = true
                }
            } finally { latch.countDown() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) save.run() else Handler(Looper.getMainLooper()).post(save)
        if (!latch.await(10, TimeUnit.SECONDS) || !committed) {
            if (session === flow) { revision.incrementAndGet(); session = null }
            throw IOException("登录已取消，请重新登录")
        }
    }

    private fun anonymousSecurityCookies(): Map<String, String> {
        val jar = linkedMapOf<String, String>()
        val manager = CookieManager.getInstance()
        for (host in hosts) {
            manager.getCookie("https://$host/").orEmpty().split(';').forEach { part ->
                val name = part.substringBefore('=').trim()
                val value = part.substringAfter('=', "").trim()
                if (name in challengeCookieNames && value.isNotBlank() && !value.contains('\r') && !value.contains('\n')) jar["$host|$name"] = value
            }
        }
        return jar
    }

    private fun rememberSecurity(flow: Session, result: JSONObject) {
        if (result.optString("state") == "security" && validSecurityUrl(result.optString("securityUrl"))) {
            active(flow)
            flow.securitySnapshot = anonymousSecurityCookies()
        }
    }

    /** Only a later explicit SMS/authorization action may pick up a surfaced official challenge. */
    private fun mergeCompletedSecurityCookies(flow: Session) {
        active(flow)
        val previous = flow.securitySnapshot ?: return
        flow.securitySnapshot = null
        anonymousSecurityCookies().forEach { (key, value) ->
            if (previous[key] != value) {
                val (host, name) = key.split('|', limit = 2)
                addCookies(flow, "https://$host", listOf("$name=$value; Path=/; Secure"))
            }
        }
        active(flow)
    }

    private fun active(flow: Session) { if (session !== flow || revision.get() != flow.revision || System.currentTimeMillis() >= flow.expiresAt) throw IOException("登录已取消或超时，请重新获取验证码") }
    private fun hasSession(flow: Session) = flow.cookies.values.any { it.name in setOf("sessionid", "sessionid_ss", "sid_guard", "sid_tt") && it.value.isNotBlank() }
    private fun normalizePhone(phone: String, country: String): String {
        val number = phone.replace(Regex("[\\s()\\-]"), ""); val prefix = country.trim().let { if (it.startsWith('+')) it else "+$it" }
        require(prefix.matches(Regex("\\+[1-9][0-9]{0,3}")) && number.matches(Regex("[0-9]{5,15}")) && prefix.length - 1 + number.length <= 15 && (prefix != "+86" || number.matches(Regex("1[3-9][0-9]{9}")))) { "请填写正确的国家区号和手机号" }
        return "$prefix $number"
    }
    private fun validSecurityUrl(value: String): Boolean {
        val uri = Uri.parse(value)
        return uri.scheme == "https" && uri.userInfo == null && (uri.host in hosts || uri.host == "auth.zijieapi.com")
    }
    private fun result(state: String, message: String) = JSONObject().put("state", state).put("message", message).put("loggedIn", false).put("verified", false).put("name", "")
    private inline fun guarded(block: () -> JSONObject): JSONObject = try { block() } catch (error: IllegalArgumentException) { result("error", error.message ?: "请检查登录信息") } catch (error: IOException) { result("error", error.message ?: "汽水登录服务暂不可用") } catch (_: Exception) { result("error", "汽水暂时无法完成登录，请稍后重试") }
    private fun mixedForm(fields: Map<String, String>, mixed: Set<String>) = form(linkedMapOf("mix_mode" to "1", "fixed_mix_mode" to "1").apply { fields.forEach { (key, value) -> put(key, if (key in mixed) value.toByteArray(Charsets.UTF_8).joinToString("") { ((it.toInt() and 255) xor 5).toString(16) } else value) } })
    private fun form(values: Map<String, String>) = values.entries.joinToString("&") { "${encode(it.key)}=${encode(it.value)}" }
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
    private fun digest(kind: String, value: String) = MessageDigest.getInstance(kind).digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun digits(size: Int) = buildString { val random = SecureRandom(); append(random.nextInt(9) + 1); repeat(size - 1) { append(random.nextInt(10)) } }

    internal fun inspectSendResponse(value: JSONObject): JSONObject = parse(value, false)
    internal fun inspectLoginResponse(value: JSONObject): JSONObject = parse(value, true)
    internal fun inspectFormEncoding(value: String): String = mixedForm(mapOf("mobile" to value), setOf("mobile"))
}
