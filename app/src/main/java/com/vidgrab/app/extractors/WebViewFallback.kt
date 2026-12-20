package com.vidgrab.app.extractors

import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.vidgrab.app.data.CookieStore
import com.vidgrab.app.data.Platform
import com.vidgrab.app.network.Net
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Last-resort extraction through a real WebView. TikTok/Facebook often serve
 * logged-out HTTP clients a login wall or block page, while a genuine browser
 * session on the same device gets the real page data.
 */
object WebViewFallback {

    /** Loads [url] in a WebView and returns the page HTML (universal-data script included). */
    suspend fun tikTokPage(context: Context, url: String): String? = withContext(Dispatchers.Main) {
        withTimeoutOrNull(30_000) {
            suspendCancellableCoroutine { cont ->
                val webView = newWebView(context, url, Platform.TIKTOK)
                val resumed = AtomicBoolean(false)
                fun finish(value: String?) {
                    if (resumed.compareAndSet(false, true)) {
                        runCatching { webView.destroy() }
                        if (cont.isActive) cont.resume(value)
                    }
                }
                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, pageUrl: String?) {
                        view?.evaluateJavascript(
                            "document.documentElement.outerHTML"
                        ) { result ->
                            finish(decodeJsString(result))
                        }
                    }
                }
                cont.invokeOnCancellation {
                    // Runs on the cancelling thread; WebView must be touched on its own (main) thread.
                    webView.post { runCatching { webView.destroy() } }
                }
                webView.loadUrl(url)
            }
        }
    }

    /** Loads a Facebook link in a WebView and returns candidate canonical URLs. */
    suspend fun facebookCandidates(context: Context, url: String): List<String> =
        withContext(Dispatchers.Main) {
            withTimeoutOrNull(30_000) {
                suspendCancellableCoroutine { cont ->
                    val webView = newWebView(context, url, Platform.FACEBOOK)
                    val resumed = AtomicBoolean(false)
                    fun finish(value: List<String>) {
                        if (resumed.compareAndSet(false, true)) {
                            runCatching { webView.destroy() }
                            if (cont.isActive) cont.resume(value)
                        }
                    }
                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, pageUrl: String?) {
                            val js = """
                                (function(){
                                  var og = document.querySelector('meta[property="og:url"]');
                                  var canon = document.querySelector('link[rel="canonical"]');
                                  return JSON.stringify({
                                    url: location.href,
                                    og: og ? og.content : '',
                                    canon: canon ? canon.href : ''
                                  });
                                })()
                            """.trimIndent()
                            view?.evaluateJavascript(js) { result ->
                                val decoded = decodeJsString(result)
                                val candidates = mutableListOf<String>()
                                if (!decoded.isNullOrBlank()) {
                                    runCatching {
                                        val obj = JSONObject(decoded)
                                        for (k in listOf("url", "og", "canon")) {
                                            obj.optString(k).takeIf { it.isNotBlank() }?.let { candidates.add(it) }
                                        }
                                    }
                                }
                                pageUrl?.let { candidates.add(0, it) }
                                finish(candidates)
                            }
                        }
                    }
                    cont.invokeOnCancellation {
                        // Runs on the cancelling thread; WebView must be touched on its own (main) thread.
                        webView.post { runCatching { webView.destroy() } }
                    }
                    webView.loadUrl(url)
                }
            } ?: emptyList()
        }

    private fun newWebView(context: Context, url: String, platform: Platform): WebView {
        // Apply imported cookies (if the user saved any) to this browser session.
        val cookieHeader = CookieStore.get(context, platform)
        if (!cookieHeader.isNullOrBlank()) {
            val manager = CookieManager.getInstance()
            manager.setAcceptCookie(true)
            for ((name, value) in CookieStore.parsePairs(cookieHeader)) {
                manager.setCookie(url, "$name=$value")
            }
        }
        return WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = false
            settings.saveFormData = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.userAgentString = Net.DESKTOP_UA
            // Hardening: no local-file/content access, no geolocation, no mixed content.
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setGeolocationEnabled(false)
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
    }

    private fun decodeJsString(result: String?): String? {
        if (result.isNullOrBlank() || result == "null") return null
        return runCatching { JSONTokener(result).nextValue() as? String }.getOrNull()
    }
}
