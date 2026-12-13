package com.vidgrab.app.extractors

import com.vidgrab.app.data.FormatOption
import com.vidgrab.app.data.Platform
import com.vidgrab.app.data.VideoInfo
import com.vidgrab.app.network.Net
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

object YouTubeExtractor {

    fun extractVideoId(url: String): String? {
        val patterns = listOf(
            Regex("[?&]v=([\\w-]{6,})"),
            Regex("youtu\\.be/([\\w-]{6,})"),
            Regex("/shorts/([\\w-]{6,})"),
            Regex("/embed/([\\w-]{6,})"),
            Regex("/live/([\\w-]{6,})"),
            Regex("/v/([\\w-]{6,})")
        )
        for (p in patterns) {
            p.find(url)?.let { return it.groupValues[1] }
        }
        return null
    }

    private data class ClientSpec(
        val name: String,
        val number: Int,
        val userAgent: String,
        val context: JSONObject
    )

    private fun androidClient() = ClientSpec(
        name = "ANDROID",
        number = 3,
        userAgent = "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip",
        context = JSONObject()
            .put("clientName", "ANDROID")
            .put("clientVersion", "21.26.364")
            .put("androidSdkVersion", 30)
            .put("userAgent", "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip")
            .put("osName", "Android")
            .put("osVersion", "11")
    )

    private fun visionosClient() = ClientSpec(
        name = "VISIONOS",
        number = 101,
        userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        context = JSONObject()
            .put("clientName", "VISIONOS")
            .put("clientVersion", "1.02")
            .put("deviceMake", "Apple")
            .put("deviceModel", "RealityDevice17,1")
            .put("userAgent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15")
            .put("osName", "visionOS")
            .put("osVersion", "26.5.23O471")
    )

    private fun iosProducerClient() = ClientSpec(
        name = "IOS_PRODUCER",
        number = 92,
        userAgent = "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
        context = JSONObject()
            .put("clientName", "IOS_PRODUCER")
            .put("clientVersion", "0.147.945")
            .put("deviceMake", "Apple")
            .put("deviceModel", "iPhone16,2")
            .put("userAgent", "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)")
            .put("osName", "iPhone")
            .put("osVersion", "18.3.2.22D82")
    )

