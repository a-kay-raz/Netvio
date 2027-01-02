package com.netvio.core.streams

import com.netvio.core.addons.isCustomStremioAddonId
import com.netvio.core.cs3.Cs3Detail
import com.netvio.core.cs3.Cs3Link
import com.netvio.core.cs3.Cs3Manager
import com.netvio.core.util.Cs3EpisodeRef
import com.netvio.core.util.Cs3MediaRef
import com.netvio.core.util.cs3AddonId
import com.netvio.core.util.parseCs3EpisodeData
import com.netvio.core.util.parseCs3MediaId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

object StreamsRepository {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _uiState = MutableStateFlow(StreamsUiState())
    val uiState: StateFlow<StreamsUiState> = _uiState.asStateFlow()

    private var activeJob: Job? = null
    private var activeRequestKey: String? = null
    private var lastLoadedKey: String? = null
    private var lastLoadedHadImdb: Boolean = false
    private var lastLoadedHadTitle: Boolean = false

    fun requestToken(
        type: String,
        videoId: String,
        season: Int? = null,
        episode: Int? = null,
        title: String? = null,
        year: Int? = null,
        imdbId: String? = null
    ): String {
        val p2pEnabled = com.netvio.core.p2p.P2pSettingsRepository.isP2pEnabled()
        val hasActiveDebrid = com.netvio.core.debrid.DebridManager.hasActiveDebrid()
        return "$type::$videoId::$season::$episode::$title::$year::$imdbId::p2p=$p2pEnabled::debrid=$hasActiveDebrid"
    }

    fun load(
        type: String,
        videoId: String,
        season: Int? = null,
        episode: Int? = null,
        title: String? = null,
        year: Int? = null,
        forceRefresh: Boolean = false,
        originalLanguage: String? = null,
        imdbId: String? = null
    ) {
        val requestToken = requestToken(type, videoId, season, episode, title, year, imdbId)
        val currentState = _uiState.value

        if (!forceRefresh &&
            lastLoadedKey == requestToken &&
            currentState.requestToken == requestToken &&
            currentState.allStreams.isNotEmpty() &&
            (imdbId == null || lastLoadedHadImdb) &&
            (title == null || lastLoadedHadTitle)
        ) {
            return
        }

        lastLoadedKey = requestToken
        lastLoadedHadImdb = !imdbId.isNullOrBlank()
        lastLoadedHadTitle = !title.isNullOrBlank()
        activeRequestKey = requestToken
        activeJob?.cancel()

        val prepared = prepareStreamQuery(
            type = type,
            videoId = videoId,
            season = season,
            episode = episode,
            title = title,
            year = year,
            originalLanguage = originalLanguage,
            imdbId = imdbId
        )

        if (prepared.cs3Providers.isEmpty() && prepared.addons.isEmpty()) {
            _uiState.value = StreamsUiState(
                requestToken = requestToken,
                isAnyLoading = false,
                emptyStateReason = StreamsEmptyStateReason.NoCompatibleAddons
            )
            return
        }

        val initialGroups = buildInitialGroups(prepared)

        _uiState.value = StreamsUiState(
            requestToken = requestToken,
            groups = initialGroups,
            isAnyLoading = true,
            emptyStateReason = null
        )

        activeJob = scope.launch {
            executeStreamTasks(prepared) { completion ->
                // Warm DoH cache for stream hosts so resolve /
                // failover hops skip DNS delay.
                runCatching {
                    val hosts = completion.streams.mapNotNull { item ->
                        item.playableDirectUrl?.let { url ->
                            runCatching { java.net.URI(url).host }.getOrNull()
                        }
                    }.distinct().take(12)
                    if (hosts.isNotEmpty()) {
                        com.netvio.core.network.DohDns.DEFAULT.prefetch(*hosts.toTypedArray())
                    }
                }
                _uiState.update { current ->
                    // Stale completion from a superseded/cleared request:
                    // its groups share addon ids with the new request, so
                    // merging would inject the old title's streams.
                    if (current.requestToken != requestToken) return@update current
                    val updatedGroups = current.groups.map { group ->
                        if (group.addonId != completion.addonId) {
                            group
                        } else {
                            val mergedStreams = if (prepared.isLiveTv || prepared.isCustomId) {
                                (group.streams + completion.streams)
                            } else {
                                (group.streams + completion.streams).sortedForGroupedDisplay()
                            }
                            group.copy(
                                streams = mergedStreams,
                                isLoading = false,
                                error = if (mergedStreams.isEmpty()) completion.error else null
                            )
                        }
                    }

                    val stillLoading = updatedGroups.any { it.isLoading }
                    val allAvailable = updatedGroups.flatMap { it.streams }
                    val bestAutoPlay = current.autoPlayStream ?: allAvailable.firstOrNull { it.playableDirectUrl != null }

                    current.copy(
                        groups = updatedGroups,
                        isAnyLoading = stillLoading,
                        autoPlayStream = bestAutoPlay,
                        emptyStateReason = if (!stillLoading && allAvailable.isEmpty()) {
                            // Empty results are never cached: clear the
                            // loaded key so reopening this title always
                            // refetches instead of staying empty.
                            if (activeRequestKey == requestToken) {
                                lastLoadedKey = null
                            }
                            StreamsEmptyStateReason.NoStreamsFound
                        } else null
                    )
                }
            }
        }
    }

