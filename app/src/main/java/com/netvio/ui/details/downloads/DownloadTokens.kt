package com.netvio.ui.details.downloads

import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.netvio.core.streams.StreamItem
import com.netvio.ui.theme.Accent
import com.netvio.ui.theme.Background
import com.netvio.ui.theme.Dimens
import com.netvio.ui.theme.NetvioColors
import com.netvio.ui.theme.NetvioGlassTokens
import com.netvio.ui.theme.NetvioMotionTokens
import com.netvio.ui.theme.EuthopiarRadii
import com.netvio.ui.theme.LocalReduceMotion
import com.netvio.ui.theme.Motion
import com.netvio.ui.theme.TextPrimary
import com.netvio.ui.theme.TextSecondary
import com.netvio.ui.theme.TextTertiary
import java.util.Locale

/**
 * Editorial design tokens and pure domain helpers for the Download Sources Sheet.
 * Visual tokens delegate to centralized `ui/theme/` primitives.
 */
object DownloadTokens {
    // Colors
    val sheetBackground: Color = Background
    val heroSurface: Color = TextPrimary
    val onHero: Color = NetvioColors.TextDark
    val textPrimary: Color = TextPrimary
    val textSecondary: Color = TextSecondary
    val textMuted: Color = TextTertiary
    val accentCrimson: Color = Accent
    val hairline: Color = NetvioColors.HairlineDivider
    val pressedSurface: Color = NetvioColors.SurfaceSubtle
    val heroPressed: Color = NetvioColors.SurfaceHigh
    val scrimColor: Color = Color.Black.copy(alpha = NetvioGlassTokens.ScrimAlpha)
    val dragHandleColor: Color = Color.White.copy(alpha = 0.28f)

    // Dimensions (aligned to 4dp/8dp grid & EuthopiarRadii)
    val hairlineHeight = Dimens.HairlineWidth
    val sheetCornerRadius = EuthopiarRadii.sheet
    val dragHandleWidth = Dimens.dragHandleWidth
    val dragHandleHeight = Dimens.dragHandleHeight
    val contentPaddingHorizontal = Dimens.spacing20
    val contentPaddingTop = Dimens.spacing20
    val contentPaddingBottom = Dimens.spacing16
    const val sheetMaxHeightRatio = 0.85f

    val heroCornerRadius = EuthopiarRadii.l
    val heroPaddingHorizontal = Dimens.spacing20
    val heroPaddingVertical = Dimens.spacing16
    val heroGapBottom = Dimens.spacing4

    val pillHeight = Dimens.buttonHeight
    val pillCornerRadius = 999.dp

    val rowMinHeight = Dimens.spacing64
    val rowPaddingVertical = Dimens.spacing16

    val tabSpacing = Dimens.spacing20
    val tabPaddingBottom = Dimens.spacing8
    val tabGapAbove = Dimens.spacing16
    val tabGapBelow = Dimens.spacing12
    val tabUnderlineHeight = Dimens.StrokeWidthEmphasized

    // Durations & Tuning Constants
    const val DIRECT_SOURCE_SEED_THRESHOLD = 100
    /** Playback best match default size cap (Choose Stream sheet only); see BestMatchMaxSize. */
    const val PLAYBACK_BEST_MATCH_MAX_SIZE_GB = 4.0
    const val DISMISS_DELAY_MS = 140L
    const val SHIMMER_DURATION_MS = 1200
    const val COUNT_UP_DURATION_MS = 240
    const val ENTRANCE_HEADER_FADE_MS = Motion.DurationEnter
    const val ENTRANCE_TABS_DELAY_MS = 40
    const val ENTRANCE_HERO_DELAY_MS = 80
    const val ENTRANCE_ROW_STAGGER_MS = 20
    const val ENTRANCE_ROW_MAX_STAGGER_INDEX = Motion.MaxStaggerIndex
    const val ENTRANCE_ROW_DURATION_MS = Motion.DurationEnter
    const val TAB_TEXT_COLOR_DURATION_MS = Motion.DurationExit
    const val TAB_CHANGE_OUT_DURATION_MS = Motion.DurationMicro
    const val TAB_CHANGE_IN_DURATION_MS = Motion.DurationPopoverEnter

