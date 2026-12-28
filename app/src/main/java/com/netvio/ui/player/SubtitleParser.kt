package com.netvio.ui.player

import androidx.compose.ui.Alignment
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

typealias SubtitleCue = com.netvio.ui.player.subtitles.SubtitleCue

object SubtitleParser {

    private const val MAX_SUB_BYTES = 8 * 1024 * 1024

    /**
     * Sanitizes subtitle text by removing unpaired surrogates, NULL bytes,
     * and non-printable control characters that can crash Android TextPaint/Compose TextLayout.
     */
    fun sanitizeSubtitleText(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = java.lang.StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\u0000') {
                i++
                continue
            }
            if (ch.isHighSurrogate()) {
                if (i + 1 < raw.length && raw[i + 1].isLowSurrogate()) {
                    sb.append(ch)
                    sb.append(raw[i + 1])
                    i += 2
                    continue
                } else {
                    // Unpaired high surrogate - skip to avoid TextPaint crash
                    i++
                    continue
                }
            } else if (ch.isLowSurrogate()) {
                // Unpaired low surrogate - skip
                i++
                continue
            }
            sb.append(ch)
            i++
        }
        return sb.toString().trim()
    }

    private val namedEntities = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
        "nbsp" to " ", "hellip" to "…", "mdash" to "—", "ndash" to "–",
        "lsquo" to "‘", "rsquo" to "’", "ldquo" to "“", "rdquo" to "”",
        "laquo" to "«", "raquo" to "»", "copy" to "©", "reg" to "®",
        "deg" to "°", "plusmn" to "±", "times" to "×", "divide" to "÷",
        "eacute" to "é", "egrave" to "è", "agrave" to "à", "ccedil" to "ç",
        "ouml" to "ö", "uuml" to "ü", "auml" to "ä", "szlig" to "ß",
        "ntilde" to "ñ", "iexcl" to "¡", "iquest" to "¿", "middot" to "·",
        "bull" to "•", "trade" to "™", "euro" to "€", "pound" to "£",
        "cent" to "¢", "yen" to "¥", "sect" to "§", "para" to "¶"
    )

    /** Decodes HTML/XML entities: named (&amp; &hellip; …), decimal (&#39;) and hex (&#x27;). */
    fun decodeHtmlEntities(raw: String): String {
        if (!raw.contains('&')) return raw
        return Regex("""&(#x[0-9a-fA-F]+|#\d+|[a-zA-Z][a-zA-Z0-9]+);""").replace(raw) { m ->
            val body = m.groupValues[1]
            when {
                body.startsWith("#x", ignoreCase = true) ->
                    body.substring(2).toIntOrNull(16)?.let { codePointToString(it) } ?: m.value
                body.startsWith("#") ->
                    body.substring(1).toIntOrNull()?.let { codePointToString(it) } ?: m.value
                else -> namedEntities[body] ?: namedEntities[body.lowercase()] ?: m.value
            }
        }
    }

    private fun codePointToString(cp: Int): String? =
        if (cp in 1..0x10FFFF && cp !in 0xD800..0xDFFF) String(Character.toChars(cp)) else null

    /**
     * If [bytes] is a ZIP (many subtitle providers ship .zip) or gzip payload,
     * returns the subtitle file inside it; otherwise returns [bytes] unchanged.
     * Prefers the largest .srt/.vtt/.ass/.ssa/.ttml/.dfxp entry, skipping
     * samples/readmes. Bounded so a hostile archive cannot OOM the player.
     */
    fun unwrapSubtitleBytes(bytes: ByteArray): ByteArray {
        if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            return runCatching {
                GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBounded() }
            }.getOrDefault(bytes)
        }
        val isZip = bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() &&
            bytes[2] == 3.toByte() && bytes[3] == 4.toByte()
        if (!isZip) return bytes
        return runCatching {
            var best: ByteArray? = null
            var bestScore = -1L
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                var entry = zip.nextEntry
                var guard = 0
                while (entry != null && guard++ < 64) {
                    val name = entry.name.lowercase()
                    val isSub = listOf(".srt", ".vtt", ".ass", ".ssa", ".ttml", ".dfxp", ".xml")
                        .any { name.endsWith(it) }
                    if (!entry.isDirectory && isSub && !name.contains("sample") &&
                        !name.contains("readme")
                    ) {
                        val data = zip.readBounded()
                        // Prefer real subtitle formats over generic .xml, then size.
                        val score = data.size.toLong() + if (name.endsWith(".xml")) 0L else MAX_SUB_BYTES.toLong()
                        if (data.isNotEmpty() && score > bestScore) {
                            bestScore = score
                            best = data
                        }
                    }
                    entry = zip.nextEntry
                }
            }
            best ?: bytes
        }.getOrDefault(bytes)
    }

    private fun java.io.InputStream.readBounded(): ByteArray {
        val out = ByteArrayOutputStream(minOf(MAX_SUB_BYTES, 16384))
        val buf = ByteArray(8192)
        var total = 0
        while (total < MAX_SUB_BYTES) {
            val n = read(buf, 0, minOf(buf.size, MAX_SUB_BYTES - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    /**
     * Parses subtitle [content] in any supported text format: SubRip (.srt),
     * WebVTT (.vtt) or TTML/DFXP (.ttml/.xml). ASS/SSA is handled by
     * [com.netvio.ui.player.subtitles.AssSubtitleParser] (checked first by callers,
     * and also routed here for safety). Overlapping cues at the same screen
     * position are merged so both lines show. Never throws.
     */
    fun parse(content: String): List<SubtitleCue> {
        if (content.isBlank()) return emptyList()
        return try {
            val trimmed = content.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
            val cues = when {
                com.netvio.ui.player.subtitles.AssSubtitleParser.isAss(trimmed) ->
                    com.netvio.ui.player.subtitles.AssSubtitleParser.parse(trimmed)
                isTtml(trimmed) -> parseTtml(trimmed)
                else -> parseSrtVtt(trimmed)
            }
            mergeOverlappingCues(cues)
        } catch (t: Throwable) {
            android.util.Log.e("SubtitleParser", "Safe subtitle parsing error: ${t.message}", t)
            emptyList()
        }
    }

    fun isTtml(content: String): Boolean {
        val head = content.take(2048)
        return head.contains("<tt", ignoreCase = true) &&
            (head.contains("ttml", ignoreCase = true) ||
                head.contains("http://www.w3.org/ns/ttml", ignoreCase = true) ||
                head.contains("<body", ignoreCase = true))
    }

    private fun parseSrtVtt(content: String): List<SubtitleCue> {
        val cues = ArrayList<SubtitleCue>()
        val lines = content.lines()
        var i = 0
        val totalLines = lines.size

        while (i < totalLines) {
            val line = lines[i].trim()
            // WebVTT NOTE / STYLE / REGION blocks: skip to the blank line.
            if (line == "NOTE" || line.startsWith("NOTE ") || line == "STYLE" || line == "REGION") {
                i++
                while (i < totalLines && lines[i].isNotBlank()) i++
                continue
            }
            if (line.contains("-->")) {
                val parts = line.split("-->")
                if (parts.size >= 2) {
                    val startMs = parseTimestamp(parts[0].trim().split(Regex("\\s+")).lastOrNull() ?: "")
                    // End timestamp may have trailing cue settings e.g. "00:00:13.000 line:0% align:start"
                    val endParts = parts[1].trim().split(Regex("\\s+"))
                    val endMs = parseTimestamp(endParts.firstOrNull() ?: "")
                    val settings = endParts.drop(1).joinToString(" ")
                    val alignment = vttAlignment(settings)

                    i++
                    val textBuilder = StringBuilder()
                    while (i < totalLines) {
                        val subLine = lines[i].trim()
                        if (subLine.isEmpty()) break
                        if (subLine.all { it.isDigit() } && i + 1 < totalLines && lines[i + 1].contains("-->")) {
                            i--
                            break
                        }
                        if (textBuilder.isNotEmpty()) textBuilder.append("\n")
                        textBuilder.append(subLine)
                        i++
                    }

                    val cue = cleanCueText(textBuilder.toString())
                    if (cue.text.isNotBlank() && startMs >= 0L && endMs > startMs) {
                        cues.add(
                            SubtitleCue(
                                startMs, endMs, cue.text, alignment,
                                isItalic = cue.isItalic, isBold = cue.isBold
                            )
                        )
                    }
                }
            }
            i++
        }
        cues.sortBy { it.startMs }
        return cues
    }

    private fun vttAlignment(settings: String): Alignment {
        if (settings.isBlank()) return Alignment.BottomCenter
        val linePct = Regex("""line:(-?\d+(?:\.\d+)?)%""").find(settings)
            ?.groupValues?.get(1)?.toFloatOrNull()
        val alignStart = settings.contains("align:start") || settings.contains("align:left")
        val alignEnd = settings.contains("align:end") || settings.contains("align:right")
        val top = linePct != null && linePct <= 25f
        return when {
            top && alignStart -> Alignment.TopStart
            top && alignEnd -> Alignment.TopEnd
            top -> Alignment.TopCenter
            alignStart -> Alignment.BottomStart
            alignEnd -> Alignment.BottomEnd
            else -> Alignment.BottomCenter
        }
    }

    data class CleanedCueText(val text: String, val isItalic: Boolean, val isBold: Boolean)

    /**
     * Strips markup while remembering whole-cue italics/bold, converts
     * <br> to newlines and decodes HTML entities. Shared with the ASS parser.
     */
    fun cleanCueText(rawText: String): CleanedCueText {
        val isItalic = Regex("""(?i)<\s*i\s*>|<\s*em\s*>""").containsMatchIn(rawText)
        val isBold = Regex("""(?i)<\s*b\s*>|<\s*strong\s*>""").containsMatchIn(rawText)
        val stripped = rawText
            .replace(Regex("""(?i)<\s*br\s*/?>"""), "\n")
            .replace(Regex("<[^>]*>"), "") // strip HTML/VTT tags (incl. <c.class>, timestamps)
            .replace(Regex("\\{[^}]*\\}"), "") // strip ASS/SSA override tags
        val decoded = decodeHtmlEntities(stripped)
        return CleanedCueText(sanitizeSubtitleText(decoded), isItalic, isBold)
    }

    /** Basic TTML/DFXP: <p begin=".." end="..">text<br/>more</p> (dur also honoured). */
    private fun parseTtml(content: String): List<SubtitleCue> {
        val cues = ArrayList<SubtitleCue>()
        // tickRate for begin="123t" style times.
        val tickRate = Regex("""tickRate\s*=\s*"(\d+)"""").find(content)
            ?.groupValues?.get(1)?.toLongOrNull()?.takeIf { it > 0 } ?: 1L
        val pRegex = Regex("""(?is)<p\b([^>]*)>(.*?)</p>""")
        for (m in pRegex.findAll(content)) {
            val attrs = m.groupValues[1]
            val begin = attrValue(attrs, "begin")?.let { parseTtmlTime(it, tickRate) } ?: continue
            val end = attrValue(attrs, "end")?.let { parseTtmlTime(it, tickRate) }
                ?: attrValue(attrs, "dur")?.let { parseTtmlTime(it, tickRate)?.plus(begin) }
                ?: continue
            if (end <= begin) continue
            val inner = m.groupValues[2]
                .replace(Regex("""(?i)<\s*br\s*/?>"""), "\n")
                .replace(Regex("""(?i)</\s*span\s*>"""), "")
            val cue = cleanCueText(inner)
            if (cue.text.isNotBlank()) {
                cues.add(
                    SubtitleCue(
                        begin, end, cue.text,
                        isItalic = cue.isItalic ||
                            Regex("""(?i)fontStyle\s*=\s*"italic"""").containsMatchIn(attrs + inner),
                        isBold = cue.isBold ||
                            Regex("""(?i)fontWeight\s*=\s*"bold"""").containsMatchIn(attrs + inner)
                    )
                )
            }
        }
        cues.sortBy { it.startMs }
        return cues
    }

    private fun attrValue(attrs: String, name: String): String? =
        Regex("""(?i)\b$name\s*=\s*"([^"]*)"""").find(attrs)?.groupValues?.get(1)?.trim()

    /** TTML times: clock (00:01:02.500 / 01:02.5), offset (12.5s, 500ms, 2m, 1h), frames (…f) and ticks (…t). */
    private fun parseTtmlTime(raw: String, tickRate: Long): Long? {
        val v = raw.trim()
        if (v.isEmpty()) return null
        if (v.contains(':')) {
            val ms = parseTimestamp(v)
            return if (ms >= 0) ms else null
        }
        val m = Regex("""^([\d.]+)(h|ms|m|s|f|t)$""").find(v) ?: return null
        val num = m.groupValues[1].toDoubleOrNull() ?: return null
        return when (m.groupValues[2]) {
            "h" -> (num * 3_600_000).toLong()
            "m" -> (num * 60_000).toLong()
            "s" -> (num * 1_000).toLong()
            "ms" -> num.toLong()
            "f" -> (num * 1000 / 25).toLong() // assume 25fps when frameRate is absent
            "t" -> (num * 1000 / tickRate).toLong()
            else -> null
        }
    }

    /**
     * Merges cues that overlap in time at the same screen alignment into
     * timeline segments showing every active line (first + second + …),
     * instead of the player showing only the first matching cue. Cues at
     * different alignments (e.g. ASS top signs over bottom dialogue) are
     * left separate. Non-overlapping input is returned unchanged.
     */
    fun mergeOverlappingCues(cues: List<SubtitleCue>): List<SubtitleCue> {
        if (cues.size < 2) return cues
        val sorted = cues.sortedWith(compareBy({ it.startMs }, { it.layer }))
        val hasOverlap = sorted.zipWithNext().any { (a, b) ->
            b.startMs < a.endMs && a.alignment == b.alignment
        }
        if (!hasOverlap) return sorted

        val result = ArrayList<SubtitleCue>(sorted.size)
        for ((alignment, group) in sorted.groupBy { it.alignment }) {
            if (group.size == 1) {
                result.add(group[0])
                continue
            }
            // Segment boundaries = every cue start/end in this alignment group.
            val bounds = sortedSetOf<Long>()
            group.forEach { bounds.add(it.startMs); bounds.add(it.endMs) }
            val points = bounds.toList()
            var pending: SubtitleCue? = null
            fun flush() {
                pending?.let { result.add(it) }
                pending = null
            }
            for (idx in 0 until points.size - 1) {
                val segStart = points[idx]
                val segEnd = points[idx + 1]
                if (segEnd <= segStart) continue
                val active = group.filter { segStart >= it.startMs && segStart < it.endMs }
                    .sortedWith(compareBy({ it.layer }, { it.startMs }))
                if (active.isEmpty()) {
                    flush()
                    continue
                }
                val first = active.first()
                val mergedText = active.map { it.text }.distinct().take(3).joinToString("\n")
                val prev = pending
                if (prev != null && prev.endMs == segStart && prev.text == mergedText &&
                    prev.isItalic == first.isItalic && prev.isBold == first.isBold
                ) {
                    pending = prev.copy(endMs = segEnd)
                } else {
                    flush()
                    pending = first.copy(
                        startMs = segStart,
                        endMs = segEnd,
                        text = mergedText,
                        alignment = alignment,
                        isItalic = active.any { it.isItalic },
                        isBold = active.any { it.isBold }
                    )
                }
            }
            flush()
        }
        return result.sortedBy { it.startMs }
    }

    private fun parseTimestamp(raw: String): Long {
        return try {
            val clean = raw.replace(',', '.').trim()
            val colonParts = clean.split(':')
            if (colonParts.size == 3) {
                val hours = colonParts[0].toLongOrNull() ?: 0L
                val minutes = colonParts[1].toLongOrNull() ?: 0L
                val dotParts = colonParts[2].split('.')
                val seconds = dotParts[0].toLongOrNull() ?: 0L
                val millis = if (dotParts.size > 1) {
                    dotParts[1].padEnd(3, '0').take(3).toLongOrNull() ?: 0L
                } else 0L
                (hours * 3600000L) + (minutes * 60000L) + (seconds * 1000L) + millis
            } else if (colonParts.size == 2) {
                val minutes = colonParts[0].toLongOrNull() ?: 0L
                val dotParts = colonParts[1].split('.')
                val seconds = dotParts[0].toLongOrNull() ?: 0L
                val millis = if (dotParts.size > 1) {
                    dotParts[1].padEnd(3, '0').take(3).toLongOrNull() ?: 0L
                } else 0L
                (minutes * 60000L) + (seconds * 1000L) + millis
            } else -1L
        } catch (_: Throwable) {
            -1L
        }
    }
}
