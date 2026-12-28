@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package app.yunting.expressive

import android.annotation.SuppressLint
import android.net.Uri
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Numbers and SMS codes live only in this dialog; sending requires a deliberate button press. */
@Composable
internal fun PhoneLoginDialog(mode: MusicSourceMode, onClose: () -> Unit, onAlternative: () -> Unit) {
    val scope = rememberCoroutineScope()
    var country by remember(mode) { mutableStateOf("86") }
    var phone by remember(mode) { mutableStateOf("") }
    var code by remember(mode) { mutableStateOf("") }
    var busy by remember(mode) { mutableStateOf(false) }
    var verified by remember(mode) { mutableStateOf(false) }
    var message by remember(mode) { mutableStateOf("使用${mode.label}账号绑定的手机号，验证码由平台发送。") }
    var retryAt by remember(mode) { mutableLongStateOf(0L) }
    var retrySeconds by remember(mode) { mutableIntStateOf(0) }
    var security by remember(mode) { mutableStateOf<String?>(null) }
    var accounts by remember(mode) { mutableStateOf<List<Pair<Int, String>>>(emptyList()) }
    fun applyLogin(result: org.json.JSONObject) {
        verified = result.optBoolean("loggedIn") && result.optBoolean("verified")
        message = result.optString("message").ifBlank { "登录尚未验证，请重试" }
        if (verified) { code = ""; accounts = emptyList() }
        if (result.optString("state") == "select_account") {
            val rows = result.optJSONArray("accounts")
            accounts = (0 until (rows?.length() ?: 0)).mapNotNull { index ->
                rows?.optJSONObject(index)?.let { row -> row.optInt("choice", index) to row.optString("nickname").ifBlank { "账号 ${index + 1}" }.take(80) }
            }
        }
        result.optString("securityUrl").takeIf { validLoginSecurityUrl(mode, it) }?.let { security = it }
    }
    DisposableEffect(mode) { onDispose { if (mode == MusicSourceMode.Qishui) QishuiPhoneLoginBackend.cancelLogin() } }
    val validPhone = country.matches(Regex("[1-9][0-9]{0,3}")) && phone.matches(Regex("[0-9]{6,15}")) &&
        country.length + phone.length <= 15 && (country != "86" || phone.matches(Regex("1[3-9][0-9]{9}")))
    val validCode = if (mode == MusicSourceMode.Qishui) code.matches(Regex("[0-9]{6}")) else code.matches(Regex("[0-9]{4,8}"))
    LaunchedEffect(retryAt) {
        do {
            retrySeconds = ((retryAt - SystemClock.elapsedRealtime() + 999) / 1000).toInt().coerceAtLeast(0)
            if (retrySeconds > 0) delay(1_000)
        } while (retrySeconds > 0)
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        ImmersiveDialogWindow()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                PageHeading("${mode.label}登录", onClose) { TextButton(onClick = onClose) { Text("返回云听") } }
                if (busy) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                Box(Modifier.fillMaxSize().imePadding()) {
                    Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().align(androidx.compose.ui.Alignment.TopCenter)
                        .verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text("手机号登录", style = MaterialTheme.typography.headlineSmall)
                        Text(message, style = MaterialTheme.typography.bodyLarge,
                            color = if (verified) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedTextField(country, { country = it.filter(Char::isDigit).take(4); code = "" }, Modifier.width(96.dp),
                                enabled = !busy && !verified && accounts.isEmpty(), label = { Text("区号") }, prefix = { Text("+") }, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone))
                            OutlinedTextField(phone, { phone = it.filter(Char::isDigit).take(15); code = "" }, Modifier.weight(1f),
                                enabled = !busy && !verified && accounts.isEmpty(), label = { Text("手机号") }, singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone))
                        }
                        OutlinedTextField(code, { code = it.filter(Char::isDigit).take(8) }, Modifier.fillMaxWidth(),
                            enabled = !busy && !verified && accounts.isEmpty(), label = { Text("短信验证码") }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                        OutlinedButton(onClick = {
                            busy = true
                            message = "正在请求${mode.label}发送验证码…"
                            val selectedPhone = phone; val selectedCountry = country
                            scope.launch {
                                try {
                                    val result = withContext(Dispatchers.IO) {
                                        if (mode == MusicSourceMode.QQ) QqPhoneLoginBackend.sendCode(selectedPhone, selectedCountry)
                                        else QishuiPhoneLoginBackend.sendCode(selectedPhone, selectedCountry)
                                    }
                                    message = result.optString("message").ifBlank { "平台未确认短信发送，请稍后重试" }
                                    val state = result.optString("state")
                                    val waitSeconds = result.optInt("retryAfter", if (state in setOf("sent", "limited")) 60 else 0).coerceIn(0, 600)
                                    if (waitSeconds > 0) {
                                        retrySeconds = waitSeconds
                                        retryAt = SystemClock.elapsedRealtime() + waitSeconds * 1000L
                                    }
                                    if (state == "security") result.optString("securityUrl")
                                        .takeIf { validLoginSecurityUrl(mode, it) }?.let { security = it }
                                } catch (_: Exception) { message = "暂时无法发送验证码，请检查网络后重试" }
                                finally { busy = false }
                            }
                        }, enabled = validPhone && !busy && !verified && accounts.isEmpty() && retrySeconds == 0, modifier = Modifier.fillMaxWidth()) {
                            Text(if (retrySeconds > 0) "${retrySeconds}秒后可重新发送" else "获取验证码")
                        }
                        Button(onClick = {
                            busy = true
                            message = "正在验证${mode.label}授权…"
                            val selectedPhone = phone; val selectedCountry = country; val selectedCode = code
                            scope.launch {
                                try {
                                    val result = withContext(Dispatchers.IO) {
                                        if (mode == MusicSourceMode.QQ) QqPhoneLoginBackend.authorize(selectedPhone, selectedCode, selectedCountry)
                                        else QishuiPhoneLoginBackend.authorize(selectedPhone, selectedCode, selectedCountry)
                                    }
                                    applyLogin(result)
                                } catch (_: Exception) { message = "暂时无法验证登录，请检查网络后重试" }
                                finally { busy = false }
                            }
                        }, enabled = validPhone && validCode && !busy && !verified && accounts.isEmpty(),
                            modifier = Modifier.fillMaxWidth()) { Text("验证并登录") }
                        if (accounts.isNotEmpty()) {
                            Text("请选择要登录的账号", style = MaterialTheme.typography.titleMedium)
                            accounts.forEach { (choice, name) ->
                                FilledTonalButton(onClick = {
                                    busy = true
                                    message = "正在验证所选账号…"
                                    scope.launch {
                                        try { applyLogin(withContext(Dispatchers.IO) { QishuiPhoneLoginBackend.selectAccount(choice) }) }
                                        catch (_: Exception) { message = "暂时无法验证所选账号，请稍后重试" }
                                        finally { busy = false }
                                    }
                                }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(name) }
                            }
                            TextButton(onClick = { accounts = emptyList(); code = ""; QishuiPhoneLoginBackend.cancelLogin() }, enabled = !busy) { Text("重新验证手机号") }
                        }
                        if (verified) FilledTonalButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("完成") }
                        TextButton(onClick = {
                            busy = true
                            message = "正在检查登录状态…"
                            scope.launch {
                                try {
                                    val status = withContext(Dispatchers.IO) { PlatformAccounts.check(mode) }
                                    verified = status.loggedIn && status.verified
                                    message = status.message
                                    if (verified) code = ""
                                } finally { busy = false }
                            }
                        }, enabled = !busy) { Text("检查登录状态") }
                        TextButton(onClick = onAlternative, enabled = !busy) {
                            Text(if (mode == MusicSourceMode.QQ) "使用 QQ／微信网页登录" else "使用抖音扫码登录")
                        }
                    }
                }
            }
        }
    }
    security?.let { url -> LoginSecurityDialog(mode, url) {
        security = null
        message = "完成平台安全验证后，请重新点击获取验证码或验证登录。"
    } }
}

internal fun validLoginSecurityUrl(mode: MusicSourceMode, value: String): Boolean {
    val uri = runCatching { Uri.parse(value) }.getOrNull() ?: return false
    if (uri.scheme != "https" || uri.userInfo != null) return false
    val host = uri.host?.lowercase() ?: return false
    val domains = if (mode == MusicSourceMode.QQ) listOf("qq.com", "qcloud.com", "tencent.com")
        else listOf("qishui.com", "douyin.com", "bytedance.com", "snssdk.com", "zijieapi.com", "byteimg.com")
    return domains.any { host == it || host.endsWith(".$it") }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun LoginSecurityDialog(mode: MusicSourceMode, url: String, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        ImmersiveDialogWindow()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                PageHeading("平台安全验证", onClose) { TextButton(onClick = onClose) { Text("验证完成") } }
                Text("请本人在平台页面完成验证。", Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
                AndroidView(factory = { context -> WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                            !validLoginSecurityUrl(mode, request.url.toString())
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(message: android.webkit.ConsoleMessage?) = true
                    }
                    loadUrl(url)
                } }, modifier = Modifier.fillMaxWidth().weight(1f), onRelease = { it.stopLoading(); it.destroy() })
            }
        }
    }
}
