@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.yunting.expressive

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private const val loginOrigin = "https://music.163.com"
private const val loginUrl = "$loginOrigin/m/login"

// Keep the provider's consent and credentials UI. Offer its other forms if the carrier view stalls.
private const val adaptLoginPage = """
    (() => {
        if (!['music.163.com', 'y.music.163.com'].includes(location.hostname) ||
            location.protocol !== 'https:' || location.pathname !== '/m/login' ||
            document.getElementById('yunting-login-style')) return;
        const style = document.createElement('style');
        style.id = 'yunting-login-style';
        style.textContent =
            "button[data-log*='btn_h5_login_method'][data-log*='phone'] {" +
            "width: min(360px, calc(100vw - 48px)) !important;" +
            "height: 48px !important; min-height: 48px; flex-shrink: 0; }" +
            "#yunting-login-methods { display: flex; flex-wrap: wrap; gap: 12px; " +
            "justify-content: center; align-items: flex-start; align-content: flex-start; padding: 16px; }" +
            "#yunting-login-methods button { box-sizing: border-box; min-height: 48px; " +
            "padding: 8px 16px; border: 1px solid currentColor; border-radius: 24px; " +
            "background: ButtonFace; color: ButtonText; font: 16px system-ui; cursor: pointer; }";
        document.head.appendChild(style);

        let waitingCarrier = null;
        let readyCarrier = null;
        const addMethods = () => {
            // NetEase enters this step only after the user selects phone login and agrees to its terms.
            const carrier = document.getElementById('page_h5_mobile_number_login');
            const stage = carrier || document.getElementById('page_h5_ver_code_login');
            const sdk = window.CtMobileLogin;
            if (!stage || document.getElementById('yunting-login-methods') ||
                typeof sdk?.LoginModal !== 'function') return;
            // Let NetEase's authentication iframe finish initializing before changing its form.
            if (carrier && readyCarrier !== carrier) {
                if (waitingCarrier !== carrier) {
                    waitingCarrier = carrier;
                    window.setTimeout(() => {
                        if (!carrier.isConnected) return;
                        readyCarrier = carrier;
                        addMethods();
                    }, 2200);
                }
                return;
            }

            const choices = document.createElement('div');
            choices.id = 'yunting-login-methods';
            choices.setAttribute('role', 'group');
            choices.setAttribute('aria-label', '其他登录方式');
            for (const [method, label] of [
                ['UrsCaptchaLogin', '手机号验证码登录'],
                ['MailLogin', '网易邮箱密码登录']
            ]) {
                if (!carrier && method === 'UrsCaptchaLogin') continue;
                const stepCode = sdk.StepCode?.[method];
                if (typeof stepCode !== 'number') continue;
                const option = document.createElement('button');
                option.type = 'button';
                option.textContent = label;
                option.addEventListener('click', () => {
                    if (!stage.isConnected) return;
                    sdk.LoginModal({ show: true, stepCode, type: 'page', refer: 'h5master' });
                });
                choices.appendChild(option);
            }
            if (choices.hasChildNodes()) stage.appendChild(choices);
        };
        addMethods();
        new MutationObserver(addMethods).observe(document.body, { childList: true, subtree: true });
    })();
"""

private enum class Verification { Idle, Checking, SignedOut, Unavailable }

@Composable
internal fun LoginPage(active: Boolean, onClose: () -> Unit, onVerified: (Account) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val verified by rememberUpdatedState(onVerified)
    var attempt by remember { mutableIntStateOf(0) }
    var check by remember { mutableIntStateOf(0) }
    var loading by remember(attempt) { mutableStateOf(true) }
    var loadFailed by remember(attempt) { mutableStateOf(false) }
    var verification by remember { mutableStateOf(Verification.Idle) }

    LaunchedEffect(lifecycle, active) {
        if (!active) return@LaunchedEffect
        var handledCheck = 0
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var checkedSession: String? = null
            try {
                while (isActive) {
                    val session = withContext(Dispatchers.IO) {
                        CookieManager.getInstance().getCookie(loginOrigin)?.split(';')
                            ?.firstNotNullOfOrNull { part -> part.trim().takeIf { it.startsWith("MUSIC_U=") } }
                    }
                    val requested = check != handledCheck
                    if (requested || (session != null && session != checkedSession)) {
                        handledCheck = check
                        checkedSession = session
                        verification = Verification.Checking
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                Catalog.account()?.also { CookieManager.getInstance().flush() }
                            }
                        }
                        val account = result.getOrNull()
                        if (account != null) {
                            verified(account)
                            return@repeatOnLifecycle
                        }
                        verification = if (result.isSuccess) Verification.SignedOut else Verification.Unavailable
                    }
                    delay(1_000)
                }
            } finally {
                if (verification == Verification.Checking) verification = Verification.Idle
            }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                title = { Text("网易云音乐登录", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, "关闭") }
                },
                actions = {
                    IconButton(onClick = {
                        verification = Verification.Idle
                        attempt++
                    }, enabled = verification != Verification.Checking) {
                        Icon(Icons.Rounded.Refresh, "重新加载网页")
                    }
                    TextButton(onClick = { check++ }, enabled = verification != Verification.Checking) {
                        Text("检查登录")
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
            val keyboardVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0
            if (!keyboardVisible) {
                val message = when {
                    loadFailed -> "网页加载失败，请点右上角的刷新按钮重试。"
                    verification == Verification.Checking -> "正在确认登录状态…"
                    verification == Verification.SignedOut -> "尚未确认登录，请完成网页上的验证，再点「检查登录」。"
                    verification == Verification.Unavailable -> "暂时无法确认登录状态，请检查网络后重试。"
                    else -> "点网页里的「手机号登录」，阅读并确认协议后，可选择手机号验证码或网易邮箱密码登录。"
                }
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Text(message, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (loading || verification == Verification.Checking) LinearProgressIndicator(Modifier.fillMaxWidth())
            key(attempt) {
                NetEaseLoginWebView(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    onLoading = {
                        loading = it
                        if (it) loadFailed = false
                    },
                    onLoadFailed = { loadFailed = true },
                )
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun NetEaseLoginWebView(modifier: Modifier, onLoading: (Boolean) -> Unit, onLoadFailed: () -> Unit) {
    AndroidView(
        modifier = modifier,
        factory = { context ->
            WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true
                settings.builtInZoomControls = true
                settings.displayZoomControls = false
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        if (!request.isForMainFrame) return false
                        val url = request.url
                        return url.scheme != "https" || url.host?.let { it == "163.com" || it.endsWith(".163.com") } != true
                    }

                    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                        onLoading(true)
                    }

                    override fun onPageFinished(view: WebView, url: String) {
                        onLoading(false)
                        val page = url.toUri()
                        if (page.scheme == "https" && page.host in setOf("music.163.com", "y.music.163.com") &&
                            page.path == "/m/login") {
                            view.evaluateJavascript(adaptLoginPage, null)
                        }
                    }

                    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                        if (request.isForMainFrame) {
                            onLoading(false)
                            onLoadFailed()
                        }
                    }

                    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                        if (request.isForMainFrame) {
                            onLoading(false)
                            onLoadFailed()
                        }
                    }
                }
                loadUrl(loginUrl)
            }
        },
        onRelease = WebView::destroy,
    )
}
