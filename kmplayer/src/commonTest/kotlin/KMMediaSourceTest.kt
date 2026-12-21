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

    @Test
    fun buildsAndValidatesRawAndMergedSources() {
        val dummyStream = object : KMByteStream {
            override val contentLength: Long = 16L
            override val seekable: Boolean = true
            override suspend fun open(offset: Long, length: Long?): KMByteReader = error("unused")
        }

        val raw = KMMediaSource.raw(dummyStream, mimeType = "audio/wav")
        assertTrue(raw.isRaw)
        assertFalse(raw.isMerged)
        assertFalse(raw.isHls)
        assertEquals("audio/wav", raw.mimeType)

        val audio = KMMediaSource("https://example.com/audio.m4a", mimeType = "audio/mp4")
        val video = KMMediaSource("https://example.com/video.mp4", mimeType = "video/mp4")
        val merged = KMMediaSource.merged(audio = audio, video = video)
        assertTrue(merged.isMerged)
        assertFalse(merged.isRaw)
        assertFalse(merged.isHls)
        assertEquals("video/mp4", merged.mimeType)
        assertEquals(audio, merged.mergedAudio)
        assertEquals(video, merged.mergedVideo)

        val mergedRaw = KMMediaSource.merged(audio = raw, video = video)
        assertTrue(mergedRaw.isMerged)
        assertFalse(mergedRaw.isRaw)

        assertFailsWith<IllegalArgumentException> {
            KMMediaSource("https://example.com/x", mergedAudio = audio, mergedVideo = null)
        }
        assertFailsWith<IllegalArgumentException> {
            KMMediaSource("https://example.com/x", mergedAudio = null, mergedVideo = video)
        }
        assertFailsWith<IllegalArgumentException> {
            KMMediaSource("https://example.com/x", rawStream = dummyStream, mergedAudio = audio, mergedVideo = video)
        }
        assertFailsWith<IllegalArgumentException> {
            KMMediaSource.merged(audio = merged, video = video)
        }
        assertFailsWith<IllegalArgumentException> {
            KMMediaSource.raw(dummyStream, uri = "   ")
        }
    }
}
