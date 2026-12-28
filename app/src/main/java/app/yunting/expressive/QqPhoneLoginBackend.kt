package app.yunting.expressive

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.webkit.CookieManager
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/** User-initiated, first-party SMS authorization. No phone number or code is persisted. */
internal object QqPhoneLoginBackend {
    private const val GATEWAY = "https://u.y.qq.com/cgi-bin/musicu.fcg"
    private const val VERSION = 20090008
    private val lock = Any()
    @Volatile private var preferences: SharedPreferences? = null
    private var session: Session? = null
    private var lastSentPhoneHash: Int? = null
    private var lastSentAt = 0L

    private data class Session(val uid: String, val sid: String, val createdAt: Long)
    private data class Reply(val code: Int, val data: JSONObject)
    private data class MusicCredential(val id: String, val key: String, val loginType: Int)

    fun initialize(context: Context) {
        if (preferences != null) return
        synchronized(lock) {
            if (preferences == null) {
                val storage = context.applicationContext.getSharedPreferences("qq-phone-login", Context.MODE_PRIVATE)
                if (storage.getString("installationId", null).isNullOrBlank()) {
                    storage.edit().putString("installationId", UUID.randomUUID().toString().replace("-", "")).apply()
                }
                preferences = storage
            }
        }
    }

    /** Obtains only an anonymous device session; useful for connectivity checks without sending SMS. */
    fun prepareSession(): JSONObject = try {
        synchronized(lock) { ensureSession() }
        JSONObject().put("ready", true)
    } catch (_: Exception) { JSONObject().put("ready", false).put("message", "暂时无法连接 QQ 音乐登录服务") }

    /** Call only from an explicit user action. Security verification never triggers an automatic resend. */
    fun sendCode(phone: String, countryCode: String): JSONObject = synchronized(lock) {
        val input = normalizeInput(phone, countryCode)
            ?: return@synchronized result("error", "请填写正确的手机号和国家区号")
        val phoneHash = (input.second + ":" + input.first).hashCode()
        val elapsed = SystemClock.elapsedRealtime() - lastSentAt
        if (lastSentPhoneHash == phoneHash && elapsed in 0L..59_999L) {
            return@synchronized result("limited", "验证码已发送，请稍后再试")
                .put("retryAfter", ((60_000 - elapsed + 999) / 1000).toInt())
        }
        try {
            val reply = rpc("music.login.LoginServer", "SendPhoneAuthCode", JSONObject()
                .put("tmeAppid", "qqmusic").put("areaCode", input.second).put("phoneNo", input.first), ensureSession(), login = true)
            val parsed = sendResult(reply)
            if (parsed.optString("state") == "sent") {
                lastSentPhoneHash = phoneHash
                lastSentAt = SystemClock.elapsedRealtime()
            }
            parsed
        } catch (_: Exception) { result("error", "暂时无法发送验证码，请检查网络后重试") }
    }

    fun authorize(phone: String, code: String, countryCode: String): JSONObject = synchronized(lock) {
        val input = normalizeInput(phone, countryCode)
            ?: return@synchronized loginResult("请填写正确的手机号和国家区号")
        val smsCode = code.trim()
        if (!smsCode.matches(Regex("[0-9]{4,8}"))) return@synchronized loginResult("请填写短信中的完整验证码")
        try {
            // Keep the SMS code as a string: a leading zero is significant.
            val reply = rpc("music.login.LoginServer", "Login", JSONObject()
                .put("phoneNo", input.first).put("code", smsCode).put("loginMode", 1), ensureSession(), login = true, authorize = true)
            if (reply.code != 0) return@synchronized loginResult(loginFailure(reply.code)).apply {
                if (reply.code == 20276) safeSecurityUrl(reply.data.optString("securityURL"))?.let { put("securityUrl", it) }
            }
            val credential = musicCredential(reply.data)
                ?: return@synchronized loginResult("平台未返回完整音乐授权，请检查该手机号是否已绑定 QQ 或微信音乐账号")
            storeCredential(credential)
            checkAccount().apply {
                if (!optBoolean("loggedIn") || !optBoolean("verified")) {
                    put("message", "平台已返回音乐授权，账号状态仍待服务器确认；请稍后检查登录状态")
                }
            }
        } catch (_: Exception) { loginResult("暂时无法完成 QQ 音乐登录，请检查网络后重试") }
    }

    fun checkAccount(): JSONObject = QqMusicBackend.accountStatus()

