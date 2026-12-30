package com.netvio.ui.settings.pages

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.netvio.core.addons.ManagedAddon
import com.netvio.core.addons.addonTransportBaseUrl
import com.netvio.core.cs3.Cs3Manager
import com.netvio.core.cs3.Cs3PluginState
import com.netvio.core.cs3.Cs3Repo
import com.netvio.ui.components.AppAsyncImage
import com.netvio.ui.settings.Cs3AddonsViewModel
import com.netvio.ui.settings.components.SettingsV3Divider
import com.netvio.ui.settings.components.SettingsV3SectionLabel
import com.netvio.ui.settings.components.SettingsV3Slab
import com.netvio.ui.settings.components.SettingsV3ToggleRow
import com.netvio.ui.settings.components.SettingsV3Tokens
import com.netvio.ui.settings.plugins.*
import com.netvio.ui.theme.AppGlassTypography
import com.netvio.ui.theme.AppTypography
import com.netvio.ui.theme.Dimens
import com.netvio.ui.theme.LocalAmoledMode
import com.netvio.ui.theme.LocalReduceMotion
import com.netvio.ui.theme.NetvioColors
import com.netvio.ui.theme.ShapeFull
import com.netvio.ui.theme.ShapeL
import com.netvio.ui.theme.adaptiveHorizontalSafePadding
import com.netvio.ui.theme.rememberCenteredContentPadding
import com.netvio.ui.theme.tabularNumbers
import com.netvio.ui.util.findActivity
import kotlinx.coroutines.launch

enum class Cs3AddonsTab(val label: String) {
    CS3("CS3"),
    ADDONS("Addons")
}

/**
 * "CS3 & Addons" settings page (route "settings/plugins").
 *
 * CS3 tab: CloudStream repositories and their plugins/providers.
 * Addons tab: Stremio addon management, kept as it was.
 */
@Composable
fun PluginsSettingsPage(
    onBack: () -> Unit,
    viewModel: Cs3AddonsViewModel = viewModel(),
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val isAmoled = LocalAmoledMode.current
    val reduceMotion = LocalReduceMotion.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val cs3Repos by viewModel.cs3Repos.collectAsState()
    val cs3Plugins by viewModel.cs3Plugins.collectAsState()
    val adultContentEnabled by viewModel.adultContentEnabled.collectAsState()
    val addonsUiState by viewModel.addonsUiState.collectAsState()
    val isRefreshing by viewModel.isRefreshing.collectAsState()
    val addingRepo by viewModel.addingRepo.collectAsState()
    val installingPluginIds by viewModel.installingPluginIds.collectAsState()
    val p2pStreamsEnabled by viewModel.p2pStreamsEnabled.collectAsState()
    val hasActiveDebrid by viewModel.hasActiveDebrid.collectAsState()
    val debridStreamsFirst by viewModel.debridStreamsFirst.collectAsState()

    val pagerState = rememberPagerState(initialPage = 0, pageCount = { Cs3AddonsTab.entries.size })

    var repoUrlInput by rememberSaveable { mutableStateOf("") }
    var addonUrlInput by rememberSaveable { mutableStateOf("") }

    var statusDialogState by remember { mutableStateOf<StatusDialogState?>(null) }
    var alreadyInstalledAlert by remember { mutableStateOf<Pair<String, String>?>(null) }
    var repoToDelete by remember { mutableStateOf<Cs3Repo?>(null) }
    var pluginToRemove by remember { mutableStateOf<Cs3PluginState?>(null) }
    var addonToDelete by remember { mutableStateOf<ManagedAddon?>(null) }
    var toastMessage by remember { mutableStateOf<String?>(null) }

    val installedCs3Count = cs3Plugins.count { it.installed }
    val enabledCs3Count = cs3Plugins.count { it.installed && it.enabled }
    val disabledCs3Count = installedCs3Count - enabledCs3Count
    val availableCs3Count = (cs3Plugins.size - installedCs3Count).coerceAtLeast(0)

    val pageBg = if (isAmoled) PluginsGlassTokens.AmoledBackground else PluginsGlassTokens.BaseDarkBackground
    val navBarBottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    // Collapsible header math
    val maxCollapseHeight = 175.dp
    val maxCollapsePx = with(density) { maxCollapseHeight.toPx() }
    var collapseOffsetPx by remember { mutableFloatStateOf(0f) }

    val nestedScrollConnection = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                val delta = available.y
                if (delta < 0f) { // Scrolling up -> collapse header
                    val prev = collapseOffsetPx
                    collapseOffsetPx = (collapseOffsetPx + delta).coerceIn(-maxCollapsePx, 0f)
                    val consumed = collapseOffsetPx - prev
                    return Offset(0f, consumed)
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                val delta = available.y
                if (delta > 0f) { // Scrolling down -> expand header
                    val prev = collapseOffsetPx
                    collapseOffsetPx = (collapseOffsetPx + delta).coerceIn(-maxCollapsePx, 0f)
                    val consumed = collapseOffsetPx - prev
                    return Offset(0f, consumed)
                }
                return Offset.Zero
            }
        }
    }

    val collapseFraction = (-collapseOffsetPx / maxCollapsePx).coerceIn(0f, 1f)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(pageBg)
            .statusBarsPadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(nestedScrollConnection)
        ) {
            // 1. Fixed Top Bar (Back & Refresh Buttons + Animated Compact Title)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .adaptiveHorizontalSafePadding(baseStart = 20.dp, baseEnd = 20.dp, includeRailClearance = false),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    modifier = Modifier
                        .widthIn(max = Dimens.maxWideContentWidth)
                        .fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PluginsGlassCircleButton(
                        icon = Icons.AutoMirrored.Outlined.ArrowBack,
                        onClick = onBack,
                        contentDescription = "Back",
                        size = 40.dp
                    )

                    Text(
                        text = "CS3 & addons",
                        style = TextStyle(
                            fontFamily = com.netvio.ui.theme.AppHeadingFontFamily,
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium
                        ),
                        modifier = Modifier.alpha(collapseFraction)
                    )

                    PluginsGlassCircleButton(
                        icon = Icons.Outlined.Sync,
                        onClick = {
                            try { haptic.performHapticFeedback(HapticFeedbackType.LongPress) } catch (_: Exception) {}
                            statusDialogState = StatusDialogState.Installing
                            viewModel.refreshAll { success, msg ->
                                statusDialogState = if (success) {
                                    StatusDialogState.Success(msg)
                                } else {
                                    StatusDialogState.Error(msg)
                                }
                            }
                        },
                        contentDescription = "Refresh CS3 repositories and addons",
                        isLoading = isRefreshing,
                        size = 40.dp
                    )
                }
            }

            // 2. Collapsible Header Area
            Cs3AddonsCollapsibleSummaryHeader(
                collapseFraction = collapseFraction,
                installedCs3Count = installedCs3Count,
                enabledCs3Count = enabledCs3Count,
                disabledCs3Count = disabledCs3Count,
                availableCs3Count = availableCs3Count,
                addonCount = addonsUiState.addons.size,
            )

            // 3. Tab Row: CS3 / Addons with sliding white underline
            HubTabRow(
                pagerState = pagerState,
                onSelectTab = { tab ->
                    scope.launch {
                        if (reduceMotion) pagerState.scrollToPage(tab.ordinal)
                        else pagerState.animateScrollToPage(tab.ordinal)
                    }
                },
                reduceMotion = reduceMotion
            )

            // 4. Horizontal Pager (virtualized per-page LazyColumns)
            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
            ) { page ->
                when (page) {
                    0 -> Cs3Tab(
                        navBarBottomInset = navBarBottomInset,
                        repoUrlInput = repoUrlInput,
                        onRepoUrlInputChange = { repoUrlInput = it },
                        repos = cs3Repos,
                        plugins = cs3Plugins,
                        adultContentEnabled = adultContentEnabled,
                        addingRepo = addingRepo,
                        installingPluginIds = installingPluginIds,
                        statusDialogState = statusDialogState,
                        onStatusDialogChange = { statusDialogState = it },
                        onAlreadyInstalledAlert = { title, msg -> alreadyInstalledAlert = title to msg },
                        viewModel = viewModel,
                        onRequestDeleteRepo = { repoToDelete = it },
                        onRequestRemovePlugin = { pluginToRemove = it },
                    )
                    1 -> AddonsTab(
                        navBarBottomInset = navBarBottomInset,
                        addonUrlInput = addonUrlInput,
                        onAddonUrlInputChange = { addonUrlInput = it },
                        addons = addonsUiState.addons,
                        statusDialogState = statusDialogState,
                        onStatusDialogChange = { statusDialogState = it },
                        onAlreadyInstalledAlert = { title, msg -> alreadyInstalledAlert = title to msg },
                        isRefreshing = isRefreshing,
                        p2pStreamsEnabled = p2pStreamsEnabled,
                        hasActiveDebrid = hasActiveDebrid,
                        debridStreamsFirst = debridStreamsFirst,
                        viewModel = viewModel,
                        onShowToast = { toastMessage = it },
                        onRequestDeleteAddon = { addonToDelete = it },
                    )
                }
            }
        }

        // Glass Toast for in-page notifications
        PluginsGlassToast(
            message = toastMessage,
            onDismiss = { toastMessage = null },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 16.dp)
        )
    }

    // Modal: Install Status In-Place Dialog
    statusDialogState?.let { state ->
        PluginsInstallStatusDialog(
            state = state,
            onDismiss = { statusDialogState = null }
        )
    }

    // Modal: Already Installed Alert Dialog
    alreadyInstalledAlert?.let { (title, msg) ->
        com.netvio.ui.components.NetvioGlassDialog(
            title = title,
            message = msg,
            confirmText = "Got it",
            dismissText = null,
            icon = Icons.Outlined.CheckCircle,
            onConfirm = { alreadyInstalledAlert = null },
            onDismiss = { alreadyInstalledAlert = null }
        )
    }

    Cs3AddonsConfirmationModals(
        repoToDelete = repoToDelete,
        pluginToRemove = pluginToRemove,
        addonToDelete = addonToDelete,
        viewModel = viewModel,
        onClearRepo = { repoToDelete = null },
        onClearPlugin = { pluginToRemove = null },
        onClearAddon = { addonToDelete = null },
    )
}

