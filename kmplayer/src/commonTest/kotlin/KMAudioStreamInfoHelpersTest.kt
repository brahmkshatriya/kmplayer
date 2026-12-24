package dev.brahmkshatriya.kmplayer.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KMAudioStreamInfoHelpersTest {
    @Test
    fun normalizesAudioCodecsAndIgnoresManifests() {
        assertEquals("Opus", normalizeAudioCodecName("audio/ogg; codecs=opus", null))
        assertEquals("ALAC", normalizeAudioCodecName("audio/mp4; codecs=alac", null))
        assertEquals("AAC", normalizeAudioCodecName("audio/mp4a-latm", "mp4a.40.2"))
        assertEquals("FLAC", normalizeAudioCodecName("audio/flac", null))
        assertEquals("MP3", normalizeAudioCodecName("audio/mpeg", null))
        assertEquals("WAV", normalizeAudioCodecName("audio/raw", null))
        assertNull(normalizeAudioCodecName("audio/mp4", null))
        assertNull(normalizeAudioCodecName("audio/m4a", null, "file:///music/song.m4a"))
        assertNull(normalizeAudioCodecName("application/x-mpegURL", null, "https://example.com/playlist.m3u8"))
        assertTrue(isManifestMimeType("application/x-mpegURL"))
        assertTrue(isManifestMimeType("application/vnd.apple.mpegurl"))
        assertFalse(isManifestMimeType("audio/mpeg"))
    }

    @Test
    fun distinguishesLosslessAndLossyCodecs() {
        assertTrue(isLosslessAudioCodec("FLAC", null))
        assertTrue(isLosslessAudioCodec("ALAC", null))
        assertTrue(isLosslessAudioCodec("WAV", null))
        assertFalse(isLosslessAudioCodec("MP3", null))
        assertFalse(isLosslessAudioCodec("Opus", null))
        assertFalse(isLosslessAudioCodec("AAC", null))
    }

    @Test
    fun estimatesBitrateFromBytesAndDuration() {
        // 3_200_000 bytes over 80 seconds = 320_000 bps
        assertEquals(320_000, estimateBitrateFromSizeBps(3_200_000L, 80_000L))
        assertNull(estimateBitrateFromSizeBps(0L, 80_000L))
        assertNull(estimateBitrateFromSizeBps(3_200_000L, 500L))
    }
}
