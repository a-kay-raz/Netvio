package com.netvio.ui.player.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import dev.jdtech.mpv.MPVLib
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

// MPV engine: libmpv (dev.jdtech.mpv) at plain MPV
// defaults. Only options Android playback mechanically
// requires (vo/gpu-context/surface, hwdec for the decoder
// switch, idle/force-window for the loadfile model) and
// options driven by user settings (buffer size, audio
// passthrough, dialogue boost / Night DRC, speed, aspect,
// track picks) are set; everything else stays at the
// libmpv default. Every call into libmpv is serialized on
// one executor thread so surface attach/detach, loadfile
// and property writes can never race each other. The
// executor and the libmpv instance are created lazily on
// first attach/load: constructing this class loads
// nothing native.
//
// Commands used: loadfile / seek / stop / sub-add only.
// Seeking is the plain engine seek; the only seek-specific
// logic here is the seek-failure recovery reload (bounded,
// with HTTP 429 backoff) for a range request that fails
// mid-seek.
class MpvEngine(private val ctx: Context) : PlayerEngine {

    override val kind: EngineKind = EngineKind.MPV

    private val _positionMs = MutableStateFlow(0L)
    override val positionMs: StateFlow<Long> = _positionMs
    private val _durationMs = MutableStateFlow(0L)
    override val durationMs: StateFlow<Long> = _durationMs
    private val _bufferedMs = MutableStateFlow(0L)
    override val bufferedMs: StateFlow<Long> = _bufferedMs
    private val _isPlaying = MutableStateFlow(false)
    override val isPlaying: StateFlow<Boolean> = _isPlaying
    private val _isBuffering = MutableStateFlow(false)
    override val isBuffering: StateFlow<Boolean> = _isBuffering
    private val _playbackState = MutableStateFlow(EnginePlaybackState.IDLE)
    override val playbackState: StateFlow<EnginePlaybackState> = _playbackState
    private val _error = MutableStateFlow<String?>(null)
    override val error: StateFlow<String?> = _error
    private val _tracks = MutableStateFlow<List<EngineTrack>>(emptyList())
    override val tracks: StateFlow<List<EngineTrack>> = _tracks
    private val _cues = MutableStateFlow<List<EngineCue>>(emptyList())
    override val cues: StateFlow<List<EngineCue>> = _cues
    private val _videoSize = MutableStateFlow<EngineVideoSize?>(null)
    override val videoSize: StateFlow<EngineVideoSize?> = _videoSize
    private val _activeDecoderName = MutableStateFlow<String?>(null)
    override val activeDecoderName: StateFlow<String?> = _activeDecoderName
    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 16)
    override val events: SharedFlow<EngineEvent> = _events

    private val handler = Handler(Looper.getMainLooper())
    private var pendingSurfaceSize: Runnable? = null

    private val mpvExecutor by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "NetvioLibmpv").apply { isDaemon = true }
        }
    }

    @Volatile private var mpv: MPVLib? = null
    // HW+ uses zero-copy vo=mediacodec_embed; Auto/HW/SW
    // use vo=gpu for full zoom/aspect/subtitle support.
    @Volatile private var mpvVo = "gpu"
    // VO last actually set on libmpv ("null" while detached).
    @Volatile private var appliedVo = ""
    @Volatile private var decoderMode = DecoderModes.AUTO
    @Volatile private var aspectMode = AspectModes.ORIGINAL
    @Volatile private var released = false
    @Volatile private var active = false
    @Volatile private var surfaceAttached = false
    @Volatile private var fileLoaded = false
    @Volatile private var startFileSeen = false
    @Volatile private var firstFrameRendered = false
    @Volatile private var lastTimePosSec = -1.0
    @Volatile private var readyEmitted = false
    // -1 = none; 0 is a real seek-to-start target.
    @Volatile private var pendingSeekMs = -1L
    @Volatile private var startTimeApplied = false
    @Volatile private var hwdecCurrent: String? = null
    @Volatile private var displayW = 0
    @Volatile private var displayH = 0
    @Volatile private var videoRotation = 0
    @Volatile private var videoFps = 0.0
    @Volatile private var loadGeneration = 0
    @Volatile private var pendingRequest: EngineLoadRequest? = null
    @Volatile private var lastRequest: EngineLoadRequest? = null
    @Volatile private var lastErrorLog: String? = null
    @Volatile private var qualityAuto = true

    // Settings wiring: buffer size scales the cache bank
    // (50 MB = 180s/256MiB), passthrough drives audio-spdif,
    // dialogue boost + Night DRC run as DSP gain (see
    // dspGainDb). All three apply live on MPV.
    @Volatile private var bufferSizeMb = 50
    @Volatile private var audioPassthrough = false
    @Volatile private var dspBoostLevel = 0
    @Volatile private var dspNightMode = false

    @Volatile private var userPaused = false
    @Volatile private var muted = false
    @Volatile private var volume01 = 1f
    @Volatile private var speed = 1.0f

    // Manual subtitle pick for this engine session; the
    // label sticks across loads. With no pick, track
    // selection is the plain MPV default.
    @Volatile private var subChoiceLabel: String? = null
    // Embedded-subtitle delay (positive = later), applied
    // via the mpv sub-delay property on load and live.
    @Volatile private var subtitleDelayMs = 0L
    // Manual audio pick sticks across loads; with no pick,
    // track selection is the plain MPV default.
    @Volatile private var audioChoiceLabel: String? = null

    // One pending-seek guard: while a seek is pending, a
    // stale pre-seek time-pos must not revert the target.
    @Volatile private var seekPendingTargetMs = -1L
    @Volatile private var seekPendingFromMs = 0L
    @Volatile private var seekPendingAtMs = 0L
    // seeking=false / PLAYBACK_RESTART only mark the seek
    // settled; the hold itself clears on the next landed
    // time-pos, so a stale pre-seek reading queued before
    // the restart cannot jump the position back.
    @Volatile private var seekSettled = false
    @Volatile private var playbackStartedAtMs = 0L

    // Seek-failure recovery: armed by a user seek and by
    // every loadfile start seek, because a resume range
    // request can fail the same way a user seek can.
    @Volatile private var lastUserSeekAtMs = 0L
    @Volatile private var lastUserSeekTargetMs = -1L
    @Volatile private var seekRecoveryForSeekAtMs = 0L
    @Volatile private var seekRecoveryStreak = 0
    @Volatile private var seek429Streak = 0
    @Volatile private var seek429LastAtMs = 0L
    @Volatile private var lastHttpErrorAtMs = 0L
    @Volatile private var lastHttpErrorCode = 0

    private var surfaceView: SurfaceView? = null
    // Last surface size sent to mpv: re-sending the same
    // size reconfigures the VO and the frame jumps.
    @Volatile private var lastSurfaceSize = ""

    private data class MpvTrackChoice(
        val id: Int,
        val label: String,
        val selected: Boolean,
        val height: Int = 0,
        val lang: String = "",
        val title: String = "",
        val channels: Int = 0,
        val width: Int = 0,
    )

    private fun mpvExec(block: (MPVLib) -> Unit) {
        if (released) return
        try {
            mpvExecutor.execute {
                if (released) return@execute
                val m = mpv ?: return@execute
                try {
                    block(m)
                } catch (t: Throwable) {
                    android.util.Log.w(TAG, "libmpv operation failed", t)
                }
            }
        } catch (_: Throwable) {
        }
    }

    // Surface size is sent to MPV as-is (plain default,
    // no render cap).
    private fun renderSize(w: Int, h: Int): Pair<Int, Int> = w to h

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) {
            if (active && holder.surface?.isValid == true) {
                val view = surfaceView ?: return
                val (rw, rh) = renderSize(view.width, view.height)
                attachSurfaceAndLoad(holder.surface, rw, rh)
            }
        }

        override fun surfaceChanged(
            holder: SurfaceHolder,
            format: Int,
            width: Int,
            height: Int,
        ) {
            if (active && surfaceAttached && width > 0 && height > 0) {
                // Debounce: pinch/mode changes resize the view
                // many times in a row; sending every size made
                // MPV reconfigure the VO per step (flicker).
                // The surface aspect is constant while scaling,
                // so the last buffer stretches correctly until
                // the settled size lands 100ms after the last
                // change. Initial attach still sends immediately.
                pendingSurfaceSize?.let { handler.removeCallbacks(it) }
                val task = Runnable {
                    pendingSurfaceSize = null
                    if (active && surfaceAttached) {
                        val (rw, rh) = renderSize(width, height)
                        if (sendSurfaceSize(rw, rh)) applyAspect()
                    }
                }
                pendingSurfaceSize = task
                handler.postDelayed(task, 100L)
            }
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            pendingSurfaceSize?.let { handler.removeCallbacks(it) }
            pendingSurfaceSize = null
            // Detach resets the sent size: a recreated
            // surface at the same size still needs
            // android-surface-size resent.
            lastSurfaceSize = ""
            if (mpv == null) return
            mpvExec { m ->
                if (surfaceAttached) {
                    surfaceAttached = false
                    try {
                        if (active) m.setPropertyBoolean("pause", true)
                        m.setPropertyString("vo", "null")
                        appliedVo = "null"
                        m.setPropertyString("force-window", "no")
                    } finally {
                        m.detachSurface()
                    }
                }
            }
        }
    }

    override fun attachSurface(view: View) {
        val sv = view as? SurfaceView ?: return
        if (surfaceView === sv) return
        surfaceView?.holder?.removeCallback(surfaceCallback)
        surfaceView = sv
        sv.holder.addCallback(surfaceCallback)
        val surface = sv.holder.surface
        if (active && surface?.isValid == true) {
            val (rw, rh) = renderSize(sv.width, sv.height)
            attachSurfaceAndLoad(surface, rw, rh)
        }
    }

    override fun detachSurface() {
        surfaceView?.holder?.removeCallback(surfaceCallback)
        surfaceView = null
        lastSurfaceSize = ""
        if (mpv == null) return
        mpvExec { m ->
            if (surfaceAttached) {
                surfaceAttached = false
                try {
                    if (active) m.setPropertyBoolean("pause", true)
                    m.setPropertyString("vo", "null")
                    appliedVo = "null"
                    m.setPropertyString("force-window", "no")
                } finally {
                    m.detachSurface()
                }
            }
        }
    }

    // file: URIs become plain paths for libmpv.
    private fun String.toMpvSource(): String =
        if (!startsWith("file:", ignoreCase = true)) {
            this
        } else {
            runCatching { File(java.net.URI(this)).absolutePath }
                .getOrDefault(this)
        }

    private fun voForMode(mode: String): String =
        if (mode == DecoderModes.HW_PLUS) "mediacodec_embed" else "gpu"

    private fun hwdecForMode(mode: String, vo: String): String = when {
        vo == "mediacodec_embed" -> "mediacodec"
        mode == DecoderModes.SW -> "no"
        mode == DecoderModes.AUTO -> "auto-copy"
        else -> "mediacodec-copy"
    }

    // Runs inside mpvExecutor only.
    private fun ensureMpvLocked(): MPVLib {
        mpv?.let { return it }
        // The CA bundle ships with the app (assets/cacert.pem)
        // when present; copy it into filesDir so HTTPS
        // verification can work. When the asset is absent,
        // tls-ca-file is left unset (mpv default store).
        var caFile: File? = null
        try {
            val ca = File(ctx.filesDir, "cacert.pem")
            if (!ca.isFile || ca.length() == 0L) {
                ctx.assets.open("cacert.pem").use { input ->
                    ca.outputStream().use { input.copyTo(it) }
                }
            }
            if (ca.isFile && ca.length() > 0L) caFile = ca
        } catch (_: Throwable) {
        }
        val m = MPVLib.create(ctx)
            ?: throw IllegalStateException("MPV create failed")
        m.setOptionString("gpu-context", "android")
        val apiRc = m.setOptionString("gpu-api", "opengl")
        if (apiRc != 0) android.util.Log.w(TAG, "gpu-api=opengl rejected rc=$apiRc")
        mpvVo = voForMode(decoderMode)
        val voRc = m.setOptionString("vo", mpvVo)
        if (voRc != 0) {
            android.util.Log.w(TAG, "vo=$mpvVo rejected rc=$voRc")
            if (mpvVo != "gpu") {
                mpvVo = "gpu"
                m.setOptionString("vo", "gpu")
                m.setOptionString("hwdec", "mediacodec-copy")
            }
        }
        // App overlay draws all UI; MPV OSD is never shown.
        m.setOptionString("osd-level", "0")
        // DSP gain rides the volume property (see
        // dspGainDb): +12 dB needs volume up to ~400.
        m.setOptionString("volume-max", "400")
        m.setOptionString("force-window", "no")
        m.setOptionString("idle", "yes")
        // Decoder switch: keep hwdec aligned with the
        // chosen/fallback VO.
        m.setOptionString("hwdec", hwdecForMode(decoderMode, mpvVo))
        // Stream cache on disk, not RAM: the 256MiB bank
        // below in memory plus mediacodec-copy frames is
        // what gets the process killed mid-playback on
        // 6 GB phones. Same option pair StremBox proved
        // (demuxer-cache-dir; cache-dir alias is gone).
        runCatching {
            val cacheDir = File(ctx.cacheDir, "mpv-stream-cache")
            cacheDir.mkdirs()
            val dirRc = m.setOptionString(
                "demuxer-cache-dir", cacheDir.path,
            )
            val diskRc = m.setOptionString("cache-on-disk", "yes")
            com.netvio.core.logs.NetvioLog.playerEvent(
                "MPV disk cache dirRc=$dirRc diskRc=$diskRc"
            )
        }
        // Buffer-size setting: 50 MB is 180s/256MiB/16MiB;
        // 25 MB halves it, 100 MB doubles it. TLS uses the
        // bundled CA file when present.
        val bufferScale = bufferSizeMb.coerceIn(16, 100) / 50f
        m.setOptionString(
            "cache-secs",
            (180 * bufferScale).toInt().toString(),
        )
        m.setOptionString(
            "demuxer-readahead-secs",
            (180 * bufferScale).toInt().toString(),
        )
        m.setOptionString(
            "demuxer-max-bytes",
            "${(256 * bufferScale).toInt()}MiB",
        )
        m.setOptionString(
            "demuxer-max-back-bytes",
            "${(16 * bufferScale).toInt()}MiB",
        )
        // Audio passthrough setting: ON bitstreams
        // Dolby/DTS to a receiver over HDMI; OFF (the
        // default) decodes everything on the phone. On
        // the phone speaker there is no passthrough path,
        // so this only matters with HDMI/AVR output.
        if (audioPassthrough) {
            m.setOptionString(
                "audio-spdif",
                "ac3,eac3,dts,dts-hd,truehd",
            )
        }
        if (caFile != null) {
            m.setOptionString("tls-ca-file", caFile.path)
        }
        m.init()
        appliedVo = mpvVo
        // DSP gain picked before init (default volume
        // lift when boost and Night are off; none for
        // passthrough).
        applyAfLocked(m)
        // Caption studio is the single subtitle renderer:
        // MPV must not draw the picked subtitle itself, it
        // only feeds sub-text cues to the overlay. This
        // avoids double subtitles (native + studio).
        m.setPropertyBoolean("sub-visibility", false)
        m.setPropertyBoolean("keep-open", true)
        val props = mapOf(
            "pause" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
            "paused-for-cache" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
            "eof-reached" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
            "seeking" to MPVLib.MpvFormat.MPV_FORMAT_FLAG,
            "cache-buffering-state" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "duration" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
            "time-pos" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
            "demuxer-cache-time" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
            "hwdec-current" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
            "video-codec" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
            "audio-codec" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
            "track-list/count" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "dwidth" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "dheight" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "video-params/rotate" to MPVLib.MpvFormat.MPV_FORMAT_INT64,
            "container-fps" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
            // Caption cue feed for the overlay/studio: they
            // carry the selected track's current cue. Native
            // rendering is off
            // (sub-visibility=no); the caption studio draws
            // these cues, so there is no double subtitle.
            "sub-text" to MPVLib.MpvFormat.MPV_FORMAT_STRING,
            "sub-start" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
            "sub-end" to MPVLib.MpvFormat.MPV_FORMAT_DOUBLE,
        )
        props.forEach { (name, format) -> m.observeProperty(name, format) }
        m.addObserver(eventObserver)
        m.addLogObserver(logObserver)
        try {
            m.requestLogMessages("warn")
        } catch (_: Throwable) {
        }
        mpv = m
        return m
    }

    private val logObserver = object : MPVLib.LogObserver {
        override fun logMessage(prefix: String, level: Int, text: String) {
            if (level > MPVLib.MpvLogLevel.MPV_LOG_LEVEL_WARN) return
            val body = text.replace(Regex("https?://\\S+"), "").trim().take(200)
            if (body.isEmpty() || body.contains("ytdl_hook", ignoreCase = true)) {
                return
            }
            lastErrorLog = if (prefix.isBlank()) body else "[${prefix.trim()}] $body"
            Regex("HTTP error (\\d{3})\\b").find(body)?.let {
                lastHttpErrorCode = it.groupValues[1].toIntOrNull() ?: 0
                lastHttpErrorAtMs = System.currentTimeMillis()
            }
            android.util.Log.w(TAG, "mpv_log level=$level prefix=$prefix $body")
        }
    }

    private val eventObserver = object : MPVLib.EventObserver {
        override fun event(eventId: Int) {
            val gen = loadGeneration
            if (released || !active) return
            when (eventId) {
                MPVLib.MpvEvent.MPV_EVENT_START_FILE -> {
                    startFileSeen = true
                    lastErrorLog = null
                    _isBuffering.value = !userPaused
                    _playbackState.value = EnginePlaybackState.LOADING
                }
                MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                    fileLoaded = true
                    mpvExec { m ->
                        if (released || !active || gen != loadGeneration) {
                            return@mpvExec
                        }
                        val loadedDurSec = m.getPropertyDouble("duration") ?: 0.0
                        if (loadedDurSec > 0.0) {
                            _durationMs.value = (loadedDurSec * 1000.0).toLong()
                        }
                        applyPendingSeekLocked(m)
                        m.setPropertyDouble(
                            "sub-delay",
                            subtitleDelayMs / 1000.0,
                        )
                        if (speed != 1.0f) {
                            m.setPropertyDouble("speed", speed.toDouble())
                        }
                        applyVolumeLocked(m)
                        lastRequest?.let { addExternalSubsLocked(m, it) }
                        refreshTracksLocked(m)
                        // Re-apply the subtitle pick (unique
                        // label only); no pick = stays off.
                        val wantedSub = subChoiceLabel
                        if (wantedSub != null) {
                            val subs = readTracksLocked(m).second
                            val matches = subs.filter { it.label == wantedSub }
                            if (matches.size == 1 && !matches[0].selected) {
                                m.setPropertyInt("sid", matches[0].id)
                                refreshTracksLocked(m)
                            }
                        }
                        if (!readyEmitted) {
                            readyEmitted = true
                            _events.tryEmit(EngineEvent.Ready)
                        }
                        _isBuffering.value = !userPaused
                    }
                }
                MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                    // Seek landed / first frame; a pending
                    // loadfile seek below re-arms if it
                    // still must apply.
                    seekSettled = true
                    mpvExec { m ->
                        if (released || !active || gen != loadGeneration) {
                            return@mpvExec
                        }
                        if (pendingSeekMs >= 0L) {
                            val applied = applyPendingSeekLocked(m)
                            if (applied) {
                                _isBuffering.value = !userPaused
                                return@mpvExec
                            }
                        }
                        val stillCaching =
                            m.getPropertyBoolean("paused-for-cache") == true
                        val durSec = m.getPropertyDouble("duration") ?: 0.0
                        if (durSec > 0.0) {
                            _durationMs.value = (durSec * 1000.0).toLong()
                        }
                        refreshTracksLocked(m)
                        val first = !firstFrameRendered
                        firstFrameRendered = true
                        // The "pause" property may never change
                        // across loadfile (already false), so its
                        // observer alone left isPlaying stuck
                        // false while actually playing.
                        _isPlaying.value = !userPaused &&
                            m.getPropertyBoolean("pause") != true
                        _isBuffering.value = stillCaching && !userPaused
                        _playbackState.value = EnginePlaybackState.READY
                        if (first) {
                            com.netvio.core.logs.NetvioLog.playerEvent("MPV first frame")
                            _events.tryEmit(EngineEvent.FirstFrame)
                        }
                        applyLivePreferencesLocked(m)
                    }
                }
            }
        }

        override fun eventEndFile(reason: Int, error: Int) {
            val gen = loadGeneration
            if (released || !active) return
            if (reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_STOP) return
            val failed = reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_ERROR
            if (!startFileSeen) {
                // Stale-end guard: no START_FILE for the
                // new link yet, so this end is the old
                // file's. Only fail if nothing starts.
                handler.postDelayed({
                    if (!released && gen == loadGeneration && active &&
                        !startFileSeen && !readyEmitted
                    ) {
                        failPlayback("Playback failed to start")
                    }
                }, 10_000L)
                return
            }
            if (failed) {
                val message = lastErrorLog ?: "Playback error ($error)"
                failPlayback(message)
                return
            }
            mpvExec { m ->
                val eof = m.getPropertyBoolean("eof-reached") == true
                if (eof || reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_EOF) {
                    _playbackState.value = EnginePlaybackState.ENDED
                    _isPlaying.value = false
                    _isBuffering.value = false
                    _events.tryEmit(EngineEvent.Ended)
                }
            }
        }

        override fun eventProperty(property: String) {}

        override fun eventProperty(property: String, value: Long) {
            if (released || !active) return
            if (property == "track-list/count" && fileLoaded) {
                refreshTracks()
                return
            }
            if (property == "cache-buffering-state") {
                if (value >= 100L && _isBuffering.value && !userPaused) {
                    _isBuffering.value = false
                }
                return
            }
            when (property) {
                "dwidth" -> displayW = value.toInt()
                "dheight" -> displayH = value.toInt()
                "video-params/rotate" -> videoRotation = value.toInt()
                else -> return
            }
            if (displayW > 0 && displayH > 0) {
                _videoSize.value =
                    EngineVideoSize(displayW, displayH, videoRotation)
            }
        }

        override fun eventProperty(property: String, value: Double) {
            if (released || !active) return
            when (property) {
                "time-pos" -> if (value >= 0.0 && fileLoaded) {
                    if (value > lastTimePosSec && !userPaused &&
                        _playbackState.value != EnginePlaybackState.ENDED
                    ) {
                        _isPlaying.value = true
                    }
                    lastTimePosSec = value
                    onTimePos((value * 1000.0).toLong())
                }
                // Only the loaded file's duration counts; a
                // late event from the previous source would
                // mismatch every seek computation.
                "duration" -> if (value > 0.0 && fileLoaded) {
                    _durationMs.value = (value * 1000.0).toLong()
                    if (_positionMs.value > _durationMs.value) {
                        _positionMs.value = _durationMs.value
                    }
                }
                "demuxer-cache-time" -> if (value > 0.0) {
                    _bufferedMs.value = (value * 1000.0).toLong()
                }
                "container-fps" -> if (value in 10.0..120.0 &&
                    abs(value - videoFps) > 0.5
                ) {
                    videoFps = value
                }
                "sub-start", "sub-end" -> refreshCues()
            }
        }

        override fun eventProperty(property: String, value: Boolean) {
            if (released || !active) return
            when (property) {
                "pause" -> {
                    _isPlaying.value = !value && fileLoaded &&
                        _playbackState.value != EnginePlaybackState.ENDED
                }
                "seeking" -> if (!value && fileLoaded) {
                    seekSettled = true
                    if (!userPaused) {
                        mpvExec { m ->
                            if (m.getPropertyBoolean("paused-for-cache") != true) {
                                _isBuffering.value = false
                            }
                        }
                    }
                }
                "paused-for-cache" -> {
                    // Paused (incl. paused seek) is not
                    // buffering.
                    _isBuffering.value = value && !userPaused
                }
                "eof-reached" -> if (value && fileLoaded) {
                    _playbackState.value = EnginePlaybackState.ENDED
                    _isPlaying.value = false
                    _isBuffering.value = false
                }
            }
        }

        override fun eventProperty(property: String, value: String) {
            if (released || !active) return
            when (property) {
                "sub-text" -> refreshCues()
                "hwdec-current" -> {
                    if (hwdecCurrent != value) {
                        com.netvio.core.logs.NetvioLog.playerEvent("MPV decoder $value")
                    }
                    hwdecCurrent = value
                    _activeDecoderName.value =
                        value.takeIf { it.isNotBlank() }
                }
            }
        }
    }

    private fun failPlayback(message: String) {
        com.netvio.core.logs.NetvioLog.playerError("MPV error http=$lastHttpErrorCode $message")
        _error.value = message
        _playbackState.value = EnginePlaybackState.ERROR
        _isPlaying.value = false
        _isBuffering.value = false
        _events.tryEmit(EngineEvent.Error(message, lastHttpErrorCode))
    }

    private fun refreshCues() {
        if (!fileLoaded) {
            _cues.value = emptyList()
            return
        }
        mpvExec { m ->
            val text = m.getPropertyString("sub-text").orEmpty().trim()
            if (text.isEmpty()) {
                _cues.value = emptyList()
            } else {
                val startSec = m.getPropertyDouble("sub-start") ?: -1.0
                val endSec = m.getPropertyDouble("sub-end") ?: -1.0
                _cues.value = listOf(
                    EngineCue(
                        text = text,
                        startMs = if (startSec >= 0.0) {
                            (startSec * 1000.0).toLong()
                        } else {
                            -1L
                        },
                        endMs = if (endSec >= 0.0) {
                            (endSec * 1000.0).toLong()
                        } else {
                            -1L
                        },
                    ),
                )
            }
        }
    }

    // Position guard chain: stale readings and the
    // seek-failure end jump must never become the
    // remembered position.
    private fun onTimePos(rawPosMs: Long) {
        val durationMs = _durationMs.value
        // Position past the known duration by more than EOF
        // slack is a stale/mismatched reading (old file,
        // wrong cut): never let it become the position.
        if (durationMs > 0L && rawPosMs > durationMs + 5_000L) return
        val newPosMs = if (durationMs > 0L) {
            rawPosMs.coerceAtMost(durationMs)
        } else {
            rawPosMs
        }
        val nowMs = System.currentTimeMillis()
        // A failed-seek end jump must reach the recovery
        // guard below, not be swallowed as a stale event.
        val endJumpSuspect = durationMs > 60_000L &&
            newPosMs >= durationMs - 2_000L &&
            lastUserSeekTargetMs in 0 until durationMs - 30_000L &&
            lastHttpErrorAtMs >= lastUserSeekAtMs
        val pendingTarget = seekPendingTargetMs
        if (pendingTarget >= 0L && !endJumpSuspect) {
            val movedToward = (pendingTarget > seekPendingFromMs &&
                newPosMs > seekPendingFromMs) ||
                (pendingTarget < seekPendingFromMs &&
                    newPosMs < seekPendingFromMs)
            val landed = abs(newPosMs - pendingTarget) <= 2_000L ||
                (pendingTarget > seekPendingFromMs && newPosMs > pendingTarget) ||
                (pendingTarget < seekPendingFromMs && newPosMs < pendingTarget) ||
                (seekSettled && movedToward)
            if (landed || nowMs - seekPendingAtMs > 20_000L) {
                seekPendingTargetMs = -1L
                seekSettled = false
            } else if (abs(newPosMs - pendingTarget) > 2_000L) {
                return
            }
        }
        // A big backward jump with no user seek is a stale
        // artifact; ignore it, real position keeps arriving.
        if (_positionMs.value - newPosMs > 15_000L &&
            nowMs - lastUserSeekAtMs > 10_000L &&
            nowMs - playbackStartedAtMs > 10_000L
        ) {
            return
        }
        // Seek range request failed (HTTP 429): mpv reported
        // the seek target, then position jumped straight to
        // duration with no END_FILE. Reload the same source
        // at the seek target instead of accepting end
        // (bounded by the recovery streak cap).
        val seekEndJump = durationMs > 60_000L &&
            newPosMs >= durationMs - 2_000L &&
            lastUserSeekTargetMs in 0 until durationMs - 30_000L &&
            nowMs - lastUserSeekAtMs in 0..15_000L &&
            lastHttpErrorAtMs >= lastUserSeekAtMs
        if (seekEndJump) {
            val targetMs = lastUserSeekTargetMs
            _positionMs.value = targetMs
            if (seekRecoveryForSeekAtMs == lastUserSeekAtMs) return
            seekRecoveryForSeekAtMs = lastUserSeekAtMs
            if (seekRecoveryStreak >= 3) return
            seekRecoveryStreak++
            val gen = loadGeneration
            // 429 backoff grows per consecutive rate-limited
            // seek (3s/6s/12s cap) so the reload lands after
            // the host window instead of inside it again.
            val delayMs = if (lastHttpErrorCode == 429) {
                if (nowMs - seek429LastAtMs > 60_000L) seek429Streak = 0
                seek429LastAtMs = nowMs
                seek429Streak++
                min(12_000L, 3_000L shl (seek429Streak - 1).coerceAtMost(2))
            } else {
                400L
            }
            handler.postDelayed({
                if (!released && gen == loadGeneration &&
                    seekRecoveryForSeekAtMs == lastUserSeekAtMs
                ) {
                    _isBuffering.value = !userPaused
                    lastRequest?.let { req ->
                        loadInternal(
                            req.copy(startMs = targetMs),
                            seekRecoveryReload = true,
                        )
                    }
                }
            }, delayMs)
            return
        }
        _positionMs.value = newPosMs
        // Playback moved well past the recovered target:
        // the seek chain is healthy again.
        if (seekRecoveryStreak > 0 &&
            lastUserSeekTargetMs >= 0L &&
            newPosMs > lastUserSeekTargetMs + 30_000L
        ) {
            seekRecoveryStreak = 0
        }
    }

    override fun load(request: EngineLoadRequest) {
        com.netvio.core.logs.NetvioLog.playerEvent(
            "MPV load host=${com.netvio.core.logs.NetvioLog.hostOf(request.url)} startMs=${request.startMs} live=${request.isLive}"
        )
        loadInternal(request, seekRecoveryReload = false)
    }

    private fun loadInternal(
        request: EngineLoadRequest,
        seekRecoveryReload: Boolean,
    ) {
        if (released) return
        // Arm the seek-failure recovery guard for the
        // loadfile start seek (resume, source/episode
        // switch, reconnect). A recovery reload keeps the
        // streak so the cap bounds the chain; any fresh
        // load resets it.
        if (!seekRecoveryReload) seekRecoveryStreak = 0
        lastUserSeekAtMs = System.currentTimeMillis()
        lastUserSeekTargetMs = if (request.startMs > 2_000L) {
            request.startMs
        } else {
            -1L
        }
        seekPendingFromMs = 0L
        seekPendingTargetMs = if (request.startMs > 0L) request.startMs else -1L
        seekPendingAtMs = lastUserSeekAtMs
        seekSettled = false
        playbackStartedAtMs = lastUserSeekAtMs
        loadGeneration++
        active = true
        fileLoaded = false
        startFileSeen = false
        firstFrameRendered = false
        readyEmitted = false
        pendingSeekMs = if (request.startMs > 0L) request.startMs else -1L
        startTimeApplied = false
        hwdecCurrent = null
        _activeDecoderName.value = null
        qualityAuto = true
        userPaused = !request.playWhenReady
        lastRequest = request
        pendingRequest = request
        _error.value = null
        _cues.value = emptyList()
        // A new load must not inherit the previous source's
        // duration/tracks/video size (stale duration on a
        // black/failed load).
        _durationMs.value = 0L
        _tracks.value = emptyList()
        _videoSize.value = null
        displayW = 0
        displayH = 0
        _positionMs.value = max(0L, request.startMs)
        _bufferedMs.value = 0L
        _isBuffering.value = !userPaused
        _playbackState.value = EnginePlaybackState.LOADING
        val view = surfaceView
        val surface = view?.holder?.surface
        if (view != null && surface?.isValid == true) {
            val (rw, rh) = renderSize(view.width, view.height)
            attachSurfaceAndLoad(surface, rw, rh)
        }
        // If the surface is not ready yet, surfaceCreated
        // attaches and loads the pending request.
    }

    // Runs inside mpvExecutor only. Header rule: User-Agent
    // and Referer split to their native mpv properties (so
    // curl and lavf/dash/hls sub-requests all forward
    // them); the rest go sorted into http-header-fields.
    // Localhost sources get no forwarded headers at all.
    private fun applyHeadersLocked(m: MPVLib, request: EngineLoadRequest) {
        val url = request.url
        val isLocal = url.startsWith("http://127.0.0.1:") ||
            url.startsWith("http://127.0.0.1/") ||
            url.startsWith("http://localhost:") ||
            url.startsWith("http://localhost/")
        if (isLocal) {
            m.setPropertyString(
                "user-agent",
                request.userAgent ?: EngineDefaults.DEFAULT_UA,
            )
            m.setPropertyString("referrer", "")
            m.setPropertyString("http-header-fields", "")
            return
        }
        var ua: String? = request.userAgent
        var ref: String? = null
        val other = LinkedHashMap<String, String>()
        request.headers.forEach { (rawKey, rawValue) ->
            val key = rawKey.replace("\r", "").replace("\n", "").trim()
            val value = rawValue.replace("\r", "").replace("\n", "").trim()
            if (key.isEmpty() || value.isEmpty()) return@forEach
            when {
                key.equals("User-Agent", ignoreCase = true) -> {
                    if (ua == null) ua = value
                }
                key.equals("Referer", ignoreCase = true) -> ref = value
                else -> other[key] = value
            }
        }
        m.setPropertyString("user-agent", ua ?: EngineDefaults.DEFAULT_UA)
        m.setPropertyString("referrer", ref ?: "")
        val fields = other.entries
            .sortedWith(compareBy({ it.key.lowercase(Locale.ROOT) }, { it.value }))
            .joinToString(",") { (key, value) ->
                "$key: $value".replace("\\", "\\\\").replace(",", "\\,")
            }
        m.setPropertyString("http-header-fields", fields)
    }

    private fun attachSurfaceAndLoad(surface: Surface, w: Int, h: Int) {
        if (released) return
        val gen = loadGeneration
        try {
            mpvExecutor.execute {
                if (released || !active || gen != loadGeneration) return@execute
                try {
                    val m = ensureMpvLocked()
                    // The surface captured at call time can be
                    // dead by the time this runs; fall back to
                    // the holder's current surface so a pending
                    // load is never silently stranded.
                    val liveSurface = if (surface.isValid) {
                        surface
                    } else {
                        surfaceView?.holder?.surface
                    }
                    if (!surfaceAttached && liveSurface?.isValid == true) {
                        m.attachSurface(liveSurface)
                        surfaceAttached = true
                        m.setPropertyString("force-window", "yes")
                        m.setPropertyString("vo", mpvVo)
                        appliedVo = mpvVo
                    } else if (!surfaceAttached) {
                        android.util.Log.w(
                            TAG,
                            "Surface not valid yet; pending load " +
                                "kept for surfaceCreated"
                        )
                    }
                    if (surfaceAttached) {
                        if (w > 0 && h > 0 && lastSurfaceSize != "${w}x${h}") {
                            lastSurfaceSize = "${w}x${h}"
                            m.setPropertyString("android-surface-size", lastSurfaceSize)
                        }
                        val request = pendingRequest
                        if (request != null) {
                            pendingRequest = null
                            val u = request.url
                            // Decoder-switch VO change lands here,
                            // in the same task as loadfile, never
                            // as a VO reconfig on the playing file.
                            if (appliedVo != mpvVo) {
                                m.setPropertyString("vo", mpvVo)
                                appliedVo = mpvVo
                            }
                            m.setPropertyString(
                                "hwdec",
                                hwdecForMode(decoderMode, mpvVo),
                            )
                            m.setPropertyBoolean("pause", userPaused)
                            applyVolumeLocked(m)
                            // Any remembered position counts,
                            // including 0-2s.
                            val startSec = if (pendingSeekMs > 0L) {
                                pendingSeekMs / 1000.0
                            } else {
                                0.0
                            }
                            startTimeApplied = startSec > 0.0
                            if (startSec > 0.0) {
                                val startOption = String.format(
                                    Locale.US,
                                    "start=+%.3f",
                                    startSec,
                                )
                                m.command(
                                    arrayOf(
                                        "loadfile",
                                        u.toMpvSource(),
                                        "replace",
                                        "-1",
                                        startOption,
                                    ),
                                )
                            } else {
                                m.command(
                                    arrayOf("loadfile", u.toMpvSource(), "replace"),
                                )
                            }
                            m.setPropertyBoolean("pause", userPaused)
                            applyAspectLocked(m)
                        } else {
                            // Surface recreated by rotation:
                            // rebind VO and undo the
                            // surfaceDestroyed pause, else
                            // landscape stays frozen/black.
                            m.setPropertyString("vo", mpvVo)
                            appliedVo = mpvVo
                            m.setPropertyBoolean("pause", userPaused)
                        }
                    }
                } catch (t: Throwable) {
                    android.util.Log.e(TAG, "MPV init/play failed", t)
                    failPlayback(t.message ?: t.javaClass.simpleName)
                }
            }
        } catch (_: Throwable) {
        }
    }

    // True when a seek command was sent. Already-at-target
    // only inside a bounded window around the target: a
    // position far past it is a different (stale) position.
    private fun applyPendingSeekLocked(m: MPVLib): Boolean {
        if (pendingSeekMs < 0L) return false
        val target = pendingSeekMs
        pendingSeekMs = -1L
        val curMs = ((m.getPropertyDouble("time-pos") ?: 0.0) * 1000.0).toLong()
        val alreadyAtTarget = (startTimeApplied || target == 0L) &&
            curMs in (target - 3_000L).coerceAtLeast(0L)..(target + 3_000L)
        if (alreadyAtTarget) {
            seekPendingTargetMs = -1L
            _positionMs.value = curMs
            return false
        }
        seekPendingFromMs = curMs
        seekPendingTargetMs = target
        seekPendingAtMs = System.currentTimeMillis()
        seekSettled = false
        _positionMs.value = target
        m.command(arrayOf("seek", (target / 1000.0).toString(), "absolute"))
        return true
    }

    private fun readTracksLocked(
        m: MPVLib,
    ): Pair<List<MpvTrackChoice>, List<MpvTrackChoice>> {
        val count = m.getPropertyInt("track-list/count") ?: 0
        val audio = mutableListOf<MpvTrackChoice>()
        val subs = mutableListOf<MpvTrackChoice>()
        for (i in 0 until count) {
            val type = m.getPropertyString("track-list/$i/type").orEmpty()
            if (type != "audio" && type != "sub") continue
            val id = m.getPropertyInt("track-list/$i/id") ?: continue
            val selected = m.getPropertyBoolean("track-list/$i/selected") ?: false
            val title = m.getPropertyString("track-list/$i/title").orEmpty()
            val lang = m.getPropertyString("track-list/$i/lang").orEmpty().uppercase()
            val label = when {
                title.isNotBlank() && lang.isNotBlank() -> "$title ($lang)"
                title.isNotBlank() -> title
                lang.isNotBlank() -> lang
                type == "audio" -> "Track $id"
                else -> "Subtitle $id"
            }
            val channels = if (type == "audio") {
                m.getPropertyInt("track-list/$i/demux-channel-count") ?: 0
            } else {
                0
            }
            when (type) {
                "audio" -> audio.add(
                    MpvTrackChoice(id, label, selected, 0, lang, title, channels),
                )
                "sub" -> subs.add(MpvTrackChoice(id, label, selected, 0, lang, title))
            }
        }
        // Duplicate labels get their track id appended so
        // panel rows and the manual-pick label match stay
        // unambiguous (same rule as Exo).
        fun disambiguate(
            choices: List<MpvTrackChoice>,
        ): List<MpvTrackChoice> {
            val counts = choices.groupingBy { it.label }.eachCount()
            return choices.map { c ->
                if ((counts[c.label] ?: 0) > 1) {
                    c.copy(label = "${c.label} · #${c.id}")
                } else {
                    c
                }
            }
        }
        return disambiguate(audio) to disambiguate(subs)
    }

    // Manual audio pick sticks across loads; with no pick,
    // Hindi auto-selects (lang tag first, then title, more
    // channels first) -- same rule as Exo. With neither,
    // the plain MPV default selection stands.
    private fun applyAudioChoiceLocked(
        m: MPVLib,
        audio: List<MpvTrackChoice>,
    ): List<MpvTrackChoice> {
        val wanted = audioChoiceLabel
        val pick = if (wanted != null) {
            audio.filter { it.label == wanted }.singleOrNull()
                ?: return audio
        } else {
            fun hindiScore(t: MpvTrackChoice): Int = when {
                t.lang.lowercase(Locale.ROOT) in
                    setOf("hi", "hin", "hindi") -> 2
                Regex("(?i)\\b(hindi|hin)\\b")
                    .containsMatchIn(t.title) -> 1
                else -> 0
            }
            audio.filter { hindiScore(it) > 0 }
                .sortedWith(
                    compareByDescending<MpvTrackChoice> { hindiScore(it) }
                        .thenByDescending { it.channels },
                )
                .firstOrNull() ?: return audio
        }
        if (audio.any { it.id == pick.id && it.selected }) return audio
        m.setPropertyInt("aid", pick.id)
        return audio.map { it.copy(selected = it.id == pick.id) }
    }

    // HLS/DASH variants surface as separate video tracks
    // in mpv; more than one distinct height means the
    // stream really offers a quality choice.
    private fun readVideoTracksLocked(
        m: MPVLib,
    ): Pair<List<MpvTrackChoice>, Boolean> {
        val count = m.getPropertyInt("track-list/count") ?: 0
        val video = mutableListOf<MpvTrackChoice>()
        val heightRe = Regex("(\\d{3,4})p\\b", RegexOption.IGNORE_CASE)
        for (i in 0 until count) {
            if (m.getPropertyString("track-list/$i/type") != "video") continue
            // Attached-picture tracks have no demux size;
            // reading it spams property-unavailable errors.
            if (m.getPropertyBoolean("track-list/$i/image") == true) continue
            val id = m.getPropertyInt("track-list/$i/id") ?: continue
            val selected = m.getPropertyBoolean("track-list/$i/selected") ?: false
            var h = m.getPropertyInt("track-list/$i/demux-h") ?: 0
            val w = m.getPropertyInt("track-list/$i/demux-w") ?: 0
            if (h <= 0) {
                val title = m.getPropertyString("track-list/$i/title").orEmpty()
                h = heightRe.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            }
            if (h <= 0) continue
            video.add(
                MpvTrackChoice(id, "${h}p", selected, h, width = w),
            )
        }
        val auto = m.getPropertyString("vid")?.lowercase() == "auto"
        return video to auto
    }

    // External subtitles: added cached (not selected),
    // then they show in the subtitle panel like embedded
    // tracks. Max 20, http(s) only, deduped by URL.
    private fun addExternalSubsLocked(m: MPVLib, request: EngineLoadRequest) {
        val seen = HashSet<String>()
        var added = 0
        for (sub in request.externalSubtitles) {
            if (added >= 20) break
            val url = sub.url.trim()
            if (!(url.startsWith("http://") || url.startsWith("https://"))) {
                continue
            }
            if (!seen.add(url)) continue
            val lang = sub.label.ifBlank { sub.language }.ifBlank { "Subtitle" }
            m.command(arrayOf("sub-add", url, "cached", lang, lang))
            added++
        }
    }

    // Runs inside mpvExecutor only: read tracks, apply the
    // manual audio/subtitle picks, then publish. Track
    // selection otherwise stays at the plain MPV default.
    private fun refreshTracksLocked(m: MPVLib) {
        var tracks = readTracksLocked(m)
        tracks = applyAudioChoiceLocked(m, tracks.first) to tracks.second
        val video = readVideoTracksLocked(m)
        qualityAuto = video.second
        val wantedSub = subChoiceLabel
        if (wantedSub != null && tracks.second.none { it.selected }) {
            val matches = tracks.second.filter { it.label == wantedSub }
            if (matches.size == 1) {
                m.setPropertyInt("sid", matches[0].id)
                tracks = tracks.first to tracks.second.map {
                    it.copy(selected = it.id == matches[0].id)
                }
            }
        }
        _tracks.value =
            tracks.first.map {
                EngineTrack(
                    id = "audio:${it.id}",
                    label = it.label,
                    language = it.lang.ifBlank { null },
                    kind = TrackKind.AUDIO,
                    selected = it.selected,
                )
            } + tracks.second.map {
                EngineTrack(
                    id = "sub:${it.id}",
                    label = it.label,
                    language = it.lang.ifBlank { null },
                    kind = TrackKind.SUBTITLE,
                    selected = it.selected,
                )
            } + video.first.map {
                EngineTrack(
                    id = "video:${it.id}",
                    label = it.label,
                    kind = TrackKind.VIDEO,
                    selected = it.selected,
                    width = it.width.takeIf { w -> w > 0 },
                    height = it.height.takeIf { h -> h > 0 },
                )
            }
        applyVolumeLocked(m)
    }

    private fun refreshTracks() {
        if (!active) return
        mpvExec { m -> refreshTracksLocked(m) }
    }

    private fun sendSurfaceSize(w: Int, h: Int): Boolean {
        val size = "${w}x${h}"
        if (size == lastSurfaceSize) return false
        lastSurfaceSize = size
        mpvExec { it.setPropertyString("android-surface-size", size) }
        return true
    }

    private fun applyAspectLocked(m: MPVLib) {
        if (mpvVo == "mediacodec_embed") {
            // Keep mediacodec_embed at clean baseline fit;
            // the UI view transform handles all modes at 0
            // extra RAM.
            m.setPropertyString("video-aspect-override", "no")
            m.setPropertyDouble("panscan", 0.0)
            m.setPropertyString("keepaspect", "yes")
            return
        }
        when (aspectMode) {
            AspectModes.FILL -> {
                m.setPropertyString("video-aspect-override", "no")
                m.setPropertyDouble("panscan", 1.0)
                m.setPropertyString("keepaspect", "yes")
            }
            AspectModes.STRETCH -> {
                m.setPropertyString("video-aspect-override", "no")
                m.setPropertyDouble("panscan", 0.0)
                m.setPropertyString("keepaspect", "no")
            }
            AspectModes.RATIO_16_9 -> {
                m.setPropertyString("video-aspect-override", "16:9")
                m.setPropertyDouble("panscan", 0.0)
                m.setPropertyString("keepaspect", "yes")
            }
            AspectModes.RATIO_4_3 -> {
                m.setPropertyString("video-aspect-override", "4:3")
                m.setPropertyDouble("panscan", 0.0)
                m.setPropertyString("keepaspect", "yes")
            }
            else -> {
                m.setPropertyString("video-aspect-override", "no")
                m.setPropertyDouble("panscan", 0.0)
                m.setPropertyString("keepaspect", "yes")
            }
        }
    }

    private fun applyAspect() {
        if (!active) return
        mpvExec { m -> applyAspectLocked(m) }
    }

    private fun applyVolumeLocked(m: MPVLib) {
        // Interface volume 0..1 scales the plain MPV
        // default level (100), times the DSP gain.
        val gain = Math.pow(10.0, dspGainDb() / 20.0)
        m.setPropertyDouble(
            "volume",
            100.0 * volume01.toDouble() * gain,
        )
        m.setPropertyBoolean("mute", muted || volume01 <= 0f)
    }

    // Dialogue boost / Night DRC / default lift gain.
    // The bundled libmpv's libavfilter is minimal
    // (abuffer/aresample only: no equalizer, acompressor
    // or alimiter), and the af property rejects string
    // writes, so an af filter chain cannot run here at
    // all -- phone log proved the write failing. The
    // gain part therefore rides the volume property;
    // EQ shape, compression and limiting are Exo-only
    // until a full-ffmpeg libmpv is bundled. Gains match
    // the Exo makeup values, capped at +12 dB total.
    private fun dspGainDb(): Double {
        if (audioPassthrough) return 0.0
        val makeup = when (dspBoostLevel) {
            1 -> 6.0
            2 -> 9.0
            3 -> 12.0
            else -> 0.0
        }
        return when {
            makeup > 0 && dspNightMode ->
                min(12.0, makeup + 6.0)
            makeup > 0 -> makeup
            dspNightMode -> 11.0
            else -> 5.0
        }
    }

    private fun applyLivePreferencesLocked(m: MPVLib) {
        m.setPropertyDouble("speed", speed.toDouble())
        applyVolumeLocked(m)
        m.setPropertyBoolean("pause", userPaused)
        applyAspectLocked(m)
    }

    override fun play() {
        com.netvio.core.logs.NetvioLog.playerEvent("MPV play pos=${_positionMs.value}")
        userPaused = false
        if (active) {
            mpvExec { it.setPropertyBoolean("pause", false) }
        }
    }

    override fun pause() {
        com.netvio.core.logs.NetvioLog.playerEvent("MPV pause pos=${_positionMs.value}")
        userPaused = true
        _isPlaying.value = false
        _isBuffering.value = false
        if (active) {
            mpvExec { it.setPropertyBoolean("pause", true) }
        }
    }

    // Plain engine seek at MPV defaults. No keyframe
    // flag, no coalescing on the MPV side; the
    // seek-failure recovery above is the only guard. A
    // paused seek stays paused; seeking back from ENDED
    // resumes.
    override fun seekTo(ms: Long) {
        val durationMs = _durationMs.value
        val targetMs = if (durationMs > 1_000L) {
            ms.coerceIn(0L, durationMs - 1_000L)
        } else if (durationMs > 0L) {
            ms.coerceIn(0L, durationMs)
        } else {
            max(0L, ms)
        }
        com.netvio.core.logs.NetvioLog.playerEvent("MPV seek to $targetMs")
        seekRecoveryStreak = 0
        lastUserSeekAtMs = System.currentTimeMillis()
        lastUserSeekTargetMs = targetMs
        seekPendingFromMs = _positionMs.value
        seekPendingTargetMs = targetMs
        seekPendingAtMs = lastUserSeekAtMs
        seekSettled = false
        _positionMs.value = targetMs
        val wasEnded = _playbackState.value == EnginePlaybackState.ENDED
        if (active && fileLoaded) {
            val seekSec = (targetMs / 1000.0).toString()
            mpvExec { m ->
                m.command(arrayOf("seek", seekSec, "absolute"))
                if (wasEnded && (durationMs <= 0L || targetMs < durationMs)) {
                    userPaused = false
                    m.setPropertyBoolean("pause", false)
                }
            }
            if (wasEnded) _playbackState.value = EnginePlaybackState.READY
        } else {
            pendingSeekMs = targetMs
        }
    }

    override fun setSpeed(speed: Float) {
        this.speed = speed.coerceIn(0.25f, 3.0f)
        if (active) {
            val sp = this.speed
            mpvExec { it.setPropertyDouble("speed", sp.toDouble()) }
        }
    }

    override fun setVolume(volume: Float) {
        volume01 = volume.coerceIn(0f, 1f)
        if (active) mpvExec { m -> applyVolumeLocked(m) }
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        if (active) mpvExec { m -> applyVolumeLocked(m) }
    }

    override fun selectTrack(trackId: String) {
        if (trackId == "audio:auto") {
            selectAudioTrack(null)
            return
        }
        if (!active) return
        if (trackId == "video:auto") {
            qualityAuto = true
            mpvExec { m ->
                m.setPropertyString("vid", "auto")
                refreshTracksLocked(m)
            }
            return
        }
        val parts = trackId.split(":")
        if (parts.size != 2) return
        val id = parts[1].toIntOrNull() ?: return
        val label = _tracks.value.firstOrNull { it.id == trackId }?.label
        when (parts[0]) {
            "audio" -> {
                audioChoiceLabel = label
                mpvExec { m ->
                    m.setPropertyInt("aid", id)
                    refreshTracksLocked(m)
                }
            }
            "sub" -> {
                subChoiceLabel = label
                mpvExec { m ->
                    m.setPropertyInt("sid", id)
                    refreshTracksLocked(m)
                }
            }
            "video" -> {
                qualityAuto = false
                mpvExec { m ->
                    m.setPropertyInt("vid", id)
                    refreshTracksLocked(m)
                }
            }
        }
    }

    override fun disableSubtitles() {
        subChoiceLabel = null
        _cues.value = emptyList()
        if (active) {
            mpvExec { m ->
                m.setPropertyString("sid", "no")
                refreshTracksLocked(m)
            }
        }
    }

    // Audio Auto reset: clear the manual pick and return
    // aid to auto, then re-run the default choice (Hindi
    // auto-pick in refreshTracksLocked).
    override fun selectAudioTrack(trackId: String?) {
        if (trackId != null) {
            selectTrack(trackId)
            return
        }
        audioChoiceLabel = null
        if (active) {
            mpvExec { m ->
                m.setPropertyString("aid", "auto")
                refreshTracksLocked(m)
            }
        }
    }

    override fun setSubtitleDelayMs(delayMs: Long) {
        subtitleDelayMs = delayMs.coerceIn(-30_000L, 30_000L)
        if (active) {
            val sec = subtitleDelayMs / 1000.0
            mpvExec { it.setPropertyDouble("sub-delay", sec) }
        }
    }

    override fun setDecoderMode(mode: String) {
        val normalized = DecoderModes.normalize(mode)
        if (normalized == decoderMode && mpv != null) return
        val prevVo = mpvVo
        val prevMode = decoderMode
        decoderMode = normalized
        if (mpv == null) {
            // Applied at init; nothing native exists yet.
            mpvVo = voForMode(normalized)
            return
        }
        val nextVo = voForMode(normalized)
        val nextHwdec = hwdecForMode(normalized, nextVo)
        mpvVo = nextVo
        if (!active) {
            mpvExec { m ->
                runCatching {
                    m.setPropertyString("vo", nextVo)
                    appliedVo = nextVo
                }
                runCatching { m.setPropertyString("hwdec", nextHwdec) }
            }
            return
        }
        // A hwdec property change alone does not switch
        // the running decoder; mpv only applies it on the
        // next file/VO reconfig. Reload at the same
        // position whenever vo or hwdec value changes so
        // the pick takes effect immediately.
        val prevHwdec = hwdecForMode(
            DecoderModes.normalize(
                when (prevVo) {
                    "mediacodec_embed" -> DecoderModes.HW_PLUS
                    else -> prevMode
                }
            ),
            prevVo,
        )
        if (nextVo != prevVo || nextHwdec != prevHwdec) {
            val pos = _positionMs.value
            // No vo/hwdec write here: reconfiguring VO on the
            // playing file then reloading is a native-crash
            // suspect. The reload's load task applies vo (when
            // changed) + hwdec immediately before loadfile.
            com.netvio.core.logs.NetvioLog.playerEvent(
                "MPV decoder switch $prevMode->$normalized vo $prevVo->$nextVo pos=$pos"
            )
            lastRequest?.let { req ->
                loadInternal(
                    req.copy(
                        startMs = pos,
                        playWhenReady = !userPaused,
                    ),
                    seekRecoveryReload = false,
                )
            }
        }
    }

    override fun setAspectMode(mode: String) {
        aspectMode = AspectModes.normalize(mode)
        applyAspect()
    }

    // Memory pressure: shrink the demuxer bank hard.
    // RUNNING_CRITICAL and above only; the buffer
    // setting reapplies on change or next engine.
    override fun onTrimMemory(level: Int) {
        if (level < android.content.ComponentCallbacks2
                .TRIM_MEMORY_RUNNING_CRITICAL
        ) return
        if (mpv == null) return
        mpvExec { m ->
            m.setPropertyString("cache-secs", "60")
            m.setPropertyString("demuxer-readahead-secs", "60")
            m.setPropertyString("demuxer-max-bytes", "64MiB")
            m.setPropertyString("demuxer-max-back-bytes", "4MiB")
            com.netvio.core.logs.NetvioLog.playerEvent(
                "MPV trim shed level=$level bank=64MiB"
            )
        }
    }

    // Buffer size, live: the cache ceilings are runtime
    // properties, so a change mid-session re-sizes the
    // bank immediately.
    override fun setBufferSizeMb(sizeMb: Int) {
        bufferSizeMb = sizeMb.coerceIn(16, 100)
        if (mpv == null) return
        val scale = bufferSizeMb / 50f
        mpvExec { m ->
            m.setPropertyString(
                "cache-secs",
                (180 * scale).toInt().toString(),
            )
            m.setPropertyString(
                "demuxer-readahead-secs",
                (180 * scale).toInt().toString(),
            )
            m.setPropertyString(
                "demuxer-max-bytes",
                "${(256 * scale).toInt()}MiB",
            )
            m.setPropertyString(
                "demuxer-max-back-bytes",
                "${(16 * scale).toInt()}MiB",
            )
        }
    }

    // Passthrough, live: audio-spdif is a runtime
    // property; clearing it returns to decoded PCM.
    // Note DSP gain forces decoding, so dialogue boost
    // / Night DRC and bitstream passthrough cannot both
    // process the same audio.
    override fun setAudioPassthrough(enabled: Boolean) {
        audioPassthrough = enabled
        if (mpv == null) return
        mpvExec { m ->
            m.setPropertyString(
                "audio-spdif",
                if (enabled) "ac3,eac3,dts,dts-hd,truehd" else "",
            )
            // Passthrough clears the DSP gain; turning
            // it off restores the current gain.
            applyAfLocked(m)
        }
    }

    // Runs inside mpvExecutor only. Applies the DSP
    // gain (see dspGainDb) and logs it to the persisted
    // player log.
    private fun applyAfLocked(m: MPVLib) {
        com.netvio.core.logs.NetvioLog.playerEvent(
            "MPV dsp gain=+${dspGainDb()}dB" +
                " boost=$dspBoostLevel night=$dspNightMode" +
                " passthrough=$audioPassthrough"
        )
        applyVolumeLocked(m)
    }

    // Dialogue boost + Night DRC, live via DSP gain;
    // both off applies the default volume lift instead.
    override fun setAudioDsp(
        dialogueBoostLevel: Int,
        nightModeDrc: Boolean,
    ) {
        dspBoostLevel = dialogueBoostLevel.coerceIn(0, 3)
        dspNightMode = nightModeDrc
        if (mpv == null) return
        mpvExec { m -> applyAfLocked(m) }
    }

    override fun release() {
        if (released) return
        released = true
        active = false
        loadGeneration++
        handler.removeCallbacksAndMessages(null)
        surfaceView?.holder?.removeCallback(surfaceCallback)
        surfaceView = null
        val hadMpv = mpv != null
        if (hadMpv) {
            try {
                mpvExecutor.execute {
                    try {
                        mpv?.setPropertyBoolean("pause", true)
                        mpv?.command(arrayOf("stop"))
                        if (surfaceAttached) {
                            surfaceAttached = false
                            try {
                                mpv?.setPropertyString("vo", "null")
                                appliedVo = "null"
                                mpv?.setPropertyString("force-window", "no")
                            } finally {
                                mpv?.detachSurface()
                            }
                        }
                        mpv?.removeObserver(eventObserver)
                        mpv?.removeLogObserver(logObserver)
                        mpv?.destroy()
                    } catch (_: Throwable) {
                    }
                    mpv = null
                    // Disk stream-cache is per-session.
                    runCatching {
                        File(ctx.cacheDir, "mpv-stream-cache")
                            .deleteRecursively()
                    }
                }
                mpvExecutor.shutdown()
                // Barrier: the queued detach/destroy must
                // finish before the caller binds the next
                // engine to the same SurfaceView, else MPV
                // can detach/destroy under Exo's surface.
                // Bounded so a stuck libmpv call cannot
                // hang the switch/exit; skipped on the mpv
                // thread itself (would only time out).
                if (Thread.currentThread().name !=
                    "NetvioLibmpv"
                ) {
                    try {
                        mpvExecutor.awaitTermination(
                            2_000L,
                            java.util.concurrent.TimeUnit
                                .MILLISECONDS,
                        )
                    } catch (_: Throwable) {
                    }
                }
            } catch (_: Throwable) {
            }
        }
        _isPlaying.value = false
        _isBuffering.value = false
        _playbackState.value = EnginePlaybackState.IDLE
    }

    private companion object {
        const val TAG = "NetvioMPV"
    }
}
