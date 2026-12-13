package com.vidgrab.app.extractors

import android.content.Context
import com.vidgrab.app.data.CookieStore
import com.vidgrab.app.data.Platform
import com.vidgrab.app.data.SubtitleTrack
import com.vidgrab.app.data.VideoInfo

class ExtractionException(message: String) : Exception(message)

object UrlUtils {
    fun detect(rawUrl: String): Platform {
        val u = rawUrl.trim().lowercase()
        return when {
            u.contains("youtube.com") || u.contains("youtu.be") -> Platform.YOUTUBE
            u.contains("tiktok.com") -> Platform.TIKTOK
            u.contains("facebook.com") || u.contains("fb.watch") || u.contains("fb.com/") -> Platform.FACEBOOK
            else -> Platform.UNKNOWN
        }
    }

    /** Must be executed on an IO dispatcher (WebView fallback switches to Main internally). */
    suspend fun extract(rawUrl: String, context: Context? = null): VideoInfo {
        val url = rawUrl.trim()
        if (url.isBlank()) throw ExtractionException("Paste a video link first")
        val platform = detect(url)
        val cookieHeader = CookieStore.get(context, platform)
        return when (platform) {
            Platform.YOUTUBE -> YouTubeExtractor.extract(url, cookieHeader)
            Platform.TIKTOK -> {
                try {
                    TikTokExtractor.extract(url, cookieHeader)
                } catch (e: ExtractionException) {
                    // Browser fallback: a real WebView often gets the data
                    // when the plain web request is blocked.
                    val html = if (context != null) {
                        try {
                            WebViewFallback.tikTokPage(context, url)
                        } catch (_: Exception) {
                            null
                        }
                    } else null
                    if (html != null) {
                        try {
                            return TikTokExtractor.parseUniversal(
                                html, url.substringBefore('?')
                            )
                        } catch (_: ExtractionException) {
                            throw e
                        }
                    }
                    throw e
                }
            }
            Platform.FACEBOOK -> FacebookExtractor.extract(url, context, cookieHeader)
            Platform.UNKNOWN -> throw ExtractionException(
                "Unsupported link. Paste a YouTube, TikTok or Facebook video link."
            )
        }
    }
}

/** Decodes JSON-style unicode escapes (\uXXXX, \/, \\) found in embedded page JSON. */
fun unescapeEmbeddedJson(raw: String): String {
    val sb = StringBuilder()
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        if (c == '\\' && i + 1 < raw.length) {
            when (raw[i + 1]) {
                'u' -> {
                    if (i + 5 < raw.length) {
                        val hex = raw.substring(i + 2, i + 6)
                        val code = hex.toIntOrNull(16)
                        if (code != null) {
                            sb.append(code.toChar())
                            i += 6
                            continue
                        }
                    }
                    sb.append(c); i++
                }
                '/' -> { sb.append('/'); i += 2 }
                '\\' -> { sb.append('\\'); i += 2 }
                'n' -> { sb.append('\n'); i += 2 }
                't' -> { sb.append('\t'); i += 2 }
                '"' -> { sb.append('"'); i += 2 }
                else -> { sb.append(raw[i + 1]); i += 2 }
            }
        } else {
            sb.append(c); i++
        }
    }
    return sb.toString()
}

fun decodeHtmlEntities(raw: String): String {
    var s = raw
    s = Regex("&#x([0-9a-fA-F]+);").replace(s) { m ->
        m.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: m.value
    }
    s = Regex("&#(\\d+);").replace(s) { m ->
        m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: m.value
    }
    return s.replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
}

fun mimeContainer(mimeType: String?): String {
    if (mimeType.isNullOrBlank()) return "mp4"
    val main = mimeType.split(";")[0].trim()
    val subtype = main.substringAfter("/", main)
    return when (subtype.lowercase()) {
        "mp4", "x-m4v" -> "mp4"
        "webm" -> "webm"
        "3gpp" -> "3gp"
        "mpeg" -> "mp3"
        "x-m4a", "aac" -> "m4a"
        else -> subtype.lowercase()
    }
}
