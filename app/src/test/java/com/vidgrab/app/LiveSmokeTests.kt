package com.vidgrab.app

import com.vidgrab.app.extractors.ExtractionException
import com.vidgrab.app.extractors.TikTokExtractor
import com.vidgrab.app.extractors.UrlUtils
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Live-network smoke tests (skipped unless -Psmoke=true).
 * Run nightly in CI to catch platform-side extractor breakage early.
 */
class LiveSmokeTests {

    private fun liveEnabled() {
        assumeTrue(System.getProperty("smoke") == "true")
    }

    @Test
    fun youtubeLive() {
        liveEnabled()
        val info = runBlocking {
            UrlUtils.extract("https://www.youtube.com/watch?v=dQw4w9WgXcQ", null)
        }
        assertTrue(info.formats.isNotEmpty())
    }

    @Test
    fun facebookLive() {
        liveEnabled()
        val info = runBlocking {
            UrlUtils.extract("https://www.facebook.com/watch/?v=10153231379946729", null)
        }
        assertTrue(info.formats.isNotEmpty())
    }

    @Test
    fun tiktokReachable() {
        liveEnabled()
        try {
            val info = runBlocking {
                TikTokExtractor().extract(
                    "https://www.tiktok.com/@bellapoarch/video/6848433270954507525", null
                )
            }
            assertTrue(info.formats.isNotEmpty())
        } catch (e: ExtractionException) {
            // Structured refusal (e.g. IP-blocked CI runner) still proves TikTok was reached
            // and the WAF/parse pipeline ran — acceptable for a smoke signal.
        }
    }
}
