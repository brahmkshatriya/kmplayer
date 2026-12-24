package dev.brahmkshatriya.kmplayer.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OggOpusToMp4RemuxerTest {

    @Test
    fun parsesOpusTocPacketDurationsAndRejectsNonOpusOgg() {
        // CELT-only 20ms single-frame packet: config=19 (19 << 3 = 0x98), code=0
        assertEquals(960, OggOpusToMp4Remuxer.opusPacketDuration48k(byteArrayOf(0x98.toByte(), 0x00)))
        // CELT-only 20ms two-frame packet: code=1
        assertEquals(1920, OggOpusToMp4Remuxer.opusPacketDuration48k(byteArrayOf(0x99.toByte(), 0x00)))
        // SILK 60ms single-frame: config=3 (3 << 3 = 0x18), code=0
        assertEquals(2880, OggOpusToMp4Remuxer.opusPacketDuration48k(byteArrayOf(0x18.toByte())))
        // Arbitrary count (code=3) with 3 x 10ms frames (config=18 => 0x90 | 3 = 0x93)
        assertEquals(1440, OggOpusToMp4Remuxer.opusPacketDuration48k(byteArrayOf(0x93.toByte(), 0x03)))

        assertNull(OggOpusToMp4Remuxer.remuxOrNull("fLaCnotogg".encodeToByteArray()))
        assertFalse(OggOpusToMp4Remuxer.looksLikeOggOpus("OggS".encodeToByteArray()))
        assertTrue(OggOpusToMp4Remuxer.shouldAttemptRemux("file:///music/track.opus", null))
        assertTrue(OggOpusToMp4Remuxer.shouldAttemptRemux("file:///music/track.bin", "audio/ogg; codecs=opus"))
        assertFalse(OggOpusToMp4Remuxer.shouldAttemptRemux("file:///music/track.mp3", "audio/mpeg"))
    }

    @Test
    fun remuxesSyntheticOggOpusIntoValidMp4Boxes() {
        val opusHead = ByteArray(19).apply {
            "OpusHead".encodeToByteArray().copyInto(this, 0)
            this[8] = 1 // version
            this[9] = 2 // stereo
            this[10] = 0x38; this[11] = 0x01 // preSkip = 312
            this[12] = 0x80.toByte(); this[13] = 0xBB.toByte() // 48000 Hz
        }
        val opusTags = "OpusTags\u0004\u0000\u0000\u0000test\u0000\u0000\u0000\u0000".encodeToByteArray()
        val packet = byteArrayOf(0x98.toByte(), 0x01, 0x02, 0x03) // 20ms CELT packet

        val ogg = oggPage(0L, opusHead) + oggPage(0L, opusTags) + oggPage(960L, packet)
        assertTrue(OggOpusToMp4Remuxer.looksLikeOggOpus(ogg))
        val mp4 = assertNotNull(OggOpusToMp4Remuxer.remuxOrNull(ogg))
        val ascii = mp4.decodeToString()
        assertTrue("ftyp" in ascii)
        assertTrue("moov" in ascii)
        assertTrue("Opus" in ascii)
        assertTrue("dOps" in ascii)
        assertTrue("elst" in ascii)
        assertTrue("mdat" in ascii)
    }

    private fun oggPage(granule: Long, payload: ByteArray): ByteArray {
        val header = ByteArray(28)
        "OggS".encodeToByteArray().copyInto(header, 0)
        for (i in 0 until 8) {
            header[6 + i] = ((granule ushr (i * 8)) and 0xFFL).toByte()
        }
        header[26] = 1
        header[27] = payload.size.toByte()
        return header + payload
    }
}
