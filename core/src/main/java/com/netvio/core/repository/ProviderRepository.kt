package com.netvio.core.repository

import com.netvio.core.addons.*
import com.netvio.core.matcher.MatchScorer
import com.netvio.core.model.*
import com.netvio.core.network.DohDns
import com.netvio.core.cs3.Cs3Manager
import com.netvio.core.util.cs3CatalogKey
import com.netvio.core.util.parseCs3CatalogKey
import com.netvio.core.util.parseCs3MediaId
import com.netvio.core.util.toMediaDetail
import com.netvio.core.util.toMediaItem
import com.netvio.core.util.TmdbBridge
import com.netvio.core.util.TmdbMediaExtrasClient
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

private const val GLOBAL_TMDB_SEARCH_TIMEOUT_MS = 4_800L
private const val GLOBAL_CS3_SEARCH_TIMEOUT_MS = 3_500L
private const val GLOBAL_SECONDARY_SEARCH_CAP_MS = 4_500L
private const val SEARCH_CACHE_TTL_MS = 24L * 60L * 60L * 1000L
private const val MAX_SEARCH_CACHE_ENTRIES = 160
private val NORMALIZE_TITLE_PUNCT_REGEX = Regex("""[:'\u2019\-.,!?/]+""")
private val MULTI_SPACE_REGEX = Regex("""\s+""")

data class GlobalSearchSnapshot(
    val items: List<MediaItem>,
    val isRefining: Boolean,
    val usedDeepCatalog: Boolean = false,
    val correctedQuery: String? = null
)

internal fun normalizeSearchTitle(title: String): String = title
    .lowercase(java.util.Locale.US)
    .replace(NORMALIZE_TITLE_PUNCT_REGEX, " ")
    .replace(MULTI_SPACE_REGEX, " ")
    .trim()

internal fun deduplicateSearchResults(items: List<MediaItem>): List<MediaItem> {
    val result = ArrayList<MediaItem>(items.size)
    val idToIndex = HashMap<String, Int>(items.size * 2)
    val titleYearToIndex = HashMap<String, Int>(items.size * 2)

    for (item in items) {
        val normalizedId = item.id
            .lowercase(java.util.Locale.US)
            .trim()
            .removePrefix("tmdb:")
            .removePrefix("tmdb/")
        val idKey = "${item.type.name}|$normalizedId"
        val existingByIdIdx = idToIndex[idKey]
        if (existingByIdIdx != null) {
            result[existingByIdIdx] = mergeSearchDuplicateFields(result[existingByIdIdx], item)
            continue
        }

        val year = item.year
        val normTitle = normalizeSearchTitle(item.title)
        val titleYearKey = if (year != null && year > 1900 && normTitle.isNotEmpty()) {
            "${item.type.name}|$normTitle|$year"
        } else null
        val existingByTitleIdx = if (titleYearKey != null) titleYearToIndex[titleYearKey] else null
        if (existingByTitleIdx != null) {
            result[existingByTitleIdx] = mergeSearchDuplicateFields(result[existingByTitleIdx], item)
            continue
        }

        val nextIdx = result.size
        result.add(item)
        idToIndex[idKey] = nextIdx
        if (titleYearKey != null) {
            titleYearToIndex[titleYearKey] = nextIdx
        }
    }
    return result
}

private fun mergeSearchDuplicateFields(canonical: MediaItem, duplicate: MediaItem): MediaItem {
    val needsLogo = canonical.logoUrl.isNullOrBlank() && !duplicate.logoUrl.isNullOrBlank()
    val needsBackdrop = canonical.backdropUrl.isNullOrBlank() && !duplicate.backdropUrl.isNullOrBlank()
    val needsPoster = canonical.posterUrl.isNullOrBlank() && !duplicate.posterUrl.isNullOrBlank()
    val needsRating = canonical.rating.isNullOrBlank() && !duplicate.rating.isNullOrBlank()
    val needsContentRating = canonical.contentRating.isNullOrBlank() && !duplicate.contentRating.isNullOrBlank()
    val needsGenres = canonical.genres.isEmpty() && duplicate.genres.isNotEmpty()
    if (!needsLogo && !needsBackdrop && !needsPoster && !needsRating && !needsContentRating && !needsGenres) {
        return canonical
    }
    return canonical.withEnrichment(
        logoUrl = canonical.logoUrl ?: duplicate.logoUrl,
        backdropUrl = canonical.backdropUrl ?: duplicate.backdropUrl,
        posterUrl = canonical.posterUrl ?: duplicate.posterUrl,
        rating = canonical.rating ?: duplicate.rating,
        contentRating = canonical.contentRating ?: duplicate.contentRating,
        genres = if (canonical.genres.isNotEmpty()) canonical.genres else duplicate.genres
    )
}

/**
 * High-level unified data broker connecting ViewModels and UI layers to active or global streaming providers.
 */
open class ProviderRepository {
    private data class CachedSearchEntry(
        val timestampMs: Long,
        val items: List<MediaItem>,
        val usedDeepCatalog: Boolean,
        val correctedQuery: String? = null
    )

    private val searchGate = Semaphore(permits = 6)
    private val searchCacheLock = Any()
    private val searchCache = ConcurrentHashMap<String, CachedSearchEntry>()
    private val inFlightSearches = ConcurrentHashMap<String, CompletableDeferred<CachedSearchEntry?>>()
    internal var metadataClientFactory: () -> OkHttpClient = { DohDns.metadataClient }
    internal var addonHttpGet: suspend (String) -> AddonHttpResult = { url ->
        executeMediatorHttpGet(metadataClientFactory(), url)
    }
    internal var suggestionHttpGet: suspend (String) -> AddonHttpResult = { url ->
        executeMediatorHttpGet(metadataClientFactory(), url)
    }
    internal var enabledAddonsOverrideForTesting: List<ManagedAddon>? = null

    internal fun clearSearchAndMetaCachesForTesting() {
        searchCache.clear()
        inFlightSearches.clear()
        CatalogMetadataMediator.resetStateForTesting()
    }
    /**
     * Saved catalog preferences supplied by the app module (see
     * [CatalogPreferenceProvider]). Null means no preferences were saved yet,
     * in which case visibility falls back to [defaultOnHome].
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
     * Fetches the home catalog rows. The Pan-India TMDB rows load first so
     * Home paints without blocking on slow or unreachable Stremio addons;
     * Stremio rails are only awaited as a fallback when the TMDB rows come
     * back empty. Callers merge enabled Stremio addon and CS3 rails
     * asynchronously via [getStremioHomeAddonRails]. Saved Catalog Manager
     * preferences (visibility, order, custom titles) are applied, so hidden
     * rows never reach Home.
     */
    suspend fun getHomeCatalog(): List<CatalogRow> = withContext(Dispatchers.IO) {
        val tmdbRows = try {
            TmdbBridge.fetchHomeCatalog(metadataClientFactory())
        } catch (_: Exception) {
            emptyList()
        }
        val combined = if (tmdbRows.isNotEmpty()) {
            tmdbRows
        } else {
            withTimeoutOrNull(4_500L) {
                fetchStremioCatalogRails(offset = 0, limit = 6, perCatalogTimeoutMs = 4_000L)
            } ?: emptyList()
        }
        CatalogMetadataMediator.registerCatalogItems(combined)
        // No fallback to the unfiltered rows: if the user hid every row the
        // Home is empty (falling back here used to silently un-hide them).
        applyCatalogPreferences(combined, readCatalogPreferences())
    }

    /**
     * Fetches optional Stremio addon catalog rails (plus the CS3 rails the
     * user turned on, on the first batch) in the background after the
     * initial Home paint, with the same Catalog Manager preferences applied.
     */
    suspend fun getStremioHomeAddonRails(
        offset: Int = 0,
        limit: Int = 6,
        perCatalogTimeoutMs: Long = 4_000L
    ): List<CatalogRow> = withContext(Dispatchers.IO) {
        val rails = coroutineScope {
            val stremioDeferred = async {
                withTimeoutOrNull(perCatalogTimeoutMs + 500L) {
                    fetchStremioCatalogRails(offset = offset, limit = limit, perCatalogTimeoutMs = perCatalogTimeoutMs)
                } ?: emptyList()
            }
            val cs3Deferred = async {
                if (offset == 0) {
                    withTimeoutOrNull(12_000L) { fetchCs3CatalogRails() } ?: emptyList()
                } else {
                    emptyList()
                }
            }
            stremioDeferred.await() + cs3Deferred.await()
        }
        if (rails.isNotEmpty()) {
            CatalogMetadataMediator.registerCatalogItems(rails)
        }
        applyCatalogPreferences(rails, readCatalogPreferences())
    }