    /**
     * Seed health tiers:
     * - 100 or more seeds: textPrimary (#FFFFFF)
     * - 10 to 99 seeds: textSecondary (#9A9BA8)
     * - Under 10 seeds: textMuted (#6B6C78)
     * - Direct sources always use textPrimary.
     */
    fun getHealthTierColor(seeds: Int?, isDirect: Boolean): Color {
        if (isDirect) return textPrimary
        val s = seeds ?: 0
        return when {
            s >= 100 -> textPrimary
            s >= 10 -> textSecondary
            else -> textMuted
        }
    }

    /**
     * Canonical identity key for download deduplication and Hero exclusion:
     * - Torrents dedupe by canonical lowercase infoHash + fileIdx (collapsing identical swarms across addons).
     * - Direct streams dedupe by URL without `#fragment` (preserving query tokens).
     */
    fun streamIdentityKey(stream: StreamItem): String {
        val hash = stream.effectiveInfoHash?.trim()?.lowercase(Locale.US)
        if (stream.isTorrentStream && !hash.isNullOrBlank()) {
            return "torrent_${hash}_${stream.fileIdx ?: -1}"
        }
        val directUrl = stream.playableDirectUrl?.substringBefore('#')?.trim()
        if (!directUrl.isNullOrBlank()) {
            return "direct_$directUrl"
        }
        val fallbackMagnet = stream.effectiveMagnetOrHash?.trim()?.lowercase(Locale.US)
        if (stream.isTorrentStream && !fallbackMagnet.isNullOrBlank()) {
            return "torrent_mag_$fallbackMagnet"
        }
        return "meta_${stream.addonId}_${stream.name.orEmpty()}_${stream.title.orEmpty()}_${stream.quality.orEmpty()}_${stream.size.orEmpty()}"
    }

    /**
     * Deduplicates download streams across addons while merging torrent tracker lists
     * and preserving the healthiest/cached/highest-seeded entry.
     */
    fun deduplicateDownloadStreams(streams: List<StreamItem>): List<StreamItem> {
        if (streams.size <= 1) return streams
        val winners = LinkedHashMap<String, StreamItem>(streams.size)
        for (candidate in streams) {
            val key = streamIdentityKey(candidate)
            val existing = winners[key]
            if (existing == null) {
                winners[key] = candidate
            } else {
                val candidateWins = when {
                    candidate.isCached != existing.isCached -> candidate.isCached
                    (candidate.seeders ?: 0) != (existing.seeders ?: 0) -> (candidate.seeders ?: 0) > (existing.seeders ?: 0)
                    candidate.matchScore != existing.matchScore -> candidate.matchScore > existing.matchScore
                    candidate.headers.size != existing.headers.size -> candidate.headers.size > existing.headers.size
                    existing.size.isNullOrBlank() && !candidate.size.isNullOrBlank() -> true
                    else -> false
                }
                val primary = if (candidateWins) candidate else existing
                val secondary = if (candidateWins) existing else candidate
                val mergedTrackers = (primary.trackers + secondary.trackers)
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
                winners[key] = primary.copy(
                    trackers = mergedTrackers,
                    magnetUrl = primary.magnetUrl ?: secondary.magnetUrl,
                    size = primary.size?.takeIf { it.isNotBlank() } ?: secondary.size,
                    seeders = maxOf(primary.seeders ?: 0, secondary.seeders ?: 0).takeIf { it > 0 },
                    isCached = primary.isCached || secondary.isCached
                )
            }
        }
        return winners.values.toList()
    }

