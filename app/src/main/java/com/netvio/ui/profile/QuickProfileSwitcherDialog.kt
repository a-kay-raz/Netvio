package com.netvio.ui.profile

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.netvio.data.profile.ProfileRepository
import com.netvio.data.profile.UserProfile
import com.netvio.ui.components.tvFocusable
import com.netvio.ui.theme.AppFontFamily
import com.netvio.ui.theme.AppGlassTypography
import com.netvio.ui.theme.ApplyWindowBlurEffect
import com.netvio.ui.theme.Dimens
import com.netvio.ui.theme.NetvioColors
import com.netvio.ui.theme.NetvioGlassTokens
import com.netvio.ui.theme.NetvioMotionTokens
import com.netvio.ui.theme.LocalReduceMotion
import com.netvio.ui.theme.Dimens
import com.netvio.ui.theme.Motion
import com.netvio.ui.theme.ShapeDialog
import com.netvio.ui.theme.ShapeM
import com.netvio.ui.theme.adaptiveHorizontalSafePadding
import com.netvio.ui.theme.netvioGlassCard
import com.netvio.ui.theme.pressable
import com.netvio.ui.theme.rememberWindowDimensions
import dev.chrisbanes.haze.HazeState
import kotlinx.coroutines.launch

/**
 * Quick Profile Switcher Dialog adhering to [NetvioGlassTokens] and GPU dialog motion.
 */