    /**
     * Fetches streams in an isolated coroutine without mutating [uiState] or cancelling
     * any foreground stream loading (used by background batch episode downloads).
     */
    suspend fun fetchStreamsSnapshot(
        type: String,
        videoId: String,
        season: Int? = null,
        episode: Int? = null,
        title: String? = null,
        year: Int? = null,
        originalLanguage: String? = null,
        imdbId: String? = null,
        timeoutMs: Long = 35_000L
    ): List<StreamItem> {
        val prepared = prepareStreamQuery(
            type = type,
            videoId = videoId,
            season = season,
            episode = episode,
            title = title,
            year = year,
            originalLanguage = originalLanguage,
            imdbId = imdbId
        )
        if (prepared.cs3Providers.isEmpty() && prepared.addons.isEmpty()) return emptyList()

        val collected = java.util.Collections.synchronizedList(mutableListOf<StreamItem>())
        withTimeoutOrNull(timeoutMs) {
            executeStreamTasks(prepared) { completion ->
                if (completion.streams.isNotEmpty()) {
                    collected.addAll(completion.streams)
                }
            }
        }
        val snapshot = synchronized(collected) { collected.toList() }
        return if (prepared.isLiveTv || prepared.isCustomId) {
            snapshot
        } else {
            snapshot.sortedForGroupedDisplay()
        }
    }

    private data class Cs3ProviderRef(
        val pluginId: String,
        val pluginName: String,
        val providerName: String
    ) {
        val addonId: String get() = cs3AddonId(pluginId, providerName)
    }

    private data class PreparedStreamQuery(
        val normType: String,
        val isCustomId: Boolean,
        val isLiveTv: Boolean,
        val cleanTmdbId: String,
        val effectiveOriginalLanguage: String?,
        val season: Int?,
        val episode: Int?,
        val title: String?,
        val year: Int?,
        val imdbId: String?,
        val cs3Providers: List<Cs3ProviderRef>,
        val cs3Origin: Cs3MediaRef?,
        val cs3Episode: Cs3EpisodeRef?,
        val addons: List<com.netvio.core.addons.ManagedAddon>
    )

    private fun normalizeStreamType(value: String): String =
        when (value.lowercase().trim()) {
            "series", "show", "other", "tv_series" -> "tv"
            "movies" -> "movie"
            "anime" -> "anime"
            else -> value.lowercase().trim()
        }

    private fun streamContentId(
        videoId: String,
        season: Int? = null,
        episode: Int? = null
    ): String {
        val trimmed = videoId.trim()
        if (trimmed.isBlank()) return videoId
        // CS3 ids are self-contained; never strip their encoded segments.
        if (trimmed.startsWith("cs3:") || trimmed.startsWith("cs3ep:")) return trimmed
        val withoutPrefix = when {
            trimmed.startsWith("tmdb:") -> trimmed.removePrefix("tmdb:")
            trimmed.startsWith("tmdb/") -> trimmed.removePrefix("tmdb/")
            else -> trimmed
        }
        val withoutEpisodeSuffix = if (season != null && episode != null) {
            withoutPrefix.removeSuffix(":$season:$episode")
        } else {
            withoutPrefix
        }
        return withoutEpisodeSuffix.substringBefore('/').ifBlank { trimmed }
    }

