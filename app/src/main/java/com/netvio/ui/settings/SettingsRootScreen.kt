package com.netvio.ui.settings

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.netvio.data.profile.ProfileManager
import com.netvio.ui.components.tvFocusable
import com.netvio.ui.profile.AvatarWithThinRing
import com.netvio.ui.profile.ProfileGlassChip
import com.netvio.ui.profile.ProfileGlassPill
import com.netvio.ui.profile.ProfileManagementSheet
import com.netvio.ui.profile.SettingsHairlineRow
import com.netvio.ui.settings.components.GoogleCloudAccountCard
import com.netvio.ui.settings.components.settingsPressable
import com.netvio.ui.settings.models.SettingsCategory
import com.netvio.ui.settings.models.SettingsPage
import com.netvio.ui.settings.models.isVisibleFor
import com.netvio.ui.settings.search.SettingsSearchBar
import com.netvio.ui.settings.search.getAllSettingsSearchEntries
import com.netvio.ui.theme.AppFontFamily
import com.netvio.ui.theme.AppGlassTypography
import com.netvio.ui.theme.AppTypography
import com.netvio.ui.theme.Dimens
import com.netvio.ui.theme.NetvioColors
import com.netvio.ui.theme.NetvioMotionTokens
import com.netvio.ui.theme.LocalAmoledMode
import com.netvio.ui.theme.LocalReduceMotion
import com.netvio.ui.theme.LocalNavigationLayout
import com.netvio.ui.theme.Motion
import com.netvio.ui.theme.ShapeCard
import com.netvio.ui.theme.ShapeM
import com.netvio.ui.theme.gpuStaggeredEntrance
import com.netvio.ui.theme.rememberCenteredContentPadding
import com.netvio.ui.theme.tabularNumbers

