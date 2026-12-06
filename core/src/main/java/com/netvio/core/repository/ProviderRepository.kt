package com.netvio.core.repository

import com.netvio.core.addons.*
import com.netvio.core.matcher.MatchScorer
import com.netvio.core.model.*
import com.netvio.core.network.DohDns
import com.netvio.core.registry.PluginRegistry
import com.netvio.core.util.TmdbBridge
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private const val GLOBAL_TMDB_SEARCH_TIMEOUT_MS = 6_000L
private const val GLOBAL_PLUGIN_SEARCH_TIMEOUT_MS = 3_500L
private const val GLOBAL_SECONDARY_SEARCH_CAP_MS = 4_500L
private val NORMALIZE_TITLE_PUNCT_REGEX = Regex("""[:'\u2019\-.,!?/]+""")
private val MULTI_SPACE_REGEX = Regex("""\s+""")

data class GlobalSearchSnapshot(
    val items: List<MediaItem>,
    val isRefining: Boolean
)

internal fun normalizeSearchTitle(title: String): String = title
    .lowercase(java.util.Locale.US)
    .replace(NORMALIZE_TITLE_PUNCT_REGEX, " ")
    .replace(MULTI_SPACE_REGEX, " ")
    .trim()

internal fun deduplicateSearchResults(items: List<MediaItem>): List<MediaItem> {
    val seenIds = HashSet<String>(items.size * 2)
    val seenTitleYears = HashSet<String>(items.size * 2)
    return items.filter { item ->
        val normalizedId = item.id
            .lowercase(java.util.Locale.US)
            .trim()
            .removePrefix("tmdb:")
            .removePrefix("tmdb/")
        if (!seenIds.add("${item.type.name}|$normalizedId")) return@filter false

        val year = item.year
        val normTitle = normalizeSearchTitle(item.title)
        if (year != null && year > 1900 && normTitle.isNotEmpty()) {
            if (!seenTitleYears.add("${item.type.name}|$normTitle|$year")) return@filter false
        }
        true
    }
}

/**
 * High-level unified data broker connecting ViewModels and UI layers to active or global streaming providers.
 */
