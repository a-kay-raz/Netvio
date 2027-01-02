package com.netvio.ui.home

import android.app.Application
import kotlin.coroutines.coroutineContext
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.transformations
import com.netvio.core.addons.AddonRepository
import com.netvio.core.addons.CatalogMetadataMediator
import com.netvio.core.addons.defaultOnHome
import com.netvio.core.model.CatalogRow
import com.netvio.core.model.MediaItem
import com.netvio.core.model.MediaType
import com.netvio.core.repository.ProviderRepository
import com.netvio.core.util.AppSessionManager
import com.netvio.ui.util.TrimTransparentTransformation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import com.netvio.data.cache.HomeCatalogDiskCache
import com.netvio.data.local.PlaybackHistoryEntity
import com.netvio.data.repository.LibraryRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

import com.netvio.ui.theme.ItemRemovalVisualState
import com.netvio.ui.theme.QuietRecedeMotionTokens
import com.netvio.ui.theme.computeBatchExitStaggers
import com.netvio.ui.theme.computeClearAllExitStaggers
import com.netvio.ui.util.UserError
import com.netvio.ui.util.toUserError
import kotlinx.coroutines.Job

enum class HomeFilterTab(
    val label: String,
    @androidx.annotation.StringRes val labelRes: Int
) {
    ALL("All", com.netvio.R.string.home_tab_all),
    MOVIES("Movies", com.netvio.R.string.home_tab_movies),
    TV_SHOWS("TV Shows", com.netvio.R.string.home_tab_tv_shows),
    ANIME("Anime", com.netvio.R.string.home_tab_anime),
    TRENDING("Trending", com.netvio.R.string.home_tab_trending)
}

sealed interface HomeUiState {
    object Loading : HomeUiState
    data class Success(
        val heroItems: List<MediaItem>,
        val catalogRows: List<CatalogRow>,
        val availableTabs: List<HomeFilterTab> = listOf(HomeFilterTab.ALL),
        val filteredRows: List<CatalogRow> = catalogRows,
        val rowsByTab: Map<HomeFilterTab, List<CatalogRow>> = emptyMap(),
        val heroItemsByTab: Map<HomeFilterTab, List<MediaItem>> = emptyMap()
    ) : HomeUiState
    data class Error(
        val error: UserError = UserError.Unknown,
        val message: String = ""
    ) : HomeUiState
}