    /**
     * Ranks and partitions streams for editorial presentation:
     * - If [preferredHeight] is set and matching streams exist, pick the Hero from that pool
     *   while still preferring healthy sources (torrent >= [directSeedThreshold] seeds, else direct CDN).
     * - Without [preferredHeight] ("Auto"), pick highest-seeded torrent if >= [directSeedThreshold],
     *   otherwise prefer the first Direct CDN source ahead of low-seed torrents.
     * - Sort remaining rows: torrents >= [directSeedThreshold] seeds -> direct sources -> low-seed torrents.
     */
    fun rankAndPartitionStreams(
        streams: List<StreamItem>,
        directSeedThreshold: Int = DIRECT_SOURCE_SEED_THRESHOLD,
        preferredHeight: Int? = null
    ): RankedStreams {
        if (streams.isEmpty()) {
            return RankedStreams(hero = null, remaining = emptyList())
        }

        val matchingPreferred = preferredHeight
            ?.let { target -> streams.filter { streamHeight(it) == target } }
            ?.takeIf { it.isNotEmpty() }

        val hero = pickHealthyHeroFromPool(
            pool = matchingPreferred ?: streams,
            directSeedThreshold = directSeedThreshold
        )
        val heroKey = streamIdentityKey(hero)

        val remainingStreams = streams.filter { it !== hero && streamIdentityKey(it) != heroKey }
        val (highSeedTorrents, lowerSeedTorrents) = remainingStreams
            .filter { it.isTorrentStream }
            .partition { (it.seeders ?: 0) >= directSeedThreshold }
        val remainingDirects = remainingStreams.filter { !it.isTorrentStream }

        val remainingPool =
            highSeedTorrents.sortedByDescending { it.seeders ?: 0 } +
                remainingDirects +
                lowerSeedTorrents.sortedByDescending { it.seeders ?: 0 }

        return RankedStreams(hero = hero, remaining = remainingPool)
    }

    private fun pickHealthyHeroFromPool(
        pool: List<StreamItem>,
        directSeedThreshold: Int
    ): StreamItem {
        val poolTorrents = pool.filter { it.isTorrentStream }
        val poolDirects = pool.filter { !it.isTorrentStream }
        val poolHasHealthyTorrent = poolTorrents.any { (it.seeders ?: 0) >= directSeedThreshold }
        return if (poolTorrents.isNotEmpty() && (poolHasHealthyTorrent || poolDirects.isEmpty())) {
            poolTorrents.maxByOrNull { it.seeders ?: 0 } ?: poolTorrents.first()
        } else {
            poolDirects.firstOrNull() ?: pool.first()
        }
    }

    /** Vertical resolution height for [stream] (0 when unknown). */
    fun streamHeight(stream: StreamItem): Int =
        com.netvio.ui.player.streamHeightFromMetadata(stream.quality, stream.name, stream.title)

    /**
     * Playback best match for the Choose Stream (long-press Play) sheet only.
     * The Downloads sheet keeps [rankAndPartitionStreams] unchanged.
     *
     * This is deliberately NOT highest quality by default: the best match is
     * the stream most likely to play fast, reliably and buffer-free. Every
     * step is driven by [config] (Settings > Playback > Streaming & Quality);
     * the default config reproduces the original hardcoded rule exactly:
     * - Quality pool: streams at the "Default stream quality" height
     *   ([BestMatchConfig.qualityHeight], Auto = 1080p, the quality sweet
     *   spot) form the pool when any exist; otherwise the rule runs on the
     *   full list.
     * - Size cap: streams with a known size above the cap
     *   ([BestMatchMaxSize], default [PLAYBACK_BEST_MATCH_MAX_SIZE_GB]) are
     *   only fallbacks (heavy files buffer most); unknown sizes stay in the
     *   preferred pool so a missing size never hides every stream. "No
     *   limit" skips the cap step entirely.
     * - Source type ([BestMatchSourceType], default direct first): direct
     *   streams start instantly with no peer wait, and server-cached
     *   torrents ([StreamItem.isCached]) count as direct because the file is
     *   already on a server. Torrent-first flips the class order; "any"
     *   merges both classes into one pool.
     * - Pick ([BestMatchPick], default smallest file): within the preferred
     *   class the smallest known size wins (least buffering), unknown sizes
     *   sort last. Peer torrents are the exception under "smallest": seed
     *   health decides there, as in the original rule. "Highest seeds" and
     *   "best quality" order by seeds / resolution instead, ties to the
     *   smaller file.
     * - Fallbacks, in order: the other link class within the cap, then the
     *   same steps ignoring the cap. Whenever streams exist, some stream is
     *   always picked. The rows below the hero keep their own order; only
     *   the hero pick changes.
     */
    fun selectPlaybackBestMatch(
        streams: List<StreamItem>,
        config: BestMatchConfig = BestMatchConfig()
    ): StreamItem? {
        if (streams.isEmpty()) return null
        val qualityPool = streams
            .filter { streamResolutionHeight(it) == config.qualityHeight }
            .ifEmpty { streams }
        return pickPlaybackBest(qualityPool, config) ?: qualityPool.first()
    }