    private fun cs3ProvidersForType(normType: String): List<Cs3ProviderRef> =
        Cs3Manager.installedEnabledPlugins().flatMap { plugin ->
            plugin.providers
                .filter { it.enabled }
                .filter { provider ->
                    val types = provider.supportedTypes.map { it.lowercase() }
                    // supportedTypes carries CS3 TvType names
                    // (Movie, TvSeries, Anime, AsianDrama, Cartoon, ...).
                    types.isEmpty() || when (normType) {
                        "movie" -> types.any { it in setOf("movie", "animemovie") }
                        "anime" -> types.any {
                            it in setOf("anime", "animemovie", "series", "tv", "tvseries")
                        }
                        "tv", "series" -> types.any {
                            it in setOf("series", "tv", "tvseries", "anime", "asiandrama", "cartoon")
                        }
                        else -> normType in types
                    }
                }
                .map { provider -> Cs3ProviderRef(plugin.id, plugin.name, provider.name) }
        }

    private fun prepareStreamQuery(
        type: String,
        videoId: String,
        season: Int?,
        episode: Int?,
        title: String?,
        year: Int?,
        originalLanguage: String?,
        imdbId: String?
    ): PreparedStreamQuery {
        val normType = normalizeStreamType(type)
        val cs3Origin = parseCs3MediaId(videoId)
        val cs3Episode = parseCs3EpisodeData(videoId)
        val isCs3 = cs3Origin != null || cs3Episode != null
        val isCustomId = !isCs3 && isCustomStremioAddonId(videoId)
        val isLiveTv = normType == "live" || normType == "channel" || normType == "live_tv" || (normType == "tv" && isCustomId)
        val cleanTmdbId = if (isLiveTv) videoId.trim() else streamContentId(videoId, season, episode)
        val effectiveOriginalLanguage = originalLanguage ?: if (normType == "anime") "ja" else null
        val effectiveSeason = season ?: cs3Episode?.season
        val effectiveEpisode = episode ?: cs3Episode?.episode

        val cs3Providers = if (isLiveTv) emptyList() else cs3ProvidersForType(normType)
        val addonRepo = com.netvio.core.addons.AddonRepository.getInstanceOrNull()
        val targetAddonType = if (isLiveTv) "live" else normType
        // A CS3 id is not a Stremio id: pass an empty id so addons are
        // matched by type only, then queried with the resolved IMDb/TMDB id.
        // Without a title or IMDb id there is nothing to query addons with.
        val addons = if (isCs3 && title.isNullOrBlank() && imdbId.isNullOrBlank()) {
            emptyList()
        } else {
            addonRepo?.getEnabledAddonsForType(
                targetAddonType,
                if (isCs3) "" else cleanTmdbId
            ) ?: emptyList()
        }

        return PreparedStreamQuery(
            normType = normType,
            isCustomId = isCustomId,
            isLiveTv = isLiveTv,
            cleanTmdbId = cleanTmdbId,
            effectiveOriginalLanguage = effectiveOriginalLanguage,
            season = effectiveSeason,
            episode = effectiveEpisode,
            title = title,
            year = year,
            imdbId = imdbId,
            cs3Providers = cs3Providers,
            cs3Origin = cs3Origin,
            cs3Episode = cs3Episode,
            addons = addons
        )
    }

    private fun buildInitialGroups(prepared: PreparedStreamQuery): List<AddonStreamGroup> {
        val cs3Groups = prepared.cs3Providers.map { provider ->
            AddonStreamGroup(
                addonName = provider.providerName,
                addonId = provider.addonId,
                streams = emptyList(),
                isLoading = true
            )
        }
        val addonGroups = prepared.addons.map { addon ->
            AddonStreamGroup(
                addonName = addon.displayTitle,
                addonId = addon.streamAddonInstanceId(addon.manifest?.id ?: addon.displayTitle),
                streams = emptyList(),
                isLoading = true
            )
        }
        return cs3Groups + addonGroups
    }