class HomeViewModel(
    application: Application,
    private val repository: ProviderRepository
) : AndroidViewModel(application) {

    constructor(application: Application) : this(application, ProviderRepository.Default)

    private val libraryRepository = LibraryRepository.getInstance(application)
    private val topTenRepository = com.netvio.data.repository.TopTenRepository.getInstance(application)
    private val preferencesRepository = com.netvio.data.preferences.PreferencesRepository.getInstance(application)
    private val addonRepository = AddonRepository.getInstance(application)
    private val _pendingRemovalContinueWatchingIds = MutableStateFlow<Set<String>>(emptySet())
    private val _pendingClearContinueWatching = MutableStateFlow(false)
    private val _continueWatchingRemovalStates = MutableStateFlow<Map<String, ItemRemovalVisualState>>(emptyMap())
    val continueWatchingRemovalStates: StateFlow<Map<String, ItemRemovalVisualState>> = _continueWatchingRemovalStates.asStateFlow()

    private val _isContinueWatchingClearing = MutableStateFlow(false)
    val isContinueWatchingClearing: StateFlow<Boolean> = _isContinueWatchingClearing.asStateFlow()

    private val _isContinueWatchingShelfCollapsed = MutableStateFlow(false)
    val isContinueWatchingShelfCollapsed: StateFlow<Boolean> = _isContinueWatchingShelfCollapsed.asStateFlow()

    private val _keepContinueWatchingShelfAlive = MutableStateFlow(false)
    val keepContinueWatchingShelfAlive: StateFlow<Boolean> = _keepContinueWatchingShelfAlive.asStateFlow()

    private var removalTxCounter = 0L
    private val continueWatchingMutationMutex = Mutex()

    val top10Style: StateFlow<com.netvio.data.preferences.Top10Style> = preferencesRepository.top10Style
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), com.netvio.data.preferences.Top10Style.PosterTinted)

    val sectionLabelStyle: StateFlow<com.netvio.data.preferences.SectionLabelStyle> = preferencesRepository.sectionLabelStyle
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), com.netvio.data.preferences.SectionLabelStyle.AccentBar)

    val longPressStyle: StateFlow<com.netvio.ui.longpress.LongPressSheetStyle> = preferencesRepository.longPressStyle
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), com.netvio.ui.longpress.LongPressSheetStyle.GLASS_MENU)

    val mediaReactions: StateFlow<Map<String, String>> = preferencesRepository.mediaReactions
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    fun setMediaReaction(mediaId: String, reaction: com.netvio.ui.longpress.UserReaction) {
        viewModelScope.launch {
            preferencesRepository.setMediaReaction(mediaId, if (reaction == com.netvio.ui.longpress.UserReaction.NONE) null else reaction.id)
        }
    }

    private val _selectedTab = MutableStateFlow(HomeFilterTab.ALL)
    val selectedTab: StateFlow<HomeFilterTab> = _selectedTab.asStateFlow()

    private val _availableStreamingProviders = MutableStateFlow(
        com.netvio.core.model.StreamingProvider.availableProviders()
    )
    val availableStreamingProviders: StateFlow<List<com.netvio.core.model.StreamingProvider>> =
        _availableStreamingProviders.asStateFlow()

    private val _selectedStreamingProvider = MutableStateFlow(com.netvio.core.model.StreamingProvider.ALL)
    val selectedStreamingProvider: StateFlow<com.netvio.core.model.StreamingProvider> =
        _selectedStreamingProvider.asStateFlow()

    private val _isProviderLoading = MutableStateFlow(false)
    val isProviderLoading: StateFlow<Boolean> = _isProviderLoading.asStateFlow()

    private var providerCatalogRows: List<CatalogRow> = emptyList()
    private var providerHeroItems: List<MediaItem> = emptyList()
    private var providerLoadJob: Job? = null
    private var providerLoadGeneration = 0

    @OptIn(ExperimentalCoroutinesApi::class)
    val universalTopTen: StateFlow<List<MediaItem>> =
        _selectedTab.flatMapLatest { tab ->
            when (tab) {
                HomeFilterTab.TRENDING -> topTenRepository.observeTopTen(MediaType.MOVIE)
                    .map { items -> items.filter { isTopTenSafe(it) } }
                HomeFilterTab.TV_SHOWS -> topTenRepository.observeTopTen(MediaType.TV_SERIES)
                    .map { items -> items.filter { isTopTenSafe(it) } }
                HomeFilterTab.ANIME -> topTenRepository.observeTopTen(MediaType.ANIME)
                    .map { items -> items.filter { isTopTenSafe(it) } }
                else -> topTenRepository.observeTopTen(MediaType.MOVIE)
            }
        }.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            emptyList()
        )

    val watchlistItems: StateFlow<List<MediaItem>> =
        libraryRepository.watchlist
            .map { list ->
                list.map { entity ->
                    val type = try {
                        com.netvio.core.model.MediaType.valueOf(entity.mediaType)
                    } catch (_: Exception) {
                        com.netvio.core.model.MediaType.MOVIE
                    }
                    MediaItem(
                        id = entity.mediaId,
                        title = entity.title,
                        url = "",
                        posterUrl = entity.posterUrl,
                        backdropUrl = entity.backdropUrl,
                        type = type,
                        rating = entity.rating?.toString(),
                        year = entity.year
                    )
                }
            }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5000),
                emptyList()
            )

    @OptIn(ExperimentalCoroutinesApi::class)
    val continueWatching: StateFlow<List<PlaybackHistoryEntity>> =
        combine(
            libraryRepository.continueWatching,
            _pendingRemovalContinueWatchingIds,
            _pendingClearContinueWatching
        ) { items, pendingIds, pendingClear ->
            if (pendingClear) {
                emptyList()
            } else {
                items
                    .filter { it.id !in pendingIds }
                    .distinctBy { it.mediaId }
            }
        }.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            emptyList()
        )

    val bookmarkedIds: StateFlow<Set<String>> =
        libraryRepository.watchlist
            .map { list -> list.map { it.mediaId }.toSet() }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5000),
                emptySet()
            )

    val playbackHistoryMap: StateFlow<Map<String, PlaybackHistoryEntity>> =
        combine(
            continueWatching,
            libraryRepository.history
        ) { cwList, histList ->
            val map = mutableMapOf<String, PlaybackHistoryEntity>()
            histList.forEach { item ->
                map.putIfAbsent(item.mediaId, item)
            }
            cwList.forEach { item ->
                map.putIfAbsent(item.mediaId, item)
            }
            map
        }.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            emptyMap()
        )

    val watchlistStatusMap: StateFlow<Map<String, String>> =
        libraryRepository.watchlist
            .map { list -> list.associate { it.mediaId to it.status } }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5000),
                emptyMap()
            )

    fun toggleBookmark(item: MediaItem) {
        viewModelScope.launch {
            libraryRepository.toggleWatchlist(item)
        }
    }

    fun setWatchlistStatus(item: MediaItem, status: String) {
        viewModelScope.launch {
            if (status == "REMOVE") {
                libraryRepository.removeFromWatchlist(item.id)
            } else {
                libraryRepository.setWatchlistStatus(item, status)
            }
        }
    }

    fun removeFromWatchlist(mediaId: String) {
        viewModelScope.launch {
            libraryRepository.removeFromWatchlist(mediaId)
        }
    }

    private val _uiState = MutableStateFlow<HomeUiState>(HomeUiState.Loading)
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private var rawCatalogRows: List<CatalogRow> = emptyList()
    private var rawHeroItems: List<MediaItem> = emptyList()
    private var rawHeroItemsByTab: Map<HomeFilterTab, List<MediaItem>> = emptyMap()
    private var computedTabs: List<HomeFilterTab> = listOf(HomeFilterTab.ALL)
    private var animeCatalogRows: List<CatalogRow> = emptyList()
    private var lastHeroSeed: Long = 0L
    private val resolvedHeroLogoCache = mutableMapOf<String, String>()
    private var animeLoadJob: kotlinx.coroutines.Job? = null
    private var animeLoadGeneration = 0
    // One generation for load + pull-to-refresh: whichever started
    // last wins, and a superseded fetch can no longer emit rows,
    // merge addon/CS3 rails, or clear the refreshing flag.
    private var catalogGeneration = 0
    private var progressiveLoadJob: kotlinx.coroutines.Job? = null
    private val _isAnimeLoading = MutableStateFlow(false)
    val isAnimeLoading: StateFlow<Boolean> = _isAnimeLoading.asStateFlow()

    private fun isTopTenSafe(item: MediaItem): Boolean {
        if ((item.episodeCount ?: 0) > MAX_HERO_EPISODE_COUNT) return false
        if (item.genres.any { it.equals("Soap", ignoreCase = true) }) return false
        if (item.type == MediaType.TV_SERIES &&
            com.netvio.core.util.TmdbBridge.isIndianTvSerial(item)
        ) return false
        return true
    }

    private fun deduplicateCatalogRows(rows: List<CatalogRow>): List<CatalogRow> =
        deduplicateHomeRowHeaders(rows)

    /**
     * Deduplicates items across the first [maxRows] catalog rows among themselves.
     * Subsequent rows (index >= maxRows) are preserved untouched to avoid starving genre rails.
     */
    private fun deduplicateProminentCatalogItems(rows: List<CatalogRow>, maxRows: Int = 3): List<CatalogRow> {
        if (rows.isEmpty()) return rows
        val seenIds = HashSet<String>()
        val seenTitles = HashSet<String>()

        fun normTitle(t: String): String = t.lowercase().filter { it.isLetterOrDigit() }
        fun normId(id: String): String = id.trim().removePrefix("movie_").removePrefix("tv_")

        return rows.mapIndexed { index, row ->
            if (index < maxRows) {
                val uniqueItems = row.items.filter { item ->
                    val cleanId = normId(item.id)
                    val cleanTitle = normTitle(item.title)
                    val isDup = (cleanId.isNotEmpty() && cleanId in seenIds) ||
                            (cleanTitle.isNotEmpty() && cleanTitle in seenTitles)
                    if (!isDup) {
                        if (cleanId.isNotEmpty()) seenIds.add(cleanId)
                        if (cleanTitle.isNotEmpty()) seenTitles.add(cleanTitle)
                        true
                    } else false
                }
                if (uniqueItems.size >= 3) row.copy(items = uniqueItems) else row
            } else {
                row
            }
        }
    }

    private fun buildHeroMap(
        tabs: List<HomeFilterTab>,
        rowsMap: Map<HomeFilterTab, List<CatalogRow>>,
        allHeroes: List<MediaItem> = rawHeroItems
    ): Map<HomeFilterTab, List<MediaItem>> {
        val topTenFallback = universalTopTen.value
        return tabs.associateWith { tab ->
            val baseList = if (tab == HomeFilterTab.ALL && allHeroes.isNotEmpty()) {
                allHeroes.filter { isHeroEligible(it) }.takeIf { it.isNotEmpty() }
                    ?: buildHeroItemsForTab(tab, rowsMap[tab].orEmpty(), topTenFallback, lastHeroSeed)
            } else {
                buildHeroItemsForTab(tab, rowsMap[tab].orEmpty(), topTenFallback, lastHeroSeed)
            }
            baseList.map { item ->
                if (!item.logoUrl.isNullOrBlank()) {
                    item
                } else {
                    val backfilled = resolvedHeroLogoCache[item.id]
                    if (!backfilled.isNullOrBlank()) item.copy(logoUrl = backfilled) else item
                }
            }
        }
    }

    fun selectTab(tab: HomeFilterTab) {
        _selectedTab.value = tab
        updateSuccessState()
        if (tab == HomeFilterTab.ANIME && animeCatalogRows.isEmpty()) {
            loadAnimeCatalogIfNeeded()
        }
    }

    private fun loadAnimeCatalogIfNeeded() {
        if (animeLoadJob?.isActive == true) return
        val generation = ++animeLoadGeneration
        animeLoadJob = viewModelScope.launch {
            _isAnimeLoading.value = true
            try {
                val fetched = repository.getAnimeCatalog()
                if (generation != animeLoadGeneration) return@launch
                if (fetched.isNotEmpty()) {
                    animeCatalogRows = deduplicateCatalogRows(fetched)
                    updateSuccessState()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("HomeViewModel", "Failed to load anime catalog: ${e.message}")
            } finally {
                if (generation == animeLoadGeneration) {
                    _isAnimeLoading.value = false
                }
            }
        }
    }

    private fun activeSourceRows(): List<CatalogRow> =
        if (_selectedStreamingProvider.value != com.netvio.core.model.StreamingProvider.ALL && providerCatalogRows.isNotEmpty()) {
            providerCatalogRows
        } else {
            rawCatalogRows
        }

    private fun activeSourceHeroes(): List<MediaItem> =
        if (_selectedStreamingProvider.value != com.netvio.core.model.StreamingProvider.ALL && providerHeroItems.isNotEmpty()) {
            providerHeroItems
        } else {
            rawHeroItems
        }

    fun selectStreamingProvider(
        provider: com.netvio.core.model.StreamingProvider,
        onError: ((String) -> Unit)? = null
    ) {
        if (provider == _selectedStreamingProvider.value &&
            (provider == com.netvio.core.model.StreamingProvider.ALL || providerCatalogRows.isNotEmpty())
        ) {
            return
        }
        providerLoadJob?.cancel()
        heroLogoBackfillJob?.cancel()
        val providerGeneration = ++providerLoadGeneration

        if (provider == com.netvio.core.model.StreamingProvider.ALL) {
            viewModelScope.launch { preferencesRepository.setSelectedStreamingProviderId(provider.id) }
            _selectedStreamingProvider.value = com.netvio.core.model.StreamingProvider.ALL
            _isProviderLoading.value = false
            providerCatalogRows = emptyList()
            providerHeroItems = emptyList()
            computedTabs = computeHomeTabs(rawCatalogRows)
            if (_selectedTab.value !in computedTabs) _selectedTab.value = HomeFilterTab.ALL
            updateSuccessState()
            return
        }

        // Atomic commit: keep current feed and logo visible while new provider rows load.
        _isProviderLoading.value = true
        providerLoadJob = viewModelScope.launch {
            try {
                val rows = com.netvio.core.util.TmdbHomeDiscoveryClient.fetchProviderHomeRows(
                    provider = provider
                )
                if (rows.isEmpty()) {
                    _isProviderLoading.value = false
                    if (rawCatalogRows.isNotEmpty() && _uiState.value !is HomeUiState.Success) {
                        _selectedStreamingProvider.value = com.netvio.core.model.StreamingProvider.ALL
                        computedTabs = computeHomeTabs(rawCatalogRows)
                        updateSuccessState()
                    }
                    onError?.invoke("Couldn't load ${provider.displayName} right now")
                    return@launch
                }

                val dedupedRows = deduplicateCatalogRows(rows).map { row ->
                    row.copy(items = row.items.map { hydrateCachedLogo(it) })
                }

                val heroCandidates = dedupedRows
                    .flatMap { it.items }
                    .distinctBy { it.id.trim().removePrefix("tmdb:").removePrefix("tmdb/").lowercase(java.util.Locale.US) }
                    .filter { isHeroEligible(it) }
                    .take(12)

                val skipRemoteLogos = com.netvio.core.util.TmdbBridge.isQuotaLimited() ||
                    _uiState.value !is HomeUiState.Success
                val resolvedCandidates = if (skipRemoteLogos) {
                    heroCandidates.sortedByDescending { !it.logoUrl.isNullOrBlank() }.take(6)
                } else {
                    val alreadyHasLogo = heroCandidates.filter { !it.logoUrl.isNullOrBlank() }
                    val needsLogo = heroCandidates.filter { it.logoUrl.isNullOrBlank() }.take((6 - alreadyHasLogo.size).coerceAtLeast(0))
                    val fetchedMissing = coroutineScope {
                        needsLogo.map { item ->
                            async(Dispatchers.IO) {
                                try {
                                    withTimeoutOrNull(1800L) {
                                        repository.resolveHeroItem(item)
                                    } ?: item
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (_: Throwable) {
                                    item
                                }
                            }
                        }.awaitAll()
                    }
                    alreadyHasLogo + fetchedMissing
                }

                val withLogos = resolvedCandidates.filter { !it.logoUrl.isNullOrBlank() }
                val finalHeroes = if (withLogos.size >= 4) {
                    withLogos.take(6)
                } else {
                    (withLogos + resolvedCandidates.filter { it.logoUrl.isNullOrBlank() }).take(6)
                }
                val newLogosById = finalHeroes
                    .mapNotNull { h -> h.logoUrl?.takeIf { it.isNotBlank() }?.let { h.id to it } }
                    .toMap()
                resolvedHeroLogoCache.putAll(newLogosById)

                if (providerGeneration != providerLoadGeneration) return@launch
                providerCatalogRows = dedupedRows.map { row ->
                    row.copy(items = row.items.map { item ->
                        val resolved = newLogosById[item.id]
                        if (item.logoUrl.isNullOrBlank() && !resolved.isNullOrBlank()) {
                            item.copy(logoUrl = resolved)
                        } else {
                            item
                        }
                    })
                }
                providerHeroItems = finalHeroes
                preferencesRepository.setSelectedStreamingProviderId(provider.id)
                _selectedStreamingProvider.value = provider
                computedTabs = computeHomeTabs(providerCatalogRows)
                if (_selectedTab.value !in computedTabs) _selectedTab.value = HomeFilterTab.ALL
                _isProviderLoading.value = false
                updateSuccessState()
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Only the current load owns the loading flag; a
                // superseded load must not clear its successor's.
                if (providerGeneration == providerLoadGeneration) {
                    _isProviderLoading.value = false
                }
                throw e
            } catch (e: Exception) {
                android.util.Log.w("HomeViewModel", "Failed to load provider ${provider.id}: ${e.message}")
                _isProviderLoading.value = false
                onError?.invoke("Couldn't load ${provider.displayName} right now")
            }
        }
    }

    private fun hydrateCachedLogo(item: MediaItem): MediaItem {
        if (!item.logoUrl.isNullOrBlank()) return item
        val isTv = item.type == MediaType.TV_SERIES || item.type == MediaType.ANIME
        val cachedLogo = resolvedHeroLogoCache[item.id]
            ?: com.netvio.core.util.TmdbBridge.getCachedLogo(item.id, isTv)
            ?: CatalogMetadataMediator.getCachedLogoUrl(item.id)
        return if (!cachedLogo.isNullOrBlank()) item.copy(logoUrl = cachedLogo) else item
    }

    fun canOpenRailSubPage(rowTitle: String): Boolean =
        com.netvio.core.util.TmdbHomeDiscoveryClient.resolveDiscoverUrlForRow(
            rowTitle = rowTitle,
            provider = _selectedStreamingProvider.value
        ) != null

    private fun updateSuccessState() {
        val sourceRows = activeSourceRows()
        if (sourceRows.isEmpty()) return
        val sourceHeroes = activeSourceHeroes()
        val rowsMap = computedTabs.associateWith { tab -> filterRowsForTab(tab, sourceRows) }
        val heroMap = buildHeroMap(computedTabs, rowsMap, sourceHeroes)
        rawHeroItemsByTab = heroMap
        val currentTab = _selectedTab.value
        val filtered = rowsMap[currentTab] ?: filterRowsForTab(currentTab, sourceRows)
        val activeHeroes = heroMap[currentTab]?.takeIf { it.isNotEmpty() } ?: sourceHeroes
        _uiState.value = HomeUiState.Success(
            heroItems = activeHeroes,
            catalogRows = sourceRows,
            availableTabs = computedTabs,
            filteredRows = filtered,
            rowsByTab = rowsMap,
            heroItemsByTab = heroMap
        )
    }

    private fun filterRowsForTab(tab: HomeFilterTab, rows: List<CatalogRow>): List<CatalogRow> {
        return when (tab) {
            HomeFilterTab.ALL -> rows
            HomeFilterTab.TRENDING -> {
                val trendingRows = rows.filter { row ->
                    val t = row.title.lowercase()
                    val eb = row.eyebrow?.lowercase().orEmpty()
                    t.contains("trend") || t.contains("popular") || t.contains("featured") || t.contains("top") ||
                        eb == "trending" || eb == "spotlight"
                }
                if (trendingRows.isNotEmpty()) trendingRows else rows.take(2)
            }
            HomeFilterTab.MOVIES -> {
                val filtered = rows.mapNotNull { row ->
                    val matching = row.items.filter { classifyItem(it, row.title) == HomeFilterTab.MOVIES }
                    if (matching.isNotEmpty()) row.copy(items = matching) else null
                }
                if (filtered.isNotEmpty()) filtered else rows
            }
            HomeFilterTab.TV_SHOWS -> {
                val filtered = rows.mapNotNull { row ->
                    val matching = row.items.filter { classifyItem(it, row.title) == HomeFilterTab.TV_SHOWS }
                    if (matching.isNotEmpty()) row.copy(items = matching) else null
                }
                if (filtered.isNotEmpty()) filtered else rows
            }
            HomeFilterTab.ANIME -> {
                val existingAnimeRows = rows.mapNotNull { row ->
                    val matching = row.items.filter { classifyItem(it, row.title) == HomeFilterTab.ANIME }
                    if (matching.isNotEmpty()) row.copy(items = matching) else null
                }
                if (_selectedStreamingProvider.value != com.netvio.core.model.StreamingProvider.ALL) {
                    val merged = deduplicateCatalogRows(existingAnimeRows)
                    if (merged.isNotEmpty()) merged else animeCatalogRows
                } else {
                    deduplicateCatalogRows(animeCatalogRows + existingAnimeRows)
                }
            }
        }
    }

    private fun classifyItem(item: MediaItem, rowTitle: String): HomeFilterTab =
        classifyCatalogItem(item, rowTitle)

    init {
        com.netvio.core.util.TmdbHomeDiscoveryClient.initDiskCache(getApplication<Application>().cacheDir)
        viewModelScope.launch {
            val savedId = preferencesRepository.selectedStreamingProviderId.firstOrNull() ?: "all"
            val saved = com.netvio.core.model.StreamingProvider.entries
                .firstOrNull { it.id == savedId }
            if (saved != null && saved != com.netvio.core.model.StreamingProvider.ALL &&
                saved in _availableStreamingProviders.value
            ) {
                selectStreamingProvider(saved)
            }
        }
        var lastCs3Key: String? = null
        viewModelScope.launch {
            // Home reloads when the installed CS3 plugin/section set
            // changes, when the saved catalog preferences change, AND when
            // the installed addon set changes (add / remove / enable /
            // disable). Without the addon set, removing an addon never
            // reloaded Home: the prefs cleanup is a no-op when that addon
            // had no saved preferences, so the removed addon's rails
            // stayed on screen until a manual refresh. The keys only cover
            // identity + enabled, so a content refresh does not trigger a
            // reload.
            combine(
                com.netvio.core.cs3.Cs3Manager.plugins
                    .map { plugins ->
                        plugins
                            .filter { it.installed }
                            .sortedBy { it.id }
                            .joinToString(",") { plugin ->
                                // Provider on/off must reload Home too:
                                // plugin-level enabled alone left a
                                // disabled provider's rails on screen
                                // (and a re-enabled one's missing).
                                val providers = plugin.providers
                                    .sortedBy { it.name }
                                    .joinToString("/") {
                                        "${it.name}=${it.enabled}"
                                    }
                                "${plugin.id}:${plugin.enabled}:$providers"
                            }
                    }
                    .distinctUntilChanged(),
                com.netvio.core.cs3.Cs3Manager.knownSections
                    .map { sections ->
                        sections
                            .map { "${it.pluginId}:${it.providerName}:${it.sectionName}" }
                            .sorted()
                            .joinToString(",")
                    }
                    .distinctUntilChanged(),
                preferencesRepository.catalogPreferences,
                addonRepository.uiState
                    .map { state ->
                        state.addons
                            .sortedBy { it.manifestUrl }
                            .joinToString(",") { "${it.manifestUrl}:${it.enabled}" }
                    }
                    .distinctUntilChanged(),
                // Adult toggle changes which CS3 sections may serve;
                // without it in the key Home kept the old rails.
                com.netvio.core.cs3.Cs3Manager.adultContentEnabled
            ) { cs3Key, sectionsKey, _, _, adult ->
                "$cs3Key|$sectionsKey|$adult"
            }.combine(
                // A slow CS3 fetch that outlived the home cap has
                // now filled the manager cache; reload to merge it.
                com.netvio.core.cs3.Cs3Manager.slowMainPageRevision
            ) { key, slowRevision ->
                "$key|$slowRevision"
            }.collect { cs3Key ->
                if (lastCs3Key != cs3Key) {
                    lastCs3Key = cs3Key
                    _selectedTab.value = HomeFilterTab.ALL
                }
                loadCatalog()
            }
        }
    }

    fun removeFromContinueWatching(id: String) {
        viewModelScope.launch {
            libraryRepository.dismissFromContinueWatching(id)
        }
    }

    fun clearContinueWatching() {
        viewModelScope.launch {
            libraryRepository.clearContinueWatching(null)
        }
    }

    fun removeFromContinueWatchingWithUndo(
        id: String,
        onUndoAvailable: (undoAction: () -> Unit) -> Unit
    ) {
        _pendingRemovalContinueWatchingIds.update { it + id }
        var affectedIds: List<String> = emptyList()
        var undoRequestedBeforeCommit = false
        val dismissJob = viewModelScope.launch {
            continueWatchingMutationMutex.withLock {
                if (!undoRequestedBeforeCommit) {
                    affectedIds = libraryRepository.dismissFromContinueWatching(id)
                }
            }
            _pendingRemovalContinueWatchingIds.update { it - id }
        }
        onUndoAvailable {
            viewModelScope.launch {
                continueWatchingMutationMutex.withLock {
                    undoRequestedBeforeCommit = true
                    if (affectedIds.isNotEmpty()) {
                        libraryRepository.undismissContinueWatchingIds(affectedIds)
                    }
                }
                dismissJob.join()
                _pendingRemovalContinueWatchingIds.update { it - id }
            }
        }
    }

    fun clearContinueWatchingWithUndo(
        onUndoAvailable: (undoAction: () -> Unit) -> Unit
    ) {
        _pendingClearContinueWatching.value = true
        var affectedIds: List<String> = emptyList()
        var undoRequestedBeforeCommit = false
        val clearJob = viewModelScope.launch {
            continueWatchingMutationMutex.withLock {
                if (!undoRequestedBeforeCommit) {
                    // Clear every provider: the Home list shows all
                    // providers, and the stored rows are TMDB items
                    // (provider "tmdb"), so scoping the dismiss to one
                    // provider name matched zero rows and Clear did nothing.
                    affectedIds = libraryRepository.clearContinueWatching(null)
                }
            }
            _pendingClearContinueWatching.value = false
        }
        onUndoAvailable {
            viewModelScope.launch {
                continueWatchingMutationMutex.withLock {
                    undoRequestedBeforeCommit = true
                    if (affectedIds.isNotEmpty()) {
                        libraryRepository.undismissContinueWatchingIds(affectedIds)
                    }
                }
                clearJob.join()
                _pendingClearContinueWatching.value = false
            }
        }
    }

    fun requestRemoveFromContinueWatchingWithUndo(
        id: String,
        reduceMotion: Boolean = false,
        onUndoAvailable: (undoAction: () -> Unit) -> Unit
    ) {
        val currentList = continueWatching.value
        val activeRemaining = currentList.count {
            it.id != id && _continueWatchingRemovalStates.value[it.id] !is ItemRemovalVisualState.Exiting
        }
        val isLastRemaining = activeRemaining == 0
        val txId = ++removalTxCounter
        val handoffDelay = if (reduceMotion) 0L else QuietRecedeMotionTokens.DialogHandoffMs

        if (isLastRemaining) {
            _isContinueWatchingClearing.value = true
            _keepContinueWatchingShelfAlive.value = true
            _isContinueWatchingShelfCollapsed.value = false
            _continueWatchingRemovalStates.update { it + (id to ItemRemovalVisualState.Exiting(txId, 0L)) }

            var affectedIds: List<String> = emptyList()
            var undoRequested = false
            lateinit var coordinatorJob: Job

            val undoAction: () -> Unit = {
                undoRequested = true
                coordinatorJob.cancel()
                val restoreTxId = ++removalTxCounter
                _isContinueWatchingClearing.value = false
                _isContinueWatchingShelfCollapsed.value = false
                _keepContinueWatchingShelfAlive.value = false
                _continueWatchingRemovalStates.update { it + (id to ItemRemovalVisualState.Restoring(restoreTxId, 0L)) }
                _pendingRemovalContinueWatchingIds.update { it - id }
                viewModelScope.launch {
                    continueWatchingMutationMutex.withLock {
                        if (affectedIds.isNotEmpty()) {
                            libraryRepository.undismissContinueWatchingIds(affectedIds)
                        }
                    }
                    delay(QuietRecedeMotionTokens.RestoreCleanupDelayMs)
                    _continueWatchingRemovalStates.update { state ->
                        state.filterValues { (it as? ItemRemovalVisualState.Restoring)?.transactionId != restoreTxId }
                    }
                }
            }

            coordinatorJob = viewModelScope.launch {
                val collapseDelay = handoffDelay + if (reduceMotion) {
                    QuietRecedeMotionTokens.ReduceMotionFadeMs.toLong()
                } else {
                    QuietRecedeMotionTokens.ClearAllCollapseDelayMs
                }
                delay(collapseDelay)
                _isContinueWatchingShelfCollapsed.value = true

                val undoBeatOffset = if (reduceMotion) 0L else 20L
                if (undoBeatOffset > 0L) delay(undoBeatOffset)
                onUndoAvailable(undoAction)

                val settleDelay = if (reduceMotion) QuietRecedeMotionTokens.ReduceMotionFadeMs.toLong() else 240L
                delay(settleDelay)
                _pendingRemovalContinueWatchingIds.update { it + id }
                _continueWatchingRemovalStates.update { state ->
                    state.filterValues { (it as? ItemRemovalVisualState.Exiting)?.transactionId != txId }
                }
                _isContinueWatchingClearing.value = false
                _keepContinueWatchingShelfAlive.value = false
                _isContinueWatchingShelfCollapsed.value = false

                continueWatchingMutationMutex.withLock {
                    if (!undoRequested) {
                        affectedIds = withContext(NonCancellable) {
                            libraryRepository.dismissFromContinueWatching(id)
                        }
                    }
                }
                _pendingRemovalContinueWatchingIds.update { it - id }
            }
            return
        }

        _continueWatchingRemovalStates.update { it + (id to ItemRemovalVisualState.Exiting(txId, 0L)) }
        var affectedIds: List<String> = emptyList()
        var undoRequested = false
        lateinit var exitJob: Job

        val undoAction: () -> Unit = {
            undoRequested = true
            exitJob.cancel()
            val restoreTxId = ++removalTxCounter
            _continueWatchingRemovalStates.update { it + (id to ItemRemovalVisualState.Restoring(restoreTxId, 0L)) }
            _pendingRemovalContinueWatchingIds.update { it - id }
            viewModelScope.launch {
                continueWatchingMutationMutex.withLock {
                    if (affectedIds.isNotEmpty()) {
                        libraryRepository.undismissContinueWatchingIds(affectedIds)
                    }
                }
                delay(QuietRecedeMotionTokens.RestoreCleanupDelayMs)
                _continueWatchingRemovalStates.update { state ->
                    state.filterValues { (it as? ItemRemovalVisualState.Restoring)?.transactionId != restoreTxId }
                }
            }
        }

        val commitDelay = if (reduceMotion) {
            QuietRecedeMotionTokens.ReduceMotionFadeMs.toLong()
        } else {
            handoffDelay + QuietRecedeMotionTokens.ReflowCommitOffsetMs
        }
        exitJob = viewModelScope.launch {
            delay(commitDelay)
            _pendingRemovalContinueWatchingIds.update { it + id }
            _continueWatchingRemovalStates.update { state ->
                state.filterValues { (it as? ItemRemovalVisualState.Exiting)?.transactionId != txId }
            }
            continueWatchingMutationMutex.withLock {
                if (!undoRequested) {
                    affectedIds = withContext(NonCancellable) {
                        libraryRepository.dismissFromContinueWatching(id)
                    }
                }
            }
            _pendingRemovalContinueWatchingIds.update { it - id }
            onUndoAvailable(undoAction)
        }
    }

    fun requestClearContinueWatchingWithUndo(
        visibleIdsInOrder: List<String> = emptyList(),
        reduceMotion: Boolean = false,
        onUndoAvailable: (undoAction: () -> Unit) -> Unit
    ) {
        val currentItems = continueWatching.value
        if (currentItems.isEmpty()) return

        val txId = ++removalTxCounter
        val allIds = currentItems.map { it.id }
        val staggers = if (reduceMotion) {
            allIds.associateWith { 0L }
        } else {
            computeClearAllExitStaggers(allIds, visibleIdsInOrder)
        }
        val handoffDelay = if (reduceMotion) 0L else QuietRecedeMotionTokens.DialogHandoffMs

        _isContinueWatchingClearing.value = true
        _keepContinueWatchingShelfAlive.value = true
        _isContinueWatchingShelfCollapsed.value = false
        _continueWatchingRemovalStates.update { state ->
            state + allIds.associateWith { ItemRemovalVisualState.Exiting(txId, staggers[it] ?: 0L) }
        }

        var affectedIds: List<String> = emptyList()
        var undoRequested = false
        lateinit var coordinatorJob: Job

        val undoAction: () -> Unit = {
            undoRequested = true
            coordinatorJob.cancel()
            val restoreTxId = ++removalTxCounter
            val restoreStaggers = if (reduceMotion) {
                allIds.associateWith { 0L }
            } else {
                computeBatchExitStaggers(allIds.toSet(), visibleIdsInOrder, perItemCapMs = 16L, totalBudgetMs = 48L)
            }
            _isContinueWatchingClearing.value = false
            _isContinueWatchingShelfCollapsed.value = false
            _keepContinueWatchingShelfAlive.value = false
            _continueWatchingRemovalStates.update { state ->
                state + allIds.associateWith { ItemRemovalVisualState.Restoring(restoreTxId, restoreStaggers[it] ?: 0L) }
            }
            _pendingClearContinueWatching.value = false
            viewModelScope.launch {
                continueWatchingMutationMutex.withLock {
                    if (affectedIds.isNotEmpty()) {
                        libraryRepository.undismissContinueWatchingIds(affectedIds)
                    }
                }
                delay(QuietRecedeMotionTokens.RestoreCleanupDelayMs + 48L)
                _continueWatchingRemovalStates.update { state ->
                    state.filterValues { (it as? ItemRemovalVisualState.Restoring)?.transactionId != restoreTxId }
                }
            }
        }

        coordinatorJob = viewModelScope.launch {
            val collapseDelay = handoffDelay + if (reduceMotion) {
                QuietRecedeMotionTokens.ReduceMotionFadeMs.toLong()
            } else {
                QuietRecedeMotionTokens.ClearAllCollapseDelayMs
            }
            delay(collapseDelay)
            _isContinueWatchingShelfCollapsed.value = true

            if (!reduceMotion) delay(70L)
            onUndoAvailable(undoAction)

            val settleDelay = if (reduceMotion) QuietRecedeMotionTokens.ReduceMotionFadeMs.toLong() else 240L
            delay(settleDelay)
            _pendingClearContinueWatching.value = true
            _continueWatchingRemovalStates.update { state ->
                state.filterValues { (it as? ItemRemovalVisualState.Exiting)?.transactionId != txId }
            }
            _isContinueWatchingClearing.value = false
            _keepContinueWatchingShelfAlive.value = false
            _isContinueWatchingShelfCollapsed.value = false

            continueWatchingMutationMutex.withLock {
                if (!undoRequested) {
                    affectedIds = withContext(NonCancellable) {
                        libraryRepository.clearContinueWatching(null)
                    }
                }
            }
            _pendingClearContinueWatching.value = false
        }
    }

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    fun refreshCatalog() {
        val generation = ++catalogGeneration
        val prevJob = loadCatalogJob
        loadCatalogJob = viewModelScope.launch {
            _isRefreshing.value = true
            try {
                prevJob?.cancelAndJoin()
                providerLoadJob?.cancel()
                providerLoadGeneration++
                _isProviderLoading.value = false
                animeLoadJob?.cancel()
                animeLoadGeneration++
                _isAnimeLoading.value = false
                progressiveLoadJob?.cancel()
                _isProgressiveLoading.value = false
                animeCatalogRows = emptyList()
                com.netvio.core.util.TmdbBridge.clearHomeCatalogCache()
                com.netvio.core.util.TmdbHomeDiscoveryClient.clearAllCaches()
                com.netvio.core.util.CatalogV2Client.clearAllCaches()
                AppSessionManager.increment()
                val activeProv = _selectedStreamingProvider.value
                fetchCatalog(
                    isPullToRefresh = true,
                    emitUiState = activeProv == com.netvio.core.model.StreamingProvider.ALL,
                    generation = generation
                )
                if (generation != catalogGeneration) return@launch
                if (activeProv != com.netvio.core.model.StreamingProvider.ALL) {
                    val refreshedRows = com.netvio.core.util.TmdbHomeDiscoveryClient.fetchProviderHomeRows(
                        provider = activeProv
                    )
                    if (generation != catalogGeneration) return@launch
                    if (refreshedRows.isNotEmpty()) {
                        providerCatalogRows = deduplicateCatalogRows(refreshedRows).map { r ->
                            r.copy(items = r.items.map { hydrateCachedLogo(it) })
                        }
                        providerHeroItems = providerCatalogRows
                            .flatMap { it.items }
                            .distinctBy { it.id }
                            .filter { isHeroEligible(it) }
                            .take(6)
                        computedTabs = computeHomeTabs(providerCatalogRows)
                    } else {
                        _selectedStreamingProvider.value = com.netvio.core.model.StreamingProvider.ALL
                        providerCatalogRows = emptyList()
                        providerHeroItems = emptyList()
                        computedTabs = computeHomeTabs(rawCatalogRows)
                    }
                    updateSuccessState()
                }
                if (_selectedTab.value == HomeFilterTab.ANIME &&
                    _selectedStreamingProvider.value == com.netvio.core.model.StreamingProvider.ALL
                ) {
                    loadAnimeCatalogIfNeeded()
                }
            } finally {
                if (generation == catalogGeneration) {
                    _isRefreshing.value = false
                }
            }
        }
    }

    private var loadCatalogJob: kotlinx.coroutines.Job? = null
    private var warmupJob: kotlinx.coroutines.Job? = null
    private var heroLogoBackfillJob: kotlinx.coroutines.Job? = null

    fun retryFromIgnition() {
        com.netvio.core.util.CatalogV2Client.clearBackoff()
        com.netvio.core.util.TmdbBridge.clearStaticCatalogBackoff()
        val activeProv = _selectedStreamingProvider.value
        if (rawCatalogRows.isEmpty() || _uiState.value is HomeUiState.Error) {
            loadCatalog()
        }
        if (activeProv != com.netvio.core.model.StreamingProvider.ALL && providerCatalogRows.isEmpty()) {
            selectStreamingProvider(activeProv)
        }
    }

    fun loadCatalog() {
        heroLogoBackfillJob?.cancel()
        val generation = ++catalogGeneration
        val prevJob = loadCatalogJob
        loadCatalogJob = viewModelScope.launch {
            prevJob?.cancelAndJoin()
            fetchCatalog(
                isPullToRefresh = false,
                emitUiState = _selectedStreamingProvider.value == com.netvio.core.model.StreamingProvider.ALL,
                generation = generation
            )
        }
    }

    private var progressiveOffset: Int = 0
    private var hasMoreRails: Boolean = true
    private val _isProgressiveLoading = MutableStateFlow(false)
    val isProgressiveLoading: StateFlow<Boolean> = _isProgressiveLoading.asStateFlow()

    fun loadMoreRails() {
        if (_isProgressiveLoading.value || !hasMoreRails ||
            _selectedStreamingProvider.value != com.netvio.core.model.StreamingProvider.ALL
        ) return
        val generation = catalogGeneration
        progressiveLoadJob = viewModelScope.launch {
            _isProgressiveLoading.value = true
            try {
                val limit = 4
                val newRails = repository.getProgressiveHomeRails(progressiveOffset, limit)
                // A refresh/load superseded this batch: appending it
                // would resurrect pre-refresh rails at a reset offset.
                if (generation != catalogGeneration) return@launch
                if (newRails.isNotEmpty()) {
                    progressiveOffset += limit
                    rawCatalogRows = deduplicateCatalogRows(rawCatalogRows + newRails)
                    updateSuccessState()
                } else {
                    hasMoreRails = false
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("HomeViewModel", "Failed to load progressive rails: ${e.message}")
            } finally {
                if (generation == catalogGeneration) {
                    _isProgressiveLoading.value = false
                }
            }
        }
    }

    private suspend fun fetchCatalog(
        isPullToRefresh: Boolean,
        emitUiState: Boolean = true,
        generation: Int = catalogGeneration
    ) {
        warmupJob?.cancel()
        if (!isPullToRefresh && rawCatalogRows.isEmpty()) {
            _uiState.value = HomeUiState.Loading
            // Disk cache first: paint the last good catalog instantly on a cold
            // start (the in-memory cache dies with the process, so a restart
            // otherwise re-fetches all 17 TMDB feeds before first paint).
            // The network fetch below replaces it with fresh rows.
            val diskRows = withContext(Dispatchers.IO) { HomeCatalogDiskCache.load(getApplication()) }
            if (!diskRows.isNullOrEmpty()) {
                // The disk snapshot was filtered by the preferences (and
                // defaults) at save time; re-filter by the current ones so
                // a row the user hid since, or one that is off by default
                // now, never paints even for the first frame. Keyless rows
                // are always shown.
                val preferences = try {
                    preferencesRepository.getCatalogPreferences()
                } catch (_: Exception) {
                    emptyMap()
                }
                val visibleDiskRows = diskRows.filter { row ->
                    val key = row.catalogKey ?: return@filter true
                    preferences[key]?.onHome ?: defaultOnHome(key)
                }
                if (visibleDiskRows.isNotEmpty() &&
                    generation == catalogGeneration &&
                    coroutineContext.isActive
                ) {
                    processAndEmitRows(visibleDiskRows, emitUiState = emitUiState)
                    if (!coroutineContext.isActive) return
                }
            }
        }
        progressiveOffset = 0
        hasMoreRails = true

        try {
            // 1. Fetch entire home catalog rows with graceful polling for startup plugin readiness
            var rows = repository.getHomeCatalog()
            var attempts = 0
            while (rows.isEmpty() && attempts < 6) {
                delay(500)
                if (!coroutineContext.isActive) return
                attempts++
                rows = repository.getHomeCatalog()
            }
            if (!coroutineContext.isActive || generation != catalogGeneration) return

            if (rows.isEmpty()) {
                // TMDB empty is not home empty: enabled addon/CS3
                // rails may still fill it.
                val rails = if (emitUiState) {
                    repository.getStremioHomeAddonRails()
                } else {
                    emptyList()
                }
                if (!coroutineContext.isActive ||
                    generation != catalogGeneration
                ) {
                    return
                }
                if (rails.isNotEmpty()) {
                    processAndEmitRows(rails, emitUiState = emitUiState)
                    return
                }
                // Genuinely empty (every catalog hidden/removed, or
                // no sources): clear the stale rows instead of
                // keeping removed/hidden rails on screen forever.
                android.util.Log.w("HomeViewModel", "No content available for current provider after $attempts attempts")
                rawCatalogRows = emptyList()
                rawHeroItems = emptyList()
                rawHeroItemsByTab = emptyMap()
                if (emitUiState) {
                    _uiState.value = HomeUiState.Error(
                        error = UserError.NoSources,
                        message = "No sources yet"
                    )
                }
                return
            }

            processAndEmitRows(rows, emitUiState = emitUiState)
            if (!coroutineContext.isActive || generation != catalogGeneration) return
            // Persist the fresh catalog so the next cold start paints instantly.
            withContext(Dispatchers.IO) { HomeCatalogDiskCache.save(getApplication(), rows) }

            // Initial addon/CS3 rails wiring: getHomeCatalog returns
            // TMDB rows only, and getStremioHomeAddonRails was never
            // called, so enabled CS3/addon sections only appeared
            // after scrolling far enough to trigger progressive
            // rails. Fetch them now (already painted; the repository
            // caps this and CS3 fetches continue detached in
            // Cs3Manager past the cap, filling its cache) and merge
            // by catalogKey.
            if (emitUiState) {
                val rails = repository.getStremioHomeAddonRails()
                if (rails.isNotEmpty() &&
                    coroutineContext.isActive &&
                    generation == catalogGeneration &&
                    _selectedStreamingProvider.value ==
                    com.netvio.core.model.StreamingProvider.ALL
                ) {
                    rawCatalogRows = deduplicateCatalogRows(rawCatalogRows + rails)
                    computedTabs = computeHomeTabs(rawCatalogRows)
                    if (_selectedTab.value !in computedTabs) {
                        _selectedTab.value = HomeFilterTab.ALL
                    }
                    updateSuccessState()
                }
            }

            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) {
                    if (!coroutineContext.isActive) throw e
                    // Internal timeout from a repository call while
                    // this load is still current: fall through to the
                    // error state instead of dying silently in Loading.
                }
                if (!coroutineContext.isActive ||
                    generation != catalogGeneration
                ) {
                    return
                }
                android.util.Log.w("HomeViewModel", "Failed to load catalog", e)
                if (rawCatalogRows.isEmpty()) {
                    _uiState.value = HomeUiState.Error(
                        error = e.toUserError(),
                        message = ""
                    )
                }
            }
    }

    /**
     * Processes fetched rows (hero pick, row rotation, enrichment, tabs) and
     * emits Success, then kicks off image preload, hero-logo resolution and
     * the details warm-up. Called twice on a cold start: once with the disk
     * cache for an instant first paint, once with fresh network rows.
     */
    private suspend fun processAndEmitRows(rows: List<CatalogRow>, emitUiState: Boolean = true) {
        // 2. Deterministic session seed ensures carousel & feed change per launch
        val currentProvider = "netvio"
        val providerHash = currentProvider.hashCode().toLong()
        val sessionIdx = AppSessionManager.getSessionIndex().toLong()
        val combinedSeed = (providerHash * 37L) xor (sessionIdx * 10007L)
        lastHeroSeed = combinedSeed
        val providerRandom = kotlin.random.Random(combinedSeed)

        // 3. Select hero candidates from the top visible TMDB rows so they never get diluted by Stremio rows.
        // Hidden TMDB rows never reach this ViewModel (the repository
        // filters them), so when no TMDB row is visible the hero falls
        // back to all rows; when nothing is visible the hero is empty.
        val pinnedCoreCount = 4.coerceAtMost(rows.size)

        val tmdbRows = rows.filter { it.catalogKey?.startsWith("tmdb:") == true }
        val heroSourceRows = tmdbRows.take(pinnedCoreCount).ifEmpty { rows }
        val rawCandidates = heroSourceRows.flatMap { it.items }
            .filter { !it.backdropUrl.isNullOrBlank() || !it.posterUrl.isNullOrBlank() }
            .distinctBy { it.id }

        // Indian TV serials are filtered out of hero candidates: Netvio's
        // catalog is Indian-only, so this always applies (no region system).
        // Cached logos are hydrated up front so the carousel paints with
        // wordmarks instead of waiting on the background resolver.
        val candidates = rawCandidates
            .filter { isHeroEligible(it) }
            .map { item ->
                if (!item.logoUrl.isNullOrBlank()) {
                    item
                } else {
                    val isTv = item.type == MediaType.TV_SERIES || item.type == MediaType.ANIME
                    val cachedLogo = com.netvio.core.util.TmdbBridge.getCachedLogo(item.id, isTv)
                        ?: CatalogMetadataMediator.getCachedLogoUrl(item.id)
                    if (!cachedLogo.isNullOrBlank()) item.copy(logoUrl = cachedLogo) else item
                }
            }

        val skipVaultHeroCalls = com.netvio.core.util.TmdbBridge.isStaticCatalogReady() ||
            com.netvio.core.util.TmdbBridge.isQuotaLimited()

        val candidatesWithLogos = candidates.filter { !it.logoUrl.isNullOrBlank() }.shuffled(providerRandom)
        val otherCandidates = candidates.filter { it.logoUrl.isNullOrBlank() }.shuffled(providerRandom)
        val heroCandidatesToResolve = (candidatesWithLogos + otherCandidates).take(8)

        // 4. Pick hero candidates now (items that already carry a logo
        // go first). Missing logos resolve in the background AFTER the
        // feed is shown (see below), so first paint never waits on
        // them — on a slow connection the logo fetch alone cost up to
        // 2.5s before anything appeared.
        val heroCandidatesPool = heroCandidatesToResolve
        val heroWithLogos = heroCandidatesPool.filter { !it.logoUrl.isNullOrBlank() }
        val heroItems = if (heroWithLogos.size >= 4) {
            heroWithLogos.take(6)
        } else {
            (heroWithLogos + heroCandidatesPool.filter { it.logoUrl.isNullOrBlank() }).take(6)
        }

        // 5. Keep core rows pinned at the top and keep every row in
        // repository order, which already reflects the saved Catalog
        // Manager order, visibility and titles; only rotate the item
        // offset inside rows beyond the first 4 so repeat visits feel
        // fresh. Rows are never shuffled here.
        val processedRows = if (rows.size > pinnedCoreCount) {
            val pinnedRows = rows.take(pinnedCoreCount)
            val otherRows = rows.drop(pinnedCoreCount)
            pinnedRows + otherRows.map { row ->
                if (row.items.size > 4) {
                    val offset = providerRandom.nextInt(row.items.size)
                    row.copy(items = row.items.drop(offset) + row.items.take(offset))
                } else {
                    row
                }
            }
        } else {
            rows
        }

        val resolvedLogosById = heroItems
            .mapNotNull { h -> h.logoUrl?.takeIf { it.isNotBlank() }?.let { h.id to it } }
            .toMap()
        resolvedHeroLogoCache.putAll(resolvedLogosById)

        val enrichedRows = processedRows.map { row ->
            val hydratedItems = row.items.map { item ->
                if (!item.logoUrl.isNullOrBlank()) {
                    item
                } else {
                    val isTv = item.type == MediaType.TV_SERIES || item.type == MediaType.ANIME
                    val cachedLogo = resolvedLogosById[item.id]
                        ?: com.netvio.core.util.TmdbBridge.getCachedLogo(item.id, isTv)
                        ?: CatalogMetadataMediator.getCachedLogoUrl(item.id)
                    if (!cachedLogo.isNullOrBlank()) item.copy(logoUrl = cachedLogo) else item
                }
            }
            val rowWithLogos = row.copy(items = hydratedItems)
            val t = rowWithLogos.title.lowercase()
            when {
                t.contains("trend") -> rowWithLogos.copy(
                    subtitle = rowWithLogos.subtitle ?: "Based on recent views",
                    eyebrow = rowWithLogos.eyebrow ?: "RIGHT NOW"
                )
                t.contains("popular") -> rowWithLogos.copy(
                    subtitle = rowWithLogos.subtitle ?: "Most watched this week",
                    eyebrow = rowWithLogos.eyebrow ?: "FEATURED"
                )
                else -> rowWithLogos
            }
        }

        val distinctRowHeaders = deduplicateCatalogRows(enrichedRows)
        rawCatalogRows = deduplicateProminentCatalogItems(distinctRowHeaders, maxRows = 3)
        rawHeroItems = heroItems

        // Compute bulletproof self-pruning tabs (with first-class Anime tab always accessible).
        // When a streaming provider feed is active (emitUiState=false) its tabs/selection
        // stay untouched; refreshCatalog recomputes them after the provider refetch.
        if (emitUiState) {
            computedTabs = computeHomeTabs(rawCatalogRows)
            if (_selectedTab.value !in computedTabs) {
                _selectedTab.value = HomeFilterTab.ALL
            }
        }

        // Emit the deduped rows everywhere: catalogRows/filteredRows
        // used to carry the pre-dedupe list while rawCatalogRows (and
        // every later updateSuccessState) carried the deduped one.
        val rowsMap = computedTabs.associateWith { tab -> filterRowsForTab(tab, rawCatalogRows) }
        val heroMap = buildHeroMap(computedTabs, rowsMap, heroItems)
        rawHeroItemsByTab = heroMap
        val filtered = rowsMap[_selectedTab.value] ?: filterRowsForTab(_selectedTab.value, rawCatalogRows)

        if (!coroutineContext.isActive) return
        // 6. Emit Success IMMEDIATELY so the home feed appears instantaneously
        if (emitUiState) _uiState.value = HomeUiState.Success(
            heroItems = heroItems,
            catalogRows = rawCatalogRows,
            availableTabs = computedTabs,
            filteredRows = filtered,
            rowsByTab = rowsMap,
            heroItemsByTab = heroMap
        )

        // Preload anime catalog quietly in background so swiping to Anime renders Hero + rows immediately
        if (animeCatalogRows.isEmpty()) {
            loadAnimeCatalogIfNeeded()
        }

        // 5. Preload above-the-fold hero & first two rows gently without flooding Coil's network queue
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val imageLoader = app.imageLoader

            val heroBackdropUrls = heroItems.take(2).mapNotNull { it.backdropUrl }
            val heroLogoUrls = heroItems.take(4).mapNotNull { it.logoUrl }.distinct()
            val visiblePosterUrls = rows.take(2).flatMap { it.items.take(6) }
                .mapNotNull { it.posterUrl }

            for (logoUrl in heroLogoUrls) {
                try {
                    val req = ImageRequest.Builder(app)
                        .data(logoUrl)
                        .size(600, 260)
                        .transformations(TrimTransparentTransformation())
                        .build()
                    imageLoader.enqueue(req)
                } catch (_: Exception) {}
            }
            for (url in heroBackdropUrls.distinct()) {
                try {
                    val req = ImageRequest.Builder(app)
                        .data(url)
                        .size(1080, 608)
                        .build()
                    imageLoader.enqueue(req)
                } catch (_: Exception) {}
            }
            for (url in visiblePosterUrls.distinct()) {
                try {
                    val req = ImageRequest.Builder(app)
                        .data(url)
                        .size(342, 513)
                        .build()
                    imageLoader.enqueue(req)
                } catch (_: Exception) {}
            }
        }

        // Resolve hero logos in the background and refresh the hero
        // carousel when they arrive. The guard keeps a stale refresh
        // from overwriting a newer catalog load.
        heroLogoBackfillJob?.cancel()
        heroLogoBackfillJob = viewModelScope.launch(Dispatchers.IO) {
            if (skipVaultHeroCalls) return@launch
            val resolved = coroutineScope {
                heroItems.map { item ->
                    async {
                        if (!item.logoUrl.isNullOrBlank()) {
                            item
                        } else {
                            try {
                                withTimeoutOrNull(2500L) {
                                    repository.resolveHeroItem(item)
                                } ?: item
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                item
                            }
                        }
                    }
                }.awaitAll()
            }
            if (!isActive) return@launch
            resolvedHeroLogoCache.putAll(
                resolved.mapNotNull { h -> h.logoUrl?.takeIf { it.isNotBlank() }?.let { h.id to it } }.toMap()
            )
            if (rawHeroItems == heroItems && resolved != heroItems) {
                rawHeroItems = resolved
                if (_selectedStreamingProvider.value == com.netvio.core.model.StreamingProvider.ALL) {
                    updateSuccessState()
                }
            }
        }

        // Warm the details cache for the items the user is most likely
        // to tap (heroes + first rows), so a poster tap opens the
        // details page from cache instead of waiting on a fresh
        // network fetch. Bounded (20 items), sequential with a small
        // gap so it never saturates the connection, and cancelled on
        // the next catalog load.
        warmupJob?.cancel()
        warmupJob = viewModelScope.launch(Dispatchers.IO) {
            val candidates = (heroItems + rows.take(4).flatMap { it.items.take(6) })
                .distinctBy { it.id }
                .take(20)
            for (item in candidates) {
                if (!isActive) return@launch
                val cleanId = item.id.removePrefix("tmdb:").removePrefix("tmdb/").trim()
                    .substringBefore(':').trim()
                if (cleanId.isEmpty() || !cleanId.all { it.isDigit() }) continue
                val isTv = item.type == com.netvio.core.model.MediaType.TV_SERIES ||
                    item.type == com.netvio.core.model.MediaType.ANIME
                try {
                    com.netvio.core.util.TmdbBridge.fetchEnrichedDetails(
                        client = com.netvio.core.network.DohDns.metadataClient,
                        tmdbId = cleanId,
                        isTv = isTv,
                        providerName = "tmdb"
                    )
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                }
                delay(150L)
            }
        }
    }
}

