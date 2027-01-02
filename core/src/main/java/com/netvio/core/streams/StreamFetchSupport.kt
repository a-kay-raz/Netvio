package com.netvio.core.streams

import com.netvio.core.cs3.Cs3Link
import com.netvio.core.model.StreamContainer

private val QUALITY_BRAND_NOISE_REGEX =
    Regex("""(?i)\b(?:4khdhub|ds4k|4k\s*remaster(?:ed)?|hdr10\+?|hdr|hdrip|hdts|hdtv|hdtc|hdcam)\b""")

internal fun parseNormalizedStreamQuality(
    explicitQuality: String?,
    vararg fallbackTexts: String?
): String? {
    fun matchQualityFromText(text: String, allowBareAuto: Boolean): String? {
        if (text.isBlank()) return null
        val lower = text.lowercase()
        when {
            Regex("""\b2160p?\b""").containsMatchIn(lower) -> return "4K 2160p"
            Regex("""\b1440p?\b""").containsMatchIn(lower) -> return "1440p 2K"
            Regex("""\b1080p?\b""").containsMatchIn(lower) -> return "1080p FHD"
            Regex("""\b720p?\b""").containsMatchIn(lower) -> return "720p HD"
            Regex("""\b(?:576|480|360)p?\b""").containsMatchIn(lower) -> return "480p SD"
        }
        val stripped = text.replace(QUALITY_BRAND_NOISE_REGEX, " ").lowercase()
        return when {
            Regex("""\b(?:4k|uhd)\b""").containsMatchIn(stripped) -> "4K 2160p"
            Regex("""\b2k\b""").containsMatchIn(stripped) -> "1440p 2K"
            Regex("""\bfhd\b""").containsMatchIn(stripped) -> "1080p FHD"
            Regex("""\bhd\b""").containsMatchIn(stripped) -> "720p HD"
            Regex("""\bsd\b""").containsMatchIn(stripped) -> "480p SD"
            allowBareAuto && Regex("""\bauto\b""").containsMatchIn(stripped) -> "Adaptive Stream"
            else -> null
        }
    }

    val cleanExplicit = explicitQuality?.trim()?.takeIf { it.isNotBlank() && !it.equals("Auto", ignoreCase = true) }
    if (cleanExplicit != null) {
        matchQualityFromText(cleanExplicit, allowBareAuto = false)?.let { return it }
    }
    val combined = fallbackTexts.filterNotNull().joinToString(" ")
    return matchQualityFromText(combined, allowBareAuto = true)
}

/**
 * Maps one CS3 extractor link onto the generic [StreamItem] the stream
 * picker and player consume. [Cs3Link.quality] is a pixel height
 * (0 = unknown); the referer rides in the headers so playback and
 * downloads send it without special-casing.
 */
fun Cs3Link.toStreamItem(
    addonName: String,
    addonId: String,
    originalLanguage: String? = null
): StreamItem {
    val qualityLabel = when {
        quality >= 2160 -> "4K 2160p"
        quality >= 1440 -> "1440p 2K"
        quality >= 1080 -> "1080p FHD"
        quality >= 720 -> "720p HD"
        quality > 0 -> "${quality}p"
        else -> parseNormalizedStreamQuality(null, name, source) ?: "Direct Stream"
    }
    val cleanHeaders = (headers + listOfNotNull(
        referer?.takeIf { it.isNotBlank() }?.let { "Referer" to it }
    ).toMap()).mapNotNull { (key, value) ->
        val headerName = key.trim()
        val headerValue = value.trim()
        if (headerName.isBlank() || headerValue.isBlank() ||
            headerName.equals("Range", ignoreCase = true)
        ) {
            null
        } else {
            headerName to headerValue
        }
    }.toMap()
    val (cleanStreamUrl, combinedHeaders) =
        com.netvio.core.network.PlayerPlaybackNetworking.extractUrlAndInlineHeaders(url, cleanHeaders)
    val extSubs = subtitles.map { sub ->
        StreamSubtitle(url = sub.url, language = sub.lang, name = sub.lang)
    }
    val container = when {
        isM3u8 || cleanStreamUrl.contains(".m3u8", ignoreCase = true) -> StreamContainer.HLS
        isDash || cleanStreamUrl.contains(".mpd", ignoreCase = true) -> StreamContainer.DASH
        else -> StreamParser.detectContainer(cleanStreamUrl, name, null, null, name).second
    }
    val audioLangs = AudioLanguageDiscovery.parseAudioLanguagesFromMetadata(
        listOfNotNull(name, source).joinToString(" "),
        originalLanguage
    )
    return StreamItem(
        name = name.ifBlank { source.ifBlank { addonName } },
        title = name.takeIf { it.isNotBlank() },
        description = listOfNotNull(
            source.takeIf { it.isNotBlank() },
            qualityLabel
        ).joinToString(" \u2022 ").ifBlank { null },
        url = cleanStreamUrl,
        quality = qualityLabel,
        sourceName = source.ifBlank { addonName },
        addonName = addonName,
        addonId = addonId,
        streamType = when {
            isM3u8 -> "hls"
            isDash -> "dash"
            else -> null
        },
        headers = combinedHeaders,
        externalSubtitles = extSubs,
        audioLanguages = audioLangs,
        container = container,
        subtitles = extSubs,
        isMultiAudio = audioLangs.size >= 2
    )
}

fun List<StreamItem>.sortedForGroupedDisplay(): List<StreamItem> =
    sortedWith(
        compareBy<StreamItem> { item ->
            val q = item.quality?.lowercase() ?: ""
            when {
                q.contains("4k") || q.contains("2160") -> 0
                // 1440p had no tier and ranked below 480p.
                q.contains("1440") || q.contains("2k") -> 1
                q.contains("1080") || q.contains("fhd") -> 2
                q.contains("720") || q.contains("hd") -> 3
                q.contains("480") || q.contains("sd") -> 4
                else -> 5
            }
        }.thenByDescending { it.matchScore >= 0.80 }
         .thenByDescending { it.matchScore }
         .thenByDescending { it.seeders ?: 0 }
         .thenBy { it.sourceName.orEmpty().lowercase() }
    )
