package com.vidgrab.app.extractors

import android.content.Context
import com.vidgrab.app.data.FormatOption
import com.vidgrab.app.data.Platform
import com.vidgrab.app.data.VideoInfo
import com.vidgrab.app.network.Net
import kotlinx.coroutines.CancellationException
import java.io.IOException

object FacebookExtractor {

    fun findVideoId(url: String): String? {
        val patterns = listOf(
            Regex("[?&]v=(\\d+)"),
            Regex("/videos/(\\d+)"),
            Regex("/reel/(\\d+)"),
            Regex("video_id=(\\d+)"),
            Regex("/watch/\\?v=(\\d+)")
        )
        for (p in patterns) p.find(url)?.let { return it.groupValues[1] }
        return null
    }

    /** Searches a fetched page (share/short-link landing page) for the canonical video ID. */
    fun findVideoIdInHtml(html: String): String? {
        // og:url / canonical usually points at the real video page.
        metaContent(html, "og:url")?.let { og ->
            findVideoId(decodeHtmlEntities(og))?.let { return it }
        }
        Regex("""<link[^>]*rel="canonical"[^>]*href="([^"]+)"""").find(html)?.let { m ->
            findVideoId(decodeHtmlEntities(m.groupValues[1]))?.let { return it }
        }
        val patterns = listOf(
            Regex("""(?:/videos/|/reel/)(\d{8,})"""),
            Regex("""watch/\?v=(\d{8,})"""),
            Regex("""video_id["']?\s*[:=]\s*["']?(\d{8,})"""),
            Regex("""["']videoID["']\s*:\s*["']?(\d{8,})""")
        )
        for (p in patterns) p.find(html)?.let { return it.groupValues[1] }
        return null
    }

