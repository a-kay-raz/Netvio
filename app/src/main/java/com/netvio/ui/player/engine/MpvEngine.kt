package com.netvio.ui.player.engine

import android.content.ComponentCallbacks2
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

// MPV engine: libmpv (dev.jdtech.mpv) with the full
// option set proven on device. Every call into libmpv is
// serialized on one executor thread so surface
// attach/detach, loadfile and property writes can never
// race each other. The executor and the libmpv instance
// are created lazily on first attach/load: constructing
// this class loads nothing native.
//
// Commands used: loadfile / seek / stop / sub-add only.
// Seeking is the plain engine seek (hr-seek=yes in the
// options); the only seek-specific logic here is the
// seek-failure recovery reload (bounded, with HTTP 429
// backoff) for a range request that fails mid-seek.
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
    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 16)
    override val events: SharedFlow<EngineEvent> = _events

    private val handler = Handler(Looper.getMainLooper())

    private val mpvExecutor by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "NetvioLibmpv").apply { isDaemon = true }
        }
    }

    @Volatile private var mpv: MPVLib? = null
    // HW+ uses zero-copy vo=mediacodec_embed; Auto/HW/SW
    // use vo=gpu for full zoom/aspect/subtitle support.
    @Volatile private var mpvVo = "gpu"
    @Volatile private var decoderMode = DecoderModes.AUTO
    @Volatile private var aspectMode = AspectModes.ORIGINAL
    @Volatile private var released = false
    @Volatile private var active = false
    @Volatile private var surfaceAttached = false
    @Volatile private var fileLoaded = false
    @Volatile private var startFileSeen = false
    @Volatile private var firstFrameRendered = false
    @Volatile private var readyEmitted = false
    // -1 = none; 0 is a real seek-to-start target.
    @Volatile private var pendingSeekMs = -1L
    @Volatile private var startTimeApplied = false
    @Volatile private var hwdecCurrent: String? = null
    @Volatile private var displayW = 0
    @Volatile private var displayH = 0
    @Volatile private var videoRotation = 0
    @Volatile private var videoFps = 0.0
    @Volatile private var capped4kLoad = -1
    @Volatile private var loadGeneration = 0
    @Volatile private var pendingRequest: EngineLoadRequest? = null
    @Volatile private var lastRequest: EngineLoadRequest? = null
    @Volatile private var lastErrorLog: String? = null
    @Volatile private var surroundBoost = false
    @Volatile private var qualityAuto = true

    // Settings wiring: buffer size scales the disk bank
    // around the proven default (50 MB = 180s/256MiB),
    // passthrough drives audio-spdif, dialogue boost +
    // Night DRC run as an mpv af filter chain. All three
    // apply live on MPV; defaults reproduce the proven
    // behaviour exactly.
    @Volatile private var bufferSizeMb = 50
    @Volatile private var audioPassthrough = false
    @Volatile private var dspBoostLevel = 0
    @Volatile private var dspNightMode = false

    @Volatile private var userPaused = false
    @Volatile private var muted = false
    @Volatile private var volume01 = 1f
    @Volatile private var speed = 1.0f

    // Subtitle choice for this engine session: null = OFF
    // (the default). Playback may never auto-show a
    // subtitle; only a panel pick sets a label, and that
    // label then sticks across loads.
    @Volatile private var subChoiceLabel: String? = null
    // Manual audio pick sticks across loads; with no pick,
    // Hindi auto-selects.
    @Volatile private var audioChoiceLabel: String? = null

    // One pending-seek guard: while a seek is pending, a
    // stale pre-seek time-pos must not revert the target.
    @Volatile private var seekPendingTargetMs = -1L
    @Volatile private var seekPendingFromMs = 0L
    @Volatile private var seekPendingAtMs = 0L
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

    @Volatile private var lastMemCheckAtMs = 0L
    @Volatile private var lastMemShedAtMs = 0L
    @Volatile private var cachedHeightCap = 0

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

    // Render size cap: the surface buffer never needs to
    // exceed 1920 on its long side.
    private fun renderSize(w: Int, h: Int): Pair<Int, Int> {
        if (w <= 0 || h <= 0) return w to h
        val scale = minOf(1f, 1920f / maxOf(w, h))
        if (scale >= 1f) return w to h
        return (w * scale).toInt().coerceAtLeast(2) to
            (h * scale).toInt().coerceAtLeast(2)
    }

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
                val (rw, rh) = renderSize(width, height)
                if (sendSurfaceSize(rw, rh)) applyAspect()
            }
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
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
        sv.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
            if (r - l != orr - ol || b - t != ob - ot) {
                val (rw, rh) = renderSize(r - l, b - t)
                if (rw > 0 && rh > 0) sv.holder.setFixedSize(rw, rh)
            }
        }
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

    // Disk stream-cache dir (MPV cache-on-disk). Deleted
    // on release and cleared stale on MPV start.
    private fun streamCacheDir(): File = File(ctx.cacheDir, "mpv-stream-cache")

    private fun voForMode(mode: String): String =
        if (mode == DecoderModes.HW_PLUS) "mediacodec_embed" else "gpu"

    private fun hwdecForMode(mode: String, vo: String): String = when {
        vo == "mediacodec_embed" -> "mediacodec"
        mode == DecoderModes.SW -> "no"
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
        // vo=gpu (GLES) + profile=fast + bilinear scalers
        // instead of libplacebo vo=gpu-next to reduce
        // GPU/FBO memory while keeping frame pacing smooth.
        // Disk stream cache: the demuxer bank lives on
        // disk, not RAM, so playback can bank 2-3 minutes
        // ahead without RAM growth. Dedicated dir so
        // release deletes exactly this cache (and a
        // kill-leftover is cleared here on the next start);
        // the shader cache in the same dir rebuilds cheaply
        // under the fast/bilinear profile.
        val cacheDir = streamCacheDir()
        try {
            cacheDir.deleteRecursively()
            cacheDir.mkdirs()
        } catch (_: Throwable) {
        }
        m.setOptionString("config-dir", ctx.filesDir.path)
        // Option name is demuxer-cache-dir: the old
        // cache-dir alias was removed in mpv 0.39 and does
        // not exist in the bundled lib, so setting it is
        // silently rejected and cache-on-disk falls back to
        // a default dir that is not writable on Android.
        val dirRc = m.setOptionString("demuxer-cache-dir", cacheDir.path)
        if (dirRc != 0) {
            android.util.Log.w(TAG, "demuxer-cache-dir rejected rc=$dirRc")
        }
        val diskRc = m.setOptionString("cache-on-disk", "yes")
        if (diskRc != 0) {
            android.util.Log.w(TAG, "cache-on-disk rejected rc=$diskRc")
        }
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
        m.setOptionString("profile", "fast")
        // Explicit cheap scalers + no peak/tone passes:
        // gfx is the biggest memory pool, and libplacebo
        // allocates an FBO per intermediate pass. Bilinear
        // everywhere, no correct/sigmoid/linear scaling
        // passes, no deband, no HDR peak detection and
        // clip tone mapping keep the pass count at the
        // minimum; SDR content is unaffected.
        m.setOptionString("scale", "bilinear")
        m.setOptionString("cscale", "bilinear")
        m.setOptionString("dscale", "bilinear")
        m.setOptionString("correct-downscaling", "no")
        m.setOptionString("sigmoid-upscaling", "no")
        m.setOptionString("linear-downscaling", "no")
        m.setOptionString("deband", "no")
        val peak = m.setOptionString("hdr-compute-peak", "no")
        if (peak != 0) android.util.Log.w(TAG, "hdr-compute-peak rejected rc=$peak")
        val tone = m.setOptionString("tone-mapping", "clip")
        if (tone != 0) android.util.Log.w(TAG, "tone-mapping rejected rc=$tone")
        // One frame in flight instead of the default three:
        // each swapchain frame is a full-screen texture
        // held in RAM/GPU memory during the memory peak.
        m.setOptionString("swapchain-depth", "1")
        // Intermediate FBOs at 8-bit: the auto format can
        // pick rgba16f, doubling every scaler FBO.
        val fbo = m.setOptionString("fbo-format", "rgba8")
        if (fbo != 0) android.util.Log.w(TAG, "fbo-format rejected rc=$fbo")
        // App overlay draws all UI; mpv OSD is never shown,
        // so its full-screen OSD texture/FBO is pure waste.
        // Subtitles are separate from OSD and unaffected.
        m.setOptionString("osd-level", "0")
        // No deinterlace/blend passes: each is another
        // intermediate FBO in the gfx pool. Progressive
        // sources and unblended subtitles lose nothing.
        m.setOptionString("deinterlace", "no")
        m.setOptionString("blend-subtitles", "no")
        m.setOptionString("vd-lavc-dr", "no")
        m.setOptionString("force-window", "no")
        m.setOptionString("idle", "yes")
        // Decoder switch: keep hwdec aligned with the
        // chosen/fallback VO.
        m.setOptionString("hwdec", hwdecForMode(decoderMode, mpvVo))
        m.setOptionString("hr-seek", "yes")
        m.setOptionString("hr-seek-framedrop", "yes")
        m.setOptionString("framedrop", "decoder+vo")
        // Decoder threads capped: 0 = one thread per core,
        // every thread buffers extra frames.
        m.setOptionString("vd-lavc-threads", "2")
        // Decoded-frame queue caps: mpv defaults hold up to
        // 50 samples / 2GiB / 10s of decoded frames between
        // decoder and VO. With mediacodec-copy every queued
        // frame is a full RAM copy, so the queue alone can
        // hold 70-150MB that no cache cap touches. 4
        // samples is plenty for display-vdrop pacing.
        val vdq = m.setOptionString("vd-queue-max-samples", "4")
        m.setOptionString("vd-queue-max-bytes", "8MiB")
        m.setOptionString("vd-queue-max-secs", "2")
        if (vdq != 0) android.util.Log.w(TAG, "vd-queue rejected rc=$vdq")
        // display-vdrop paces frames to the display
        // (drop/repeat) instead of audio-clock judder;
        // interpolation stays OFF (expensive, stutters on
        // phone GPU).
        m.setOptionString("video-sync", "display-vdrop")
        m.setOptionString("interpolation", "no")
        m.setOptionString("stream-buffer-size", "512KiB")
        m.setOptionString("audio-buffer", "0.4")
        // Resume after a stall only with ~3s banked: the
        // 1s default flickered buffering on/off every few
        // seconds on a thin bank.
        m.setOptionString("cache-pause-wait", "3")
        m.setOptionString("demuxer-seekable-cache", "yes")
        m.setOptionString("msg-level", "all=warn")
        m.setOptionString("ytdl", "no")
        m.setOptionString("tls-verify", "yes")
        if (caFile != null) {
            m.setOptionString("tls-ca-file", caFile.path)
        }
        // rtsp/udp included: without them an RTSP stream
        // could never open at all.
        m.setOptionString(
            "demuxer-lavf-o",
            "protocol_whitelist=[file,crypto,data,http,https,tcp,tls,rtsp,udp]",
        )
        m.setOptionString(
            "stream-lavf-o",
            "reconnect=1,reconnect_streamed=1,reconnect_delay_max=5",
        )
        // A dead host must fail into source fallback, not
        // hang the loading ring forever.
        m.setOptionString("network-timeout", "20")
        // HLS Auto cap: variant selection stays at/under
        // ~1080p bitrate; a manual quality pick loads that
        // variant playlist directly and is not capped.
        m.setOptionString("hls-bitrate", "10000000")
        // Disk bank: cache-on-disk puts the payload on
        // disk, so the old RAM-era caps no longer bound
        // RAM -- they only starved the buffer ahead. 180s
        // readahead target, 256MiB forward disk ceiling
        // (~3-4 min of a typical 1080p stream; fatter
        // streams bank fewer seconds), 16MiB back bank for
        // small backward seeks. Packet metadata stays in
        // RAM but is a small fraction of the payload. The
        // shed paths still shrink these ceilings under PSS
        // pressure so the bank drains gradually.
        m.setOptionString("cache", "yes")
        // Buffer-size setting scales the bank around the
        // proven default: 50 MB is exactly
        // 180s/256MiB/16MiB; 25 MB halves it, 100 MB
        // doubles it.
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
        m.setOptionString("user-agent", EngineDefaults.DEFAULT_UA)
        // Avoid upscaling bitmap subs (PGS/VobSub) to full
        // 4K/1080p textures.
        m.setOptionString("image-subs-video-resolution", "no")
        // Zoom must not move subtitle position.
        m.setOptionString("sub-use-margins", "yes")
        m.setOptionString("sub-ass-force-margins", "yes")
        m.setOptionString("sub-margin-y", "24")
        m.setOptionString("sub-margin-x", "24")
        // Auto Hindi audio: mpv prefers a Hindi track on
        // load; FILE_LOADED also picks by title for tracks
        // whose lang tag is missing/wrong.
        m.setOptionString("alang", "hi,hin,hindi")
        // Subtitles OFF by default: never auto-select.
        m.setOptionString("sid", "no")
        m.setOptionString("sub-auto", "no")
        // Full volume headroom. volume-max only caps;
        // volume=100 is the normal level and must be
        // explicit so nothing can leave playback quiet.
        m.setOptionString("volume-max", "200")
        // Codec volume: decoder-side downmix applies
        // dialnorm-style attenuation, and
        // normalize-downmix would pull the level down
        // further. Keep the native layout and let mpv
        // downmix without normalization; surround gain is
        // added once the track is known.
        m.setOptionString("ad-lavc-downmix", "no")
        m.setOptionString("audio-normalize-downmix", "no")
        m.setOptionString("volume", "100")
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
        m.init()
        // Dialogue boost / Night DRC filter chain picked
        // before init (empty = no filters, the default).
        val af = audioFilterChain()
        if (af.isNotEmpty()) {
            m.setPropertyString("af", af)
        }
        // Caption studio is the single subtitle renderer:
        // MPV must not draw the picked subtitle itself, it
        // only feeds sub-text cues to the overlay. This
        // avoids double subtitles (native + studio).
        m.setPropertyBoolean("sub-visibility", false)
        m.setPropertyBoolean("keep-open", true)
        m.setPropertyBoolean("audio-fallback-to-null", true)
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
            // Caption cue feed for the overlay/studio. With
            // sid=no (the default) these stay empty; they
            // carry the selected track's current cue once a
            // subtitle is picked. Native rendering is off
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
                    _isBuffering.value = true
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
                        _isBuffering.value = true
                    }
                }
                MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                    // Seek landed / first frame; a pending
                    // loadfile seek below re-arms if it
                    // still must apply.
                    seekPendingTargetMs = -1L
                    mpvExec { m ->
                        if (released || !active || gen != loadGeneration) {
                            return@mpvExec
                        }
                        if (pendingSeekMs >= 0L) {
                            val applied = applyPendingSeekLocked(m)
                            if (applied) {
                                _isBuffering.value = true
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
                        _isBuffering.value = stillCaching
                        _playbackState.value = EnginePlaybackState.READY
                        if (first) _events.tryEmit(EngineEvent.FirstFrame)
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
                "dheight" -> {
                    displayH = value.toInt()
                    // 4K on mediacodec-copy holds ~4x larger
                    // RAM frame copies; tighten demuxer and
                    // decoded-frame queues immediately.
                    if (displayH >= 1440 &&
                        hwdecCurrent == "mediacodec-copy" &&
                        mpvVo == "gpu" && capped4kLoad != loadGeneration
                    ) {
                        capped4kLoad = loadGeneration
                        mpvExec { m ->
                            try {
                                m.setPropertyString("demuxer-max-bytes", "128MiB")
                                m.setPropertyString("demuxer-max-back-bytes", "8MiB")
                                m.setPropertyString("vd-queue-max-samples", "1")
                                m.setPropertyString("vd-queue-max-bytes", "4MiB")
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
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
                    seekPendingTargetMs = -1L
                    if (!userPaused) {
                        mpvExec { m ->
                            if (m.getPropertyBoolean("paused-for-cache") != true) {
                                _isBuffering.value = false
                            }
                        }
                    }
                }
                "paused-for-cache" -> {
                    _isBuffering.value = value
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
                    hwdecCurrent = value
                    if (value == "no") {
                        // SW decode fallback holds ~100MB+
                        // extra native decoder RAM; tighten
                        // demuxer and decoded-frame queues.
                        mpvExec { m ->
                            try {
                                m.setPropertyString("demuxer-max-bytes", "128MiB")
                                m.setPropertyString("demuxer-max-back-bytes", "8MiB")
                                m.setPropertyString("vd-queue-max-samples", "2")
                                m.setPropertyString("vd-queue-max-bytes", "4MiB")
                            } catch (_: Throwable) {
                            }
                        }
                    } else if (value.startsWith("mediacodec")) {
                        val is4kCopy = displayH >= 1440 &&
                            value == "mediacodec-copy" && mpvVo == "gpu"
                        if (is4kCopy) capped4kLoad = loadGeneration
                        mpvExec { m ->
                            try {
                                m.setPropertyString(
                                    "demuxer-max-bytes",
                                    if (is4kCopy) "128MiB" else "256MiB",
                                )
                                m.setPropertyString(
                                    "demuxer-max-back-bytes",
                                    if (is4kCopy) "8MiB" else "16MiB",
                                )
                                m.setPropertyString(
                                    "vd-queue-max-samples",
                                    if (is4kCopy) "1" else "4",
                                )
                                m.setPropertyString(
                                    "vd-queue-max-bytes",
                                    if (is4kCopy) "4MiB" else "8MiB",
                                )
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            }
        }
    }

    private fun failPlayback(message: String) {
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
            val landed = abs(newPosMs - pendingTarget) <= 2_000L ||
                (pendingTarget > seekPendingFromMs && newPosMs > pendingTarget) ||
                (pendingTarget < seekPendingFromMs && newPosMs < pendingTarget)
            if (landed || nowMs - seekPendingAtMs > 20_000L) {
                seekPendingTargetMs = -1L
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
                    _isBuffering.value = true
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
        maybeShedMemory(nowMs)
    }

    // Memory self-shed: sample PSS on the position cadence
    // (every 5s for the first 90s, then 15s) and shrink
    // the demuxer/queue ceilings under pressure. No
    // drop-buffers: it seeks and desyncs position/audio.
    // Shrinking the ceilings lets the bank drain as
    // playback consumes it, no seek.
    private fun maybeShedMemory(nowMs: Long) {
        val intervalMs = if (nowMs - playbackStartedAtMs < 90_000L) {
            5_000L
        } else {
            15_000L
        }
        if (nowMs - lastMemCheckAtMs < intervalMs) return
        lastMemCheckAtMs = nowMs
        val pssMb = android.os.Debug.getPss() / 1024
        if (pssMb >= 260 && active && nowMs - lastMemShedAtMs >= 30_000L) {
            lastMemShedAtMs = nowMs
            val ceil = if (pssMb >= 285) "64MiB" else "128MiB"
            val back = if (pssMb >= 285) "8MiB" else "16MiB"
            val qSamples = if (pssMb >= 285) "2" else "4"
            val qBytes = if (pssMb >= 285) "4MiB" else "8MiB"
            mpvExec { m ->
                try {
                    m.setPropertyString("demuxer-max-bytes", ceil)
                    m.setPropertyString("demuxer-max-back-bytes", back)
                    m.setPropertyString("vd-queue-max-samples", qSamples)
                    m.setPropertyString("vd-queue-max-bytes", qBytes)
                } catch (_: Throwable) {
                }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        // Drop the bank at RUNNING_LOW, not CRITICAL:
        // waiting for critical is waiting too long.
        // Re-buffer beats process death. Ceiling shrink,
        // not drop-buffers (its seek reset position and
        // desynced audio).
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && active && mpv != null) {
            mpvExec { m ->
                try {
                    m.setPropertyString("demuxer-max-bytes", "128MiB")
                    m.setPropertyString("demuxer-max-back-bytes", "16MiB")
                } catch (_: Throwable) {
                }
            }
        }
    }

    override fun load(request: EngineLoadRequest) {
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
        qualityAuto = true
        userPaused = !request.playWhenReady
        lastRequest = request
        pendingRequest = request
        _error.value = null
        _cues.value = emptyList()
        _positionMs.value = max(0L, request.startMs)
        _bufferedMs.value = 0L
        _isBuffering.value = true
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
                    if (!surfaceAttached && surface.isValid) {
                        m.attachSurface(surface)
                        surfaceAttached = true
                        m.setPropertyString("force-window", "yes")
                        m.setPropertyString("vo", mpvVo)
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
                            val isLocalProxy = u.startsWith("http://127.0.0.1:")
                            applyHeadersLocked(m, request)
                            // Fast-start probe for local proxy
                            // only (normal HTTP streams keep
                            // the defaults).
                            if (isLocalProxy) {
                                m.setPropertyString("demuxer-lavf-probesize", "1048576")
                                m.setPropertyString(
                                    "demuxer-lavf-analyzeduration",
                                    "1.5",
                                )
                            } else {
                                m.setPropertyString("demuxer-lavf-probesize", "5000000")
                                m.setPropertyString(
                                    "demuxer-lavf-analyzeduration",
                                    "0",
                                )
                            }
                            m.setPropertyString(
                                "hwdec",
                                hwdecForMode(decoderMode, mpvVo),
                            )
                            m.setPropertyBoolean("pause", userPaused)
                            applyVolumeLocked(m)
                            m.setPropertyString("alang", "hi,hin,hindi")
                            m.setPropertyString("aid", "auto")
                            // Start every load with subtitles
                            // off; FILE_LOADED re-applies a
                            // panel pick.
                            m.setPropertyString("sid", "no")
                            // Any remembered position counts,
                            // including 0-2s.
                            val startSec = if (pendingSeekMs > 0L) {
                                pendingSeekMs / 1000.0
                            } else {
                                0.0
                            }
                            // Shed may have shrunk the ceilings
                            // on the previous title; a fresh
                            // load starts from the normal bank.
                            m.setPropertyString("demuxer-max-bytes", "256MiB")
                            m.setPropertyString("demuxer-max-back-bytes", "16MiB")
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
            curMs in (target - 8_000L).coerceAtLeast(0L)..(target + 8_000L)
        if (alreadyAtTarget) {
            seekPendingTargetMs = -1L
            _positionMs.value = curMs
            return false
        }
        seekPendingFromMs = curMs
        seekPendingTargetMs = target
        seekPendingAtMs = System.currentTimeMillis()
        _positionMs.value = target
        m.command(arrayOf("seek", (target / 1000.0).toString(), "absolute"))
        return true
    }

    // Surround codecs (AC3/EAC3/DTS/TrueHD, 5.1/7.1) are
    // mastered quiet; the stereo downmix on a phone drops
    // the centre channel further. Normal players
    // compensate with downmix gain; MPV volume 130/170
    // does the same here.
    private fun isSurroundAudio(codec: String, channels: Int): Boolean {
        if (channels > 2) return true
        val c = codec.lowercase(Locale.ROOT)
        return "ac3" in c || "eac3" in c || "dts" in c ||
            "truehd" in c || "mlp" in c
    }

    // Runs inside mpvExecutor only.
    private fun surroundBoostLocked(m: MPVLib): Boolean {
        val count = m.getPropertyInt("track-list/count") ?: 0
        for (i in 0 until count) {
            if (m.getPropertyString("track-list/$i/type") != "audio") continue
            if (m.getPropertyBoolean("track-list/$i/selected") != true) continue
            val codec = m.getPropertyString("track-list/$i/codec").orEmpty()
            val channels = m.getPropertyInt("track-list/$i/demux-channel-count") ?: 0
            return isSurroundAudio(codec, channels)
        }
        return false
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
        return audio to subs
    }

    // Auto Hindi audio: a manual panel pick sticks;
    // otherwise the Hindi track wins -- lang tag first,
    // then title, more channels first among equals. Runs
    // on the mpv executor; returns tracks with selected
    // updated.
    private fun applyAudioChoiceLocked(
        m: MPVLib,
        audio: List<MpvTrackChoice>,
    ): List<MpvTrackChoice> {
        if (audio.isEmpty()) return audio
        val wanted = audioChoiceLabel
        val manual = if (wanted != null) {
            audio.filter { it.label == wanted }.singleOrNull()
        } else {
            null
        }
        // Manual pick exists but its label is duplicated on
        // this source: keep whatever is selected instead of
        // letting Hindi auto-select override the user pick.
        if (wanted != null && manual == null) return audio
        fun hindiScore(t: MpvTrackChoice): Int = when {
            t.lang.lowercase(Locale.ROOT) in setOf("hi", "hin", "hindi") -> 2
            Regex("(?i)\\b(hindi|hin)\\b").containsMatchIn(t.title) -> 1
            else -> 0
        }
        val pick = manual ?: audio.filter { hindiScore(it) > 0 }
            .sortedWith(
                compareByDescending<MpvTrackChoice> { hindiScore(it) }
                    .thenByDescending { it.channels },
            )
            .firstOrNull()
            ?: return audio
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

    private fun autoHeightCap(): Int {
        if (cachedHeightCap > 0) return cachedHeightCap
        val dm = ctx.resources.displayMetrics
        val shortSide = min(dm.widthPixels, dm.heightPixels)
        cachedHeightCap = if (shortSide > 0) min(1080, shortSide) else 1080
        return cachedHeightCap
    }

    // Auto quality cap for multi-track (DASH) streams: vid
    // auto picks the tallest track (4K decode on a 1080p
    // phone). Cap at display/1080p; a manual pick (vid id)
    // is never touched.
    private fun capAutoVideoLocked(
        m: MPVLib,
        video: Pair<List<MpvTrackChoice>, Boolean>,
    ): Pair<List<MpvTrackChoice>, Boolean> {
        if (!video.second) return video
        val cap = autoHeightCap()
        val selected = video.first.firstOrNull { it.selected } ?: return video
        if (selected.height <= cap) return video
        val pick = video.first.filter { it.height in 1..cap }
            .maxByOrNull { it.height } ?: return video
        m.setPropertyInt("vid", pick.id)
        return video.first.map { it.copy(selected = it.id == pick.id) } to true
    }

    // External subtitles: added cached (not selected --
    // subtitles stay OFF until a panel pick), then they
    // show in the subtitle panel like embedded tracks.
    // Max 20, http(s) only, deduped by URL.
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
    // Hindi/manual audio rule, the auto quality cap and
    // the subtitle-off rule, then publish.
    private fun refreshTracksLocked(m: MPVLib) {
        var tracks = readTracksLocked(m)
        tracks = applyAudioChoiceLocked(m, tracks.first) to tracks.second
        val video = capAutoVideoLocked(m, readVideoTracksLocked(m))
        qualityAuto = video.second
        surroundBoost = surroundBoostLocked(m)
        // Late tracks must not auto-turn subtitles on.
        if (subChoiceLabel == null && tracks.second.any { it.selected }) {
            m.setPropertyString("sid", "no")
            tracks = tracks.first to tracks.second.map { it.copy(selected = false) }
        }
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
        // Interface volume 0..1 scales the proven base
        // level (130, or 170 for surround downmix gain).
        val base = if (surroundBoost) 170.0 else 130.0
        m.setPropertyDouble("volume", base * volume01.toDouble())
        m.setPropertyBoolean("mute", muted || volume01 <= 0f)
    }

    private fun applyLivePreferencesLocked(m: MPVLib) {
        m.setPropertyDouble("speed", speed.toDouble())
        applyVolumeLocked(m)
        m.setPropertyBoolean("pause", userPaused)
        applyAspectLocked(m)
    }

    override fun play() {
        userPaused = false
        if (active) {
            mpvExec { it.setPropertyBoolean("pause", false) }
        }
    }

    override fun pause() {
        userPaused = true
        _isPlaying.value = false
        if (active) {
            mpvExec { it.setPropertyBoolean("pause", true) }
        }
    }

    // Plain engine seek: hr-seek=yes makes it exact. No
    // keyframe flag, no coalescing on the MPV side; the
    // seek-failure recovery above is the only guard. A
    // paused seek stays paused; seeking back from ENDED
    // resumes.
    override fun seekTo(ms: Long) {
        val durationMs = _durationMs.value
        val targetMs = if (durationMs > 0L) {
            ms.coerceIn(0L, durationMs)
        } else {
            max(0L, ms)
        }
        seekRecoveryStreak = 0
        lastUserSeekAtMs = System.currentTimeMillis()
        lastUserSeekTargetMs = targetMs
        seekPendingFromMs = _positionMs.value
        seekPendingTargetMs = targetMs
        seekPendingAtMs = lastUserSeekAtMs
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

    override fun setDecoderMode(mode: String) {
        val normalized = DecoderModes.normalize(mode)
        if (normalized == decoderMode && mpv != null) return
        val prevVo = mpvVo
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
                runCatching { m.setPropertyString("vo", nextVo) }
                runCatching { m.setPropertyString("hwdec", nextHwdec) }
            }
            return
        }
        if (nextVo != prevVo) {
            // Switching between vo=gpu and
            // vo=mediacodec_embed needs a clean VO +
            // decoder reload at the same position.
            val pos = _positionMs.value
            mpvExec { m ->
                runCatching { m.setPropertyString("vo", nextVo) }
                runCatching { m.setPropertyString("hwdec", nextHwdec) }
            }
            lastRequest?.let { req ->
                loadInternal(req.copy(startMs = pos), seekRecoveryReload = false)
            }
        } else {
            mpvExec { it.setPropertyString("hwdec", nextHwdec) }
        }
    }

    override fun setAspectMode(mode: String) {
        aspectMode = AspectModes.normalize(mode)
        applyAspect()
    }

    // Buffer size, live: the cache ceilings are runtime
    // properties, so a change mid-session re-sizes the
    // bank immediately (the PSS/4K shed paths may still
    // tighten demuxer-max-bytes under pressure).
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
    // Note an active af DSP chain forces decoding, so
    // dialogue boost / Night DRC and bitstream
    // passthrough cannot both process the same audio.
    override fun setAudioPassthrough(enabled: Boolean) {
        audioPassthrough = enabled
        if (mpv == null) return
        mpvExec { m ->
            m.setPropertyString(
                "audio-spdif",
                if (enabled) "ac3,eac3,dts,dts-hd,truehd" else "",
            )
        }
    }

    // Dialogue boost + Night DRC, live via the af
    // filter chain; both off clears it back to no
    // filters.
    override fun setAudioDsp(
        dialogueBoostLevel: Int,
        nightModeDrc: Boolean,
    ) {
        dspBoostLevel = dialogueBoostLevel.coerceIn(0, 3)
        dspNightMode = nightModeDrc
        if (mpv == null) return
        val af = audioFilterChain()
        mpvExec { m -> m.setPropertyString("af", af) }
    }

    // Filter chain matching the old Netvio DSP intent:
    // dialogue boost is the same 6-band PreEQ shape
    // (AudioDspMath gains at 110/360/1450/3500/6200/
    // 20000 Hz: bass cut, presence lift), Night DRC is
    // a compressor at the old MBC thresholds' level
    // (-24 dB, ratio 4, makeup +6 dB for quiet
    // dialogue). Both on = EQ first, then compression,
    // same order as the old DynamicsProcessing chain.
    private fun audioFilterChain(): String {
        val parts = mutableListOf<String>()
        val gains = when (dspBoostLevel) {
            1 -> floatArrayOf(-6f, -1.5f, 1.5f, 3f, 1.5f, -1.5f)
            2 -> floatArrayOf(-9f, -3f, 3f, 5.5f, 2.5f, -3f)
            3 -> floatArrayOf(-12f, -4.5f, 4.5f, 8f, 3.5f, -5f)
            else -> null
        }
        if (gains != null) {
            val freqs = intArrayOf(110, 360, 1450, 3500, 6200, 20000)
            for (i in freqs.indices) {
                parts += "equalizer=f=${freqs[i]}" +
                    ":width_type=o:width=1.5:g=${gains[i]}"
            }
        }
        if (dspNightMode) {
            parts += "acompressor=threshold=0.063:ratio=4" +
                ":attack=20:release=300:makeup=2"
        }
        return parts.joinToString(",")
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
                    // Player exit: disk stream cache
                    // auto-delete, after libmpv is gone so
                    // no cache file is still open.
                    try {
                        streamCacheDir().deleteRecursively()
                    } catch (_: Throwable) {
                    }
                }
                mpvExecutor.shutdown()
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
