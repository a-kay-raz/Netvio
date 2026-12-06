package com.netvio.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.netvio.data.local.PlaybackHistoryEntity
import com.netvio.ui.icons.LucideIcons
import com.netvio.ui.theme.AppFontFamily
import com.netvio.ui.theme.Dimens
import com.netvio.ui.theme.NetvioColors
import com.netvio.ui.theme.EuthopiarGlassTokens
import com.netvio.ui.theme.LocalAmoledMode
import com.netvio.ui.theme.ShapeM
import com.netvio.ui.theme.SurfaceLow
import com.netvio.ui.theme.TextPrimary
import com.netvio.ui.theme.pressable
import com.netvio.ui.theme.rememberAdaptiveHorizontalPadding
import com.netvio.ui.theme.rememberWindowDimensions

/**
 * Modern Netflix / Apple TV style Continue Watching Row.
 * Uses 16:9 widescreen thumbnails with a crisp Accent red bottom progress line,
 * single clean title/episode label below, and dynamic scale-aware spacing across 3 card sizes.
 */
@Composable
fun ContinueWatchingRow(
    items: List<PlaybackHistoryEntity>,
    onItemClick: (PlaybackHistoryEntity) -> Unit,
    onDeleteItem: ((PlaybackHistoryEntity) -> Unit)? = null,
    onClearAll: (() -> Unit)? = null,
    sectionLabelStyle: com.netvio.data.preferences.SectionLabelStyle = com.netvio.data.preferences.SectionLabelStyle.AccentBar,
    modifier: Modifier = Modifier
) {
    if (items.isEmpty()) return

    var itemToDelete by remember { mutableStateOf<PlaybackHistoryEntity?>(null) }
    var showClearAllDialog by remember { mutableStateOf(false) }
    val windowDimensions = rememberWindowDimensions()
    val scaleMode = LocalCardScaleMode.current
    val horizontalGap = CardDimensions.horizontalCardGap(scaleMode)
    val bottomPadding = CardDimensions.railBottomSpacing(scaleMode)

    val continueWatchingState = androidx.compose.runtime.saveable.rememberSaveable(
        "continue_watching_row",
        saver = androidx.compose.foundation.lazy.LazyListState.Saver
    ) {
        androidx.compose.foundation.lazy.LazyListState()
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = bottomPadding)
    ) {
        SectionHeader(
            title = "Continue Watching",
            style = sectionLabelStyle,
            actionLabel = if (onClearAll != null) "Clear" else "See all",
            onSeeAll = if (onClearAll != null) { { showClearAllDialog = true } } else null
        )

        LazyRow(
            state = continueWatchingState,
            contentPadding = rememberAdaptiveHorizontalPadding(
                baseStart = windowDimensions.horizontalMargin,
                baseEnd = windowDimensions.horizontalMargin
            ),
            horizontalArrangement = Arrangement.spacedBy(horizontalGap),
            modifier = Modifier.fillMaxWidth()
        ) {
            items(
                items = items,
                key = { it.id }
            ) { item ->
                ContinueWatchingCard(
                    item = item,
                    onClick = { onItemClick(item) },
                    onLongClick = { itemToDelete = item }
                )
            }
        }
    }

    itemToDelete?.let { item ->
        val metadata = if (item.seasonNumber != null && item.episodeNumber != null) {
            "Season ${item.seasonNumber}, Episode ${item.episodeNumber}"
        } else {
            item.mediaType?.replaceFirstChar { it.uppercase() } ?: "Movie"
        }
        NetvioGlassDialog(
            onDismissRequest = { itemToDelete = null },
            title = "Remove from Continue Watching?",
            message = "This removes ${item.title} from your continue watching list.",
            confirmText = "Remove",
            dismissText = "Cancel",
            icon = LucideIcons.EyeOff,
            isDestructive = true,
            itemPreview = {
                NetvioDialogSingleItemRow(
                    title = item.title,
                    metadata = metadata,
                    posterUrl = item.posterUrl
                )
            },
            onConfirm = {
                onDeleteItem?.invoke(item)
                itemToDelete = null
            },
            onDismiss = { itemToDelete = null }
        )
    }

    if (showClearAllDialog) {
        NetvioGlassDialog(
            onDismissRequest = { showClearAllDialog = false },
            title = "Clear Continue Watching?",
            message = "This will remove all items from your continue watching list.",
            confirmText = "Clear All",
            dismissText = "Cancel",
            icon = LucideIcons.EyeOff,
            isDestructive = true,
            onConfirm = {
                onClearAll?.invoke()
                showClearAllDialog = false
            },
            onDismiss = { showClearAllDialog = false }
        )
    }
}

