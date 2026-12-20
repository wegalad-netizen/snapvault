package com.vidgrab.app.network

import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

object Net {
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(180, TimeUnit.SECONDS)
            // Cookies are managed manually where needed (TikTok WAF).
            .cookieJar(CookieJar.NO_COOKIES)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    /**
     * Client for long-running transfers (media downloads, APK updates). The shared
     * [client] caps a whole call at 180 s, which aborts big downloads mid-stream on
     * slow connections; here only connect/read/write stalls are bounded.
     */
    val downloadClient: OkHttpClient by lazy {
        client.newBuilder()
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    /** Short-timeout client for quick best-effort calls (stats, update checks). */
    val shortClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    fun fetchTextShort(request: Request): Pair<String, String> {
        shortClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code} while fetching ${request.url}")
            }
            val body = resp.body?.string() ?: ""
            return resp.request.url.toString() to body
        }
    }

    fun newRequest(url: String, headers: Map<String, String> = emptyMap()): Request.Builder {
        val b = Request.Builder().url(url)
        for ((k, v) in headers) b.header(k, v)
        return b
    }

    /** Executes a request and returns (finalUrl, body). Throws on non-2xx. */
    fun fetchText(request: Request): Pair<String, String> {
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code} while fetching ${request.url}")
            }
            val body = resp.body?.string() ?: ""
            return resp.request.url.toString() to body
        }
    }

    fun getText(url: String, headers: Map<String, String> = emptyMap()): Pair<String, String> =
        fetchText(newRequest(url, headers).get().build())

    fun postText(url: String, body: RequestBody, headers: Map<String, String> = emptyMap()): Pair<String, String> =
        fetchText(newRequest(url, headers).post(body).build())

    fun execute(request: Request): Response = client.newCall(request).execute()

    /** Executes a long-running transfer (media download, APK update) without an overall call timeout. */
    fun executeDownload(request: Request): Response = downloadClient.newCall(request).execute()
}
