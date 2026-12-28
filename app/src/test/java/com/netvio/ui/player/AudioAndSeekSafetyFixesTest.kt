package com.netvio.ui.player

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException

// Upstream v1.9.10 audio/seek safety tests, adapted to the
// Netvio engine layer. The DisguisedHlsDataSource cases are
// dropped: that data source was removed with the sequential
// engine and is not resurrected.
class AudioAndSeekSafetyFixesTest {

    @Test
    fun selectPreferredAudioTrack_skipsUnsupportedAndFailedTracks() {
        val auto = AudioTrackOption(id = "auto", label = "Auto", isAuto = true)
        val enTrueHd = AudioTrackOption(id = "audio_0_0", label = "English (TrueHD)", language = "en", groupIndex = 0, trackIndex = 0)
        val esStereo = AudioTrackOption(id = "audio_0_1", label = "Spanish (AAC)", language = "es", groupIndex = 0, trackIndex = 1)
        val enAc3 = AudioTrackOption(id = "audio_0_2", label = "English (AC3)", language = "en", groupIndex = 0, trackIndex = 2)

        val picked = selectPreferredAudioTrack(
            detectedAudio = listOf(auto, enTrueHd, esStereo, enAc3),
            preferredLanguage = "en",
            failedTrackIds = emptySet(),
            isSupported = { g, t -> !(g == 0 && t == 0) }
        )
        assertEquals("audio_0_2", picked?.id)

        val skippedFailed = selectPreferredAudioTrack(
            detectedAudio = listOf(auto, enTrueHd, esStereo, enAc3),
            preferredLanguage = "en",
            failedTrackIds = setOf("audio_0_2"),
            isSupported = { g, t -> !(g == 0 && t == 0) }
        )
        assertNull(skippedFailed)
    }

    @Test
    fun optionCSeekDowngradeTrigger_ignoresTransientDropsAndPastEof416() {
        assertTrue(
            isOptionCSeekDowngradeTrigger(
                errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                httpErrorCode = 405,
                isSeekingPhase = true,
                isParserException = false,
                isTransientNetworkCause = false,
                seekTargetMs = 60_000L,
                durationMs = 120_000L
            )
        )
        assertTrue(
            isOptionCSeekDowngradeTrigger(
                errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                httpErrorCode = 501,
                isSeekingPhase = false,
                isParserException = false,
                isTransientNetworkCause = false,
                seekTargetMs = 60_000L,
                durationMs = 120_000L
            )
        )
        assertFalse(
            isOptionCSeekDowngradeTrigger(
                errorCode = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                httpErrorCode = 416,
                isSeekingPhase = true,
                isParserException = false,
                isTransientNetworkCause = false,
                seekTargetMs = 60_000L,
                durationMs = 120_000L
            )
        )
        assertTrue(
            isOptionCSeekDowngradeTrigger(
                errorCode = PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                httpErrorCode = null,
                isSeekingPhase = true,
                isParserException = false,
                isTransientNetworkCause = false,
                seekTargetMs = 60_000L,
                durationMs = 120_000L
            )
        )
        assertFalse(
            isOptionCSeekDowngradeTrigger(
                errorCode = PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                httpErrorCode = null,
                isSeekingPhase = true,
                isParserException = false,
                isTransientNetworkCause = false,
                seekTargetMs = 119_500L,
                durationMs = 120_000L
            )
        )
        assertFalse(
            isOptionCSeekDowngradeTrigger(
                errorCode = PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                httpErrorCode = null,
                isSeekingPhase = true,
                isParserException = true,
                isTransientNetworkCause = true,
                seekTargetMs = 60_000L,
                durationMs = 120_000L
            )
        )
        assertTrue(
            isOptionCSeekDowngradeTrigger(
                errorCode = PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                httpErrorCode = null,
                isSeekingPhase = true,
                isParserException = true,
                isTransientNetworkCause = false,
                seekTargetMs = 60_000L,
                durationMs = 120_000L
            )
        )
        assertFalse(
            isOptionCSeekDowngradeTrigger(
                errorCode = PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                httpErrorCode = null,
                isSeekingPhase = false,
                isParserException = true,
                isTransientNetworkCause = false,
                seekTargetMs = 60_000L,
                durationMs = 120_000L
            )
        )

        assertTrue(
            isTransientNetworkPlaybackError(
                PlaybackException("timeout", SocketTimeoutException("read timed out"), PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
            )
        )
        assertTrue(
            isTransientNetworkPlaybackError(
                PlaybackException("eof", IllegalStateException("wrap", EOFException()), PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED)
            )
        )
        assertTrue(
            isTransientNetworkPlaybackError(
                PlaybackException("reset", SocketException("Connection reset"), PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
            )
        )
        assertTrue(
            isTransientNetworkPlaybackError(
                PlaybackException("conn failed", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
            )
        )
        assertFalse(
            isTransientNetworkPlaybackError(
                PlaybackException("malformed", null, PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED)
            )
        )
    }
}
