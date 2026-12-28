package app.yunting.expressive

import android.app.Instrumentation
import org.json.JSONObject

internal object PhoneLoginDeviceChecks {
    fun run(test: Instrumentation): List<String> {
        val checks = mutableListOf<String>()
        fun verify(ok: Boolean, name: String) { check(ok) { name }; checks += name }
        fun reply(code: Int = 0, data: JSONObject = JSONObject()) = JSONObject().put("code", 0)
            .put("req_0", JSONObject().put("code", code).put("data", data))
        test.runOnMainSync { SourceCatalog.initialize(test.targetContext) }
        verify(QqPhoneLoginBackend.inspectSendResponse(reply()).optString("state") == "sent", "QQ recognizes explicit SMS success")
        verify(QqPhoneLoginBackend.inspectSendResponse(JSONObject()).optString("state") == "error", "missing QQ envelope cannot report a sent SMS")
        verify(QqPhoneLoginBackend.inspectSendResponse(JSONObject("{\"code\":0,\"req_0\":{\"data\":{}}}")).optString("state") == "error",
            "missing QQ request status cannot report a sent SMS")
        verify(QqPhoneLoginBackend.inspectSendResponse(reply(100001)).optString("state") == "limited", "QQ rate limit does not report success")
        val security = QqPhoneLoginBackend.inspectSendResponse(reply(20276, JSONObject().put("securityURL", "https://y.qq.com/security/fixture")))
        verify(security.optString("state") == "security" && security.has("securityUrl"), "QQ human verification is exposed as its official page")
        val unsafe = QqPhoneLoginBackend.inspectSendResponse(reply(20276, JSONObject().put("securityURL", "https://qq.com.attacker.invalid/")))
        verify(!unsafe.has("securityUrl"), "QQ verification rejects unrelated sites")
        verify(!QqPhoneLoginBackend.inspectLoginResponse(reply()).optBoolean("hasCredential"), "QQ empty login cannot establish credentials")
        val credential = JSONObject().put("str_musicid", "123456").put("musicid", 0).put("musickey", "fixture-key").put("loginType", 0)
        val parsed = QqPhoneLoginBackend.inspectLoginResponse(reply(data = credential))
        verify(parsed.optBoolean("hasCredential") && parsed.optInt("loginType") == 0, "QQ phone authorization preserves its explicit login type")
        verify(!QqPhoneLoginBackend.inspectLoginResponse(reply(20271, credential)).optBoolean("hasCredential"), "QQ wrong verification code cannot establish credentials")
        verify(QqMusicBackend.inspectCredential("str_musicid=123456; qm_keyst=fixture-key; tmeLoginType=0").optInt("loginType") == 0,
            "playback account parser retains the phone authorization type")
        verify(validLoginSecurityUrl(MusicSourceMode.QQ, "https://turing.captcha.qcloud.com/fixture"), "QQ official captcha origin is allowed")
        verify(!validLoginSecurityUrl(MusicSourceMode.QQ, "http://y.qq.com/"), "verification requires HTTPS")
        verify(!validLoginSecurityUrl(MusicSourceMode.QQ, "https://attacker@y.qq.com/"), "verification rejects URL user info")
        verify(!validLoginSecurityUrl(MusicSourceMode.Qishui, "https://qishui.com.attacker.invalid/"), "Qishui verification rejects an unrelated suffix")
        val passportOk = JSONObject().put("message", "success").put("data", JSONObject())
        verify(QishuiPhoneLoginBackend.inspectSendResponse(passportOk).optString("state") == "sent", "Qishui recognizes an explicit SMS response")
        val unverified = QishuiPhoneLoginBackend.inspectLoginResponse(passportOk)
        verify(unverified.optString("state") == "verify" && !unverified.optBoolean("loggedIn"), "Qishui SMS acceptance alone does not verify an account")
        val choice = QishuiPhoneLoginBackend.inspectLoginResponse(JSONObject("""{"message":"error","data":{"error_code":1454,"sms_code_key":"fixture-key","sub_account":[{"sec_uid":"fixture-uid","nickname":"示例账号"}]}}"""))
        verify(choice.optString("state") == "select_account" && choice.optJSONArray("accounts")?.length() == 1 &&
            "fixture-key" !in choice.toString() && "fixture-uid" !in choice.toString(), "Qishui account picker only exposes the display name and choice")
        val required = QishuiPhoneLoginBackend.inspectSendResponse(JSONObject("""{"message":"error","data":{"error_code":2046}}"""))
        verify(required.optString("state") == "security" && !required.has("securityUrl"), "Qishui challenge without an official page does not invent a link")
        verify(QishuiPhoneLoginBackend.inspectFormEncoding("+86 012") == "mix_mode=1&fixed_mix_mode=1&mobile=2e3d3325353437",
            "Qishui Passport field encoding retains the leading zero")
        verify(QqPhoneLoginBackend.prepareSession().optBoolean("ready"), "QQ establishes a real anonymous login session without sending an SMS")
        return checks
    }
}