    private suspend fun executeStreamTasks(
        prepared: PreparedStreamQuery,
        onCompletion: (StreamLoadCompletion.Group) -> Unit
    ) {
        coroutineScope {
            val normType = prepared.normType
            val isCustomId = prepared.isCustomId
            val isLiveTv = prepared.isLiveTv
            val cleanTmdbId = prepared.cleanTmdbId
            val effectiveOriginalLanguage = prepared.effectiveOriginalLanguage
            val season = prepared.season
            val episode = prepared.episode
            val title = prepared.title
            val year = prepared.year
            val imdbId = prepared.imdbId
            val cs3Providers = prepared.cs3Providers
            val addons = prepared.addons

            val totalTasks = cs3Providers.size + addons.size
            val completions = Channel<StreamLoadCompletion>(capacity = Channel.BUFFERED)

            val isCs3 = prepared.cs3Origin != null || prepared.cs3Episode != null
            val baseId = if (isLiveTv || isCustomId || isCs3) cleanTmdbId else cleanTmdbId.substringBefore(':')
            val isTv = !isLiveTv && (normType == "series" || normType == "tv")
            val p2pEnabled = com.netvio.core.p2p.P2pSettingsRepository.isP2pEnabled()
            val hasActiveDebrid = com.netvio.core.debrid.DebridManager.hasActiveDebrid()

            val canonicalTmdbId: String
            val effectiveImdbId: String?
            val effectiveTitle: String?
            val effectiveYear: Int?
            var cachedEnriched: com.netvio.core.util.TmdbBridge.EnrichedMetadata? = null

            if (isLiveTv || isCustomId) {
                canonicalTmdbId = cleanTmdbId
                effectiveImdbId = null
                effectiveTitle = title
                effectiveYear = year
            } else {
                var resolvedTmdbId = if (baseId.startsWith("tt") && cs3Providers.isNotEmpty()) {
                    com.netvio.core.util.TmdbBridge.findTmdbIdByImdb(
                        client = com.netvio.core.network.DohDns.metadataClient,
                        imdbId = baseId,
                        isTv = isTv
                    ) ?: baseId
                } else {
                    baseId
                }

                if (resolvedTmdbId.startsWith("mal:", ignoreCase = true) ||
                    resolvedTmdbId.startsWith("jikan:", ignoreCase = true) ||
                    (!resolvedTmdbId.all { it.isDigit() } && !resolvedTmdbId.startsWith("tt"))
                ) {
                    if (!title.isNullOrBlank()) {
                        val searched = com.netvio.core.util.TmdbBridge.searchTmdbId(
                            client = com.netvio.core.network.DohDns.metadataClient,
                            title = title,
                            year = year,
                            isTv = isTv
                        )
                        if (searched != null) {
                            resolvedTmdbId = searched
                        }
                    }
                }

                canonicalTmdbId = resolvedTmdbId

                val canonicalImdbId = when {
                    !imdbId.isNullOrBlank() && imdbId.startsWith("tt") -> imdbId
                    baseId.startsWith("tt") -> baseId
                    canonicalTmdbId.all { it.isDigit() } -> com.netvio.core.util.TmdbBridge.resolveImdbId(
                        tmdbId = canonicalTmdbId,
                        isTv = isTv
                    )
                    else -> null
                }

                cachedEnriched = com.netvio.core.util.TmdbBridge.loadCachedEnrichedDetails(canonicalTmdbId, isTv = isTv)
                val preliminaryImdbId = canonicalImdbId?.takeIf { it.startsWith("tt") }
                    ?: cachedEnriched?.imdbId?.takeIf { it.startsWith("tt") }
                val needsLiveEnrichment = title.isNullOrBlank() ||
                    year == null ||
                    preliminaryImdbId.isNullOrBlank() ||
                    normType.equals("anime", ignoreCase = true)
                if (cachedEnriched == null &&
                    needsLiveEnrichment &&
                    (canonicalTmdbId.all { it.isDigit() } || canonicalTmdbId.startsWith("tt"))
                ) {
                    cachedEnriched = com.netvio.core.util.TmdbBridge.fetchEnrichedDetails(
                        client = com.netvio.core.network.DohDns.metadataClient,
                        tmdbId = canonicalTmdbId,
                        isTv = isTv,
                        providerName = "tmdb"
                    )
                }

                effectiveImdbId = canonicalImdbId?.takeIf { it.startsWith("tt") }
                    ?: cachedEnriched?.imdbId?.takeIf { it.startsWith("tt") }
                    ?: if (canonicalTmdbId.all { it.isDigit() }) {
                        com.netvio.core.util.TmdbBridge.resolveImdbId(
                            tmdbId = canonicalTmdbId,
                            isTv = isTv
                        )
                    } else null
                effectiveTitle = title ?: cachedEnriched?.title
                effectiveYear = year ?: cachedEnriched?.year
            }

            val isAnime = !isLiveTv && (normType == "anime" || effectiveOriginalLanguage.equals("ja", ignoreCase = true))
            val absoluteEpisode = if (!isLiveTv && season != null && episode != null) {
                val shouldCalculate = isAnime || (cachedEnriched?.isAnime == true)
                if (shouldCalculate) {
                    com.netvio.core.util.TmdbBridge.resolveAnimeAbsoluteEpisode(
                        tmdbId = canonicalTmdbId,
                        imdbId = effectiveImdbId,
                        season = season,
                        episode = episode,
                        seasonEpisodeCounts = cachedEnriched?.seasonEpisodeCounts ?: emptyMap()
                    )
                } else null
            } else null

            val effectiveAddonId = effectiveImdbId ?: canonicalTmdbId
            val addonStreamId = if (!isLiveTv && season != null && episode != null && season >= 0) "$effectiveAddonId:$season:$episode" else effectiveAddonId

            val streamHints = cachedEnriched?.toMatchHints(
                isTv = isTv,
                season = season,
                episode = episode,
                absoluteEpisode = absoluteEpisode
            ) ?: com.netvio.core.model.MatchHints(
                tmdbId = canonicalTmdbId.toIntOrNull() ?: 0,
                imdbId = effectiveImdbId,
                type = if (isAnime) com.netvio.core.model.ContentType.ANIME else if (isTv) com.netvio.core.model.ContentType.TV_SERIES else com.netvio.core.model.ContentType.MOVIE,
                titles = setOfNotNull(effectiveTitle).filter { it.isNotBlank() }.toSet(),
                year = effectiveYear,
                season = season,
                episode = episode,
                absoluteEpisode = absoluteEpisode
            )

            // Concurrently query each enabled CS3 provider. A CS3-origin
            // item resolves through its owning provider directly; any
            // other item is cross-searched by title in every provider.
            cs3Providers.forEach { provider ->
                launch(Dispatchers.IO) {
                    try {
                        val links = withTimeoutOrNull(90_000L) {
                            resolveCs3ProviderLinks(
                                provider = provider,
                                origin = prepared.cs3Origin,
                                episodeRef = prepared.cs3Episode,
                                season = season,
                                episode = episode,
                                title = effectiveTitle,
                                year = effectiveYear
                            )
                        } ?: emptyList()
                        val mappedItems = links
                            .filter { it.url.isNotBlank() }
                            .map { link ->
                                link.toStreamItem(
                                    addonName = provider.providerName,
                                    addonId = provider.addonId,
                                    originalLanguage = effectiveOriginalLanguage
                                )
                            }
                        // CS3 links get wrong-link checks too: real-link
                        // filter, then match scoring. Extractor names are
                        // often just server/quality labels, so only hard
                        // contradictions (wrong S/E, year, sequel, TV
                        // markers on a movie) reject; low title
                        // similarity alone does not.
                        val streamItems = StreamLinkValidator.dedupe(
                            StreamLinkValidator.filterRealLinks(
                                mappedItems,
                                streamHints.titles
                            ).mapNotNull { item ->
                                val result = com.netvio.core.matcher.MatchScorer
                                    .scoreStream(streamHints, item)
                                if (result.score <= 0.0 && !result.isAccepted) {
                                    null
                                } else {
                                    item.copy(matchScore = result.score)
                                }
                            }
                        ).filter { item ->
                                com.netvio.core.p2p.P2pStreamPolicy.shouldIncludeStream(
                                    isTorrentStream = item.isTorrentStream,
                                    p2pEnabled = p2pEnabled,
                                    hasActiveDebrid = hasActiveDebrid
                                )
                            }
                        completions.trySend(
                            StreamLoadCompletion.Group(
                                addonId = provider.addonId,
                                addonName = provider.providerName,
                                streams = streamItems,
                                error = null
                            )
                        )
                    } catch (t: Throwable) {
                        if (t is kotlinx.coroutines.CancellationException) throw t
                        completions.trySend(
                            StreamLoadCompletion.Group(
                                addonId = provider.addonId,
                                addonName = provider.providerName,
                                streams = emptyList(),
                                error = t.localizedMessage ?: "Failed to resolve streams"
                            )
                        )
                    }
                }
            }

            // Concurrently query each enabled Stremio addon
            addons.forEach { addon ->
                val addonId = addon.streamAddonInstanceId(addon.manifest?.id ?: addon.displayTitle)
                val streamResource = addon.manifest?.resources?.firstOrNull { it.name.equals("stream", ignoreCase = true) }
                val streamTypes = streamResource?.types?.takeIf { it.isNotEmpty() } ?: addon.manifest?.types.orEmpty()
                val declaredTypes = streamTypes.map { it.lowercase() }
                val effectivePrefixes = if (!streamResource?.idPrefixes.isNullOrEmpty()) {
                    streamResource!!.idPrefixes
                } else {
                    addon.manifest?.idPrefixes.orEmpty()
                }
                val addonSupportsTt = effectivePrefixes.isEmpty() || effectivePrefixes.any { it.startsWith("tt", ignoreCase = true) }
                val matchesPrefixes = effectivePrefixes.any { prefix ->
                    cleanTmdbId.startsWith(prefix, ignoreCase = true) ||
                    (prefix.endsWith(":") && cleanTmdbId.startsWith(prefix.removeSuffix(":"), ignoreCase = true))
                }
                val isSeries = !isLiveTv && (normType == "tv" || normType == "series" || (season != null && episode != null && season >= 0))

                val perAddonStreamId = when {
                    isLiveTv -> cleanTmdbId
                    matchesPrefixes || (isCustomId && !addonSupportsTt) -> {
                        if (isSeries && season != null && episode != null && season >= 0 && !cleanTmdbId.endsWith(":$season:$episode")) {
                            "$cleanTmdbId:$season:$episode"
                        } else {
                            cleanTmdbId
                        }
                    }
                    !effectiveImdbId.isNullOrBlank() && effectiveImdbId.startsWith("tt") && addonSupportsTt -> {
                        if (isSeries && season != null && episode != null && season >= 0 && !effectiveImdbId.endsWith(":$season:$episode")) {
                            "$effectiveImdbId:$season:$episode"
                        } else {
                            effectiveImdbId
                        }
                    }
                    isCustomId -> {
                        if (isSeries && season != null && episode != null && season >= 0 && !cleanTmdbId.endsWith(":$season:$episode")) {
                            "$cleanTmdbId:$season:$episode"
                        } else {
                            cleanTmdbId
                        }
                    }
                    else -> addonStreamId
                }

                val targetType = when {
                    isLiveTv -> {
                        listOf("tv", "channel", "live", "live_tv").firstOrNull { it in declaredTypes } ?: "tv"
                    }
                    normType == "anime" && ("anime" in declaredTypes) -> {
                        "anime"
                    }
                    isSeries -> {
                        when {
                            normType == "other" && "other" in declaredTypes && isCustomId -> "other"
                            "series" in declaredTypes -> "series"
                            "tv" in declaredTypes -> "tv"
                            normType in declaredTypes -> normType
                            "other" in declaredTypes -> "other"
                            else -> "series"
                        }
                    }
                    normType == "movie" -> {
                        when {
                            "movie" in declaredTypes -> "movie"
                            "movies" in declaredTypes -> "movies"
                            "other" in declaredTypes -> "other"
                            else -> "movie"
                        }
                    }
                    else -> {
                        listOf(normType, "movie", "other").firstOrNull { it in declaredTypes } ?: normType
                    }
                }

                launch(Dispatchers.IO) {
                    try {
                        val url = com.netvio.core.addons.buildAddonResourceUrl(
                            manifestUrl = addon.manifestUrl,
                            resource = "stream",
                            type = targetType,
                            id = perAddonStreamId,
                            extraPathSegment = null
                        )
                        val response = withTimeoutOrNull(20_000L) {
                            com.netvio.core.network.httpRequestRaw(
                                "GET", url,
                                // Stream lists are dynamic: never let a
                                // CDN/intermediary serve a stale empty
                                // response on reopen or refresh.
                                mapOf("Cache-Control" to "no-cache"),
                                "", followRedirects = true
                            )
                        }
                        val streamItems = if (response != null && response.status in 200..299 && response.body.isNotBlank()) {
                            StreamParser.parse(
                                payload = response.body,
                                addonName = addon.displayTitle,
                                addonId = addonId,
                                addonLogo = addon.manifest?.logoUrl,
                                originalLanguage = effectiveOriginalLanguage
                            ).filter { item ->
                                !item.directPlaybackUrl.isNullOrBlank() || item.isTorrentStream
                            }
                        } else emptyList()

                        // Only live/custom catalogs bypass match scoring.
                        // TMDB-id queries used to bypass too, letting
                        // wrong-title/episode links through unchecked;
                        // generic server labels still pass the scorer.
                        val shouldBypassMatchScorer = isLiveTv ||
                            isCustomId ||
                            streamItems.any { it.isLive }

                        val verifiedStreams = if (shouldBypassMatchScorer) {
                            streamItems.map { item ->
                                if (item.matchScore <= 0.0) {
                                    item.copy(matchScore = 1.0, isLive = item.isLive || isLiveTv)
                                } else {
                                    item.copy(isLive = item.isLive || isLiveTv)
                                }
                            }
                        } else {
                            com.netvio.core.matcher.MatchScorer.filterAndRankStreams(streamHints, streamItems)
                        }.filter { item ->
                            com.netvio.core.p2p.P2pStreamPolicy.shouldIncludeStream(
                                isTorrentStream = item.isTorrentStream,
                                p2pEnabled = p2pEnabled,
                                hasActiveDebrid = hasActiveDebrid
                            )
                        }
                        val realStreams = StreamLinkValidator.dedupe(
                            StreamLinkValidator.filterRealLinks(
                                verifiedStreams,
                                streamHints.titles
                            )
                        )

                        completions.trySend(
                            StreamLoadCompletion.Group(
                                addonId = addonId,
                                addonName = addon.displayTitle,
                                streams = realStreams,
                                error = null
                            )
                        )
                    } catch (t: Throwable) {
                        if (t is kotlinx.coroutines.CancellationException) throw t
                        completions.trySend(
                            StreamLoadCompletion.Group(
                                addonId = addonId,
                                addonName = addon.displayTitle,
                                streams = emptyList(),
                                error = t.localizedMessage ?: "Failed to resolve addon streams"
                            )
                        )
                    }
                }
            }

            repeat(totalTasks) {
                val completion = completions.receive()
                if (completion is StreamLoadCompletion.Group) {
                    onCompletion(completion)
                }
            }
        }
    }

