package com.netvio.ui.player

import android.content.Context
import android.util.AttributeSet
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import `is`.xyz.mpv.BaseMPVView
import `is`.xyz.mpv.MPVLib
import `is`.xyz.mpv.MPVNode
import java.io.File
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

private inline fun safeMpv(block: () -> Unit) {
    try {
        block()
    } catch (t: Throwable) {
        Log.w("NetvioPlayer", "mpv call failed: " + t.javaClass.simpleName)
    }
}

private inline fun <T> safeMpvValue(block: () -> T): T? = try {
    block()
} catch (t: Throwable) {
    Log.w("NetvioPlayer", "mpv call failed: " + t.javaClass.simpleName)
    null
}

enum class TrackKind { AUDIO, SUBTITLE, VIDEO }

enum class PlayerPlaybackState { IDLE, LOADING, READY, ENDED, ERROR }

data class ExternalSubtitle(
    val url: String,
    val language: String,
    val label: String,
    val mimeType: String? = null,
    val headers: Map<String, String> = emptyMap(),
)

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
    val userAgent: String? = null,
    val playWhenReady: Boolean = true,
)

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
            if (rotationDegrees % 180 != 0) height.toFloat() / width.toFloat()
            else width.toFloat() / height.toFloat()
        } else 0f
}

sealed interface PlayerEvent {
    data object Ready : PlayerEvent
    data object FirstFrame : PlayerEvent
    data object Ended : PlayerEvent
    data class Error(val message: String, val httpCode: Int = 0) : PlayerEvent
}

object DecoderModes {
    const val AUTO = "auto"
    const val HW = "hw"
    const val SW = "sw"

    fun normalize(mode: String?): String = when (mode?.trim()?.lowercase()) {
        HW, "hwplus", "hw+", "hw_plus" -> HW
        SW -> SW
        else -> AUTO
    }
}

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

/**
 * Surface the mpv engine renders into. Options follow the
 * mpvEx defaults: gpu vo, hardware decoding with software
 * fallback, capped demuxer cache.
 */
