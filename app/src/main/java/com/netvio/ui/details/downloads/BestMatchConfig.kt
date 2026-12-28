package com.netvio.ui.details.downloads

/**
 * User configuration for Choose Stream result ordering
 * ([DownloadTokens.rankPlaybackStreams]), edited from
 * Settings > Playback > Streaming & Quality. There is no Best match
 * card; matching streams simply rank first in the results.
 *
 * The quality parameter is NOT a separate setting: [qualityHeight] comes
 * from the existing "Default stream quality" preference (Auto resolves to
 * 1080), the same preference player auto-pick and downloads already use.
 * Every default reproduces the original hardcoded rule exactly: 1080p pool
 * first, known size at most 4 GB, direct/cached links before peer
 * torrents, smallest file wins.
 */

/** Largest known file size ranked first; heavier links rank below. */
enum class BestMatchMaxSize(
    val prefValue: String,
    /** Size cap in gigabytes, or null for no limit. */
    val maxSizeGb: Double?
) {
    GB2("2", 2.0),
    GB4("4", 4.0),
    GB8("8", 8.0),
    NO_LIMIT("none", null);

    companion object {
        fun fromPreference(value: String?): BestMatchMaxSize =
            entries.firstOrNull { it.prefValue == value?.trim()?.lowercase() } ?: GB4
    }
}

/** Which link class ranks first. */
enum class BestMatchSourceType(val prefValue: String) {
    /** Direct or server-cached links first, peer torrents as fallback. */
    DIRECT_FIRST("direct"),

    /** Peer torrents first, direct or server-cached links as fallback. */
    TORRENT_FIRST("torrent"),

    /** Direct and torrent links compete in one pool. */
    ANY("any");

    companion object {
        fun fromPreference(value: String?): BestMatchSourceType =
            entries.firstOrNull { it.prefValue == value?.trim()?.lowercase() } ?: DIRECT_FIRST
    }
}

/** How results order within the preferred link class. */
enum class BestMatchPick(val prefValue: String) {
    /**
     * Smallest file wins (unknown sizes last). Peer torrents are the one
     * exception: seed health decides there, as in the original rule,
     * because the smallest torrent is often the least playable.
     */
    SMALLEST("smallest"),

    /** Highest seed count wins; ties go to the smaller file. */
    HIGHEST_SEEDS("seeds"),

    /** Highest resolution wins; ties go to the smaller file. */
    BEST_QUALITY("quality");

    companion object {
        fun fromPreference(value: String?): BestMatchPick =
            entries.firstOrNull { it.prefValue == value?.trim()?.lowercase() } ?: SMALLEST
    }
}

data class BestMatchConfig(
    /** Target resolution height from "Default stream quality" (Auto = 1080). */
    val qualityHeight: Int = 1080,
    val maxSize: BestMatchMaxSize = BestMatchMaxSize.GB4,
    val sourceType: BestMatchSourceType = BestMatchSourceType.DIRECT_FIRST,
    val pick: BestMatchPick = BestMatchPick.SMALLEST
)