    private fun normalizeInput(phone: String, countryCode: String): Pair<String, String>? {
        val number = phone.trim().replace(" ", "").replace("-", "")
        val area = countryCode.trim().removePrefix("+")
        if (!area.matches(Regex("[1-9][0-9]{0,3}")) || !number.matches(Regex("[0-9]{6,15}"))) return null
        if (area == "86" && !number.matches(Regex("1[0-9]{10}"))) return null
        return number to area
    }

    private fun baseComm(): JSONObject {
        val id = preferences?.getString("installationId", null)?.takeIf { it.matches(Regex("[a-f0-9]{32}")) }
            ?: throw IOException("QQ 音乐手机号登录尚未初始化")
        return JSONObject().put("ct", "11").put("cv", VERSION.toString()).put("v", VERSION.toString()).put("chid", "10003505")
            .put("tmeAppID", "qqmusic").put("OpenUDID", id).put("udid", id).put("QIMEI36", "")
            .put("os_ver", Build.VERSION.RELEASE).put("phonetype", Build.MODEL)
            .put("format", "json").put("inCharset", "utf-8").put("outCharset", "utf-8")
    }

    private fun ensureSession(): Session {
        session?.takeIf { SystemClock.elapsedRealtime() - it.createdAt in 0L until 12 * 60 * 60 * 1000L }?.let { return it }
        val reply = rpc("music.getSession.session", "GetSession", JSONObject().put("uid", "").put("vkey", 0).put("caller", 0))
        if (reply.code != 0) throw IOException("QQ 音乐暂未建立登录会话")
        val row = reply.data.optJSONObject("session") ?: throw IOException("QQ 音乐未返回登录会话")
        val uid = row.optString("uid").takeIf(::safeValue) ?: throw IOException("QQ 音乐登录会话无效")
        val sid = (row.opt("sid") as? String)?.takeIf(::safeValue) ?: throw IOException("QQ 音乐登录会话无效")
        return Session(uid, sid, SystemClock.elapsedRealtime()).also { session = it }
    }

