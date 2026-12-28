package com.netvio.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.netvio.R
import com.netvio.core.model.CatalogRow
import com.netvio.core.model.MediaItem
import com.netvio.data.preferences.CardScaleMode
import com.netvio.ui.theme.AppSmallFontFamily
import com.netvio.ui.theme.Dimens
import com.netvio.ui.theme.NetvioColors
import com.netvio.ui.theme.EuthopiarMotionTokens
import com.netvio.ui.theme.SurfaceLow
import com.netvio.ui.theme.TextPrimary
import com.netvio.ui.theme.pressable
import com.netvio.ui.theme.rememberAdaptiveHorizontalPadding
import com.netvio.ui.theme.rememberWindowDimensions

/**
 * Clean horizontal Apple TV / Cinejoy-inspired Content Row.
 * Tapping the header (`Title ›`) or the trailing `View more` card navigates smoothly
 * to the dedicated full-screen [CatalogRailScreen] sub-page, keeping Home fast and flash-free.
 */
@Composable
fun ContentRow(
    row: CatalogRow,
    onItemClick: (MediaItem) -> Unit,
    modifier: Modifier = Modifier,
    sectionLabelStyle: com.netvio.data.preferences.SectionLabelStyle = com.netvio.data.preferences.SectionLabelStyle.AccentBar,
    onItemLongClick: ((MediaItem) -> Unit)? = null,
    onSeeAllClick: (() -> Unit)? = null,
    scrollStateKey: String = row.title
) {
    if (row.items.isEmpty()) return

    val windowDimensions = rememberWindowDimensions()
    val scaleMode = LocalCardScaleMode.current
    val horizontalGap = CardDimensions.posterGap(scaleMode)
    val bottomPadding = CardDimensions.railBottomSpacing(scaleMode)

    val rowListState = androidx.compose.runtime.saveable.rememberSaveable(
        scrollStateKey,
        saver = androidx.compose.foundation.lazy.LazyListState.Saver
    ) {
        androidx.compose.foundation.lazy.LazyListState()
    }

    // English-only: raw row title/subtitle/eyebrow, no catalog localizer.
    val displayItems = remember(row.items) {
        row.items.distinctBy { item ->
            val normId = item.id.trim().removePrefix("tmdb:").removePrefix("tmdb/").lowercase(java.util.Locale.US)
            "${item.type.name}|$normId|${item.provider ?: ""}"
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = bottomPadding)
    ) {
        SectionHeader(
            title = row.title,
            style = sectionLabelStyle,
            subtitle = row.subtitle,
            eyebrow = row.eyebrow,
            onSeeAll = onSeeAllClick,
            actionLabel = stringResource(R.string.home_view_more)
        )

        LazyRow(
            state = rowListState,
            contentPadding = rememberAdaptiveHorizontalPadding(
                baseStart = windowDimensions.horizontalMargin,
                baseEnd = windowDimensions.horizontalMargin
            ),
            horizontalArrangement = Arrangement.spacedBy(horizontalGap),
            modifier = Modifier.fillMaxWidth()
        ) {
            itemsIndexed(
                items = displayItems,
                key = { _, item ->
                    val normId = item.id.trim().removePrefix("tmdb:").removePrefix("tmdb/").lowercase(java.util.Locale.US)
                    "${item.type.name}_${normId}_${item.provider ?: ""}"
                },
                contentType = { _, _ -> "media_card" }
            ) { _, item ->
                MediaCard(
                    item = item,
                    onClick = { onItemClick(item) },
                    onLongClick = onItemLongClick?.let { { it(item) } }
                )
            }

            if (onSeeAllClick != null) {
                item(key = "${scrollStateKey}_view_more_endcap", contentType = "view_more_card") {
                    ViewMoreEndCapCard(
                        scaleMode = scaleMode,
                        onClick = onSeeAllClick
                    )
                }
            }
        }
    }
}

@Composable
private fun ViewMoreEndCapCard(
    scaleMode: CardScaleMode,
    onClick: () -> Unit
) {
    val windowDimensions = rememberWindowDimensions()
    val cardWidth = CardDimensions.verticalWidth(scaleMode, windowDimensions.widthDp)
    val cardShape = RoundedCornerShape(CardDimensions.posterCornerRadius(scaleMode))
    val titleTopGap = CardDimensions.titleTopSpacing(scaleMode)
    val captionReserve = (CardDimensions.titleLineHeight(scaleMode).value * 2f).dp

    Column(
        modifier = Modifier
            .width(cardWidth)
            .pressable(
                scaleDown = EuthopiarMotionTokens.PressScaleCard,
                role = Role.Button,
                onClickLabel = stringResource(R.string.home_view_more),
                onClick = onClick
            )
            .tvFocusable(shape = cardShape)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(Dimens.posterAspectRatio)
                .clip(cardShape)
                .background(SurfaceLow)
                .border(Dimens.HairlineWidth, NetvioColors.HairlineDivider, cardShape)
                .padding(horizontal = 16.dp, vertical = 20.dp)
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.08f))
                        .border(Dimens.HairlineWidth, NetvioColors.HairlineDivider, CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.KeyboardArrowRight,
                        contentDescription = null,
                        tint = TextPrimary,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Text(
                    text = stringResource(R.string.home_view_more),
                    fontFamily = AppSmallFontFamily,
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }
        }
        // Matches MediaCard bottom caption height so card baseline aligns across the rail
        Spacer(modifier = Modifier.height(titleTopGap + captionReserve))
    }
}
