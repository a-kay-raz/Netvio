package com.netvio.ui.settings.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.netvio.ui.components.NetvioGlassDialog
import com.netvio.ui.components.NuvioLoadingIndicator
import com.netvio.ui.settings.components.SettingsResetPill
import com.netvio.ui.settings.components.SettingsScaffold
import com.netvio.ui.settings.components.settingsPressable
import com.netvio.ui.theme.AppFontFamily
import com.netvio.ui.theme.AppHeadingFontFamily
import com.netvio.ui.theme.Dimens
import com.netvio.ui.theme.NetvioColors
import com.netvio.ui.theme.ShapeL
import com.netvio.ui.theme.ShapeM

private enum class CatalogManagerTab {
    ON_HOME,
    NOT_ON_HOME
}

/**
 * Catalog Manager (Settings -> Catalog Manager).
 *
 * On Home: the catalog rows shown on Home, in the order Home draws them.
 * Move them with the arrow buttons, hide a row with the eye button, or
 * rename it with the pencil. Hiding a row never disables or uninstalls
 * its addon, and hidden catalogs stay searchable.
 * Not on Home: the remaining catalogs, grouped by addon.
 */
@Composable
fun CatalogManagerPage(
    onBack: () -> Unit,
    viewModel: CatalogManagerViewModel = viewModel(),
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val onHomeItems by viewModel.onHomeItems.collectAsState()
    val notOnHomeItems by viewModel.notOnHomeItems.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()

    var selectedTab by remember { mutableStateOf(CatalogManagerTab.ON_HOME) }
    var searchQuery by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<CatalogManagerItem?>(null) }
    var renameText by remember { mutableStateOf("") }
    var showResetDialog by remember { mutableStateOf(false) }

    val query = searchQuery.trim()
    val filteredOnHome = remember(onHomeItems, query) {
        if (query.isBlank()) onHomeItems else onHomeItems.filter {
            it.displayTitle.contains(query, ignoreCase = true) ||
                it.definition.addonName.contains(query, ignoreCase = true) ||
                it.definition.catalogName.contains(query, ignoreCase = true)
        }
    }
    val filteredNotOnHome = remember(notOnHomeItems, query) {
        if (query.isBlank()) notOnHomeItems else notOnHomeItems.filter {
            it.displayTitle.contains(query, ignoreCase = true) ||
                it.definition.addonName.contains(query, ignoreCase = true) ||
                it.definition.catalogName.contains(query, ignoreCase = true)
        }
    }

    SettingsScaffold(
        title = "Catalog Manager",
        onBack = onBack,
        modifier = modifier
    ) { hazeState ->

        // Summary card: live counts + what this page does.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(ShapeL)
                .background(NetvioColors.SurfaceLow)
                .border(Dimens.HairlineWidth, NetvioColors.HairlineBorder, ShapeL)
                .padding(horizontal = Dimens.spacing16, vertical = Dimens.spacing16),
            verticalArrangement = Arrangement.spacedBy(Dimens.spacing12)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Dimens.spacing12)
            ) {
                CatalogManagerStat(
                    value = onHomeItems.size.toString(),
                    label = "On Home",
                    modifier = Modifier.weight(1f)
                )
                CatalogManagerStat(
                    value = notOnHomeItems.size.toString(),
                    label = "Hidden",
                    modifier = Modifier.weight(1f)
                )
                CatalogManagerStat(
                    value = (onHomeItems.size + notOnHomeItems.size).toString(),
                    label = "Total rows",
                    modifier = Modifier.weight(1f)
                )
            }
            Text(
                text = "Choose which catalog rows appear on Home, put them in order, " +
                    "or rename them. Hidden rows stay searchable and their addons stay installed.",
                style = TextStyle(
                    fontFamily = AppFontFamily,
                    fontWeight = FontWeight.Normal,
                    fontSize = 13.sp,
                    lineHeight = 18.sp,
                    color = NetvioColors.TextWhite54
                )
            )
        }

        Spacer(modifier = Modifier.height(Dimens.spacing16))

        // Search pill
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(999.dp))
                .background(NetvioColors.SurfaceSubtle)
                .border(Dimens.HairlineWidth, NetvioColors.HairlineBorder, RoundedCornerShape(999.dp))
                .padding(horizontal = Dimens.spacing16, vertical = Dimens.spacing12),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Outlined.Search,
                contentDescription = null,
                tint = NetvioColors.TextWhite45,
                modifier = Modifier.size(Dimens.iconM)
            )
            Spacer(modifier = Modifier.width(Dimens.spacing12))
            Box(modifier = Modifier.weight(1f)) {
                if (searchQuery.isEmpty()) {
                    Text(
                        text = "Find a catalog",
                        style = TextStyle(
                            fontFamily = AppFontFamily,
                            fontWeight = FontWeight.Normal,
                            fontSize = 14.sp,
                            color = NetvioColors.TextWhite45
                        )
                    )
                }
                BasicTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    textStyle = TextStyle(
                        fontFamily = AppFontFamily,
                        fontWeight = FontWeight.Normal,
                        fontSize = 14.sp,
                        color = NetvioColors.TextWhite96
                    ),
                    cursorBrush = SolidColor(Color.White),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (searchQuery.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(NetvioColors.SurfaceElevated)
                        .settingsPressable { searchQuery = "" },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Clear search",
                        tint = NetvioColors.TextWhite72,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(Dimens.spacing16))

        // On Home / Not on Home segmented control
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(999.dp))
                .background(NetvioColors.SurfaceSubtle)
                .border(Dimens.HairlineWidth, NetvioColors.HairlineBorder, RoundedCornerShape(999.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            CatalogManagerTabButton(
                text = "On Home",
                count = onHomeItems.size,
                selected = selectedTab == CatalogManagerTab.ON_HOME,
                onClick = { selectedTab = CatalogManagerTab.ON_HOME },
                modifier = Modifier.weight(1f)
            )
            CatalogManagerTabButton(
                text = "Not on Home",
                count = notOnHomeItems.size,
                selected = selectedTab == CatalogManagerTab.NOT_ON_HOME,
                onClick = { selectedTab = CatalogManagerTab.NOT_ON_HOME },
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(Dimens.spacing16))

        if (isLoading && onHomeItems.isEmpty() && notOnHomeItems.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = Dimens.spacing40),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Dimens.spacing16)
            ) {
                NuvioLoadingIndicator(size = 36.dp)
                Text(
                    text = "Loading catalogs...",
                    style = TextStyle(
                        fontFamily = AppFontFamily,
                        fontWeight = FontWeight.Normal,
                        fontSize = 14.sp,
                        color = NetvioColors.TextWhite54
                    )
                )
            }
        } else if (selectedTab == CatalogManagerTab.ON_HOME) {
            // Bulk actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Dimens.spacing12)
            ) {
                CatalogManagerActionButton(
                    text = "Hide all",
                    icon = Icons.Outlined.VisibilityOff,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        viewModel.hideAllFromHome()
                    },
                    modifier = Modifier.weight(1f)
                )
                CatalogManagerActionButton(
                    text = "Refresh",
                    icon = Icons.Outlined.Sync,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        viewModel.refreshCatalogs()
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(modifier = Modifier.height(Dimens.spacing16))

            if (filteredOnHome.isEmpty()) {
                CatalogManagerEmptyState(
                    text = if (query.isBlank()) {
                        "No catalogs on Home yet. Add some from Not on Home."
                    } else {
                        "No catalogs match \"$query\"."
                    }
                )
            } else {
                CatalogManagerCard {
                    filteredOnHome.forEachIndexed { index, item ->
                        if (index > 0) CatalogManagerDivider()
                        CatalogManagerRow(
                            item = item,
                            position = index + 1,
                            showMoveUp = index > 0 && query.isBlank(),
                            showMoveDown = index < filteredOnHome.size - 1 && query.isBlank(),
                            onMoveUp = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                viewModel.moveCatalog(item.definition.key, -1)
                            },
                            onMoveDown = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                viewModel.moveCatalog(item.definition.key, 1)
                            },
                            onRename = {
                                renameTarget = item
                                renameText = item.displayTitle
                            },
                            onToggleVisibility = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                viewModel.setCatalogOnHome(item.definition.key, false)
                            }
                        )
                    }
                }
            }
        } else {
            CatalogManagerActionButton(
                text = "Show all on Home",
                icon = Icons.Outlined.Visibility,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    viewModel.showAllOnHome()
                },
                modifier = Modifier.fillMaxWidth()
            )

            if (filteredNotOnHome.isEmpty()) {
                Spacer(modifier = Modifier.height(Dimens.spacing16))
                CatalogManagerEmptyState(
                    text = if (query.isBlank()) {
                        "All catalogs are on Home."
                    } else {
                        "No catalogs match \"$query\"."
                    }
                )
            } else {
                val grouped = filteredNotOnHome.groupBy { it.definition.addonName }
                grouped.keys.sorted().forEachIndexed { sectionIndex, addonName ->
                    CatalogManagerSectionHeader(
                        title = addonName,
                        count = grouped.getValue(addonName).size,
                        first = sectionIndex == 0
                    )
                    CatalogManagerCard {
                        grouped.getValue(addonName).forEachIndexed { index, item ->
                            if (index > 0) CatalogManagerDivider()
                            CatalogManagerRow(
                                item = item,
                                position = null,
                                showMoveUp = false,
                                showMoveDown = false,
                                onMoveUp = {},
                                onMoveDown = {},
                                onRename = {
                                    renameTarget = item
                                    renameText = item.displayTitle
                                },
                                onToggleVisibility = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.setCatalogOnHome(item.definition.key, true)
                                },
                                onAdd = {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    viewModel.setCatalogOnHome(item.definition.key, true)
                                }
                            )
                        }
                    }
                }
            }
        }

        SettingsResetPill(
            text = "Reset to defaults",
            onClick = { showResetDialog = true },
            hazeState = hazeState
        )
    }

    if (showResetDialog) {
        NetvioGlassDialog(
            title = "Reset to defaults?",
            message = "This clears every saved catalog order, visibility and rename, " +
                "and restores the default Home rows.",
            confirmText = "Reset",
            onConfirm = {
                showResetDialog = false
                viewModel.resetToDefaults()
            },
            onDismiss = { showResetDialog = false }
        )
    }

    val target = renameTarget
    if (target != null) {
        NetvioGlassDialog(
            title = "Rename catalog",
            message = "This name is shown for the row on Home.",
            confirmText = "Save",
            itemPreview = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(ShapeM)
                        .background(NetvioColors.SurfaceSubtle)
                        .border(Dimens.HairlineWidth, NetvioColors.HairlineBorder, ShapeM)
                        .padding(horizontal = Dimens.spacing16, vertical = 14.dp)
                ) {
                    BasicTextField(
                        value = renameText,
                        onValueChange = { renameText = it },
                        singleLine = true,
                        textStyle = TextStyle(
                            fontFamily = AppFontFamily,
                            fontWeight = FontWeight.Normal,
                            fontSize = 15.sp,
                            color = NetvioColors.TextWhite96
                        ),
                        cursorBrush = SolidColor(Color.White),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            onConfirm = {
                viewModel.renameCatalog(target.definition.key, renameText)
                renameTarget = null
            },
            onDismiss = { renameTarget = null }
        )
    }
}

