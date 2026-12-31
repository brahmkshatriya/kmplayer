package dev.brahmkshatriya.kmplayer.internal

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.StuckPlayerException
import androidx.media3.common.util.UnstableApi
import dev.brahmkshatriya.kmplayer.KMPlayerConfig
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(UnstableApi::class)
class AndroidKMPlayerErrorAndOffloadTest {
    @Test
    fun audioOffloadDefaultsToDisabledInConfig() {
        assertFalse(KMPlayerConfig().audioOffload)
    }

    @Test
    fun offloadPolicyRequiresExplicitOptInAndNoConflictingModes() {
        assertTrue(
            shouldDisableAndroidAudioOffload(
                audioOffloadEnabled = false,
                videoEnabled = false,
                hasAnalyzer = false,
                volumeBoosted = false,
            ),
        )
        assertFalse(
            shouldDisableAndroidAudioOffload(
                audioOffloadEnabled = true,
                videoEnabled = false,
                hasAnalyzer = false,
                volumeBoosted = false,
            ),
        )
        assertTrue(
            shouldDisableAndroidAudioOffload(
                audioOffloadEnabled = true,
                videoEnabled = true,
                hasAnalyzer = false,
                volumeBoosted = false,
            ),
        )
        assertTrue(
            shouldDisableAndroidAudioOffload(
                audioOffloadEnabled = true,
                videoEnabled = false,
                hasAnalyzer = true,
                volumeBoosted = false,
            ),
        )
        assertTrue(
            shouldDisableAndroidAudioOffload(
                audioOffloadEnabled = true,
                videoEnabled = false,
                hasAnalyzer = false,
                volumeBoosted = true,
            ),
        )
    }

    @Test
    fun formatMedia3ErrorMessageIncludesCauseAndErrorCodeName() {
        val stuck = StuckPlayerException(StuckPlayerException.STUCK_PLAYING_NO_PROGRESS, 10_000)

        val formatted = formatMedia3ErrorMessage(
            message = "Unexpected runtime error",
            errorCodeName = PlaybackException.getErrorCodeName(PlaybackException.ERROR_CODE_TIMEOUT),
            cause = stuck,
        )

        assertTrue(formatted.contains("Unexpected runtime error"), "missing base message: $formatted")
        assertTrue(formatted.contains("StuckPlayerException"), "missing cause class: $formatted")
        assertTrue(formatted.contains("Player stuck playing with no progress for 10000 ms"), "missing cause message: $formatted")
        assertTrue(formatted.contains("ERROR_CODE_TIMEOUT"), "missing error code name: $formatted")
    }

    @Test
    fun formatMedia3ErrorMessageHandlesNullCauseAndChainedCauses() {
        assertEquals(
            "Decoder failed (ERROR_CODE_DECODER_INIT_FAILED)",
            formatMedia3ErrorMessage(
                message = "Decoder failed",
                errorCodeName = PlaybackException.getErrorCodeName(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED),
                cause = null,
            ),
        )

        val formatted = formatMedia3ErrorMessage(
            message = "Source error",
            errorCodeName = PlaybackException.getErrorCodeName(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS),
            cause = IOException("HTTP 403", IllegalStateException("Token expired")),
        )
        assertTrue(formatted.contains("IOException: HTTP 403"), "missing direct cause: $formatted")
        assertTrue(formatted.contains("IllegalStateException: Token expired"), "missing nested cause: $formatted")
        assertTrue(formatted.contains("ERROR_CODE_IO_BAD_HTTP_STATUS"), "missing error code name: $formatted")
    }
}
