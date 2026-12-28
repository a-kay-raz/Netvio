package com.netvio.core.util

import com.netvio.core.cs3.Cs3CatalogSection
import com.netvio.core.cs3.Cs3Detail
import com.netvio.core.cs3.Cs3Item
import com.netvio.core.model.CastMember
import com.netvio.core.model.EpisodeItem
import com.netvio.core.model.MediaDetail
import com.netvio.core.model.MediaItem
import com.netvio.core.model.MediaType
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Identity encoding for CloudStream (CS3) content inside Netvio's generic
 * media pipeline.
 *
 * - Media id: `cs3:<pluginId>:<urlenc provider>:<urlenc url>` — carried as
 *   [MediaItem.id] / [MediaDetail.id], so details, the stream picker sheet
 *   (videoId = detail.id) and playback history all keep the CS3 origin.
 * - Episode data: `cs3ep:<pluginId>:<urlenc provider>:<urlenc episodeData>:<season>:<episode>`
 *   — carried as [EpisodeItem.data]; the trailing season/episode lets the
 *   existing episodeData parsing recover them, and the encoded payload is
 *   exactly what `Cs3Manager.loadLinks` needs, so no side map is required.
 * - Stream group id: `cs3:<pluginId>:<providerName>` (addonId of CS3 groups).
 * - Home catalog key: `cs3:<pluginId>:<urlenc provider>:<urlenc section>`.
 */

private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

private fun dec(value: String): String = try {
    URLDecoder.decode(value, "UTF-8")
} catch (_: Exception) {
    value
}

fun cs3MediaId(pluginId: String, providerName: String, url: String): String =
    "cs3:$pluginId:${enc(providerName)}:${enc(url)}"

data class Cs3MediaRef(val pluginId: String, val providerName: String, val url: String)

fun parseCs3MediaId(id: String?): Cs3MediaRef? {
    val clean = id?.trim().orEmpty()
    if (!clean.startsWith("cs3:")) return null
    val parts = clean.split(":", limit = 4)
    if (parts.size < 4 || parts[1].isBlank()) return null
    return Cs3MediaRef(parts[1], dec(parts[2]), dec(parts[3]))
}

fun isCs3MediaId(id: String?): Boolean = parseCs3MediaId(id) != null

fun cs3EpisodeData(
    pluginId: String,
    providerName: String,
    data: String,
    season: Int,
    episode: Int
): String = "cs3ep:$pluginId:${enc(providerName)}:${enc(data)}:$season:$episode"

data class Cs3EpisodeRef(
    val pluginId: String,
    val providerName: String,
    val data: String,
    val season: Int?,
    val episode: Int?
)

fun parseCs3EpisodeData(value: String?): Cs3EpisodeRef? {
    val clean = value?.trim().orEmpty()
    if (!clean.startsWith("cs3ep:")) return null
    val parts = clean.split(":")
    if (parts.size < 4 || parts[1].isBlank()) return null
    // Encoded segments contain no raw ':'; optional trailing season/episode.
    val season = parts.getOrNull(parts.size - 2)?.toIntOrNull()
    val episode = parts.getOrNull(parts.size - 1)?.toIntOrNull()
    val hasSeasonEpisode = parts.size >= 6 && season != null && episode != null
    return Cs3EpisodeRef(
        pluginId = parts[1],
        providerName = dec(parts[2]),
        data = dec(parts[3]),
        season = if (hasSeasonEpisode) season else null,
        episode = if (hasSeasonEpisode) episode else null
    )
}

fun cs3AddonId(pluginId: String, providerName: String): String =
    "cs3:$pluginId:$providerName"

data class Cs3AddonRef(val pluginId: String, val providerName: String)

fun parseCs3AddonId(addonId: String?): Cs3AddonRef? {
    val clean = addonId?.trim().orEmpty()
    if (!clean.startsWith("cs3:")) return null
    val parts = clean.split(":", limit = 3)
    if (parts.size < 3 || parts[1].isBlank() || parts[2].isBlank()) return null
    return Cs3AddonRef(parts[1], parts[2])
}

fun cs3CatalogKey(section: Cs3CatalogSection): String =
    "cs3:${section.pluginId}:${enc(section.providerName)}:${enc(section.sectionName)}"

data class Cs3CatalogRef(val pluginId: String, val providerName: String, val sectionName: String)

fun parseCs3CatalogKey(key: String?): Cs3CatalogRef? {
    val clean = key?.trim().orEmpty()
    if (!clean.startsWith("cs3:")) return null
    val parts = clean.split(":", limit = 4)
    if (parts.size < 4 || parts[1].isBlank()) return null
    return Cs3CatalogRef(parts[1], dec(parts[2]), dec(parts[3]))
}

fun cs3MediaType(type: String): MediaType = when (type.lowercase()) {
    "series", "tv", "anime" -> MediaType.TV_SERIES
    else -> MediaType.MOVIE
}

fun Cs3Item.toMediaItem(): MediaItem {
    ImageHeaderRegistry.register(posterUrl, posterHeaders)
    return MediaItem(
        id = cs3MediaId(pluginId, providerName, url),
        title = name,
        url = url,
        posterUrl = posterUrl,
        type = cs3MediaType(type),
        year = year,
        provider = providerName
    )
}

/**
 * Maps a loaded CS3 detail onto [MediaDetail]. [mediaId] is the originating
 * `cs3:` id so the detail keeps its origin for stream resolution; episode
 * payloads ride in [EpisodeItem.data] via [cs3EpisodeData].
 */
fun Cs3Detail.toMediaDetail(mediaId: String, pluginId: String, providerName: String): MediaDetail {
    val mediaType = cs3MediaType(type)
    val episodeItems = episodes.mapIndexed { index, ep ->
        val season = ep.season ?: 1
        val episode = ep.episode ?: (index + 1)
        EpisodeItem(
            id = "$mediaId:$season:$episode",
            title = ep.name?.takeIf { it.isNotBlank() } ?: "Episode $episode",
            seasonNumber = season,
            episodeNumber = episode,
            data = cs3EpisodeData(pluginId, providerName, ep.data, season, episode),
            thumbnail = ep.posterUrl ?: backgroundUrl ?: posterUrl,
            description = ep.description
        )
    }
    return MediaDetail(
        id = mediaId,
        title = name,
        url = dataUrl ?: parseCs3MediaId(mediaId)?.url.orEmpty(),
        posterUrl = posterUrl,
        backdropUrl = backgroundUrl ?: posterUrl,
        type = mediaType,
        year = year,
        synopsis = plot,
        genres = tags,
        duration = durationMinutes?.takeIf { it > 0 }?.let { "$it min" },
        episodes = episodeItems,
        rating = score?.takeIf { it > 0.0 }?.let { "%.1f".format(java.util.Locale.US, it) },
        provider = providerName,
        cast = cast.mapIndexed { index, actor ->
            CastMember(id = "cs3_cast_$index", name = actor)
        },
        logoUrl = logoUrl,
        recommendations = recommendations.map { it.toMediaItem() }
    )
}