@Composable
private fun Cs3AddonsCollapsibleSummaryHeader(
    collapseFraction: Float,
    installedCs3Count: Int,
    enabledCs3Count: Int,
    disabledCs3Count: Int,
    availableCs3Count: Int,
    addonCount: Int,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clipToBounds()
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                val visibleHeight = (placeable.height * (1f - collapseFraction)).toInt().coerceAtLeast(0)
                layout(placeable.width, visibleHeight) {
                    if (visibleHeight > 0) {
                        placeable.placeRelativeWithLayer(0, 0) {
                            alpha = 1f - collapseFraction
                            translationY = -(placeable.height * collapseFraction * 0.35f)
                        }
                    }
                }
            }
            .adaptiveHorizontalSafePadding(baseStart = Dimens.spacing20, baseEnd = Dimens.spacing20, includeRailClearance = false),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = Dimens.maxWideContentWidth)
                .fillMaxWidth()
                .padding(bottom = Dimens.spacing12),
            verticalArrangement = Arrangement.spacedBy(Dimens.spacing12)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
                Text(
                    text = "CS3",
                    style = AppTypography.displaySmall.copy(
                        color = NetvioColors.TextWhite96,
                        fontWeight = FontWeight.Medium,
                        lineHeight = 36.sp,
                        letterSpacing = (-0.5).sp
                    )
                )
                Text(
                    text = "& addons",
                    style = AppTypography.displaySmall.copy(
                        color = NetvioColors.TextWhite96,
                        fontWeight = FontWeight.Medium,
                        lineHeight = 36.sp,
                        letterSpacing = (-0.5).sp
                    )
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(Dimens.spacing8)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(Dimens.spacing2)
                    ) {
                        Text(
                            text = "$installedCs3Count",
                            style = AppTypography.headlineMedium.copy(
                                color = NetvioColors.TextWhite96,
                                fontSize = 28.sp,
                                fontWeight = FontWeight.Medium
                            ).tabularNumbers()
                        )
                        Text(
                            text = "CS3 plugins",
                            style = AppTypography.labelSmall.copy(
                                color = NetvioColors.TextWhite45
                            )
                        )
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(Dimens.spacing2)
                    ) {
                        Text(
                            text = "$addonCount",
                            style = AppTypography.headlineMedium.copy(
                                color = NetvioColors.TextWhite96,
                                fontSize = 28.sp,
                                fontWeight = FontWeight.Medium
                            ).tabularNumbers()
                        )
                        Text(
                            text = "Cloud addons",
                            style = AppTypography.labelSmall.copy(
                                color = NetvioColors.TextWhite45
                            )
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(Dimens.spacing2)
                        .clip(RoundedCornerShape(1.dp))
                        .background(NetvioColors.HairlineDivider)
                ) {
                    val total = (enabledCs3Count + disabledCs3Count + availableCs3Count).coerceAtLeast(1).toFloat()
                    if (enabledCs3Count > 0) {
                        Box(
                            modifier = Modifier
                                .weight(enabledCs3Count / total)
                                .fillMaxHeight()
                                .background(Color.White.copy(alpha = 0.88f))
                        )
                    }
                    if (disabledCs3Count > 0) {
                        Box(
                            modifier = Modifier
                                .weight(disabledCs3Count / total)
                                .fillMaxHeight()
                                .background(Color.White.copy(alpha = 0.30f))
                        )
                    }
                    if (availableCs3Count > 0) {
                        Box(
                            modifier = Modifier
                                .weight(availableCs3Count / total)
                                .fillMaxHeight()
                                .background(Color.White.copy(alpha = 0.14f))
                        )
                    }
                }

                Text(
                    text = "$enabledCs3Count enabled, $disabledCs3Count disabled, $availableCs3Count available",
                    style = AppTypography.labelMedium.copy(
                        color = NetvioColors.TextWhite72
                    ).tabularNumbers()
                )
            }
        }
    }
}