    suspend fun extract(rawUrl: String, cookieHeader: String? = null): VideoInfo {
        val videoId = extractVideoId(rawUrl)
            ?: throw ExtractionException("Could not find a YouTube video ID in that link")

        val visitorData = fetchVisitorData(videoId, cookieHeader)
        val androidSpec = androidClient()
        val iosSpec = iosProducerClient()
        val visionSpec = visionosClient()
        if (!visitorData.isNullOrBlank()) {
            androidSpec.context.put("visitorData", visitorData)
            iosSpec.context.put("visitorData", visitorData)
            visionSpec.context.put("visitorData", visitorData)
        }

        val androidResp = player(videoId, androidSpec, visitorData, cookieHeader)
        val androidStatus = androidResp.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
        if (androidStatus != "OK" && androidResp.optJSONObject("streamingData") == null) {
            val reason = androidResp.optJSONObject("playabilityStatus")?.optString("reason").orEmpty()
            throw ExtractionException(
                if (reason.isNotBlank()) "YouTube: $reason" else "YouTube refused this video (status: $androidStatus)"
            )
        }

        val iosResp = runCatching { player(videoId, iosSpec, visitorData, cookieHeader) }.getOrNull()
        val iosData = iosResp?.optJSONObject("streamingData")

        val details = androidResp.optJSONObject("videoDetails")
        val title = details?.optString("title").orEmpty().ifBlank { "YouTube video" }
        val author = details?.optString("author")?.takeIf { it.isNotBlank() }
        val duration = details?.optString("lengthSeconds")?.toLongOrNull()
        val thumbnail = pickThumbnail(details?.optJSONObject("thumbnail")?.optJSONArray("thumbnails"))

        val formats = mutableListOf<FormatOption>()

        // --- Adaptive split streams from IOS_PRODUCER (combined in-app via MediaMuxer) ---
        val adaptive = iosData?.optJSONArray("adaptiveFormats")
        if (adaptive != null) {
            val videos = mutableListOf<JSONObject>()
            val audios = mutableListOf<JSONObject>()
            for (i in 0 until adaptive.length()) {
                val f = adaptive.optJSONObject(i) ?: continue
                if (f.optString("url").isBlank()) continue
                val mime = f.optString("mimeType")
                when {
                    mime.startsWith("video/mp4") -> videos.add(f)
                    mime.startsWith("audio/mp4") -> audios.add(f)
                }
            }
            // Merge higher-resolution MP4 streams from the VISIONOS client
            // (1440p/2160p and beyond when the video has them).
            val visionResp = runCatching { player(videoId, visionSpec, visitorData, cookieHeader) }.getOrNull()
            val visionAdaptive = visionResp?.optJSONObject("streamingData")?.optJSONArray("adaptiveFormats")
            if (visionAdaptive != null) {
                val knownHeights = videos.map { it.optInt("height") }.toMutableSet()
                for (i in 0 until visionAdaptive.length()) {
                    val f = visionAdaptive.optJSONObject(i) ?: continue
                    if (!f.optString("mimeType").startsWith("video/mp4")) continue
                    if (f.optString("url").isBlank()) continue
                    if (knownHeights.add(f.optInt("height"))) videos.add(f)
                }
            }

            val bestAudio = audios.firstOrNull { it.optInt("itag") == 140 }
                ?: audios.maxByOrNull { it.optLong("bitrate") }
            if (bestAudio != null) {
                val audioUrl = bestAudio.optString("url")
                val audioSize = bestAudio.optString("contentLength").toLongOrNull()
                val iosHeaders = mapOf("User-Agent" to iosProducerClient().userAgent)
                videos.sortedByDescending { it.optInt("height") }.forEach { v ->
                    val rawLabel = v.optString("qualityLabel").ifBlank { "${v.optInt("height")}p" }
                    val height = v.optInt("height")
                    val label = when {
                        height >= 4320 && !rawLabel.contains("8K") -> "$rawLabel (8K)"
                        height in 2160..4319 && !rawLabel.contains("4K") -> "$rawLabel (4K)"
                        else -> rawLabel
                    }
                    val vSize = v.optString("contentLength").toLongOrNull()
                    val total = if (vSize != null && audioSize != null) vSize + audioSize else vSize
                    formats.add(
                        FormatOption(
                            id = "yt-v${v.optInt("itag")}",
                            label = label,
                            kind = "Video + Audio",
                            container = "mp4",
                            videoUrl = v.optString("url"),
                            audioUrl = audioUrl,
                            sizeBytes = total,
                            videoHeaders = iosHeaders,
                            audioHeaders = iosHeaders
                        )
                    )
                }
                formats.add(
                    FormatOption(
                        id = "yt-a${bestAudio.optInt("itag")}",
                        label = "Audio only",
                        kind = "Audio",
                        container = "m4a",
                        url = audioUrl,
                        sizeBytes = audioSize,
                        headers = iosHeaders
                    )
                )
            }
        }

        // --- Muxed formats from ANDROID (single-file, includes 360p) ---
        val muxed = androidResp.optJSONObject("streamingData")?.optJSONArray("formats")
        val androidUa = androidClient().userAgent
        if (muxed != null) {
            for (i in 0 until muxed.length()) {
                val f = muxed.optJSONObject(i) ?: continue
                val url = f.optString("url")
                if (url.isBlank()) continue
                val label = f.optString("qualityLabel").ifBlank { "360p" }
                formats.add(
                    FormatOption(
                        id = "yt-m${f.optInt("itag")}",
                        label = label,
                        kind = "Video",
                        container = mimeContainer(f.optString("mimeType")),
                        url = url,
                        sizeBytes = f.optString("contentLength").toLongOrNull(),
                        headers = mapOf("User-Agent" to androidUa)
                    )
                )
            }
        }

        // Give combined (split) formats a muxed-with-sound fallback in case
        // merging tracks fails on a particular device.
        val muxedFallbackUrl = formats.firstOrNull { it.kind == "Video" && it.url != null }?.url
        if (muxedFallbackUrl != null) {
            for (i in formats.indices) {
                if (formats[i].isCombined) {
                    formats[i] = formats[i].copy(fallbackUrls = listOf(muxedFallbackUrl))
                }
            }
        }

        // De-duplicate by label+kind keeping the first (highest priority) entry.
        val seen = mutableSetOf<String>()
        val deduped = formats.filter { f -> seen.add("${f.label}|${f.kind}") }
        if (deduped.isEmpty()) {
            throw ExtractionException("No downloadable formats were returned for this video")
        }

        val captionTracks = mutableListOf<com.vidgrab.app.data.SubtitleTrack>()
        val captionTracksArr = androidResp.optJSONObject("captions")
            ?.optJSONObject("playerCaptionsTracklistRenderer")
            ?.optJSONArray("captionTracks")
        if (captionTracksArr != null) {
            for (i in 0 until captionTracksArr.length()) {
                val t = captionTracksArr.optJSONObject(i) ?: continue
                val baseUrl = t.optString("baseUrl")
                if (baseUrl.isBlank()) continue
                val lang = t.optString("languageCode")
                val nameObj = t.optJSONObject("name")
                var name = nameObj?.optString("simpleText") ?: ""
                if (name.isBlank()) {
                    val runs = nameObj?.optJSONArray("runs")
                    if (runs != null && runs.length() > 0) {
                        name = runs.optJSONObject(0)?.optString("text") ?: ""
                    }
                }
                if (name.isBlank()) name = lang
                captionTracks.add(
                    com.vidgrab.app.data.SubtitleTrack(
                        name = name,
                        languageCode = lang,
                        baseUrl = baseUrl,
                        isAutoGenerated = t.optString("kind") == "asr"
                    )
                )
            }
        }

        return VideoInfo(
            platform = Platform.YOUTUBE,
            title = title,
            author = author,
            durationSeconds = duration,
            thumbnailUrl = thumbnail,
            sourceUrl = "https://www.youtube.com/watch?v=$videoId",
            formats = deduped,
            captionTracks = captionTracks
        )
    }