@Composable
private fun CatalogManagerStat(
    value: String,
    label: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(ShapeM)
            .background(NetvioColors.SurfaceSubtle)
            .border(Dimens.HairlineWidth, NetvioColors.HairlineDivider, ShapeM)
            .padding(horizontal = Dimens.spacing8, vertical = Dimens.spacing12),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = value,
            style = TextStyle(
                fontFamily = AppHeadingFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 20.sp,
                color = NetvioColors.TextWhite96
            ),
            maxLines = 1
        )
        Text(
            text = label,
            style = TextStyle(
                fontFamily = AppFontFamily,
                fontWeight = FontWeight.Normal,
                fontSize = 11.sp,
                color = NetvioColors.TextWhite54
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun CatalogManagerTabButton(
    text: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) Color.White else Color.Transparent)
            .settingsPressable(onClick = onClick)
            .padding(vertical = Dimens.spacing12),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = text,
            style = TextStyle(
                fontFamily = AppFontFamily,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                fontSize = 13.sp,
                color = if (selected) Color.Black else NetvioColors.TextWhite72
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(
                    if (selected) Color.Black.copy(alpha = 0.10f)
                    else NetvioColors.SurfaceElevated
                )
                .padding(horizontal = 7.dp, vertical = 2.dp)
        ) {
            Text(
                text = count.toString(),
                style = TextStyle(
                    fontFamily = AppFontFamily,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 11.sp,
                    color = if (selected) Color.Black else NetvioColors.TextWhite72
                ),
                maxLines = 1
            )
        }
    }
}

