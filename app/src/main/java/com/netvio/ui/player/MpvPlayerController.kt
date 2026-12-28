package com.netvio.ui.player

import android.content.Context
import android.util.AttributeSet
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
class NetvioMpvView(context: Context, attrs: AttributeSet? = null) :
    BaseMPVView(context, attrs) {

    @Volatile var decoderMode: String = DecoderModes.AUTO
    @Volatile var bufferSizeMb: Int = 50

    override fun initOptions() {
        setVo("gpu")
        MPVLib.setOptionString(
            "hwdec",
            if (decoderMode == DecoderModes.SW) "no"
            else "mediacodec,mediacodec-copy,no",
        )
        MPVLib.setOptionString("hwdec-codecs", "all")
        val cacheBytes = bufferSizeMb.coerceIn(8, 256) * 1024L * 1024L
        MPVLib.setOptionString("demuxer-max-bytes", cacheBytes.toString())
        MPVLib.setOptionString("demuxer-max-back-bytes", cacheBytes.toString())
        MPVLib.setOptionString("cache", "yes")
        MPVLib.setOptionString("msg-level", "all=warn")
        MPVLib.setPropertyBoolean("keep-open", true)
        MPVLib.setOptionString("tls-verify", "yes")
        MPVLib.setOptionString("tls-ca-file", "${context.filesDir.path}/cacert.pem")
        MPVLib.setOptionString("hr-seek", "yes")
        MPVLib.setOptionString("hr-seek-framedrop", "yes")
        MPVLib.setOptionString("alang", "")
        MPVLib.setOptionString("slang", "")
        MPVLib.setOptionString("sub-auto", "no")
        MPVLib.setOptionString("volume-max", "200")
    }

    override fun observeProperties() {
        MPVLib.observeProperty("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        MPVLib.observeProperty("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        MPVLib.observeProperty("eof-reached", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        MPVLib.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        MPVLib.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
    }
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
    private var initialized = false
    private var released = false
    private var pendingRequest: PlayerLoadRequest? = null
    private var decoderMode = DecoderModes.AUTO
    private var bufferSizeMb = 50
    private var speed = 1.0f
    private var volume = 1.0f
    private var firstFrameSent = false
    private var loadStartedAtMs = 0L

    fun attachSurface(view: View) {
        val mpv = view as? NetvioMpvView ?: return
        if (mpvView === mpv && initialized) return
        mpvView = mpv
        mpv.decoderMode = decoderMode
        mpv.bufferSizeMb = bufferSizeMb
        if (!initialized) {
            copyCaCert()
            MPVLib.addObserver(this)
            mpv.initialize(ctx.filesDir.path, ctx.cacheDir.path)
            initialized = true
        }
        pendingRequest?.let { pendingRequest = null; load(it) }
    }

    fun detachSurface() {
        // The view owns the surface; mpv keeps playing state
        // until release(). Nothing to unbind here.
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
        if (request.drm != null) {
            _error.value = "DRM streams are not supported by this player"
            _playbackState.value = PlayerPlaybackState.ERROR
            _events.tryEmit(PlayerEvent.Error(_error.value!!))
            return
        }
        if (!initialized) {
            pendingRequest = request
            _playbackState.value = PlayerPlaybackState.LOADING
            return
        }
        _error.value = null
        firstFrameSent = false
        loadStartedAtMs = System.currentTimeMillis()
        _playbackState.value = PlayerPlaybackState.LOADING
        _isBuffering.value = true
        val headers = request.headers.toMutableMap()
        val ua = request.userAgent
            ?: headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value
            ?: PlayerDefaults.DEFAULT_UA
        MPVLib.setPropertyString("user-agent", ua)
        val headerFields = headers
            .filterKeys { !it.equals("User-Agent", true) }
            .entries.joinToString(",") { "${it.key}: ${it.value}" }
        MPVLib.setPropertyString("http-header-fields", headerFields)
        MPVLib.setPropertyDouble("speed", speed.toDouble())
        MPVLib.setPropertyDouble("volume", (volume * 100).toDouble())
        if (request.startMs > 0) {
            MPVLib.setPropertyString("start", (request.startMs / 1000.0).toString())
        } else {
            MPVLib.setPropertyString("start", "none")
        }
        MPVLib.command("loadfile", request.url, "replace")
        MPVLib.setPropertyBoolean("pause", !request.playWhenReady)
        request.externalSubtitles.forEach { sub ->
            MPVLib.command("sub-add", sub.url, "auto", sub.label, sub.language)
        }
    }

    fun play() {
        if (initialized) MPVLib.setPropertyBoolean("pause", false)
    }

    fun pause() {
        if (initialized) MPVLib.setPropertyBoolean("pause", true)
    }

    fun seekTo(ms: Long) {
        if (!initialized) return
        _positionMs.value = ms
        MPVLib.command("seek", (ms / 1000.0).toString(), "absolute")
    }

    fun setSpeed(value: Float) {
        speed = value.coerceIn(0.25f, 3.0f)
        if (initialized) MPVLib.setPropertyDouble("speed", speed.toDouble())
    }

    fun setVolume(value: Float) {
        volume = value.coerceIn(0f, 1f)
        if (initialized) MPVLib.setPropertyDouble("volume", (volume * 100).toDouble())
    }

    fun setMuted(muted: Boolean) {
        if (initialized) MPVLib.setPropertyBoolean("mute", muted)
    }

    fun selectTrack(trackId: String) {
        if (!initialized) return
        val parts = trackId.split(":")
        if (parts.size < 2) return
        val id = parts[1].toIntOrNull() ?: return
        when (parts[0]) {
            "audio" -> MPVLib.setPropertyInt("aid", id)
            "subtitle" -> MPVLib.setPropertyInt("sid", id)
            "video" -> if (id > 0) MPVLib.setPropertyInt("vid", id)
        }
        refreshTracks()
    }

    fun selectAudioTrack(trackId: String?) {
        if (trackId == null) return
        selectTrack(trackId)
    }

    fun disableSubtitles() {
        if (initialized) MPVLib.setPropertyString("sid", "no")
        refreshTracks()
    }

    fun setSubtitleDelayMs(delayMs: Long) {
        if (initialized) MPVLib.setPropertyDouble("sub-delay", delayMs / 1000.0)
    }

    fun setDecoderMode(mode: String) {
        decoderMode = DecoderModes.normalize(mode)
        mpvView?.decoderMode = decoderMode
        if (initialized) {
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
        if (initialized) {
            val bytes = (bufferSizeMb * 1024L * 1024L).toString()
            MPVLib.setPropertyString("demuxer-max-bytes", bytes)
            MPVLib.setPropertyString("demuxer-max-back-bytes", bytes)
        }
    }

    fun setAudioPassthrough(enabled: Boolean) {
        if (initialized) {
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
        MPVLib.setPropertyString("af", af)
    }

    fun setAspectMode(mode: String) {
        // Aspect is applied by the UI sizing the surface box.
    }

    fun onTrimMemory(level: Int) {
        if (initialized && level >= 20) {
            MPVLib.command("drop-buffers")
        }
    }

    fun stop() {
        if (initialized) MPVLib.command("stop")
        _playbackState.value = PlayerPlaybackState.IDLE
        _isPlaying.value = false
        _isBuffering.value = false
    }

    fun release() {
        if (released) return
        released = true
        if (initialized) {
            runCatching { MPVLib.removeObserver(this) }
            runCatching { MPVLib.command("quit") }
            runCatching { MPVLib.destroy() }
            initialized = false
        }
    }

    // MPVLib.EventObserver

    override fun eventProperty(property: String) = Unit

    override fun eventProperty(property: String, value: Long) = Unit

    override fun eventProperty(property: String, value: Boolean) {
        when (property) {
            "pause" -> _isPlaying.value = !value &&
                _playbackState.value == PlayerPlaybackState.READY
            "paused-for-cache" -> _isBuffering.value = value
            "eof-reached" -> if (value) onEnded()
        }
    }

    override fun eventProperty(property: String, value: String) = Unit

    override fun eventProperty(property: String, value: Double) {
        when (property) {
            "time-pos" -> {
                _positionMs.value = (value * 1000).toLong()
                if (!firstFrameSent && value > 0) {
                    firstFrameSent = true
                    _events.tryEmit(PlayerEvent.FirstFrame)
                }
                refreshBuffered()
            }
            "duration" -> _durationMs.value = (value * 1000).toLong()
        }
    }

    override fun eventProperty(property: String, value: MPVNode) = Unit

    override fun event(eventId: Int, data: MPVNode) {
        when (eventId) {
            MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> onFileLoaded()
            MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                _isBuffering.value = false
                if (_playbackState.value == PlayerPlaybackState.LOADING) onFileLoaded()
            }
            MPVLib.MpvEvent.MPV_EVENT_END_FILE -> {
                // Reason is in the node; treat a short-lived
                // load as an error, a finished file as ended.
                val pos = _positionMs.value
                val dur = _durationMs.value
                if (dur > 0 && pos >= dur - 2000) onEnded()
                else if (System.currentTimeMillis() - loadStartedAtMs < 15000 && pos == 0L) {
                    onError("Source did not start")
                }
            }
        }
    }

    private fun onFileLoaded() {
        _playbackState.value = PlayerPlaybackState.READY
        _isBuffering.value = false
        _isPlaying.value = !(MPVLib.getPropertyBoolean("pause") ?: false)
        _durationMs.value =
            ((MPVLib.getPropertyDouble("duration") ?: 0.0) * 1000).toLong()
        val width = MPVLib.getPropertyInt("width")
            ?: MPVLib.getPropertyInt("video-params/w") ?: 0
        val height = MPVLib.getPropertyInt("height")
            ?: MPVLib.getPropertyInt("video-params/h") ?: 0
        if (width > 0 && height > 0) {
            _videoSize.value = PlayerVideoSize(width, height)
        }
        _activeDecoderName.value = MPVLib.getPropertyString("hwdec-current")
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
        val cacheTime = MPVLib.getPropertyDouble("demuxer-cache-time") ?: return
        _bufferedMs.value = (cacheTime * 1000).toLong()
        val subText = MPVLib.getPropertyString("sub-text")
        _cues.value = if (subText.isNullOrBlank()) emptyList()
        else listOf(PlayerCue(subText, _positionMs.value, -1))
    }

    private fun refreshTracks() {
        if (!initialized) return
        val count = MPVLib.getPropertyInt("track-list/count") ?: 0
        val list = mutableListOf<PlayerTrack>()
        for (i in 0 until count) {
            val type = MPVLib.getPropertyString("track-list/$i/type") ?: continue
            val id = MPVLib.getPropertyInt("track-list/$i/id") ?: continue
            val kind = when (type) {
                "audio" -> TrackKind.AUDIO
                "sub" -> TrackKind.SUBTITLE
                "video" -> TrackKind.VIDEO
                else -> continue
            }
            val lang = MPVLib.getPropertyString("track-list/$i/lang")
            val title = MPVLib.getPropertyString("track-list/$i/title")
            val codec = MPVLib.getPropertyString("track-list/$i/codec")
            val selected = MPVLib.getPropertyBoolean("track-list/$i/selected") ?: false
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
                width = MPVLib.getPropertyInt("track-list/$i/demux-w"),
                height = MPVLib.getPropertyInt("track-list/$i/demux-h"),
            )
        }
        _tracks.value = list
    }
}
