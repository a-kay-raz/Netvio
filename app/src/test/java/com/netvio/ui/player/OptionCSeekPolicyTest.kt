package com.netvio.ui.player

import com.netvio.core.model.StreamContainer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// Upstream v1.9.10 Option C seek-policy tests, adapted to
// Netvio. The ResponseHeaderOverridingDataSource pin-eviction
// and SequentialStreamDataSource cases are dropped: both were
// removed with the sequential engine and are not resurrected.
// shouldUseSequentialEngine is kept as the pure non-seekable
// policy predicate (cloud marking / compatibility downgrade),
// not as an engine.
class OptionCSeekPolicyTest {

    @Test
    fun parseStrictContentRange_rejectsMalformedAndMismatchedRanges() {
        assertNull(SmartStreamSelection.parseStrictContentRange(null))
        assertNull(SmartStreamSelection.parseStrictContentRange("bytes */*"))
        assertNull(SmartStreamSelection.parseStrictContentRange("bytes 0-1/*"))
        assertNull(SmartStreamSelection.parseStrictContentRange("bytes 5-2/100"))
        assertNull(SmartStreamSelection.parseStrictContentRange("bytes 0-0/1"))
        assertNull(SmartStreamSelection.parseStrictContentRange("bytes 0-100/100"))
        assertNull(SmartStreamSelection.parseStrictContentRange("bytes 10-20/1000", expectedStart = 0L))

        val valid = SmartStreamSelection.parseStrictContentRange("bytes 0-0/100000", expectedStart = 0L)
        assertNotNull(valid)
        assertEquals(0L, valid!!.start)
        assertEquals(0L, valid.end)
        assertEquals(100_000L, valid.total)
    }

    @Test
    fun evaluateHttpSeekability_handlesTailFailuresAndDoesNotPoison429() {
        // Malformed 206 -> NON_SEEKABLE_CLOUD
        assertEquals(
            SeekabilityStatus.NON_SEEKABLE_CLOUD,
            SmartStreamSelection.evaluateHttpSeekability(
                statusCode = 206,
                acceptRangesHeader = "bytes",
                contentRangeHeader = "bytes 0-1/*",
                contentTypeHeader = "video/x-matroska",
                finalUrl = "https://hubcdn.example.com/movie.mkv",
                wasRangeGet = true,
                expectedRangeStart = 0L
            )
        )
        // Tail 200 -> NON_SEEKABLE_CLOUD; tail 416 -> UNKNOWN (stale-length CDN must not be poisoned)
        assertEquals(
            SeekabilityStatus.NON_SEEKABLE_CLOUD,
            SmartStreamSelection.evaluateHttpSeekability(
                statusCode = 200,
                acceptRangesHeader = null,
                contentRangeHeader = null,
                contentTypeHeader = "video/x-matroska",
                finalUrl = "https://my-proxy.workers.dev/movie.mkv",
                wasRangeGet = true,
                expectedRangeStart = 98_976L
            )
        )
        assertEquals(
            SeekabilityStatus.UNKNOWN,
            SmartStreamSelection.evaluateHttpSeekability(
                statusCode = 416,
                acceptRangesHeader = "bytes",
                contentRangeHeader = "bytes */100000",
                contentTypeHeader = "video/x-matroska",
                finalUrl = "https://my-proxy.workers.dev/movie.mkv",
                wasRangeGet = true,
                expectedRangeStart = 98_976L
            )
        )
        // 429 or 500 -> UNKNOWN (never poisons host)
        assertEquals(
            SeekabilityStatus.UNKNOWN,
            SmartStreamSelection.evaluateHttpSeekability(
                statusCode = 429,
                acceptRangesHeader = null,
                contentRangeHeader = null,
                contentTypeHeader = "video/x-matroska",
                finalUrl = "https://video-downloads.googleusercontent.com/movie.mkv",
                wasRangeGet = true,
                expectedRangeStart = 98_976L
            )
        )
        assertEquals(
            SeekabilityStatus.UNKNOWN,
            SmartStreamSelection.evaluateHttpSeekability(
                statusCode = 500,
                acceptRangesHeader = null,
                contentRangeHeader = null,
                contentTypeHeader = "video/x-matroska",
                finalUrl = "https://video-downloads.googleusercontent.com/movie.mkv",
                wasRangeGet = true,
                expectedRangeStart = 0L
            )
        )
        // Valid tail 206 -> SEEKABLE
        assertEquals(
            SeekabilityStatus.SEEKABLE,
            SmartStreamSelection.evaluateHttpSeekability(
                statusCode = 206,
                acceptRangesHeader = "bytes",
                contentRangeHeader = "bytes 98976-99999/100000",
                contentTypeHeader = "video/x-matroska",
                finalUrl = "https://my-proxy.workers.dev/movie.mkv",
                wasRangeGet = true,
                expectedRangeStart = 98_976L
            )
        )
    }

    @Test
    fun shouldUseSequentialEngine_singleSourceOfTruth() {
        val url = "https://pixel.hubcloud.club/file.mkv"
        assertFalse(SmartStreamSelection.shouldUseSequentialEngine(url, StreamContainer.MKV, emptyMap(), SeekabilityStatus.SEEKABLE))
        assertFalse(SmartStreamSelection.shouldUseSequentialEngine(url, StreamContainer.MKV, emptyMap(), SeekabilityStatus.UNKNOWN))
        assertTrue(SmartStreamSelection.shouldUseSequentialEngine(url, StreamContainer.MKV, emptyMap(), SeekabilityStatus.NON_SEEKABLE_CLOUD))
        assertTrue(SmartStreamSelection.shouldUseSequentialEngine(url, StreamContainer.MKV, mapOf("Accept-Ranges" to "none"), SeekabilityStatus.SEEKABLE))
        assertFalse(SmartStreamSelection.shouldUseSequentialEngine(url, StreamContainer.HLS, mapOf("Accept-Ranges" to "none"), SeekabilityStatus.NON_SEEKABLE_CLOUD))
    }

}