    private fun rpc(module: String, method: String, param: JSONObject, current: Session? = null, login: Boolean = false, authorize: Boolean = false): Reply {
        val comm = baseComm()
        if (current != null) comm.put("uid", current.uid).put("sid", current.sid)
        if (login) comm.put("tmeLoginMethod", "3")
        if (authorize) comm.put("tmeLoginType", "0")
        val payload = JSONObject().put("comm", comm).put("req_0", JSONObject()
            .put("module", module).put("method", method).put("param", param))
        val connection = URL(GATEWAY).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 12_000
            connection.readTimeout = 18_000
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.setRequestProperty("User-Agent", "QQMusic $VERSION(android ${Build.VERSION.RELEASE})")
            connection.setRequestProperty("Referer", "https://y.qq.com/")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            CookieManager.getInstance().getCookie("https://u.y.qq.com/")?.takeIf(String::isNotBlank)?.let {
                connection.setRequestProperty("Cookie", it)
            }
            connection.doOutput = true
            connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            if (connection.responseCode !in 200..299) throw IOException("QQ 音乐登录服务暂时不可用")
            val text = connection.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val bytes = ByteArray(8192)
                while (true) {
                    val count = input.read(bytes)
                    if (count < 0) break
                    if (out.size() + count > 1024 * 1024) throw IOException("QQ 音乐登录响应过大")
                    out.write(bytes, 0, count)
                }
                out.toString(Charsets.UTF_8.name())
            }
            return parseReply(JSONObject(text)).also {
                if (it.code in setOf(1000, 104400, 104401)) session = null
            }
        } finally { connection.disconnect() }
    }

    private fun parseReply(root: JSONObject): Reply {
        val outerCode = root.optInt("code", 0)
        if (outerCode != 0) return Reply(outerCode, root.optJSONObject("data") ?: JSONObject())
        val item = root.optJSONObject("req_0") ?: root.optJSONObject("req")
            ?: return Reply(-1, JSONObject())
        val data = item.optJSONObject("data") ?: JSONObject()
        // A malformed envelope must not be shown as a successfully sent text message.
        val itemCode = item.opt("code")?.toString()?.toIntOrNull() ?: return Reply(-1, JSONObject())
        val code = itemCode.let { if (it != 0) it else if (data.has("code")) data.opt("code")?.toString()?.toIntOrNull() ?: -1 else 0 }
        return Reply(code, data)
    }

    private fun result(state: String, message: String) = JSONObject().put("state", state).put("message", message)
    private fun loginResult(message: String) = JSONObject().put("loggedIn", false).put("verified", false)
        .put("name", "").put("message", message)

    private fun sendResult(reply: Reply): JSONObject = when (reply.code) {
        0 -> result("sent", "验证码已发送，请填写短信验证码").put("retryAfter", 60)
        20276 -> result("security", "平台要求安全验证，请先完成官方安全页面，再重新发送验证码").apply {
            safeSecurityUrl(reply.data.optString("securityURL"))?.let { put("securityUrl", it) }
        }
        100001, 104604 -> result("limited", "发送过于频繁，请稍后再试").put("retryAfter", 60)
        else -> result("error", loginFailure(reply.code))
    }

    private fun loginFailure(code: Int): String = when (code) {
        20261 -> "平台未接受登录参数，请核对手机号和国家区号"
        20271 -> "验证码错误、已使用或已过期，请核对后重试"
        20272, 20274 -> "该手机号的音乐账号绑定尚未完成，请先在 QQ 音乐官方客户端完成绑定"
        20279 -> "账号登录设备数量已达平台限制，请先在官方客户端管理登录设备"
        20277, 20278, 20450 -> "账号目前受平台限制，请在 QQ 音乐官方客户端检查账号状态"
        100001, 104604 -> "登录操作过于频繁，请稍后再试"
        1000, 104400, 104401 -> "登录授权已失效，请重新获取验证码"
        20276 -> "平台要求安全验证，请先完成官方安全页面"
        else -> "QQ 音乐未完成本次登录（$code），可稍后重试或使用官方网页登录"
    }

    private fun safeSecurityUrl(raw: String): String? = runCatching {
        Uri.parse(raw).takeIf { uri -> uri.scheme == "https" && uri.userInfo == null &&
            uri.host?.lowercase()?.let { host -> listOf("qq.com", "qcloud.com", "tencent.com").any { host == it || host.endsWith(".$it") } } == true }
            ?.toString()
    }.getOrNull()

    private fun safeValue(value: String): Boolean = value.isNotBlank() && value !in setOf("null", "undefined") && value.length <= 4096 &&
        value.all { it in '!'..'~' && it !in charArrayOf(';', ',', '"', '\\') }

    private fun musicCredential(data: JSONObject): MusicCredential? {
        val row = data.optJSONObject("data")?.takeIf { it.has("musickey") } ?: data
        val id = listOf("str_musicid", "musicid").firstNotNullOfOrNull { name ->
            row.optString(name).takeIf { it.matches(Regex("[1-9][0-9]{0,19}")) }
        } ?: return null
        val key = (row.opt("musickey") as? String)?.takeIf { safeValue(it) && it.length >= 8 } ?: return null
        val type = row.optInt("loginType", -1).takeIf { it in setOf(0, 1, 2, 6) }
            ?: if (key.startsWith("W_X")) 1 else 2
        return MusicCredential(id, key, type)
    }

    private fun storeCredential(credential: MusicCredential) {
        val cookies = CookieManager.getInstance()
        val names = listOf("uin", "qqmusic_uin", "musicid", "str_musicid", "qm_keyst", "qqmusic_key", "tmeLoginType")
        val hosts = listOf("y.qq.com", "u.y.qq.com", "c.y.qq.com", "i.y.qq.com")
        // Replace only QQ music identity fields, including older host-only cookies.
        for (host in hosts) for (name in names) {
            cookies.setCookie("https://$host/", "$name=; Path=/; Max-Age=0")
            for (domain in listOf(host, "y.qq.com", "qq.com")) {
                cookies.setCookie("https://$host/", "$name=; Domain=.$domain; Path=/; Max-Age=0")
            }
        }
        val values = mapOf("uin" to credential.id, "qqmusic_uin" to credential.id, "musicid" to credential.id,
            "str_musicid" to credential.id, "qm_keyst" to credential.key, "qqmusic_key" to credential.key,
            "tmeLoginType" to credential.loginType.toString())
        for ((name, value) in values) {
            cookies.setCookie("https://y.qq.com/", "$name=$value; Domain=.y.qq.com; Path=/; Secure; HttpOnly")
        }
        cookies.flush()
    }

    /** Pure response checks use synthetic fixtures; they never send an SMS or return credentials. */
    internal fun inspectSendResponse(root: JSONObject): JSONObject = sendResult(parseReply(root))
    internal fun inspectLoginResponse(root: JSONObject): JSONObject {
        val reply = parseReply(root)
        val credential = if (reply.code == 0) musicCredential(reply.data) else null
        return JSONObject().put("code", reply.code).put("hasCredential", credential != null)
            .put("loginType", credential?.loginType ?: -1)
    }
}