@Composable
fun SettingsRootScreen(
    onNavigateToPage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val profileManager = remember { ProfileManager.getInstance(context) }
    val activeProfile by profileManager.activeProfile.collectAsState()
    val tvManager = remember { com.netvio.data.tv.TvCompanionManager.getInstance(context) }
    val tvConnectionState by tvManager.connectionState.collectAsState()
    val tvConnectedDevice by tvManager.connectedTv.collectAsState()
    val tvSavedDevice by tvManager.savedTv.collectAsState()

    val isAmoled = LocalAmoledMode.current
    val reduceMotion = LocalReduceMotion.current

    var showProfileSheet by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }

    val allSearchEntries = remember { getAllSettingsSearchEntries() }
    val filteredSearchEntries = remember(searchQuery, activeProfile) {
        if (searchQuery.isBlank()) {
            emptyList()
        } else {
            val q = searchQuery.trim().lowercase()
            allSearchEntries.filter { entry ->
                entry.page.isVisibleFor(activeProfile) && entry.searchableText.contains(q)
            }
        }
    }

    // One-shot GPU entrance tracking across scroll/subpage returns
    val revealedKeys = remember { mutableSetOf<Any>() }
    var hasAnimatedHeader by rememberSaveable { mutableStateOf(false) }
    var headerTriggered by remember { mutableStateOf(hasAnimatedHeader || reduceMotion) }

    LaunchedEffect(Unit) {
        if (!hasAnimatedHeader && !reduceMotion) {
            headerTriggered = true
            hasAnimatedHeader = true
        }
    }

    val headerAlpha by animateFloatAsState(
        targetValue = if (headerTriggered || hasAnimatedHeader || reduceMotion) 1f else 0f,
        animationSpec = if (reduceMotion) snap() else tween(durationMillis = Motion.DurationEnter, easing = Motion.EaseOutQuint),
        label = "headerAlpha"
    )
    val headerTranslationY by animateFloatAsState(
        targetValue = if (headerTriggered || hasAnimatedHeader || reduceMotion) 0f else 10f,
        animationSpec = if (reduceMotion) snap() else NetvioMotionTokens.SpringSnappy,
        label = "headerTranslationY"
    )

    val backgroundColor = if (isAmoled) NetvioColors.AmoledBackground else NetvioColors.Background

    val navLayout = LocalNavigationLayout.current
    val navBarBottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val listBottomPadding = if (navLayout.hasBottomNav) {
        Dimens.bottomClearanceFloating + Dimens.spacing24 + navBarBottomInset
    } else {
        Dimens.spacing24 + navBarBottomInset
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(backgroundColor)
            .then(
                if (!isAmoled) {
                    Modifier.drawBehind {
                        val maxDim = maxOf(size.width, size.height)
                        drawRect(
                            brush = Brush.radialGradient(
                                0.00f to NetvioColors.AmbientIndigo.copy(alpha = 0.14f),
                                0.45f to NetvioColors.AmbientIndigo.copy(alpha = 0.06f),
                                0.80f to Color.Transparent,
                                center = Offset(size.width * 0.90f, size.height * 0.15f),
                                radius = maxDim * 0.90f
                            )
                        )
                    }
                } else Modifier
            )
    ) {
        val centeredPadding = rememberCenteredContentPadding(
            maxContentWidth = Dimens.maxContentWidth,
            bottom = listBottomPadding
        )
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = centeredPadding
        ) {
            // 1. Headline "Settings"
            item(key = "header_title") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = Dimens.spacing20)
                        .padding(top = Dimens.spacing24, bottom = Dimens.spacing16)
                        .graphicsLayer {
                            alpha = headerAlpha
                            translationY = headerTranslationY * density
                        }
                ) {
                    Text(
                        text = "Settings",
                        style = TextStyle(
                            fontFamily = AppFontFamily,
                            fontWeight = FontWeight.Medium,
                            fontSize = 38.sp,
                            lineHeight = 40.sp,
                            letterSpacing = (-0.8).sp,
                            color = NetvioColors.TextWhite96
                        ),
                        modifier = Modifier.semantics { heading() }
                    )
                }
            }

            // 2. Search Field
            item(key = "header_search") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Dimens.spacing20)
                        .padding(bottom = Dimens.spacing20)
                        .graphicsLayer {
                            alpha = headerAlpha
                            translationY = headerTranslationY * density
                        }
                ) {
                    SettingsSearchBar(
                        query = searchQuery,
                        onQueryChange = { searchQuery = it }
                    )
                }
            }

            // Search Results Mode
            if (searchQuery.isNotBlank()) {
                if (filteredSearchEntries.isEmpty()) {
                    item(key = "search_empty") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Dimens.spacing20, vertical = Dimens.spacing48),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = "No matching settings",
                                style = AppTypography.titleSmall.copy(color = NetvioColors.TextWhite96),
                                textAlign = TextAlign.Center
                            )

                            Spacer(modifier = Modifier.height(Dimens.spacing8))

                            Text(
                                text = "Try searching for playback, card scale, or plugins",
                                style = AppGlassTypography.caption,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                } else {
                    items(filteredSearchEntries, key = { "search_${it.id}" }) { entry ->
                        Box(modifier = Modifier.animateItem()) {
                            Column {
                                SettingsHairlineRow(
                                    title = entry.title,
                                    subtitle = "${entry.page.title}: ${entry.description}",
                                    icon = entry.icon,
                                    onClick = {
                                        searchQuery = ""
                                        onNavigateToPage(entry.page.route)
                                    }
                                )
                                SettingsRowHairline()
                            }
                        }
                    }
                }
            } else {
                // Normal Hub Categories Mode

                // 3. Account Row
                item(key = "account_row") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .gpuStaggeredEntrance(
                                key = "account_row",
                                index = 0,
                                revealedKeys = revealedKeys
                            )
                    ) {
                        SettingsRowHairline()

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(ShapeM)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .settingsPressable(
                                        scaleDown = NetvioMotionTokens.PressScaleCard,
                                        role = Role.Button,
                                        onClickLabel = "Switch or manage accounts",
                                        onClick = { showProfileSheet = true }
                                    )
                                    .padding(horizontal = Dimens.spacing20, vertical = Dimens.spacing16)
                                    .tvFocusable(shape = ShapeM),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                AvatarWithThinRing(
                                    avatarId = activeProfile.avatarId,
                                    avatarSize = 50.dp,
                                    ringGap = Dimens.spacing4,
                                    ringBorderWidth = Dimens.HairlineWidth,
                                    ringColor = Color.White.copy(alpha = 0.30f)
                                )

                                Spacer(modifier = Modifier.width(Dimens.spacing16))

                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(Dimens.spacing8)
                                    ) {
                                        Text(
                                            text = activeProfile.name,
                                            style = AppTypography.titleMedium.copy(
                                                fontWeight = FontWeight.Medium,
                                                color = NetvioColors.TextWhite96
                                            ),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )

                                        ProfileGlassChip(
                                            text = if (activeProfile.isKids) "Kids" else activeProfile.type.displayName,
                                            showLockIcon = activeProfile.isPinLocked
                                        )
                                    }

                                    Spacer(modifier = Modifier.height(Dimens.spacing4))

                                    Text(
                                        text = "Switch or manage accounts",
                                        style = AppGlassTypography.caption,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }

                                Spacer(modifier = Modifier.width(Dimens.spacing12))

                                ProfileGlassPill(
                                    text = "Switch",
                                    onClick = { showProfileSheet = true },
                                    visualHeight = 32.dp,
                                    horizontalPadding = Dimens.spacing16,
                                    fontSize = 13
                                )
                            }
                        }

                        SettingsRowHairline()

                        Spacer(modifier = Modifier.height(Dimens.spacing20))
                    }
                }

                // 3b. Google Cloud Sync Card
                item(key = "google_cloud_sync_card") {
                    Box(
                        modifier = Modifier
                            .padding(horizontal = Dimens.spacing20)
                            .padding(bottom = Dimens.spacing24)
                            .gpuStaggeredEntrance(
                                key = "google_cloud_sync_card",
                                index = 1,
                                revealedKeys = revealedKeys
                            )
                    ) {
                        GoogleCloudAccountCard()
                    }
                }

                // 4. Settings Groups

                // Group 1: General
                item(key = "group_general_header") {
                    SettingsSectionHeader(title = SettingsCategory.General.title)
                }

                item(key = "row_playback") {
                    Box(
                        modifier = Modifier.gpuStaggeredEntrance(
                            key = "row_playback",
                            index = 2,
                            revealedKeys = revealedKeys
                        )
                    ) {
                        SettingsHairlineRow(
                            title = SettingsPage.Playback.title,
                            subtitle = SettingsPage.Playback.subtitle,
                            icon = SettingsPage.Playback.icon,
                            onClick = { onNavigateToPage(SettingsPage.Playback.route) }
                        )
                    }
                    SettingsRowHairline()
                }

                item(key = "row_appearance") {
                    Box(
                        modifier = Modifier.gpuStaggeredEntrance(
                            key = "row_appearance",
                            index = 3,
                            revealedKeys = revealedKeys
                        )
                    ) {
                        SettingsHairlineRow(
                            title = SettingsPage.Appearance.title,
                            subtitle = SettingsPage.Appearance.subtitle,
                            icon = SettingsPage.Appearance.icon,
                            onClick = { onNavigateToPage(SettingsPage.Appearance.route) }
                        )
                    }
                    SettingsRowHairline()
                }

                item(key = "row_catalogs") {
                    Box(
                        modifier = Modifier.gpuStaggeredEntrance(
                            key = "row_catalogs",
                            index = 4,
                            revealedKeys = revealedKeys
                        )
                    ) {
                        SettingsHairlineRow(
                            title = SettingsPage.Catalogs.title,
                            subtitle = SettingsPage.Catalogs.subtitle,
                            icon = SettingsPage.Catalogs.icon,
                            onClick = { onNavigateToPage(SettingsPage.Catalogs.route) }
                        )
                    }
                    SettingsRowHairline()
                    Spacer(modifier = Modifier.height(Dimens.spacing24))
                }

                // Group 2: Ecosystem & Plugins (Hidden for Kids)
                if (SettingsPage.Plugins.isVisibleFor(activeProfile)) {
                    item(key = "group_ecosystem_header") {
                        SettingsSectionHeader(title = SettingsCategory.Ecosystem.title)
                    }

                    item(key = "row_integrations") {
                        Box(
                            modifier = Modifier.gpuStaggeredEntrance(
                                key = "row_integrations",
                                index = 5,
                                revealedKeys = revealedKeys
                            )
                        ) {
                            SettingsHairlineRow(
                                title = SettingsPage.Integrations.title,
                                subtitle = SettingsPage.Integrations.subtitle,
                                icon = SettingsPage.Integrations.icon,
                                onClick = { onNavigateToPage(SettingsPage.Integrations.route) }
                            )
                        }
                        SettingsRowHairline()
                    }

                    item(key = "row_plugins") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .gpuStaggeredEntrance(
                                    key = "row_plugins",
                                    index = 6,
                                    revealedKeys = revealedKeys
                                )
                                .clip(ShapeCard)
                        ) {
                            SettingsHairlineRow(
                                title = SettingsPage.Plugins.title,
                                subtitle = SettingsPage.Plugins.subtitle,
                                icon = SettingsPage.Plugins.icon,
                                contentPadding = PaddingValues(horizontal = Dimens.spacing20, vertical = Dimens.spacing16),
                                onClick = {
                                    onNavigateToPage(SettingsPage.Plugins.route)
                                }
                            )
                        }
                        SettingsRowHairline()
                    }

                    item(key = "row_tv_companion") {
                        Box(
                            modifier = Modifier.gpuStaggeredEntrance(
                                key = "row_tv_companion",
                                index = 7,
                                revealedKeys = revealedKeys
                            )
                        ) {
                            val tvSubtitle = when {
                                tvConnectionState == com.netvio.data.tv.TvConnectionState.CONNECTED && tvConnectedDevice != null ->
                                    "Connected · ${tvConnectedDevice?.name}"
                                tvConnectionState == com.netvio.data.tv.TvConnectionState.RECONNECTING && tvSavedDevice != null ->
                                    "Reconnecting to ${tvSavedDevice?.name}…"
                                tvSavedDevice != null ->
                                    "Paired · ${tvSavedDevice?.name}"
                                else -> SettingsPage.TvCompanion.subtitle
                            }
                            SettingsHairlineRow(
                                title = SettingsPage.TvCompanion.title,
                                subtitle = tvSubtitle,
                                icon = SettingsPage.TvCompanion.icon,
                                onClick = { onNavigateToPage(SettingsPage.TvCompanion.route) }
                            )
                        }
                        Spacer(modifier = Modifier.height(Dimens.spacing24))
                    }
                }

                // Group 3: Advanced
                item(key = "group_advanced_header") {
                    SettingsSectionHeader(title = SettingsCategory.Advanced.title)
                }

                item(key = "row_storage") {
                    Box(
                        modifier = Modifier.gpuStaggeredEntrance(
                            key = "row_storage",
                            index = 7,
                            revealedKeys = revealedKeys
                        )
                    ) {
                        SettingsHairlineRow(
                            title = SettingsPage.Storage.title,
                            subtitle = SettingsPage.Storage.subtitle,
                            icon = SettingsPage.Storage.icon,
                            onClick = { onNavigateToPage(SettingsPage.Storage.route) }
                        )
                    }
                    Spacer(modifier = Modifier.height(Dimens.spacing24))
                }

                // App version caption
                item(key = "app_version_caption") {
                    val appVersionCaption = remember(context) {
                        try {
                            val ver = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
                            "Netvio v$ver (Production)"
                        } catch (_: Exception) {
                            "Netvio (Production)"
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = Dimens.spacing12),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = appVersionCaption,
                            style = AppTypography.labelSmall.tabularNumbers().copy(
                                color = NetvioColors.TextWhite42
                            )
                        )
                    }
                }
            }
        }
    }

    if (showProfileSheet) {
        ProfileManagementSheet(
            onDismiss = { showProfileSheet = false }
        )
    }
}

/**
 * Clean sentence-case section label followed by a 0.5dp hairline divider.
 */
@Composable
private fun SettingsSectionHeader(
    title: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Dimens.spacing20)
    ) {
        Text(
            text = title,
            style = AppGlassTypography.sectionLabel,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { heading() }
        )

        Spacer(modifier = Modifier.height(Dimens.spacing8))

        HorizontalDivider(
            thickness = Dimens.HairlineWidth,
            color = NetvioColors.HairlineDivider
        )
    }
}

/**
 * Hairline separator between setting rows.
 */
@Composable
private fun SettingsRowHairline() {
    Box(modifier = Modifier.padding(horizontal = Dimens.spacing20)) {
        HorizontalDivider(
            thickness = Dimens.HairlineWidth,
            color = NetvioColors.HairlineDivider
        )
    }
}