    /** Resolution height for [stream] (0 when unknown), via quality, else name/title. */
    private fun streamResolutionHeight(stream: StreamItem): Int =
        when (extractResolution(stream.quality, stream.name ?: stream.title)) {
            "4K 2160p" -> 2160
            "1440p" -> 1440
            "1080p" -> 1080
            "720p" -> 720
            "480p" -> 480
            "360p" -> 360
            else -> 0
        }

    private fun pickPlaybackBest(pool: List<StreamItem>, config: BestMatchConfig): StreamItem? {
        val capGb = config.maxSize.maxSizeGb
            ?: return pickPlaybackBestFromPool(pool, config)
        val (withinCap, overCap) = pool.partition { stream ->
            val sizeGb = playbackSizeInGb(stream)
            sizeGb == null || sizeGb <= capGb
        }
        return pickPlaybackBestFromPool(withinCap, config)
            ?: pickPlaybackBestFromPool(overCap, config)
    }

    private fun pickPlaybackBestFromPool(
        pool: List<StreamItem>,
        config: BestMatchConfig
    ): StreamItem? {
        if (pool.isEmpty()) return null
        val instant = pool.filter { !it.isTorrentStream || it.isCached }
        val peerTorrents = pool.filter { it.isTorrentStream && !it.isCached }
        return when (config.sourceType) {
            BestMatchSourceType.DIRECT_FIRST ->
                pickFromClass(instant, isPeerTorrentClass = false, config)
                    ?: pickFromClass(peerTorrents, isPeerTorrentClass = true, config)
            BestMatchSourceType.TORRENT_FIRST ->
                pickFromClass(peerTorrents, isPeerTorrentClass = true, config)
                    ?: pickFromClass(instant, isPeerTorrentClass = false, config)
            BestMatchSourceType.ANY ->
                pickFromClass(pool, isPeerTorrentClass = false, config)
        }
    }

    private fun pickFromClass(
        pool: List<StreamItem>,
        isPeerTorrentClass: Boolean,
        config: BestMatchConfig
    ): StreamItem? {
        if (pool.isEmpty()) return null
        return when (config.pick) {
            BestMatchPick.SMALLEST ->
                if (isPeerTorrentClass) {
                    pool.maxByOrNull { it.seeders ?: 0 }
                } else {
                    pool.minByOrNull { playbackSizeInGb(it) ?: Double.MAX_VALUE }
                }
            BestMatchPick.HIGHEST_SEEDS ->
                pool.maxWithOrNull(
                    compareBy<StreamItem> { it.seeders ?: 0 }
                        .thenBy { -(playbackSizeInGb(it) ?: Double.MAX_VALUE) }
                )
            BestMatchPick.BEST_QUALITY ->
                pool.maxWithOrNull(
                    compareBy<StreamItem> { streamResolutionHeight(it) }
                        .thenBy { -(playbackSizeInGb(it) ?: Double.MAX_VALUE) }
                        .thenBy { it.seeders ?: 0 }
                )
        }
    }

    /** Stream size in gigabytes, or null when the size is missing or unparseable. */
    private fun playbackSizeInGb(stream: StreamItem): Double? {
        val raw = stream.size?.takeIf { it.isNotBlank() } ?: return null
        val cleaned = raw.replace(",", "").trim().removePrefix("~").trim()
        val match = Regex("""([0-9]+(?:\.[0-9]+)?)\s*([a-zA-Z]+)?""").find(cleaned) ?: return null
        val numeric = match.groupValues[1].toDoubleOrNull() ?: return null
        val factor = when (match.groupValues[2].uppercase(Locale.US)) {
            "TB" -> 1024.0
            "GB", "" -> 1.0
            "MB" -> 1.0 / 1024.0
            "KB" -> 1.0 / (1024.0 * 1024.0)
            "B" -> 1.0 / (1024.0 * 1024.0 * 1024.0)
            else -> return null
        }
        return numeric * factor
    }

