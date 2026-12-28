package com.netvio.ui.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.netvio.core.model.StreamSource

data class ExternalPlayerOption(
    val id: String,
    val name: String,
    val packageName: String? = null
)

object ExternalPlaybackHelper {

    val POPULAR_PLAYERS = listOf(
        ExternalPlayerOption("vlc", "VLC for Android", "org.videolan.vlc"),
        ExternalPlayerOption("mx", "MX Player", "com.mxtech.videoplayer.ad"),
        ExternalPlayerOption("just", "Just Player", "com.brouken.player"),
        ExternalPlayerOption("mpv", "MPV-Android", "is.xyz.mpv"),
        ExternalPlayerOption("nova", "Nova Video Player", "org.courville.nova"),
        ExternalPlayerOption("system", "System App Chooser", null)
    )

    /**
     * Launches [streamSource] in an external player, carrying the current
     * [positionMs] and the selected [subtitleUrl] using each player's own
     * intent extras (MX: position Int ms + subs Uri[]; VLC: position Long ms
     * + subtitles_location; mpv-android: position Int seconds). [onLaunched]
     * fires after a successful start so the caller can pause local playback.
     */
    fun launchExternalPlayer(
        context: Context,
        streamSource: StreamSource,
        title: String,
        playerOption: ExternalPlayerOption = ExternalPlayerOption("system", "System App Chooser", null),
        positionMs: Long = 0L,
        subtitleUrl: String? = null,
        subtitleLabel: String? = null,
        onLaunched: (() -> Unit)? = null,
        onError: ((String) -> Unit)? = null
    ): Boolean {
        try {
            val uri = Uri.parse(streamSource.url)
            val mimeType = if (streamSource.isM3u8 || streamSource.url.contains(".m3u8")) {
                "application/x-mpegURL"
            } else if (streamSource.url.contains(".mpd")) {
                "application/dash+xml"
            } else {
                "video/*"
            }

            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

                putExtra("title", title)
                putExtra("video_title", title)

                // Inject HTTP headers for VLC / MX Player / Just Player
                if (streamSource.headers.isNotEmpty()) {
                    val headersArray = streamSource.headers.flatMap { listOf(it.key, it.value) }.toTypedArray()
                    putExtra("headers", headersArray)

                    // MX Player specific headers
                    val headersFormatted = streamSource.headers.entries.joinToString("\n") { "${it.key}: ${it.value}" }
                    putExtra("extra_headers", headersFormatted)

                    streamSource.headers["Referer"]?.let { putExtra("referer", it) }
                    streamSource.headers["User-Agent"]?.let { putExtra("user_agent", it) }
                }

                // Resume position + external subtitle, per-player extras.
                val subUri = subtitleUrl?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
                when (playerOption.id) {
                    "mx" -> {
                        if (positionMs > 0L) putExtra("position", positionMs.toInt())
                        if (subUri != null) {
                            putExtra("subs", arrayOf(subUri))
                            putExtra("subs.name", arrayOf(subtitleLabel ?: "Subtitles"))
                            putExtra("subs.enable", true)
                        }
                    }
                    "vlc" -> {
                        if (positionMs > 0L) putExtra("position", positionMs)
                        if (subUri != null) putExtra("subtitles_location", subUri.toString())
                    }
                    "mpv" -> {
                        if (positionMs > 0L) putExtra("position", (positionMs / 1000L).toInt())
                        if (subUri != null) putExtra("subs", arrayOf(subUri))
                    }
                    else -> {
                        // Just Player / Nova / chooser: ms position + common sub keys.
                        if (positionMs > 0L) putExtra("position", positionMs.toInt())
                        if (subUri != null) {
                            putExtra("subtitles_location", subUri.toString())
                            putExtra("subtitle_url", subUri.toString())
                            putExtra("subs", arrayOf(subUri))
                        }
                    }
                }
                if (subUri != null &&
                    (subUri.scheme == "content" || subUri.scheme == "file")
                ) {
                    // Let the external player read a local sidecar subtitle.
                    clipData = android.content.ClipData.newRawUri("subtitle", subUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }

                if (!playerOption.packageName.isNullOrBlank()) {
                    setPackage(playerOption.packageName)
                }
            }

            // Check if application is installed
            val packageManager = context.packageManager
            val activities = packageManager.queryIntentActivities(intent, 0)
            if (activities.isEmpty() && !playerOption.packageName.isNullOrBlank()) {
                onError?.invoke("${playerOption.name} is not installed")
                return false
            }

            if (playerOption.packageName.isNullOrBlank()) {
                val chooser = Intent.createChooser(intent, "Play stream with...")
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(chooser)
            } else {
                context.startActivity(intent)
            }
            onLaunched?.invoke()
            return true
        } catch (e: Exception) {
            android.util.Log.w("ExternalPlaybackHelper", "Failed to launch external player", e)
            onError?.invoke("Unable to launch external player")
            return false
        }
    }
}
