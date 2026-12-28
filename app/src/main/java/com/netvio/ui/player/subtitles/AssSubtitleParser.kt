package com.netvio.ui.player.subtitles

import androidx.compose.ui.Alignment
import com.netvio.ui.player.SubtitleParser

data class SubtitleCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val alignment: Alignment = Alignment.BottomCenter,
    // Style/position preserved from the source file (ASS style block +
    // inline overrides, SRT/VTT <i>/<b> tags). Null/false = unspecified;
    // the caption overlay may honour these when the user has not forced
    // their own caption style/placement.
    val isItalic: Boolean = false,
    val isBold: Boolean = false,
    /** ARGB colour from ASS PrimaryColour / inline \c override. */
    val colorArgb: Long? = null,
    /** Font size relative to the ASS style's base size (1f = as authored). */
    val fontScale: Float = 1f,
    /** ASS \pos as fractions of PlayResX/PlayResY (0..1), when present. */
    val posXFraction: Float? = null,
    val posYFraction: Float? = null,
    /** ASS layer; higher layers draw above lower ones. */
    val layer: Int = 0
)

object AssSubtitleParser {

    fun isAss(content: String): Boolean =
        content.contains("[Script Info]", ignoreCase = true) || content.contains("[Events]", ignoreCase = true) ||
            content.contains("[V4+ Styles]", ignoreCase = true) || content.contains("[V4 Styles]", ignoreCase = true)

    private data class AssStyle(
        val alignment: Alignment = Alignment.BottomCenter,
        val colorArgb: Long? = null,
        val fontSize: Float = 0f,
        val isBold: Boolean = false,
        val isItalic: Boolean = false
    )