    /**
     * Extracts resolution from quality or stream title/name (e.g., "4K 2160p", "1080p", "720p", "480p").
     */
    fun extractResolution(quality: String?, fallbackName: String? = null): String? {
        quality?.takeIf { it.isNotBlank() }?.let { extractResolutionFromSingle(it) }?.let { return it }
        fallbackName?.takeIf { it.isNotBlank() }?.let { extractResolutionFromSingle(it) }?.let { return it }
        return quality?.trim()?.takeIf { Regex("""\b\d{3,4}[pP]\b""").containsMatchIn(it) }
    }

    private fun extractResolutionFromSingle(target: String): String? {
        val upper = target.uppercase(Locale.US)
        when {
            Regex("""\b2160P?\b""").containsMatchIn(upper) -> return "4K 2160p"
            Regex("""\b1440P?\b""").containsMatchIn(upper) -> return "1440p"
            Regex("""\b1080P?\b""").containsMatchIn(upper) -> return "1080p"
            Regex("""\b720P?\b""").containsMatchIn(upper) -> return "720p"
            Regex("""\b480P?\b""").containsMatchIn(upper) -> return "480p"
            Regex("""\b360P?\b""").containsMatchIn(upper) -> return "360p"
        }
        val stripped = upper.replace(Regex("""\b(?:4KHDHUB|DS4K|HDRIP|HDTS|HDTV|HDTC|HDCAM)\b"""), " ")
        return when {
            Regex("""\b(?:4K|UHD)\b""").containsMatchIn(stripped) || stripped.contains("4KHDR") -> "4K 2160p"
            Regex("""\b2K\b""").containsMatchIn(stripped) -> "1440p"
            Regex("""\bFHD\b""").containsMatchIn(stripped) -> "1080p"
            Regex("""\bHD\b""").containsMatchIn(stripped) -> "720p"
            Regex("""\bSD\b""").containsMatchIn(stripped) -> "480p"
            else -> null
        }
    }

    /**
     * Resolves a concise Server › Subserver hierarchy title for download source rows and hero cards.
     */
    fun formatStreamHierarchyLabel(stream: StreamItem): String {
        val fallback = stream.name?.takeIf { it.isNotBlank() }
            ?: stream.sourceName?.takeIf { it.isNotBlank() }
            ?: stream.addonName
        return com.netvio.ui.components.formatServerHierarchyTitle(
            primaryServer = stream.server,
            subServer = stream.subServer,
            fallbackName = fallback
        )
    }