internal fun classifyCatalogItem(item: MediaItem, rowTitle: String): HomeFilterTab {
    val rLower = rowTitle.lowercase()
    val tLower = item.title.lowercase()

    if (item.type == com.netvio.core.model.MediaType.ANIME ||
        rLower.contains("anime") ||
        (tLower.contains("season") && rLower.contains("anime"))
    ) {
        return HomeFilterTab.ANIME
    }
    if (item.type == com.netvio.core.model.MediaType.TV_SERIES ||
        rLower.contains("series") || rLower.contains("show") || rLower.contains("season") ||
        tLower.contains("season") || tLower.contains("episode") || tLower.contains("s0") || tLower.contains("s1")
    ) {
        return HomeFilterTab.TV_SHOWS
    }
    return HomeFilterTab.MOVIES
}

internal const val MAX_HERO_EPISODE_COUNT = 100

internal fun deduplicateHomeRowHeaders(rows: List<CatalogRow>): List<CatalogRow> {
    val seen = mutableSetOf<String>()
    return rows.mapNotNull { row ->
        // Catalog identity first: the same catalog fetched twice
        // (initial rails + progressive batch, disk + fresh) dedupes
        // even after a custom rename, and two different catalogs
        // that share a title/subtitle (e.g. two CS3 sections both
        // called "Latest" from one provider) both survive. Keyless
        // rows fall back to title|subtitle.
        val key = row.catalogKey?.takeIf { it.isNotBlank() }?.let { "key:$it" }
            ?: run {
                val normTitle = row.title.trim().lowercase(java.util.Locale.US)
                val normSubtitle =
                    row.subtitle?.trim()?.lowercase(java.util.Locale.US).orEmpty()
                "title:$normTitle|$normSubtitle"
            }
        if (!seen.add(key)) {
            null
        } else {
            val distinctItems = deduplicateRowItems(row.items)
            if (distinctItems.size == row.items.size) row else row.copy(items = distinctItems)
        }
    }
}