    private fun fetchVisitorData(videoId: String, cookieHeader: String? = null): String? {
        return try {
            val headers = mutableMapOf(
                "User-Agent" to Net.DESKTOP_UA,
                "Accept-Language" to "en-US,en;q=0.9"
            )
            if (!cookieHeader.isNullOrBlank()) headers["Cookie"] = cookieHeader
            val (_, body) = Net.getText(
                "https://www.youtube.com/watch?v=$videoId&hl=en",
                headers
            )
            Regex(""""visitorData":"(.*?)"""").find(body)?.groupValues?.get(1)?.let { unescapeEmbeddedJson(it) }
        } catch (e: Exception) {
            null
        }
    }

    private fun player(videoId: String, client: ClientSpec, visitorData: String?, cookieHeader: String? = null): JSONObject {
        val ctx = JSONObject()
            .put("client", client.context)
            .put("user", JSONObject().put("lockedSafetyMode", false))
            .put("request", JSONObject().put("useSsl", true))
        val body = JSONObject()
            .put("videoId", videoId)
            .put("context", ctx)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
            .put(
                "playbackContext",
                JSONObject().put(
                    "contentPlaybackContext",
                    JSONObject().put("html5Preference", "HTML5_PREF_WANTS")
                )
            )

        val headers = mutableMapOf(
            "Content-Type" to "application/json",
            "User-Agent" to client.userAgent,
            "X-YouTube-Client-Name" to client.number.toString(),
            "X-YouTube-Client-Version" to client.context.optString("clientVersion"),
            "Accept-Language" to "en-US,en;q=0.9"
        )
        if (!visitorData.isNullOrBlank()) headers["X-Goog-Visitor-Id"] = visitorData
        if (!cookieHeader.isNullOrBlank()) headers["Cookie"] = cookieHeader

        val requestBody = body.toString().toRequestBody("application/json".toMediaType())
        val (_, text) = Net.postText(
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
            requestBody,
            headers
        )
        return try {
            JSONObject(text)
        } catch (e: Exception) {
            throw IOException("YouTube returned an unreadable response")
        }
    }

    fun playlistId(url: String): String? =
        Regex("[?&]list=([\\w-]+)").find(url)?.groupValues?.get(1)

    /** Blocking call — returns up to 50 canonical watch URLs from a playlist page. */
    fun fetchPlaylistVideoUrls(rawUrl: String, cookieHeader: String? = null): List<String> {
        val listId = playlistId(rawUrl)
            ?: throw ExtractionException("Could not find a playlist ID in that link")
        val headers = mutableMapOf(
            "User-Agent" to Net.DESKTOP_UA,
            "Accept-Language" to "en-US,en;q=0.9"
        )
        if (!cookieHeader.isNullOrBlank()) headers["Cookie"] = cookieHeader
        val (_, body) = Net.getText("https://www.youtube.com/playlist?list=$listId", headers)
        val seen = linkedSetOf<String>()
        for (m in Regex(""""videoId":"([\w-]{11})"""").findAll(body)) {
            seen.add(m.groupValues[1])
            if (seen.size >= 50) break
        }
        if (seen.isEmpty()) throw ExtractionException("No videos found in that playlist (it may be private)")
        return seen.map { "https://www.youtube.com/watch?v=$it" }
    }

    private fun pickThumbnail(thumbs: JSONArray?): String? {
        if (thumbs == null || thumbs.length() == 0) return null
        var best: String? = null
        for (i in 0 until thumbs.length()) {
            val url = thumbs.optJSONObject(i)?.optString("url")
            if (!url.isNullOrBlank()) best = url
        }
        return best
    }
}