    /**
     * Resolves the loadLinks payload for one CS3 provider: the episode
     * payload for a CS3 episode, the loaded detail's episode/movie data
     * for a CS3 item, or a title cross-search match for anything else.
     */
    private suspend fun resolveCs3ProviderData(
        provider: Cs3ProviderRef,
        origin: Cs3MediaRef?,
        episodeRef: Cs3EpisodeRef?,
        season: Int?,
        episode: Int?,
        title: String?,
        year: Int?
    ): String? {
        if (episodeRef != null &&
            episodeRef.pluginId == provider.pluginId &&
            episodeRef.providerName.equals(provider.providerName, ignoreCase = true)
        ) {
            return episodeRef.data
        }
        if (origin != null &&
            origin.pluginId == provider.pluginId &&
            origin.providerName.equals(provider.providerName, ignoreCase = true)
        ) {
            val detail = Cs3Manager.load(origin.pluginId, origin.providerName, origin.url)
                ?: return origin.url
            return cs3DetailData(detail, season, episode) ?: origin.url
        }
        if (title.isNullOrBlank()) return null
        val results = Cs3Manager.search(provider.pluginId, provider.providerName, title, 1)
        if (results.isEmpty()) return null
        val normalizedTitle = normalizeCs3Title(title)
        // Exact title only (year must not contradict). The old
        // contains-either-way fallback matched sequels/remakes and
        // same-prefix wrong titles.
        val match = results.firstOrNull {
            normalizeCs3Title(it.name) == normalizedTitle &&
                (year == null || it.year == null || it.year == year)
        } ?: return null
        val detail = Cs3Manager.load(match.pluginId, match.providerName, match.url) ?: return null
        return cs3DetailData(detail, season, episode)
    }