@Composable
private fun CatalogManagerActionButton(
    text: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(NetvioColors.SurfaceSubtle)
            .border(Dimens.HairlineWidth, NetvioColors.HairlineBorder, RoundedCornerShape(999.dp))
            .settingsPressable(onClick = onClick)
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = NetvioColors.TextWhite88,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = text,
            style = TextStyle(
                fontFamily = AppFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 13.sp,
                color = NetvioColors.TextWhite96
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun CatalogManagerSectionHeader(title: String, count: Int, first: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = Dimens.spacing4,
                end = Dimens.spacing4,
                top = if (first) Dimens.spacing16 else Dimens.spacing20,
                bottom = 10.dp
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Dimens.spacing8)
    ) {
        Text(
            text = title,
            style = TextStyle(
                fontFamily = AppHeadingFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
                lineHeight = 20.sp,
                color = NetvioColors.TextWhite96
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        CatalogManagerChip(text = count.toString())
    }
}

@Composable
private fun CatalogManagerCard(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ShapeL)
            .background(NetvioColors.SurfaceLow)
            .border(Dimens.HairlineWidth, NetvioColors.HairlineBorder, ShapeL)
            .padding(horizontal = Dimens.spacing16, vertical = Dimens.spacing4),
        content = content
    )
}

@Composable
private fun CatalogManagerDivider() {
    HorizontalDivider(
        thickness = Dimens.HairlineWidth,
        color = NetvioColors.HairlineDivider
    )
}

