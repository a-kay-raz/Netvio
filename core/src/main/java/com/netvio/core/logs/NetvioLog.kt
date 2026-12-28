package com.netvio.core.logs

import android.os.Process
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * In-app log buffers, split into player logs and app logs.
 *
 * Existing android.util.Log calls across the app are captured by reading
 * this process's own logcat stream (an app may read its own logs), then
 * classified by tag/message. Direct [player]/[app] calls add events that
 * are not otherwise logged. Each buffer is a ring capped at [MAX_LINES].
 * Secrets are redacted before a line is stored.
 */
object NetvioLog {

    const val MAX_LINES = 2000

    data class LogLine(
        val timeMs: Long,
        val level: String,
        val tag: String,
        val message: String
    ) {
        fun formatted(): String =
            "${timeFormat.format(Date(timeMs))} $level/$tag: $message"
    }

    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val _playerLines = MutableStateFlow<List<LogLine>>(emptyList())
    val playerLines: StateFlow<List<LogLine>> = _playerLines.asStateFlow()

    private val _appLines = MutableStateFlow<List<LogLine>>(emptyList())
    val appLines: StateFlow<List<LogLine>> = _appLines.asStateFlow()

    @Volatile
    private var installed = false

    fun player(level: String, tag: String, message: String) =
        add(_playerLines, level, tag, message)

    /** Direct player event; playback must never leave the tab empty. */
    fun playerEvent(message: String) = player("I", "NetvioPlayer", message)

    fun playerError(message: String) = player("E", "NetvioPlayer", message)

    /** Host only, never the full stream URL (paths can carry tokens). */
    fun hostOf(url: String): String =
        runCatching { java.net.URI(url).host }.getOrNull() ?: "unknown-host"

    fun app(level: String, tag: String, message: String) =
        add(_appLines, level, tag, message)

    fun clearPlayer() {
        _playerLines.value = emptyList()
    }

    fun clearApp() {
        _appLines.value = emptyList()
    }

    fun playerText(): String = _playerLines.value.joinToString("\n") { it.formatted() }

    fun appText(): String = _appLines.value.joinToString("\n") { it.formatted() }

    private fun add(
        flow: MutableStateFlow<List<LogLine>>,
        level: String,
        tag: String,
        message: String
    ) {
        val line = LogLine(
            timeMs = System.currentTimeMillis(),
            level = level,
            tag = tag,
            message = redact(message).take(2000)
        )
        synchronized(flow) {
            val next = flow.value + line
            flow.value = if (next.size > MAX_LINES) next.takeLast(MAX_LINES) else next
        }
    }

    /** Strip query strings and secret-looking values before storage. */
    fun redact(raw: String): String {
        var out = raw
        // URL query strings can carry keys/tokens: keep scheme+host+path only.
        out = URL_QUERY.replace(out) { it.groupValues[1] + "?…" }
        out = SECRET_KV.replace(out) { it.groupValues[1] + "=…" }
        out = BEARER.replace(out, "Bearer …")
        return out
    }

    private val URL_QUERY = Regex("""(https?://[^\s?]+)\?[^\s]*""")
    private val SECRET_KV =
        Regex("""(?i)\b(token|api[_-]?key|apikey|password|secret|authorization|cookie)\s*[:=]\s*[^\s,;]+""")
    private val BEARER = Regex("""(?i)Bearer\s+[A-Za-z0-9._\-]+""")

    private val playerTagHints = listOf(
        "mpv", "exo", "player", "p2p", "torrent", "audiodsp", "playback",
        "media3", "nextlib", "cast", "dlna", "subtitle", "netvioplayer"
    )
    private val playerMessageHints = listOf(
        "mpv_log", "startup watchdog", "surface not valid", "black screen",
        "buffering", "seek", "first frame", "playback error", "decoder"
    )

    private fun isPlayerLine(tag: String, message: String): Boolean {
        val t = tag.lowercase()
        if (playerTagHints.any { t.contains(it) }) return true
        val m = message.lowercase()
        return playerMessageHints.any { m.contains(it) }
    }

    /**
     * Start capturing this process's logcat stream and record uncaught
     * crashes into the app buffer before the previous handler runs.
     */
    fun install() {
        if (installed) return
        installed = true

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            app("E", "Crash", "${thread.name}: ${error.javaClass.simpleName}: ${error.message}")
            error.stackTrace.take(12).forEach { app("E", "Crash", "  at $it") }
            previous?.uncaughtException(thread, error)
        }

        app("I", "Netvio", "App started, log capture on")
        Thread({ readLogcat() }, "netvio-logcat").apply {
            isDaemon = true
            start()
        }
    }

    // threadtime: "12-28 13:56:01.123  1234  5678 W NetvioMPV: message"
    private val logcatLine = Regex(
        """^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3}\s+\d+\s+\d+\s+([VDIWEF])\s+([^:]+):\s?(.*)$"""
    )

    private fun readLogcat() {
        try {
            val process = Runtime.getRuntime().exec(
                arrayOf("logcat", "-v", "threadtime", "--pid=${Process.myPid()}", "-T", "1")
            )
            process.inputStream.bufferedReader().forEachLine { raw ->
                val match = logcatLine.find(raw) ?: return@forEachLine
                val (level, tag, message) = match.destructured
                val cleanTag = tag.trim()
                // Skip chatty framework noise that is not ours to debug.
                if (cleanTag.startsWith("chatty") || cleanTag == "Process") return@forEachLine
                if (isPlayerLine(cleanTag, message)) {
                    player(level, cleanTag, message)
                } else {
                    app(level, cleanTag, message)
                }
            }
        } catch (_: Throwable) {
            app("W", "Netvio", "Logcat capture unavailable, direct logs only")
        }
    }
}