    /**
     * Builds concise, non-cluttered metadata pill labels for a StreamItem.
     */
    fun buildStreamMetadataPills(
        stream: StreamItem,
        includeResolution: Boolean = true
    ): List<String> {
        val pills = mutableListOf<String>()
        if (includeResolution) {
            extractResolution(stream.quality, stream.name ?: stream.title)?.let { pills.add(it) }
        }
        val streamTypePill = when {
            stream.isTorrentStream || stream.container == com.netvio.core.model.StreamContainer.P2P -> null
            stream.container == com.netvio.core.model.StreamContainer.HLS ||
                stream.streamType?.equals("hls", ignoreCase = true) == true ||
                stream.streamType?.equals("m3u8", ignoreCase = true) == true -> {
                if (stream.isAdaptive == true) "Adaptive HLS" else "HLS"
            }
            stream.container == com.netvio.core.model.StreamContainer.DASH ||
                stream.streamType?.equals("dash", ignoreCase = true) == true -> "DASH"
            stream.container == com.netvio.core.model.StreamContainer.MKV ||
                stream.streamType?.equals("mkv", ignoreCase = true) == true -> "Direct MKV"
            stream.container == com.netvio.core.model.StreamContainer.MP4 ||
                stream.streamType?.equals("mp4", ignoreCase = true) == true -> "Direct MP4"
            stream.container == com.netvio.core.model.StreamContainer.WEBM -> "Direct WebM"
            stream.container == com.netvio.core.model.StreamContainer.TS -> "MPEG-TS"
            else -> stream.streamType?.trim()?.takeIf {
                it.isNotBlank() &&
                    !it.equals("auto", ignoreCase = true) &&
                    !it.equals("direct", ignoreCase = true)
            }
        }
        streamTypePill?.let { pills.add(it) }

        val normalizedLangs = stream.audioLanguages.mapNotNull { raw ->
            val clean = raw.trim().lowercase(Locale.US)
            when {
                clean.isBlank() || clean == "und" -> null
                clean == "multi" || clean.contains("multi") -> "MULTI"
                clean == "dual" || clean.contains("dual") -> "MULTI"
                clean.startsWith("en") -> "ENG"
                clean.startsWith("hi") -> "HIN"
                clean.startsWith("ja") || clean.startsWith("jp") -> "JPN"
                clean.startsWith("ko") -> "KOR"
                clean.startsWith("es") -> "SPA"
                clean.startsWith("fr") -> "FRE"
                clean.startsWith("de") -> "GER"
                clean.startsWith("ta") -> "TAM"
                clean.startsWith("te") -> "TEL"
                clean.length <= 3 -> clean.uppercase(Locale.US)
                else -> clean.take(3).uppercase(Locale.US)
            }
        }.distinct()
        val langBadge = when {
            "MULTI" in normalizedLangs || normalizedLangs.size >= 3 -> "[MULTI]"
            normalizedLangs.size == 2 -> "[${normalizedLangs.joinToString("/")}]"
            normalizedLangs.size == 1 -> "[${normalizedLangs.first()}]"
            else -> null
        }
        langBadge?.let { pills.add(it) }

        stream.sourceType?.takeIf { it.isNotBlank() }?.let { pills.add(it.trim()) }
        stream.hdrType?.takeIf { it.isNotBlank() }?.let { pills.add(it.trim()) }
        stream.codec?.takeIf { it.isNotBlank() }?.let { pills.add(it.trim()) }
        stream.audioFormat?.takeIf { it.isNotBlank() }?.let { pills.add(it.trim()) }
        stream.tags.mapNotNull { it.trim().takeIf(String::isNotBlank) }.take(2).forEach { tag ->
            if (pills.none { it.equals(tag, ignoreCase = true) }) {
                pills.add(tag)
            }
        }
        return pills.distinctBy { it.uppercase(Locale.US) }.take(6)
    }

    /**
     * Parses duration string (e.g., "2h 15m", "45m", "120 min") into total minutes.
     */
    fun parseRuntimeMinutes(duration: String?): Int {
        if (duration == null) return 120
        val cleaned = duration.lowercase(Locale.US)
        val hourMatch = Regex("""(\d+)\s*h""").find(cleaned)
        val minMatch = Regex("""(\d+)\s*m""").find(cleaned)
        val hours = hourMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val mins = minMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val total = hours * 60 + mins
        return if (total > 0) total else 120
    }

    /**
     * Estimates stream size based on media runtime and stream resolution (preserves old UI logic).
     */
    fun calculateEstimatedStreamSize(runtimeMin: Int, quality: String?): String {
        val q = quality ?: ""
        val gbPerHour = when {
            q.contains("4K", ignoreCase = true) || q.contains("2160") || q.contains("UHD", ignoreCase = true) -> 4.5
            q.contains("1080") || q.contains("FHD", ignoreCase = true) -> 2.2
            q.contains("720") || q.contains("HD", ignoreCase = true) -> 1.2
            q.contains("480") || q.contains("SD", ignoreCase = true) -> 0.6
            else -> 1.5
        }
        val hours = runtimeMin / 60.0
        val totalGb = hours * gbPerHour
        return if (totalGb >= 1.0) {
            String.format(Locale.US, "%.2f GB", totalGb)
        } else {
            val mb = (totalGb * 1024).toInt()
            "$mb MB"
        }
    }

    /**
     * Returns common resolution if every source shares the exact same resolution; otherwise null.
     */
    fun parseCommonResolution(streams: List<StreamItem>): String? {
        if (streams.isEmpty()) return null
        val resolutions = streams.mapNotNull { extractResolution(it.quality, it.name ?: it.title) }
        return if (resolutions.size == streams.size && resolutions.distinct().size == 1) {
            resolutions.first()
        } else {
            null
        }
    }

