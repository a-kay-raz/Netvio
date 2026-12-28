package com.netvio.ui.player

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import android.view.View
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import com.netvio.core.network.DohDns
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.DecoderManager
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.DecoderMode
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

// Player types for the direct Exo controller.
//
// Seeking scope: the UI owns seek increments, the seekbar
// and scrub behaviour, and simply calls seekTo(targetMs).
// There is no central seek handler and no exact/keyframe
// flag on this interface. The engine applies its own
// seek-during-playback fix rules internally (exact vs
// keyframe, far-seek coalescing).

enum class TrackKind { AUDIO, SUBTITLE, VIDEO }

enum class PlayerPlaybackState { IDLE, LOADING, READY, ENDED, ERROR }

// Mirrors the core StreamSource subtitle shape
// (url/language/name/mimeType/headers) without depending
// on the core model from the player.
data class ExternalSubtitle(
    val url: String,
    val language: String,
    val label: String,
    val mimeType: String? = null,
    val headers: Map<String, String> = emptyMap(),
)

// Mirrors core com.netvio.core.model.DrmConfig field for
// field (scheme/licenseUrl/headers/clearKeys). This is a
// separate engine-layer type; map the core type into it
// when building an PlayerLoadRequest.
data class DrmConfig(
    val scheme: String = "clearkey",
    val licenseUrl: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val clearKeys: Map<String, String> = emptyMap(),
)

data class PlayerLoadRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val startMs: Long = 0L,
    val externalSubtitles: List<ExternalSubtitle> = emptyList(),
    val isLive: Boolean = false,
    val drm: DrmConfig? = null,
    // Optional explicit User-Agent; when null, a User-Agent
    // entry in headers wins, else PlayerDefaults.DEFAULT_UA.
    val userAgent: String? = null,
    val playWhenReady: Boolean = true,
)

// id is player-scoped and only meaningful for
// selectTrack() on the player that emitted it:
// "audio:<group>:<index>" etc. selectTrack("video:auto")
// means auto quality.
data class PlayerTrack(
    val id: String,
    val label: String,
    val language: String? = null,
    val kind: TrackKind,
    val selected: Boolean = false,
    val bitrate: Int? = null,
    val width: Int? = null,
    val height: Int? = null,
)

// One currently-displayed caption cue, for a caption
// studio / overlay feed. startMs/endMs are media times;
// -1 when the player does not know them.
data class PlayerCue(
    val text: String,
    val startMs: Long,
    val endMs: Long,
)

data class PlayerVideoSize(
    val width: Int,
    val height: Int,
    val rotationDegrees: Int = 0,
) {
    val aspectRatio: Float
        get() = if (width > 0 && height > 0) {
            if (rotationDegrees % 180 != 0) {
                height.toFloat() / width.toFloat()
            } else {
                width.toFloat() / height.toFloat()
            }
        } else {
            0f
        }
}

sealed interface PlayerEvent {
    data object Ready : PlayerEvent
    data object FirstFrame : PlayerEvent
    data object Ended : PlayerEvent
    data class Error(val message: String, val httpCode: Int = 0) : PlayerEvent
}

// Decoder mode strings, same values the settings layer
// persists. sw = FFmpeg extension renderers (applied when
// the player is created; see ExoPlayerController), others = hardware
// first with FFmpeg fallback.
object DecoderModes {
    const val AUTO = "auto"
    const val HW = "hw"
    const val SW = "sw"

    fun normalize(mode: String?): String = when (mode?.trim()?.lowercase()) {
        HW -> HW
        "hwplus", "hw+", "hw_plus" -> HW
        SW -> SW
        else -> AUTO
    }
}

// Aspect mode strings. The surface box / view transform
// is the UI's job; the player only keeps the baseline fit.
object AspectModes {
    const val ORIGINAL = "original"
    const val FILL = "fill"
    const val STRETCH = "stretch"
    const val RATIO_16_9 = "16:9"
    const val RATIO_4_3 = "4:3"

    fun normalize(mode: String?): String = when (mode?.trim()?.lowercase()) {
        FILL, "1" -> FILL
        STRETCH, "2" -> STRETCH
        RATIO_16_9, "3" -> RATIO_16_9
        RATIO_4_3, "4" -> RATIO_4_3
        else -> ORIGINAL
    }
}

object PlayerDefaults {
    const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
}

// The player: ExoPlayer (Media3) + NextLib
// FFmpeg decoders. The vendored NextLib AAR is the
// renamed build (libxvcodec.so, libxedia3ext.so, ...)
// with ELF DT_NEEDED/SONAME and the loadLibrary constant
// patched to match.
//
// Seeking: the UI calls seekTo(targetMs) only. The
// seek-during-playback fix rules live inside this engine:
// in-buffer/small seeks are EXACT, far out-of-buffer
// seeks land on the closest keyframe and are coalesced
// (300ms, last target only) so rapid far seeks do not
// fire a range request each. No UI seek rule is imposed.
@OptIn(UnstableApi::class)
class ExoPlayerController(private val ctx: Context) {


    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs
    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs
    private val _bufferedMs = MutableStateFlow(0L)
    val bufferedMs: StateFlow<Long> = _bufferedMs
    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying
    private val _isBuffering = MutableStateFlow(false)
    val isBuffering: StateFlow<Boolean> = _isBuffering
    private val _playbackState = MutableStateFlow(PlayerPlaybackState.IDLE)
    val playbackState: StateFlow<PlayerPlaybackState> = _playbackState
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error
    private val _tracks = MutableStateFlow<List<PlayerTrack>>(emptyList())
    val tracks: StateFlow<List<PlayerTrack>> = _tracks
    private val _cues = MutableStateFlow<List<PlayerCue>>(emptyList())
    val cues: StateFlow<List<PlayerCue>> = _cues
    private val _videoSize = MutableStateFlow<PlayerVideoSize?>(null)
    val videoSize: StateFlow<PlayerVideoSize?> = _videoSize
    private val _activeDecoderName = MutableStateFlow<String?>(null)
    val activeDecoderName: StateFlow<String?> = _activeDecoderName
    private val _events = MutableSharedFlow<PlayerEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<PlayerEvent> = _events

    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var player: ExoPlayer? = null
    private var surfaceView: SurfaceView? = null
    private var pendingSeekMs = -1L
    // Seek hold: while a seek is in
    // flight, poll() must not publish the stale pre-seek
    // position over the target -- that was the seekbar
    // jump-back on scrub/double-tap, worst on far seeks
    // coalesced 300ms before dispatch.
    private var seekHoldTargetMs = -1L
    private var seekHoldFromMs = 0L
    private var seekHoldAtMs = 0L
    private var prepared = false
    private var released = false
    private var decoderMode = DecoderModes.AUTO
    private var aspectMode = AspectModes.ORIGINAL
    private var speed = 1.0f
    private var volume01 = 1f
    private var muted = false
    private var readyEmitted = false
    private var firstFrameEmitted = false
    private var qualityAuto = true
    private var cachedHeightCap = 0

    // Settings wiring: buffer size + passthrough are read
    // at player creation (LoadControl / AudioSink are
    // construction-time); dialogue boost + Night DRC run
    // through AudioDspManager on the player's audio
    // session and toggle live. Defaults reproduce the
    // proven behaviour exactly (50 MB, passthrough off,
    // DSP off).
    // One base client for the engine's life; each load
    // derives timeouts off it so the connection pool and
    // dispatcher stay shared across source switches and
    // seek range requests reuse connections.
    private val baseHttpClient by lazy {
        DohDns.createOkHttpClient()
    }

    @Volatile private var bufferSizeMb = 50
    @Volatile private var audioPassthrough = false
    @Volatile private var dspBoostLevel = DialogueBoostLevel.OFF
    @Volatile private var dspNightMode = false
    private val audioDspManager by lazy { AudioDspManager(ctx) }

    // Manual picks stick across loads; with no audio pick,
    // Hindi auto-selects; subtitles stay OFF with no pick.
    @Volatile private var audioChoiceLabel: String? = null
    @Volatile private var subChoiceLabel: String? = null