@Composable
private fun Cs3AddonsConfirmationModals(
    repoToDelete: Cs3Repo?,
    pluginToRemove: Cs3PluginState?,
    addonToDelete: ManagedAddon?,
    viewModel: Cs3AddonsViewModel,
    onClearRepo: () -> Unit,
    onClearPlugin: () -> Unit,
    onClearAddon: () -> Unit,
) {
    // Modal: Delete CS3 Repository Confirmation
    repoToDelete?.let { repo ->
        PluginsSharedGlassDialog(
            title = "Delete repository?",
            message = "This will remove repository \"${repo.name}\" and its CS3 plugins.",
            confirmText = "Delete",
            dismissText = "Cancel",
            onConfirm = {
                viewModel.removeRepo(repo.url)
                onClearRepo()
            },
            onDismiss = onClearRepo,
            itemPreview = {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pluginsRowGlass(shape = RoundedCornerShape(PluginsGlassTokens.RadiusIcon))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Public,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                    Column {
                        Text(
                            text = repo.name,
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = repo.url,
                            color = PluginsGlassTokens.TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        )
    }

    // Modal: Remove CS3 Plugin Confirmation
    pluginToRemove?.let { plugin ->
        PluginsSharedGlassDialog(
            title = "Remove ${plugin.name}?",
            message = "This will uninstall the CS3 plugin and its providers.",
            confirmText = "Remove",
            dismissText = "Cancel",
            onConfirm = {
                viewModel.removePlugin(plugin.id)
                onClearPlugin()
            },
            onDismiss = onClearPlugin,
            itemPreview = {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pluginsRowGlass(shape = RoundedCornerShape(PluginsGlassTokens.RadiusIcon))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Extension,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                    Column {
                        Text(
                            text = plugin.name,
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "v${plugin.installedVersion ?: plugin.version}",
                            color = PluginsGlassTokens.TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Normal
                        )
                    }
                }
            }
        )
    }

    // Modal: Uninstall Addon Confirmation
    addonToDelete?.let { addon ->
        PluginsSharedGlassDialog(
            title = "Uninstall ${addon.displayTitle}?",
            message = "This will remove the Stremio addon manifest.",
            confirmText = "Uninstall",
            dismissText = "Cancel",
            onConfirm = {
                viewModel.removeAddon(addon.manifestUrl)
                onClearAddon()
            },
            onDismiss = onClearAddon,
            itemPreview = {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pluginsRowGlass(shape = RoundedCornerShape(PluginsGlassTokens.RadiusIcon))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Widgets,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                    Column {
                        Text(
                            text = addon.displayTitle,
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "v${addon.manifest?.version ?: "1.0"}",
                            color = PluginsGlassTokens.TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Normal
                        )
                    }
                }
            }
        )
    }
}

@Composable
private fun Cs3Tab(
    navBarBottomInset: androidx.compose.ui.unit.Dp,
    repoUrlInput: String,
    onRepoUrlInputChange: (String) -> Unit,
    repos: List<Cs3Repo>,
    plugins: List<Cs3PluginState>,
    adultContentEnabled: Boolean,
    addingRepo: Boolean,
    installingPluginIds: Set<String>,
    statusDialogState: StatusDialogState?,
    onStatusDialogChange: (StatusDialogState?) -> Unit,
    onAlreadyInstalledAlert: (String, String) -> Unit,
    viewModel: Cs3AddonsViewModel,
    onRequestDeleteRepo: (Cs3Repo) -> Unit,
    onRequestRemovePlugin: (Cs3PluginState) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val clipboardManager = LocalClipboardManager.current
    var expandedPluginIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    // Installed plugins live in their own section at the top; the
    // repository lists below only show plugins that are not installed,
    // so an installed plugin never appears twice.
    val installedPlugins = remember(plugins) {
        plugins.filter { it.installed }.distinctBy { it.id }.sortedBy { it.name.lowercase() }
    }
    val availablePlugins = remember(plugins) {
        plugins.filter { !it.installed }
    }
    val pluginsByRepo = remember(repos, availablePlugins) {
        repos.map { repo -> repo to availablePlugins.filter { it.repoUrl == repo.url } }
    }
    val orphanPlugins = remember(repos, availablePlugins) {
        val repoUrls = repos.map { it.url }.toSet()
        availablePlugins.filter { it.repoUrl !in repoUrls }
    }

    fun install(plugin: Cs3PluginState) {
        viewModel.installPlugin(plugin) { success, msg ->
            onStatusDialogChange(
                if (success) {
                    StatusDialogState.Success(msg ?: plugin.name)
                } else {
                    StatusDialogState.Error(msg ?: "Failed to install ${plugin.name}")
                }
            )
        }
    }

    fun toggleProviders(pluginId: String) {
        expandedPluginIds = if (expandedPluginIds.contains(pluginId)) {
            expandedPluginIds - pluginId
        } else {
            expandedPluginIds + pluginId
        }
    }

    fun addRepo(url: String) {
        onStatusDialogChange(StatusDialogState.Installing)
        viewModel.addRepo(url) { success, msg ->
            onStatusDialogChange(
                if (success) {
                    onRepoUrlInputChange("")
                    StatusDialogState.Success(msg ?: url)
                } else {
                    StatusDialogState.Error(
                        message = msg ?: "Failed to add repository",
                        onRetry = { addRepo(url) }
                    )
                }
            )
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = rememberCenteredContentPadding(
            maxContentWidth = Dimens.maxWideContentWidth,
            baseStart = 20.dp,
            baseEnd = 20.dp,
            top = 16.dp,
            bottom = 24.dp + navBarBottomInset,
            includeRailClearance = false
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color.White.copy(alpha = 0.04f))
                    .border(0.5.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(20.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "ADD CS3 REPOSITORY",
                    style = TextStyle(
                        fontFamily = com.netvio.ui.theme.AppSmallFontFamily,
                        color = PluginsGlassTokens.TextTertiary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 1.1.sp
                    )
                )
                Text(
                    text = "Add a CloudStream (CS3) repository URL to install its providers.",
                    style = TextStyle(
                        fontFamily = com.netvio.ui.theme.AppFontFamily,
                        color = PluginsGlassTokens.TextSecondary,
                        fontSize = 12.sp
                    )
                )

                PluginsGlassInputField(
                    value = repoUrlInput,
                    onValueChange = onRepoUrlInputChange,
                    placeholder = "https://example.com/repo.json",
                    onPaste = {
                        val text = clipboardManager.getText()?.text
                        if (!text.isNullOrBlank()) {
                            onRepoUrlInputChange(text.trim())
                        }
                    },
                    onClear = { onRepoUrlInputChange("") },
                    modifier = Modifier.fillMaxWidth()
                )

                val installButtonState = when {
                    addingRepo || statusDialogState is StatusDialogState.Installing -> InstallButtonState.BUSY
                    repoUrlInput.isNotBlank() -> InstallButtonState.READY
                    else -> InstallButtonState.EMPTY
                }

                PluginsInstallButton(
                    state = installButtonState,
                    label = "Add repository",
                    onClick = {
                        val url = repoUrlInput.trim()
                        if (url.isNotBlank()) {
                            if (repos.any { it.url.equals(url, ignoreCase = true) }) {
                                onAlreadyInstalledAlert(
                                    "Repository Already Added",
                                    "The repository \"$url\" is already added on your device."
                                )
                            } else {
                                try { haptic.performHapticFeedback(HapticFeedbackType.LongPress) } catch (_: Exception) {}
                                addRepo(url)
                            }
                        }
                    }
                )
            }
        }

        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(ShapeL)
                    .background(NetvioColors.SurfaceLow)
                    .border(Dimens.HairlineWidth, NetvioColors.HairlineBorder, ShapeL)
                    .pluginsPressable(role = Role.Switch) { viewModel.setAdultContentEnabled(!adultContentEnabled) }
                    .padding(horizontal = Dimens.spacing16, vertical = Dimens.spacing12),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimens.spacing12)
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(Dimens.spacing2)
                ) {
                    Text(
                        text = "Adult content",
                        style = AppTypography.bodyMedium.copy(
                            color = NetvioColors.TextWhite96,
                            fontWeight = FontWeight.Medium
                        )
                    )
                    Text(
                        text = "Show adult CS3 providers and content",
                        style = AppTypography.bodySmall.copy(
                            color = NetvioColors.TextWhite54
                        )
                    )
                }

                PluginsGlassToggle(
                    checked = adultContentEnabled,
                    onCheckedChange = { viewModel.setAdultContentEnabled(it) }
                )
            }
        }

        if (installedPlugins.isNotEmpty()) {
            item(key = "installed-header") {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Installed CS3 plugins (${installedPlugins.size})",
                    style = AppGlassTypography.sectionLabel.copy(
                        color = NetvioColors.TextWhite45
                    ).tabularNumbers()
                )
                Text(
                    text = "On this device — tap a plugin for settings and providers",
                    style = AppGlassTypography.caption
                )
            }
            cs3PluginItems(
                plugins = installedPlugins,
                keyPrefix = "installed",
                installingPluginIds = installingPluginIds,
                expandedPluginIds = expandedPluginIds,
                onToggleProviders = ::toggleProviders,
                onInstall = ::install,
                viewModel = viewModel,
                onRequestRemove = onRequestRemovePlugin,
            )
        }

        item {
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "CS3 repositories (${repos.size})",
                    style = AppGlassTypography.sectionLabel.copy(
                        color = NetvioColors.TextWhite45
                    ).tabularNumbers()
                )

                if (repos.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minHeight = Dimens.minTouchTarget)
                            .pluginsPressable(scaleDown = 0.98f) {
                                try { haptic.performHapticFeedback(HapticFeedbackType.LongPress) } catch (_: Exception) {}
                                viewModel.refreshRepos()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .height(Dimens.spacing32)
                                .clip(ShapeFull)
                                .background(NetvioColors.SurfaceLow)
                                .border(
                                    Dimens.HairlineWidth,
                                    NetvioColors.HairlineBorder,
                                    ShapeFull
                                )
                                .padding(horizontal = Dimens.spacing12),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Dimens.spacing4)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Refresh,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = "Refresh",
                                    style = AppTypography.labelSmall.copy(
                                        color = NetvioColors.TextWhite96,
                                        fontWeight = FontWeight.Medium
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }

        if (repos.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 36.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .pluginsRowGlass(shape = RoundedCornerShape(PluginsGlassTokens.RadiusProviderIcon)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Public,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                        Text(
                            text = "No CS3 repositories yet",
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "Add a repository URL above to discover CS3 providers.",
                            color = PluginsGlassTokens.TextSecondary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Normal
                        )
                    }
                }
            }
        } else {
            items(repos.distinctBy { it.url }, key = { "repo:${it.url}" }) { repo ->
                val repoPluginCount = plugins.count { it.repoUrl == repo.url }
                val host = remember(repo.url) {
                    repo.url.removePrefix("https://").removePrefix("http://").substringBefore("/")
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = Dimens.spacing8),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Dimens.spacing12)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Public,
                        contentDescription = null,
                        tint = NetvioColors.TextWhite82,
                        modifier = Modifier.size(Dimens.iconM)
                    )

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(Dimens.spacing2)
                    ) {
                        Text(
                            text = repo.name.ifBlank { host },
                            style = AppTypography.bodyLarge.copy(
                                color = NetvioColors.TextWhite96,
                                fontWeight = FontWeight.Medium
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "$repoPluginCount plugins — $host",
                            style = AppTypography.bodySmall.copy(
                                color = NetvioColors.TextWhite54
                            ).tabularNumbers(),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(Dimens.minTouchTarget)
                            .clip(CircleShape)
                            .pluginsPressable(scaleDown = 0.98f) {
                                onRequestDeleteRepo(repo)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Delete,
                            contentDescription = "Delete repository",
                            tint = NetvioColors.TextWhite45,
                            modifier = Modifier.size(Dimens.iconM)
                        )
                    }
                }

                if (repo != repos.lastOrNull()) {
                    PluginsHairlineDivider()
                }
            }
        }

        item {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Available CS3 plugins (${availablePlugins.size})",
                style = AppGlassTypography.sectionLabel.copy(
                    color = NetvioColors.TextWhite45
                ).tabularNumbers()
            )
            Text(
                text = "From your repositories — install to use them",
                style = AppGlassTypography.caption
            )
        }

        if (availablePlugins.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 36.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .pluginsRowGlass(shape = RoundedCornerShape(PluginsGlassTokens.RadiusProviderIcon)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Extension,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                        Text(
                            text = if (installedPlugins.isEmpty()) "No CS3 plugins available" else "All plugins installed",
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = if (installedPlugins.isEmpty()) "Plugins from your repositories will appear here." else "Every plugin from your repositories is in the Installed section above.",
                            color = PluginsGlassTokens.TextSecondary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Normal
                        )
                    }
                }
            }
        } else {
            pluginsByRepo.forEach { (repo, repoPlugins) ->
                if (repoPlugins.isNotEmpty()) {
                    item(key = "repo-header:${repo.url}") {
                        Text(
                            text = repo.name.ifBlank { repo.url },
                            style = AppTypography.bodyMedium.copy(
                                color = NetvioColors.TextWhite72,
                                fontWeight = FontWeight.Medium
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(top = Dimens.spacing8)
                        )
                    }
                    cs3PluginItems(
                        plugins = repoPlugins,
                        keyPrefix = "plugin",
                        installingPluginIds = installingPluginIds,
                        expandedPluginIds = expandedPluginIds,
                        onToggleProviders = ::toggleProviders,
                        onInstall = ::install,
                        viewModel = viewModel,
                        onRequestRemove = onRequestRemovePlugin,
                    )
                }
            }
            if (orphanPlugins.isNotEmpty()) {
                item(key = "repo-header:available") {
                    Text(
                        text = "Available",
                        style = AppTypography.bodyMedium.copy(
                            color = NetvioColors.TextWhite72,
                            fontWeight = FontWeight.Medium
                        ),
                        modifier = Modifier.padding(top = Dimens.spacing8)
                    )
                }
                cs3PluginItems(
                    plugins = orphanPlugins,
                    keyPrefix = "plugin",
                    installingPluginIds = installingPluginIds,
                    expandedPluginIds = expandedPluginIds,
                    onToggleProviders = ::toggleProviders,
                    onInstall = ::install,
                    viewModel = viewModel,
                    onRequestRemove = onRequestRemovePlugin,
                )
            }
        }

        item {
            Spacer(modifier = Modifier.height(36.dp))
        }
    }
}

