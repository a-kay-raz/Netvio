package com.netvio.ui.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build

/**
 * Audio-focus policy for playback, shared by both engines:
 *  - LOSS_TRANSIENT_CAN_DUCK (notification / navigation prompt): duck volume
 *    to [DUCK_FACTOR] instead of pausing, restore on GAIN.
 *  - LOSS_TRANSIENT (phone call, another app's short playback): pause, and
 *    auto-resume on GAIN only if we were the ones who paused it.
 *  - LOSS (another app took focus for good): pause, never auto-resume.
 *  - GAIN: restore volume and resume a transient pause.
 *
 * The owner supplies engine callbacks; [isPlaying] is read at the moment of
 * the interruption so a user pause is never overridden by auto-resume.
 */
class AudioFocusController(
    context: Context,
    private val isPlaying: () -> Boolean,
    private val onPause: () -> Unit,
    private val onResume: () -> Unit,
    /** factor 1f = normal volume, [DUCK_FACTOR] = ducked. */
    private val onDuckVolume: (Float) -> Unit
) {
    private val appContext = context.applicationContext
    private var focusRequest: AudioFocusRequest? = null
    private var pausedByTransientLoss = false
    private var ducked = false

    // True while we hold focus. requestFocus() is called on
    // every isPlaying false->true edge, and Exo toggles
    // isPlaying around every seek's buffering phase, so a
    // seek re-requested focus with a brand-new request and
    // listener each time. The system then delivered
    // AUDIOFOCUS_LOSS to the previous listener -- our own
    // onFocusChange -- which paused the engine: seek on
    // Exo landed paused and never resumed. MPV keeps
    // isPlaying true through seek buffering, so it never
    // re-requested. Holding focus must be idempotent.
    private var focusHeld = false

    fun requestFocus(): Boolean {
        if (focusHeld) return true
        val am = audioManager() ?: return false
        val granted = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener { change -> onFocusChange(change) }
                    .build()
                focusRequest = request
                am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    { change -> onFocusChange(change) },
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN
                ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        } catch (_: Throwable) {
            false
        }
        focusHeld = granted
        return granted
    }

    fun abandonFocus() {
        val am = audioManager() ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
            }
        } catch (_: Throwable) {
        }
        focusRequest = null
        focusHeld = false
        pausedByTransientLoss = false
        if (ducked) {
            ducked = false
            onDuckVolume(1f)
        }
    }

    /** Call when the user pauses/plays manually so auto-resume stays honest. */
    fun onUserPlaybackChanged() {
        pausedByTransientLoss = false
    }

    internal fun onFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (isPlaying() && !ducked) {
                    ducked = true
                    onDuckVolume(DUCK_FACTOR)
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (ducked) {
                    ducked = false
                    onDuckVolume(1f)
                }
                if (isPlaying()) {
                    pausedByTransientLoss = true
                    onPause()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                // Permanent loss: the next play must
                // re-request instead of assuming we hold it.
                focusHeld = false
                if (ducked) {
                    ducked = false
                    onDuckVolume(1f)
                }
                pausedByTransientLoss = false
                if (isPlaying()) onPause()
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (ducked) {
                    ducked = false
                    onDuckVolume(1f)
                }
                if (pausedByTransientLoss) {
                    pausedByTransientLoss = false
                    onResume()
                }
            }
        }
    }

    private fun audioManager(): AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    companion object {
        const val DUCK_FACTOR = 0.2f
    }
}
