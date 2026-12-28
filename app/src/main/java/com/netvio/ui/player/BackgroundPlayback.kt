package com.netvio.ui.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.netvio.MainActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Background-audio coordination. The player ViewModel owns the engine; this
 * object only carries the setting mirror + notification callbacks and starts
 * / stops the media-playback foreground service that keeps the process (and
 * therefore audio) alive while the app is in the background.
 *
 * Wiring expected from the player:
 *  - mirror the "Background audio" preference into [setEnabled],
 *  - register [onTogglePlayPause]/[onStopPlayback]/[isPlaying] while a
 *    stream is loaded,
 *  - on app-stop while playing: if [isEnabled] call [start] and do NOT
 *    pause; otherwise pause as before,
 *  - on return to foreground / playback end: call [stop].
 */
object BackgroundPlaybackController {

    private val _isEnabled = MutableStateFlow(false)
    val isEnabled: StateFlow<Boolean> = _isEnabled.asStateFlow()

    private val _isServiceRunning = MutableStateFlow(false)
    val isServiceRunning: StateFlow<Boolean> = _isServiceRunning.asStateFlow()

    var onTogglePlayPause: (() -> Unit)? = null
    var onStopPlayback: (() -> Unit)? = null
    var isPlaying: () -> Boolean = { false }
    var currentTitle: () -> String = { "Netvio" }
    var positionMs: () -> Long = { 0L }
    var durationMs: () -> Long = { 0L }
    @Volatile var inBackground: Boolean = false

    fun setEnabled(enabled: Boolean) {
        _isEnabled.value = enabled
    }

    fun isEnabled(): Boolean = _isEnabled.value

    /** True when playback should keep going (audio only) on app-stop. */
    fun shouldKeepPlayingInBackground(): Boolean = _isEnabled.value && isPlaying()

    fun start(context: Context, background: Boolean = false) {
        inBackground = background
        com.netvio.core.logs.NetvioLog.playerEvent(
            "Playback FGS start background=$background"
        )
        val intent = Intent(context, BackgroundAudioService::class.java)
            .setAction(BackgroundAudioService.ACTION_START)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (_: Throwable) {
            // Background FGS start restrictions: playback continues without
            // the service until the OS reclaims the process.
        }
    }

    fun stop(context: Context) {
        try {
            context.startService(
                Intent(context, BackgroundAudioService::class.java)
                    .setAction(BackgroundAudioService.ACTION_STOP)
            )
        } catch (_: Throwable) {
        }
    }

    fun refreshNotification(context: Context) {
        if (!_isServiceRunning.value) return
        try {
            context.startService(
                Intent(context, BackgroundAudioService::class.java)
                    .setAction(BackgroundAudioService.ACTION_REFRESH)
            )
        } catch (_: Throwable) {
        }
    }

    internal fun setServiceRunning(running: Boolean) {
        _isServiceRunning.value = running
    }

    fun clearCallbacks() {
        onTogglePlayPause = null
        onStopPlayback = null
        isPlaying = { false }
        currentTitle = { "Netvio" }
        positionMs = { 0L }
        durationMs = { 0L }
        inBackground = false
    }
}

/**
 * Media-playback foreground service for background audio. Holds no player
 * itself — the engine keeps running in the app process; this service only
 * provides the ongoing notification (play/pause + stop) and the FGS
 * protection against process reclaim.
 */
class BackgroundAudioService : Service() {

    private var mediaSession: MediaSessionCompat? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return try {
            handleStartCommand(intent)
        } catch (_: Throwable) {
            // Never crash playback for a notification failure.
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Throwable) {
            }
            stopSelf()
            BackgroundPlaybackController.setServiceRunning(false)
            START_NOT_STICKY
        }
    }

    private fun handleStartCommand(intent: Intent?): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                BackgroundPlaybackController.setServiceRunning(false)
                return START_NOT_STICKY
            }
            ACTION_TOGGLE -> {
                try { BackgroundPlaybackController.onTogglePlayPause?.invoke() } catch (_: Throwable) {}
                showNotification()
                return START_STICKY
            }
            ACTION_STOP_PLAYBACK -> {
                try { BackgroundPlaybackController.onStopPlayback?.invoke() } catch (_: Throwable) {}
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                BackgroundPlaybackController.setServiceRunning(false)
                return START_NOT_STICKY
            }
            else -> {
                showNotification()
                BackgroundPlaybackController.setServiceRunning(true)
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        try {
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (_: Throwable) {
        }
        mediaSession = null
        BackgroundPlaybackController.setServiceRunning(false)
        super.onDestroy()
    }

    private fun ensureMediaSession(): MediaSessionCompat {
        mediaSession?.let { return it }
        val session = MediaSessionCompat(this, "NetvioPlayback")
        session.setCallback(object : MediaSessionCompat.Callback() {
            override fun onPlay() {
                try { BackgroundPlaybackController.onTogglePlayPause?.invoke() } catch (_: Throwable) {}
                showNotification()
            }
            override fun onPause() {
                try { BackgroundPlaybackController.onTogglePlayPause?.invoke() } catch (_: Throwable) {}
                showNotification()
            }
            override fun onStop() {
                try { BackgroundPlaybackController.onStopPlayback?.invoke() } catch (_: Throwable) {}
                showNotification()
            }
        })
        session.isActive = true
        mediaSession = session
        return session
    }

    private fun showNotification() {
        createChannel(this)
        val session = ensureMediaSession()
        val playing = BackgroundPlaybackController.isPlaying()
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, BackgroundPlaybackController.currentTitle().ifBlank { "Netvio" })
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, BackgroundPlaybackController.durationMs().coerceAtLeast(0L))
                .build()
        )
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or PlaybackStateCompat.ACTION_STOP or PlaybackStateCompat.ACTION_PLAY_PAUSE)
                .setState(
                    if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                    BackgroundPlaybackController.positionMs().coerceAtLeast(0L),
                    if (playing) 1f else 0f
                )
                .build()
        )
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val playing = BackgroundPlaybackController.isPlaying()
        val title = BackgroundPlaybackController.currentTitle().ifBlank { "Netvio" }

        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        fun servicePendingIntent(requestCode: Int, action: String): PendingIntent =
            PendingIntent.getService(
                this, requestCode,
                Intent(this, BackgroundAudioService::class.java).setAction(action),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(if (playing && BackgroundPlaybackController.inBackground) "Playing in background" else if (playing) "Playing" else "Paused")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setStyle(androidx.media.app.NotificationCompat.MediaStyle().setMediaSession(ensureMediaSession().sessionToken))
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (playing) "Pause" else "Play",
                servicePendingIntent(1, ACTION_TOGGLE)
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Stop",
                servicePendingIntent(2, ACTION_STOP_PLAYBACK)
            )
            .build()
    }

    companion object {
        const val ACTION_START = "com.netvio.action.BACKGROUND_AUDIO_START"
        const val ACTION_STOP = "com.netvio.action.BACKGROUND_AUDIO_STOP"
        const val ACTION_REFRESH = "com.netvio.action.BACKGROUND_AUDIO_REFRESH"
        const val ACTION_TOGGLE = "com.netvio.action.BACKGROUND_AUDIO_TOGGLE"
        const val ACTION_STOP_PLAYBACK = "com.netvio.action.BACKGROUND_AUDIO_STOP_PLAYBACK"
        private const val CHANNEL_ID = "netvio_background_audio"
        private const val NOTIFICATION_ID = 4711

        fun createChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Background playback",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Controls for audio playing in the background"
                    setShowBadge(false)
                }
            )
        }
    }
}
