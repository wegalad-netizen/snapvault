package com.vidgrab.app.extractors

import java.util.Base64
import com.vidgrab.app.data.CookieStore
import com.vidgrab.app.data.FormatOption
import com.vidgrab.app.data.Platform
import com.vidgrab.app.data.VideoInfo
import com.vidgrab.app.network.Net
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

object TikTokExtractor {

    // Concurrent extractions (UI + DownloadService link refresh) must not corrupt this.
    private val cookieStore = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun cookieHeader(): String? {
        if (cookieStore.isEmpty()) return null
        return cookieStore.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun absorbCookies(res: okhttp3.Response) {
        for (header in res.headers("Set-Cookie")) {
            val pair = header.split(";")[0]
            val idx = pair.indexOf('=')
            if (idx > 0) {
                cookieStore[pair.substring(0, idx).trim()] = pair.substring(idx + 1).trim()
            }
        }
    }

    private data class Page(val finalUrl: String, val html: String)

    private fun fetchOnce(url: String): Page {
        val headers = mutableMapOf(
            "User-Agent" to Net.DESKTOP_UA,
            "Accept-Language" to "en-US,en;q=0.9",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8"
        )
        cookieHeader()?.let { headers["Cookie"] = it }
        val req = Net.newRequest(url, headers).get().build()
        Net.execute(req).use { resp ->
            absorbCookies(resp)
            val body = resp.body?.string() ?: ""
            if (!resp.isSuccessful) throw ExtractionException("TikTok returned HTTP ${resp.code}")
            return Page(resp.request.url.toString(), body)
        }
    }

    private fun attrClass(html: String, id: String): String? {
        val idx = html.indexOf("id=\"$id\"")
        if (idx < 0) return null
        val window = html.substring(idx, minOf(html.length, idx + 600))
        return Regex("class=\"([^\"]*)\"").find(window)?.groupValues?.get(1)
    }

    /** Solves TikTok's proof-of-work WAF challenge. Returns true if a challenge was present. */
    private suspend fun solveChallenge(html: String): Boolean {
        val cs = attrClass(html, "cs") ?: return false
        val wci = attrClass(html, "wci") ?: return false
        val rci = attrClass(html, "rci")
        val rs = attrClass(html, "rs")
        val rsId = attrClass(html, "rs_id")

        fun malformed(): Nothing = throw ExtractionException("TikTok verification challenge was malformed")
        val data = runCatching {
            JSONObject(String(Base64.getDecoder().decode(cs), Charsets.UTF_8))
        }.getOrElse { malformed() }
        val v = data.optJSONObject("v") ?: return false
        val prefix = runCatching { Base64.getDecoder().decode(v.optString("a")) }.getOrElse { malformed() }
        val expected = runCatching { Base64.getDecoder().decode(v.optString("c")) }.getOrElse { malformed() }

        val digest = MessageDigest.getInstance("SHA-256")
        var found: Int? = null
        for (i in 0..1_000_000) {
            if (i and 0xFF == 0) coroutineContext.ensureActive()
            digest.reset()
            digest.update(prefix)
            val h = digest.digest(i.toString().toByteArray(Charsets.UTF_8))
            if (h.contentEquals(expected)) { found = i; break }
        }
        val answer = found ?: throw ExtractionException("TikTok verification challenge could not be solved")
        data.put("d", Base64.getEncoder().encodeToString(answer.toString().toByteArray(Charsets.UTF_8)))
        val cookieValue = Base64.getEncoder().encodeToString(data.toString().toByteArray(Charsets.UTF_8))
        cookieStore[wci] = cookieValue
        if (!rci.isNullOrBlank() && !rs.isNullOrBlank()) cookieStore[rci] = rs
        if (!rsId.isNullOrBlank()) cookieStore["waforigin_id"] = rsId
        return true
    }

    private suspend fun fetchPage(url: String): Page {
        var page = fetchOnce(url)
        if (page.html.contains("id=\"cs\"")) {
            if (solveChallenge(page.html)) {
                page = fetchOnce(url)
            }
        }
        return page
    }

    suspend fun extract(rawUrl: String, importedCookies: String? = null): VideoInfo {
        cookieStore.putAll(CookieStore.parsePairs(importedCookies))
        // Resolve short links (vm.tiktok.com / vt.tiktok.com) to the canonical URL.
        var targetUrl = rawUrl
        if (rawUrl.contains("vm.tiktok.com") || rawUrl.contains("vt.tiktok.com")) {
            try {
                targetUrl = fetchOnce(rawUrl).finalUrl
            } catch (e: Exception) {
                throw ExtractionException("Could not open that TikTok short link")
            }
        }
        val fetchUrl = if (targetUrl.contains('?')) targetUrl else "$targetUrl?lang=en"
        val page = fetchPage(fetchUrl)
        val canonical = page.finalUrl.substringBefore('?')
        return parseUniversal(page.html, canonical)
    }

    fun parseUniversal(html: String, canonical: String): VideoInfo {
        val udMatch = Regex("""<script id="__UNIVERSAL_DATA_FOR_REHYDRATION__"[^>]*>([\s\S]*?)</script>""")
            .find(html)
            ?: throw ExtractionException("TikTok did not return video data. The video may be private or removed.")
        val root = JSONObject(udMatch.groupValues[1])
        val scope = root.optJSONObject("__DEFAULT_SCOPE__")
            ?: throw ExtractionException("TikTok did not return video data")
        val detail = scope.optJSONObject("webapp.video-detail")
        val status = detail?.optInt("statusCode", -1) ?: -1
        val item = detail?.optJSONObject("itemInfo")?.optJSONObject("itemStruct")

        if (item == null) {
            throw ExtractionException(
                when (status) {
                    10204 -> "TikTok blocked this video for your network (IP blocked). Switch to mobile data or a VPN and try again."
                    10216, 10222 -> "This TikTok post is private and needs an account that can view it."
                    else -> "Video not available (status $status). It may be private, removed, or region-locked."
                }
            )
        }

        val video = item.optJSONObject("video")
        val authorObj = item.optJSONObject("author")
        val title = item.optString("desc").ifBlank { "TikTok video" }
        val author = authorObj?.optString("uniqueId")?.takeIf { it.isNotBlank() }
        val duration = video?.optLong("duration", 0L)?.takeIf { it > 0 }
        val thumbnail = flexibleString(video?.opt("cover"))
            ?: flexibleString(video?.opt("originCover"))

        val dlHeaders = mutableMapOf(
            "User-Agent" to Net.DESKTOP_UA,
            "Referer" to canonical,
            "Accept" to "*/*"
        )
        // TikTok's prime CDN rejects media requests without the page session cookies.
        cookieHeader()?.let { dlHeaders["Cookie"] = it }
        val formats = mutableListOf<FormatOption>()
        val seenUrls = mutableSetOf<String>()

        fun addFormat(f: FormatOption) {
            val key = f.videoUrl ?: f.url
            if (!key.isNullOrBlank() && seenUrls.add(key)) formats.add(f)
        }

        // The video's own sound track (used to mux HEVC video-only streams).
        val musicObject = item.optJSONObject("music")
        val musicUrl = flexibleString(musicObject?.opt("playUrl"))
        // Standard muxed stream (with sound) — fallback if merging HEVC fails on-device.
        val playAddrUrl = flexibleString(video?.opt("playAddr"))
        val downloadAddrUrl = flexibleString(video?.opt("downloadAddr"))

        // Some TikTok bitrate streams are HEVC video-only (silent on their own);
        // detect them so they can be merged with the sound track instead.
        fun isHevcVideoOnly(url: String, vararg objs: JSONObject?): Boolean {
            val haystacks = mutableListOf(url.lowercase())
            for (o in objs) {
                if (o == null) continue
                for (k in listOf("CodecType", "codecType", "GearName", "gear_name", "Codec", "codec")) {
                    val v = o.optString(k)
                    if (v.isNotBlank()) haystacks.add(v.lowercase())
                }
            }
            return haystacks.any { it.contains("hevc") || it.contains("h265") || it.contains("bytevc") }
        }

        val muxedFallbacks = linkedSetOf<String>()

        val bitrateInfo = video?.optJSONArray("bitrateInfo")
        if (bitrateInfo != null) {
            data class BitrateEntry(val bitrate: Int, val urls: List<String>, val height: Int, val hevc: Boolean)
            val entries = mutableListOf<BitrateEntry>()
            for (i in 0 until bitrateInfo.length()) {
                val b = bitrateInfo.optJSONObject(i) ?: continue
                val playAddr = b.optJSONObject("PlayAddr") ?: continue
                val urls = sortedUrlList(playAddr)
                    .ifEmpty { listOfNotNull(playAddr.optString("src").takeIf { it.isNotBlank() }) }
                if (urls.isEmpty()) continue
                entries.add(
                    BitrateEntry(
                        bitrate = b.optInt("Bitrate"),
                        urls = urls,
                        height = playAddr.optInt("Height"),
                        hevc = isHevcVideoOnly(urls.first(), b, playAddr)
                    )
                )
            }
            // Muxed (with-sound) fallbacks, best first: non-HEVC bitrate streams,
            // then the standard play/download addresses.
            for (e in entries.sortedByDescending { it.bitrate }) {
                if (!e.hevc) muxedFallbacks.add(e.urls.first())
            }
            playAddrUrl?.takeIf { !isHevcVideoOnly(it) }?.let { muxedFallbacks.add(it) }
            downloadAddrUrl?.takeIf { !isHevcVideoOnly(it) }?.let { muxedFallbacks.add(it) }

            entries.sortedByDescending { it.bitrate }.forEach { entry ->
                val baseLabel = if (entry.height > 0) "${entry.height}p" else "HD"
                val size = if (entry.bitrate > 0 && duration != null) entry.bitrate * duration / 8 else null
                if (entry.hevc && musicUrl != null) {
                    addFormat(
                        FormatOption(
                            id = "tt-br-${formats.size}",
                            label = baseLabel,
                            kind = "Video + Audio",
                            container = "mp4",
                            videoUrl = entry.urls.first(),
                            audioUrl = musicUrl,
                            sizeBytes = size,
                            headers = dlHeaders,
                            videoHeaders = dlHeaders,
                            audioHeaders = dlHeaders,
                            fallbackUrls = muxedFallbacks
                                .filter { it != entry.urls.first() }
                                .take(3)
                        )
                    )
                } else {
                    addFormat(
                        FormatOption(
                            id = "tt-br-${formats.size}",
                            label = if (entry.hevc) "$baseLabel (no sound)" else baseLabel,
                            kind = "Video",
                            container = "mp4",
                            url = entry.urls.first(),
                            sizeBytes = size,
                            headers = dlHeaders,
                            fallbackUrls = entry.urls.drop(1)
                        )
                    )
                }
            }
        }

        playAddrUrl?.let { url ->
            if (isHevcVideoOnly(url) && musicUrl != null) {
                addFormat(
                    FormatOption(
                        id = "tt-play",
                        label = "Best quality",
                        kind = "Video + Audio",
                        container = "mp4",
                        videoUrl = url,
                        audioUrl = musicUrl,
                        headers = dlHeaders,
                        videoHeaders = dlHeaders,
                        audioHeaders = dlHeaders,
                        fallbackUrls = muxedFallbacks.filter { it != url }.take(3)
                    )
                )
            } else {
                addFormat(
                    FormatOption(
                        id = "tt-play",
                        label = "Best quality",
                        kind = "Video",
                        container = "mp4",
                        url = url,
                        headers = dlHeaders
                    )
                )
            }
        }

        downloadAddrUrl?.let { url ->
            addFormat(
                FormatOption(
                    id = "tt-dl",
                    label = "With watermark",
                    kind = "Video",
                    container = "mp4",
                    url = url,
                    headers = dlHeaders
                )
            )
        }

        val music = item.optJSONObject("music")
        flexibleString(music?.opt("playUrl"))?.let { url ->
            addFormat(
                FormatOption(
                    id = "tt-music",
                    label = "Music / audio",
                    kind = "Audio",
                    container = "m4a",
                    url = url,
                    headers = dlHeaders
                )
            )
        }

        if (formats.isEmpty()) {
            throw ExtractionException("No downloadable media found. The post may be classified or login-gated.")
        }

        return VideoInfo(
            platform = Platform.TIKTOK,
            title = title,
            author = author,
            durationSeconds = duration,
            thumbnailUrl = thumbnail,
            sourceUrl = canonical,
            formats = formats
        )
    }

    private fun flexibleString(value: Any?): String? {
        return when (value) {
            null -> null
            is String -> value.takeIf { it.isNotBlank() }
            is JSONObject -> firstUrlList(value)
                ?: value.optString("url").takeIf { it.isNotBlank() }
                ?: value.optString("src").takeIf { it.isNotBlank() }
            else -> null
        }
    }

    private fun firstUrlList(obj: JSONObject): String? =
        sortedUrlList(obj).firstOrNull()

    /** All mirror URLs from a UrlList, HTTPS first (cleartext HTTP mirrors often fail). */
    private fun sortedUrlList(obj: JSONObject): List<String> {
        val list = obj.optJSONArray("UrlList") ?: obj.optJSONArray("url_list") ?: return emptyList()
        val urls = mutableListOf<String>()
        for (i in 0 until list.length()) {
            val u = list.optString(i)
            if (u.isNotBlank() && u !in urls) urls.add(u)
        }
        return urls.sortedByDescending { it.startsWith("https://") }
    }
}