    fun parse(content: String): List<SubtitleCue> {
        if (content.isBlank()) return emptyList()
        return try {
            val cues = mutableListOf<SubtitleCue>()
            var formatKeys = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
            var styleFormatKeys: List<String>? = null
            val styles = mutableMapOf<String, AssStyle>()
            var section = ""
            var playResX = 0f
            var playResY = 0f
            var baseFontSize = 0f

            content.lineSequence().forEach { rawLine ->
                try {
                    val line = rawLine.trim()
                    when {
                        line.startsWith("[") && line.endsWith("]") -> {
                            section = line.lowercase()
                            return@forEach
                        }
                        line.startsWith("PlayResX:", ignoreCase = true) -> {
                            playResX = line.substringAfter(":").trim().toFloatOrNull() ?: 0f
                            return@forEach
                        }
                        line.startsWith("PlayResY:", ignoreCase = true) -> {
                            playResY = line.substringAfter(":").trim().toFloatOrNull() ?: 0f
                            return@forEach
                        }
                    }

                    val inStyles = section.contains("styles")
                    if (line.startsWith("Format:", ignoreCase = true)) {
                        val parsedKeys = line.substringAfter(":").split(",").map { it.trim().lowercase() }
                        if (parsedKeys.isNotEmpty()) {
                            if (inStyles) styleFormatKeys = parsedKeys else formatKeys = parsedKeys
                        }
                        return@forEach
                    }

                    if (inStyles && line.startsWith("Style:", ignoreCase = true)) {
                        val keys = styleFormatKeys ?: listOf(
                            "name", "fontname", "fontsize", "primarycolour", "secondarycolour",
                            "outlinecolour", "backcolour", "bold", "italic", "underline",
                            "strikeout", "scalex", "scaley", "spacing", "angle", "borderstyle",
                            "outline", "shadow", "alignment", "marginl", "marginr", "marginv", "encoding"
                        )
                        val parts = line.substringAfter(":").split(",")
                        fun field(name: String): String? =
                            keys.indexOf(name).takeIf { it in parts.indices }?.let { parts[it].trim() }
                        val name = field("name")?.lowercase() ?: return@forEach
                        val fontSize = field("fontsize")?.toFloatOrNull() ?: 0f
                        if (baseFontSize <= 0f && fontSize > 0f) baseFontSize = fontSize
                        styles[name] = AssStyle(
                            alignment = assAlignment(field("alignment")?.toIntOrNull()),
                            colorArgb = parseAssColor(field("primarycolour")),
                            fontSize = fontSize,
                            isBold = field("bold")?.let { it == "-1" || it == "1" } ?: false,
                            isItalic = field("italic")?.let { it == "-1" || it == "1" } ?: false
                        )
                        return@forEach
                    }

                    if (line.startsWith("Dialogue:", ignoreCase = true)) {
                        val startIndex = formatKeys.indexOf("start").takeIf { it != -1 } ?: 1
                        val endIndex = formatKeys.indexOf("end").takeIf { it != -1 } ?: 2
                        val textIndex = formatKeys.indexOf("text").takeIf { it != -1 } ?: (formatKeys.size - 1)
                        val styleIndex = formatKeys.indexOf("style")
                        val layerIndex = formatKeys.indexOf("layer")
                        val parts = line.substringAfter(":").split(",", limit = formatKeys.size)
                        if (parts.size > textIndex && parts.size > endIndex && parts.size > startIndex) {
                            val startMs = parseTimestamp(parts[startIndex].trim())
                            val endMs = parseTimestamp(parts[endIndex].trim())
                            val rawText = parts[textIndex]
                            val style = styleIndex.takeIf { it in parts.indices }
                                ?.let { styles[parts[it].trim().lowercase()] }
                            val layer = layerIndex.takeIf { it in parts.indices }
                                ?.let { parts[it].trim().toIntOrNull() } ?: 0

                            // Inline alignment override wins over the style's alignment.
                            val alignment = inlineAlignment(rawText) ?: style?.alignment
                                ?: Alignment.BottomCenter

                            // Inline colour \c&HBBGGRR& / \1c&H..& wins over style colour.
                            val inlineColor = Regex("""\\(?:1?c)&H([0-9a-fA-F]{6,8})&""")
                                .find(rawText)?.groupValues?.get(1)?.let { parseAssColor("&H$it") }
                            val inlineFontSize = Regex("""\\fs(\d+(?:\.\d+)?)""")
                                .find(rawText)?.groupValues?.get(1)?.toFloatOrNull()
                            val effectiveFontSize = inlineFontSize ?: style?.fontSize ?: 0f
                            val fontScale = if (effectiveFontSize > 0f && baseFontSize > 0f) {
                                (effectiveFontSize / baseFontSize).coerceIn(0.5f, 2.5f)
                            } else 1f

                            val pos = Regex("""\\pos\(\s*(-?[\d.]+)\s*,\s*(-?[\d.]+)\s*\)""")
                                .find(rawText)
                            val posX = pos?.groupValues?.get(1)?.toFloatOrNull()
                                ?.takeIf { playResX > 0f }?.div(playResX)?.coerceIn(0f, 1f)
                            val posY = pos?.groupValues?.get(2)?.toFloatOrNull()
                                ?.takeIf { playResY > 0f }?.div(playResY)?.coerceIn(0f, 1f)

                            val isBold = when {
                                rawText.contains("\\b0") -> false
                                Regex("""\\b-?1""").containsMatchIn(rawText) -> true
                                else -> style?.isBold ?: false
                            }
                            val isItalic = when {
                                rawText.contains("\\i0") -> false
                                Regex("""\\i-?1""").containsMatchIn(rawText) -> true
                                else -> style?.isItalic ?: false
                            }

                            // Strip style overrides like {\pos(x,y)}, {\c&H...&};
                            // \N/\n = newline, \h = hard space.
                            val stripped = rawText
                                .replace(Regex("""\{[^}]*\}"""), "")
                                .replace("\\N", "\n")
                                .replace("\\n", "\n")
                                .replace("\\h", " ")
                            val cleaned = SubtitleParser.cleanCueText(stripped)

                            if (cleaned.text.isNotBlank() && endMs > startMs) {
                                cues.add(
                                    SubtitleCue(
                                        startMs = startMs,
                                        endMs = endMs,
                                        text = cleaned.text,
                                        alignment = alignment,
                                        isItalic = isItalic || cleaned.isItalic,
                                        isBold = isBold || cleaned.isBold,
                                        colorArgb = inlineColor ?: style?.colorArgb,
                                        fontScale = fontScale,
                                        posXFraction = posX,
                                        posYFraction = posY,
                                        layer = layer
                                    )
                                )
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Ignore single corrupt line and continue
                }
            }
            SubtitleParser.mergeOverlappingCues(cues.sortedBy { it.startMs })
        } catch (t: Throwable) {
            android.util.Log.e("AssSubtitleParser", "Safe ASS parsing error: ${t.message}", t)
            emptyList()
        }
    }

    /** ASS numpad alignment: 1-3 bottom, 4-6 middle, 7-9 top (left/center/right). */
    private fun assAlignment(code: Int?): Alignment = when (code) {
        1 -> Alignment.BottomStart
        2 -> Alignment.BottomCenter
        3 -> Alignment.BottomEnd
        4 -> Alignment.CenterStart
        5 -> Alignment.Center
        6 -> Alignment.CenterEnd
        7 -> Alignment.TopStart
        8 -> Alignment.TopCenter
        9 -> Alignment.TopEnd
        else -> Alignment.BottomCenter
    }

    private fun inlineAlignment(rawText: String): Alignment? {
        Regex("""\\an([1-9])""").find(rawText)?.groupValues?.get(1)?.toIntOrNull()
            ?.let { return assAlignment(it) }
        // Legacy SSA \a codes: 1-3 bottom, 5-7 top, 9-11 middle.
        return when (Regex("""\\a(\d{1,2})(?!\d)""").find(rawText)?.groupValues?.get(1)?.toIntOrNull()) {
            1 -> Alignment.BottomStart
            2 -> Alignment.BottomCenter
            3 -> Alignment.BottomEnd
            5 -> Alignment.TopStart
            6 -> Alignment.TopCenter
            7 -> Alignment.TopEnd
            9 -> Alignment.CenterStart
            10 -> Alignment.Center
            11 -> Alignment.CenterEnd
            else -> null
        }
    }

    /** ASS colour &HAABBGGRR (alpha is inverted: 00 = opaque) or &HBBGGRR -> ARGB. */
    internal fun parseAssColor(raw: String?): Long? {
        val hex = raw?.trim()?.removePrefix("&H")?.removePrefix("&h")?.removeSuffix("&")
            ?.takeIf { it.isNotEmpty() && it.all { c -> c.isDigit() || c in 'a'..'f' || c in 'A'..'F' } }
            ?: return null
        val value = hex.toLongOrNull(16) ?: return null
        val b = value and 0xFF
        val g = (value shr 8) and 0xFF
        val r = (value shr 16) and 0xFF
        val a = if (hex.length > 6) 0xFF - ((value shr 24) and 0xFF) else 0xFF
        if (a == 0L) return null // fully transparent = unspecified
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun parseTimestamp(time: String): Long {
        return try {
            val parts = time.trim().split(":")
            if (parts.size >= 3) {
                val hours = parts[0].toLongOrNull() ?: 0L
                val minutes = parts[1].toLongOrNull() ?: 0L
                val secondsWithMillis = parts[2].split(".")
                val seconds = secondsWithMillis[0].toLongOrNull() ?: 0L
                val centis = secondsWithMillis.getOrNull(1)?.padEnd(3, '0')?.take(3)?.toLongOrNull() ?: 0L
                (hours * 3600000L) + (minutes * 60000L) + (seconds * 1000L) + centis
            } else if (parts.size == 2) {
                val minutes = parts[0].toLongOrNull() ?: 0L
                val secondsWithMillis = parts[1].split(".")
                val seconds = secondsWithMillis[0].toLongOrNull() ?: 0L
                val centis = secondsWithMillis.getOrNull(1)?.padEnd(3, '0')?.take(3)?.toLongOrNull() ?: 0L
                (minutes * 60000L) + (seconds * 1000L) + centis
            } else {
                0L
            }
        } catch (_: Throwable) {
            0L
        }
    }
}
