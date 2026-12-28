package com.netvio.ui.details.sheets

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.netvio.core.model.EpisodeItem
import com.netvio.core.model.MediaDetail
import com.netvio.core.model.MediaType
import com.netvio.core.streams.AddonStreamGroup
import com.netvio.core.streams.StreamItem
import com.netvio.core.streams.StreamsEmptyStateReason
import com.netvio.core.streams.StreamsRepository
import com.netvio.core.streams.sortedForGroupedDisplay
import com.netvio.data.preferences.PreferencesRepository
import com.netvio.ui.details.downloads.BestMatchConfig
import com.netvio.ui.details.downloads.DownloadTokens
import com.netvio.ui.player.PlayerTokens
import com.netvio.ui.player.SmartStreamSelection
import com.netvio.ui.player.sheetGlass
import com.netvio.ui.player.videoOverlayGlass
import com.netvio.ui.theme.LocalAmoledMode
import com.netvio.ui.theme.AppFontFamily
import com.netvio.ui.theme.pressable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Stream picker sheet, opened by long-pressing the Play button (or an episode's
 * play control). Loads the same streams the player would auto-pick, grouped by
 * addon, and hands the tapped stream back so the player plays that exact stream
 * instead of auto-picking one. Follows the DownloadSourcesSheet ModalBottomSheet
 * styling (shape, background, scrim, drag handle).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LinkSelectionSheet(
    detail: MediaDetail,
    episode: EpisodeItem? = null,
    onDismiss: () -> Unit,
    onStreamSelected: (StreamItem) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val clipboardManager = LocalClipboardManager.current

    val effectiveEpisode = remember(detail, episode) {
        if (detail.type == MediaType.TV_SERIES || detail.type == MediaType.ANIME) {
            episode ?: detail.episodes.firstOrNull() ?: EpisodeItem(
                id = "${detail.id}:1:1",
                title = "Episode 1",
                seasonNumber = 1,
                episodeNumber = 1,
                data = "${detail.id}:1:1"
            )
        } else {
            episode
        }
    }

    val s = effectiveEpisode?.seasonNumber
    val e = effectiveEpisode?.episodeNumber
    val mediaType = if (detail.type == MediaType.TV_SERIES || detail.type == MediaType.ANIME) "tv" else "movie"

    // True while the IMDb id is being resolved, before StreamsRepository.load has
    // started (and set isAnyLoading). Without this the sheet shows "No streams
    // found" for that window, even though nothing has been searched yet.
    var isResolvingImdb by remember { mutableStateOf(true) }

    LaunchedEffect(detail.id, s, e) {
        isResolvingImdb = true
        val detailImdb = detail.imdbId
        val resolvedImdb = if (!detailImdb.isNullOrBlank() && detailImdb.startsWith("tt")) {
            detailImdb
        } else {
            withContext(Dispatchers.IO) {
                com.netvio.core.util.TmdbBridge.resolveImdbId(
                    type = detail.type,
                    tmdbId = detail.id
                )
            }
        }
        isResolvingImdb = false
        StreamsRepository.load(
            type = mediaType,
            videoId = detail.id,
            season = s,
            episode = e,
            title = detail.title,
            year = detail.year,
            forceRefresh = false,
            imdbId = resolvedImdb ?: detail.imdbId
        )
    }

    val streamsUiState by StreamsRepository.uiState.collectAsState()

    // Grouped by addon (group key is addonName/addonId), each group sorted best-first.
    // Only playable streams are offered: a direct URL, or a torrent magnet/hash.
    // Same dedupe key as DownloadSourcesSheet.
    val groups = remember(streamsUiState.groups) {
        // Dedupe across ALL groups by link identity: the same URL or
        // torrent swarm under different addons/labels shows once.
        val seen = HashSet<String>()
        streamsUiState.groups.mapNotNull { group ->
            val valid = group.streams.filter { stream ->
                stream.playableDirectUrl != null ||
                    (stream.isTorrentStream && !stream.effectiveMagnetOrHash.isNullOrBlank())
            }.sortedForGroupedDisplay()
            val deduped = valid.filter { stream ->
                val dedupeKey = com.netvio.core.streams.StreamLinkValidator.dedupeKey(stream)
                    ?: "${stream.addonId}_${stream.name}_${stream.title}_${stream.size}"
                seen.add(dedupeKey)
            }
            if (deduped.isEmpty()) null else group.copy(streams = deduped)
        }
    }
    val hasStreams = groups.any { it.streams.isNotEmpty() }

    val subtitleText = remember(detail, effectiveEpisode) {
        if (detail.type == MediaType.TV_SERIES || detail.type == MediaType.ANIME) {
            val ep = effectiveEpisode
            if (ep != null) {
                "${detail.title} · S${ep.seasonNumber ?: 1}E${ep.episodeNumber ?: 1}"
            } else {
                detail.title
            }
        } else {
            detail.title
        }
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val isAmoled = LocalAmoledMode.current

    val onRetry = {
        StreamsRepository.load(
            type = mediaType,
            videoId = detail.id,
            season = s,
            episode = e,
            title = detail.title,
            year = detail.year,
            forceRefresh = true,
            imdbId = detail.imdbId
        )
    }

    val onLongClickCopy: (StreamItem) -> Unit = { stream ->
        val link = stream.effectiveMagnetOrHash ?: stream.playableDirectUrl ?: stream.url
        if (!link.isNullOrBlank()) {
            clipboardManager.setText(AnnotatedString(link))
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            Toast.makeText(context, "Link copied to clipboard", Toast.LENGTH_SHORT).show()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(
            topStart = DownloadTokens.sheetCornerRadius,
            topEnd = DownloadTokens.sheetCornerRadius
        ),
        containerColor = if (isAmoled) {
            PlayerTokens.PlayerPanelGlazeAmoled
        } else {
            PlayerTokens.PlayerPanelGlazeDark
        },
        scrimColor = DownloadTokens.scrimColor,
        dragHandle = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(
                            width = DownloadTokens.dragHandleWidth,
                            height = DownloadTokens.dragHandleHeight
                        )
                        .background(
                            color = DownloadTokens.dragHandleColor,
                            shape = RoundedCornerShape(2.dp)
                        )
                )
            }
        },
        modifier = modifier
    ) {
        LinkSelectionContent(
            title = subtitleText,
            groups = groups,
            isLoading = (isResolvingImdb || streamsUiState.isAnyLoading) && !hasStreams,
            isAnyLoading = streamsUiState.isAnyLoading,
            isError = streamsUiState.emptyStateReason == StreamsEmptyStateReason.StreamFetchFailed && !hasStreams,
            emptyReason = streamsUiState.emptyStateReason,
            onStreamSelected = onStreamSelected,
            onLongClick = onLongClickCopy,
            onRetry = onRetry
        )
    }
}