    private fun cs3DetailData(detail: Cs3Detail, season: Int?, episode: Int?): String? {
        if (season == null || episode == null) {
            return detail.dataUrl ?: detail.episodes.firstOrNull()?.data
        }
        if (detail.episodes.isEmpty()) return detail.dataUrl
        // Exact season+episode only. Falling back to another season's
        // same-numbered episode (or the show page) served wrong links.
        return detail.episodes.firstOrNull {
            (it.season ?: 1) == season && it.episode == episode
        }?.data
    }

    private fun normalizeCs3Title(title: String): String = title
        .lowercase(java.util.Locale.US)
        .replace(Regex("""[:'\u2019\-.,!?/()\[\]]+"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()

    private suspend fun resolveCs3ProviderLinks(
        provider: Cs3ProviderRef,
        origin: Cs3MediaRef?,
        episodeRef: Cs3EpisodeRef?,
        season: Int?,
        episode: Int?,
        title: String?,
        year: Int?
    ): List<Cs3Link> {
        val data = resolveCs3ProviderData(provider, origin, episodeRef, season, episode, title, year)
            ?: return emptyList()
        return Cs3Manager.loadLinks(provider.pluginId, provider.providerName, data) { }
    }

    /**
     * Direct CS3 link resolution for a `cs3:` media id or `cs3ep:` episode
     * payload. Returns null when [episodeData] is not CS3-carried, so
     * callers can fall back to the unified stream pipeline.
     */
    suspend fun resolveCs3Links(episodeData: String): List<Cs3Link>? {
        parseCs3EpisodeData(episodeData)?.let { ref ->
            return try {
                withTimeoutOrNull(90_000L) {
                    Cs3Manager.loadLinks(ref.pluginId, ref.providerName, ref.data) { }
                } ?: emptyList()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                emptyList()
            }
        }
        parseCs3MediaId(episodeData)?.let { ref ->
            return try {
                withTimeoutOrNull(90_000L) {
                    val detail = Cs3Manager.load(ref.pluginId, ref.providerName, ref.url)
                    val data = detail?.let { cs3DetailData(it, null, null) } ?: ref.url
                    Cs3Manager.loadLinks(ref.pluginId, ref.providerName, data) { }
                } ?: emptyList()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                emptyList()
            }
        }
        return null
    }

    fun reload(
        type: String,
        videoId: String,
        season: Int? = null,
        episode: Int? = null,
        title: String? = null,
        year: Int? = null,
        imdbId: String? = null
    ) {
        load(type, videoId, season, episode, title, year, forceRefresh = true, imdbId = imdbId)
    }

    fun clear() {
        activeJob?.cancel()
        activeJob = null
        activeRequestKey = null
        // Without this, reopening the same title hit the cache-hit
        // early return against the cleared (empty) state and stayed
        // empty forever.
        lastLoadedKey = null
        lastLoadedHadImdb = false
        lastLoadedHadTitle = false
        _uiState.value = StreamsUiState()
    }
}
