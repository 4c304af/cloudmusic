@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package app.yunting.expressive

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Message
import android.os.SystemClock
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun PlatformAccountSummary(mode: MusicSourceMode, refreshKey: Int = 0) {
    var state by remember(mode) { mutableStateOf<PlatformAccountState?>(null) }
    LaunchedEffect(mode, refreshKey) { state = withContext(Dispatchers.IO) { PlatformAccounts.check(mode) } }
    Text(state?.let { if (it.loggedIn && it.verified) "已登录${mode.label}${it.name.takeIf(String::isNotBlank)?.let { name -> " · $name" }.orEmpty()}"
        else it.message } ?: "正在检查${mode.label}登录状态…", style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun SourceLoginDialog(mode: MusicSourceMode, onClose: () -> Unit) {
    var alternative by remember(mode) { mutableStateOf(false) }
    var webFallback by remember(mode) { mutableStateOf(false) }
    if (mode in setOf(MusicSourceMode.QQ, MusicSourceMode.Qishui) && !alternative) {
        PhoneLoginDialog(mode, onClose) { alternative = true }
        return
    }
    if (mode == MusicSourceMode.Qishui && !webFallback) {
        QishuiQrLoginDialog(onClose) { webFallback = true }
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val windows = remember(mode) { mutableStateListOf<WebView>() }
    var desktop by remember(mode) { mutableStateOf(mode == MusicSourceMode.QQ || mode == MusicSourceMode.Qishui) }
    var account by remember(mode) { mutableStateOf(PlatformAccountState()) }
    var checking by remember(mode) { mutableStateOf(false) }
    var loading by remember(mode) { mutableStateOf(false) }
    var pageError by remember(mode) { mutableStateOf<String?>(null) }
    var lastFingerprint by remember(mode) { mutableStateOf<Int?>(null) }
    var lastCheck by remember(mode) { mutableLongStateOf(0L) }

    fun verify(force: Boolean) {
        if (checking) return
        val fingerprint = PlatformAccounts.fingerprint(mode)
        if (!force && (fingerprint == lastFingerprint || SystemClock.elapsedRealtime() - lastCheck < 3_000)) return
        lastFingerprint = fingerprint
        lastCheck = SystemClock.elapsedRealtime()
        checking = true
        scope.launch {
            try { account = withContext(Dispatchers.IO) { PlatformAccounts.check(mode) } }
            finally { checking = false }
        }
    }

    fun close() { CookieManager.getInstance().flush(); onClose() }

    fun external(request: WebResourceRequest, web: WebView): Boolean {
        val uri = request.url
        if (uri.scheme == "https") return false
        if (uri.scheme == "http") { web.loadUrl(uri.buildUpon().scheme("https").build().toString()); return true }
        if (!request.hasGesture()) return true
        val schemes = if (mode == MusicSourceMode.QQ) setOf("mqq", "mqqapi", "mqqopensdkapi", "weixin", "tim")
            else setOf("luna", "snssdk1128", "aweme", "douyinopensdk")
        val packages = if (mode == MusicSourceMode.QQ) setOf("com.tencent.mobileqq", "com.tencent.mm", "com.tencent.tim", "com.tencent.qqmusic")
            else setOf("com.luna.music", "com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.lite")
        val intent = try {
            if (uri.scheme == "intent") {
                Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME).apply {
                    if (`package` !in packages) return true
                    component = null
                    selector = null
                    addCategory(Intent.CATEGORY_BROWSABLE)
                }
            } else if (uri.scheme in schemes) Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
            else return true
        } catch (_: Exception) { return true }
        try { context.startActivity(intent) }
        catch (_: Exception) {
            val fallback = intent.getStringExtra("browser_fallback_url")?.let(Uri::parse)
            if (fallback?.scheme == "https") web.loadUrl(fallback.toString())
            else pageError = "无法打开授权应用，可继续使用网页登录或扫码登录"
        }
        return true
    }

    fun createWindow(): WebView = WebView(context).apply {
        val mobileAgent = settings.userAgentString.replace("; wv", "").replace("Version/4.0 ", "")
        tag = mobileAgent
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.setSupportMultipleWindows(true)
        settings.userAgentString = if (desktop) DESKTOP_AGENT else mobileAgent
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = external(request, view)
            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                loading = true; pageError = null
            }
            override fun onPageFinished(view: WebView?, url: String?) { loading = false; verify(false) }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) { loading = false; pageError = "登录网页加载失败，请重试或切换网页模式" }
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage?): Boolean = true
            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
                if (!isUserGesture || windows.size >= 3) return false
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val popup = createWindow()
                windows += popup
                transport.webView = popup
                resultMsg.sendToTarget()
                return true
            }
            override fun onCloseWindow(window: WebView) {
                if (windows.size > 1 && windows.remove(window)) { window.stopLoading(); window.destroy(); verify(true) }
            }
        }
    }

    fun back() {
        val web = windows.lastOrNull()
        when {
            web?.canGoBack() == true -> web.goBack()
            windows.size > 1 && web != null -> { windows.remove(web); web.stopLoading(); web.destroy(); verify(true) }
            else -> close()
        }
    }

    LaunchedEffect(mode) {
        val root = createWindow()
        windows += root
        root.loadUrl(PlatformAccounts.loginUrl(mode))
        verify(true)
        while (isActive) { delay(2_000); verify(false) }
    }
    DisposableEffect(mode) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) verify(true) }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            windows.forEach { it.stopLoading(); it.destroy() }
            windows.clear()
            CookieManager.getInstance().flush()
        }
    }
    Dialog(onDismissRequest = ::back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        ImmersiveDialogWindow()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                PageHeading("${mode.label}登录", ::back) { TextButton(onClick = ::close) { Text("返回云听") } }
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (mode in setOf(MusicSourceMode.QQ, MusicSourceMode.Qishui)) {
                        TextButton(onClick = { alternative = false; webFallback = false }) { Text("使用手机号验证码登录") }
                    }
                    Text(if (checking) "正在验证账号…" else if (account.loggedIn && account.verified)
                        "已登录${account.name.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()}" else account.message,
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = {
                            desktop = !desktop
                            windows.forEach { web -> web.settings.userAgentString = if (desktop) DESKTOP_AGENT else web.tag as String }
                            windows.lastOrNull()?.reload()
                        }) { Text(if (desktop) "切换手机版网页" else "切换桌面版网页") }
                        TextButton(onClick = { verify(true) }, enabled = !checking) { Text("检查登录状态") }
                    }
                    pageError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
                if (loading || checking) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                val current = windows.lastOrNull()
                key(current) {
                    if (current != null) AndroidView(factory = { current }, modifier = Modifier.fillMaxWidth().weight(1f),
                        onReset = null, onRelease = { (it.parent as? android.view.ViewGroup)?.removeView(it) })
                    else Box(Modifier.fillMaxWidth().weight(1f))
                }
            }
        }
    }
}

private const val DESKTOP_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