    /**
     * Parsed size components for typography layout and count-up animation.
     */
    fun parseStreamSize(raw: String?, fallbackEstimate: String = "2.00 GB"): ParsedStreamSize {
        val input = raw?.takeIf { it.isNotBlank() } ?: fallbackEstimate
        val cleaned = input.replace(",", "").trim().removePrefix("~").trim()
        val regex = Regex("""([0-9]+(?:\.[0-9]+)?)\s*([a-zA-Z]+)?""")
        val match = regex.find(cleaned)

        if (match != null) {
            val numStr = match.groupValues[1]
            val numeric = numStr.toDoubleOrNull() ?: 0.0
            val unitStr = match.groupValues[2].ifEmpty { "GB" }.uppercase(Locale.US)
            val formatted = String.format(Locale.US, "%.2f", numeric)
            return ParsedStreamSize(
                numericValue = numeric,
                formattedNumeral = formatted,
                unit = unitStr
            )
        }

        return ParsedStreamSize(numericValue = 0.0, formattedNumeral = "0.00", unit = "GB")
    }

    /**
     * Accessibility contentDescription generator for a stream source.
     */
    fun getStreamAccessibilityDescription(stream: StreamItem, displaySize: String): String {
        val quality = extractResolution(stream.quality, stream.name) ?: stream.quality ?: if (stream.isTorrentStream) "Torrent" else "Direct"
        val sizeText = displaySize.replace("GB", "gigabytes", ignoreCase = true)
            .replace("MB", "megabytes", ignoreCase = true)
        val source = stream.sourceName?.takeIf { it.isNotBlank() } ?: stream.addonName

        return if (stream.isTorrentStream) {
            val seeds = stream.seeders ?: 0
            "$quality, $sizeText, $seeds seeds, torrent via $source. Download"
        } else {
            "$quality, $sizeText, direct via $source. Download"
        }
    }

    /**
     * Generates a stable, collision-free key for a stream item.
     * Sanitizes special characters to avoid illegal Compose key issues.
     */
    fun getStableStreamKey(stream: StreamItem, disambiguationIndex: Int = 0): String {
        val rawId = stream.playableDirectUrl
            ?: stream.effectiveMagnetOrHash
            ?: stream.url
            ?: "${stream.name.orEmpty()}_${stream.title.orEmpty()}_${stream.quality.orEmpty()}_${stream.size.orEmpty()}"
        val sanitized = rawId.replace(Regex("""[^a-zA-Z0-9._-]"""), "_").take(120).ifBlank { "stream" }
        val addon = stream.addonId.ifBlank { "unknown" }
        return if (disambiguationIndex == 0) {
            "${addon}_$sanitized"
        } else {
            "${addon}_${sanitized}_$disambiguationIndex"
        }
    }
}

data class KeyedStreamItem(
    val key: String,
    val stream: StreamItem
)

/**
 * Maps a list of StreamItem to KeyedStreamItem, strictly enforcing unique keys
 * via an occurrence disambiguation counter to prevent Compose LazyColumn key collision crashes.
 */
fun List<StreamItem>.toKeyedStreamItems(): List<KeyedStreamItem> {
    val seenCounts = mutableMapOf<String, Int>()
    return map { stream ->
        val rawKey = DownloadTokens.getStableStreamKey(stream, 0)
        val count = seenCounts.getOrDefault(rawKey, 0)
        seenCounts[rawKey] = count + 1
        val uniqueKey = "row_${if (count == 0) rawKey else "${rawKey}_$count"}"
        KeyedStreamItem(key = uniqueKey, stream = stream)
    }
}

data class RankedStreams(
    val hero: StreamItem?,
    val remaining: List<StreamItem>
)

data class ParsedStreamSize(
    val numericValue: Double,
    val formattedNumeral: String,
    val unit: String
)

enum class DownloadTab(val title: String) {
    ALL("All"),
    P2P("P2P"),
    DIRECT("Direct")
}

enum class StreamDownloadState {
    IDLE,
    STARTING,
    ADDED
}