@Composable
fun ContinueWatchingCard(
    item: PlaybackHistoryEntity,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val scaleMode = LocalCardScaleMode.current
    val isAmoled = LocalAmoledMode.current
    val cardWidth = CardDimensions.horizontalWidth(scaleMode)
    val titleTopGap = CardDimensions.titleTopSpacing(scaleMode)
    val titleFontSize = CardDimensions.titleFontSize(scaleMode)
    val titleLineHeight = CardDimensions.titleLineHeight(scaleMode)

    val progress = if (item.durationMs > 0) {
        (item.currentPositionMs.toFloat() / item.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    val isAnime = item.mediaType?.contains("anime", ignoreCase = true) == true
    val isTv = item.seasonNumber != null || item.episodeNumber != null ||
        item.mediaType?.contains("tv", ignoreCase = true) == true ||
        item.mediaType?.contains("series", ignoreCase = true) == true ||
        isAnime
    val isSeries = isTv && (item.seasonNumber != null || item.episodeNumber != null || !item.mediaType.equals("movie", ignoreCase = true))

    val tagText = when {
        item.seasonNumber != null && item.episodeNumber != null -> "S${item.seasonNumber} · E${item.episodeNumber}"
        item.seasonNumber != null -> "Season ${item.seasonNumber}"
        item.episodeNumber != null -> "EP ${item.episodeNumber}"
        isAnime -> "Anime"
        isSeries -> "Series"
        else -> "Movie"
    }
    val tagIcon = if (tagText == "Movie") LucideIcons.Film else LucideIcons.Tv

    Column(
        modifier = modifier
            .width(cardWidth)
            .pressable(onClick = onClick, onLongClick = onLongClick)
            .tvFocusable(shape = ShapeM)
    ) {
        // 16:9 Thumbnail
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(Dimens.backdropAspectRatio)
                .clip(ShapeM)
                .background(SurfaceLow)
                .border(Dimens.HairlineWidth, NetvioColors.HairlineDividerSubtle, ShapeM)
        ) {
            AppAsyncImage(
                model = item.backdropUrl ?: item.posterUrl,
                contentDescription = item.title,
                contentScale = ContentScale.Crop,
                titleForFallback = item.title,
                modifier = Modifier.fillMaxSize()
            )

            // Top Season/Episode Tag
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(Dimens.spacing8)
                    .clip(CircleShape)
                    .background(EuthopiarGlassTokens.fallbackFill(isAmoled))
                    .border(
                        Dimens.HairlineWidth,
                        NetvioColors.HairlineBorder,
                        CircleShape
                    )
                    .padding(horizontal = Dimens.spacing8, vertical = Dimens.spacing4)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Dimens.spacing4)
                ) {
                    Icon(
                        imageVector = tagIcon,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(Dimens.iconXS)
                    )
                    Text(
                        text = tagText,
                        style = TextStyle(
                            fontFamily = AppFontFamily,
                            fontWeight = FontWeight.Medium,
                            fontSize = 11.sp,
                            fontFeatureSettings = "tnum",
                            color = Color.White
                        ),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Bottom Accent Red Progress Bar
            if (progress > 0f) {
                ProgressBarThin(
                    progress = progress,
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }
        }

        Spacer(modifier = Modifier.height(titleTopGap))

        // Dynamic single clean text line below: Title
        Text(
            text = item.title,
            style = TextStyle(
                fontFamily = AppFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = titleFontSize,
                lineHeight = titleLineHeight,
                letterSpacing = (-0.01).em,
                color = TextPrimary,
                platformStyle = PlatformTextStyle(includeFontPadding = false)
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
