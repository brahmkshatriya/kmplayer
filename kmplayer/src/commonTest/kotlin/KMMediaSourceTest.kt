package dev.brahmkshatriya.kmplayer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KMMediaSourceTest {
    @Test
    fun detectsHlsByExtension() {
        assertTrue(KMMediaSource("https://example.com/live/master.m3u8?token=1").isHls)
        assertFalse(KMMediaSource("https://example.com/video.mp4").isHls)
    }

    @Test
    fun detectsHlsByMimeType() {
        assertTrue(KMMediaSource("https://example.com/live", "application/vnd.apple.mpegurl").isHls)
    }

    @Test
    fun storesAndValidatesCustomHeaders() {
        val defaults = KMMediaSource("https://example.com/audio.mp3")
        assertTrue(defaults.headers.isEmpty())

        val headers = mapOf("Authorization" to "Bearer secret", "X-Test" to "1")
        val withHeaders = KMMediaSource("https://example.com/audio.mp3", headers = headers)
        assertEquals(headers, withHeaders.headers)

        for (badName in listOf("", "   ", "Bad:Name", "Bad Name", "Bad\rName", "Bad\nName", "Bad\u0000Name")) {
            assertFailsWith<IllegalArgumentException> {
                KMMediaSource("https://example.com/audio.mp3", headers = mapOf(badName to "val"))
            }
        }
        for (badValue in listOf("abc\r", "abc\n", "abc\u0000")) {
            assertFailsWith<IllegalArgumentException> {
                KMMediaSource("https://example.com/audio.mp3", headers = mapOf("X-Test" to badValue))
            }
        }
    }
}
