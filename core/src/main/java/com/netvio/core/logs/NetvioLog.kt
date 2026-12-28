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

    /**
     * Classification rule: player logs tab = ALL player logs, app logs tab =
     * ALL app logs, unclassified = app. Order matters:
     *
     * 1. Crash lines always go to app, even when the stack names player
     *    classes (AndroidRuntime / FATAL EXCEPTION).
     * 2. Exact tags from this codebase (grepped, every Log tag) win over
     *    keyword hints, so e.g. Supabase "playback batch" sync lines and
     *    MediaDetails "cast load" (cast members) stay in app, while every
     *    PlayerViewModel / engine / subtitle / P2P line stays in player.
     * 3. Unknown tags (library/framework/plugin logs in our process) fall
     *    back to player tag/message keyword hints.
     * 4. Anything else is app. Nothing is dropped.
     */
    private val playerTags = setOf(
        // This codebase
        "netvioplayer", "playerviewmodel", "netviompv", "netvioexo",
        "audiodspmanager", "externalplaybackhelper", "externalsubtitleengine",
        "subtitleparser", "asssubtitleparser", "p2pstreamingengine",
        "netviop2pdiag",
        // Stream-source / trailer data source feeding a player surface
        "refreshablesource", "ytchunkedds"
    )

    private val appTags = setOf(
        // This codebase (MainActivity is mixed, handled below)
        "configbackupmanager", "appdatabase", "atomicjsonstore",
        "mediasyncmanager", "supabasesyncmanager", "supabaserestclient",
        "downloaddiag", "downloadengine", "downloadrepository",
        "downloadservice", "mediadetailsviewmodel", "homeviewmodel",
        "searchviewmodel", "cs3addonsviewmodel", "cs3manager",
        "storagesettings", "cloudflarekiller", "addonmetaparser",
        "euth_cf_spike", "tmdbbridge", "imagecroputils",
        "inappyoutubeextractor",
        // Direct NetvioLog / crash handler
        "netvio", "crash"
    )

    // Unknown-tag fallback: library/framework player tags (media3,
    // libmpv/ffmpeg, NextLib, MediaCodec, cast, surface, audio).
    private val playerTagHints = listOf(
        "mpv", "player", "playback", "media3", "nextlib", "ffmpeg",
        "mediacodec", "acodec", "ccodec", "decoder", "surface", "subtitle",
        "torrent", "p2p", "audiodsp", "chromecast", "mediarouter",
        "dlna", "audiotrack", "watchdog", "failover"
    )

    // "cast"/"exo" as plain substrings would also match Podcast/Broadcast
    // and unrelated exo* names, so they get shape checks instead.
    private fun isPlayerTagHint(t: String): Boolean {
        if (playerTagHints.any { t.contains(it) }) return true
        if (t.startsWith("exo") || t.contains("exoplayer")) return true
        if (t.contains("podcast") || t.contains("broadcast") ||
            t.contains("forecast")
        ) return false
        return t.startsWith("cast") || t.endsWith("cast") ||
            t.contains("castsession") || t.contains("castdevice") ||
            t.contains("castsocket")
    }

    private val playerMessageHints = listOf(
        "mpv", "libmpv", "exoplayer", "media3", "nextlib", "ffmpeg",
        "mediacodec", "decoder", "hwdec", "buffering", "rebuffer",
        "seek", "seeking", "subtitle", "opensubtitles", "torrent",
        "magnet:", "failover", "watchdog", "audio dsp", "audiodsp",
        "playback", "picture-in-picture", "picture in picture",
        "chromecast", "cast session", "cast device", "google cast",
        "dlna", "first frame", "black screen", "no frame",
        "dropped frames", "surface not valid", "surfaceview",
        "surfacecreated", "surfacedestroyed", "surfacechanged",
        "video surface", "surface is null", "surface abandoned"
    )

    // Short keywords need word boundaries: "pip" must not match
    // "pipeline", "p2p"/"dsp"/"exo" must not match inside other words.
    private val playerMessagePatterns = listOf(
        Regex("""\bpip\b"""),
        Regex("""\bp2p\b"""),
        Regex("""\bdsp\b"""),
        Regex("""\bexo\b"""),
        Regex("""\bcasting\b""")
    )

    private fun isPlayerLine(tag: String, message: String): Boolean {
        val t = tag.lowercase()
        val m = message.lowercase()
        // 1. Crash stack stays in app, player frames included.
        if (t == "androidruntime" || t == "crash" ||
            m.startsWith("fatal exception")
        ) return false
        // 2. Exact codebase tags.
        if (t in playerTags) return true
        if (t == "mainactivity") {
            // Mixed tag: PiP is player, OAuth/deep links are app.
            return playerMessagePatterns[0].containsMatchIn(m) ||
                m.contains("picture-in-picture") ||
                m.contains("picture in picture")
        }
        if (t in appTags) return false
        // 3. Unknown tags: keyword hints.
        if (isPlayerTagHint(t)) return true
        if (playerMessageHints.any { m.contains(it) }) return true
        return playerMessagePatterns.any { it.containsMatchIn(m) }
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
            // Full stack incl. causes, in app logs (capped, not truncated
            // to the top frames where the root cause is usually missing).
            error.stackTraceToString().lineSequence().take(60)
                .forEach { app("E", "Crash", it) }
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
                // Nothing dropped: unclassified (incl. chatty/Process
                // framework lines) lands in app logs via isPlayerLine.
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
