package com.netvio.core.logs

import android.content.Context
import android.os.Process
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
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
 *
 * Both buffers are also appended to files under filesDir/logs as each
 * line arrives (write-through, no buffering): a native crash / process
 * death loses the in-memory buffers, and the last lines before the
 * crash are exactly the ones needed. On the next start the previous
 * session's lines are loaded back above a session marker. Files rotate
 * at [MAX_FILE_BYTES] (one .1 generation kept).
 */
object NetvioLog {

    const val MAX_LINES = 2000

    private const val MAX_FILE_BYTES = 1_500_000L

    private const val SESSION_MARKER =
        "----- previous session above, current session below -----"

    data class LogLine(
        val timeMs: Long,
        val level: String,
        val tag: String,
        val message: String
    ) {
        fun formatted(): String =
            "${timeFormat.get()!!.format(Date(timeMs))} $level/$tag: $message"
    }

    // SimpleDateFormat is not thread-safe and formatted() runs on
    // the append thread, UI thread and share/copy callers at once.
    private val timeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }

    private val _playerLines = MutableStateFlow<List<LogLine>>(emptyList())
    val playerLines: StateFlow<List<LogLine>> = _playerLines.asStateFlow()

    private val _appLines = MutableStateFlow<List<LogLine>>(emptyList())
    val appLines: StateFlow<List<LogLine>> = _appLines.asStateFlow()

    @Volatile
    private var installed = false

    // Append targets, set by install(context). Null until then:
    // lines before install stay in memory only (install runs first
    // in Application.onCreate, so this is just a safety net).
    @Volatile
    private var playerFile: File? = null

    @Volatile
    private var appFile: File? = null

    private val fileLock = Any()

    // Bumped on clear: appends/restores queued before a clear must
    // not resurrect cleared lines into memory or the file.
    @Volatile
    private var playerGeneration = 0L

    @Volatile
    private var appGeneration = 0L

    // File appends run here, never on the caller's thread: direct
    // player/app log calls happen on the main thread (player events,
    // settings), and open/write/close per line there is startup and
    // playback jank. Single thread keeps file order = call order.
    // Crash lines bypass this (see install) so the stack is on disk
    // before the process dies.
    private val appendExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "netvio-log-append").apply { isDaemon = true }
        }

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
        synchronized(_playerLines) {
            playerGeneration++
            _playerLines.value = emptyList()
        }
        clearFile(playerFile)
    }

    fun clearApp() {
        synchronized(_appLines) {
            appGeneration++
            _appLines.value = emptyList()
        }
        clearFile(appFile)
    }

    private fun clearFile(file: File?) {
        file ?: return
        synchronized(fileLock) {
            runCatching { file.writeText("") }
            runCatching { File(file.path + ".1").delete() }
        }
    }

    fun playerText(): String = _playerLines.value.joinToString("\n") { it.formatted() }

    fun appText(): String = _appLines.value.joinToString("\n") { it.formatted() }

    private fun add(
        flow: MutableStateFlow<List<LogLine>>,
        level: String,
        tag: String,
        message: String,
        syncFile: Boolean = false
    ) {
        val line = LogLine(
            timeMs = System.currentTimeMillis(),
            level = level,
            tag = tag,
            // One physical line per entry, so the persisted
            // file always parses back line by line.
            message = redact(message).replace('\n', ' ').take(2000)
        )
        synchronized(flow) {
            val next = flow.value + line
            flow.value = if (next.size > MAX_LINES) next.takeLast(MAX_LINES) else next
        }
        // Write-through append: the write syscall lands in the OS
        // page cache immediately, so the line survives process
        // death (native crash) even though it would not survive
        // power loss without fsync. Per-line fsync would stall
        // the logcat reader thread for no crash benefit.
        val target = if (flow === _playerLines) playerFile else appFile
        val generation = if (flow === _playerLines) playerGeneration else appGeneration
        if (syncFile) {
            appendToFile(target, line)
        } else {
            appendExecutor.execute {
                appendToFile(target, line, flow, generation)
            }
        }
    }

    /** Crash path only: line reaches disk before returning. */
    private fun appSync(level: String, tag: String, message: String) =
        add(_appLines, level, tag, message, syncFile = true)

    private fun appendToFile(
        file: File?,
        line: LogLine,
        flow: MutableStateFlow<List<LogLine>>? = null,
        generation: Long? = null
    ) {
        file ?: return
        synchronized(fileLock) {
            // Checked under fileLock, the same lock clearFile holds
            // while truncating, so a pre-clear append can never land
            // after the truncation.
            if (flow != null && generation != null) {
                val current = if (flow === _playerLines) playerGeneration else appGeneration
                if (current != generation) return
            }
            runCatching {
                if (file.length() > MAX_FILE_BYTES) {
                    val rotated = File(file.path + ".1")
                    rotated.delete()
                    file.renameTo(rotated)
                }
                FileOutputStream(file, true).use { out ->
                    out.write((line.formatted() + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }
        }
    }

    private val storedLine = Regex(
        """^(\d{2}):(\d{2}):(\d{2})\.(\d{3}) ([VDIWEF])/([^:]+): (.*)$"""
    )

    /** Previous session's lines from [file] (+ rotated .1), oldest first. */
    private fun loadPrevious(file: File): List<LogLine> {
        val lines = mutableListOf<LogLine>()
        for (source in listOf(File(file.path + ".1"), file)) {
            runCatching {
                if (!source.isFile) return@runCatching
                source.forEachLine(Charsets.UTF_8) { raw ->
                    val m = storedLine.find(raw) ?: return@forEachLine
                    val (h, min, sec, ms, level, tag, message) = m.destructured
                    lines += LogLine(
                        timeMs = ((h.toLong() * 60 + min.toLong()) * 60 +
                            sec.toLong()) * 1000 + ms.toLong(),
                        level = level,
                        tag = tag,
                        message = message
                    )
                }
            }
        }
        return lines.takeLast(MAX_LINES)
    }

    /** Strip query strings and secret-looking values before storage. */
    fun redact(raw: String): String {
        var out = raw
        // URL query strings can carry keys/tokens: keep scheme+host+path only.
        out = URL_QUERY.replace(out) { it.groupValues[1] + "?…" }
        out = MAGNET_QUERY.replace(out, "magnet:?…")
        out = SECRET_KV.replace(out) { it.groupValues[1] + "=…" }
        out = BEARER.replace(out, "Bearer …")
        out = BASIC_AUTH.replace(out, "Basic …")
        out = JWT.replace(out, "eyJ…")
        return out
    }

    private val URL_QUERY = Regex("""(https?://[^\s?]+)\?[^\s]*""")
    private val MAGNET_QUERY = Regex("""(?i)magnet:\?[^\s]*""")
    // Key names may be prefixed (access_token, refresh_token,
    // client_secret, pinHash) or JSON-quoted ("token": "..."):
    // a plain \b before the keyword misses both shapes.
    private val SECRET_KV =
        Regex(
            """(?i)["']?([A-Za-z0-9_\-]*(?:token|api[_-]?key|apikey|password|passwd|secret|authorization|cookie|pin(?:hash)?|otp|code[_-]?verifier|credential))["']?\s*[:=]\s*["']?[^\s,;"']+"""
        )
    private val BEARER = Regex("""(?i)Bearer\s+[A-Za-z0-9._\-]+""")
    private val BASIC_AUTH = Regex("""(?i)Basic\s+[A-Za-z0-9+/=]{8,}""")
    private val JWT = Regex("""eyJ[A-Za-z0-9_\-]+\.[A-Za-z0-9_\-]+\.[A-Za-z0-9_\-]+""")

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
        "netvioplayer", "playerviewmodel", "netvioexo",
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
    // ffmpeg, MediaCodec, cast, surface, audio).
    private val playerTagHints = listOf(
        "player", "playback", "media3", "ffmpeg",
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
        "exoplayer", "media3", "ffmpeg",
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
     * Previous session lines are restored from disk first, above a
     * session marker, so a crash that killed the process still
     * leaves its logs in Diagnostics on the next start. The crash
     * handler writes through app(), which appends synchronously,
     * so the stack is on disk before the previous handler runs.
     */
    fun install(context: Context) {
        if (installed) return
        installed = true

        var pFile: File? = null
        var aFile: File? = null
        runCatching {
            val dir = File(context.filesDir, "logs").apply { mkdirs() }
            pFile = File(dir, "player.log")
            aFile = File(dir, "app.log")
            playerFile = pFile
            appFile = aFile
        }.onFailure { pFile = null; aFile = null }
        // Previous-session restore reads up to ~3 MB of log files;
        // doing it inline put that disk+parse work on the cold-start
        // main thread before the first frame. Load it in the
        // background and merge it above whatever this session has
        // already logged (marker between the two sessions).
        val restorePlayer = pFile
        val restoreApp = aFile
        if (restorePlayer != null && restoreApp != null) {
            Thread({
                val playerGenAtStart = playerGeneration
                val appGenAtStart = appGeneration
                val prevPlayer = loadPrevious(restorePlayer)
                val prevApp = loadPrevious(restoreApp)
                fun merge(
                    flow: MutableStateFlow<List<LogLine>>,
                    prev: List<LogLine>,
                    generationAtStart: Long
                ) {
                    if (prev.isEmpty()) return
                    synchronized(flow) {
                        val current = if (flow === _playerLines) playerGeneration else appGeneration
                        if (current != generationAtStart) return
                        val marker = LogLine(
                            System.currentTimeMillis(), "I", "Netvio",
                            SESSION_MARKER
                        )
                        flow.value =
                            (prev + marker + flow.value).takeLast(MAX_LINES)
                    }
                }
                merge(_playerLines, prevPlayer, playerGenAtStart)
                merge(_appLines, prevApp, appGenAtStart)
            }, "netvio-log-restore").apply { isDaemon = true; start() }
        }

        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            appSync("E", "Crash", "${thread.name}: ${error.javaClass.simpleName}: ${error.message}")
            // Full stack incl. causes, in app logs (capped, not truncated
            // to the top frames where the root cause is usually missing).
            error.stackTraceToString().lineSequence().take(60)
                .forEach { appSync("E", "Crash", it) }
            previous?.uncaughtException(thread, error)
        }

        app("I", "Netvio", "App started, log capture on")
        // Why did the previous process die? Our own logs cannot say:
        // a low-memory / native kill leaves no line behind. The
        // system records it (API 30+); read the latest exit once
        // per start so the next kill is named, not guessed.
        Thread({ logPreviousExit(context) }, "netvio-exit-reason").apply {
            isDaemon = true
            start()
        }
        Thread({ readLogcat() }, "netvio-logcat").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Latest historical process exit (API 30+), logged to app logs
     * once per distinct exit: the same timestamp is not re-logged
     * on later starts. Runs off the main thread (binder call).
     */
    private fun logPreviousExit(context: Context) {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        runCatching {
            val am = context.getSystemService(
                android.app.ActivityManager::class.java
            ) ?: return
            val exit = am.getHistoricalProcessExitReasons(
                context.packageName, 0, 1
            ).firstOrNull() ?: return
            val prefs = context.getSharedPreferences(
                "netvio_log_state", Context.MODE_PRIVATE
            )
            if (prefs.getLong("last_exit_ts", 0L) == exit.timestamp) return
            prefs.edit().putLong("last_exit_ts", exit.timestamp).apply()

            val reason = when (exit.reason) {
                android.app.ApplicationExitInfo.REASON_UNKNOWN -> "UNKNOWN"
                android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
                android.app.ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
                android.app.ApplicationExitInfo.REASON_CRASH -> "CRASH"
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
                android.app.ApplicationExitInfo.REASON_ANR -> "ANR"
                android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE ->
                    "INITIALIZATION_FAILURE"
                android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE ->
                    "PERMISSION_CHANGE"
                android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE ->
                    "EXCESSIVE_RESOURCE_USAGE"
                android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
                android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
                android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
                android.app.ApplicationExitInfo.REASON_OTHER -> "OTHER"
                else -> "REASON_${exit.reason}"
            }
            val importance = when (exit.importance) {
                android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ->
                    "FOREGROUND"
                android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE ->
                    "FOREGROUND_SERVICE"
                android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE ->
                    "VISIBLE"
                android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE ->
                    "PERCEPTIBLE"
                android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE ->
                    "SERVICE"
                android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED ->
                    "CACHED"
                android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE ->
                    "GONE"
                else -> "IMPORTANCE_${exit.importance}"
            }
            val at = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                .format(Date(exit.timestamp))
            val level = when (exit.reason) {
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY,
                android.app.ApplicationExitInfo.REASON_CRASH,
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE,
                android.app.ApplicationExitInfo.REASON_ANR,
                android.app.ApplicationExitInfo.REASON_SIGNALED -> "W"
                else -> "I"
            }
            app(
                level, "Netvio",
                "Previous exit reason=$reason importance=${exit.importance}($importance) " +
                    "pssMb=${exit.pss / 1024} rssMb=${exit.rss / 1024} " +
                    "status=${exit.status} at=$at " +
                    "process=${exit.processName} desc=${exit.description ?: "-"}"
            )
        }
    }

    // threadtime: "12-28 13:56:01.123  1234  5678 W NetvioPlayer: message"
    private val logcatLine = Regex(
        """^\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d{3}\s+\d+\s+\d+\s+([VDIWEF])\s+([^:]+):\s?(.*)$"""
    )

    private fun readLogcat() {
        // The logcat process can die (buffer rotation, system
        // reclaim) while the app lives on: restart it with backoff
        // instead of silently losing capture for the whole session.
        var failures = 0
        while (true) {
            try {
                val process = Runtime.getRuntime().exec(
                    arrayOf("logcat", "-v", "threadtime", "--pid=${Process.myPid()}", "-T", "1")
                )
                var sawLine = false
                process.inputStream.bufferedReader().forEachLine { raw ->
                    sawLine = true
                    failures = 0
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
                if (!sawLine) failures++
            } catch (_: Throwable) {
                failures++
                if (failures == 1) {
                    app("W", "Netvio", "Logcat capture unavailable, direct logs only")
                }
            }
            try {
                Thread.sleep((1000L * failures.coerceIn(1, 10)).coerceAtMost(10_000L))
            } catch (_: InterruptedException) {
                return
            }
        }
    }
}