/**
 * Pure sheet body: pinned header plus grouped stream rows, with loading, empty
 * and error states. Kept separate from the loading logic above for previews.
 */
@Composable
fun LinkSelectionContent(
    title: String,
    groups: List<AddonStreamGroup>,
    isLoading: Boolean,
    isAnyLoading: Boolean,
    isError: Boolean,
    emptyReason: StreamsEmptyStateReason?,
    onStreamSelected: (StreamItem) -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: ((StreamItem) -> Unit)? = null,
    onRetry: () -> Unit = {}
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val maxSheetHeight = (configuration.screenHeightDp * DownloadTokens.sheetMaxHeightRatio).dp
    val hasStreams = groups.any { it.streams.isNotEmpty() }

    // Addon filter: null = "All" (every group); otherwise only that addon's
    // links show. Session-only: nothing is persisted, so every
    // sheet open starts on "All". If the selected addon disappears (refresh),
    // the filter falls back to "All".
    var selectedAddonId by remember { mutableStateOf<String?>(null) }
    val effectiveFilter =
        if (selectedAddonId != null && groups.any { it.addonId == selectedAddonId }) selectedAddonId else null

    // Upstream single-row Sources filter bar, merged with Choose Stream: the
    // addon chip row becomes quiet Addon / Audio / Quality dropdowns in one
    // 48dp row (same pattern as the player Sources panel). Audio/quality
    // matching reuses SmartStreamSelection; session-only, nothing persisted.
    var selectedAudioChip by remember { mutableStateOf("ALL") }
    var selectedQualityChip by remember { mutableStateOf("ALL") }
    val allStreams = remember(groups) { groups.flatMap { it.streams } }
    val audioChips = remember(allStreams) {
        SmartStreamSelection.buildAudioFilterChips(
            allStreams.map { it.audioLanguages to SmartStreamSelection.isMultiAudioFlagged(it.audioLanguages, false) },
            preferredAudioCode = null
        )
    }
    val qualityChips = remember(allStreams) {
        SmartStreamSelection.buildQualityFilterChips(allStreams.map { it.quality })
    }
    // A chip whose streams disappeared (refresh) falls back to "ALL".
    val effectiveAudioChip = if (selectedAudioChip in audioChips) selectedAudioChip else "ALL"
    val effectiveQualityChip = if (selectedQualityChip in qualityChips) selectedQualityChip else "ALL"
    val hasActiveFilters = effectiveFilter != null || effectiveAudioChip != "ALL" || effectiveQualityChip != "ALL"

    fun matchesAudio(stream: StreamItem, chip: String): Boolean =
        SmartStreamSelection.matchesAudioChipFilter(
            stream.audioLanguages,
            SmartStreamSelection.isMultiAudioFlagged(stream.audioLanguages, false),
            chip
        )

    fun matchesQuality(stream: StreamItem, chip: String): Boolean =
        SmartStreamSelection.matchesQualityChipFilter(stream.quality, chip)

    val filteredGroups = remember(groups, effectiveFilter, effectiveAudioChip, effectiveQualityChip) {
        groups.mapNotNull { group ->
            if (effectiveFilter != null && group.addonId != effectiveFilter) return@mapNotNull null
            val streams = group.streams.filter { stream ->
                matchesAudio(stream, effectiveAudioChip) && matchesQuality(stream, effectiveQualityChip)
            }
            if (streams.isEmpty()) null else group.copy(streams = streams)
        }
    }

    // Results follow the Stream & Quality configuration (Settings >
    // Playback > Streaming & Quality): quality follows "Default stream
    // quality"; size, source type and pick have their own rows there.
    // No Best match card: every stream stays listed in its addon group,
    // matching streams rank first within the group, and groups order by
    // their best-ranked stream. Filters above narrow the set first.
    val prefsRepo = remember(context) { PreferencesRepository.getInstance(context) }
    val bestMatchConfig by prefsRepo.bestMatchConfig.collectAsState(initial = BestMatchConfig())
    val displayGroups = remember(filteredGroups, bestMatchConfig) {
        val ranked = DownloadTokens.rankPlaybackStreams(
            filteredGroups.flatMap { it.streams },
            bestMatchConfig
        )
        val position = java.util.IdentityHashMap<StreamItem, Int>()
        ranked.forEachIndexed { index, stream -> position[stream] = index }
        filteredGroups
            .map { group ->
                group.copy(
                    streams = group.streams.sortedBy { position[it] ?: Int.MAX_VALUE }
                )
            }
            .sortedBy { group ->
                group.streams.minOfOrNull { position[it] ?: Int.MAX_VALUE } ?: Int.MAX_VALUE
            }
    }

    // Scroll stability: while the user is scrolling, keep showing the group
    // order from when the scroll started. Streams streaming in re-rank
    // displayGroups on every update; applying that mid-scroll reorders
    // groups under the user's finger and jumps the scroll position. The
    // latest order applies as soon as the scroll settles.
    val linkListState = rememberLazyListState()
    var frozenDisplayGroups by remember { mutableStateOf(displayGroups) }
    LaunchedEffect(displayGroups, linkListState.isScrollInProgress) {
        if (!linkListState.isScrollInProgress) {
            frozenDisplayGroups = displayGroups
        }
    }
    val shownGroups = if (linkListState.isScrollInProgress) frozenDisplayGroups else displayGroups

    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = maxSheetHeight)
            .padding(
                start = DownloadTokens.contentPaddingHorizontal,
                end = DownloadTokens.contentPaddingHorizontal,
                top = DownloadTokens.contentPaddingTop,
                bottom = DownloadTokens.contentPaddingBottom
            )
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        // Pinned Header: Line 1 (title · episode), Line 2 ("Choose Stream" 30sp Medium)
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = title,
                style = TextStyle(
                    fontFamily = AppFontFamily,
                    fontWeight = FontWeight.Normal,
                    fontSize = 12.sp,
                    color = DownloadTokens.textMuted
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(modifier = Modifier.height(6.dp))

            // Line 2: "Choose Stream" heading + a refresh icon that refetches
            // streams from the addons (force refresh). While a fetch is in
            // progress the icon becomes a small spinner.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Choose Stream",
                    style = TextStyle(
                        fontFamily = AppFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 30.sp,
                        lineHeight = 30.sp,
                        letterSpacing = (-0.04).em,
                        color = DownloadTokens.textPrimary
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .semantics { heading() }
                )
                if (isAnyLoading) {
                    Box(
                        modifier = Modifier.size(40.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.dp,
                            color = DownloadTokens.textMuted
                        )
                    }
                } else {
                    IconButton(
                        onClick = onRetry,
                        modifier = Modifier
                            .size(40.dp)
                            .videoOverlayGlass(shape = RoundedCornerShape(999.dp))
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = "Refresh streams",
                            modifier = Modifier.size(22.dp),
                            tint = DownloadTokens.textPrimary
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        // Single-row Sources filter bar (upstream redesign), pinned above the
        // list: quiet Addon / Audio / Quality dropdowns with counts, plus a
        // Clear action while any filter is active. Filters only narrow
        // which streams feed the configured ranking below.
        if (hasStreams && (groups.size > 1 || audioChips.size > 1 || qualityChips.size > 1)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    if (groups.size > 1) {
                        SourcesFilterDropdown(
                            label = if (effectiveFilter == null) {
                                "All addons"
                            } else {
                                groups.firstOrNull { it.addonId == effectiveFilter }?.addonName ?: "All addons"
                            },
                            isActive = effectiveFilter != null,
                            items = buildList {
                                add(
                                    SourcesDropdownItem(
                                        value = null,
                                        label = "All addons",
                                        count = allStreams.count { stream ->
                                            matchesAudio(stream, effectiveAudioChip) &&
                                                matchesQuality(stream, effectiveQualityChip)
                                        }
                                    )
                                )
                                groups.forEach { group ->
                                    add(
                                        SourcesDropdownItem(
                                            value = group.addonId,
                                            label = group.addonName +
                                                if (group.addonId.startsWith("cs3:")) " · CS3" else " · Addon",
                                            count = group.streams.count { stream ->
                                                matchesAudio(stream, effectiveAudioChip) &&
                                                    matchesQuality(stream, effectiveQualityChip)
                                            }
                                        )
                                    )
                                }
                            },
                            selectedValue = effectiveFilter,
                            onSelect = { selectedAddonId = it }
                        )
                    }
                    if (audioChips.size > 1) {
                        SourcesFilterDropdown(
                            label = if (effectiveAudioChip == "ALL") {
                                "Audio"
                            } else {
                                SmartStreamSelection.audioChipLabel(effectiveAudioChip)
                            },
                            isActive = effectiveAudioChip != "ALL",
                            items = audioChips.map { code ->
                                SourcesDropdownItem(
                                    value = code,
                                    label = SmartStreamSelection.audioChipLabel(code),
                                    count = groups
                                        .filter { effectiveFilter == null || it.addonId == effectiveFilter }
                                        .sumOf { group ->
                                            group.streams.count { stream ->
                                                matchesAudio(stream, code) &&
                                                    matchesQuality(stream, effectiveQualityChip)
                                            }
                                        }
                                )
                            },
                            selectedValue = effectiveAudioChip,
                            onSelect = { selectedAudioChip = it }
                        )
                    }
                    if (qualityChips.size > 1) {
                        SourcesFilterDropdown(
                            label = if (effectiveQualityChip == "ALL") "Quality" else effectiveQualityChip,
                            isActive = effectiveQualityChip != "ALL",
                            items = qualityChips.map { chip ->
                                SourcesDropdownItem(
                                    value = chip,
                                    label = if (chip == "ALL") "All qualities" else chip,
                                    count = groups
                                        .filter { effectiveFilter == null || it.addonId == effectiveFilter }
                                        .sumOf { group ->
                                            group.streams.count { stream ->
                                                matchesAudio(stream, effectiveAudioChip) &&
                                                    matchesQuality(stream, chip)
                                            }
                                        }
                                )
                            },
                            selectedValue = effectiveQualityChip,
                            onSelect = { selectedQualityChip = it }
                        )
                    }
                }
                if (hasActiveFilters) {
                    Text(
                        text = "Clear",
                        style = TextStyle(
                            fontFamily = AppFontFamily,
                            fontWeight = FontWeight.Medium,
                            fontSize = 13.sp,
                            color = DownloadTokens.textPrimary
                        ),
                        maxLines = 1,
                        modifier = Modifier
                            .videoOverlayGlass(shape = RoundedCornerShape(999.dp))
                            .pressable(
                                onClickLabel = "Clear filters",
                                onClick = {
                                    selectedAddonId = null
                                    selectedAudioChip = "ALL"
                                    selectedQualityChip = "ALL"
                                }
                            )
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }
            HorizontalDivider(
                thickness = DownloadTokens.hairlineHeight,
                color = DownloadTokens.hairline
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        when {
            isLoading -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 40.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 2.dp,
                            color = DownloadTokens.textMuted
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Searching for sources...",
                            style = TextStyle(
                                fontFamily = AppFontFamily,
                                fontWeight = FontWeight.Normal,
                                fontSize = 13.sp,
                                color = DownloadTokens.textMuted
                            ),
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
            isError -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 40.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text(
                            text = "Couldn't load sources",
                            style = TextStyle(
                                fontFamily = AppFontFamily,
                                fontWeight = FontWeight.Normal,
                                fontSize = 14.sp,
                                color = DownloadTokens.textMuted
                            ),
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Retry",
                            style = TextStyle(
                                fontFamily = AppFontFamily,
                                fontWeight = FontWeight.Medium,
                                fontSize = 14.sp,
                                color = DownloadTokens.textPrimary
                            ),
                            modifier = Modifier
                                .pressable(onClick = onRetry)
                                .padding(8.dp)
                        )
                    }
                }
            }
            !hasStreams -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 40.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text(
                            text = "No streams found",
                            style = TextStyle(
                                fontFamily = AppFontFamily,
                                fontWeight = FontWeight.Normal,
                                fontSize = 14.sp,
                                color = DownloadTokens.textMuted
                            ),
                            textAlign = TextAlign.Center
                        )
                        if (emptyReason == StreamsEmptyStateReason.NoCompatibleAddons ||
                            emptyReason == StreamsEmptyStateReason.NoAddonsInstalled
                        ) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "No streaming addons are available for this title",
                                style = TextStyle(
                                    fontFamily = AppFontFamily,
                                    fontWeight = FontWeight.Normal,
                                    fontSize = 13.sp,
                                    color = DownloadTokens.textMuted
                                ),
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }
            displayGroups.isEmpty() -> {
                // Streams exist but the active filters match none of them.
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 40.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = "No matching sources",
                        style = TextStyle(
                            fontFamily = AppFontFamily,
                            fontWeight = FontWeight.Normal,
                            fontSize = 14.sp,
                            color = DownloadTokens.textMuted
                        ),
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Clear filters",
                        style = TextStyle(
                            fontFamily = AppFontFamily,
                            fontWeight = FontWeight.Medium,
                            fontSize = 14.sp,
                            color = DownloadTokens.textPrimary
                        ),
                        modifier = Modifier
                            .pressable(
                                onClick = {
                                    selectedAddonId = null
                                    selectedAudioChip = "ALL"
                                    selectedQualityChip = "ALL"
                                }
                            )
                            .padding(8.dp)
                    )
                }
            }
            else -> {
                // Flat list: one item per group header and one per stream
                // row (stable keys + content types), so rows recycle and a
                // group growing while streams arrive never re-measures a
                // whole group or jumps the scroll position.
                LazyColumn(
                    state = linkListState,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    shownGroups.forEach { group ->
                        item(
                            key = "link_group_header_${group.addonId}",
                            contentType = "link_group_header"
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 12.dp, bottom = 8.dp)
                                    .videoOverlayGlass(shape = RoundedCornerShape(14.dp))
                                    .padding(horizontal = 12.dp, vertical = 9.dp)
                            ) {
                                Text(
                                    text = "${group.addonName} · ${group.streams.size}",
                                    style = TextStyle(
                                        fontFamily = AppFontFamily,
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 13.sp,
                                        color = DownloadTokens.textPrimary
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                Text(
                                    text = if (group.addonId.startsWith("cs3:")) "CS3" else "Addon",
                                    style = TextStyle(
                                        fontFamily = AppFontFamily,
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 10.sp,
                                        color = DownloadTokens.textSecondary
                                    ),
                                    maxLines = 1,
                                    modifier = Modifier
                                        .videoOverlayGlass(shape = RoundedCornerShape(999.dp))
                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                        itemsIndexed(
                            items = group.streams,
                            key = { _, stream -> linkRowKey(group, stream) },
                            contentType = { _, _ -> "link_stream_row" }
                        ) { index, stream ->
                            Column(modifier = Modifier.fillMaxWidth()) {
                                LinkStreamRow(
                                    stream = stream,
                                    onClick = { onStreamSelected(stream) },
                                    onLongClick = onLongClick?.let { { it(stream) } }
                                )
                                Spacer(
                                    modifier = Modifier.height(
                                        if (index < group.streams.lastIndex) 8.dp else 4.dp
                                    )
                                )
                            }
                        }
                    }

                    // Subtle loading indicator at bottom of list while background scrapers are still running
                    if (isAnyLoading) {
                        item(key = "link_loading_footer") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 16.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 1.5.dp,
                                    color = DownloadTokens.textMuted
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Searching for more sources...",
                                    style = TextStyle(
                                        fontFamily = AppFontFamily,
                                        fontWeight = FontWeight.Normal,
                                        fontSize = 12.sp,
                                        color = DownloadTokens.textMuted
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class SourcesDropdownItem<T>(
    val value: T,
    val label: String,
    val count: Int
)

/**
 * One quiet filter dropdown of the single-row Sources filter bar, mirroring
 * the player Sources panel: a 32dp pill (white when its filter is active)
 * opening a popup list with per-option counts and a selected check.
 */
@Composable
private fun <T> SourcesFilterDropdown(
    label: String,
    isActive: Boolean,
    items: List<SourcesDropdownItem<T>>,
    selectedValue: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    var isExpanded by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val textColor = DownloadTokens.textPrimary
    val chevronColor = if (isActive) DownloadTokens.textPrimary else DownloadTokens.textMuted

    Box(modifier = modifier) {
        Row(
            modifier = Modifier
                .heightIn(min = 40.dp)
                .pressable(
                    role = Role.DropdownList,
                    onClickLabel = label,
                    onClick = { isExpanded = !isExpanded }
                )
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .height(32.dp)
                    .then(
                        if (isActive) {
                            Modifier.sheetGlass(shape = RoundedCornerShape(10.dp))
                        } else {
                            Modifier.videoOverlayGlass(shape = RoundedCornerShape(10.dp))
                        }
                    )
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = label,
                    style = TextStyle(
                        fontFamily = AppFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.sp,
                        color = textColor
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 140.dp)
                )
                Icon(
                    imageVector = Icons.Outlined.KeyboardArrowDown,
                    contentDescription = null,
                    tint = chevronColor,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        if (isExpanded) {
            Popup(
                alignment = Alignment.TopStart,
                offset = IntOffset(0, with(density) { 44.dp.roundToPx() }),
                onDismissRequest = { isExpanded = false },
                properties = PopupProperties(focusable = true)
            ) {
                Box(
                    modifier = Modifier
                        .widthIn(min = 176.dp, max = 240.dp)
                        .heightIn(max = 264.dp)
                        .sheetGlass(shape = RoundedCornerShape(14.dp))
                        .padding(4.dp)
                ) {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        items.forEach { item ->
                            val isSelected = item.value == selectedValue
                            val isZero = item.count == 0 && !isSelected
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 40.dp)
                                    .then(
                                        if (isSelected) {
                                            Modifier.videoOverlayGlass(shape = RoundedCornerShape(10.dp))
                                        } else {
                                            Modifier
                                        }
                                    )
                                    .pressable(
                                        role = Role.Button,
                                        onClickLabel = "${item.label} (${item.count})",
                                        onClick = {
                                            onSelect(item.value)
                                            isExpanded = false
                                        }
                                    )
                                    .padding(horizontal = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = item.label,
                                    style = TextStyle(
                                        fontFamily = AppFontFamily,
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 13.sp,
                                        color = if (isZero) DownloadTokens.textMuted else DownloadTokens.textPrimary
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = "${item.count}",
                                        style = TextStyle(
                                            fontFamily = AppFontFamily,
                                            fontWeight = FontWeight.Normal,
                                            fontSize = 12.sp,
                                            color = DownloadTokens.textMuted
                                        ),
                                        maxLines = 1
                                    )
                                    if (isSelected) {
                                        Box(
                                            modifier = Modifier
                                                .size(16.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(Color.White),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.Check,
                                                contentDescription = "Selected",
                                                tint = Color(0xFF0B0B0F),
                                                modifier = Modifier.size(11.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// Stable row identity, same identity the dedupe above uses, so a row keeps
// its place (and composition) when more streams arrive or groups re-rank.
private fun linkRowKey(group: AddonStreamGroup, stream: StreamItem): String {
    val id = stream.playableDirectUrl ?: stream.effectiveMagnetOrHash ?: stream.url
        ?: "${stream.name}_${stream.title}_${stream.size}"
    return "link_row_${group.addonId}_${id}_${stream.quality.orEmpty()}"
}

@Composable
private fun LinkStreamRow(
    stream: StreamItem,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null
) {
    val metaParts = remember(stream) {
        buildList {
            stream.quality?.takeIf { it.isNotBlank() }?.let { add(it) }
            stream.size?.takeIf { it.isNotBlank() }?.let { add(it) }
            if (stream.isTorrentStream) {
                stream.seeders?.let { add("$it seeders") }
            }
        }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .videoOverlayGlass(shape = RoundedCornerShape(16.dp))
            .pressable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stream.streamLabel,
                style = TextStyle(
                    fontFamily = AppFontFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 14.sp,
                    color = DownloadTokens.textPrimary
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (metaParts.isNotEmpty()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = metaParts.joinToString(" • "),
                    style = TextStyle(
                        fontFamily = AppFontFamily,
                        fontWeight = FontWeight.Normal,
                        fontSize = 12.sp,
                        color = DownloadTokens.textMuted
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Icon(
            imageVector = Icons.Outlined.PlayArrow,
            contentDescription = null,
            tint = DownloadTokens.textMuted,
            modifier = Modifier.size(20.dp)
        )
    }
}

private val sampleLinkStreams = listOf(
    StreamItem(
        name = "Example.2024.2160p.HDR.DDP5.1",
        quality = "4K 2160p",
        size = "11.98 GB",
        seeders = 180,
        sourceName = "Torrentio",
        addonName = "Torrentio",
        addonId = "torrentio",
        magnetUrl = "magnet:?xt=urn:btih:samplehash1"
    ),
    StreamItem(
        name = "Example.2024.1080p.Web-DL",
        quality = "1080p",
        size = "4.20 GB",
        seeders = 65,
        sourceName = "Comet",
        addonName = "Comet",
        addonId = "comet",
        magnetUrl = "magnet:?xt=urn:btih:samplehash2"
    ),
    StreamItem(
        name = "Example.2024.1080p.Direct",
        quality = "1080p",
        size = "2.50 GB",
        sourceName = "4KHDHub",
        addonName = "4KHDHub",
        addonId = "4khdhub",
        url = "https://example.com/stream1.mp4"
    )
)

@Preview(name = "Link picker (grouped)", showBackground = true, backgroundColor = 0xFF0B0B0F)
@Composable
fun PreviewLinkSelectionContent() {
    LinkSelectionContent(
        title = "Example · S1E1",
        groups = listOf(
            AddonStreamGroup(
                addonName = "Torrentio",
                addonId = "torrentio",
                streams = sampleLinkStreams.filter { it.addonId == "torrentio" }
            ),
            AddonStreamGroup(
                addonName = "Comet",
                addonId = "comet",
                streams = sampleLinkStreams.filter { it.addonId == "comet" }
            ),
            AddonStreamGroup(
                addonName = "4KHDHub",
                addonId = "4khdhub",
                streams = sampleLinkStreams.filter { it.addonId == "4khdhub" }
            )
        ),
        isLoading = false,
        isAnyLoading = false,
        isError = false,
        emptyReason = null,
        onStreamSelected = {}
    )
}
