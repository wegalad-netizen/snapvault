package com.vidgrab.app

import com.vidgrab.app.data.CookieStore
import com.vidgrab.app.data.Platform
import com.vidgrab.app.download.ClipExporter
import com.vidgrab.app.extractors.FacebookExtractor
import com.vidgrab.app.extractors.TikTokExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ParserTests {

    @Test
    fun srtParsing() {
        val cues = ClipExporter.parseSrtInternal(
            "1\n00:00:01,000 --> 00:00:03,500\nHello world\n\n2\n00:00:04,000 --> 00:00:05,000\nSecond line\n"
        )
        assertEquals(2, cues.size)
        assertEquals(1000L, cues[0].startMs)
        assertEquals(3500L, cues[0].endMs)
        assertTrue(cues[1].text.contains("Second"))
    }

    @Test
    fun facebookEmbeddedSrc() {
        val html = """{"hd_src":"https:\/\/cdn.example.com\/v.mp4?x=1\u0026y=2","sd_src":"https://cdn.example.com/sd.mp4"}"""
        assertEquals("https://cdn.example.com/v.mp4?x=1&y=2", FacebookExtractor.extractSrc(html, "hd_src"))
        assertEquals("https://cdn.example.com/sd.mp4", FacebookExtractor.extractSrc(html, "sd_src"))
    }

    @Test
    fun cookieNormalizeHeader() {
        assertEquals("a=1; b=2", CookieStore.normalize("a=1; b=2", Platform.YOUTUBE))
        assertEquals("a=1; b=2", CookieStore.normalize("Cookie: a=1; b=2", Platform.YOUTUBE))
    }

    @Test
    fun cookieNormalizeNetscape() {
        val txt = "youtube.com\tFALSE\t/\tTRUE\t0\tSID\tabc123\n.tiktok.com\tTRUE\t/\tFALSE\t0\ttt\tzzz\n"
        assertEquals("SID=abc123", CookieStore.normalize(txt, Platform.YOUTUBE))
        assertEquals("tt=zzz", CookieStore.normalize(txt, Platform.TIKTOK))
    }

    @Test
    fun tiktokUniversalData() {
        val json = """{"__DEFAULT_SCOPE__":{"webapp.video-detail":{"statusCode":0,"itemInfo":{"itemStruct":{"id":"123","desc":"hello","author":{"uniqueId":"bob"},"video":{"duration":10,"playAddr":"https://v.example.com/play.mp4","bitrateInfo":[{"Bitrate":1000,"PlayAddr":{"UrlList":["https://v.example.com/720.mp4"],"Width":720,"Height":1280}}]},"music":{"playUrl":"https://v.example.com/music.mp3"}}}}}}"""
        val html = "<script id=\"__UNIVERSAL_DATA_FOR_REHYDRATION__\" type=\"application/json\">$json</script>"
        val info = TikTokExtractor.parseUniversal(html, "https://www.tiktok.com/@bob/video/123")
        assertEquals("hello", info.title)
        assertTrue(info.formats.any { it.url?.contains("720.mp4") == true })
        assertTrue(info.formats.any { it.kind == "Audio" })
    }
}