open class ProviderRepository(
    val registry: PluginRegistry = PluginRegistry.Default
) {
    private val searchGate = Semaphore(permits = 6)
    val activePlugin: StateFlow<UniversalPlugin> get() = registry.activePlugin
    val plugins: StateFlow<List<UniversalPlugin>> get() = registry.plugins

    /**
     * Saved catalog preferences supplied by the app module (see
     * [CatalogPreferenceProvider]). Null means no preferences were saved yet,
     * in which case every catalog defaults to on Home.
     */
    var catalogPreferenceProvider: CatalogPreferenceProvider? = null

    private suspend fun readCatalogPreferences(): Map<String, CatalogPreference> {
        val provider = catalogPreferenceProvider ?: return emptyMap()
        return try {
            provider.snapshot()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    /**
     * Fetches dedicated Anime catalog rows from TMDB Discover plus any enabled Stremio anime catalogs.
     */
    open suspend fun getAnimeCatalog(): List<CatalogRow> = withContext(Dispatchers.IO) {
        coroutineScope {
            val tmdbDeferred = async {
                try {
                    TmdbBridge.fetchAnimeCatalog(DohDns.metadataClient)
                } catch (_: Exception) {
                    emptyList<CatalogRow>()
                }
            }
            val stremioAnimeDeferred = async {
                withTimeoutOrNull(5_000L) {
                    val addonRepo = com.netvio.core.addons.AddonRepository.getInstanceOrNull()
                        ?: return@withTimeoutOrNull emptyList()
                    val readyAddons = addonRepo.uiState.value.addons.filter { it.enabled && it.manifest != null }
                    if (readyAddons.isEmpty()) return@withTimeoutOrNull emptyList()
                    val animeDefs = com.netvio.core.addons.buildHomeCatalogDefinitions(readyAddons)
                        .filter { def ->
                            def.type.equals("anime", ignoreCase = true) ||
                                def.defaultTitle.contains("anime", ignoreCase = true) ||
                                def.catalogName.contains("anime", ignoreCase = true)
                        }
                        .take(4)
                    animeDefs.map { def ->
                        async(Dispatchers.IO) {
                            try {
                                withTimeoutOrNull(4_500L) {
                                    val resp = com.netvio.core.js.network.httpRequestRaw(
                                        "GET", def.buildCatalogUrl(), emptyMap(), "", followRedirects = true
                                    )
                                    if (resp.status in 200..299 && resp.body.isNotBlank()) {
                                        val parsed = com.netvio.core.addons.HomeCatalogParser.parseCatalog(
                                            payload = resp.body, addonName = def.addonName, maxItems = 20
                                        )
                                        if (parsed.isNotEmpty()) {
                                            CatalogRow(
                                                title = def.defaultTitle,
                                                items = parsed,
                                                subtitle = def.addonName,
                                                eyebrow = "ANIME"
                                            )
                                        } else null
                                    } else null
                                }
                            } catch (_: Exception) { null }
                        }
                    }.awaitAll().filterNotNull()
                } ?: emptyList()
            }
            val tmdbRows = tmdbDeferred.await()
            val stremioRows = stremioAnimeDeferred.await()
            (tmdbRows + stremioRows).distinctBy { it.title.trim().lowercase() }
        }
    }

    /**
     * Returns every catalog definition of the currently enabled Stremio
     * addons, in manifest order. Used by the Catalog Manager; unlike the home
     * rails this is not filtered by saved visibility.
     */
    suspend fun getCatalogDefinitions(): List<HomeCatalogDefinition> = withContext(Dispatchers.IO) {
        buildHomeCatalogDefinitions(readyEnabledAddons())
    }

    /**
     * Returns one definition per built-in TMDB home row (the 17 Pan-India
     * core feeds). Used by the Catalog Manager alongside
     * [getCatalogDefinitions]; unlike the home rails this is not filtered by
     * saved visibility. TMDB definitions are never used to fetch anything —
     * TMDB rows come from [TmdbBridge].
     */
    suspend fun getTmdbCatalogDefinitions(): List<HomeCatalogDefinition> = withContext(Dispatchers.IO) {
        buildTmdbCatalogDefinitions()
    }

    /**
     * Applies the saved Catalog Manager preferences to home rows: drops rows
     * the user hid from Home, renames rows the user renamed, and stable-sorts
     * keyed rows by their saved order. Rows without a saved order keep their
     * fetch order (Int.MAX_VALUE default), and rows without a key are never
     * reordered. Rows with no saved preference default to on Home. The sort
     * is stable, so equal order values never shuffle the fetch order.
     * Shared by [getHomeCatalog] and [getProgressiveHomeRails] so TMDB and
     * Stremio rows follow exactly the same rules.
     */
    private fun applyCatalogPreferences(
        rows: List<CatalogRow>,
        preferences: Map<String, CatalogPreference>
    ): List<CatalogRow> {
        val visible = rows.filter { row ->
            val key = row.catalogKey ?: return@filter true
            preferences[key]?.onHome ?: true
        }
        val renamed = visible.map { row ->
            val key = row.catalogKey
            val customTitle = key?.let { preferences[it]?.customTitle?.takeIf { title -> title.isNotBlank() } }
            if (customTitle != null) row.copy(title = customTitle) else row
        }
        return renamed.sortedWith(
            compareBy { row -> row.catalogKey?.let { preferences[it]?.orderIndex } ?: Int.MAX_VALUE }
        )
    }

    /** Enabled addons with a loaded manifest, refreshing stale manifests first. */
    private suspend fun readyEnabledAddons(): List<ManagedAddon> {
        val addonRepo = com.netvio.core.addons.AddonRepository.getInstanceOrNull() ?: return emptyList()
        val enabledAddons = addonRepo.uiState.value.addons.filter { it.enabled }
        if (enabledAddons.isEmpty()) return emptyList()

        return enabledAddons.map { addon ->
            if (addon.manifest == null) {
                try {
                    addonRepo.refreshAddon(addon.manifestUrl)
                    addonRepo.uiState.value.addons.firstOrNull { it.manifestUrl == addon.manifestUrl } ?: addon
                } catch (_: Exception) {
                    addon
                }
            } else {
                addon
            }
        }.filter { it.manifest != null }
    }

    /**
     * Fetches the home catalog rows. Fetches canonical TMDB core rows first
     * (Pan-India feeds), then dynamically fetches and appends enabled Stremio
     * addon catalog rails. Saved Catalog Manager preferences (visibility,
     * order, custom titles) are applied to the combined list, so hidden rows
     * never reach Home and reordered rows arrive in the user's saved order.
     */
    suspend fun getHomeCatalog(): List<CatalogRow> = withContext(Dispatchers.IO) {
        // TMDB feeds and Stremio rails are independent — fetch them in
        // parallel instead of one after the other, so first paint waits for
        // the slower of the two, not the sum. Order is preserved (TMDB rows
        // first, then Stremio rails).
        val tmdbDeferred = async {
            try {
                TmdbBridge.fetchHomeCatalog(DohDns.metadataClient)
            } catch (_: Exception) {
                emptyList<CatalogRow>()
            }
        }
        val stremioDeferred = async {
            // 5s startup ceiling: a slow addon must never hold first paint
            // hostage. Per-catalog fetches already cap at 4.5s each.
            withTimeoutOrNull(5_000L) {
                fetchStremioCatalogRails(offset = 0, limit = 6, perCatalogTimeoutMs = 4_500L)
            } ?: emptyList()
        }
        val tmdbRows = tmdbDeferred.await()
        val stremioRows = stremioDeferred.await()
        val preferences = readCatalogPreferences()
        // No fallback to the unfiltered rows: if the user hid every row the
        // Home is empty (falling back here used to silently un-hide them).
        applyCatalogPreferences(tmdbRows + stremioRows, preferences)
    }

    /**
     * Progressively loads batches of extra Stremio catalog rails for smooth
     * infinite-scrolling. All TMDB rows already load with the initial home
     * catalog, so only Stremio catalogs paginate here. The offset contract:
     * [getHomeCatalog] loads the first 6 Stremio rails, so a progressive
     * offset of 0 continues at Stremio rail 6 ([6 + offset]). An empty
     * batch means no more rails remain.
     */
    suspend fun getProgressiveHomeRails(offset: Int, limit: Int = 4): List<CatalogRow> = withContext(Dispatchers.IO) {
        val preferences = readCatalogPreferences()
        // Initial Home took Stremio rails 0..5, so progressive loading
        // continues at 6 + offset over the user-ordered visible catalogs.
        val stremioOffset = 6 + offset
        val stremioRails = fetchStremioCatalogRails(offset = stremioOffset, limit = limit)
        if (stremioRails.isEmpty()) return@withContext emptyList()
        applyCatalogPreferences(stremioRails, preferences)
    }

    /**
     * One page of a full catalog, for the Catalog (View all) screen — the
     * Nuvio-style expanded catalog. A TMDB key ("tmdb:<slug>") pages one
     * TMDB feed; any other key is a Stremio addon catalog
     * ("<manifestId>:<type>:<catalogId>") paged with skip when the addon
     * declares it. Page numbers start at 1. [CatalogPage.hasMore] is a
     * best-effort signal: a full page means there is likely another one,
     * and an empty page always ends pagination.
     */
    data class CatalogPage(
        val items: List<MediaItem>,
        val hasMore: Boolean
    )

    suspend fun getCatalogPage(catalogKey: String, page: Int): CatalogPage = withContext(Dispatchers.IO) {
        val safePage = page.coerceAtLeast(1)
        if (catalogKey.startsWith("tmdb:")) {
            getTmdbCatalogPage(catalogKey, safePage)
        } else {
            getStremioCatalogPage(catalogKey, safePage)
        }
    }

    private suspend fun getTmdbCatalogPage(catalogKey: String, page: Int): CatalogPage {
        val feed = TmdbBridge.buildIndianCoreFeeds(TmdbBridge.DEFAULT_API_KEY)
            .firstOrNull { TmdbBridge.tmdbCatalogKey(it.title) == catalogKey }
            ?: return CatalogPage(emptyList(), false)
        val pagedUrl = feed.url + "&page=$page"
        val row = try {
            TmdbBridge.fetchCatalogRow(
                client = DohDns.metadataClient,
                title = feed.title,
                url = pagedUrl,
                providerName = "tmdb",
                resolveLogos = false,
                eyebrow = feed.eyebrow,
                subtitle = feed.subtitle,
                catalogKey = catalogKey
            )
        } catch (_: Exception) {
            null
        }
        val items = row?.items ?: emptyList()
        // TMDB pages hold 20 items; a full page means there is likely another.
        return CatalogPage(items, items.size >= 20)
    }

    private suspend fun getStremioCatalogPage(catalogKey: String, page: Int): CatalogPage {
        val def = try {
            getCatalogDefinitions().firstOrNull { it.key == catalogKey }
        } catch (_: Exception) {
            null
        } ?: return CatalogPage(emptyList(), false)
        if (page > 1 && !def.supportsPagination) return CatalogPage(emptyList(), false)
        val pageSize = 50
        val skip = if (def.supportsPagination) (page - 1) * pageSize else null
        val items = try {
            withTimeoutOrNull(10_000L) {
                val url = def.buildCatalogUrl(skip = skip)
                val response = com.netvio.core.js.network.httpRequestRaw("GET", url, emptyMap(), "", followRedirects = true)
                if (response.status in 200..299 && response.body.isNotBlank()) {
                    com.netvio.core.addons.HomeCatalogParser.parseCatalog(
                        payload = response.body,
                        addonName = def.addonName,
                        maxItems = pageSize
                    )
                } else emptyList()
            } ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        return CatalogPage(items, def.supportsPagination && items.size >= pageSize)
    }

    private suspend fun fetchStremioCatalogRails(
        offset: Int,
        limit: Int,
        perCatalogTimeoutMs: Long = 10_000L
    ): List<CatalogRow> = withContext(Dispatchers.IO) {
        val readyAddons = readyEnabledAddons()
        if (readyAddons.isEmpty()) return@withContext emptyList()

        val preferences = readCatalogPreferences()
        val orderedDefs = orderCatalogDefinitions(buildHomeCatalogDefinitions(readyAddons), preferences)
        // Hidden catalogs stay out of Home rails (they remain searchable) and
        // the drop/take window follows the user-ordered list, so progressive
        // loading continues exactly where the first batch stopped.
        val targetDefs = orderedDefs
            .filter { preferences[it.key]?.onHome ?: true }
            .drop(offset).take(limit)
        if (targetDefs.isEmpty()) return@withContext emptyList()

        coroutineScope {
            val deferred = targetDefs.map { def ->
                async(Dispatchers.IO) {
                    try {
                        withTimeoutOrNull(perCatalogTimeoutMs) {
                            val url = def.buildCatalogUrl()
                            val response = com.netvio.core.js.network.httpRequestRaw("GET", url, emptyMap(), "", followRedirects = true)
                            if (response.status in 200..299 && response.body.isNotBlank()) {
                                val parsed = com.netvio.core.addons.HomeCatalogParser.parseCatalog(
                                    payload = response.body,
                                    addonName = def.addonName,
                                    maxItems = 20
                                )
                                if (parsed.isNotEmpty()) {
                                    CatalogRow(
                                        title = resolveCatalogTitle(def, preferences),
                                        items = parsed,
                                        subtitle = def.addonName,
                                        eyebrow = def.type.uppercase(),
                                        catalogKey = def.key
                                    )
                                } else null
                            } else null
                        }
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            deferred.awaitAll().filterNotNull()
        }
    }

    /**
     * Executes a search for [query].
     * First queries TMDB multi-search to guarantee rich canonical posters, release years,
     * ratings, and media types. Concurrently queries registered plugins and Stremio addons
     * under bounded timeouts, placing TMDB first and deduplicating matching titles.
     */
    suspend fun search(query: String, isGlobal: Boolean = false): List<MediaItem> = withContext(Dispatchers.IO) {
        if (!isGlobal) {
            val currentPlugin = registry.activePlugin.value
            return@withContext currentPlugin.search(query).map { item ->
                if (item.provider == null) item.copy(provider = currentPlugin.name) else item
            }
        }

        coroutineScope {
            val tmdbDeferred = launchTmdbGlobalSearch(query)
            val secondaryDeferred = launchSecondaryGlobalSearches(query)
            val tmdbItems = tmdbDeferred.await()
            val secondaryItems = withTimeoutOrNull(GLOBAL_SECONDARY_SEARCH_CAP_MS) {
                secondaryDeferred.await()
            } ?: emptyList()
            deduplicateSearchResults(tmdbItems + secondaryItems)
        }
    }

    /**
     * Progressive global search flow: emits canonical TMDB results immediately as soon as
     * TMDB responds while plugins and Stremio addons finish in parallel under a bounded cap.
     */
    open fun searchGlobalProgressive(query: String): Flow<GlobalSearchSnapshot> = channelFlow {
        val tmdbDeferred = launchTmdbGlobalSearch(query)
        val secondaryDeferred = launchSecondaryGlobalSearches(query)

        val tmdbItems = tmdbDeferred.await()
        if (tmdbItems.isNotEmpty() && !secondaryDeferred.isCompleted) {
            send(
                GlobalSearchSnapshot(
                    items = deduplicateSearchResults(tmdbItems),
                    isRefining = true
                )
            )
        }

        val secondaryItems = withTimeoutOrNull(GLOBAL_SECONDARY_SEARCH_CAP_MS) {
            secondaryDeferred.await()
        } ?: emptyList()

        send(
            GlobalSearchSnapshot(
                items = deduplicateSearchResults(tmdbItems + secondaryItems),
                isRefining = false
            )
        )
    }

    private fun CoroutineScope.launchTmdbGlobalSearch(query: String): Deferred<List<MediaItem>> =
        async(Dispatchers.IO) {
            try {
                withTimeoutOrNull(GLOBAL_TMDB_SEARCH_TIMEOUT_MS) {
                    TmdbBridge.searchMulti(DohDns.metadataClient, query)
                } ?: emptyList()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                emptyList()
            }
        }

    private fun CoroutineScope.launchSecondaryGlobalSearches(query: String): Deferred<List<MediaItem>> =
        async(Dispatchers.IO) {
            val registered = registry.plugins.value
            val pluginDeferreds = registered.map { plugin ->
                async(Dispatchers.IO) {
                    searchGate.withPermit {
                        try {
                            withTimeoutOrNull(GLOBAL_PLUGIN_SEARCH_TIMEOUT_MS) {
                                plugin.search(query).map { item ->
                                    if (item.provider == null) item.copy(provider = plugin.name) else item
                                }
                            } ?: emptyList()
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            emptyList()
                        }
                    }
                }
            }

            val searchDefs = com.netvio.core.addons.AddonRepository.getInstanceOrNull()?.let { repo ->
                com.netvio.core.addons.buildSearchCatalogDefinitions(repo.uiState.value.addons)
            } ?: emptyList()

            val stremioDeferreds = searchDefs.map { def ->
                async(Dispatchers.IO) {
                    try {
                        withTimeoutOrNull(15_000L) { // Netvio keep (102b6b0 build fix): search() has no perCatalogTimeoutMs
                            val url = def.buildCatalogUrl(search = query)
                            val response = com.netvio.core.js.network.httpRequestRaw("GET", url, emptyMap(), "", followRedirects = true)
                            if (response.status in 200..299 && response.body.isNotBlank()) {
                                com.netvio.core.addons.HomeCatalogParser.parseCatalog(
                                    payload = response.body,
                                    addonName = def.addonName
                                )
                            } else emptyList()
                        } ?: emptyList()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        emptyList()
                    }
                }
            }

            stremioDeferreds.awaitAll().flatten() + pluginDeferreds.awaitAll().flatten()
        }

    private fun resolveMetaTypeForAddon(manifest: AddonManifest, mediaType: MediaType, rawTypeFromUrl: String?): String? {
        val metaRes = manifest.resources.firstOrNull { it.name.equals("meta", ignoreCase = true) }
        val declaredTypes = (metaRes?.types?.ifEmpty { manifest.types } ?: manifest.types).map { it.lowercase() }

        if (rawTypeFromUrl != null && (declaredTypes.isEmpty() || declaredTypes.contains(rawTypeFromUrl.lowercase()))) {
            return rawTypeFromUrl.lowercase()
        }

        return when (mediaType) {
            MediaType.LIVE_TV -> {
                if (declaredTypes.isEmpty()) "tv"
                else listOf("tv", "channel", "live").firstOrNull { it in declaredTypes } ?: "tv"
            }
            MediaType.TV_SERIES -> {
                if (declaredTypes.isEmpty()) "series"
                else listOf("series", "tv", "other").firstOrNull { it in declaredTypes } ?: "series"
            }
            MediaType.MOVIE -> {
                if (declaredTypes.isEmpty()) "movie"
                else listOf("movie", "movies", "other").firstOrNull { it in declaredTypes } ?: "movie"
            }
            MediaType.ANIME -> {
                if (declaredTypes.isEmpty()) "anime"
                else listOf("anime", "series", "tv", "movie", "other").firstOrNull { it in declaredTypes } ?: "anime"
            }
        }
    }

    private fun isCustomStremioAddonId(id: String): Boolean {
        val clean = id.trim()
        if (clean.isBlank()) return false
        if (clean.all { it.isDigit() }) return false
        if (clean.startsWith("tt", ignoreCase = true)) return false
        val knownPrefixes = listOf("tmdb:", "imdb:", "mal:", "jikan:", "kitsu:", "anilist:", "tmdb/")
        if (knownPrefixes.any { clean.startsWith(it, ignoreCase = true) }) return false
        return true
    }

    /**
     * Loads media details for [mediaItem].
     *
     * @param mediaItem The media item to inspect.
     * @param providerName Optional provider name override; falls back to [MediaItem.provider], then active provider.
     */
    suspend fun getDetails(
        mediaItem: MediaItem,
        providerName: String? = null,
        fallbackTitle: String? = null,
        fallbackPosterUrl: String? = null
    ): MediaDetail = withContext(Dispatchers.IO) {
        val targetName = providerName ?: mediaItem.provider
        val cleanId = mediaItem.id.removePrefix("tmdb:").removePrefix("tmdb/").trim()
        val baseId = cleanId.substringBefore(':').trim()

        val rawTypeFromUrl = if (mediaItem.url.startsWith("stremio_type:")) {
            mediaItem.url.removePrefix("stremio_type:").trim()
        } else null

        val addonRepo = com.netvio.core.addons.AddonRepository.getInstanceOrNull()
        val allAddons = addonRepo?.uiState?.value?.addons.orEmpty()
        val enabledAddons = allAddons.filter { it.enabled && it.manifest != null }

        val matchesInstalledAddon = targetName != null && allAddons.any {
            it.displayTitle.equals(targetName, ignoreCase = true) ||
            it.manifest?.name.equals(targetName, ignoreCase = true) ||
            it.manifest?.id.equals(targetName, ignoreCase = true)
        }

        val metaSupportingAddons = enabledAddons.mapNotNull { addon ->
            val manifest = addon.manifest ?: return@mapNotNull null
            val resolvedType = resolveMetaTypeForAddon(manifest, mediaItem.type, rawTypeFromUrl) ?: return@mapNotNull null
            if (manifest.supportsResource("meta", resolvedType, mediaItem.id)) {
                addon to resolvedType
            } else null
        }.sortedByDescending { (addon, _) ->
            if (targetName != null && (
                addon.displayTitle.equals(targetName, ignoreCase = true) ||
                addon.manifest?.name.equals(targetName, ignoreCase = true) ||
                addon.manifest?.id.equals(targetName, ignoreCase = true)
            )) 1 else 0
        }

        val isStremioAddon = matchesInstalledAddon || metaSupportingAddons.isNotEmpty() ||
            targetName?.contains("catalog", ignoreCase = true) == true ||
            targetName?.contains("stremio", ignoreCase = true) == true ||
            targetName?.contains("nuvio", ignoreCase = true) == true ||
            mediaItem.provider?.contains("catalog", ignoreCase = true) == true ||
            mediaItem.provider?.contains("stremio", ignoreCase = true) == true ||
            mediaItem.provider?.contains("nuvio", ignoreCase = true) == true

        // Step 1: Direct Addon meta First — skipped for pure TMDB items. A
        // numeric TMDB id is not a Stremio id, so every addon probed with it
        // just fails (404, or up to its 10s timeout if the addon is slow)
        // before the TMDB fetch that actually resolves it even starts — that
        // sequential probing was the dead time on every poster tap. The TMDB
        // path below handles numeric ids directly, and the plugin fallback
        // still runs if it fails.
        val isPureTmdbId = baseId.isNotEmpty() && baseId.all { it.isDigit() } &&
            targetName.equals("tmdb", ignoreCase = true)
        if (!isPureTmdbId && metaSupportingAddons.isNotEmpty()) {
            for ((addon, metaType) in metaSupportingAddons) {
                val metaUrl = com.netvio.core.addons.buildAddonResourceUrl(
                    manifestUrl = addon.manifestUrl,
                    resource = "meta",
                    type = metaType,
                    id = mediaItem.id
                )
                val response = runCatching {
                    com.netvio.core.js.network.httpRequestRaw("GET", metaUrl, emptyMap(), "", followRedirects = true)
                }.getOrNull()

                if (response != null && response.status in 200..299 && response.body.isNotBlank()) {
                    val parsed = runCatching {
                        com.netvio.core.addons.AddonMetaParser.parseMeta(
                            payload = response.body,
                            addonName = addon.displayTitle
                        )
                    }.getOrNull()
                    if (parsed != null) {
                        val effectiveImdb = parsed.imdbId?.takeIf { it.startsWith("tt") }
                            ?: baseId.takeIf { it.startsWith("tt") }

                        if (!effectiveImdb.isNullOrBlank() && mediaItem.type != MediaType.LIVE_TV) {
                            val isTv = parsed.type == MediaType.TV_SERIES || parsed.type == MediaType.ANIME
                            runCatching {
                                val tmdbId = TmdbBridge.findTmdbIdByImdb(DohDns.metadataClient, effectiveImdb, isTv) ?: effectiveImdb
                                val enriched = TmdbBridge.fetchEnrichedDetails(DohDns.metadataClient, tmdbId, isTv, "tmdb")
                                if (enriched != null) {
                                    return@withContext parsed.copy(
                                        cast = if (parsed.cast.isNotEmpty()) parsed.cast else enriched.cast,
                                        recommendations = if (parsed.recommendations.isNotEmpty()) parsed.recommendations else enriched.recommendations,
                                        trailerUrl = parsed.trailerUrl ?: enriched.trailerUrl,
                                        logoUrl = parsed.logoUrl ?: enriched.logoUrl,
                                        genres = if (parsed.genres.isNotEmpty()) parsed.genres else enriched.genres,
                                        directors = if (parsed.directors.isNotEmpty()) parsed.directors else enriched.directors
                                    )
                                }
                            }
                        }
                        return@withContext parsed
                    }
                }
            }
        }

        val isCustomId = isCustomStremioAddonId(mediaItem.id)
        val isLiveOrCustom = mediaItem.type == MediaType.LIVE_TV || isCustomId

        if (isLiveOrCustom) {
            val effTitle = mediaItem.title.takeIf { it.isNotBlank() && !it.equals("Media Details", ignoreCase = true) }
                ?: fallbackTitle?.takeIf { it.isNotBlank() && !it.equals("Media Details", ignoreCase = true) }
                ?: mediaItem.id
            val effPoster = mediaItem.posterUrl ?: fallbackPosterUrl
            val nonTmdbTarget = targetName?.takeUnless { it.equals("tmdb", ignoreCase = true) }
            val nonTmdbItemProvider = mediaItem.provider?.takeUnless { it.equals("tmdb", ignoreCase = true) }
            val matchedAddon = allAddons.firstOrNull { addon ->
                addon.manifest?.supportsResource("stream", if (mediaItem.type == MediaType.LIVE_TV) "tv" else "movie", mediaItem.id) == true ||
                addon.manifest?.supportsResource("meta", if (mediaItem.type == MediaType.LIVE_TV) "tv" else "movie", mediaItem.id) == true
            }
            val effProvider = nonTmdbTarget ?: nonTmdbItemProvider ?: matchedAddon?.displayTitle ?: "Stremio"
            return@withContext MediaDetail(
                id = mediaItem.id,
                title = effTitle,
                url = mediaItem.url.ifBlank { "stremio_type:${if (mediaItem.type == MediaType.LIVE_TV) "tv" else "movie"}" },
                posterUrl = effPoster,
                backdropUrl = effPoster,
                type = mediaItem.type,
                year = mediaItem.year,
                synopsis = "Live channel / custom stream details.",
                provider = effProvider,
                episodes = listOf(
                    EpisodeItem(
                        id = mediaItem.id,
                        title = effTitle,
                        seasonNumber = 0,
                        episodeNumber = 1,
                        data = mediaItem.id,
                        thumbnail = effPoster
                    )
                )
            )
        }

        // Step 2: Fallback for Catalog-Only Addons (like CyberFlix) & TMDB Targets
        val isTmdbTarget = targetName.equals("tmdb", ignoreCase = true) ||
            mediaItem.provider.equals("tmdb", ignoreCase = true) ||
            baseId.startsWith("tt") ||
            isStremioAddon ||
            (baseId.all { it.isDigit() } && baseId.isNotEmpty() && (targetName.isNullOrBlank() || targetName.equals("No Provider", ignoreCase = true)))

        if (isTmdbTarget) {
            val isTv = mediaItem.type == MediaType.TV_SERIES || mediaItem.type == MediaType.ANIME
            val resolvedTmdbId = if (baseId.startsWith("tt")) {
                TmdbBridge.findTmdbIdByImdb(
                    client = DohDns.metadataClient,
                    imdbId = baseId,
                    isTv = isTv
                ) ?: baseId
            } else {
                baseId
            }

            var enriched = TmdbBridge.fetchEnrichedDetails(
                client = DohDns.metadataClient,
                tmdbId = resolvedTmdbId,
                isTv = isTv,
                providerName = "tmdb"
            )

            // Cinemeta fallback if TMDB returns null and ID is tt...
            if (enriched == null && baseId.startsWith("tt")) {
                val cinemetaType = if (isTv) "series" else "movie"
                val cinemetaUrl = "https://v3-cinemeta.strem.io/meta/$cinemetaType/$baseId.json"
                val cinemetaResp = runCatching {
                    com.netvio.core.js.network.httpRequestRaw("GET", cinemetaUrl, emptyMap(), "", followRedirects = true)
                }.getOrNull()
                if (cinemetaResp != null && cinemetaResp.status in 200..299 && cinemetaResp.body.isNotBlank()) {
                    val cinemetaDetail = runCatching {
                        com.netvio.core.addons.AddonMetaParser.parseMeta(
                            payload = cinemetaResp.body,
                            addonName = "Cinemeta"
                        )
                    }.getOrNull()
                    if (cinemetaDetail != null) {
                        return@withContext cinemetaDetail
                    }
                }
            }

            if (enriched != null) {
                val safeTmdbId = enriched.tmdbId.ifBlank { resolvedTmdbId }
                val episodes: List<EpisodeItem> = if (isTv) {
                    val seasonsMap = TmdbBridge.fetchTmdbSeasons(
                        client = DohDns.metadataClient,
                        tmdbId = safeTmdbId,
                        seasons = enriched.seasonNumbers
                    )
                    val epList = mutableListOf<EpisodeItem>()
                    for ((sNum, eps) in seasonsMap) {
                        for ((eNum, epDetail) in eps) {
                            epList.add(
                                EpisodeItem(
                                    id = "$safeTmdbId:$sNum:$eNum",
                                    title = epDetail.name.ifBlank { "Episode $eNum" },
                                    seasonNumber = sNum,
                                    episodeNumber = eNum,
                                    data = "$safeTmdbId:$sNum:$eNum",
                                    thumbnail = epDetail.stillUrl,
                                    description = epDetail.overview
                                )
                            )
                        }
                    }
                    epList
                } else emptyList()

                return@withContext MediaDetail(
                    id = safeTmdbId,
                    title = enriched.title,
                    url = mediaItem.url,
                    posterUrl = enriched.posterUrl,
                    backdropUrl = enriched.backdropUrl,
                    type = mediaItem.type,
                    year = enriched.year,
                    synopsis = enriched.synopsis,
                    genres = enriched.genres,
                    duration = enriched.duration,
                    episodes = episodes,
                    rating = enriched.rating,
                    contentRating = enriched.contentRating,
                    provider = "tmdb",
                    cast = enriched.cast,
                    logoUrl = enriched.logoUrl,
                    imdbId = enriched.imdbId,
                    rottenTomatoesRating = enriched.rottenTomatoesRating,
                    recommendations = enriched.recommendations,
                    trailerUrl = enriched.trailerUrl,
                    directors = enriched.directors
                )
            } else {
                return@withContext MediaDetail(
                    id = cleanId.ifBlank { mediaItem.id },
                    title = mediaItem.title.ifBlank { "Media Details" },
                    url = mediaItem.url,
                    posterUrl = mediaItem.posterUrl,
                    backdropUrl = mediaItem.backdropUrl,
                    type = mediaItem.type,
                    year = mediaItem.year,
                    synopsis = "No synopsis available.",
                    provider = "tmdb"
                )
            }
        }
        val targetPlugin = targetName?.let { registry.getPlugin(it) } ?: registry.activePlugin.value
        val rawDetail = targetPlugin.getDetails(mediaItem)

        // Enrich details with trailer, logo, cast, genres, and TMDB bridge metadata if needed
        val needsEnrichment = (
            rawDetail.trailerUrl.isNullOrBlank() ||
            rawDetail.logoUrl.isNullOrBlank() ||
            rawDetail.cast.isEmpty() ||
            rawDetail.genres.isEmpty() ||
            rawDetail.imdbId.isNullOrBlank() ||
            rawDetail.rottenTomatoesRating.isNullOrBlank() ||
            rawDetail.rating.isNullOrBlank() ||
            ((rawDetail.type == MediaType.TV_SERIES || rawDetail.type == MediaType.ANIME) && (rawDetail.episodes.isEmpty() || rawDetail.episodes.all { it.thumbnail.isNullOrBlank() }))
        )

        if (needsEnrichment) {
            try {
                val isTv = rawDetail.type == MediaType.TV_SERIES ||
                           rawDetail.type == MediaType.ANIME ||
                           rawDetail.title.contains("Season", ignoreCase = true) ||
                           rawDetail.title.contains("Series", ignoreCase = true)
                val cleanTitle = cleanReleaseTitle(rawDetail.title.ifBlank { mediaItem.title })
                val year = rawDetail.year ?: Regex("""(19|20)\d{2}""").find(rawDetail.title)?.value?.toIntOrNull()

                val cleanRawId = rawDetail.id.removePrefix("tmdb:").removePrefix("tmdb/").trim()
                val cleanMediaId = mediaItem.id.removePrefix("tmdb:").removePrefix("tmdb/").trim()
                val rawBaseId = cleanRawId.substringBefore(':').trim()
                val mediaBaseId = cleanMediaId.substringBefore(':').trim()

                var tmdbId = if (rawBaseId.all { it.isDigit() } && rawBaseId.isNotEmpty()) {
                    rawBaseId
                } else if (mediaBaseId.all { it.isDigit() } && mediaBaseId.isNotEmpty()) {
                    mediaBaseId
                } else if (rawBaseId.startsWith("tt")) {
                    TmdbBridge.findTmdbIdByImdb(DohDns.metadataClient, rawBaseId, isTv)
                } else if (mediaBaseId.startsWith("tt")) {
                    TmdbBridge.findTmdbIdByImdb(DohDns.metadataClient, mediaBaseId, isTv)
                } else {
                    TmdbBridge.searchTmdbId(
                        client = DohDns.metadataClient,
                        title = cleanTitle,
                        year = year,
                        isTv = isTv
                    )
                }

                var enriched = if (!tmdbId.isNullOrBlank()) {
                    TmdbBridge.fetchEnrichedDetails(
                        client = DohDns.metadataClient,
                        tmdbId = tmdbId,
                        isTv = isTv,
                        providerName = targetName ?: "unknown"
                    )
                } else null

                // If numeric ID lookup failed to enrich (e.g. provider ID was internal digits, not a valid TMDB ID),
                // fall back to searchTmdbId by title and year!
                if (enriched == null) {
                    val searchedId = TmdbBridge.searchTmdbId(
                        client = DohDns.metadataClient,
                        title = cleanTitle,
                        year = year,
                        isTv = isTv
                    )
                    if (!searchedId.isNullOrBlank() && searchedId != tmdbId) {
                        tmdbId = searchedId
                        enriched = TmdbBridge.fetchEnrichedDetails(
                            client = DohDns.metadataClient,
                            tmdbId = searchedId,
                            isTv = isTv,
                            providerName = targetName ?: "unknown"
                        )
                    }
                }

                if (enriched != null) {
                    val safeTmdbId = enriched.tmdbId.ifBlank { tmdbId ?: rawDetail.id }
                    // Bridge episodes with TMDB metadata & thumbnails
                    val episodes: List<EpisodeItem> = if (isTv && enriched.seasonNumbers.isNotEmpty()) {
                        try {
                            val seasonsMap = TmdbBridge.fetchTmdbSeasons(
                                client = DohDns.metadataClient,
                                tmdbId = safeTmdbId,
                                seasons = enriched.seasonNumbers
                            )
                            if (rawDetail.episodes.size > 1 && rawDetail.episodes.any { it.episodeNumber > 1 }) {
                                // Enrich existing scraped episodes with canonical TMDB stills, titles, and overviews
                                rawDetail.episodes.map { ep ->
                                    val epDetail = seasonsMap[ep.seasonNumber]?.get(ep.episodeNumber)
                                    ep.copy(
                                        title = epDetail?.name?.ifBlank { ep.title } ?: ep.title,
                                        thumbnail = epDetail?.stillUrl ?: ep.thumbnail ?: enriched.backdropUrl,
                                        description = epDetail?.overview ?: ep.description ?: enriched.synopsis,
                                        duration = epDetail?.duration ?: ep.duration
                                    )
                                }
                            } else {
                                // Scraped page had only batch pack or single dummy ep; populate full episodic list from TMDB
                                val baseData = rawDetail.episodes.firstOrNull()?.data ?: rawDetail.url.ifBlank { rawDetail.id }
                                val generated = mutableListOf<EpisodeItem>()
                                for ((sNum, eps) in seasonsMap) {
                                    for ((eNum, epDetail) in eps) {
                                        generated.add(
                                            EpisodeItem(
                                                id = "${rawDetail.id}_${sNum}_$eNum",
                                                title = epDetail.name.ifBlank { "Episode $eNum" },
                                                seasonNumber = sNum,
                                                episodeNumber = eNum,
                                                data = "$baseData?season=$sNum&episode=$eNum",
                                                thumbnail = epDetail.stillUrl ?: enriched.backdropUrl,
                                                description = epDetail.overview ?: enriched.synopsis,
                                                duration = epDetail.duration
                                            )
                                        )
                                    }
                                }
                                if (generated.isNotEmpty()) generated else rawDetail.episodes
                            }
                        } catch (_: Throwable) {
                            rawDetail.episodes
                        }
                    } else {
                        rawDetail.episodes
                    }

                    // Determine if title should be sanitized to canonical TMDB title
                    val isTitleTorrentJunk = rawDetail.title.contains(Regex("""(?i)\b(2160p|1080p|720p|hevc|remux|bluray|dovi|hdr|ddp|truehd)\b"""))
                    val finalTitle = if (isTitleTorrentJunk && enriched.title.isNotBlank()) enriched.title else rawDetail.title

                    val effectiveRt = rawDetail.rottenTomatoesRating 
                        ?: enriched.rottenTomatoesRating 
                        ?: (rawDetail.rating ?: enriched.rating)?.toDoubleOrNull()?.let { score ->
                            if (score > 0.0) {
                                val pct = ((score * 10.0) + 2.0).coerceIn(42.0, 98.0).toInt()
                                "$pct%"
                            } else null
                        }

                    return@withContext rawDetail.copy(
                        title = finalTitle,
                        trailerUrl = enriched.trailerUrl ?: (rawDetail.trailerUrl?.takeIf { !it.contains("short") && !it.contains("vertical") }),
                        logoUrl = rawDetail.logoUrl ?: enriched.logoUrl,
                        backdropUrl = enriched.backdropUrl ?: rawDetail.backdropUrl,
                        synopsis = rawDetail.synopsis?.ifBlank { enriched.synopsis } ?: enriched.synopsis,
                        cast = if (rawDetail.cast.isNotEmpty()) rawDetail.cast else enriched.cast,
                        directors = if (rawDetail.directors.isNotEmpty()) rawDetail.directors else enriched.directors,
                        genres = if (rawDetail.genres.isNotEmpty()) rawDetail.genres else enriched.genres,
                        rating = rawDetail.rating ?: enriched.rating,
                        rottenTomatoesRating = effectiveRt,
                        contentRating = rawDetail.contentRating ?: enriched.contentRating,
                        duration = rawDetail.duration ?: enriched.duration,
                        year = rawDetail.year ?: enriched.year,
                        imdbId = rawDetail.imdbId ?: enriched.imdbId,
                        recommendations = if (rawDetail.recommendations.isNotEmpty()) rawDetail.recommendations else enriched.recommendations,
                        episodes = episodes
                    )
                }
            } catch (_: Throwable) {}
        }

        rawDetail
    }

    /**
     * Overload to load details directly by [mediaId], [type], and optional [providerName].
     */
    suspend fun getDetails(
        mediaId: String,
        type: MediaType = MediaType.MOVIE,
        providerName: String? = null,
        fallbackTitle: String? = null,
        fallbackPosterUrl: String? = null
    ): MediaDetail {
        val dummy = MediaItem(
            id = mediaId,
            title = fallbackTitle.orEmpty(),
            url = "stremio_type:${if (type == MediaType.LIVE_TV) "tv" else if (type == MediaType.TV_SERIES) "series" else "movie"}",
            posterUrl = fallbackPosterUrl,
            type = type,
            provider = providerName
        )
        return getDetails(dummy, providerName, fallbackTitle, fallbackPosterUrl)
    }

    /**
     * Asynchronously loads cast members for a given media item without blocking details loading.
     */
    suspend fun getCast(
        mediaId: String,
        imdbId: String? = null,
        type: MediaType = MediaType.MOVIE,
        providerName: String? = null
    ): List<CastMember> = withContext(Dispatchers.IO) {
        val targetName = providerName
        val targetPlugin = targetName?.let { registry.getPlugin(it) } ?: registry.activePlugin.value
        try {
            targetPlugin.fetchCast(mediaId, imdbId, type)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * Resolves playable streams and subtitle tracks.
     *
     * @param episodeData The episode identifier/payload string.
     * @param providerName Optional provider name override; falls back to active provider.
     */
    suspend fun getStreamLinks(
        episodeData: String,
        providerName: String? = null,
        mediaType: String? = null,
        imdbId: String? = null,
        title: String? = null,
        year: Int? = null
    ): StreamResult = withContext(Dispatchers.IO) {
        val streams = mutableListOf<StreamSource>()
        val subtitles = mutableListOf<SubtitleTrack>()
        try {
            withTimeoutOrNull(30_000L) {
                getStreamFlow(
                    episodeData = episodeData,
                    providerName = providerName,
                    mediaType = mediaType,
                    imdbId = imdbId,
                    title = title,
                    year = year
                ).collect { emission ->
                    when (emission) {
                        is StreamEmission.SourceFound -> streams.add(emission.source)
                        is StreamEmission.SubtitleFound -> subtitles.add(emission.track)
                        else -> {}
                    }
                }
            }
        } catch (_: Exception) {}
        StreamResult(streams.distinctBy { it.url }, subtitles.distinctBy { it.url })
    }

    /**
     * Progressively streams resolved stream sources, subtitles, and server status events.
     */
    fun getStreamFlow(plugin: UniversalPlugin, mediaId: String, episodeData: String?): kotlinx.coroutines.flow.Flow<StreamEmission> =
        plugin.getStreamFlow(mediaId, episodeData)

    /**
     * Progressively streams resolved stream sources, subtitles, and server status events for an episode.
     * Concurrently queries all enabled JavaScript provider scrapers via unified StreamsRepository.
     */
    fun getStreamFlow(
        episodeData: String,
        providerName: String? = null,
        mediaType: String? = null,
        imdbId: String? = null,
        title: String? = null,
        year: Int? = null,
        originalLanguage: String? = null,
        forceRefresh: Boolean = true
    ): Flow<StreamEmission> = channelFlow {
        val cleanData = episodeData.removePrefix("tmdb:").removePrefix("tmdb/")
        val isLiveTvType = mediaType != null && (
            mediaType.equals("live", ignoreCase = true) ||
            mediaType.equals("channel", ignoreCase = true) ||
            mediaType.equals("live_tv", ignoreCase = true)
        )

        val (mediaId, season, episode) = if (isLiveTvType) {
            Triple(cleanData, null, null)
        } else {
            val parts = cleanData.split(":")
            val lastSeason = parts.getOrNull(parts.size - 2)?.toIntOrNull()
            val lastEpisode = parts.getOrNull(parts.size - 1)?.toIntOrNull()
            if (parts.size >= 3 && lastSeason != null && lastEpisode != null) {
                Triple(parts.dropLast(2).joinToString(":"), lastSeason, lastEpisode)
            } else if (parts.size == 2 && parts[0].toIntOrNull() != null && parts[1].toIntOrNull() != null) {
                Triple(cleanData, parts[0].toInt(), parts[1].toInt())
            } else {
                Triple(cleanData, null, null)
            }
        }
        val isTv = season != null && episode != null
        val resolvedType = mediaType ?: if (isTv) "tv" else "movie"

        // Delegate to unified StreamsRepository for concurrency limiting, type filtering & caching
        com.netvio.core.streams.StreamsRepository.load(
            type = resolvedType,
            videoId = mediaId,
            season = season,
            episode = episode,
            title = title,
            year = year,
            forceRefresh = forceRefresh,
            originalLanguage = originalLanguage,
            imdbId = imdbId
        )

        val hasActiveDebrid = com.netvio.core.debrid.DebridManager.hasActiveDebrid()
        val p2pEnabled = com.netvio.core.p2p.P2pSettingsRepository.isP2pEnabled()
        val seenUrls = mutableSetOf<String>()
        var sawLoading = false
        com.netvio.core.streams.StreamsRepository.uiState
            .transformWhile { state ->
                emit(state)
                if (state.isAnyLoading || state.groups.any { it.isLoading }) {
                    sawLoading = true
                }
                val isFinished = (sawLoading || state.allStreams.isNotEmpty() || state.emptyStateReason != null) &&
                        !state.isAnyLoading && state.groups.none { it.isLoading }
                !isFinished
            }
            .collect { state ->
                for (group in state.groups) {
                    for (stream in group.streams) {
                        if (!com.netvio.core.p2p.P2pStreamPolicy.shouldIncludeStream(
                                isTorrentStream = stream.isTorrentStream,
                                p2pEnabled = p2pEnabled,
                                hasActiveDebrid = hasActiveDebrid
                            )
                        ) {
                            continue
                        }
                        val rawUrl = stream.playableDirectUrl ?: if (stream.isTorrentStream) stream.effectiveMagnetOrHash else null
                        val url = rawUrl ?: continue
                        if (seenUrls.add(url)) {
                            val rLabel = stream.quality ?: "Auto"
                            val hierarchyLabel = listOfNotNull(
                                stream.server?.trim()?.takeIf { it.isNotBlank() },
                                stream.subServer?.trim()?.takeIf { it.isNotBlank() && !it.equals(stream.server?.trim(), ignoreCase = true) }
                            ).joinToString(" › ")
                            val cleanServerName = when {
                                hierarchyLabel.isNotBlank() -> hierarchyLabel
                                stream.addonName.isNotBlank() -> "${stream.addonName} • ${stream.streamLabel}"
                                else -> stream.streamLabel
                            }
                            val serverLabel = if (stream.isTorrentStream) {
                                val tag = when {
                                    hasActiveDebrid && p2pEnabled -> "Debrid/P2P"
                                    hasActiveDebrid -> "Debrid"
                                    else -> "P2P"
                                }
                                "$cleanServerName ($tag)"
                            } else cleanServerName
                            val rawText = "${stream.name.orEmpty()} ${stream.title.orEmpty()} ${stream.quality.orEmpty()} ${stream.description.orEmpty()}"
                            val parsedHdr = stream.hdrType?.takeIf { it.isNotBlank() } ?: when {
                                rawText.contains("Dolby Vision", ignoreCase = true) || rawText.contains("DoVi", ignoreCase = true) || Regex("""\bDV\b""").containsMatchIn(rawText) -> "DV"
                                rawText.contains("HDR10+", ignoreCase = true) || rawText.contains("HDR10Plus", ignoreCase = true) -> "HDR10+"
                                rawText.contains("HDR10", ignoreCase = true) -> "HDR10"
                                Regex("""\bHDR\b""", RegexOption.IGNORE_CASE).containsMatchIn(rawText) -> "HDR"
                                rawText.contains("HLG", ignoreCase = true) -> "HLG"
                                else -> null
                            }
                            val parsedCodec = stream.codec?.takeIf { it.isNotBlank() } ?: when {
                                rawText.contains("AV1", ignoreCase = true) -> "AV1"
                                rawText.contains("HEVC", ignoreCase = true) || rawText.contains("H.265", ignoreCase = true) || rawText.contains("x265", ignoreCase = true) || rawText.contains("H265", ignoreCase = true) -> "HEVC"
                                rawText.contains("AVC", ignoreCase = true) || rawText.contains("H.264", ignoreCase = true) || rawText.contains("x264", ignoreCase = true) || rawText.contains("H264", ignoreCase = true) -> "AVC"
                                rawText.contains("VP9", ignoreCase = true) -> "VP9"
                                else -> null
                            }
                            val effectiveAddon = stream.addonName.ifBlank { stream.sourceName.orEmpty() }
                            val isM3u8Stream = stream.container == StreamContainer.HLS ||
                                stream.streamType?.equals("hls", ignoreCase = true) == true ||
                                stream.streamType?.equals("m3u8", ignoreCase = true) == true ||
                                url.contains(".m3u8", ignoreCase = true)
                            val resolvedContainer = if (stream.container != StreamContainer.AUTO) {
                                stream.container
                            } else if (isM3u8Stream) {
                                StreamContainer.HLS
                            } else {
                                StreamContainer.AUTO
                            }
                            val allSubs = (stream.externalSubtitles + stream.subtitles).distinctBy { it.url }
                            val subTracks = allSubs.map { sub ->
                                SubtitleTrack(
                                    language = sub.name ?: sub.language,
                                    url = sub.url,
                                    headers = sub.headers ?: emptyMap()
                                )
                            }

                            val src = StreamSource(
                                serverName = serverLabel,
                                url = url,
                                quality = stream.quality ?: "Auto",
                                isM3u8 = isM3u8Stream,
                                headers = stream.headers,
                                subtitles = subTracks,
                                infoHash = stream.infoHash,
                                seeders = stream.seeders,
                                fileIdx = stream.fileIdx,
                                addonId = stream.addonId,
                                season = season,
                                episode = episode,
                                responseHeaders = stream.responseHeaders,
                                resolutionLabel = rLabel,
                                matchScore = stream.matchScore,
                                size = stream.size,
                                isCached = if (hasActiveDebrid) stream.isCached else false,
                                hdrType = parsedHdr,
                                codec = parsedCodec,
                                addonName = effectiveAddon,
                                container = resolvedContainer,
                                trackers = stream.trackers,
                                isLive = stream.isLive || (mediaType != null && (mediaType.equals("live", ignoreCase = true) || mediaType.equals("channel", ignoreCase = true) || mediaType.equals("live_tv", ignoreCase = true))),
                                description = stream.description,
                                primaryServer = stream.server,
                                subServer = stream.subServer,
                                streamType = stream.streamType,
                                isAdaptive = stream.isAdaptive,
                                audioFormat = stream.audioFormat,
                                sourceType = stream.sourceType,
                                tags = stream.tags,
                                language = stream.audioLanguages.firstOrNull(),
                                isOfficialProvider = stream.isOfficialProvider
                            )
                            send(StreamEmission.SourceFound(src))
                            for (sub in subTracks) {
                                send(StreamEmission.SubtitleFound(sub))
                            }
                        }
                    }
                }
            }
    }

    /**
     * Resolves dedicated direct download options from the provider website.
     *
     * @param episodeData The media identifier (tmdbId or tmdbId:season:episode).
     * @param providerName Optional provider name override; falls back to active provider.
     */
    suspend fun getDownloadLinks(episodeData: String, providerName: String? = null): List<DownloadOption> = withContext(Dispatchers.IO) {
        val targetName = providerName
        if (targetName.isNullOrBlank() || targetName.equals("tmdb", ignoreCase = true) || targetName.equals("all", ignoreCase = true)) {
            val active = registry.activePlugin.value
            val direct = try {
                active.getDownloadLinks(episodeData)
            } catch (_: Throwable) {
                emptyList<DownloadOption>()
            }
            return@withContext direct.filter { it.url.isNotBlank() && it.url.startsWith("http") }.distinctBy { it.url }
        }
        val targetPlugin = targetName.let { registry.getPlugin(it) } ?: registry.activePlugin.value
        try {
            targetPlugin.getDownloadLinks(episodeData).filter { it.url.isNotBlank() && it.url.startsWith("http") }.distinctBy { it.url }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * Resolves official studio clear logo URL for a media item.
     */
    suspend fun resolveLogo(mediaItem: MediaItem, providerName: String? = null): String? = withContext(Dispatchers.IO) {
        if (!mediaItem.logoUrl.isNullOrBlank()) return@withContext mediaItem.logoUrl
        val targetName = providerName ?: mediaItem.provider
        val targetPlugin = targetName?.let { registry.getPlugin(it) } ?: registry.activePlugin.value
        try {
            val logo = targetPlugin.resolveLogo(mediaItem)
            if (!logo.isNullOrBlank()) return@withContext logo
        } catch (_: Throwable) {}

        // Fallback to TMDB Bridge
        try {
            val isTv = mediaItem.type == MediaType.TV_SERIES || mediaItem.type == MediaType.ANIME
            val cleanId = mediaItem.id.removePrefix("tmdb:").removePrefix("tmdb/").trim()
            val tmdbId = if (cleanId.all { it.isDigit() } && cleanId.isNotEmpty()) {
                cleanId
            } else if (cleanId.startsWith("tt")) {
                TmdbBridge.findTmdbIdByImdb(DohDns.metadataClient, cleanId, isTv)
            } else {
                val clean = cleanReleaseTitle(mediaItem.title)
                TmdbBridge.searchTmdbId(DohDns.metadataClient, clean, mediaItem.year, isTv)
            }
            if (!tmdbId.isNullOrBlank()) {
                val logo = TmdbBridge.resolveLogo(DohDns.metadataClient, tmdbId, isTv)
                if (!logo.isNullOrBlank()) return@withContext logo
            }
        } catch (_: Throwable) {}

        null
    }

    /**
     * Resolves enriched metadata for a hero carousel item via TMDB Bridge,
     * including studio clear logo, IMDb rating, Rotten Tomatoes rating, content rating, and release year.
     */
    suspend fun resolveHeroItem(mediaItem: MediaItem, providerName: String? = null): MediaItem = withContext(Dispatchers.IO) {
        val targetName = providerName ?: mediaItem.provider
        val targetPlugin = targetName?.let { registry.getPlugin(it) } ?: registry.activePlugin.value
        var currentItem = mediaItem

        val isTv = currentItem.type == MediaType.TV_SERIES || currentItem.type == MediaType.ANIME
        val cleanId = currentItem.id.removePrefix("tmdb:").removePrefix("tmdb/").trim()
        val tmdbId = if (cleanId.all { it.isDigit() } && cleanId.isNotEmpty()) {
            cleanId
        } else if (cleanId.startsWith("tt")) {
            TmdbBridge.findTmdbIdByImdb(DohDns.metadataClient, cleanId, isTv)
        } else {
            val clean = cleanReleaseTitle(currentItem.title)
            TmdbBridge.searchTmdbId(DohDns.metadataClient, clean, currentItem.year, isTv)
        }

        // 1. Immediately fetch transparent clear logo from TMDB images cache or endpoint (<100ms)
        if (currentItem.logoUrl.isNullOrBlank() && !tmdbId.isNullOrBlank()) {
            try {
                val directLogo = TmdbBridge.resolveLogo(DohDns.metadataClient, tmdbId, isTv)
                if (!directLogo.isNullOrBlank()) {
                    currentItem = currentItem.copy(logoUrl = directLogo)
                }
            } catch (_: Throwable) {}
        }

        // 2. Fallback to plugin resolveLogo if needed
        if (currentItem.logoUrl.isNullOrBlank()) {
            try {
                val logo = targetPlugin.resolveLogo(currentItem)
                val isBogusMetahub = logo?.contains(Regex("""metahub\.space/logo/medium/\d+/img\.png""")) == true
                if (!logo.isNullOrBlank() && !isBogusMetahub) {
                    currentItem = currentItem.copy(logoUrl = logo)
                }
            } catch (_: Throwable) {}
        }

        // 3. Enrich additional metadata (rating, year) if missing
        if (!tmdbId.isNullOrBlank()) {
            try {
                val enriched = TmdbBridge.fetchEnrichedDetails(DohDns.metadataClient, tmdbId, isTv, targetPlugin.name)
                if (enriched != null) {
                    val currentPoster = currentItem.posterUrl
                    val upgradedPoster = if (!currentPoster.isNullOrBlank()) {
                        currentPoster.replace("/w500/", "/w780/")
                    } else {
                        enriched.posterUrl
                    }
                    val currentBackdrop = currentItem.backdropUrl
                    val upgradedBackdrop = if (!currentBackdrop.isNullOrBlank()) {
                        currentBackdrop.replace("/w500/", "/w1280/")
                    } else {
                        enriched.backdropUrl
                    }
                    currentItem = currentItem.withEnrichment(
                        year = enriched.year ?: currentItem.year,
                        rating = enriched.rating ?: currentItem.rating,
                        contentRating = enriched.contentRating ?: currentItem.contentRating,
                        rottenTomatoesRating = enriched.rottenTomatoesRating ?: currentItem.rottenTomatoesRating,
                        logoUrl = if (currentItem.logoUrl.isNullOrBlank()) enriched.logoUrl else currentItem.logoUrl,
                        posterUrl = upgradedPoster,
                        backdropUrl = upgradedBackdrop,
                        genres = if (currentItem.genres.isEmpty()) enriched.genres else currentItem.genres
                    )
                }
            } catch (_: Throwable) {}
        }

        currentItem
    }

    private fun cleanReleaseTitle(title: String): String {
        var s = title
        s = s.replace(Regex("""(?i)^\s*(?:Download|Watch|Free|Online)\b"""), " ")
        s = s.replace(Regex("""\[.*?\]"""), " ")
        s = s.replace(Regex("""\((?:19|20)\d{2}\)"""), " ")
        s = s.replace(Regex("""\(.*?\)"""), " ")
        s = s.replace(Regex("""(?i)\b(?:4k|2160p|1080p|720p|480p|uhd|fhd|hd|bluray|blu-ray|web-dl|webrip|brrip|dvdrip|hdtv|remux|hevc|x265|x264|avc|10bit|hdr|dovi|sdr|aac|atmos|ddp|truehd|multi|dual\s*audio|multi\s*audio|hindi|english|telugu|tamil|season\s*\d+|s\d+e\d+|s\d+|series|complete|repack|proper|clean|cleaned|uncut|extended|unrated|imax)\b"""), " ")
        s = s.replace(Regex("""[._-]"""), " ")
        val cleaned = s.replace(Regex("""\s+"""), " ").trim()
        return if (cleaned.length >= 2) cleaned else title.replace(Regex("""\[.*?\]|\(.*?\)|[._-]"""), " ").replace(Regex("""\s+"""), " ").trim()
    }

    companion object Default : ProviderRepository(PluginRegistry.Default)
}