    /**
     * Fetches dedicated Anime catalog rows from TMDB Discover plus any enabled Stremio anime catalogs.
     */
    open suspend fun getAnimeCatalog(): List<CatalogRow> = withContext(Dispatchers.IO) {
        coroutineScope {
            val preferencesDeferred = async { readCatalogPreferences() }
            val tmdbDeferred = async {
                try {
                    TmdbBridge.fetchAnimeCatalog(metadataClientFactory())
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
                    val preferences = preferencesDeferred.await()
                    val animeDefs = com.netvio.core.addons.buildHomeCatalogDefinitions(readyAddons)
                        .filter { def ->
                            def.type.equals("anime", ignoreCase = true) ||
                                def.defaultTitle.contains("anime", ignoreCase = true) ||
                                def.catalogName.contains("anime", ignoreCase = true)
                        }
                        // Addon anime catalogs follow the same saved
                        // preference / default as Home: off unless the user
                        // turned them on in the Catalog Manager.
                        .filter { def -> preferences[def.key]?.onHome ?: defaultOnHome(def.key) }
                        .take(4)
                    animeDefs.map { def ->
                        async(Dispatchers.IO) {
                            try {
                                withTimeoutOrNull(4_500L) {
                                    val resp = com.netvio.core.network.httpRequestRaw(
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
                                                eyebrow = "ANIME",
                                                catalogKey = def.key
                                            )
                                        } else null
                                    } else null
                                }
                            } catch (_: Exception) { null }
                        }
                    }.awaitAll().filterNotNull()
                } ?: emptyList()
            }
            val preferences = preferencesDeferred.await()
            // TMDB anime rows carry tmdb: keys; only the first three are on
            // by default, the rest need a saved on preference from the
            // Catalog Manager. Keyless rows are always shown.
            val tmdbRows = tmdbDeferred.await().filter { row ->
                val key = row.catalogKey ?: return@filter true
                preferences[key]?.onHome ?: defaultOnHome(key)
            }
            val stremioRows = stremioAnimeDeferred.await()
            val combined = (tmdbRows + stremioRows).distinctBy { it.title.trim().lowercase() }
            CatalogMetadataMediator.registerCatalogItems(combined)
            combined
        }
    }

    /**
     * Returns every catalog definition of the currently enabled Stremio
     * addons, in manifest order. Used by the Catalog Manager; unlike the home
     * rails this is not filtered by saved visibility.
     */
    suspend fun getCatalogDefinitions(): List<HomeCatalogDefinition> = withContext(Dispatchers.IO) {
        // Catalog Manager is where CS3 rows get turned on; make sure
        // discovery has run for plugins whose install-time pass failed.
        Cs3Manager.discoverMissingSectionsInBackground()
        buildHomeCatalogDefinitions(readyEnabledAddons()) +
            buildCs3CatalogDefinitions(Cs3Manager.knownSections.value)
    }


    /**
     * Fetches cached / static trending items without invoking Stremio catalog rail fan-outs.
     */
    open suspend fun getCachedTrendingItems(limit: Int = 20): List<MediaItem> = withContext(Dispatchers.IO) {
        val rows = try {
            TmdbBridge.fetchHomeCatalog(metadataClientFactory())
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            emptyList()
        }
        CatalogMetadataMediator.registerCatalogItems(rows)
        rows.firstOrNull { it.items.isNotEmpty() }?.items?.take(limit).orEmpty()
    }

    /**
     * Returns one definition per built-in TMDB row (the 17 Pan-India core
     * feeds plus the 7 anime feeds). Used by the Catalog Manager alongside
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
     * reordered. Rows with no saved preference follow [defaultOnHome]. The sort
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
            preferences[key]?.onHome ?: defaultOnHome(key)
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
        // CS3 sections ride along with the first progressive batch; they
        // are fetched only for sections the user turned on.
        val cs3Rails = if (offset == 0) fetchCs3CatalogRails() else emptyList()
        val rails = stremioRails + cs3Rails
        if (rails.isEmpty()) return@withContext emptyList()
        CatalogMetadataMediator.registerCatalogItems(rails)
        applyCatalogPreferences(rails, preferences)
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
        when {
            catalogKey.startsWith("tmdb:") -> getTmdbCatalogPage(catalogKey, safePage)
            catalogKey.startsWith("cs3:") -> getCs3CatalogPage(catalogKey, safePage)
            else -> getStremioCatalogPage(catalogKey, safePage)
        }
    }

    private suspend fun getTmdbCatalogPage(catalogKey: String, page: Int): CatalogPage {
        // Anime rows carry tmdb: keys too, so their feeds are searched as
        // well — otherwise an anime row's See All found no feed.
        val feed = (TmdbBridge.buildIndianCoreFeeds(TmdbBridge.DEFAULT_API_KEY) +
            TmdbBridge.buildAnimeCatalogFeeds(TmdbBridge.DEFAULT_API_KEY).map { it.first })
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
                val response = com.netvio.core.network.httpRequestRaw("GET", url, emptyMap(), "", followRedirects = true)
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

    private suspend fun getCs3CatalogPage(catalogKey: String, page: Int): CatalogPage {
        val ref = parseCs3CatalogKey(catalogKey) ?: return CatalogPage(emptyList(), false)
        val sections = try {
            withTimeoutOrNull(10_000L) {
                Cs3Manager.mainPage(ref.pluginId, ref.providerName, page)
            } ?: emptyList()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            emptyList()
        }
        val items = matchCs3Section(sections, ref.sectionName)
            ?.items
            ?.map { it.toMediaItem() }
            ?: emptyList()
        return CatalogPage(items, items.isNotEmpty())
    }

    /**
     * Fetches Home rows for the CS3 sections the user turned on in the
     * Catalog Manager. Sections with no saved preference default off, and
     * off sections are never fetched.
     */
    private suspend fun fetchCs3CatalogRails(): List<CatalogRow> {
        // Sections are discovered at install; if that failed the plugin
        // has no known sections and no row can ever appear. Kick a
        // background retry (knownSections change reloads Home).
        Cs3Manager.discoverMissingSectionsInBackground()
        val preferences = readCatalogPreferences()
        val onSections = Cs3Manager.knownSections.value.filter { section ->
            val key = cs3CatalogKey(section)
            preferences[key]?.onHome ?: defaultOnHome(key)
        }
        if (onSections.isEmpty()) return emptyList()
        // One main-page call per provider, not per section: a provider
        // with five enabled sections used to scrape its whole main page
        // five times in parallel, and the 4.5s cap then dropped the
        // rows of any plugin slower than that.
        val byProvider = onSections.groupBy {
            it.pluginId to it.providerName.lowercase()
        }
        return coroutineScope {
            byProvider.values.map { sections ->
                async(Dispatchers.IO) {
                    try {
                        val first = sections.first()
                        val rows = withTimeoutOrNull(12_000L) {
                            Cs3Manager.mainPage(first.pluginId, first.providerName, 1)
                        } ?: emptyList()
                        sections.mapNotNull { section ->
                            val items = matchCs3Section(rows, section.sectionName)
                                ?.items
                                ?.map { it.toMediaItem() }
                                ?: emptyList()
                            if (items.isEmpty()) {
                                null
                            } else {
                                CatalogRow(
                                    title = section.sectionName,
                                    items = items,
                                    subtitle = section.providerName,
                                    catalogKey = cs3CatalogKey(section)
                                )
                            }
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }
    }

    /**
     * Finds a fetched section by name. Exact (case-insensitive) first,
     * then a normalized match so a provider renaming "Latest Movies"
     * to "Latest-Movies" or adding punctuation does not silently lose
     * its home row.
     */
    private fun matchCs3Section(
        rows: List<com.netvio.core.cs3.Cs3Section>,
        sectionName: String,
    ): com.netvio.core.cs3.Cs3Section? {
        rows.firstOrNull { it.name.equals(sectionName, ignoreCase = true) }
            ?.let { return it }
        fun norm(value: String) =
            value.lowercase().filter { it.isLetterOrDigit() }
        val target = norm(sectionName)
        if (target.isEmpty()) return null
        return rows.firstOrNull { norm(it.name) == target }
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
            .filter { preferences[it.key]?.onHome ?: defaultOnHome(it.key) }
            .drop(offset).take(limit)
        if (targetDefs.isEmpty()) return@withContext emptyList()

        coroutineScope {
            val deferred = targetDefs.map { def ->
                async(Dispatchers.IO) {
                    try {
                        withTimeoutOrNull(perCatalogTimeoutMs) {
                            val url = def.buildCatalogUrl()
                            val response = com.netvio.core.network.httpRequestRaw("GET", url, emptyMap(), "", followRedirects = true)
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
     * Executes a search for [query] using local catalog cache + primary catalog addon + non-duplicate
     * CS3 providers/addons first, falling back sequentially to Cloudflare only if the primary addon fails
     * or returns empty.
     */
    suspend fun search(query: String, isGlobal: Boolean = false): List<MediaItem> = withContext(Dispatchers.IO) {
        if (!isGlobal) {
            return@withContext try {
                withTimeoutOrNull(GLOBAL_CS3_SEARCH_TIMEOUT_MS) {
                    Cs3Manager.searchAll(query).map { it.toMediaItem() }
                } ?: emptyList()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                emptyList()
            }
        }

        val clean = query.trim()
        if (clean.isBlank()) return@withContext emptyList()

        val (stdKey, deepKey) = searchCacheKeys(clean)
        (getFreshSearchCache(deepKey) ?: getFreshSearchCache(stdKey))?.let { return@withContext it.items }

        val localHits = TmdbBridge.searchLocalCachedCatalogs(clean, limit = 24)
        val enabledAddons = getEnabledAddonsSnapshot()
        coroutineScope {
            val startedMs = System.currentTimeMillis()
            val primaryDeferred = async {
                CatalogMetadataMediator.searchPrimaryAddon(clean, enabledAddons, addonHttpGet)
            }
            val secondaryDeferred = launchSecondaryGlobalSearches(clean)

            val primaryResult = primaryDeferred.await()
            val elapsedMs = System.currentTimeMillis() - startedMs
            val remainingCapMs = (GLOBAL_SECONDARY_SEARCH_CAP_MS - elapsedMs).coerceAtLeast(150L)
            val secondaryItems = withTimeoutOrNull(remainingCapMs) {
                secondaryDeferred.await()
            } ?: emptyList()

            val primaryMerged = deduplicateSearchResults(localHits + primaryResult.items + secondaryItems)
            val needsCloudflareFailover = !primaryResult.succeeded && !TmdbBridge.isQuotaLimited()

            if (!needsCloudflareFailover) {
                val (finalItems, resolvedCorrection) = enrichTypoSearchZeroCloudflare(
                    cleanQuery = clean,
                    localHits = localHits,
                    primaryResult = primaryResult,
                    secondaryItems = secondaryItems,
                    enabledAddons = enabledAddons
                )
                putSearchCache(
                    stdKey,
                    CachedSearchEntry(
                        timestampMs = System.currentTimeMillis(),
                        items = finalItems,
                        usedDeepCatalog = false,
                        correctedQuery = resolvedCorrection
                    )
                )
                finalItems
            } else {
                val tmdbItems = launchTmdbGlobalSearch(clean).await()
                val finalItems = deduplicateSearchResults(tmdbItems + primaryMerged)
                putSearchCache(
                    deepKey,
                    CachedSearchEntry(System.currentTimeMillis(), finalItems, usedDeepCatalog = true)
                )
                finalItems
            }
        }
    }

    /**
     * Progressive global search flow: paints cached local hits at 0ms, then queries primary addon +
     * secondary CS3 providers/addons concurrently, failing over sequentially to Cloudflare only if needed.
     */
    open fun searchGlobalProgressive(query: String): Flow<GlobalSearchSnapshot> = channelFlow {
        val clean = query.trim()
        if (clean.isBlank()) {
            send(GlobalSearchSnapshot(emptyList(), isRefining = false, usedDeepCatalog = false))
            return@channelFlow
        }

        val (stdKey, deepKey) = searchCacheKeys(clean)
        (getFreshSearchCache(deepKey) ?: getFreshSearchCache(stdKey))?.let { cached ->
            send(
                GlobalSearchSnapshot(
                    items = cached.items,
                    isRefining = false,
                    usedDeepCatalog = cached.usedDeepCatalog,
                    correctedQuery = cached.correctedQuery
                )
            )
            return@channelFlow
        }

        val localHits = TmdbBridge.searchLocalCachedCatalogs(clean, limit = 24)
        if (localHits.isNotEmpty()) {
            send(
                GlobalSearchSnapshot(
                    items = deduplicateSearchResults(localHits),
                    isRefining = true,
                    usedDeepCatalog = false
                )
            )
        }

        val existingInFlight = inFlightSearches[stdKey]
        if (existingInFlight != null) {
            val shared = try {
                existingInFlight.await()
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                null
            }
            if (shared != null) {
                send(
                    GlobalSearchSnapshot(
                        items = shared.items,
                        isRefining = false,
                        usedDeepCatalog = shared.usedDeepCatalog,
                        correctedQuery = shared.correctedQuery
                    )
                )
                return@channelFlow
            }
        }

        val newDeferred = CompletableDeferred<CachedSearchEntry?>()
        val prevDeferred = inFlightSearches.putIfAbsent(stdKey, newDeferred)
        if (prevDeferred != null) {
            val shared = try {
                prevDeferred.await()
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                null
            }
            if (shared != null) {
                send(
                    GlobalSearchSnapshot(
                        items = shared.items,
                        isRefining = false,
                        usedDeepCatalog = shared.usedDeepCatalog,
                        correctedQuery = shared.correctedQuery
                    )
                )
                return@channelFlow
            }
        }

        try {
            val enabledAddons = getEnabledAddonsSnapshot()
            val entry = coroutineScope {
                val startedMs = System.currentTimeMillis()
                val primaryDeferred = async {
                    CatalogMetadataMediator.searchPrimaryAddon(clean, enabledAddons, addonHttpGet)
                }
                val secondaryDeferred = launchSecondaryGlobalSearches(clean)

                val primaryResult = primaryDeferred.await()
                val elapsedMs = System.currentTimeMillis() - startedMs
                val remainingCapMs = (GLOBAL_SECONDARY_SEARCH_CAP_MS - elapsedMs).coerceAtLeast(150L)
                val secondaryItems = withTimeoutOrNull(remainingCapMs) {
                    secondaryDeferred.await()
                } ?: emptyList()

                val primaryMerged = deduplicateSearchResults(localHits + primaryResult.items + secondaryItems)
                val needsCloudflareFailover = !primaryResult.succeeded && !TmdbBridge.isQuotaLimited()

                if (!needsCloudflareFailover) {
                    val hasStrongPrimaryMatch = primaryResult.items.any {
                        com.netvio.core.util.FuzzySearchMatcher.matchTier(it.title, clean) >= 2
                    }
                    val needsTypoResolution = primaryResult.succeeded &&
                        clean.length >= 3 &&
                        (primaryResult.items.isEmpty() || !hasStrongPrimaryMatch)

                    if (!needsTypoResolution) {
                        val stdEntry = CachedSearchEntry(
                            timestampMs = System.currentTimeMillis(),
                            items = primaryMerged,
                            usedDeepCatalog = false,
                            correctedQuery = null
                        )
                        putSearchCache(stdKey, stdEntry)
                        send(
                            GlobalSearchSnapshot(
                                items = primaryMerged,
                                isRefining = false,
                                usedDeepCatalog = false,
                                correctedQuery = null
                            )
                        )
                        stdEntry
                    } else {
                        if (primaryMerged.isNotEmpty()) {
                            send(
                                GlobalSearchSnapshot(
                                    items = primaryMerged,
                                    isRefining = true,
                                    usedDeepCatalog = false,
                                    correctedQuery = null
                                )
                            )
                        }
                        val (correctedItems, resolvedCorrection) = enrichTypoSearchZeroCloudflare(
                            cleanQuery = clean,
                            localHits = localHits,
                            primaryResult = primaryResult,
                            secondaryItems = secondaryItems,
                            enabledAddons = enabledAddons,
                            onIntermediate = { previewItems, hintQuery ->
                                send(
                                    GlobalSearchSnapshot(
                                        items = previewItems,
                                        isRefining = true,
                                        usedDeepCatalog = false,
                                        correctedQuery = hintQuery
                                    )
                                )
                            }
                        )
                        val stdEntry = CachedSearchEntry(
                            timestampMs = System.currentTimeMillis(),
                            items = correctedItems,
                            usedDeepCatalog = false,
                            correctedQuery = resolvedCorrection
                        )
                        putSearchCache(stdKey, stdEntry)
                        send(
                            GlobalSearchSnapshot(
                                items = correctedItems,
                                isRefining = false,
                                usedDeepCatalog = false,
                                correctedQuery = resolvedCorrection
                            )
                        )
                        stdEntry
                    }
                } else {
                    if (primaryMerged.isNotEmpty()) {
                        send(
                            GlobalSearchSnapshot(
                                items = primaryMerged,
                                isRefining = true,
                                usedDeepCatalog = false
                            )
                        )
                    }
                    var tmdbItems = launchTmdbGlobalSearch(clean).await()
                    var fallbackCorrection: String? = null
                    var imdbFallbackItems: List<MediaItem> = emptyList()
                    if (tmdbItems.isEmpty() && clean.length >= 3) {
                        val imdbSuggest = ImdbSuggestionClient.suggest(clean, suggestionHttpGet)
                        imdbFallbackItems = imdbSuggest.items
                        fallbackCorrection = imdbSuggest.suggestedQuery
                        if (!fallbackCorrection.isNullOrBlank() && !TmdbBridge.isQuotaLimited()) {
                            tmdbItems = launchTmdbGlobalSearch(fallbackCorrection).await()
                        }
                    }
                    val finalItems = deduplicateSearchResults(tmdbItems + imdbFallbackItems + primaryMerged)
                    val deepEntry = CachedSearchEntry(
                        timestampMs = System.currentTimeMillis(),
                        items = finalItems,
                        usedDeepCatalog = true,
                        correctedQuery = fallbackCorrection
                    )
                    putSearchCache(deepKey, deepEntry)
                    send(
                        GlobalSearchSnapshot(
                            items = finalItems,
                            isRefining = false,
                            usedDeepCatalog = true,
                            correctedQuery = fallbackCorrection
                        )
                    )
                    deepEntry
                }
            }
            newDeferred.complete(entry)
        } catch (t: Throwable) {
            newDeferred.complete(null)
            throw t
        } finally {
            inFlightSearches.remove(stdKey, newDeferred)
        }
    }

    /**
     * Explicit opt-in deeper catalog search querying Cloudflare TMDB and merging with primary hits.
     */
    open fun searchGlobalDeep(query: String): Flow<GlobalSearchSnapshot> = channelFlow {
        val clean = query.trim()
        if (clean.isBlank()) {
            send(GlobalSearchSnapshot(emptyList(), isRefining = false, usedDeepCatalog = true))
            return@channelFlow
        }
        val (stdKey, deepKey) = searchCacheKeys(clean)
        getFreshSearchCache(deepKey)?.let { cached ->
            send(GlobalSearchSnapshot(cached.items, isRefining = false, usedDeepCatalog = true))
            return@channelFlow
        }

        val existingBase = getFreshSearchCache(stdKey)?.items
            ?: deduplicateSearchResults(TmdbBridge.searchLocalCachedCatalogs(clean, limit = 24))
        if (existingBase.isNotEmpty()) {
            send(GlobalSearchSnapshot(existingBase, isRefining = true, usedDeepCatalog = false))
        }

        val tmdbItems = if (!TmdbBridge.isQuotaLimited()) {
            launchTmdbGlobalSearch(clean).await()
        } else emptyList()

        val finalItems = deduplicateSearchResults(tmdbItems + existingBase)
        putSearchCache(
            deepKey,
            CachedSearchEntry(System.currentTimeMillis(), finalItems, usedDeepCatalog = true)
        )
        send(GlobalSearchSnapshot(finalItems, isRefining = false, usedDeepCatalog = true))
    }

    /**
     * Queries only the cached search entries and primary catalog addon without invoking Cloudflare.
     */
    open suspend fun searchPrimaryAddonOnly(query: String): List<MediaItem> = withContext(Dispatchers.IO) {
        val clean = query.trim()
        if (clean.isBlank()) return@withContext emptyList()
        val (stdKey, deepKey) = searchCacheKeys(clean)
        (getFreshSearchCache(deepKey) ?: getFreshSearchCache(stdKey))?.let { return@withContext it.items }

        val result = CatalogMetadataMediator.searchPrimaryAddon(clean, getEnabledAddonsSnapshot(), addonHttpGet)
        if (result.succeeded && result.items.isNotEmpty()) {
            val deduped = deduplicateSearchResults(result.items)
            putSearchCache(
                stdKey,
                CachedSearchEntry(System.currentTimeMillis(), deduped, usedDeepCatalog = false)
            )
            deduped
        } else {
            emptyList()
        }
    }

    /**
     * Resolves misspelled or space-collapsed queries ("breakingbad", "braking bad", "avngers")
     * with ZERO Cloudflare Worker calls by consulting IMDb's public suggestion CDN and re-querying
     * the primary catalog addon with the canonical corrected title.
     */
    private suspend fun enrichTypoSearchZeroCloudflare(
        cleanQuery: String,
        localHits: List<MediaItem>,
        primaryResult: PrimaryAddonSearchResult,
        secondaryItems: List<MediaItem>,
        enabledAddons: List<ManagedAddon>,
        onIntermediate: (suspend (List<MediaItem>, String?) -> Unit)? = null
    ): Pair<List<MediaItem>, String?> {
        val baseMerged = deduplicateSearchResults(localHits + primaryResult.items + secondaryItems)
        val hasStrongPrimaryMatch = primaryResult.items.any {
            com.netvio.core.util.FuzzySearchMatcher.matchTier(it.title, cleanQuery) >= 2
        }
        if (!primaryResult.succeeded || cleanQuery.length < 3 || (primaryResult.items.isNotEmpty() && hasStrongPrimaryMatch)) {
            return baseMerged to null
        }

        val imdbSuggestion = ImdbSuggestionClient.suggest(cleanQuery, suggestionHttpGet)
        if (imdbSuggestion.items.isEmpty() && imdbSuggestion.suggestedQuery.isNullOrBlank()) {
            return baseMerged to null
        }

        val suggested = imdbSuggestion.suggestedQuery
        if (imdbSuggestion.items.isNotEmpty() && onIntermediate != null && !suggested.isNullOrBlank()) {
            val preview = deduplicateSearchResults(localHits + imdbSuggestion.items + primaryResult.items + secondaryItems)
            onIntermediate(preview, suggested)
        }

        val correctedPrimaryItems = if (!suggested.isNullOrBlank() && !CatalogMetadataMediator.isPrimaryCircuitOpen()) {
            CatalogMetadataMediator.searchPrimaryAddon(suggested, enabledAddons, addonHttpGet).items
        } else {
            emptyList()
        }

        val merged = deduplicateSearchResults(
            localHits + correctedPrimaryItems + imdbSuggestion.items + primaryResult.items + secondaryItems
        )
        val effectiveCorrection = suggested?.takeIf { merged.isNotEmpty() }
        return merged to effectiveCorrection
    }

    private fun searchCacheKeys(cleanQuery: String): Pair<String, String> {
        val norm = normalizeSearchTitle(cleanQuery)
        val localeSegment = "${CatalogMetadataMediator.activeLanguageTag}:${CatalogMetadataMediator.activeRegionCode}"
        return "std:$localeSegment:$norm" to "deep:$localeSegment:$norm"
    }

    private fun getFreshSearchCache(key: String): CachedSearchEntry? {
        val entry = searchCache[key] ?: return null
        if (System.currentTimeMillis() - entry.timestampMs > SEARCH_CACHE_TTL_MS) {
            searchCache.remove(key, entry)
            return null
        }
        return entry
    }

    private fun putSearchCache(key: String, entry: CachedSearchEntry) {
        synchronized(searchCacheLock) {
            val now = System.currentTimeMillis()
            if (searchCache.size >= MAX_SEARCH_CACHE_ENTRIES) {
                val iter = searchCache.entries.iterator()
                var oldestKey: String? = null
                var oldestTs = Long.MAX_VALUE
                while (iter.hasNext()) {
                    val curr = iter.next()
                    if (now - curr.value.timestampMs > SEARCH_CACHE_TTL_MS) {
                        iter.remove()
                    } else if (curr.value.timestampMs < oldestTs) {
                        oldestTs = curr.value.timestampMs
                        oldestKey = curr.key
                    }
                }
                if (searchCache.size >= MAX_SEARCH_CACHE_ENTRIES && oldestKey != null) {
                    searchCache.remove(oldestKey)
                }
            }
            searchCache[key] = entry
        }
    }

    private fun getEnabledAddonsSnapshot(): List<ManagedAddon> =
        enabledAddonsOverrideForTesting?.filter { it.enabled && it.manifest != null }
            ?: com.netvio.core.addons.AddonRepository.getInstanceOrNull()
            ?.uiState?.value?.addons
            ?.filter { it.enabled && it.manifest != null }
            .orEmpty()

    private suspend fun executeMediatorHttpGet(client: OkHttpClient, url: String): AddonHttpResult =
        suspendCancellableCoroutine { cont ->
            val request = try {
                Request.Builder()
                    .url(url)
                    .header("User-Agent", TmdbBridge.DEFAULT_USER_AGENT)
                    .build()
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(AddonHttpResult(0, ""))
                return@suspendCancellableCoroutine
            }
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(AddonHttpResult(0, ""))
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        val bodyStr = try {
                            resp.body?.string().orEmpty()
                        } catch (_: Exception) {
                            ""
                        }
                        if (cont.isActive) {
                            cont.resume(AddonHttpResult(resp.code, bodyStr))
                        }
                    }
                }
            })
        }

    private fun CoroutineScope.launchTmdbGlobalSearch(query: String): Deferred<List<MediaItem>> =
        async(Dispatchers.IO) {
            try {
                withTimeoutOrNull(GLOBAL_TMDB_SEARCH_TIMEOUT_MS) {
                    TmdbBridge.searchMulti(metadataClientFactory(), query)
                } ?: emptyList()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                emptyList()
            }
        }

    private fun CoroutineScope.launchSecondaryGlobalSearches(
        query: String
    ): Deferred<List<MediaItem>> =
        async(Dispatchers.IO) {
            val cs3Deferred = async(Dispatchers.IO) {
                searchGate.withPermit {
                    try {
                        withTimeoutOrNull(GLOBAL_CS3_SEARCH_TIMEOUT_MS) {
                            Cs3Manager.searchAll(query).map { it.toMediaItem() }
                        } ?: emptyList()
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        emptyList()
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
                            val response = com.netvio.core.network.httpRequestRaw("GET", url, emptyMap(), "", followRedirects = true)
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

            stremioDeferreds.awaitAll().flatten() + cs3Deferred.await()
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
        val knownPrefixes = listOf("tmdb:", "imdb:", "mal:", "jikan:", "kitsu:", "anilist:", "tmdb/", "cs3:", "cs3ep:")
        if (knownPrefixes.any { clean.startsWith(it, ignoreCase = true) }) return false
        return true
    }

    /**
     * Resolves a ClearLogo URL using strictly zero Cloudflare Worker calls:
     * in-memory caches first, then free primary addon metadata (24h cached).
     */
    suspend fun resolveLogoUrlZeroCloudflare(mediaId: String, isTv: Boolean): String? = withContext(Dispatchers.IO) {
        if (mediaId.isBlank()) return@withContext null
        TmdbBridge.getCachedLogo(mediaId, isTv)?.takeIf { it.isNotBlank() }?.let { return@withContext it }
        CatalogMetadataMediator.getCachedLogoUrl(mediaId)?.takeIf { it.isNotBlank() }?.let { return@withContext it }
        CatalogMetadataMediator.fetchPrimaryAddonMeta(
            baseId = mediaId,
            isTv = isTv,
            enabledAddons = getEnabledAddonsSnapshot(),
            httpGet = addonHttpGet
        )?.logoUrl?.takeIf { it.isNotBlank() }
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
        fallbackPosterUrl: String? = null,
        preferredSeason: Int? = null
    ): MediaDetail = withContext(Dispatchers.IO) {
        // CS3 items carry their origin in the id; load straight from the
        // owning plugin instead of probing addons/TMDB with a foreign id.
        parseCs3MediaId(mediaItem.id)?.let { ref ->
            val detail = try {
                Cs3Manager.load(ref.pluginId, ref.providerName, ref.url)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                null
            }
            if (detail != null) {
                return@withContext detail.toMediaDetail(mediaItem.id, ref.pluginId, ref.providerName)
            }
            return@withContext MediaDetail(
                id = mediaItem.id,
                title = mediaItem.title.ifBlank { fallbackTitle ?: "Media Details" },
                url = ref.url,
                posterUrl = mediaItem.posterUrl ?: fallbackPosterUrl,
                backdropUrl = mediaItem.backdropUrl ?: mediaItem.posterUrl ?: fallbackPosterUrl,
                type = mediaItem.type,
                year = mediaItem.year,
                synopsis = "No synopsis available.",
                provider = ref.providerName
            )
        }
        val targetName = providerName ?: mediaItem.provider
        val cleanId = mediaItem.id.removePrefix("tmdb:").removePrefix("tmdb/").trim()
        val baseId = cleanId.substringBefore(':').trim()

        val rawTypeFromUrl = if (mediaItem.url.startsWith("stremio_type:")) {
            mediaItem.url.removePrefix("stremio_type:").trim()
        } else null

        val addonRepo = com.netvio.core.addons.AddonRepository.getInstanceOrNull()
        val allAddons = enabledAddonsOverrideForTesting ?: addonRepo?.uiState?.value?.addons.orEmpty()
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
            mediaItem.provider?.contains("catalog", ignoreCase = true) == true ||
            mediaItem.provider?.contains("stremio", ignoreCase = true) == true

        // Step 1: Direct Addon meta First (zero-overlap with Cloudflare) —
        // skipped for pure TMDB items. A numeric TMDB id is not a Stremio id,
        // so probing every addon with it just fails (404, or up to its 10s
        // timeout if the addon is slow) before the TMDB fetch that actually
        // resolves it even starts. The primary-addon mediator path in Step 2
        // below still runs for pure TMDB ids, and the TMDB fallback still
        // runs if that fails.
        val isPureTmdbId = baseId.isNotEmpty() && baseId.all { it.isDigit() } &&
            targetName.equals("tmdb", ignoreCase = true)
        var attemptedPrimaryAddonMeta = false
        if (!isPureTmdbId && metaSupportingAddons.isNotEmpty()) {
            for ((addon, metaType) in metaSupportingAddons) {
                val metaUrl = com.netvio.core.addons.buildAddonResourceUrl(
                    manifestUrl = addon.manifestUrl,
                    resource = "meta",
                    type = metaType,
                    id = mediaItem.id
                )
                val response = runCatching {
                    com.netvio.core.network.httpRequestRaw("GET", metaUrl, emptyMap(), "", followRedirects = true)
                }.getOrNull()

                val parsed = if (response != null && response.status in 200..299 && response.body.isNotBlank()) {
                    runCatching {
                        com.netvio.core.addons.AddonMetaParser.parseMeta(
                            payload = response.body,
                            addonName = addon.displayTitle
                        )
                    }.getOrNull()
                } else null

                if (parsed != null) {
                    val effectiveImdb = parsed.imdbId?.takeIf { it.startsWith("tt") }
                        ?: baseId.takeIf { it.startsWith("tt") }
                    val preservedId = if (baseId.all { it.isDigit() } && baseId.isNotEmpty()) {
                        baseId
                    } else {
                        parsed.id
                    }
                    var detail = parsed.copy(id = preservedId, imdbId = effectiveImdb ?: parsed.imdbId)

                    if (mediaItem.type != MediaType.LIVE_TV) {
                        val isTv = detail.type == MediaType.TV_SERIES || detail.type == MediaType.ANIME
                        val localCacheKey = effectiveImdb ?: preservedId.takeIf { it.all { c -> c.isDigit() } }
                        val cached = if (localCacheKey != null) {
                            runCatching { TmdbBridge.loadCachedEnrichedDetails(localCacheKey, isTv) }.getOrNull()
                        } else null

                        if (cached != null) {
                            detail = mergeAddonWithEnriched(detail, cached)
                        }

                        val needsTmdbSupplement = (detail.posterUrl.isNullOrBlank() && detail.backdropUrl.isNullOrBlank()) ||
                            detail.synopsis.isNullOrBlank() ||
                            (isTv && detail.episodes.isEmpty())

                        if (needsTmdbSupplement && cached == null && !effectiveImdb.isNullOrBlank() && !TmdbBridge.isQuotaLimited()) {
                            runCatching {
                                val client = metadataClientFactory()
                                val tmdbId = TmdbBridge.findTmdbIdByImdb(client, effectiveImdb, isTv) ?: effectiveImdb
                                TmdbBridge.fetchEnrichedDetails(client, tmdbId, isTv, "tmdb")
                            }.getOrNull()?.let { enriched ->
                                detail = mergeAddonWithEnriched(detail, enriched)
                            }
                        }
                    }
                    return@withContext detail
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

        // Step 2: Zero-network cache -> Primary Addon -> Sequential Cloudflare Failover
        val isTmdbTarget = targetName.equals("tmdb", ignoreCase = true) ||
            mediaItem.provider.equals("tmdb", ignoreCase = true) ||
            baseId.startsWith("tt") ||
            isStremioAddon ||
            (baseId.all { it.isDigit() } && baseId.isNotEmpty() && (targetName.isNullOrBlank() || targetName.equals("No Provider", ignoreCase = true)))

        if (isTmdbTarget) {
            val isTv = mediaItem.type == MediaType.TV_SERIES || mediaItem.type == MediaType.ANIME

            // 1) Zero-network local disk/memory cache check first
            val cachedEnriched = TmdbBridge.loadCachedEnrichedDetails(baseId, isTv)
            if (cachedEnriched != null) {
                val safeCachedId = cachedEnriched.tmdbId.ifBlank { baseId }
                val targetSeason = preferredSeason?.takeIf { it in cachedEnriched.seasonNumbers }
                    ?: if (1 in cachedEnriched.seasonNumbers) 1 else cachedEnriched.seasonNumbers.firstOrNull()
                val seasonsSatisfied = !isTv || targetSeason == null || TmdbBridge.getCachedSeason(safeCachedId, targetSeason) != null
                if (seasonsSatisfied) {
                    return@withContext buildEnrichedMediaDetail(
                        enriched = cachedEnriched,
                        safeTmdbId = safeCachedId,
                        mediaItem = mediaItem,
                        isTv = isTv,
                        seasonsMap = emptyMap()
                    )
                }
            }

            // 2) Primary Addon Meta BEFORE any Cloudflare Worker call
            val primaryDetail = if (!attemptedPrimaryAddonMeta) {
                attemptedPrimaryAddonMeta = true
                CatalogMetadataMediator.fetchPrimaryAddonMeta(
                    baseId = baseId,
                    isTv = isTv,
                    enabledAddons = enabledAddons,
                    httpGet = addonHttpGet
                )
            } else null
            if (primaryDetail != null) {
                val localCacheKey = primaryDetail.imdbId?.takeIf { it.startsWith("tt") }
                    ?: primaryDetail.id.takeIf { it.all { c -> c.isDigit() } }
                val cachedSupp = if (localCacheKey != null) {
                    runCatching { TmdbBridge.loadCachedEnrichedDetails(localCacheKey, isTv) }.getOrNull()
                } else null
                val readyDetail = if (cachedSupp != null) mergeAddonWithEnriched(primaryDetail, cachedSupp) else primaryDetail
                return@withContext readyDetail
            }

            // 3) Sequential Cloudflare failover ONLY when primary addon failed / incomplete
            val metadataClient = metadataClientFactory()
            val resolvedTmdbId = if (baseId.startsWith("tt")) {
                TmdbBridge.findTmdbIdByImdb(
                    client = metadataClient,
                    imdbId = baseId,
                    isTv = isTv
                ) ?: baseId
            } else {
                baseId
            }

            val enriched = TmdbBridge.fetchEnrichedDetails(
                client = metadataClient,
                tmdbId = resolvedTmdbId,
                isTv = isTv,
                providerName = "tmdb"
            )

            if (enriched == null && baseId.startsWith("tt")) {
                val addonType = if (isTv) "series" else "movie"
                val cinemetaUrl = "https://v3-cinemeta.strem.io/meta/$addonType/$baseId.json"
                val cinemetaResp = runCatching {
                    com.netvio.core.network.httpRequestRaw("GET", cinemetaUrl, emptyMap(), "", followRedirects = true)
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
                val targetSeason = if (isTv) {
                    preferredSeason?.takeIf { it in enriched.seasonNumbers }
                        ?: if (1 in enriched.seasonNumbers) 1 else enriched.seasonNumbers.firstOrNull()
                } else null
                val seasonsMap = if (isTv && targetSeason != null) {
                    TmdbBridge.fetchTmdbSeasons(
                        client = metadataClient,
                        tmdbId = safeTmdbId,
                        seasons = listOf(targetSeason)
                    )
                } else emptyMap()

                return@withContext buildEnrichedMediaDetail(
                    enriched = enriched,
                    safeTmdbId = safeTmdbId,
                    mediaItem = mediaItem,
                    isTv = isTv,
                    seasonsMap = seasonsMap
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
        val rawDetail = MediaDetail(
            id = mediaItem.id,
            title = mediaItem.title.ifBlank { fallbackTitle ?: "Media Details" },
            url = mediaItem.url,
            posterUrl = mediaItem.posterUrl ?: fallbackPosterUrl,
            backdropUrl = mediaItem.backdropUrl ?: mediaItem.posterUrl ?: fallbackPosterUrl,
            type = mediaItem.type,
            year = mediaItem.year,
            synopsis = null,
            provider = targetName ?: mediaItem.provider
        )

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

                val metadataClient = metadataClientFactory()
                var tmdbId = if (rawBaseId.all { it.isDigit() } && rawBaseId.isNotEmpty()) {
                    rawBaseId
                } else if (mediaBaseId.all { it.isDigit() } && mediaBaseId.isNotEmpty()) {
                    mediaBaseId
                } else if (rawBaseId.startsWith("tt")) {
                    TmdbBridge.findTmdbIdByImdb(metadataClient, rawBaseId, isTv)
                } else if (mediaBaseId.startsWith("tt")) {
                    TmdbBridge.findTmdbIdByImdb(metadataClient, mediaBaseId, isTv)
                } else {
                    TmdbBridge.searchTmdbId(
                        client = metadataClient,
                        title = cleanTitle,
                        year = year,
                        isTv = isTv
                    )
                }

                var enriched = if (!tmdbId.isNullOrBlank()) {
                    TmdbBridge.fetchEnrichedDetails(
                        client = metadataClient,
                        tmdbId = tmdbId,
                        isTv = isTv,
                        providerName = targetName ?: "unknown"
                    )
                } else null

                // If numeric ID lookup failed to enrich (e.g. provider ID was internal digits, not a valid TMDB ID),
                // fall back to searchTmdbId by title and year!
                if (enriched == null) {
                    val searchedId = TmdbBridge.searchTmdbId(
                        client = metadataClient,
                        title = cleanTitle,
                        year = year,
                        isTv = isTv
                    )
                    if (!searchedId.isNullOrBlank() && searchedId != tmdbId) {
                        tmdbId = searchedId
                        enriched = TmdbBridge.fetchEnrichedDetails(
                            client = metadataClient,
                            tmdbId = searchedId,
                            isTv = isTv,
                            providerName = targetName ?: "unknown"
                        )
                    }
                }

                if (enriched != null) {
                    val safeTmdbId = enriched.tmdbId.ifBlank { tmdbId ?: rawDetail.id }
                    // Bridge episodes with TMDB metadata & thumbnails (lazy single-season fetch + placeholders)
                    val episodes: List<EpisodeItem> = if (isTv && enriched.seasonNumbers.isNotEmpty()) {
                        try {
                            val targetSeason = preferredSeason?.takeIf { it in enriched.seasonNumbers }
                                ?: if (1 in enriched.seasonNumbers) 1 else enriched.seasonNumbers.firstOrNull()
                            val seasonsMap = if (targetSeason != null) {
                                TmdbBridge.fetchTmdbSeasons(
                                    client = metadataClient,
                                    tmdbId = safeTmdbId,
                                    seasons = listOf(targetSeason)
                                )
                            } else emptyMap()
                            if (rawDetail.episodes.size > 1 && rawDetail.episodes.any { it.episodeNumber > 1 }) {
                                // Enrich existing scraped episodes whose season is fetched or cached
                                rawDetail.episodes.map { ep ->
                                    val epMap = seasonsMap[ep.seasonNumber]
                                        ?: TmdbBridge.getCachedSeason(safeTmdbId, ep.seasonNumber)
                                    val epDetail = epMap?.get(ep.episodeNumber)
                                    if (epDetail != null) {
                                        ep.copy(
                                            title = epDetail.name.ifBlank { ep.title },
                                            thumbnail = epDetail.stillUrl ?: ep.thumbnail ?: enriched.backdropUrl,
                                            description = epDetail.overview ?: ep.description ?: enriched.synopsis,
                                            duration = epDetail.duration ?: ep.duration,
                                            rating = ep.rating ?: epDetail.rating
                                        )
                                    } else {
                                        ep
                                    }
                                }
                            } else {
                                // Scraped page had only batch pack or single dummy ep; populate full episodic list from TMDB
                                val baseData = rawDetail.episodes.firstOrNull()?.data ?: rawDetail.url.ifBlank { rawDetail.id }
                                val generated = mutableListOf<EpisodeItem>()
                                for (sNum in enriched.seasonNumbers.sorted()) {
                                    val seasonEpisodes = seasonsMap[sNum] ?: TmdbBridge.getCachedSeason(safeTmdbId, sNum)
                                    if (!seasonEpisodes.isNullOrEmpty()) {
                                        for ((eNum, epDetail) in seasonEpisodes.entries.sortedBy { it.key }) {
                                            generated.add(
                                                EpisodeItem(
                                                    id = "${rawDetail.id}_${sNum}_$eNum",
                                                    title = epDetail.name.ifBlank { "Episode $eNum" },
                                                    seasonNumber = sNum,
                                                    episodeNumber = eNum,
                                                    data = "$baseData?season=$sNum&episode=$eNum",
                                                    thumbnail = epDetail.stillUrl ?: enriched.backdropUrl,
                                                    description = epDetail.overview ?: enriched.synopsis,
                                                    duration = epDetail.duration,
                                                    rating = epDetail.rating
                                                )
                                            )
                                        }
                                    } else {
                                        val epCount = (enriched.seasonEpisodeCounts[sNum] ?: 1).coerceAtLeast(1)
                                        for (eNum in 1..epCount) {
                                            generated.add(
                                                EpisodeItem(
                                                    id = "${rawDetail.id}_${sNum}_$eNum",
                                                    title = "Episode $eNum",
                                                    seasonNumber = sNum,
                                                    episodeNumber = eNum,
                                                    data = "$baseData?season=$sNum&episode=$eNum",
                                                    thumbnail = enriched.backdropUrl,
                                                    description = null,
                                                    duration = null
                                                )
                                            )
                                        }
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
        fallbackPosterUrl: String? = null,
        preferredSeason: Int? = null
    ): MediaDetail {
        val dummy = MediaItem(
            id = mediaId,
            title = fallbackTitle.orEmpty(),
            url = "stremio_type:${if (type == MediaType.LIVE_TV) "tv" else if (type == MediaType.TV_SERIES) "series" else "movie"}",
            posterUrl = fallbackPosterUrl,
            type = type,
            provider = providerName
        )
        return getDetails(dummy, providerName, fallbackTitle, fallbackPosterUrl, preferredSeason)
    }

    /**
     * Checks whether [seasonNumber] for [detail] already has real episode metadata cached or populated.
     */
    fun isSeasonLoaded(detail: MediaDetail, seasonNumber: Int): Boolean {
        val cleanId = detail.id.trim().removePrefix("tmdb:").removePrefix("tmdb/").substringBefore(':').substringBefore('/').trim()
        val resolvedCachedId = if (cleanId.isNotEmpty() && cleanId.all { it.isDigit() }) {
            cleanId
        } else {
            detail.imdbId?.let { TmdbBridge.getCachedEnrichedDetails(it, isTv = true)?.tmdbId } ?: cleanId
        }
        if (TmdbBridge.getCachedSeason(resolvedCachedId, seasonNumber) != null ||
            TmdbBridge.getCachedSeason(cleanId, seasonNumber) != null
        ) {
            return true
        }
        val seasonEps = detail.episodes.filter { it.seasonNumber == seasonNumber }
        if (seasonEps.isEmpty()) return false

        // Episodes delivered by primary/Stremio catalog addons (e.g. Cinemeta) arrive with
        // their full meta.videos payload already attached. Don't burn a duplicate Cloudflare TMDB
        // season call just because foreign/upcoming episodes are titled "Episode 1" with no overview.
        val isAddonDelivered = !detail.provider.isNullOrBlank() &&
            !detail.provider.equals("tmdb", ignoreCase = true)
        if (isAddonDelivered && seasonEps.any { ep ->
                !ep.rating.isNullOrBlank() ||
                    !ep.duration.isNullOrBlank() ||
                    !ep.description.isNullOrBlank() ||
                    (!ep.thumbnail.isNullOrBlank() && ep.thumbnail != detail.backdropUrl) ||
                    (ep.title.isNotBlank() && ep.title != "Episode ${ep.episodeNumber}")
            }
        ) {
            return true
        }

        return seasonEps.any { ep ->
            !ep.description.isNullOrBlank() ||
                !ep.rating.isNullOrBlank() ||
                !ep.duration.isNullOrBlank() ||
                (ep.title.isNotBlank() && ep.title != "Episode ${ep.episodeNumber}")
        }
    }

    /**
     * Lazily fetches TMDB episode metadata for [seasonNumber] and merges it into [detail].
     */
    suspend fun loadSeasonEpisodes(
        detail: MediaDetail,
        seasonNumber: Int
    ): MediaDetail = withContext(Dispatchers.IO) {
        if (seasonNumber <= 0) return@withContext detail
        if (detail.type != MediaType.TV_SERIES && detail.type != MediaType.ANIME) return@withContext detail

        val metadataClient = metadataClientFactory()
        val cleanId = detail.id.trim().removePrefix("tmdb:").removePrefix("tmdb/").substringBefore(':').substringBefore('/').trim()
        val numericTmdbId = if (cleanId.isNotEmpty() && cleanId.all { it.isDigit() }) {
            cleanId
        } else {
            val imdbCandidate = detail.imdbId?.trim()?.takeIf { it.startsWith("tt") }
                ?: cleanId.takeIf { it.startsWith("tt") }
            if (!imdbCandidate.isNullOrBlank()) {
                TmdbBridge.getCachedEnrichedDetails(imdbCandidate, isTv = true)?.tmdbId
                    ?.takeIf { it.isNotBlank() && it.all { c -> c.isDigit() } }
                    ?: if (!TmdbBridge.isQuotaLimited()) {
                        TmdbBridge.findTmdbIdByImdb(metadataClient, imdbCandidate, isTv = true)
                    } else null
            } else null
        }

        if (numericTmdbId.isNullOrBlank()) return@withContext detail

        val seasonsMap = TmdbBridge.fetchTmdbSeasons(metadataClient, numericTmdbId, listOf(seasonNumber))
        val epMap = seasonsMap[seasonNumber] ?: return@withContext detail
        if (epMap.isEmpty()) return@withContext detail

        val existingForSeason = detail.episodes.filter { it.seasonNumber == seasonNumber }
        val updatedEpisodes = if (existingForSeason.isNotEmpty()) {
            val existingEpNums = existingForSeason.map { it.episodeNumber }.toSet()
            val mapped = detail.episodes.map { ep ->
                if (ep.seasonNumber == seasonNumber) {
                    val epDetail = epMap[ep.episodeNumber]
                    if (epDetail != null) {
                        ep.copy(
                            title = epDetail.name.ifBlank { ep.title },
                            thumbnail = epDetail.stillUrl ?: ep.thumbnail,
                            description = epDetail.overview ?: ep.description,
                            duration = epDetail.duration ?: ep.duration,
                            rating = ep.rating ?: epDetail.rating
                        )
                    } else {
                        ep
                    }
                } else {
                    ep
                }
            }
            val extra = epMap.entries
                .filter { it.key !in existingEpNums }
                .sortedBy { it.key }
                .map { (eNum, epDetail) ->
                    EpisodeItem(
                        id = "$numericTmdbId:$seasonNumber:$eNum",
                        title = epDetail.name.ifBlank { "Episode $eNum" },
                        seasonNumber = seasonNumber,
                        episodeNumber = eNum,
                        data = "$numericTmdbId:$seasonNumber:$eNum",
                        thumbnail = epDetail.stillUrl ?: detail.backdropUrl,
                        description = epDetail.overview,
                        duration = epDetail.duration,
                        rating = epDetail.rating
                    )
                }
            mapped + extra
        } else {
            val generated = epMap.entries
                .sortedBy { it.key }
                .map { (eNum, epDetail) ->
                    EpisodeItem(
                        id = "$numericTmdbId:$seasonNumber:$eNum",
                        title = epDetail.name.ifBlank { "Episode $eNum" },
                        seasonNumber = seasonNumber,
                        episodeNumber = eNum,
                        data = "$numericTmdbId:$seasonNumber:$eNum",
                        thumbnail = epDetail.stillUrl ?: detail.backdropUrl,
                        description = epDetail.overview,
                        duration = epDetail.duration,
                        rating = epDetail.rating
                    )
                }
            detail.episodes + generated
        }

        detail.copy(
            episodes = updatedEpisodes.sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
        )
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
        try {
            parseCs3MediaId(mediaId)?.let { ref ->
                val detail = Cs3Manager.load(ref.pluginId, ref.providerName, ref.url)
                return@withContext detail?.cast.orEmpty().mapIndexed { index, actor ->
                    CastMember(id = "cs3_cast_$index", name = actor)
                }
            }
            val isTv = type == MediaType.TV_SERIES || type == MediaType.ANIME
            val cleanId = mediaId.removePrefix("tmdb:").removePrefix("tmdb/").trim()
            val baseId = cleanId.substringBefore(':').trim()
            val tmdbId = when {
                baseId.all { it.isDigit() } && baseId.isNotEmpty() -> baseId
                baseId.startsWith("tt") -> TmdbBridge.findTmdbIdByImdb(metadataClientFactory(), baseId, isTv)
                !imdbId.isNullOrBlank() && imdbId.startsWith("tt") ->
                    TmdbBridge.findTmdbIdByImdb(metadataClientFactory(), imdbId, isTv)
                else -> null
            }
            if (tmdbId.isNullOrBlank()) {
                emptyList()
            } else {
                TmdbBridge.fetchEnrichedDetails(
                    metadataClientFactory(), tmdbId, isTv, providerName ?: "tmdb"
                )?.cast ?: emptyList()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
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
        StreamResult(streams.distinctBy { it.url to it.fileIdx }, subtitles.distinctBy { it.url })
    }

    /**
     * Progressively streams resolved stream sources, subtitles, and server status events for an episode.
     * Concurrently queries all enabled CS3 providers and Stremio addons via unified StreamsRepository.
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

        val (mediaId, season, episode) = if (isLiveTvType || cleanData.startsWith("cs3:")) {
            // A cs3: media id is self-contained; its encoded segments must
            // never be misread as a trailing season/episode pair.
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

        // Delegate to unified StreamsRepository for concurrency limiting, type filtering & caching.
        // Capture the request token first: the repository state is shared,
        // so a concurrent load for another title must not leak its streams
        // (or its finished state) into this flow.
        val expectedToken = com.netvio.core.streams.StreamsRepository.requestToken(
            type = resolvedType,
            videoId = mediaId,
            season = season,
            episode = episode,
            title = title,
            year = year,
            imdbId = imdbId
        )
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
                if (state.requestToken != expectedToken) {
                    // Superseded by another title's load (ours set the
                    // state synchronously above): end this flow instead
                    // of emitting the other title's streams or hanging.
                    return@transformWhile false
                }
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
                        // Same magnet, different fileIdx = different episode
                        // file; dedupe on url alone dropped it.
                        if (seenUrls.add("$url|${stream.fileIdx ?: -1}")) {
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
                                isOfficialProvider = stream.isOfficialProvider,
                                isSequential = stream.isSequential,
                                audioLanguages = stream.audioLanguages,
                                isMultiAudio = stream.isMultiAudio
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
        // CS3 episode/movie payloads resolve directly through loadLinks;
        // anything else goes through the unified stream pipeline.
        val cs3Links = com.netvio.core.streams.StreamsRepository.resolveCs3Links(episodeData)
        if (cs3Links != null) {
            return@withContext cs3Links
                .filter { it.url.isNotBlank() && it.url.startsWith("http") }
                .distinctBy { it.url }
                .map { link ->
                    DownloadOption(
                        title = link.name.ifBlank { providerName ?: "Download" },
                        quality = if (link.quality > 0) "${link.quality}p" else "Auto",
                        size = "",
                        url = link.url,
                        source = link.source.ifBlank { providerName ?: "CS3" },
                        provider = providerName,
                        headers = link.headers + listOfNotNull(
                            link.referer?.takeIf { it.isNotBlank() }?.let { "Referer" to it }
                        ).toMap(),
                        isM3u8 = link.isM3u8
                    )
                }
        }
        getStreamLinks(episodeData, providerName).streams
            .filter { it.url.isNotBlank() && it.url.startsWith("http") }
            .distinctBy { it.url }
            .map { stream ->
                DownloadOption(
                    title = stream.serverName,
                    quality = stream.quality,
                    size = stream.size ?: "",
                    url = stream.url,
                    source = stream.addonName ?: stream.serverName,
                    provider = providerName,
                    headers = stream.headers,
                    isM3u8 = stream.isM3u8,
                    container = stream.container,
                    trackers = stream.trackers
                )
            }
    }

    /**
     * Resolves official studio clear logo URL for a media item.
     */
    suspend fun resolveLogo(mediaItem: MediaItem, providerName: String? = null): String? = withContext(Dispatchers.IO) {
        if (!mediaItem.logoUrl.isNullOrBlank()) return@withContext mediaItem.logoUrl

        // TMDB Bridge
        try {
            val metadataClient = metadataClientFactory()
            val isTv = mediaItem.type == MediaType.TV_SERIES || mediaItem.type == MediaType.ANIME
            val cleanId = mediaItem.id.removePrefix("tmdb:").removePrefix("tmdb/").trim()
            val tmdbId = if (cleanId.all { it.isDigit() } && cleanId.isNotEmpty()) {
                cleanId
            } else if (cleanId.startsWith("tt")) {
                TmdbBridge.findTmdbIdByImdb(metadataClient, cleanId, isTv)
            } else {
                val clean = cleanReleaseTitle(mediaItem.title)
                TmdbBridge.searchTmdbId(metadataClient, clean, mediaItem.year, isTv)
            }
            if (!tmdbId.isNullOrBlank()) {
                val logo = TmdbBridge.resolveLogo(metadataClient, tmdbId, isTv)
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
        var currentItem = mediaItem

        val metadataClient = metadataClientFactory()
        val isTv = currentItem.type == MediaType.TV_SERIES || currentItem.type == MediaType.ANIME
        val cleanId = currentItem.id.removePrefix("tmdb:").removePrefix("tmdb/").trim()
        val tmdbId = if (cleanId.all { it.isDigit() } && cleanId.isNotEmpty()) {
            cleanId
        } else if (cleanId.startsWith("tt")) {
            TmdbBridge.findTmdbIdByImdb(metadataClient, cleanId, isTv)
        } else {
            val clean = cleanReleaseTitle(currentItem.title)
            TmdbBridge.searchTmdbId(metadataClient, clean, currentItem.year, isTv)
        }

        // 1. Enrich metadata & clear logo in a single TMDB call (append_to_response includes images)
        if (!tmdbId.isNullOrBlank()) {
            try {
                val enriched = TmdbBridge.fetchEnrichedDetails(metadataClient, tmdbId, isTv, providerName ?: mediaItem.provider ?: "tmdb")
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

    private fun mergeAddonWithEnriched(
        base: MediaDetail,
        enriched: TmdbBridge.EnrichedMetadata
    ): MediaDetail = base.copy(
        cast = if (base.cast.isNotEmpty()) base.cast else enriched.cast,
        recommendations = base.recommendations,
        trailerUrl = base.trailerUrl ?: enriched.trailerUrl,
        trailers = if (base.trailers.isNotEmpty()) base.trailers else TmdbMediaExtrasClient.resolveTrailers(
            base.copy(trailerUrl = base.trailerUrl ?: enriched.trailerUrl)
        ),
        logoUrl = base.logoUrl ?: enriched.logoUrl,
        genres = if (base.genres.isNotEmpty()) base.genres else enriched.genres,
        directors = if (base.directors.isNotEmpty()) base.directors else enriched.directors,
        contentRating = base.contentRating ?: enriched.contentRating,
        rottenTomatoesRating = base.rottenTomatoesRating ?: enriched.rottenTomatoesRating,
        originalLanguage = base.originalLanguage ?: enriched.originalLanguage
    )

    private fun buildEnrichedMediaDetail(
        enriched: TmdbBridge.EnrichedMetadata,
        safeTmdbId: String,
        mediaItem: MediaItem,
        isTv: Boolean,
        seasonsMap: Map<Int, Map<Int, TmdbBridge.EpisodeDetail>>
    ): MediaDetail {
        val episodes: List<EpisodeItem> = if (isTv) {
            val epList = mutableListOf<EpisodeItem>()
            for (sNum in enriched.seasonNumbers.sorted()) {
                val seasonEpisodes = seasonsMap[sNum] ?: TmdbBridge.getCachedSeason(safeTmdbId, sNum)
                if (!seasonEpisodes.isNullOrEmpty()) {
                    for ((eNum, epDetail) in seasonEpisodes.entries.sortedBy { it.key }) {
                        epList.add(
                            EpisodeItem(
                                id = "$safeTmdbId:$sNum:$eNum",
                                title = epDetail.name.ifBlank { "Episode $eNum" },
                                seasonNumber = sNum,
                                episodeNumber = eNum,
                                data = "$safeTmdbId:$sNum:$eNum",
                                thumbnail = epDetail.stillUrl,
                                description = epDetail.overview,
                                duration = epDetail.duration,
                                rating = epDetail.rating
                            )
                        )
                    }
                } else {
                    val epCount = (enriched.seasonEpisodeCounts[sNum] ?: 1).coerceAtLeast(1)
                    for (eNum in 1..epCount) {
                        epList.add(
                            EpisodeItem(
                                id = "$safeTmdbId:$sNum:$eNum",
                                title = "Episode $eNum",
                                seasonNumber = sNum,
                                episodeNumber = eNum,
                                data = "$safeTmdbId:$sNum:$eNum",
                                thumbnail = enriched.backdropUrl,
                                description = null,
                                duration = null
                            )
                        )
                    }
                }
            }
            epList
        } else emptyList()

        return MediaDetail(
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
            recommendations = emptyList(),
            trailerUrl = enriched.trailerUrl,
            directors = enriched.directors,
            originalLanguage = enriched.originalLanguage
        )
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

    companion object Default : ProviderRepository()
}