private fun LazyListScope.cs3PluginItems(
    plugins: List<Cs3PluginState>,
    keyPrefix: String,
    installingPluginIds: Set<String>,
    expandedPluginIds: Set<String>,
    onToggleProviders: (String) -> Unit,
    onInstall: (Cs3PluginState) -> Unit,
    viewModel: Cs3AddonsViewModel,
    onRequestRemove: (Cs3PluginState) -> Unit,
) {
    val rows = plugins.distinctBy { it.id }
    items(rows, key = { "$keyPrefix:${it.id}" }) { plugin ->
        Cs3PluginRow(
            plugin = plugin,
            isInstalling = installingPluginIds.contains(plugin.id),
            providersExpanded = expandedPluginIds.contains(plugin.id),
            onToggleProviders = { onToggleProviders(plugin.id) },
            onInstall = { onInstall(plugin) },
            viewModel = viewModel,
            onRequestRemove = { onRequestRemove(plugin) },
        )
        if (plugin != rows.lastOrNull()) {
            PluginsHairlineDivider()
        }
    }
}

@Composable
private fun Cs3PluginRow(
    plugin: Cs3PluginState,
    isInstalling: Boolean,
    providersExpanded: Boolean,
    onToggleProviders: () -> Unit,
    onInstall: () -> Unit,
    viewModel: Cs3AddonsViewModel,
    onRequestRemove: () -> Unit,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val hasUpdate = plugin.installed && (plugin.installedVersion?.let { it < plugin.version } ?: false)
    val rowAlpha = if (!plugin.installed || plugin.enabled) 1f else 0.55f

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(rowAlpha)
            .padding(vertical = Dimens.spacing8),
        verticalArrangement = Arrangement.spacedBy(Dimens.spacing8)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Dimens.spacing12)
        ) {
            if (!plugin.iconUrl.isNullOrBlank()) {
                AppAsyncImage(
                    model = plugin.iconUrl,
                    contentDescription = null,
                    titleForFallback = plugin.name,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(PluginsGlassTokens.RadiusProviderIcon))
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .pluginsRowGlass(shape = RoundedCornerShape(PluginsGlassTokens.RadiusProviderIcon)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Extension,
                        contentDescription = null,
                        tint = NetvioColors.TextWhite82,
                        modifier = Modifier.size(Dimens.iconM)
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(Dimens.spacing2)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Dimens.spacing8)
                ) {
                    Text(
                        text = plugin.name,
                        style = AppTypography.bodyLarge.copy(
                            color = NetvioColors.TextWhite96,
                            fontWeight = FontWeight.Medium
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Text(
                        text = "v${plugin.installedVersion ?: plugin.version}",
                        style = AppTypography.bodySmall.copy(
                            color = NetvioColors.TextWhite54
                        ).tabularNumbers(),
                        maxLines = 1,
                        softWrap = false
                    )
                }

                val metaParts = listOfNotNull(
                    plugin.language?.takeIf { it.isNotBlank() },
                    if (hasUpdate) "Update available: v${plugin.version}" else null
                )
                if (metaParts.isNotEmpty()) {
                    Text(
                        text = metaParts.joinToString(" — "),
                        style = AppTypography.bodySmall.copy(
                            color = NetvioColors.TextWhite54
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (!plugin.installed) {
                PluginsWhitePillButton(
                    text = "Install",
                    onClick = onInstall,
                    isLoading = isInstalling
                )
            } else {
                PluginsGlassToggle(
                    checked = plugin.enabled,
                    onCheckedChange = { viewModel.setPluginEnabled(plugin.id, it) },
                    modifier = Modifier.alpha(1f / rowAlpha)
                )
            }
        }

        val pluginDescription = plugin.description
        if (!pluginDescription.isNullOrBlank()) {
            Text(
                text = pluginDescription,
                style = AppTypography.bodySmall.copy(
                    color = NetvioColors.TextWhite54
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 56.dp)
            )
        }

        if (plugin.installed) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 56.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimens.spacing8)
            ) {
                if (hasUpdate) {
                    PluginsWhitePillButton(
                        text = "Update",
                        onClick = onInstall,
                        isLoading = isInstalling
                    )
                }

                if (plugin.providers.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minHeight = Dimens.minTouchTarget)
                            .pluginsPressable(scaleDown = 0.98f) { onToggleProviders() },
                        contentAlignment = Alignment.CenterStart
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Dimens.spacing4)
                        ) {
                            Text(
                                text = "Providers (${plugin.providers.size})",
                                style = AppTypography.labelMedium.copy(color = Color.White)
                            )
                            Icon(
                                imageVector = if (providersExpanded) {
                                    Icons.Outlined.KeyboardArrowDown
                                } else {
                                    Icons.AutoMirrored.Outlined.KeyboardArrowRight
                                },
                                contentDescription = if (providersExpanded) "Hide providers" else "Show providers",
                                tint = NetvioColors.TextWhite72,
                                modifier = Modifier.size(Dimens.iconS)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.weight(1f))

                Box(
                    modifier = Modifier
                        .size(Dimens.minTouchTarget)
                        .clip(CircleShape)
                        .pluginsPressable(scaleDown = 0.98f) {
                            try { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) } catch (_: Exception) {}
                            Cs3Manager.attachActivity(context.findActivity())
                            viewModel.openPluginSettings(plugin.id)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Settings,
                        contentDescription = "Plugin settings",
                        tint = NetvioColors.TextWhite72,
                        modifier = Modifier.size(Dimens.iconM)
                    )
                }

                Box(
                    modifier = Modifier
                        .size(Dimens.minTouchTarget)
                        .clip(CircleShape)
                        .pluginsPressable(scaleDown = 0.98f) { onRequestRemove() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Delete,
                        contentDescription = "Remove plugin",
                        tint = NetvioColors.TextWhite45,
                        modifier = Modifier.size(Dimens.iconM)
                    )
                }
            }

            if (providersExpanded && plugin.providers.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 56.dp),
                    verticalArrangement = Arrangement.spacedBy(Dimens.spacing4)
                ) {
                    plugin.providers.forEach { provider ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .alpha(if (provider.enabled) 1f else 0.55f)
                                .padding(vertical = Dimens.spacing4),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Dimens.spacing12)
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(Dimens.spacing2)
                            ) {
                                Text(
                                    text = provider.name,
                                    style = AppTypography.bodyMedium.copy(
                                        color = NetvioColors.TextWhite96
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val providerMeta = listOfNotNull(
                                    provider.lang?.takeIf { it.isNotBlank() },
                                    provider.supportedTypes.takeIf { it.isNotEmpty() }?.joinToString(", ")
                                )
                                if (providerMeta.isNotEmpty()) {
                                    Text(
                                        text = providerMeta.joinToString(" — "),
                                        style = AppTypography.bodySmall.copy(
                                            color = NetvioColors.TextWhite54
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }

                            PluginsGlassToggle(
                                checked = provider.enabled,
                                onCheckedChange = { viewModel.setProviderEnabled(plugin.id, provider.name, it) },
                                modifier = Modifier.alpha(1f / rowAlpha)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AddonsTab(
    navBarBottomInset: androidx.compose.ui.unit.Dp,
    addonUrlInput: String,
    onAddonUrlInputChange: (String) -> Unit,
    addons: List<ManagedAddon>,
    statusDialogState: StatusDialogState?,
    onStatusDialogChange: (StatusDialogState?) -> Unit,
    onAlreadyInstalledAlert: (String, String) -> Unit,
    isRefreshing: Boolean,
    p2pStreamsEnabled: Boolean,
    hasActiveDebrid: Boolean,
    debridStreamsFirst: Boolean,
    viewModel: Cs3AddonsViewModel,
    onShowToast: (String) -> Unit,
    onRequestDeleteAddon: (ManagedAddon) -> Unit,
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val clipboardManager = LocalClipboardManager.current
    val isAmoled = LocalAmoledMode.current

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = rememberCenteredContentPadding(
            maxContentWidth = Dimens.maxWideContentWidth,
            baseStart = 20.dp,
            baseEnd = 20.dp,
            top = 16.dp,
            bottom = 24.dp + navBarBottomInset,
            includeRailClearance = false
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "ADD STREMIO ADDON",
                    style = TextStyle(
                        fontFamily = com.netvio.ui.theme.AppSmallFontFamily,
                        color = PluginsGlassTokens.TextTertiary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 1.1.sp
                    )
                )
                Text(
                    text = "Install any Stremio HTTP addon (manifest.json or stremio://) or paste a stream badge pack URL (Xperience / FR-Badges JSON or GitHub repo).",
                    style = TextStyle(
                        fontFamily = com.netvio.ui.theme.AppFontFamily,
                        color = PluginsGlassTokens.TextSecondary,
                        fontSize = 12.sp
                    )
                )

                PluginsGlassInputField(
                    value = addonUrlInput,
                    onValueChange = onAddonUrlInputChange,
                    placeholder = "https://addon.example.com/manifest.json",
                    onPaste = {
                        val text = clipboardManager.getText()?.text
                        if (!text.isNullOrBlank()) {
                            onAddonUrlInputChange(text.trim())
                        }
                    },
                    onClear = { onAddonUrlInputChange("") },
                    modifier = Modifier.fillMaxWidth()
                )

                val installButtonState = when {
                    statusDialogState is StatusDialogState.Installing -> InstallButtonState.BUSY
                    addonUrlInput.isNotBlank() -> InstallButtonState.READY
                    else -> InstallButtonState.EMPTY
                }

                PluginsInstallButton(
                    state = installButtonState,
                    label = "Install addon",
                    onClick = {
                        val url = addonUrlInput.trim()
                        if (url.isNotBlank()) {
                            if (addons.any { it.manifestUrl.trim().equals(url, ignoreCase = true) }) {
                                onAlreadyInstalledAlert(
                                    "Addon Already Installed",
                                    "The addon from \"$url\" is already installed on your device."
                                )
                            } else {
                                try { haptic.performHapticFeedback(HapticFeedbackType.LongPress) } catch (_: Exception) {}
                                onStatusDialogChange(StatusDialogState.Installing)
                                viewModel.installAddon(url) { success, msg ->
                                    onStatusDialogChange(
                                        if (success) {
                                            onAddonUrlInputChange("")
                                            StatusDialogState.Success(msg ?: url)
                                        } else {
                                            StatusDialogState.Error(
                                                message = msg ?: "Failed to install addon",
                                                onRetry = {
                                                    onStatusDialogChange(StatusDialogState.Installing)
                                                    viewModel.installAddon(url) { s, m ->
                                                        onStatusDialogChange(
                                                            if (s) {
                                                                onAddonUrlInputChange("")
                                                                StatusDialogState.Success(m ?: url)
                                                            } else {
                                                                StatusDialogState.Error(m ?: "Failed to install addon")
                                                            }
                                                        )
                                                    }
                                                }
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    }
                )
            }
        }

        item {
            Column(modifier = Modifier.fillMaxWidth()) {
                SettingsV3SectionLabel(
                    title = "Stream routing",
                    topSpacing = 4.dp
                )
                SettingsV3Slab(isAmoled = isAmoled) {
                    SettingsV3ToggleRow(
                        title = "Allow P2P torrent streams",
                        subtitle = when {
                            p2pStreamsEnabled -> "Streams torrents directly from peers (or Debrid when linked)."
                            hasActiveDebrid -> "Peer swarm off · Direct HTTPS & Debrid-cached only"
                            else -> "P2P off · Direct HTTPS / HLS servers only"
                        },
                        checked = p2pStreamsEnabled,
                        onCheckedChange = { enabled ->
                            viewModel.setP2pStreamsEnabled(enabled)
                        }
                    )
                    SettingsV3Divider(startIndent = SettingsV3Tokens.DividerInset)
                    SettingsV3ToggleRow(
                        title = "Debrid streams first",
                        subtitle = when {
                            !hasActiveDebrid -> "Connect Debrid in Settings to prioritize cached streams."
                            debridStreamsFirst -> "Cached Debrid streams appear at the top, then addon order."
                            else -> "Sources follow your installed addon order and quality."
                        },
                        checked = debridStreamsFirst,
                        onCheckedChange = { enabled ->
                            viewModel.setDebridStreamsFirst(enabled)
                        }
                    )
                }
            }
        }

        item {
            Column(modifier = Modifier.fillMaxWidth()) {
                SettingsV3SectionLabel(
                    title = "Badge packs",
                    topSpacing = 4.dp
                )
                SettingsV3Slab(isAmoled = isAmoled) {
                    StreamBadgesSettingsSection(isAmoled = isAmoled)
                }
            }
        }

        item {
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Installed Stremio addons (${addons.distinctBy { it.manifestUrl }.size})",
                    style = AppGlassTypography.sectionLabel.copy(
                        color = NetvioColors.TextWhite45
                    ).tabularNumbers()
                )

                if (addons.isNotEmpty()) {
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minHeight = Dimens.minTouchTarget)
                            .pluginsPressable(enabled = !isRefreshing, scaleDown = 0.98f) {
                                try { haptic.performHapticFeedback(HapticFeedbackType.LongPress) } catch (_: Exception) {}
                                onStatusDialogChange(StatusDialogState.Installing)
                                viewModel.updateAllAddons { success, msg ->
                                    onStatusDialogChange(if (success) StatusDialogState.Success(msg ?: "Addons updated") else StatusDialogState.Error(msg ?: "Failed to update addons"))
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .height(Dimens.spacing32)
                                .clip(ShapeFull)
                                .background(NetvioColors.SurfaceLow)
                                .border(
                                    Dimens.HairlineWidth,
                                    NetvioColors.HairlineBorder,
                                    ShapeFull
                                )
                                .padding(horizontal = Dimens.spacing12),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Dimens.spacing4)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Sync,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = "Update all",
                                    style = AppTypography.labelSmall.copy(
                                        color = NetvioColors.TextWhite96,
                                        fontWeight = FontWeight.Medium
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }

        if (addons.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 36.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .pluginsRowGlass(shape = RoundedCornerShape(PluginsGlassTokens.RadiusProviderIcon)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Widgets,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                        Text(
                            text = "No Stremio addons installed",
                            color = Color.White,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "Add a manifest URL above to install community addons.",
                            color = PluginsGlassTokens.TextSecondary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Normal
                        )
                    }
                }
            }
        } else {
            val distinctAddons = addons.distinctBy { it.manifestUrl }
            itemsIndexed(distinctAddons, key = { _, addon -> addon.manifestUrl }) { addonIndex, addon ->
                val isEnabled = addon.enabled
                val rowAlpha = if (isEnabled) 1f else 0.55f

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateItem()
                        .alpha(rowAlpha)
                        .padding(vertical = Dimens.spacing8),
                    verticalArrangement = Arrangement.spacedBy(Dimens.spacing4)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Dimens.spacing12)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Widgets,
                            contentDescription = null,
                            tint = NetvioColors.TextWhite82,
                            modifier = Modifier.size(Dimens.iconM)
                        )

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(Dimens.spacing2)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Dimens.spacing8)
                            ) {
                                Text(
                                    text = addon.displayTitle,
                                    style = AppTypography.bodyLarge.copy(
                                        color = NetvioColors.TextWhite96,
                                        fontWeight = FontWeight.Medium
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                val vStr = "v${addon.manifest?.version ?: "1.0"}"
                                Text(
                                    text = vStr,
                                    style = AppTypography.bodySmall.copy(
                                        color = NetvioColors.TextWhite54
                                    ).tabularNumbers(),
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }

                            val desc = addon.manifest?.description
                            if (!desc.isNullOrBlank()) {
                                Text(
                                    text = desc,
                                    style = AppTypography.bodySmall.copy(
                                        color = NetvioColors.TextWhite54
                                    ),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        PluginsGlassToggle(
                            checked = isEnabled,
                            onCheckedChange = { viewModel.toggleAddon(addon.manifestUrl, it) },
                            modifier = Modifier.alpha(1f / rowAlpha)
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = Dimens.spacing32),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(Dimens.minTouchTarget)
                                .clip(CircleShape)
                                .pluginsPressable(enabled = addonIndex > 0, scaleDown = 0.98f) {
                                    try { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) } catch (_: Exception) {}
                                    viewModel.moveAddonUp(addon.manifestUrl)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.KeyboardArrowUp,
                                contentDescription = "Move addon up",
                                tint = if (addonIndex > 0) NetvioColors.TextWhite72 else NetvioColors.TextWhite45.copy(alpha = 0.45f),
                                modifier = Modifier.size(Dimens.iconM)
                            )
                        }

                        Box(
                            modifier = Modifier
                                .size(Dimens.minTouchTarget)
                                .clip(CircleShape)
                                .pluginsPressable(enabled = addonIndex < distinctAddons.lastIndex, scaleDown = 0.98f) {
                                    try { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) } catch (_: Exception) {}
                                    viewModel.moveAddonDown(addon.manifestUrl)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.KeyboardArrowDown,
                                contentDescription = "Move addon down",
                                tint = if (addonIndex < distinctAddons.lastIndex) NetvioColors.TextWhite72 else NetvioColors.TextWhite45.copy(alpha = 0.45f),
                                modifier = Modifier.size(Dimens.iconM)
                            )
                        }

                        if (addon.manifest?.behaviorHints?.configurable == true) {
                            Box(
                                modifier = Modifier
                                    .size(Dimens.minTouchTarget)
                                    .clip(CircleShape)
                                    .pluginsPressable(scaleDown = 0.98f) {
                                        try { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) } catch (_: Exception) {}
                                        val baseUrl = addonTransportBaseUrl(addon.manifestUrl)
                                        val query = addon.manifestUrl.substringAfter("?", "")
                                        val configUrl = if (query.isNotBlank()) "$baseUrl/configure?$query" else "$baseUrl/configure"
                                        try {
                                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(configUrl)).apply {
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                            context.startActivity(intent)
                                        } catch (e: Exception) {
                                            onShowToast("Could not open configuration: ${e.message}")
                                        }
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Settings,
                                    contentDescription = "Configure Addon",
                                    tint = NetvioColors.TextWhite72,
                                    modifier = Modifier.size(Dimens.iconM)
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .size(Dimens.minTouchTarget)
                                .clip(CircleShape)
                                .pluginsPressable(scaleDown = 0.98f) {
                                    try { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) } catch (_: Exception) {}
                                    viewModel.refreshAddon(addon.manifestUrl)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Sync,
                                contentDescription = "Update Addon",
                                tint = NetvioColors.TextWhite72,
                                modifier = Modifier.size(Dimens.iconM)
                            )
                        }

                        Box(
                            modifier = Modifier
                                .size(Dimens.minTouchTarget)
                                .clip(CircleShape)
                                .pluginsPressable(scaleDown = 0.98f) {
                                    onRequestDeleteAddon(addon)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Delete,
                                contentDescription = "Uninstall Addon",
                                tint = NetvioColors.TextWhite45,
                                modifier = Modifier.size(Dimens.iconM)
                            )
                        }
                    }
                }

                if (addonIndex < distinctAddons.lastIndex) {
                    PluginsHairlineDivider()
                }
            }
        }

        item {
            Spacer(modifier = Modifier.height(36.dp))
        }
    }
}

/**
 * Two text tabs: "CS3", "Addons".
 * Left aligned, 22dp spacing between tabs, 13sp medium.
 * Underline dynamically glides and stretches with PagerState touch scroll position.
 */
@Composable
private fun HubTabRow(
    pagerState: PagerState,
    onSelectTab: (Cs3AddonsTab) -> Unit,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    // Initialize with calibrated defaults in px so GPU underline renders cleanly on frame 0
    val tabPositionsPx = remember {
        mutableStateMapOf<Int, Pair<Float, Float>>()
    }

    val continuousPosition = (pagerState.currentPage + pagerState.currentPageOffsetFraction)
        .coerceIn(0f, (Cs3AddonsTab.entries.size - 1).toFloat())

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = Dimens.maxWideContentWidth)
                .fillMaxWidth()
                .adaptiveHorizontalSafePadding(baseStart = Dimens.spacing20, baseEnd = Dimens.spacing20, includeRailClearance = false),
            horizontalArrangement = Arrangement.spacedBy(Dimens.spacing24),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Cs3AddonsTab.entries.forEachIndexed { index, tab ->
                val tabDistance = kotlin.math.abs(continuousPosition - index)
                val activeRatio = (1f - tabDistance).coerceIn(0f, 1f)
                val textAlpha = 0.45f + (0.55f * activeRatio)
                val textColor = Color.White.copy(alpha = textAlpha)

                Box(
                    modifier = Modifier
                        .heightIn(min = Dimens.minTouchTarget)
                        .onGloballyPositioned { coords ->
                            val xPx = coords.positionInParent().x
                            val wPx = coords.size.width.toFloat()
                            if (wPx > 0f) {
                                tabPositionsPx[index] = xPx to wPx
                            }
                        }
                        .pluginsPressable(scaleDown = 0.98f) {
                            try { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) } catch (_: Exception) {}
                            onSelectTab(tab)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = tab.label,
                        style = AppTypography.bodySmall.copy(
                            color = textColor,
                            fontWeight = FontWeight.Medium
                        )
                    )
                }
            }
        }

        // Underline and Hairline container
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(Dimens.spacing2)
        ) {
            // Full width hairline divider
            HorizontalDivider(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter),
                thickness = Dimens.HairlineWidth,
                color = NetvioColors.HairlineDivider
            )

            // Inner container aligned identically to the centered tab row
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .widthIn(max = Dimens.maxWideContentWidth)
                    .fillMaxWidth()
                    .adaptiveHorizontalSafePadding(baseStart = Dimens.spacing20, baseEnd = Dimens.spacing20, includeRailClearance = false)
            ) {
                val baseIndex = continuousPosition.toInt().coerceIn(0, Cs3AddonsTab.entries.size - 1)
                val nextIndex = (baseIndex + 1).coerceIn(0, Cs3AddonsTab.entries.size - 1)
                val fraction = if (reduceMotion) 0f else (continuousPosition - baseIndex).coerceIn(0f, 1f)

                val baseTab = tabPositionsPx[baseIndex]
                val nextTab = tabPositionsPx[nextIndex]

                val targetOffsetPx = if (baseTab != null && nextTab != null) {
                    baseTab.first + (nextTab.first - baseTab.first) * fraction
                } else baseTab?.first ?: 0f

                val targetWidthPx = if (baseTab != null && nextTab != null) {
                    baseTab.second + (nextTab.second - baseTab.second) * fraction
                } else baseTab?.second ?: 0f

                if (targetWidthPx > 0f) {
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(Dimens.spacing2)
                            .graphicsLayer {
                                val dpOnePx = with(density) { 1.dp.toPx() }.coerceAtLeast(1f)
                                translationX = targetOffsetPx
                                scaleX = targetWidthPx / dpOnePx
                                transformOrigin = TransformOrigin(0f, 0.5f)
                            }
                            .background(Color.White)
                    )
                }
            }
        }
    }
}