@Composable
private fun CatalogManagerEmptyState(text: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(ShapeL)
            .background(NetvioColors.SurfaceLow)
            .border(Dimens.HairlineWidth, NetvioColors.HairlineBorder, ShapeL)
            .padding(horizontal = Dimens.spacing24, vertical = Dimens.spacing32),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Dimens.spacing12)
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(NetvioColors.SurfaceElevated),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Outlined.Home,
                contentDescription = null,
                tint = NetvioColors.TextWhite54,
                modifier = Modifier.size(24.dp)
            )
        }
        Text(
            text = text,
            style = TextStyle(
                fontFamily = AppFontFamily,
                fontWeight = FontWeight.Normal,
                fontSize = 14.sp,
                lineHeight = 20.sp,
                color = NetvioColors.TextWhite54
            ),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
    }
}

/** Source hint from the catalog key prefix; no new data plumbing. */
private fun catalogSourceLabel(key: String): String = when {
    key.startsWith("tmdb:") -> "TMDB"
    key.startsWith("cs3:") -> "CS3"
    else -> "Addon"
}

@Composable
private fun CatalogManagerRow(
    item: CatalogManagerItem,
    position: Int?,
    showMoveUp: Boolean,
    showMoveDown: Boolean,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRename: () -> Unit,
    onToggleVisibility: () -> Unit,
    onAdd: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 68.dp)
            .padding(vertical = Dimens.spacing12),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (position != null) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(NetvioColors.SurfaceElevated),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = position.toString(),
                    style = TextStyle(
                        fontFamily = AppFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 12.sp,
                        color = NetvioColors.TextWhite88
                    ),
                    maxLines = 1
                )
            }
            Spacer(modifier = Modifier.width(Dimens.spacing12))
        }

        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = item.displayTitle,
                    style = TextStyle(
                        fontFamily = AppFontFamily,
                        fontWeight = FontWeight.Medium,
                        fontSize = 15.sp,
                        lineHeight = 20.sp,
                        color = NetvioColors.TextWhite96
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (!item.customTitle.isNullOrBlank()) {
                    CatalogManagerChip(text = "Renamed")
                }
            }
            Spacer(modifier = Modifier.height(Dimens.spacing4))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CatalogManagerChip(text = catalogSourceLabel(item.definition.key))
                Text(
                    text = "${item.definition.addonName} • ${item.definition.type}",
                    style = TextStyle(
                        fontFamily = AppFontFamily,
                        fontWeight = FontWeight.Normal,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = NetvioColors.TextWhite54
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Spacer(modifier = Modifier.width(Dimens.spacing12))

        if (onAdd != null) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color.White)
                    .settingsPressable(onClick = onAdd)
                    .padding(horizontal = Dimens.spacing16, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Outlined.Add,
                    contentDescription = null,
                    tint = Color.Black,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = "Add",
                    style = TextStyle(
                        fontFamily = AppFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = Color.Black
                    ),
                    maxLines = 1
                )
            }
            Spacer(modifier = Modifier.width(Dimens.spacing8))
        } else {
            CatalogManagerIconButton(
                icon = Icons.Outlined.KeyboardArrowUp,
                contentDescription = "Move up",
                enabled = showMoveUp,
                onClick = onMoveUp
            )
            Spacer(modifier = Modifier.width(6.dp))
            CatalogManagerIconButton(
                icon = Icons.Outlined.KeyboardArrowDown,
                contentDescription = "Move down",
                enabled = showMoveDown,
                onClick = onMoveDown
            )
        }

        if (onAdd == null) Spacer(modifier = Modifier.width(6.dp))
        CatalogManagerIconButton(
            icon = Icons.Outlined.Edit,
            contentDescription = "Rename catalog",
            enabled = true,
            onClick = onRename
        )
        if (onAdd == null) {
            Spacer(modifier = Modifier.width(6.dp))
            CatalogManagerIconButton(
                icon = if (item.onHome) Icons.Outlined.Visibility else Icons.Outlined.VisibilityOff,
                contentDescription = if (item.onHome) "Hide from Home" else "Show on Home",
                enabled = true,
                onClick = onToggleVisibility
            )
        }
    }
}

@Composable
private fun CatalogManagerChip(text: String) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(NetvioColors.SurfaceElevated)
            .padding(horizontal = Dimens.spacing8, vertical = 3.dp)
    ) {
        Text(
            text = text,
            style = TextStyle(
                fontFamily = AppFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 10.sp,
                color = NetvioColors.TextWhite72
            ),
            maxLines = 1
        )
    }
}

@Composable
private fun CatalogManagerIconButton(
    icon: ImageVector,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(NetvioColors.SurfaceSubtle)
            .settingsPressable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = NetvioColors.TextWhite88.copy(alpha = if (enabled) 1f else 0.3f),
            modifier = Modifier.size(19.dp)
        )
    }
}