class NetvioMpvView(context: Context, attrs: AttributeSet) :
    BaseMPVView(context, attrs) {

    @Volatile var decoderMode: String = DecoderModes.AUTO
    @Volatile var bufferSizeMb: Int = 50

    override fun initOptions() {
        safeMpv {
        setVo("gpu")
        MPVLib.setOptionString(
            "hwdec",
            if (decoderMode == DecoderModes.SW) "no"
            else "mediacodec,mediacodec-copy,no",
        )
        MPVLib.setOptionString("hwdec-codecs", "all")
        // Total RAM cache equals the buffer setting:
        // forward 80%, back 20%. Before, both sides got
        // the full setting, so RAM cache was double.
        val cacheBytes = bufferSizeMb.coerceIn(8, 256) * 1024L * 1024L
        MPVLib.setOptionString("demuxer-max-bytes", (cacheBytes * 4 / 5).toString())
        MPVLib.setOptionString("demuxer-max-back-bytes", (cacheBytes / 5).toString())
        MPVLib.setOptionString("cache", "yes")
        // Deep cache lives on disk, not RAM: packets spill
        // to cacheDir so a long forward bank does not grow
        // process PSS toward an oom_kill.
        val diskCache = java.io.File(context.cacheDir, "mpv-cache")
        runCatching { diskCache.mkdirs() }
        MPVLib.setOptionString("cache-on-disk", "yes")
        MPVLib.setOptionString("demuxer-cache-dir", diskCache.path)
        // Smooth playback: fill a deep forward cache, never
        // wait for a full cache before first frame, and
        // reconnect dropped HTTP streams instead of ending.
        MPVLib.setOptionString("cache-secs", "180")
        MPVLib.setOptionString("demuxer-readahead-secs", "180")
        MPVLib.setOptionString("cache-pause-initial", "no")
        MPVLib.setOptionString("cache-pause-wait", "3")
        MPVLib.setOptionString("network-timeout", "15")
        MPVLib.setOptionString(
            "stream-lavf-o",
            "reconnect=1,reconnect_streamed=1,reconnect_delay_max=5",
        )
        MPVLib.setOptionString("msg-level", "all=warn")
        MPVLib.setOptionString("tls-verify", "yes")
        MPVLib.setOptionString("tls-ca-file", "${context.filesDir.path}/cacert.pem")
        MPVLib.setOptionString("hr-seek", "yes")
        MPVLib.setOptionString("hr-seek-framedrop", "yes")
        MPVLib.setOptionString("alang", "")
        MPVLib.setOptionString("slang", "")
        MPVLib.setOptionString("sub-auto", "no")
        MPVLib.setOptionString("volume-max", "200")
        }
    }

    override fun postInitOptions() {
        safeMpv {
            MPVLib.setPropertyBoolean("keep-open", true)
        }
    }

    override fun observeProperties() {
        safeMpv {
        MPVLib.observeProperty("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        MPVLib.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        MPVLib.observeProperty("eof-reached", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        MPVLib.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        MPVLib.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        }
    }
}

/**
 * Create the mpv surface the way mpvEx does: inflated
 * from XML so BaseMPVView/SurfaceView receive a real
 * AttributeSet from the inflater. A hand-made empty
 * parser AttributeSet crashes inside View init.
 * Any failure falls back to a plain black SurfaceView;
 * the controller then surfaces an engine error instead
 * of crashing the player screen.
 */
fun createNetvioMpvView(context: Context): SurfaceView = try {
    android.view.LayoutInflater.from(context)
        .inflate(com.netvio.R.layout.netvio_mpv_view, null) as NetvioMpvView
} catch (t: Throwable) {
    Log.e("NetvioPlayer", "mpv view creation failed", t)
    SurfaceView(context)
}

/**
 * Player engine: libmpv via the mpvEx mpv-android library
 * (io.github.marlboro-advance:mpv-android). Netvio keeps
 * its own layout and buttons; this controller only plays.
 */
class MpvPlayerController(private val ctx: Context) : MPVLib.EventObserver {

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

    private var mpvView: NetvioMpvView? = null
    private var reattachCallback: SurfaceHolder.Callback? = null
    private var reattachView: NetvioMpvView? = null
    private var initialized = false
    private var released = false
    private var pendingRequest: PlayerLoadRequest? = null
    private var decoderMode = DecoderModes.AUTO
    private var bufferSizeMb = 50
    private var speed = 1.0f
    private var volume = 1.0f
    private var firstFrameSent = false
    // loadfile-replace/stop makes mpv emit END_FILE for the outgoing
    // file; that one must not be read as the new file dying.
    private var suppressNextEndFile = false
    // A file is actually loaded in mpv (FILE_LOADED seen, no END_FILE
    // since). Only then will loadfile-replace/stop emit an outgoing
    // END_FILE worth suppressing; arming the flag with no file loaded
    // would swallow the new file's real error END_FILE.
    private var fileActive = false

    fun attachSurface(view: View) {
        val mpv = view as? NetvioMpvView
        if (mpv == null) {
            onError("Player engine failed to start")
            return
        }
        if (released) return
        if (mpvView === mpv && initialized) return
        val previousView = mpvView
        mpvView = mpv
        mpv.decoderMode = decoderMode
        mpv.bufferSizeMb = bufferSizeMb
        if (!initialized) {
            copyCaCert()
            val ok = safeMpvValue {
                MPVLib.addObserver(this)
                mpv.initialize(ctx.filesDir.path, ctx.cacheDir.path)
                true
            } ?: false
            if (!ok) {
                safeMpv { MPVLib.removeObserver(this) }
                onError("Player engine failed to start")
                return
            }
            initialized = true
        } else if (previousView !== mpv) {
            // New SurfaceView (activity recreate): the first
            // view's holder callback died with it, so forward
            // surface events to mpv ourselves.
            bindReattachCallback(mpv)
        }
        pendingRequest?.let { pendingRequest = null; load(it) }
    }

    private fun bindReattachCallback(mpv: NetvioMpvView) {
        unbindReattachCallback()
        val callback = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                if (released || !initialized) return
                val surface = holder.surface
                if (surface != null && surface.isValid) {
                    safeMpv { MPVLib.attachSurface(surface) }
                }
            }

            override fun surfaceChanged(
                holder: SurfaceHolder,
                format: Int,
                width: Int,
                height: Int,
            ) {
                if (released || !initialized) return
                if (width > 0 && height > 0) {
                    safeMpv {
                        MPVLib.setPropertyString(
                            "android-surface-size",
                            width.toString() + "x" + height.toString(),
                        )
                    }
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (!initialized) return
                safeMpv { MPVLib.detachSurface() }
            }
        }
        reattachCallback = callback
        reattachView = mpv
        safeMpv { mpv.holder.addCallback(callback) }
        val surface = mpv.holder.surface
        if (surface != null && surface.isValid) {
            safeMpv { MPVLib.attachSurface(surface) }
        }
    }

    private fun unbindReattachCallback() {
        val callback = reattachCallback
        val view = reattachView
        reattachCallback = null
        reattachView = null
        if (callback != null && view != null) {
            safeMpv { view.holder.removeCallback(callback) }
        }
    }

    fun detachSurface() {
        // Surface destroy is handled by the view callback /
        // reattach callback; mpv state survives until release.
        unbindReattachCallback()
    }

    private fun copyCaCert() {
        runCatching {
            val target = File(ctx.filesDir, "cacert.pem")
            if (!target.exists()) {
                ctx.assets.open("cacert.pem").use { input ->
                    target.outputStream().use { input.copyTo(it) }
                }
            }
        }
    }

    fun load(request: PlayerLoadRequest) {
        if (released) return
        if (request.url.isBlank()) {
            onError("Source did not start")
            return
        }
        if (request.drm != null) {
            _error.value = "DRM streams are not supported by this player"
            _playbackState.value = PlayerPlaybackState.ERROR
            _events.tryEmit(PlayerEvent.Error(_error.value!!))
            return
        }
        // New file: old position/duration/buffered/tracks are stale
        // until mpv reports the new file's own.
        _positionMs.value = request.startMs.coerceAtLeast(0L)
        _durationMs.value = 0L
        _bufferedMs.value = 0L
        _tracks.value = emptyList()
        _cues.value = emptyList()
        if (!initialized) {
            pendingRequest = request
            _playbackState.value = PlayerPlaybackState.LOADING
            return
        }
        _error.value = null
        firstFrameSent = false
        _playbackState.value = PlayerPlaybackState.LOADING
        _isBuffering.value = true
        val headers = request.headers.toMutableMap()
        val ua = request.userAgent
            ?: headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
            ?: PlayerDefaults.DEFAULT_UA
        val loaded = safeMpvValue {
        MPVLib.setPropertyString("user-agent", ua)
        val headerFields = headers
            .filterKeys { !it.equals("User-Agent", true) }
            .entries.joinToString(",") {
                val key = it.key.replace(Regex("[\\r\\n:,]"), "")
                val value = it.value.replace(Regex("[\\r\\n]"), " ")
                // http-header-fields is a comma-separated list: escape
                // backslashes, then commas inside the value (cookies),
                // or one header splits into bogus fields.
                "$key: $value".replace("\\", "\\\\").replace(",", "\\,")
            }
        MPVLib.setPropertyString("http-header-fields", headerFields)
        MPVLib.setPropertyDouble("speed", speed.toDouble())
        MPVLib.setPropertyDouble("volume", (volume * 100).toDouble())
        if (request.startMs > 0) {
            MPVLib.setPropertyString("start", (request.startMs / 1000.0).toString())
        } else {
            MPVLib.setPropertyString("start", "none")
        }
        if (fileActive) suppressNextEndFile = true
        MPVLib.command("loadfile", request.url, "replace")
        MPVLib.setPropertyBoolean("pause", !request.playWhenReady)
        true
        } ?: false
        if (!loaded) {
            onError("Source did not start")
            return
        }
        request.externalSubtitles.forEach { sub ->
            if (sub.url.isNotBlank()) {
                safeMpv {
                    MPVLib.command("sub-add", sub.url, "auto", sub.label, sub.language)
                }
            }
        }
    }

    fun play() {
        if (initialized) safeMpv { MPVLib.setPropertyBoolean("pause", false) }
    }

    fun pause() {
        if (initialized) safeMpv { MPVLib.setPropertyBoolean("pause", true) }
    }

    fun seekTo(ms: Long) {
        if (!initialized || released) return
        val duration = _durationMs.value
        val target = if (duration > 0) ms.coerceIn(0L, duration)
        else ms.coerceAtLeast(0L)
        _positionMs.value = target
        safeMpv {
            MPVLib.command("seek", (target / 1000.0).toString(), "absolute")
        }
    }

    fun setSpeed(value: Float) {
        speed = value.coerceIn(0.25f, 3.0f)
        if (initialized) safeMpv { MPVLib.setPropertyDouble("speed", speed.toDouble()) }
    }

    fun setVolume(value: Float) {
        volume = value.coerceIn(0f, 1f)
        if (initialized) safeMpv { MPVLib.setPropertyDouble("volume", (volume * 100).toDouble()) }
    }

    fun setMuted(muted: Boolean) {
        if (initialized) safeMpv { MPVLib.setPropertyBoolean("mute", muted) }
    }

    fun selectTrack(trackId: String) {
        if (!initialized) return
        val parts = trackId.split(":")
        if (parts.size < 2) return
        val property = when (parts[0]) {
            "audio" -> "aid"
            "subtitle" -> "sid"
            "video" -> "vid"
            else -> return
        }
        // "video:auto" (back to Auto after a manual pick) used to die
        // on toIntOrNull and leave the manual track locked in.
        if (parts[1].equals("auto", ignoreCase = true)) {
            safeMpv { MPVLib.setPropertyString(property, "auto") }
            refreshTracks()
            return
        }
        val id = parts[1].toIntOrNull() ?: return
        if (id > 0) safeMpv { MPVLib.setPropertyInt(property, id) }
        refreshTracks()
    }

    fun selectAudioTrack(trackId: String?) {
        // Null means Auto: reset aid instead of no-op.
        if (trackId == null) {
            if (initialized) safeMpv { MPVLib.setPropertyString("aid", "auto") }
            refreshTracks()
            return
        }
        selectTrack(trackId)
    }

    fun disableSubtitles() {
        if (initialized) safeMpv { MPVLib.setPropertyString("sid", "no") }
        refreshTracks()
    }

    fun setSubtitleDelayMs(delayMs: Long) {
        if (initialized) safeMpv { MPVLib.setPropertyDouble("sub-delay", delayMs / 1000.0) }
    }

    fun setDecoderMode(mode: String) {
        decoderMode = DecoderModes.normalize(mode)
        mpvView?.decoderMode = decoderMode
        if (initialized) safeMpv {
            MPVLib.setPropertyString(
                "hwdec",
                if (decoderMode == DecoderModes.SW) "no"
                else "mediacodec,mediacodec-copy,no",
            )
        }
    }

    fun setBufferSizeMb(sizeMb: Int) {
        bufferSizeMb = sizeMb.coerceIn(8, 256)
        mpvView?.bufferSizeMb = bufferSizeMb
        if (initialized) safeMpv {
            val bytes = bufferSizeMb * 1024L * 1024L
            MPVLib.setPropertyString("demuxer-max-bytes", (bytes * 4 / 5).toString())
            MPVLib.setPropertyString("demuxer-max-back-bytes", (bytes / 5).toString())
        }
    }

    fun setAudioPassthrough(enabled: Boolean) {
        if (initialized) safeMpv {
            MPVLib.setPropertyString(
                "audio-spdif",
                if (enabled) "ac3,eac3,dts,dts-hd,truehd" else "",
            )
        }
    }

    fun setAudioDsp(dialogueBoostLevel: Int, nightModeDrc: Boolean) {
        if (!initialized) return
        // mpv audio filters: dialogue presence + night
        // compression. Fallback is plain volume if the
        // bundled libmpv lacks the filters.
        val af = when {
            nightModeDrc -> "acompressor=threshold=-24dB:ratio=4:makeup=6dB,alimiter=limit=0.9"
            dialogueBoostLevel > 0 -> "equalizer=f=3000:width_type=o:width=2:g=6,alimiter=limit=0.9"
            else -> ""
        }
        safeMpv { MPVLib.setPropertyString("af", af) }
    }

    fun setAspectMode(mode: String) {
        // Aspect is applied by the UI sizing the surface box.
    }

    fun onTrimMemory(level: Int) {
        // TRIM_MEMORY_RUNNING_LOW=10, CRITICAL=15. The old
        // >=20 gate missed both foreground levels, so the
        // cache never shed before an oom_kill.
        if (!initialized) return
        if (level >= 10) {
            safeMpv {
                MPVLib.setPropertyString(
                    "demuxer-max-back-bytes",
                    (4L * 1024 * 1024).toString(),
                )
            }
        }
        if (level >= 15) {
            safeMpv { MPVLib.command("drop-buffers") }
        }
    }

    fun stop() {
        if (fileActive) suppressNextEndFile = true
        if (initialized) safeMpv { MPVLib.command("stop") }
        _playbackState.value = PlayerPlaybackState.IDLE
        _isPlaying.value = false
        _isBuffering.value = false
    }

    fun release() {
        if (released) return
        released = true
        pendingRequest = null
        unbindReattachCallback()
        if (initialized) {
            initialized = false
            safeMpv { MPVLib.removeObserver(this) }
            safeMpv { MPVLib.command("quit") }
            // View destroy removes its holder callback so a
            // late surfaceDestroyed cannot touch dead mpv.
            safeMpv { mpvView?.destroy() }
            safeMpv { MPVLib.destroy() }
        }
        mpvView = null
        // Disk cache is per-playback; do not leave it
        // filling storage after exit.
        runCatching {
            java.io.File(ctx.cacheDir, "mpv-cache")
                .listFiles()?.forEach { it.delete() }
        }
        _isPlaying.value = false
        _isBuffering.value = false
    }

    // MPVLib.EventObserver

    override fun eventProperty(property: String) = Unit

    override fun eventProperty(property: String, value: Long) = Unit

    override fun eventProperty(property: String, value: Boolean) {
        safeMpv {
        when (property) {
            "pause" -> _isPlaying.value = !value &&
                _playbackState.value == PlayerPlaybackState.READY
            "paused-for-cache" -> _isBuffering.value = value
            "eof-reached" -> if (value) onEnded()
        }
        }
    }

    override fun eventProperty(property: String, value: String) = Unit

    override fun eventProperty(property: String, value: Double) {
        safeMpv {
        when (property) {
            "time-pos" -> {
                _positionMs.value = (value * 1000).toLong()
                if (!firstFrameSent && value > 0) {
                    firstFrameSent = true
                    _events.tryEmit(PlayerEvent.FirstFrame)
                }
                refreshBuffered()
            }
            "duration" -> _durationMs.value =
                (value * 1000).toLong().coerceAtLeast(0L)
        }
        }
    }

    override fun eventProperty(property: String, value: MPVNode) = Unit

    override fun event(eventId: Int, data: MPVNode) {
        safeMpv {
        when (eventId) {
            MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> onFileLoaded()
            MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                _isBuffering.value = false
                if (_playbackState.value == PlayerPlaybackState.LOADING) onFileLoaded()
            }
            MPVLib.MpvEvent.MPV_EVENT_END_FILE -> {
                if (suppressNextEndFile) {
                    // Outgoing file of a loadfile-replace/stop.
                    suppressNextEndFile = false
                } else {
                    fileActive = false
                    // The file is gone. Near the end that is EOF;
                    // anything else (dead stream mid-play, load that
                    // never started) is an error so failover runs.
                    // The old heuristic left both hanging in READY/
                    // LOADING with no event at all.
                    val pos = _positionMs.value
                    val dur = _durationMs.value
                    if (dur > 0 && pos >= dur - 2000) onEnded()
                    else onError("Source did not start")
                }
            }
        }
        }
    }

    private fun onFileLoaded() {
        // The new file is in; an outgoing END_FILE would have fired
        // before this, so a still-armed suppress flag is stale.
        suppressNextEndFile = false
        fileActive = true
        _playbackState.value = PlayerPlaybackState.READY
        _isBuffering.value = false
        _isPlaying.value = !(safeMpvValue { MPVLib.getPropertyBoolean("pause") } ?: false)
        _durationMs.value =
            ((safeMpvValue { MPVLib.getPropertyDouble("duration") } ?: 0.0) * 1000).toLong().coerceAtLeast(0L)
        val width = safeMpvValue { MPVLib.getPropertyInt("width") }
            ?: safeMpvValue { MPVLib.getPropertyInt("video-params/w") } ?: 0
        val height = safeMpvValue { MPVLib.getPropertyInt("height") }
            ?: safeMpvValue { MPVLib.getPropertyInt("video-params/h") } ?: 0
        if (width > 0 && height > 0) {
            _videoSize.value = PlayerVideoSize(width, height)
        }
        _activeDecoderName.value = safeMpvValue { MPVLib.getPropertyString("hwdec-current") }
        refreshTracks()
        _events.tryEmit(PlayerEvent.Ready)
        if (!firstFrameSent) {
            firstFrameSent = true
            _events.tryEmit(PlayerEvent.FirstFrame)
        }
    }

    private fun onEnded() {
        if (_playbackState.value == PlayerPlaybackState.ENDED) return
        _playbackState.value = PlayerPlaybackState.ENDED
        _isPlaying.value = false
        _events.tryEmit(PlayerEvent.Ended)
    }

    private fun onError(message: String) {
        _error.value = message
        _playbackState.value = PlayerPlaybackState.ERROR
        _isBuffering.value = false
        _events.tryEmit(PlayerEvent.Error(message))
    }

    private fun refreshBuffered() {
        val cacheTime = safeMpvValue { MPVLib.getPropertyDouble("demuxer-cache-time") } ?: return
        _bufferedMs.value = (cacheTime * 1000).toLong()
        val subText = safeMpvValue { MPVLib.getPropertyString("sub-text") }
        _cues.value = if (subText.isNullOrBlank()) emptyList()
        else listOf(PlayerCue(subText, _positionMs.value, -1))
    }

    private fun refreshTracks() {
        if (!initialized || released) return
        val count = (safeMpvValue {
            safeMpvValue { MPVLib.getPropertyInt("track-list/count") }
        } ?: 0).coerceIn(0, 200)
        val list = mutableListOf<PlayerTrack>()
        for (i in 0 until count) {
            val type = safeMpvValue { MPVLib.getPropertyString("track-list/$i/type") } ?: continue
            val id = safeMpvValue { MPVLib.getPropertyInt("track-list/$i/id") } ?: continue
            val kind = when (type) {
                "audio" -> TrackKind.AUDIO
                "sub" -> TrackKind.SUBTITLE
                "video" -> TrackKind.VIDEO
                else -> continue
            }
            val lang = safeMpvValue { MPVLib.getPropertyString("track-list/$i/lang") }
            val title = safeMpvValue { MPVLib.getPropertyString("track-list/$i/title") }
            val codec = safeMpvValue { MPVLib.getPropertyString("track-list/$i/codec") }
            val selected = safeMpvValue { MPVLib.getPropertyBoolean("track-list/$i/selected") } ?: false
            val prefix = when (kind) {
                TrackKind.AUDIO -> "audio"
                TrackKind.SUBTITLE -> "subtitle"
                TrackKind.VIDEO -> "video"
            }
            list += PlayerTrack(
                id = "$prefix:$id",
                label = title?.takeIf { it.isNotBlank() }
                    ?: lang?.takeIf { it.isNotBlank() }
                    ?: codec ?: prefix,
                language = lang,
                kind = kind,
                selected = selected,
                width = safeMpvValue { MPVLib.getPropertyInt("track-list/$i/demux-w") },
                height = safeMpvValue { MPVLib.getPropertyInt("track-list/$i/demux-h") },
            )
        }
        _tracks.value = list
    }
}
