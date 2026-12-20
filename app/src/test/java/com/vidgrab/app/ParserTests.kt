package com.vidgrab.app

import com.vidgrab.app.data.CookieStore
import com.vidgrab.app.data.Platform
import com.vidgrab.app.data.sanitizeFileName
import com.vidgrab.app.download.ClipExporter
import com.vidgrab.app.extractors.FacebookExtractor
import com.vidgrab.app.extractors.TikTokExtractor
import com.vidgrab.app.extractors.UrlUtils
import com.vidgrab.app.extractors.decodeHtmlEntities
import com.vidgrab.app.extractors.unescapeEmbeddedJson
import com.vidgrab.app.ui.scanStatusesUnder
import com.vidgrab.app.update.Updater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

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

    @Test
    fun urlDetectionUsesHostNotSubstring() {
        assertEquals(Platform.UNKNOWN, UrlUtils.detect("https://attacker.example/?tiktok.com"))
        assertEquals(Platform.UNKNOWN, UrlUtils.detect("https://evil-youtube.com/watch?v=1"))
        assertEquals(Platform.TIKTOK, UrlUtils.detect("https://www.tiktok.com/@bob/video/123"))
        assertEquals(Platform.YOUTUBE, UrlUtils.detect("https://m.youtube.com/watch?v=abc"))
        assertEquals(Platform.YOUTUBE, UrlUtils.detect("youtu.be/abc"))
        assertEquals(Platform.FACEBOOK, UrlUtils.detect("https://fb.watch/abc"))
        assertEquals(Platform.UNKNOWN, UrlUtils.detect("just some text"))
    }

    @Test
    fun firstUrlFromText() {
        assertEquals(
            "https://youtube.com/watch?v=x",
            UrlUtils.firstUrl("check https://youtube.com/watch?v=x out")
        )
        assertEquals("https://youtube.com/watch?v=x", UrlUtils.firstUrl("youtube.com/watch?v=x"))
        assertNull(UrlUtils.firstUrl("no link here"))
    }

    @Test
    fun embeddedJsonAndHtmlEntities() {
        assertEquals("😀", decodeHtmlEntities("&#x1F600;"))
        assertEquals("é", decodeHtmlEntities("&#233;"))
        assertEquals("a\rb\bc", unescapeEmbeddedJson("a\\rb\\bc"))
    }

    @Test
    fun versionComparison() {
        assertTrue(Updater.isNewer("v6.0.1", "6.0.0"))
        assertTrue(Updater.isNewer("6.10.0", "6.9.9"))
        assertFalse(Updater.isNewer("6.0.0", "6.0.0"))
        assertFalse(Updater.isNewer("5.9.9", "6.0.0"))
    }

    @Test
    fun crashReportUrlRedaction() {
        val out = CrashReporter.redactUrls(
            "failed https://cdn.example.com/video.mp4?token=secret while downloading"
        )
        assertTrue(out.contains("https://cdn.example.com/…"))
        assertFalse(out.contains("token=secret"))
    }

    @Test
    fun fileNameSanitizing() {
        assertEquals("a_b_c", sanitizeFileName("a/b:c"))
        assertEquals("video", sanitizeFileName("   "))
    }

    @Test
    fun whatsAppStatusesIncludePerAccountFolders() {
        val ext = Files.createTempDirectory("wa-status").toFile()
        try {
            fun touch(rel: String): File {
                val f = File(ext, rel)
                f.parentFile?.mkdirs()
                f.writeBytes(byteArrayOf(1, 2, 3))
                return f
            }
            val business = touch("Android/media/com.whatsapp.w4b/WhatsApp Business/Media/.Statuses/biz.mp4")
            val personal = touch("Android/media/com.whatsapp/WhatsApp/accounts/1006/Media/.Statuses/personal.mp4")
            val legacy = touch("WhatsApp/Media/.Statuses/legacy.jpg")
            touch("Android/media/com.whatsapp/WhatsApp/accounts/1006/Media/.Statuses/.nomedia")
            val found = scanStatusesUnder(ext)
            val paths = found.map { it.path }.toSet()
            assertTrue(paths.contains(business.absolutePath))
            assertTrue(paths.contains(personal.absolutePath))
            assertTrue(paths.contains(legacy.absolutePath))
            assertFalse(found.any { it.name == ".nomedia" })
            val personalFile = found.first { it.name == "personal.mp4" }
            assertTrue(personalFile.isVideo)
            assertTrue(personalFile.mimeType.startsWith("video/"))
        } finally {
            ext.deleteRecursively()
        }
    }
}