@Composable
fun isReduceMotion(): Boolean {
    val localReduce = LocalReduceMotion.current
    if (localReduce) return true
    val context = LocalContext.current
    return remember(context) {
        try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1.0f
            ) == 0f
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Editorial press modifier with spring physics and overshoot on release.
 */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.editorialPress(
    pressedScale: Float = 0.98f,
    pressedColor: Color = DownloadTokens.pressedSurface,
    normalColor: Color = Color.Transparent,
    enabled: Boolean = true,
    isReduceMotion: Boolean = false,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null
): Modifier = composed {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val scale by animateFloatAsState(
        targetValue = if (isPressed && enabled && !isReduceMotion) pressedScale else 1f,
        animationSpec = if (isReduceMotion) snap() else NetvioMotionTokens.SpringPress,
        label = "editorialPressScale"
    )

    val backgroundColor by animateColorAsState(
        targetValue = if (isPressed && enabled && !isReduceMotion) pressedColor else normalColor,
        animationSpec = if (isReduceMotion) snap() else tween(Motion.DurationMicro, easing = Motion.EaseOutQuint),
        label = "editorialPressBg"
    )

    this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .background(backgroundColor)
        .then(
            if (onLongClick != null) {
                Modifier.combinedClickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    onLongClick = onLongClick,
                    onClick = onClick
                )
            } else {
                Modifier.clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    enabled = enabled,
                    onClick = onClick
                )
            }
        )
}

/**
 * Download indicator handling transitions between Arrow, Progress Ring, and Animated Check Mark.
 */
@Composable
fun EditorialDownloadIndicator(
    state: StreamDownloadState,
    tintColor: Color = Color.White,
    iconSize: Dp = 20.dp,
    modifier: Modifier = Modifier
) {
    val reduceMotion = isReduceMotion()

    val arrowAlpha by animateFloatAsState(
        targetValue = if (state == StreamDownloadState.IDLE) 1f else 0f,
        animationSpec = if (reduceMotion) snap() else tween(150),
        label = "arrowAlpha"
    )
    val arrowTranslationY by animateFloatAsState(
        targetValue = if (state == StreamDownloadState.IDLE) 0f else 6f,
        animationSpec = if (reduceMotion) snap() else tween(150),
        label = "arrowTranslationY"
    )
    val progressAlpha by animateFloatAsState(
        targetValue = if (state == StreamDownloadState.STARTING) 1f else 0f,
        animationSpec = if (reduceMotion) snap() else tween(
            durationMillis = 150,
            delayMillis = if (state == StreamDownloadState.STARTING) 50 else 0
        ),
        label = "progressAlpha"
    )

    Box(
        modifier = modifier.size(iconSize),
        contentAlignment = Alignment.Center
    ) {
        if (arrowAlpha > 0.01f) {
            Icon(
                imageVector = Icons.Filled.ArrowDownward,
                contentDescription = null,
                tint = tintColor,
                modifier = Modifier
                    .size(iconSize)
                    .graphicsLayer {
                        alpha = arrowAlpha
                        translationY = arrowTranslationY.dp.toPx()
                    }
            )
        }
        if (progressAlpha > 0.01f) {
            CircularProgressIndicator(
                modifier = Modifier
                    .size(iconSize)
                    .graphicsLayer { alpha = progressAlpha },
                strokeWidth = 2.dp,
                color = Color.White
            )
        }
        if (state == StreamDownloadState.ADDED) {
            AnimatedCheckMark(
                size = iconSize,
                color = Color.White,
                reduceMotion = reduceMotion
            )
        }
    }
}

/**
 * Animated CheckMark drawn with PathMeasure path trim over 250ms.
 */
@Composable
fun AnimatedCheckMark(
    size: Dp,
    color: Color,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier
) {
    val progress = remember { Animatable(if (reduceMotion) 1f else 0f) }

    LaunchedEffect(Unit) {
        if (!reduceMotion) {
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 250, easing = FastOutSlowInEasing)
            )
        }
    }

    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height

        val path = Path().apply {
            moveTo(w * 0.22f, h * 0.52f)
            lineTo(w * 0.42f, h * 0.72f)
            lineTo(w * 0.78f, h * 0.30f)
        }

        if (reduceMotion || progress.value >= 0.99f) {
            drawPath(
                path = path,
                color = color,
                style = Stroke(
                    width = 2.dp.toPx(),
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round
                )
            )
        } else if (progress.value > 0.01f) {
            val measure = PathMeasure()
            measure.setPath(path, false)
            val trimPath = Path()
            measure.getSegment(0f, measure.length * progress.value, trimPath, true)
            drawPath(
                path = trimPath,
                color = color,
                style = Stroke(
                    width = 2.dp.toPx(),
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round
                )
            )
        }
    }
}