@Composable
fun QuickProfileSwitcherDialog(
    onDismissRequest: () -> Unit,
    onManageProfilesClick: () -> Unit,
    hazeState: HazeState? = null,
) {
    val profiles by ProfileRepository.profiles.collectAsState()
    val activeProfileId by ProfileRepository.activeProfileId.collectAsState()

    var pendingUnlockProfile by remember { mutableStateOf<UserProfile?>(null) }
    val reduceMotion = LocalReduceMotion.current
    val coroutineScope = rememberCoroutineScope()
    val dialogAnim = remember { Animatable(if (reduceMotion) 1f else 0f) }
    var isClosing by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (!reduceMotion) {
            dialogAnim.animateTo(
                targetValue = 1f,
                animationSpec = NetvioMotionTokens.SpringDialogScale
            )
        } else {
            dialogAnim.snapTo(1f)
        }
    }

    fun animateDismiss(onFinished: () -> Unit) {
        if (isClosing) return
        isClosing = true
        coroutineScope.launch {
            if (!reduceMotion) {
                dialogAnim.animateTo(0f, tween(Motion.DurationExit, easing = Motion.EaseOutQuint))
            }
            onFinished()
        }
    }

    val animVal = dialogAnim.value
    val scrimAlpha = if (reduceMotion) NetvioGlassTokens.ScrimAlpha else (NetvioGlassTokens.ScrimAlpha * animVal).coerceIn(0f, NetvioGlassTokens.ScrimAlpha)
    val cardScale = if (reduceMotion) 1f else NetvioMotionTokens.DialogInitialScale + (1f - NetvioMotionTokens.DialogInitialScale) * animVal
    val cardTranslationY = if (reduceMotion) 0f else (1f - animVal) * 24f

    Dialog(
        onDismissRequest = { animateDismiss { onDismissRequest() } },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        ApplyWindowBlurEffect()
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = scrimAlpha))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = { animateDismiss { onDismissRequest() } }
                ),
            contentAlignment = Alignment.Center
        ) {
            val windowDims = rememberWindowDimensions()
            Box(
                modifier = Modifier
                    .adaptiveHorizontalSafePadding(baseStart = Dimens.spacing16, baseEnd = Dimens.spacing16, includeRailClearance = false)
                    .widthIn(max = if (windowDims.isWideViewport) 480.dp else Dimens.maxDialogWidth)
                    .fillMaxWidth()
                    .heightIn(max = windowDims.dialogMaxHeight())
                    .graphicsLayer {
                        alpha = animVal.coerceIn(0f, 1f)
                        scaleX = cardScale
                        scaleY = cardScale
                        translationY = cardTranslationY
                    }
                    .netvioGlassCard(
                        shape = ShapeDialog,
                        hazeState = hazeState
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    // Header Block
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = Dimens.spacing24, end = Dimens.spacing12, top = Dimens.spacing16, bottom = Dimens.spacing16),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Who's watching?",
                                style = AppGlassTypography.sheetTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.height(Dimens.spacing4))
                            Text(
                                text = "Choose a profile",
                                style = AppGlassTypography.sheetSubtitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Spacer(modifier = Modifier.width(Dimens.spacing8))

                        Box(
                            modifier = Modifier
                                .size(Dimens.minTouchTarget)
                                .pressable(
                                    scaleDown = NetvioMotionTokens.PressScaleCompact,
                                    role = Role.Button,
                                    onClickLabel = "Close",
                                    onClick = { animateDismiss { onDismissRequest() } }
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .aspectRatio(1f)
                                    .clip(CircleShape)
                                    .background(NetvioColors.SurfaceSubtle)
                                    .border(NetvioGlassTokens.HairlineWidth, NetvioGlassTokens.HairlineBorder, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Close,
                                    contentDescription = "Close",
                                    tint = NetvioColors.TextWhite72,
                                    modifier = Modifier.size(Dimens.iconM),
                                )
                            }
                        }
                    }

                    HairlineDivider()

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = Dimens.spacing24, vertical = Dimens.spacing20),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(Dimens.spacing16),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            items(profiles, key = { it.id }) { item ->
                                val isActive = item.id == activeProfileId

                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier
                                        .width(76.dp)
                                        .clip(ShapeM)
                                        .pressable(
                                            scaleDown = NetvioMotionTokens.PressScaleLarge,
                                            role = Role.Tab,
                                            onClick = {
                                                if (item.id != activeProfileId) {
                                                    if (item.isPinLocked) {
                                                        pendingUnlockProfile = item
                                                    } else {
                                                        animateDismiss {
                                                            ProfileRepository.unlockProfile(item.id)
                                                            ProfileRepository.selectProfile(item.id)
                                                            onDismissRequest()
                                                        }
                                                    }
                                                } else {
                                                    animateDismiss { onDismissRequest() }
                                                }
                                            }
                                        )
                                        .padding(vertical = Dimens.spacing8)
                                        .semantics {
                                            this.role = Role.Tab
                                            this.selected = isActive
                                        }
                                        .tvFocusable(shape = ShapeM),
                                ) {
                                    Box(contentAlignment = Alignment.BottomEnd) {
                                        AvatarWithThinRing(
                                            avatarId = item.avatarId,
                                            avatarSize = Dimens.spacing56,
                                            ringGap = Dimens.spacing2,
                                            isSelected = isActive,
                                            showSelectedCheck = false
                                        )
                                        if (item.isPinLocked) {
                                            Box(
                                                modifier = Modifier
                                                    .size(Dimens.spacing16)
                                                    .aspectRatio(1f)
                                                    .clip(CircleShape)
                                                    .background(NetvioColors.Background)
                                                    .border(NetvioGlassTokens.HairlineWidth, Color.White.copy(alpha = 0.25f), CircleShape),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Outlined.Lock,
                                                    contentDescription = "PIN",
                                                    tint = Color.White,
                                                    modifier = Modifier.size(10.dp),
                                                )
                                            }
                                        }
                                    }

                                    Spacer(modifier = Modifier.height(Dimens.spacing8))

                                    Text(
                                        text = item.name,
                                        style = TextStyle(
                                            fontFamily = AppFontFamily,
                                            fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                                            fontSize = 12.sp,
                                            color = if (isActive) Color.White else NetvioColors.TextWhite54,
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(Dimens.spacing24))

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(Dimens.buttonHeight)
                                .pressable(
                                    scaleDown = NetvioMotionTokens.PressScaleLarge,
                                    role = Role.Button,
                                    onClick = {
                                        animateDismiss {
                                            onDismissRequest()
                                            onManageProfilesClick()
                                        }
                                    }
                                )
                                .clip(CircleShape)
                                .background(Color.White)
                                .tvFocusable(shape = CircleShape, onClick = {
                                    animateDismiss {
                                        onDismissRequest()
                                        onManageProfilesClick()
                                    }
                                }),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Settings,
                                    contentDescription = null,
                                    tint = NetvioColors.TextDark,
                                    modifier = Modifier.size(Dimens.iconM)
                                )
                                Spacer(modifier = Modifier.width(Dimens.spacing8))
                                Text(
                                    text = "Manage Profiles",
                                    style = AppGlassTypography.primaryButton,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    pendingUnlockProfile?.let { target ->
        DetroitProfileUnlockDialog(
            profile = target,
            onDismissRequest = { pendingUnlockProfile = null },
            onUnlocked = {
                ProfileRepository.unlockProfile(target.id)
                ProfileRepository.selectProfile(target.id)
                pendingUnlockProfile = null
                onDismissRequest()
            },
            hazeState = hazeState
        )
    }
}
