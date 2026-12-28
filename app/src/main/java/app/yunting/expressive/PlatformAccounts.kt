package app.yunting.expressive

import android.webkit.CookieManager

internal data class PlatformAccountState(
    val loggedIn: Boolean = false,
    val verified: Boolean = false,
    val name: String = "",
    val avatar: String = "",
    val message: String = "尚未检查登录状态",
)

internal object PlatformAccounts {
    fun loginUrl(mode: MusicSourceMode): String = when (mode) {
        MusicSourceMode.QQ -> QqMusicBackend.loginUrl()
        MusicSourceMode.Qishui -> QishuiMusicBackend.loginUrl()
        else -> requireNotNull(mode.website)
    }

    fun check(mode: MusicSourceMode): PlatformAccountState = try {
        when (mode) {
            MusicSourceMode.QQ, MusicSourceMode.Qishui -> {
                val result = if (mode == MusicSourceMode.QQ) QqMusicBackend.accountStatus() else QishuiMusicBackend.accountStatus()
                PlatformAccountState(
                    loggedIn = result.optBoolean("loggedIn"),
                    verified = result.optBoolean("verified"),
                    name = result.optString("name"),
                    avatar = result.optString("avatar"),
                    message = result.optString("message").ifBlank { "未能验证登录，请在官方页面完成授权后重试" },
                )
            }
            MusicSourceMode.Netease -> Catalog.account()?.let {
                PlatformAccountState(true, true, it.name, it.avatar, "已验证网易云音乐登录")
            } ?: PlatformAccountState(message = "尚未登录网易云音乐")
            else -> PlatformAccountState(message = "此模式不使用独立的平台账号")
        }
    } catch (_: Exception) {
        PlatformAccountState(message = "暂时无法验证登录，请检查网络后重试")
    }

    private fun hosts(mode: MusicSourceMode): List<String> = when (mode) {
        MusicSourceMode.QQ -> listOf("y.qq.com", "c.y.qq.com", "u.y.qq.com", "qq.com")
        MusicSourceMode.Qishui -> listOf("www.qishui.com", "qishui.com", "api.qishui.com", "music.douyin.com", "www.douyin.com", "douyin.com", "beta-luna.douyin.com")
        MusicSourceMode.Netease -> listOf("music.163.com", "interface.music.163.com")
        MusicSourceMode.Kugou -> listOf("www.kugou.com", "m.kugou.com")
        else -> emptyList()
    }

    /** In-memory change detection only; no cookies or fingerprints are logged or persisted. */
    fun fingerprint(mode: MusicSourceMode): Int {
        val names = setOf("uin", "wxuin", "musicid", "str_musicid", "qqmusic_uin", "qqmusic_key", "qm_keyst", "music_key", "musickey", "wxskey", "p_skey", "skey", "tmeLoginType",
            "sessionid", "sessionid_ss", "sid_tt", "uid_tt", "sid_guard", "passport_csrf_token", "MUSIC_U", "MUSIC_A", "__csrf")
        val manager = CookieManager.getInstance()
        return hosts(mode).map { host -> manager.getCookie("https://$host/").orEmpty().split(';')
            .map(String::trim).filter { it.substringBefore('=') in names }.sorted() }.hashCode()
    }

    fun clear(mode: MusicSourceMode) {
        val manager = CookieManager.getInstance()
        for (host in hosts(mode)) {
            val parts = host.split('.')
            val domains = (0 until parts.size - 1).map { parts.drop(it).joinToString(".") }
            manager.getCookie("https://$host/").orEmpty().split(';').map { it.substringBefore('=').trim() }
                .filter(String::isNotBlank).distinct().forEach { name ->
                    val expire = "$name=; Path=/; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT"
                    manager.setCookie("https://$host/", expire)
                    domains.forEach { domain -> manager.setCookie("https://$host/", "$expire; Domain=.$domain") }
                }
        }
        manager.flush()
    }
}