internal fun deduplicateRowItems(items: List<MediaItem>): List<MediaItem> =
    items.distinctBy { item ->
        val normId = item.id.trim().removePrefix("tmdb:").removePrefix("tmdb/").lowercase(java.util.Locale.US)
        "${item.type.name}|$normId"
    }

internal fun isHeroEligible(
    item: MediaItem,
    isSoapCheck: (MediaItem) -> Boolean = { com.netvio.core.util.TmdbBridge.isIndianTvSerial(it) }
): Boolean {
    if (item.backdropUrl.isNullOrBlank() && item.posterUrl.isNullOrBlank()) return false
    if ((item.episodeCount ?: 0) > MAX_HERO_EPISODE_COUNT) return false
    if (item.genres.any { it.equals("Soap", ignoreCase = true) }) return false
    if (item.type == MediaType.TV_SERIES && isSoapCheck(item)) return false
    return true
}

internal fun buildHeroItemsForTab(
    tab: HomeFilterTab,
    tabRows: List<CatalogRow>,
    topTenFallback: List<MediaItem>,
    seed: Long,
    isSoapCheck: (MediaItem) -> Boolean = { com.netvio.core.util.TmdbBridge.isIndianTvSerial(it) }
): List<MediaItem> {
    val cleanRows = tabRows.filterNot { row ->
        val t = row.title.lowercase()
        val eb = row.eyebrow?.lowercase().orEmpty()
        t.contains("serial") || t.contains("soap") || eb.contains("serial")
    }

    val rawPool = when (tab) {
        HomeFilterTab.MOVIES -> (cleanRows.flatMap { it.items } + topTenFallback)
            .filter { it.type == MediaType.MOVIE }
        HomeFilterTab.TV_SHOWS -> (cleanRows.flatMap { it.items } + topTenFallback)
            .filter { it.type == MediaType.TV_SERIES }
        HomeFilterTab.ANIME -> {
            val combined = cleanRows.flatMap { row ->
                row.items.filter { it.type == MediaType.ANIME || classifyCatalogItem(it, row.title) == HomeFilterTab.ANIME }
            } + topTenFallback
            val animeTyped = combined.filter { it.type == MediaType.ANIME }
            if (animeTyped.isNotEmpty()) animeTyped else combined
        }
        HomeFilterTab.TRENDING -> {
            val trendingRows = cleanRows.filter { row ->
                val t = row.title.lowercase()
                val eb = row.eyebrow?.lowercase().orEmpty()
                t.contains("trend") || t.contains("popular") || t.contains("spotlight") ||
                    eb == "trending" || eb == "spotlight"
            }
            (trendingRows.ifEmpty { cleanRows }.flatMap { it.items } + topTenFallback)
        }
        HomeFilterTab.ALL -> cleanRows.flatMap { it.items } + topTenFallback
    }

    val eligible = rawPool
        .distinctBy { it.id.trim().removePrefix("tmdb:").removePrefix("tmdb/").lowercase(java.util.Locale.US) }
        .filter { isHeroEligible(it, isSoapCheck) }
        .map { item ->
            if (!item.logoUrl.isNullOrBlank()) {
                item
            } else {
                val isTv = item.type == MediaType.TV_SERIES || item.type == MediaType.ANIME
                val cachedLogo = com.netvio.core.util.TmdbBridge.getCachedLogo(item.id, isTv)
                    ?: CatalogMetadataMediator.getCachedLogoUrl(item.id)
                if (!cachedLogo.isNullOrBlank()) item.copy(logoUrl = cachedLogo) else item
            }
        }

    val tabRandom = kotlin.random.Random(seed xor (tab.ordinal.toLong() * 7919L))
    val withLogos = eligible.filter { !it.logoUrl.isNullOrBlank() }.shuffled(tabRandom)
    val withoutLogos = eligible.filter { it.logoUrl.isNullOrBlank() }.shuffled(tabRandom)
    return if (withLogos.size >= 4) {
        withLogos.take(6)
    } else {
        (withLogos + withoutLogos).take(6)
    }
}

internal fun computeHomeTabs(rows: List<CatalogRow>): List<HomeFilterTab> {
    val hasMovies = rows.any { row -> row.items.any { classifyCatalogItem(it, row.title) == HomeFilterTab.MOVIES } }
    val hasTv = rows.any { row -> row.items.any { classifyCatalogItem(it, row.title) == HomeFilterTab.TV_SHOWS } }
    val hasTrending = rows.any {
        val t = it.title.lowercase()
        val eb = it.eyebrow?.lowercase().orEmpty()
        t.contains("trend") || t.contains("popular") || t.contains("featured") || t.contains("top") ||
            eb == "trending" || eb == "spotlight"
    }

    val tabs = mutableListOf<HomeFilterTab>()
    if (hasTrending) tabs.add(HomeFilterTab.TRENDING)
    tabs.add(HomeFilterTab.ANIME)
    tabs.add(HomeFilterTab.ALL)
    if (hasMovies) tabs.add(HomeFilterTab.MOVIES)
    if (hasTv) tabs.add(HomeFilterTab.TV_SHOWS)
    return tabs
}