    // Embedded-subtitle delay (positive = later). Exo has
    // no text-renderer offset, so the cue feed is held
    // back by this much before publishing; a negative
    // delay (earlier) cannot prefetch future cues from
    // the renderer and publishes immediately.
    @Volatile private var subtitleDelayMs = 0L
    private var pendingCueRunnable: Runnable? = null

    // PlayerTrack id -> (group, track index) for the
    // current Tracks snapshot.
    private var trackRefs: Map<String, Pair<Tracks.Group, Int>> = emptyMap()

    // True when the current source got the estimate seek
    // map below (unseekable Matroska).
    var estimateSeekActive = false
        private set

    // Whether the extractor produced a seek map for this
    // source (estimate map counts).
    val isSeekable: Boolean
        get() = player?.isCurrentWindowSeekable == true

    // Disk buffer ahead: Exo's LoadControl bank is RAM
    // samples, so raising it to 2-3 minutes would grow
    // RAM. Instead the RAM bank stays as-is and a
    // prefetcher downloads the next ~180s of a progressive
    // source into a disk SimpleCache; the player reads
    // through CacheDataSource and hits disk instead of the
    // network when it gets there (and on seeks into the
    // banked window). The cache dir is deleted on release
    // (player exit) and cleared stale on first use after
    // a kill.
    // HLS/DASH loads keep the plain factory: caching a
    // playlist through CacheDataSource can serve a stale
    // segment list, so adaptive sources keep the RAM bank
    // only.
    private var diskCache: SimpleCache? = null
    private var diskCacheDir: File? = null
    // True while this instance holds the live-cache count
    // in AppCacheManager, so manual cache clear skips
    // exo-stream-cache instead of deleting under it.
    private var diskCacheRegistered = false
    @Volatile private var prefetchGen = 0
    @Volatile private var prefetchWriter: CacheWriter? = null
    private var prefetchThread: Thread? = null
    @Volatile private var prefetchEndByte = 0L

    // Playback snapshot for the prefetch thread: ExoPlayer
    // may only be touched on its application thread, so
    // the poll below (main thread) refreshes these and the
    // prefetch loop reads only volatiles.
    @Volatile private var snapPosMs = 0L
    @Volatile private var snapBufferedMs = 0L
    @Volatile private var snapDurationMs = -1L
    @Volatile private var snapPlayWhenReady = false

    // Seek-stable extractors: FFmpeg seeks almost
    // anything because it estimates byte offsets when an
    // index is missing. Exo's defaults leave several
    // formats unseekable, so turn on every index/estimate
    // path Media3 offers:
    // - constant-bitrate seeking always (MP3/ADTS/AMR/FLAC
    //   approximate seek even when content length, hence
    //   duration, is unknown)
    // - MP3 index seeking (Xing TOC = precise seek map)
    // - fragmented MP4: merge every sidx + read mfra, so
    //   the seek map covers the whole file, not just the
    //   first fragment index
    // - TS: non-IDR I-slices count as keyframes and access
    //   units are detected from slice headers, so seek
    //   landing works on TS captures without AUD/IDR marks
    // Matroska needs no flag: seek-for-cues is on by
    // default, and MP4 edit lists stay honoured.
    // A container with no index at all (MKV without cues)
    // is unseekable in stock Exo -- EstimateSeekExtractor
    // below gives it the estimate treatment.
    private val baseExtractorsFactory = DefaultExtractorsFactory()
        .setConstantBitrateSeekingAlwaysEnabled(true)
        .setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
        .setFragmentedMp4ExtractorFlags(
            FragmentedMp4Extractor.FLAG_MERGE_FRAGMENTED_SIDX or
                FragmentedMp4Extractor.FLAG_READ_MFRA_FOR_SEEK_MAP,
        )
        .setTsExtractorFlags(
            DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS,
        )

    // Estimate seek: FFmpeg seeks an index-less MKV by
    // estimating the byte offset from duration + file
    // size, then resyncing to the next cluster. Stock
    // Media3 instead reports SeekMap.Unseekable and every
    // seek restarts at 0. EstimateSeekExtractor reproduces
    // the FFmpeg path: an unseekable Matroska source with
    // known duration and content length gets an estimate
    // SeekMap (byte = length * time / duration), and on
    // seek the input is scanned forward to the next
    // cluster header before the delegate extractor reads,
    // because MatroskaExtractor.seek() only parses cleanly
    // from a cluster boundary. Landing time is approximate
    // on VBR (sample timestamps then report the true
    // position). If no cluster sync exists within the scan
    // limit, playback restarts from 0 instead of feeding
    // garbage to the extractor and killing the source.
    // Other containers keep their stock seek maps.
    private val extractorsFactory = ExtractorsFactory {
        val base = baseExtractorsFactory.createExtractors()
        Array<Extractor>(base.size) { EstimateSeekExtractor(base[it]) }
    }

    // Real file length from a range probe (see load).
    // The extractor input length cannot be trusted for
    // this: through CacheDataSource it is the cached
    // span length (the ~180s disk bank), not the file
    // length, so an estimate built on it lands the seek
    // near the start and the decoder discards tens of
    // thousands of frames up to the target.
    @Volatile private var probedContentLength = -1L
    @Volatile private var probedForUrl: String? = null
    // Largest total length any extractor input reported
    // for this load; the estimate map reads it at seek
    // time (see EstimateSeekMap).
    @Volatile private var extractorContentLength = -1L

