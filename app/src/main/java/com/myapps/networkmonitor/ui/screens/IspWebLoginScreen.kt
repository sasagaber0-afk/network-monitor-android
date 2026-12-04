package com.myapps.networkmonitor.ui.screens

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.myapps.networkmonitor.core.vodafone.AndroidIspWebBridge
import com.myapps.networkmonitor.core.vodafone.CapturedWebEvent
import com.myapps.networkmonitor.core.vodafone.IspWebCaptureScript
import com.myapps.networkmonitor.core.vodafone.VodafoneShellAndCurl
import java.util.Locale

private val ALLOWED_VODAFONE_ORIGINS = setOf(
    "https://web.vodafone.com.eg",
    "https://vodafone.com.eg",
    "https://*.vodafone.com.eg",
)

private fun isAllowedVodafoneWebUrl(rawUrl: String?): Boolean {
    val u = rawUrl?.trim().orEmpty()
    if (u.isEmpty() || u == "about:blank") return true
    val parsed = runCatching { Uri.parse(u) }.getOrNull() ?: return false
    val scheme = parsed.scheme?.lowercase(Locale.US) ?: return false
    val host = parsed.host?.lowercase(Locale.US) ?: return false
    return scheme == "https" && VodafoneShellAndCurl.isOfficialVodafoneHost(host)
}

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun IspWebLoginScreen(
    onBack: () -> Unit,
    onCapturedEvent: (CapturedWebEvent) -> Unit,
) {
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Ana Vodafone Portal Login") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    TextButton(onClick = {
                        webViewRef?.evaluateJavascript(
                            "window.__nmScanQuotaDOM && window.__nmScanQuotaDOM(true);",
                            null,
                        )
                    }) {
                        Text("Scan Page")
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        val wv = this
                        webViewRef = wv
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        CookieManager.getInstance().apply {
                            setAcceptCookie(true)
                            setAcceptThirdPartyCookies(wv, true)
                        }
                        addJavascriptInterface(
                            AndroidIspWebBridge { ev ->
                                val originOk = isAllowedVodafoneWebUrl(ev.pageUrl) &&
                                    (ev.url.isBlank() || isAllowedVodafoneWebUrl(ev.url))
                                if (originOk) onCapturedEvent(ev)
                            },
                            AndroidIspWebBridge.JS_INTERFACE_NAME,
                        )
                        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                            runCatching {
                                WebViewCompat.addDocumentStartJavaScript(
                                    wv,
                                    IspWebCaptureScript.CAPTURE_JS,
                                    ALLOWED_VODAFONE_ORIGINS,
                                )
                            }.onFailure { err ->
                                Log.w(
                                    "IspWebLogin",
                                    "Document-start JS unavailable (${err.javaClass.simpleName}); falling back to WebViewClient injection",
                                )
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): Boolean {
                                val target = request?.url?.toString()
                                return !isAllowedVodafoneWebUrl(target)
                            }

                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                super.onPageStarted(view, url, favicon)
                                if (isAllowedVodafoneWebUrl(url)) {
                                    view?.evaluateJavascript(IspWebCaptureScript.CAPTURE_JS, null)
                                }
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                if (isAllowedVodafoneWebUrl(url)) {
                                    view?.evaluateJavascript(IspWebCaptureScript.CAPTURE_JS, null)
                                }
                            }
                        }
                        loadUrl("https://web.vodafone.com.eg/spa/myHome")
                    }
                },
                onRelease = { wv ->
                    if (webViewRef === wv) webViewRef = null
                    wv.removeJavascriptInterface(AndroidIspWebBridge.JS_INTERFACE_NAME)
                    wv.stopLoading()
                    wv.onPause()
                    wv.destroy()
                },
            )
        }
    }
}
