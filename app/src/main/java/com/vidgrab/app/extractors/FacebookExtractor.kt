package com.vidgrab.app.extractors

import com.vidgrab.app.data.FormatOption
import com.vidgrab.app.data.Platform
import com.vidgrab.app.data.VideoInfo
import com.vidgrab.app.network.Net
import java.io.IOException

object FacebookExtractor {

    private fun findVideoId(url: String): String? {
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

    fun extract(rawUrl: String): VideoInfo {
        val headers = mapOf(
            "User-Agent" to Net.DESKTOP_UA,
            "Accept-Language" to "en-US,en;q=0.9"
        )
        // Resolve short links (fb.watch/...) by following redirects.
        var effectiveUrl = rawUrl
        if (rawUrl.contains("fb.watch") || rawUrl.contains("fb.com/")) {
            try {
                val (finalUrl, _) = Net.getText(rawUrl, headers)
                effectiveUrl = finalUrl
            } catch (e: Exception) { /* fall through with original url */ }
        }

        val videoId = findVideoId(effectiveUrl) ?: findVideoId(rawUrl)
            ?: throw ExtractionException("Could not find a Facebook video ID in that link")

        val (_, embedHtml) = Net.getText(
            "https://www.facebook.com/video/embed?video_id=$videoId",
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

        val (title, thumbnail) = fetchWatchMeta(videoId, headers)
        val duration = Regex(""""duration_s":(\d+)""").find(embedHtml)?.groupValues?.get(1)?.toLongOrNull()

        return VideoInfo(
            platform = Platform.FACEBOOK,
            title = title ?: "Facebook video $videoId",
            author = null,
            durationSeconds = duration,
            thumbnailUrl = thumbnail,
            sourceUrl = "https://www.facebook.com/watch/?v=$videoId",
            formats = formats
        )
    }

    private fun extractSrc(html: String, key: String): String? {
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
