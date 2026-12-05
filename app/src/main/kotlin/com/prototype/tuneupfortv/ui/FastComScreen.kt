package com.prototype.tuneupfortv.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.http.SslError
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.prototype.tuneupfortv.R
import com.prototype.tuneupfortv.speedtest.FAST_COM_SETTINGS_SCRIPT
import com.prototype.tuneupfortv.speedtest.FAST_COM_URL
import com.prototype.tuneupfortv.speedtest.isFastComUrl

/** fast.com's own page: it measures by itself and the app reads nothing from it. Back is handled by the app. */
@Composable
internal fun FastComScreen(actions: AppActions) {
    val context: Context = LocalContext.current
    val page: FastComPage = remember { FastComPage(context) }
    val lifecycle: Lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(page, lifecycle) {
        // The composition is paused while the app is stopped, so the page is stopped here and not on dispose.
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                page.stop()
                actions.closeFastCom()
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            page.destroy()
        }
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.vp)) {
        Text(stringResource(R.string.speed_fast_header), style = MaterialTheme.typography.bodyMedium)
        val webView: WebView? = page.webView
        if (webView == null || page.failed) {
            Banner(stringResource(R.string.speed_fast_error), Tone.DANGER, Modifier.padding(horizontal = 6.vp))
        } else {
            AndroidView(factory = { webView.apply { post { requestFocus() } } }, modifier = Modifier.fillMaxWidth().weight(1f))
        }
    }
}

/** One visit to fast.com. What it stores is wiped after leaving, and again before the next visit loads (a killed process). */
private class FastComPage(context: Context) {
    var failed: Boolean by mutableStateOf(false)
        private set
    private var rendererGone: Boolean = false
    private var closed: Boolean = false
    private var tuned: Boolean = false

    /** Null when the device cannot make one, for instance while its WebView is being updated. */
    val webView: WebView? = try {
        create(context)
    } catch (failure: RuntimeException) {
        Log.w("FastCom", "No WebView", failure)
        null
    }

    @SuppressLint("SetJavaScriptEnabled") // fast.com is a script, and navigation stays on its hosts.
    private fun create(context: Context): WebView {
        val view = WebView(context)
        // A wrap-content WebView gives the page a zero-height viewport.
        view.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        view.settings.apply {
            javaScriptEnabled = true
            // The page expects local storage; it is wiped with the cookies.
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        view.keepScreenOn = true
        view.webViewClient = client()
        val cookies: CookieManager = CookieManager.getInstance()
        cookies.setAcceptCookie(false)
        cookies.setAcceptThirdPartyCookies(view, false)
        view.clearCache(true)
        // Also clears what a killed process left behind, before the page can read it.
        wipe { if (!closed) view.loadUrl(FAST_COM_URL) }
        return view
    }

    private fun wipe(then: () -> Unit = {}) {
        WebStorage.getInstance().deleteAllData()
        val cookies: CookieManager = CookieManager.getInstance()
        cookies.removeAllCookies {
            cookies.flush()
            then()
        }
    }

    private fun client(): WebViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            !isFastComUrl(request.url.toString())

        // A form post skips the check above.
        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            if (url != "about:blank" && !isFastComUrl(url)) {
                view.stopLoading()
                failed = true
            }
        }

        // Once per visit: the settings can only be stored from the page itself, which then has to load again with them.
        override fun onPageFinished(view: WebView, url: String) {
            if (tuned || closed || failed || !isFastComUrl(url)) return
            tuned = true
            view.evaluateJavascript(FAST_COM_SETTINGS_SCRIPT) {
                if (!closed && !rendererGone) view.reload()
            }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) failed = true
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
            if (request.isForMainFrame) failed = true
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
            if (error.url == view.url) failed = true
        }

        // Without this the app dies with the renderer.
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            rendererGone = true
            failed = true
            return true
        }
    }

    fun stop() {
        closed = true
        val view: WebView = webView ?: return
        if (!rendererGone) {
            view.stopLoading()
            view.onPause()
            view.loadUrl("about:blank")
        }
        wipe()
    }

    fun destroy() {
        closed = true
        val view: WebView = webView ?: return
        // A view whose renderer died only accepts being destroyed.
        if (!rendererGone) {
            view.stopLoading()
            view.clearCache(true)
        }
        view.destroy()
        wipe()
    }
}