    private inner class EstimateSeekMap(
        private val durationUs: Long,
        private val fallbackLength: Long,
    ) : SeekMap {
        override fun isSeekable(): Boolean = true
        override fun isEstimated(): Boolean = true
        override fun getDurationUs(): Long = durationUs
        override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
            // Read the probed length at seek time, not
            // map-creation time: the probe races the
            // extractor and may land after the map.
            val contentLength = maxOf(fallbackLength, probedContentLength, extractorContentLength)
            val clamped = timeUs.coerceIn(0L, durationUs)
            val byte = (contentLength.toDouble() * clamped.toDouble() /
                durationUs.toDouble()).toLong()
                .coerceIn(0L, maxOf(0L, contentLength - 1L))
            com.netvio.core.logs.NetvioLog.playerEvent(
                "Estimate seek timeMs=${clamped / 1000} byte=$byte " +
                    "length=$contentLength"
            )
            return SeekMap.SeekPoints(SeekPoint(clamped, byte))
        }
    }

    private inner class EstimateSeekExtractor(
        private val delegate: Extractor,
    ) : Extractor {
        private var contentLength = -1L
        private var estimateActive = false
        private var resyncPending = false

        override fun sniff(input: ExtractorInput): Boolean =
            delegate.sniff(input)

        override fun init(output: ExtractorOutput) {
            delegate.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput =
                    output.track(id, type)

                override fun endTracks() = output.endTracks()

                override fun seekMap(seekMap: SeekMap) {
                    val durationUs = seekMap.durationUs
                    // Install the estimate map even when
                    // the file length is not known yet:
                    // seekMap() fires during prepare,
                    // before the range probe lands and
                    // sometimes before any input reports a
                    // length. Gating on a known length
                    // lost that race and left the source
                    // Unseekable, so every seek restarted
                    // at 0 and the decoder discarded frames
                    // up to the target. The map reads the
                    // length at seek time instead.
                    if (delegate is MatroskaExtractor &&
                        seekMap is SeekMap.Unseekable &&
                        durationUs > 0L
                    ) {
                        estimateActive = true
                        estimateSeekActive = true
                        output.seekMap(
                            EstimateSeekMap(durationUs, contentLength),
                        )
                    } else {
                        output.seekMap(seekMap)
                    }
                }
            })
        }

        override fun read(
            input: ExtractorInput,
            seekPosition: PositionHolder,
        ): Int {
            val remaining = input.length
            if (remaining > 0L) {
                val total = input.position + remaining
                if (total > contentLength) contentLength = total
                if (total > extractorContentLength) {
                    extractorContentLength = total
                }
            }
            if (resyncPending) {
                resyncPending = false
                if (!scanForCluster(input)) {
                    delegate.seek(0L, 0L)
                    seekPosition.position = 0L
                    return Extractor.RESULT_SEEK
                }
            }
            return delegate.read(input, seekPosition)
        }

        override fun seek(position: Long, timeUs: Long) {
            resyncPending = estimateActive && position > 0L
            delegate.seek(position, timeUs)
        }

        fun release() = delegate.release()

        // Scan forward to the next Matroska cluster header
        // (ID 1F43B675 + size varint + a plausible first
        // child element: Timestamp/SimpleBlock/BlockGroup/
        // PrevSize/Position). Peek-only until found, so no
        // bytes are consumed on a miss.
        private fun scanForCluster(input: ExtractorInput): Boolean {
            val buf = ByteArray(64 * 1024)
            var scanned = 0L
            val limit = 16L * 1024L * 1024L
            while (scanned < limit) {
                val remaining = input.length
                val window = if (remaining in 1L until buf.size.toLong()) {
                    remaining.toInt()
                } else {
                    buf.size
                }
                input.resetPeekPosition()
                if (!input.peekFully(buf, 0, window, true)) {
                    input.resetPeekPosition()
                    return false
                }
                val idx = findCluster(buf, window)
                input.resetPeekPosition()
                if (idx >= 0) {
                    if (idx > 0) input.skipFully(idx, true)
                    return true
                }
                if (window < buf.size) return false
                val step = buf.size - 16
                if (!input.skipFully(step, true)) return false
                scanned += step
            }
            return false
        }

        private fun findCluster(buf: ByteArray, length: Int): Int {
            var i = 0
            while (i + 16 <= length) {
                if (buf[i] == 0x1F.toByte() &&
                    buf[i + 1] == 0x43.toByte() &&
                    buf[i + 2] == 0xB6.toByte() &&
                    buf[i + 3] == 0x75.toByte()
                ) {
                    val sizeFirst = buf[i + 4].toInt() and 0xFF
                    if (sizeFirst != 0) {
                        val varintLen =
                            Integer.numberOfLeadingZeros(sizeFirst) - 23
                        val childPos = i + 4 + varintLen
                        if (childPos < length) {
                            val childId = buf[childPos].toInt() and 0xFF
                            if (childId == 0xE7 || childId == 0xA3 ||
                                childId == 0xA0 || childId == 0xAB ||
                                childId == 0xA7
                            ) {
                                return i
                            }
                        }
                    }
                }
                i++
            }
            return -1
        }
    }

    // Load retry (reconnect with the 429 seek backoff
    // 3s/6s/12s): a seek/resume range
    // request that hits 429/408/5xx or a dropped
    // connection retries in place with backoff instead of
    // failing the whole source at once. A definitive 4xx
    // (400/401/403/404/410...) does not retry -- the
    // source is dead, so next-source fallback runs
    // immediately. Parser/out-of-range errors keep the
    // default non-retriable behaviour.
    private val loadErrorPolicy = object : DefaultLoadErrorHandlingPolicy() {
        override fun getRetryDelayMsFor(
            loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo,
        ): Long {
            var httpCode = 0
            var cause: Throwable? = loadErrorInfo.exception
            while (cause != null) {
                if (cause is HttpDataSource.InvalidResponseCodeException) {
                    httpCode = cause.responseCode
                    break
                }
                cause = cause.cause
            }
            val attempt = (loadErrorInfo.errorCount - 1).coerceAtLeast(0)
            return when {
                httpCode == 429 ->
                    minOf(12_000L, 3_000L shl attempt.coerceAtMost(2))
                httpCode == 408 || httpCode >= 500 ->
                    minOf(5_000L, 1_000L * (attempt + 1))
                httpCode in 400..499 -> C.TIME_UNSET
                else -> super.getRetryDelayMsFor(loadErrorInfo)
            }
        }
    }

    fun attachSurface(view: View) {
        val sv = view as? SurfaceView ?: return
        surfaceView = sv
        player?.setVideoSurfaceView(sv)
    }

    fun detachSurface() {
        surfaceView?.let { player?.clearVideoSurfaceView(it) }
        surfaceView = null
    }

    private fun ensurePlayer(swDecoder: Boolean): ExoPlayer {
        player?.let { return it }
        // Audio passthrough: with the setting ON the sink
        // advertises the device's real output capabilities
        // (HDMI/AVR Dolby/DTS bitstream); OFF keeps the
        // default PCM-only capabilities so everything is
        // decoded on the phone. Same mechanism the old
        // Netvio player used.
        val passthrough = audioPassthrough
        val renderers = object : NextRenderersFactory(ctx) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setAudioCapabilities(
                    if (passthrough) {
                        AudioCapabilities.getCapabilities(context)
                    } else {
                        AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES
                    },
                )
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(
                    enableAudioTrackPlaybackParams,
                )
                .build()
        }.apply {
            // Hardware MediaCodec first, NextLib FFmpeg as
            // the fallback for codecs the phone cannot do
            // (AC3/DTS/TrueHD/AV1...). SW pick forces the
            // FFmpeg decoders in SW mode. This is
            // read at player creation only: a decoder-mode
            // change after the player exists applies on the
            // next engine instance (session-scoped).
            setExtensionRendererMode(
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON,
            )
            setEnableDecoderFallback(true)
            if (swDecoder) {
                setDecoderManager(
                    DecoderManager(DecoderMode.FFMPEG, DecoderMode.FFMPEG),
                )
            }
        }
        // Seek-friendly buffer: a healthy forward bank so
        // in-buffer seeks land instantly, plus a retained
        // back buffer so small backward seeks do not
        // re-download. Time thresholds win over byte size
        // so a high-bitrate source still banks seconds,
        // not just megabytes.
        // The buffer-size setting scales this bank around
        // the proven default: 50 MB (the setting default)
        // is exactly 15s/50s/48MiB; 25 MB halves it,
        // 100 MB doubles it.
        val bufferScale = bufferSizeMb.coerceIn(16, 100) / 50f
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                (15_000 * bufferScale).toInt().coerceIn(7_500, 30_000),
                (50_000 * bufferScale).toInt().coerceIn(25_000, 100_000),
                1_500,
                3_000,
            )
            .setBackBuffer(10_000, true)
            .setTargetBufferBytes(
                (48 * 1024 * 1024 * bufferScale).toInt()
                    .coerceIn(12 * 1024 * 1024, 96 * 1024 * 1024),
            )
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val exo = ExoPlayer.Builder(ctx, renderers)
            .setLoadControl(loadControl)
            .build()
        exo.setWakeMode(C.WAKE_MODE_NETWORK)
        // Audio focus stays with the UI layer (one policy
        // for both engines); Exo must not fight it.
        exo.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            false,
        )
        exo.setHandleAudioBecomingNoisy(false)
        surfaceView?.let { exo.setVideoSurfaceView(it) }
        exo.addListener(playerListener)
        exo.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                _activeDecoderName.value = decoderName
                com.netvio.core.logs.NetvioLog.playerEvent(
                    "Exo decoder $decoderName"
                )
            }
        })
        player = exo
        // DSP attaches to the audio session (default
        // volume lift when boost and Night are off).
        applyAudioDsp()
        return exo
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_BUFFERING -> {
                    // Paused (incl. paused seek) is not
                    // buffering: no spinner while the user
                    // holds playback paused.
                    _isBuffering.value = player?.playWhenReady == true
                    if (_playbackState.value != PlayerPlaybackState.ENDED) {
                        _playbackState.value = PlayerPlaybackState.LOADING
                    }
                }
                Player.STATE_READY -> {
                    _isBuffering.value = false
                    _playbackState.value = PlayerPlaybackState.READY
                    poll()
                    if (!readyEmitted) {
                        readyEmitted = true
                        com.netvio.core.logs.NetvioLog.playerEvent(
                            "Exo ready seekable=$isSeekable " +
                                "estimate=$estimateSeekActive"
                        )
                        _events.tryEmit(PlayerEvent.Ready)
                    }
                }
                Player.STATE_ENDED -> {
                    poll()
                    _isBuffering.value = false
                    _isPlaying.value = false
                    _playbackState.value = PlayerPlaybackState.ENDED
                    _events.tryEmit(PlayerEvent.Ended)
                }
                Player.STATE_IDLE -> {
                    _isBuffering.value = false
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            var httpCode = 0
            var cause: Throwable? = error
            while (cause != null) {
                if (cause is HttpDataSource.InvalidResponseCodeException) {
                    httpCode = cause.responseCode
                    break
                }
                cause = cause.cause
            }
            val message = error.message ?: error.errorCodeName
            _error.value = message
            _isBuffering.value = false
            _isPlaying.value = false
            _playbackState.value = PlayerPlaybackState.ERROR
            com.netvio.core.logs.NetvioLog.playerError("Exo error http=$httpCode $message")
            _events.tryEmit(PlayerEvent.Error(message, httpCode))
        }

        override fun onRenderedFirstFrame() {
            if (!firstFrameEmitted) {
                com.netvio.core.logs.NetvioLog.playerEvent("Exo first frame")
                firstFrameEmitted = true
                _events.tryEmit(PlayerEvent.FirstFrame)
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                _videoSize.value = PlayerVideoSize(
                    videoSize.width,
                    videoSize.height,
                    videoSize.unappliedRotationDegrees,
                )
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            refreshTracks(tracks)
        }

        override fun onCues(cueGroup: CueGroup) {
            val startMs = cueGroup.presentationTimeUs / 1000L
            val cues = cueGroup.cues.mapNotNull { cue ->
                val text = cue.text?.toString()?.trim().orEmpty()
                if (text.isEmpty()) {
                    null
                } else {
                    PlayerCue(text = text, startMs = startMs, endMs = -1L)
                }
            }
            publishCues(cues)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _isPlaying.value = isPlaying
            // Re-apply DSP on play start, like the old
            // player: the audio session can be recreated
            // across loads/track changes.
            if (isPlaying) applyAudioDsp()
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            // Same guarded path as every other DSP apply:
            // passthrough gets no DSP and the volume lift
            // is recomputed, never a stale stored value.
            if (audioSessionId != C.AUDIO_SESSION_ID_UNSET &&
                audioSessionId > 0
            ) {
                applyAudioDsp(audioSessionId)
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                poll()
            }
        }
    }

    // Position/duration/buffered into the flows. Runs on
    // the main thread (the player's application thread);
    // also refreshes the prefetch snapshot.
    private fun poll() {
        val exo = player ?: return
        val dur = exo.duration
        snapDurationMs = if (dur == C.TIME_UNSET) -1L else dur
        if (snapDurationMs > 0L) _durationMs.value = snapDurationMs
        val actualPosMs = exo.currentPosition.coerceAtLeast(0L)
        snapBufferedMs = exo.bufferedPosition.coerceAtLeast(0L)
        snapPlayWhenReady = exo.playWhenReady
        val holdTarget = seekHoldTargetMs
        if (holdTarget >= 0L) {
            val ageMs = System.currentTimeMillis() - seekHoldAtMs
            val buffering = exo.playbackState ==
                Player.STATE_BUFFERING && exo.playWhenReady
            // Direction-aware near tolerance: a forward seek
            // landing seconds short (or a backward seek
            // landing seconds past) has not landed yet.
            val nearTarget = when {
                holdTarget > seekHoldFromMs ->
                    actualPosMs >= holdTarget - 500L
                holdTarget < seekHoldFromMs ->
                    actualPosMs <= holdTarget + 500L
                else -> abs(actualPosMs - holdTarget) <= 500L
            }
            val passed = (holdTarget > seekHoldFromMs &&
                actualPosMs > holdTarget) ||
                (holdTarget < seekHoldFromMs &&
                    actualPosMs < holdTarget)
            // Keyframe landing (backward far seek can land
            // after the target): READY, not buffering, aged
            // and moved toward the target means settled
            // where it will land instead of a
            // frozen thumb until the timeout.
            val movedToward = (holdTarget > seekHoldFromMs &&
                actualPosMs > seekHoldFromMs) ||
                (holdTarget < seekHoldFromMs &&
                    actualPosMs < seekHoldFromMs)
            val settled = exo.playbackState == Player.STATE_READY &&
                !buffering && ageMs >= 1_000L && movedToward
            // Timeout extends while still buffering (hard
            // cap 60s so the thumb never freezes forever).
            val timedOut = (ageMs > 20_000L && !buffering) ||
                ageMs > 60_000L
            val landed = nearTarget || passed || settled || timedOut
            if (landed) {
                seekHoldTargetMs = -1L
                snapPosMs = actualPosMs
            } else {
                snapPosMs = holdTarget
            }
        } else {
            snapPosMs = actualPosMs
        }
        _positionMs.value = snapPosMs
        _bufferedMs.value = snapBufferedMs
        _isPlaying.value = exo.isPlaying
        if (exo.playbackState == Player.STATE_BUFFERING) {
            _isBuffering.value = exo.playWhenReady
        } else if (exo.playbackState == Player.STATE_READY) {
            _isBuffering.value = false
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (released || player == null) return
            poll()
            handler.postDelayed(this, 500L)
        }
    }

    private fun startPolling() {
        handler.removeCallbacks(pollRunnable)
        handler.post(pollRunnable)
    }

    // Load (or reload) a source at a remembered position:
    // resume, source/episode switch and reconnect all land
    // here, so the start position is set on the media item
    // itself -- the first range request already asks for
    // the right byte range, no play-from-0-then-seek flash.
    fun load(request: PlayerLoadRequest) {
        com.netvio.core.logs.NetvioLog.playerEvent(
            "Exo load host=${com.netvio.core.logs.NetvioLog.hostOf(request.url)} startMs=${request.startMs} live=${request.isLive}"
        )
        if (released) return
        // A coalesced far seek from the previous source must
        // never land on the new one (StremBox cancels on
        // startPlayback / episode switch).
        pendingFarSeek?.let { handler.removeCallbacks(it) }
        pendingFarSeek = null
        seekHoldTargetMs = -1L
        estimateSeekActive = false
        readyEmitted = false
        firstFrameEmitted = false
        qualityAuto = true
        _error.value = null
        _cues.value = emptyList()
        // No stale duration/tracks/video size from the
        // previous source on a black/failed load.
        _durationMs.value = 0L
        _tracks.value = emptyList()
        _videoSize.value = null
        val startMs = if (request.startMs > 0L) {
            request.startMs
        } else {
            max(0L, pendingSeekMs)
        }
        _positionMs.value = startMs
        snapPosMs = startMs
        if (startMs > 0L) {
            seekHoldFromMs = 0L
            seekHoldTargetMs = startMs
            seekHoldAtMs = System.currentTimeMillis()
        }
        _bufferedMs.value = 0L
        _isBuffering.value = request.playWhenReady
        _playbackState.value = PlayerPlaybackState.LOADING
        val exo = ensurePlayer(decoderMode == DecoderModes.SW)
        val headers = request.headers.filterKeys {
            !it.equals("User-Agent", true) && !it.equals("Range", true) &&
                !it.equals("Host", true)
        }
        val userAgent = request.userAgent
            ?: request.headers.entries
                .firstOrNull { it.key.equals("User-Agent", true) }?.value
            ?: PlayerDefaults.DEFAULT_UA
        // A dead seek range request must fail into the retry
        // policy in 20s of no data, not hang on a longer
        // read timeout. Range requests themselves are Exo's
        // own (seek load = Range header; a host answering
        // 200 instead of 206 is skipped forward by the data
        // source). The shared DoH client carries the DNS
        // policy; only the timeouts are engine-specific.
        val httpClient = baseHttpClient.newBuilder()
            .connectTimeout(15L, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(20L, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        val httpFactory = OkHttpDataSource.Factory(httpClient)
            .setUserAgent(userAgent)
            .setDefaultRequestProperties(headers)
        // Probe the real file length for the estimate
        // seek map (index-less MKV). One range byte;
        // Content-Range carries the total. Runs parallel
        // to prepare, never blocks start.
        probedContentLength = -1L
        extractorContentLength = -1L
        probedForUrl = request.url
        if (request.url.startsWith("http") &&
            ".m3u8" !in request.url.lowercase() &&
            ".mpd" !in request.url.lowercase()
        ) {
            val probeUrl = request.url
            Thread {
                try {
                    val builder = okhttp3.Request.Builder()
                        .url(probeUrl)
                        .header("Range", "bytes=0-0")
                        .header("User-Agent", userAgent)
                    headers.forEach { (k, v) -> builder.header(k, v) }
                    httpClient.newCall(builder.build()).execute().use { resp ->
                        val total = resp.header("Content-Range")
                            ?.substringAfterLast('/')
                            ?.toLongOrNull()
                            ?: if (resp.code == 200) {
                                resp.header("Content-Length")?.toLongOrNull()
                            } else {
                                null
                            }
                        if (total != null && total > 0L &&
                            probedForUrl == probeUrl
                        ) {
                            probedContentLength = total
                        }
                    }
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true }.start()
        }
        val upstreamFactory = DefaultDataSource.Factory(ctx, httpFactory)
        // Disk cache for progressive sources only;
        // adaptive keeps plain.
        cancelPrefetch()
        val lowerUrl = request.url.lowercase()
        val adaptive = ".m3u8" in lowerUrl || ".mpd" in lowerUrl
        val cache = if (adaptive) null else ensureDiskCache()
        val dataSourceFactory: DataSource.Factory = if (cache != null) {
            CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(upstreamFactory)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        } else {
            upstreamFactory
        }
        val item = MediaItem.Builder()
            .setUri(Uri.parse(request.url))
            .apply {
                request.drm?.let { drm ->
                    val schemeUuid = when (drm.scheme.lowercase()) {
                        "widevine" -> C.WIDEVINE_UUID
                        "playready" -> C.PLAYREADY_UUID
                        else -> C.CLEARKEY_UUID
                    }
                    val drmBuilder = MediaItem.DrmConfiguration.Builder(schemeUuid)
                    if (!drm.licenseUrl.isNullOrBlank()) {
                        drmBuilder.setLicenseUri(drm.licenseUrl)
                    }
                    if (drm.headers.isNotEmpty()) {
                        drmBuilder.setLicenseRequestHeaders(drm.headers)
                    }
                    setDrmConfiguration(drmBuilder.build())
                }
            }
            .setSubtitleConfigurations(
                externalSubtitleConfigs(request.externalSubtitles),
            )
            .build()
        // Subtitles OFF until a panel pick.
        exo.trackSelectionParameters = exo.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .build()
        val mediaSourceFactory =
            DefaultMediaSourceFactory(dataSourceFactory, extractorsFactory)
                .setLoadErrorHandlingPolicy(loadErrorPolicy)
        // ClearKey with inline keys: no license server, the
        // keys ride a LocalMediaDrmCallback through a
        // DefaultDrmSessionManager. Widevine/PlayReady and
        // license-URL ClearKey keep the stock path driven
        // by the MediaItem DrmConfiguration above.
        val clearKeyJson = request.drm
            ?.takeIf {
                it.scheme.equals("clearkey", ignoreCase = true) &&
                    it.clearKeys.isNotEmpty()
            }
            ?.let { clearKeyLicenseJson(it.clearKeys) }
        if (clearKeyJson != null) {
            mediaSourceFactory.setDrmSessionManagerProvider(
                DrmSessionManagerProvider {
                    DefaultDrmSessionManager.Builder()
                        .setUuidAndExoMediaDrmProvider(
                            C.CLEARKEY_UUID,
                            FrameworkMediaDrm.DEFAULT_PROVIDER,
                        )
                        .build(
                            LocalMediaDrmCallback(
                                clearKeyJson.toByteArray(Charsets.UTF_8),
                            ),
                        )
                },
            )
        }
        exo.setMediaSource(
            mediaSourceFactory.createMediaSource(item),
            startMs,
        )
        pendingSeekMs = -1L
        prepared = true
        exo.playWhenReady = request.playWhenReady
        applyPrefs()
        exo.prepare()
        startPolling()
        if (cache != null) startPrefetch(request.url, upstreamFactory)
    }

    // External subtitles: max 20, http(s) only, deduped.
    // Mime from the descriptor when given, else by file
    // extension.
    private fun externalSubtitleConfigs(
        subs: List<ExternalSubtitle>,
    ): List<MediaItem.SubtitleConfiguration> {
        val out = mutableListOf<MediaItem.SubtitleConfiguration>()
        val seen = HashSet<String>()
        for (sub in subs) {
            if (out.size >= 20) break
            val url = sub.url.trim()
            if (!(url.startsWith("http://") || url.startsWith("https://"))) {
                continue
            }
            if (!seen.add(url)) continue
            val lang = sub.language.ifBlank { "Subtitle" }
            val mime = sub.mimeType?.takeIf { it.isNotBlank() } ?: when {
                url.contains(".vtt", true) -> "text/vtt"
                url.contains(".ass", true) || url.contains(".ssa", true) ->
                    "text/x-ssa"
                url.contains(".ttml", true) -> "application/ttml+xml"
                else -> "application/x-subrip"
            }
            out.add(
                MediaItem.SubtitleConfiguration.Builder(Uri.parse(url))
                    .setMimeType(mime)
                    .setLanguage(lang)
                    .setLabel(sub.label.ifBlank { lang })
                    .build(),
            )
        }
        return out
    }

    private fun ensureDiskCache(): SimpleCache? {
        diskCache?.let { return it }
        return try {
            val dir = File(ctx.cacheDir, "exo-stream-cache")
            // Stale bank from a killed session goes first.
            dir.deleteRecursively()
            dir.mkdirs()
            val cache = SimpleCache(
                dir,
                LeastRecentlyUsedCacheEvictor(512L * 1024L * 1024L),
                StandaloneDatabaseProvider(ctx),
            )
            diskCacheDir = dir
            diskCache = cache
            diskCacheRegistered = true
            com.netvio.data.cache.AppCacheManager
                .onExoStreamCacheOpened()
            cache
        } catch (t: Throwable) {
            android.util.Log.w(
                TAG,
                "disk cache unavailable: ${t.javaClass.simpleName}",
            )
            null
        }
    }

    // Prefetch the next ~180s into the disk cache. Byte
    // window is estimated from content length / duration
    // (VBR landing is approximate, same as estimate seek;
    // the loop tops the window up as position advances).
    // Downloads in 16MiB slices and only while the RAM
    // bank is healthy (>10s ahead), so the prefetcher
    // never starves the playing stream on a throttled
    // host. CacheWriter skips already-cached spans.
    // Localhost sources are skipped: the local proxy
    // already serves from disk/memory.
    private fun startPrefetch(url: String, upstreamFactory: DataSource.Factory) {
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return
        val host = uri.host?.lowercase()
        if (host == "127.0.0.1" || host == "localhost") return
        val cache = diskCache ?: return
        val gen = ++prefetchGen
        prefetchEndByte = 0L
        val thread = Thread {
            var loggedNoLength = false
            while (gen == prefetchGen && player != null) {
                try {
                    Thread.sleep(3_000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (gen != prefetchGen) break
                if (player == null) break
                val durationMs = snapDurationMs
                if (durationMs <= 0L) continue
                val contentLength = ContentMetadata.getContentLength(
                    cache.getContentMetadata(uri.toString()),
                )
                if (contentLength <= 0L) {
                    if (!loggedNoLength) {
                        loggedNoLength = true
                        com.netvio.core.logs.NetvioLog.playerEvent(
                            "Exo disk prefetch skipped: no content length"
                        )
                    }
                    continue
                }
                val posMs = snapPosMs.coerceAtLeast(0L)
                val bufferedAheadMs = snapBufferedMs - posMs
                if (bufferedAheadMs < 10_000L && snapPlayWhenReady) continue
                val windowEndMs = min(durationMs, posMs + 180_000L)
                if (windowEndMs - posMs < 30_000L) continue
                val byteStart = contentLength * posMs / durationMs
                val byteEnd = min(
                    contentLength,
                    contentLength * windowEndMs / durationMs,
                )
                if (byteEnd <= prefetchEndByte + 4L * 1024L * 1024L) continue
                var cursor = max(byteStart, prefetchEndByte)
                // A far seek moved the window: prefetchEndByte
                // was reset by the seek, so cursor starts at
                // the new position instead of the old tail.
                if (cursor < byteStart) cursor = byteStart
                while (cursor < byteEnd && gen == prefetchGen) {
                    if (player == null) break
                    if (snapBufferedMs - snapPosMs < 10_000L &&
                        snapPlayWhenReady
                    ) {
                        break
                    }
                    val slice = min(16L * 1024L * 1024L, byteEnd - cursor)
                    // CacheWriter takes a CacheDataSource that
                    // writes to the cache, not the cache itself.
                    val writer = CacheWriter(
                        CacheDataSource.Factory()
                            .setCache(cache)
                            .setUpstreamDataSourceFactory(upstreamFactory)
                            .setFlags(
                                CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR,
                            )
                            .createDataSource(),
                        DataSpec.Builder()
                            .setUri(uri)
                            .setPosition(cursor)
                            .setLength(slice)
                            .build(),
                        null,
                        null,
                    )
                    prefetchWriter = writer
                    try {
                        writer.cache()
                    } catch (t: Throwable) {
                        break
                    } finally {
                        if (prefetchWriter === writer) prefetchWriter = null
                    }
                    cursor += slice
                    prefetchEndByte = cursor
                }
                if (cursor >= byteEnd) {
                    com.netvio.core.logs.NetvioLog.playerEvent(
                        "Exo disk prefetch banked aheadSec=" +
                            ((windowEndMs - posMs) / 1000L)
                    )
                }
            }
        }
        thread.isDaemon = true
        thread.name = "exo-disk-prefetch"
        thread.setUncaughtExceptionHandler { _, t ->
            android.util.Log.w(
                TAG,
                "disk prefetch stopped: ${t.javaClass.simpleName}",
            )
        }
        prefetchThread = thread
        thread.start()
    }

    fun onTrimMemory(level: Int) {
        if (level < android.content.ComponentCallbacks2
                .TRIM_MEMORY_RUNNING_CRITICAL
        ) return
        cancelPrefetch()
        com.netvio.core.logs.NetvioLog.playerEvent(
            "Exo trim shed level=$level prefetch stopped"
        )
    }

    private fun cancelPrefetch() {
        prefetchGen++
        try {
            prefetchWriter?.cancel()
        } catch (_: Throwable) {
        }
        prefetchWriter = null
        prefetchEndByte = 0L
    }

    // The Exo seek-fix rules, engine-internal:
    // - inBuffer: target inside the banked window
    //   (target <= buffered and no more than 32s behind
    //   the current position, the retained back buffer).
    // - farSeek: out of buffer and more than 60s away.
    // - in-buffer / small seek: EXACT frame, immediate.
    // - far seek: CLOSEST_SYNC keyframe (one range request
    //   at a keyframe instead of exact-frame decode from
    //   far behind), coalesced 300ms last-target-only so
    //   rapid far seeks do not each fire a range request
    //   and trip host rate limits. An in-buffer/small seek
    //   cancels any pending far seek and lands at once.
    // - seek while paused: lands and shows the frame,
    //   stays paused.
    // - seek while buffering: replaces the pending target.
    // - seek after ENDED back into the title: seeks and
    //   resumes.
    // - seek before prepare / to 0 / past the end: clamped
    //   and remembered, never lost.
    private var pendingFarSeek: Runnable? = null

    fun seekTo(ms: Long) {
        com.netvio.core.logs.NetvioLog.playerEvent("Exo seek to $ms")
        val exo = player
        if (exo == null || !prepared) {
            pendingSeekMs = max(0L, ms)
            _positionMs.value = pendingSeekMs
            return
        }
        poll()
        // Far/in-buffer measured against the ACTUAL engine
        // position and buffered window, never snapPosMs:
        // while a seek hold is active snapPosMs IS the held
        // target, so rapid +10s taps each measured ~10s
        // from the last target and never counted as far,
        // firing an exact seek per tap instead of
        // coalescing once accumulation passes 60s.
        val posMs = exo.currentPosition.coerceAtLeast(0L)
        val bufferedMs = exo.bufferedPosition.coerceAtLeast(0L)
        val durationMs = exo.duration
        val targetMs = if (durationMs > 1_000L) {
            ms.coerceIn(0L, durationMs - 1_000L)
        } else if (durationMs > 0L) {
            ms.coerceIn(0L, durationMs)
        } else {
            max(0L, ms)
        }
        val inBuffer = targetMs <= bufferedMs &&
            targetMs >= posMs - 32_000L
        val farSeek = !inBuffer && abs(targetMs - posMs) > 60_000L
        val hadPendingFarSeek = pendingFarSeek != null
        pendingFarSeek?.let { handler.removeCallbacks(it) }
        pendingFarSeek = null
        if (seekHoldTargetMs < 0L) seekHoldFromMs = posMs
        seekHoldTargetMs = targetMs
        seekHoldAtMs = System.currentTimeMillis()
        snapPosMs = targetMs
        _positionMs.value = targetMs
        if (farSeek || (!inBuffer && hadPendingFarSeek)) {
            val runnable = Runnable {
                pendingFarSeek = null
                if (!released && player != null) {
                    seekInternal(targetMs, inBuffer = false, farSeek = true)
                }
            }
            pendingFarSeek = runnable
            handler.postDelayed(runnable, 300L)
        } else {
            seekInternal(targetMs, inBuffer, farSeek)
        }
    }

    private fun seekInternal(targetMs: Long, inBuffer: Boolean, farSeek: Boolean) {
        val exo = player ?: return
        val duration = exo.duration
        // Same end margin as seekTo: a coalesced far seek
        // can land here after the duration became known,
        // and seeking exactly to duration ends playback.
        val clamped = if (duration > 1_000L) {
            targetMs.coerceIn(0L, duration - 1_000L)
        } else if (duration > 0L) {
            targetMs.coerceIn(0L, duration)
        } else {
            max(0L, targetMs)
        }
        // Explicit setter call: the Java getter is non-null
        // and the setter nullable, so Kotlin exposes
        // seekParameters as a read-only val.
        exo.setSeekParameters(
            if (farSeek && !inBuffer) {
                SeekParameters.CLOSEST_SYNC
            } else {
                SeekParameters.EXACT
            },
        )
        // Far seek: the disk bank window moves with the
        // target; cancel the in-flight slice and let the
        // prefetch loop re-window from the new position.
        if (farSeek && !inBuffer) {
            try {
                prefetchWriter?.cancel()
            } catch (_: Throwable) {
            }
            prefetchEndByte = 0L
        }
        val wasEnded = exo.playbackState == Player.STATE_ENDED
        // Preserve the play intent across the seek itself:
        // seek while playing resumes, seek while paused
        // stays paused showing the landed frame.
        val wasPlayWhenReady = exo.playWhenReady
        exo.seekTo(clamped)
        exo.playWhenReady = wasPlayWhenReady ||
            (wasEnded && clamped < duration)
        poll()
    }

    fun play() {
        com.netvio.core.logs.NetvioLog.playerEvent("Exo play pos=${_positionMs.value}")
        player?.playWhenReady = true
    }

    fun pause() {
        com.netvio.core.logs.NetvioLog.playerEvent("Exo pause pos=${_positionMs.value}")
        player?.playWhenReady = false
        _isPlaying.value = false
        _isBuffering.value = false
    }

    fun setSpeed(speed: Float) {
        this.speed = speed.coerceIn(0.25f, 3.0f)
        applyPrefs()
    }

    fun setVolume(volume: Float) {
        volume01 = volume.coerceIn(0f, 1f)
        applyPrefs()
    }

    fun setMuted(muted: Boolean) {
        this.muted = muted
        applyPrefs()
    }

    private fun applyPrefs() {
        val exo = player ?: return
        exo.setPlaybackSpeed(speed.coerceIn(0.25f, 3.0f))
        exo.volume = if (muted) 0f else volume01
    }

    private data class ExoTrackChoice(
        val id: String,
        val label: String,
        val selected: Boolean,
        val lang: String = "",
        val title: String = "",
        val channels: Int = 0,
    )

    private fun refreshTracks(tracks: Tracks) {
        val audio = mutableListOf<ExoTrackChoice>()
        val subs = mutableListOf<ExoTrackChoice>()
        val video = mutableListOf<ExoTrackChoice>()
        val refs = mutableMapOf<String, Pair<Tracks.Group, Int>>()
        val engineTracks = mutableListOf<PlayerTrack>()
        for (groupIndex in tracks.groups.indices) {
            val group = tracks.groups[groupIndex]
            for (i in 0 until group.length) {
                val format = group.getTrackFormat(i)
                val selected = group.isTrackSelected(i)
                val lang = format.language.orEmpty().uppercase()
                val title = format.label.orEmpty()
                val label = when {
                    title.isNotBlank() && lang.isNotBlank() -> "$title ($lang)"
                    title.isNotBlank() -> title
                    lang.isNotBlank() -> lang
                    group.type == C.TRACK_TYPE_AUDIO -> "Track ${audio.size + 1}"
                    group.type == C.TRACK_TYPE_TEXT -> "Subtitle ${subs.size + 1}"
                    else -> "${format.height}p"
                }
                when (group.type) {
                    C.TRACK_TYPE_AUDIO -> {
                        val id = "audio:$groupIndex:$i"
                        audio.add(
                            ExoTrackChoice(
                                id, label, selected, lang, title,
                                format.channelCount.coerceAtLeast(0),
                            ),
                        )
                        refs[id] = group to i
                        engineTracks.add(
                            PlayerTrack(
                                id = id,
                                label = label,
                                language = lang.ifBlank { null },
                                kind = TrackKind.AUDIO,
                                selected = selected,
                                bitrate = format.bitrate.takeIf { it > 0 },
                            ),
                        )
                    }
                    C.TRACK_TYPE_TEXT -> {
                        val id = "sub:$groupIndex:$i"
                        subs.add(ExoTrackChoice(id, label, selected, lang, title))
                        refs[id] = group to i
                        engineTracks.add(
                            PlayerTrack(
                                id = id,
                                label = label,
                                language = lang.ifBlank { null },
                                kind = TrackKind.SUBTITLE,
                                selected = selected,
                            ),
                        )
                    }
                    C.TRACK_TYPE_VIDEO -> {
                        if (format.height > 0) {
                            val id = "video:$groupIndex:$i"
                            video.add(
                                ExoTrackChoice(
                                    id, "${format.height}p", selected,
                                ),
                            )
                            refs[id] = group to i
                            engineTracks.add(
                                PlayerTrack(
                                    id = id,
                                    label = "${format.height}p",
                                    kind = TrackKind.VIDEO,
                                    selected = selected,
                                    bitrate = format.bitrate.takeIf { it > 0 },
                                    width = format.width.takeIf { it > 0 },
                                    height = format.height,
                                ),
                            )
                        }
                    }
                }
            }
        }
        // Duplicate labels (two "English (EN)" tracks)
        // get their track id appended so panel rows and
        // the manual-pick label match stay unambiguous.
        fun disambiguate(
            choices: MutableList<ExoTrackChoice>,
        ) {
            val counts = choices.groupingBy { it.label }.eachCount()
            for (i in choices.indices) {
                val c = choices[i]
                if ((counts[c.label] ?: 0) > 1) {
                    choices[i] = c.copy(
                        label = "${c.label} · #${c.id.substringAfter(':')}",
                    )
                }
            }
        }
        disambiguate(audio)
        disambiguate(subs)
        val labelById = (audio + subs).associate { it.id to it.label }
        trackRefs = refs
        _tracks.value = engineTracks.map { track ->
            labelById[track.id]?.let { track.copy(label = it) } ?: track
        }
        applyTrackChoices(audio, subs)
    }

    // Manual pick sticks; otherwise Hindi auto-selects
    // (lang tag first, then title, more channels first);
    // subtitles stay OFF with no pick.
    private fun applyTrackChoices(
        audio: List<ExoTrackChoice>,
        subs: List<ExoTrackChoice>,
    ) {
        val wantedAudio = audioChoiceLabel
        val manualAudio = if (wantedAudio != null) {
            audio.filter { it.label == wantedAudio }.singleOrNull()
        } else {
            null
        }
        if (wantedAudio == null || manualAudio != null) {
            fun hindiScore(t: ExoTrackChoice): Int = when {
                t.lang.lowercase(Locale.ROOT) in setOf("hi", "hin", "hindi") -> 2
                Regex("(?i)\\b(hindi|hin)\\b").containsMatchIn(t.title) -> 1
                else -> 0
            }
            val pick = manualAudio ?: audio.filter { hindiScore(it) > 0 }
                .sortedWith(
                    compareByDescending<ExoTrackChoice> { hindiScore(it) }
                        .thenByDescending { it.channels },
                )
                .firstOrNull()
            if (pick != null && !pick.selected) {
                trackRefs[pick.id]?.let { (group, idx) ->
                    selectTrackInternal(C.TRACK_TYPE_AUDIO, group, idx)
                }
            }
        }
        val wantedSub = subChoiceLabel
        if (wantedSub == null) {
            if (subs.any { it.selected }) {
                selectTrackInternal(C.TRACK_TYPE_TEXT, null, 0)
            }
        } else if (subs.none { it.selected }) {
            val matches = subs.filter { it.label == wantedSub }
            if (matches.size == 1) {
                trackRefs[matches[0].id]?.let { (group, idx) ->
                    selectTrackInternal(C.TRACK_TYPE_TEXT, group, idx)
                }
            }
        }
        if (qualityAuto) setAutoQualityCap(autoHeightCap())
    }

    // Panel picks. A null group restores Auto for the type.
    private fun selectTrackInternal(
        type: Int,
        group: Tracks.Group?,
        trackIndex: Int,
    ) {
        val exo = player ?: return
        val builder = exo.trackSelectionParameters.buildUpon()
        if (type == C.TRACK_TYPE_TEXT) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, group == null)
        }
        if (group == null) {
            builder.clearOverridesOfType(type)
        } else {
            builder.setOverrideForType(
                TrackSelectionOverride(group.mediaTrackGroup, trackIndex),
            )
        }
        exo.trackSelectionParameters = builder.build()
    }

    fun selectTrack(trackId: String) {
        if (trackId == "audio:auto") {
            selectAudioTrack(null)
            return
        }
        if (trackId == "video:auto") {
            qualityAuto = true
            setAutoQualityCap(autoHeightCap())
            return
        }
        val ref = trackRefs[trackId] ?: return
        val label = _tracks.value.firstOrNull { it.id == trackId }?.label
        when {
            trackId.startsWith("audio:") -> {
                audioChoiceLabel = label
                selectTrackInternal(C.TRACK_TYPE_AUDIO, ref.first, ref.second)
            }
            trackId.startsWith("sub:") -> {
                subChoiceLabel = label
                selectTrackInternal(C.TRACK_TYPE_TEXT, ref.first, ref.second)
            }
            trackId.startsWith("video:") -> {
                qualityAuto = false
                selectTrackInternal(C.TRACK_TYPE_VIDEO, ref.first, ref.second)
            }
        }
    }

    fun disableSubtitles() {
        subChoiceLabel = null
        pendingCueRunnable?.let { handler.removeCallbacks(it) }
        pendingCueRunnable = null
        _cues.value = emptyList()
        selectTrackInternal(C.TRACK_TYPE_TEXT, null, 0)
    }

    // Audio Auto reset: clear the manual pick + override
    // and re-run the default choice (Hindi auto-pick).
    fun selectAudioTrack(trackId: String?) {
        if (trackId != null) {
            selectTrack(trackId)
            return
        }
        audioChoiceLabel = null
        selectTrackInternal(C.TRACK_TYPE_AUDIO, null, 0)
        player?.currentTracks?.let { refreshTracks(it) }
    }

    fun setSubtitleDelayMs(delayMs: Long) {
        subtitleDelayMs = delayMs.coerceIn(-30_000L, 30_000L)
    }

    // Cue feed offset: positive delay holds each cue group
    // back before publishing (a newer group replaces the
    // held one); zero/negative publishes at once.
    private fun publishCues(cues: List<PlayerCue>) {
        pendingCueRunnable?.let { handler.removeCallbacks(it) }
        pendingCueRunnable = null
        val delay = subtitleDelayMs
        if (delay <= 0L || cues.isEmpty()) {
            _cues.value = cues
            return
        }
        val runnable = Runnable {
            pendingCueRunnable = null
            if (!released) _cues.value = cues
        }
        pendingCueRunnable = runnable
        handler.postDelayed(runnable, delay)
    }

    // ClearKey license JSON for LocalMediaDrmCallback.
    // Keys arrive as kid -> key in hex (32 chars) or
    // base64/base64url; the callback wants base64url
    // without padding for both fields.
    private fun clearKeyLicenseJson(
        clearKeys: Map<String, String>,
    ): String? {
        fun toBase64Url(raw: String): String? {
            val clean = raw.trim().replace("-", "").replace(" ", "")
            val bytes = if (clean.length % 2 == 0 &&
                clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } &&
                clean.length >= 32
            ) {
                runCatching {
                    ByteArray(clean.length / 2) { i ->
                        clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                    }
                }.getOrNull()
            } else {
                runCatching {
                    android.util.Base64.decode(
                        raw.trim().replace('-', '+').replace('_', '/'),
                        android.util.Base64.DEFAULT,
                    )
                }.getOrNull()
            } ?: return null
            if (bytes.isEmpty()) return null
            return android.util.Base64.encodeToString(
                bytes,
                android.util.Base64.URL_SAFE or
                    android.util.Base64.NO_WRAP or
                    android.util.Base64.NO_PADDING,
            )
        }
        val entries = clearKeys.mapNotNull { (kid, key) ->
            val k = toBase64Url(key) ?: return@mapNotNull null
            val id = toBase64Url(kid) ?: return@mapNotNull null
            "{\"kty\":\"oct\",\"k\":\"$k\",\"kid\":\"$id\"}"
        }
        if (entries.isEmpty()) return null
        return "{\"keys\":[${entries.joinToString(",")}]," +
            "\"type\":\"temporary\"}"
    }

    private fun autoHeightCap(): Int {
        if (cachedHeightCap > 0) return cachedHeightCap
        val dm = ctx.resources.displayMetrics
        val shortSide = min(dm.widthPixels, dm.heightPixels)
        cachedHeightCap = if (shortSide > 0) min(1080, shortSide) else 1080
        return cachedHeightCap
    }

    // Auto quality cap (display/1080p):
    // adaptive HLS/DASH must not pull 4K onto a 1080p
    // phone. A manual height pick overrides one track.
    private fun setAutoQualityCap(maxHeight: Int) {
        val exo = player ?: return
        // Guard: setting parameters re-fires onTracksChanged,
        // which calls back here -- no-op when already capped.
        val current = exo.trackSelectionParameters
        if (current.maxVideoHeight == maxHeight &&
            current.overrides.keys.none { it.type == C.TRACK_TYPE_VIDEO }
        ) {
            return
        }
        exo.trackSelectionParameters = exo.trackSelectionParameters
            .buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .setMaxVideoSize(Int.MAX_VALUE, maxHeight)
            .build()
    }

    // SW = FFmpeg extension renderers, read when the
    // player is created. Changing the mode after the
    // player exists is session-scoped: it applies to the
    // next engine instance, not by rebuilding renderers
    // mid-playback. Set it before the first load.
    fun setDecoderMode(mode: String) {
        decoderMode = DecoderModes.normalize(mode)
    }

    // Buffer size is read at player creation only
    // (LoadControl is construction-time): a change
    // mid-session applies to the next engine instance.
    fun setBufferSizeMb(sizeMb: Int) {
        bufferSizeMb = sizeMb.coerceIn(16, 100)
    }

    // Passthrough is read at player creation only (the
    // AudioSink capabilities are fixed when renderers
    // are built): a change mid-session applies to the
    // next engine instance.
    fun setAudioPassthrough(enabled: Boolean) {
        audioPassthrough = enabled
    }

    // Dialogue boost + Night DRC, live: AudioDspManager
    // (DynamicsProcessing PreEQ + 3-band MBC + limiter,
    // legacy Equalizer/LoudnessEnhancer fallback) on the
    // player's audio session, same parameters the old
    // Netvio player used. Both off applies the default
    // volume lift; passthrough applies no DSP.
    fun setAudioDsp(
        dialogueBoostLevel: Int,
        nightModeDrc: Boolean,
    ) {
        dspBoostLevel = DialogueBoostLevel.entries
            .getOrElse(dialogueBoostLevel) { DialogueBoostLevel.OFF }
        dspNightMode = nightModeDrc
        applyAudioDsp()
    }

    private fun applyAudioDsp(sessionIdOverride: Int? = null) {
        val sessionId = sessionIdOverride
            ?: player?.audioSessionId ?: 0
        if (sessionId != C.AUDIO_SESSION_ID_UNSET && sessionId > 0) {
            audioDspManager.setAudioSessionId(sessionId)
        }
        // Bitstream passthrough: no DSP at all.
        audioDspManager.updateParameters(
            boostLevel = if (audioPassthrough) {
                DialogueBoostLevel.OFF
            } else {
                dspBoostLevel
            },
            nightModeDrc = !audioPassthrough && dspNightMode,
            volumeBoostDb = if (audioPassthrough) {
                0.0f
            } else {
                com.netvio.ui.player.AudioDspMath
                    .getVolumeBoostDb(dspBoostLevel, dspNightMode)
            },
        )
    }

    // Exo does not letterbox a raw SurfaceView, so aspect
    // modes are applied by the UI sizing/scaling the
    // surface box; the engine only records the mode.
    fun setAspectMode(mode: String) {
        aspectMode = AspectModes.normalize(mode)
    }

    fun stop() {
        pendingFarSeek?.let { handler.removeCallbacks(it) }
        pendingFarSeek = null
        seekHoldTargetMs = -1L
        cancelPrefetch()
        val exo = player ?: return
        exo.stop()
        exo.clearMediaItems()
        prepared = false
        pendingSeekMs = -1L
    }

    fun release() {
        if (released) return
        released = true
        // Player exit: stop prefetch, release the player,
        // then delete the disk stream cache. Brief join so
        // the writer is not mid-write while its files are
        // deleted; a stuck read still times out on its own
        // and its errors are caught in the prefetch loop.
        pendingFarSeek?.let { handler.removeCallbacks(it) }
        pendingFarSeek = null
        handler.removeCallbacks(pollRunnable)
        // DSP effects die with the engine, before the
        // player (and its audio session) goes away.
        runCatching { audioDspManager.release() }
        cancelPrefetch()
        try {
            prefetchThread?.join(1_000L)
        } catch (_: Throwable) {
        }
        prefetchThread = null
        player?.let { exo ->
            surfaceView?.let { exo.clearVideoSurfaceView(it) }
            exo.release()
        }
        player = null
        surfaceView = null
        prepared = false
        try {
            diskCache?.release()
        } catch (_: Throwable) {
        }
        diskCache = null
        if (diskCacheRegistered) {
            diskCacheRegistered = false
            com.netvio.data.cache.AppCacheManager
                .onExoStreamCacheClosed()
        }
        try {
            diskCacheDir?.deleteRecursively()
        } catch (_: Throwable) {
        }
        diskCacheDir = null
        _isPlaying.value = false
        _isBuffering.value = false
        _playbackState.value = PlayerPlaybackState.IDLE
    }

    private companion object {
        const val TAG = "NetvioExo"
    }
}
