package com.netvio.ui.player.engine

import android.view.View
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

// Player engine layer: one contract, two engines (MPV
// default, Exo second). Only the picked engine is ever
// instantiated (see EngineFactory); the idle engine does
// not exist, so its native libs never load.
//
// Seeking scope: the UI owns seek increments, the seekbar
// and scrub behaviour, and simply calls seekTo(targetMs).
// There is no central seek handler and no exact/keyframe
// flag on this interface. The Exo engine applies its own
// seek-during-playback fix rules internally (exact vs
// keyframe, far-seek coalescing); the MPV engine seeks
// with its own engine seek (hr-seek is on in its options)
// plus a seek-failure recovery reload.

enum class EngineKind { MPV, EXO }

enum class TrackKind { AUDIO, SUBTITLE, VIDEO }

enum class EnginePlaybackState { IDLE, LOADING, READY, ENDED, ERROR }

// Mirrors the core StreamSource subtitle shape
// (url/language/name/mimeType/headers) without depending
// on the core model from the engine layer.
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
// when building an EngineLoadRequest.
data class DrmConfig(
    val scheme: String = "clearkey",
    val licenseUrl: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val clearKeys: Map<String, String> = emptyMap(),
)

data class EngineLoadRequest(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val startMs: Long = 0L,
    val externalSubtitles: List<ExternalSubtitle> = emptyList(),
    val isLive: Boolean = false,
    val drm: DrmConfig? = null,
    // Optional explicit User-Agent; when null, a User-Agent
    // entry in headers wins, else EngineDefaults.DEFAULT_UA.
    val userAgent: String? = null,
    val playWhenReady: Boolean = true,
)

// id is engine-scoped and only meaningful for
// selectTrack() on the engine that emitted it:
// MPV "audio:<id>" / "sub:<id>" / "video:<id>",
// Exo "audio:<group>:<index>" etc. Both engines also
// accept selectTrack("video:auto") for auto quality.
data class EngineTrack(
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
// -1 when the engine does not know them.
data class EngineCue(
    val text: String,
    val startMs: Long,
    val endMs: Long,
)

data class EngineVideoSize(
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

sealed interface EngineEvent {
    data object Ready : EngineEvent
    data object FirstFrame : EngineEvent
    data object Ended : EngineEvent
    data class Error(val message: String, val httpCode: Int = 0) : EngineEvent
}

// Decoder mode strings, same values the settings layer
// persists. MPV: hwplus = mediacodec + mediacodec_embed,
// hw = mediacodec-copy + gpu, auto = auto-copy + gpu
// (mpv picks, falls back), sw = hwdec no + gpu.
// Exo: sw = FFmpeg extension renderers (applied when the
// player is created; see ExoEngine), others = hardware
// first with FFmpeg fallback.
object DecoderModes {
    const val AUTO = "auto"
    const val HW = "hw"
    const val HW_PLUS = "hwplus"
    const val SW = "sw"

    fun normalize(mode: String?): String = when (mode?.trim()?.lowercase()) {
        HW -> HW
        HW_PLUS, "hw+", "hw_plus" -> HW_PLUS
        SW -> SW
        else -> AUTO
    }
}

// Aspect mode strings. MPV applies them through mpv
// properties on the gpu VO; on mediacodec_embed (HW+) and
// on Exo the surface box / view transform is the UI's
// job, the engine only keeps the baseline fit.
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

object EngineDefaults {
    const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
}

interface PlayerEngine {
    val kind: EngineKind

    val positionMs: StateFlow<Long>
    val durationMs: StateFlow<Long>
    // End of the buffered window as a media time (not a
    // duration ahead of position).
    val bufferedMs: StateFlow<Long>
    val isPlaying: StateFlow<Boolean>
    val isBuffering: StateFlow<Boolean>
    val playbackState: StateFlow<EnginePlaybackState>
    val error: StateFlow<String?>
    val tracks: StateFlow<List<EngineTrack>>
    // Currently displayed caption cues (empty when none).
    val cues: StateFlow<List<EngineCue>>
    val videoSize: StateFlow<EngineVideoSize?>
    // Actual running video decoder name (MPV
    // hwdec-current, Exo decoder init), null unknown.
    val activeDecoderName: StateFlow<String?>

    // Ready / FirstFrame / Ended / Error, once per load.
    val events: SharedFlow<EngineEvent>

    // view must be a SurfaceView for both engines.
    fun attachSurface(view: View)
    fun detachSurface()

    fun load(request: EngineLoadRequest)
    fun play()
    fun pause()

    // Plain target seek. Exact-vs-keyframe and far-seek
    // coalescing are Exo-internal; MPV seeks plainly.
    // A paused seek stays paused; seeking back from ENDED
    // resumes.
    fun seekTo(ms: Long)

    fun setSpeed(speed: Float)
    // 0..1. Mute is separate so unmute restores volume.
    fun setVolume(volume: Float)
    fun setMuted(muted: Boolean)

    fun selectTrack(trackId: String)
    fun disableSubtitles()

    // Audio Auto reset: a null trackId clears any manual
    // audio pick and returns selection to the engine
    // default (Hindi auto-pick where the engine has one).
    // A non-null id is a plain selectTrack() for that
    // engine track. Both engines also accept
    // selectTrack("audio:auto") with the same meaning.
    fun selectAudioTrack(trackId: String?) {
        selectTrack(trackId ?: "audio:auto")
    }

    // Embedded-subtitle delay in ms: positive delays the
    // subtitles (they appear later), negative shows them
    // earlier. MPV applies it via the sub-delay property;
    // Exo offsets its cue feed. External sidecar cues are
    // offset by the UI layer instead, never both.
    fun setSubtitleDelayMs(delayMs: Long) {}

    fun setDecoderMode(mode: String)
    fun setAspectMode(mode: String)

    // Dialogue boost (level 0=off, 1=low, 2=medium,
    // 3=high) + Night Mode DRC. Live-toggleable on both
    // engines during playback.
    fun setAudioDsp(dialogueBoostLevel: Int, nightModeDrc: Boolean) {}

    // Playback buffer size setting (MB, default 50).
    // Scales each engine's buffering around its proven
    // default, which is the 50 MB position. MPV applies
    // live; Exo reads it at player creation (next
    // session), LoadControl is construction-time.
    fun setBufferSizeMb(sizeMb: Int) {}

    // Audio passthrough setting (Dolby/DTS bitstream to
    // a receiver). MPV applies live via audio-spdif; Exo
    // reads it at player creation (next session). Only
    // has an effect with HDMI/AVR output; the phone
    // speaker always gets decoded audio.
    fun setAudioPassthrough(enabled: Boolean) {}

    // Memory-pressure hook (ComponentCallbacks2 levels).
    // MPV sheds its demuxer ceilings; Exo ignores it.
    fun onTrimMemory(level: Int) {}

    fun release()
}