    suspend fun extract(rawUrl: String, context: Context? = null, cookieHeader: String? = null): VideoInfo {
        val headers = mutableMapOf(
            "User-Agent" to Net.DESKTOP_UA,
            "Accept-Language" to "en-US,en;q=0.9"
        )
        if (!cookieHeader.isNullOrBlank()) headers["Cookie"] = cookieHeader
        // Pull the first URL out of the pasted text (shares often include extra words).
        val urlOnly = Regex("""https?://\S+""").find(rawUrl)?.value
            ?.trimEnd(',', '"', '\'') ?: rawUrl.trim()

        var videoId = findVideoId(urlOnly)

        // Short/share links (fb.watch/..., facebook.com/share/v/..., /share/r/...)
        // contain no numeric ID — resolve them by following redirects and
        // searching the returned page for the canonical video URL. Facebook
        // serves logged-out browsers a login wall, but its crawler gets a
        // preview page whose og:url/canonical points at the real video, so
        // try the crawler agent first, then desktop/mobile browsers.
        if (videoId == null) {
            val userAgents = listOf(
                "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)",
                Net.DESKTOP_UA,
                Net.BROWSER_UA
            )
            for (ua in userAgents) {
                try {
                    val uaHeaders = mapOf(
                        "User-Agent" to ua,
                        "Accept-Language" to "en-US,en;q=0.9"
                    )
                    val (finalUrl, body) = Net.getText(urlOnly, uaHeaders)
                    videoId = findVideoId(finalUrl) ?: findVideoIdInHtml(body)
                    if (videoId != null) break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) { /* try the next agent */ }
            }
        }

        // Browser fallback: load the link in a real WebView and read its canonical URL.
        if (videoId == null && context != null) {
            val candidates = try {
                WebViewFallback.facebookCandidates(context, urlOnly)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            for (candidate in candidates) {
                videoId = findVideoId(candidate) ?: findVideoIdInHtml(candidate)
                if (videoId != null) break
            }
        }

        val resolvedId = videoId
            ?: throw ExtractionException("Could not read that Facebook link. Copy the video link again from the Facebook app's Share menu and try once more.")

        val (_, embedHtml) = Net.getText(
            "https://www.facebook.com/video/embed?video_id=$resolvedId",
            headers
        )
        val hd = extractSrc(embedHtml, "hd_src")
        val sd = extractSrc(embedHtml, "sd_src")
        if (hd.isNullOrBlank() && sd.isNullOrBlank()) {
            throw ExtractionException(
                "That Facebook video is private or unavailable without login. Try a public video link."
            )
        }

        val dlHeaders = mapOf(
            "User-Agent" to Net.DESKTOP_UA,
            "Referer" to "https://www.facebook.com/"
        )
        val formats = mutableListOf<FormatOption>()
        if (!hd.isNullOrBlank()) {
            formats.add(
                FormatOption(
                    id = "fb-hd",
                    label = "HD",
                    kind = "Video",
                    container = "mp4",
                    url = hd,
                    sizeBytes = headSize(hd, dlHeaders),
                    headers = dlHeaders
                )
            )
        }
        if (!sd.isNullOrBlank()) {
            formats.add(
                FormatOption(
                    id = "fb-sd",
                    label = "SD",
                    kind = "Video",
                    container = "mp4",
                    url = sd,
                    sizeBytes = headSize(sd, dlHeaders),
                    headers = dlHeaders
                )
            )
        }

        val (title, thumbnail) = fetchWatchMeta(resolvedId, headers)
        val duration = Regex(""""duration_s":(\d+)""").find(embedHtml)?.groupValues?.get(1)?.toLongOrNull()

        return VideoInfo(
            platform = Platform.FACEBOOK,
            title = title ?: "Facebook video $resolvedId",
            author = null,
            durationSeconds = duration,
            thumbnailUrl = thumbnail,
            sourceUrl = "https://www.facebook.com/watch/?v=$resolvedId",
            formats = formats
        )
    }

    internal fun extractSrc(html: String, key: String): String? {
        val m = Regex(""""$key":"((?:[^"\\]|\\.)*)"""").find(html) ?: return null
        return unescapeEmbeddedJson(m.groupValues[1]).ifBlank { null }
    }

    private fun fetchWatchMeta(videoId: String, headers: Map<String, String>): Pair<String?, String?> {
        return try {
            val (_, html) = Net.getText("https://www.facebook.com/watch/?v=$videoId", headers)
            val ogTitle = metaContent(html, "og:title")
            val ogImage = metaContent(html, "og:image")
            val cleanTitle = ogTitle?.let { raw ->
                val decoded = decodeHtmlEntities(raw)
                val parts = decoded.split("|").map { it.trim() }.filter { it.isNotBlank() }
                when {
                    parts.size >= 2 -> parts[1]
                    parts.size == 1 -> parts[0]
                    else -> null
                }?.removeSuffix("Facebook")?.trim()?.trim('|')?.trim()
            } ?: Regex("<title>([^<]*)</title>").find(html)?.groupValues?.get(1)
                ?.let { decodeHtmlEntities(it).removeSuffix("| Facebook").trim() }
            cleanTitle to ogImage
        } catch (e: Exception) {
            null to null
        }
    }

    private fun metaContent(html: String, property: String): String? {
        val patterns = listOf(
            Regex("<meta[^>]*property=\"$property\"[^>]*content=\"([^\"]*)\"", RegexOption.IGNORE_CASE),
            Regex("<meta[^>]*content=\"([^\"]*)\"[^>]*property=\"$property\"", RegexOption.IGNORE_CASE)
        )
        for (p in patterns) p.find(html)?.let { return it.groupValues[1] }
        return null
    }

    private fun headSize(url: String, headers: Map<String, String>): Long? {
        return try {
            val req = Net.newRequest(url, headers).head().build()
            Net.execute(req).use { resp ->
                if (resp.isSuccessful) resp.header("Content-Length")?.toLongOrNull() else null
            }
        } catch (e: Exception) {
            null
        }
    }
}
