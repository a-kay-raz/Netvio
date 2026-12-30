package com.netvio.ui.player

import android.content.Context
import android.os.SystemClock
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.netvio.R
import com.netvio.data.preferences.GlassStyle
import com.netvio.ui.theme.AppFontFamily
import com.netvio.ui.theme.AppHeadingFontFamily
import com.netvio.ui.theme.AppSmallFontFamily
import com.netvio.ui.theme.Dimens
import com.netvio.ui.theme.NetvioColors
import com.netvio.ui.theme.NetvioGlassTokens
import com.netvio.ui.theme.NetvioMotionTokens
import com.netvio.ui.theme.NetvioRadii
import com.netvio.ui.theme.HairlineWidth
import com.netvio.ui.theme.HudExitEasing
import com.netvio.ui.theme.LocalAmoledMode
import com.netvio.ui.theme.LocalGlassPerformanceMode
import com.netvio.ui.theme.LocalGlassStyle
import com.netvio.ui.theme.LocalReduceMotion
import com.netvio.ui.theme.LocalUiBlurEnabled
import com.netvio.ui.theme.Motion
import com.netvio.ui.theme.OverlayScrim
import com.netvio.ui.theme.PlayerBottomScrim
import com.netvio.ui.theme.PlayerTopScrim
import com.netvio.ui.theme.ShapeCard
import com.netvio.ui.theme.ShapeDialog
import com.netvio.ui.theme.ShapeFull
import com.netvio.ui.theme.ShapeM
import com.netvio.ui.theme.isLowEndHardware
import com.netvio.ui.theme.LiquidPressState
import com.netvio.ui.theme.liquidGlassPressable
import com.netvio.ui.theme.rememberLiquidPressState
import dev.chrisbanes.haze.HazeState

/**
 * Legacy haze state holder. Player glass is tint-only now (no blur pass
 * over the video surface), so nothing provides a non-null state; kept so
 * panels that still read it fall back to their tint path.
 */
val LocalPlayerHazeState = staticCompositionLocalOf<HazeState?> { null }

/**
 * Standard Design Tokens and Glass Recipes for the Netvio Video Player.
 * Defined once, referenced everywhere across player controls, overlays, panels and dialogs.
 */
object PlayerTokens {

    // =========================================================================
    // 1. COLOR & GLASS TOKENS (Delegated to ui/theme/)
    // =========================================================================

    /** Near-black label color for text/icons on solid white elements */
    val LabelDark = NetvioColors.TextDark

    /** Video-Overlay Glass: nav-bar glaze hue, denser than nav (less bleed), hairline */
    val VideoOverlayGlassBase = Color.Black.copy(alpha = 0.36f)
    // Combined single composite color for fast rendering without multi-pass over video
    val VideoOverlayGlassFill = Color(0x6A131313)
    val VideoOverlayGlassBorder = NetvioColors.HairlineBorder

    // Nav-bar glass reference (FloatingNavbar LiquidGlassBackdropLayer,
    // FLOATING_CHROME): glaze alpha 0.24 dark / 0.30 AMOLED, overlay lift
    // 0.24, rim highlight 0.56, inner rim color bleed 0.22, sheen top
    // 0.035, optical blur 11dp (Frosted style: 36dp blur, THIN fill
    // 0.28/0.36, overlay 0.20). Player keeps the same layered look with
    // slightly less bleed: denser glaze, weaker lift/rim/sheen.
    const val NavGlassBleedScale: Float = 0.64f
    const val PlayerGlassOverlayLiftAlpha: Float = 0.15f
    const val PlayerGlassRimHighlightAlpha: Float = 0.36f
    const val PlayerGlassInnerRimBleed: Float = 0.14f
    const val PlayerGlassSheenTopAlpha: Float = 0.022f
    val PlayerGlassGlazeDark = Color(0xFF181818).copy(alpha = 0.58f)
    val PlayerGlassGlazeAmoled = Color(0xFF0D0D0D).copy(alpha = 0.62f)
    val PlayerPanelGlazeDark = Color(0xFF181818).copy(alpha = 0.76f)
    val PlayerPanelGlazeAmoled = Color(0xFF0F0F0F).copy(alpha = 0.80f)
    const val PlayerPanelOverlayLiftAlpha: Float = 0.08f
    const val PlayerPanelRimHighlightAlpha: Float = 0.30f

    /** Standard Glass (sheets, panels, pills over non-video surfaces) */
    val StandardGlassFill = Color.White.copy(alpha = 0.07f)
    val StandardGlassBorder = NetvioColors.HairlineBorder

    /** Sheet & Side Panel Glass (sitting over scrim, not direct video) */
    val SheetGlassFill = NetvioGlassTokens.cardFill(isAmoled = false)
    val SheetGlassAmoledFill = NetvioGlassTokens.cardFill(isAmoled = true)
    val LowEndFallbackFill = NetvioGlassTokens.fallbackFill(isAmoled = true)
    val SheetGlassBorder = NetvioColors.HairlineBorder

    /** Track and Scrubber Colors */
    val TrackUnplayed = Color.White.copy(alpha = 0.18f)
    // Buffered must read clearly against the 18% unplayed track over bright video.
    val TrackBuffered = Color.White.copy(alpha = 0.58f)
    val TrackPlayed = Color.White.copy(alpha = 0.90f)

    /** Scrim Gradients (Delegated to ui/theme/Scrims.kt) */
    val TopScrim: Brush = PlayerTopScrim
    val BottomScrim: Brush = PlayerBottomScrim

    /** Panel backdrop scrim: 30% black */
    val SidePanelScrim = Color.Black.copy(alpha = 0.30f)

    /** Portrait bottom sheet backdrop scrim: 60% black */
    val SheetScrim = OverlayScrim

    // =========================================================================
    // 2. CORNER RADII (Delegated to ui/theme/Shape.kt)
    // =========================================================================
    val RadiusCircle = ShapeFull
    val RadiusPill = ShapeFull
    val RadiusSmall = ShapeM
    val RadiusMedium = ShapeCard
    val RadiusSheet = ShapeDialog
    val RadiusSidePanel = RoundedCornerShape(topStart = NetvioRadii.sheet, bottomStart = NetvioRadii.sheet)
    val RadiusBottomSheet = RoundedCornerShape(topStart = NetvioRadii.sheet, topEnd = NetvioRadii.sheet)

    // =========================================================================
    // 3. ICON SIZES & TOUCH TARGETS (4dp/8dp grid, >=48dp touch targets)
    // =========================================================================
    val TouchTargetMin: Dp = Dimens.minTouchTarget
    val IconDock: Dp = 22.dp
    val IconHeader: Dp = Dimens.iconM
    val IconBackArrow: Dp = 22.dp
    val IconSeekButton: Dp = 24.dp
    val IconEpisodeNav: Dp = 18.dp
    val IconPlayPause: Dp = Dimens.iconXL
    val IconPill: Dp = Dimens.iconS
    val IconRow: Dp = Dimens.iconM
    val IconCheck: Dp = Dimens.iconS

    val SizeHeaderButton: Dp = 44.dp
    val SizeSeekButtonLandscape: Dp = Dimens.spacing56
    val SizeSeekButtonPortrait: Dp = Dimens.spacing48
    val SizeEpisodeNavLandscape: Dp = 40.dp
    val SizeEpisodeNavPortrait: Dp = 36.dp
    val SizePlayPauseLandscape: Dp = 76.dp
    val SizePlayPausePortrait: Dp = 68.dp
    val SizeExpanderCircle: Dp = Dimens.spacing32
    val SizeActiveDot: Dp = Dimens.spacing4
    val SizeCheckCircle: Dp = Dimens.iconM
    val SizeLockCircle: Dp = Dimens.minTouchTarget
    val PillMarginTop: Dp = Dimens.spacing16

    // =========================================================================
    // 4. MOTION & TIMING CONSTANTS (<=300ms controls, delegated to Motion.kt)
    // =========================================================================
    const val ControlsAutoHideMs: Long = 3500L
    const val ControlsShowDuration: Int = Motion.DurationEnter
    const val ControlsHideDuration: Int = Motion.DurationExit
    val ControlsSlideOffset: Dp = Dimens.spacing8

    const val PressFeedbackInMs: Int = Motion.DurationSnap
    const val PressFeedbackOutMs: Int = Motion.DurationExit
    const val PressScaleFactor: Float = NetvioMotionTokens.PressScaleCard

    const val PlayPauseCrossfadeMs: Int = 160
    const val SeekRotateDurationMs: Int = 200
    const val SeekRotateDegrees: Float = 20f

    const val BufferingDelayMs: Long = 300L
    const val BufferingFadeMs: Int = Motion.DurationExit
    const val BufferingCycleMs: Int = 1100

    const val DockChevronRotateMs: Int = 200
    const val DockExpandDurationMs: Int = Motion.DurationEnter
    const val DockCollapseDurationMs: Int = Motion.DurationExit

    const val HudEnterMs: Int = Motion.DurationMicro
    const val HudExitMs: Int = 160
    const val HudIdleTimeoutMs: Long = 600L

    const val ScrubBadgeEnterMs: Int = Motion.DurationMicro
    const val ScrubBadgeExitMs: Int = Motion.DurationExit

    const val DoubleTapRippleMs: Int = 280
    const val DoubleTapRippleFadeMs: Int = 180

    const val Pill2XEnterMs: Int = 160
    const val Pill2XExitMs: Int = 120

    const val AspectPillHoldMs: Long = 800L
    const val AspectPillCrossfadeMs: Int = 120

    const val FailoverEnterMs: Int = Motion.DurationEnter
    const val FailoverExitMs: Int = Motion.DurationExit
    const val FailoverCountdownMs: Int = 2500

    const val SidePanelEnterMs: Int = Motion.DurationSheetEnter
    const val SidePanelExitMs: Int = Motion.DurationSheetExit
    const val SidePanelScrimFadeMs: Int = Motion.DurationSheetExit
    const val SidePanelTabCrossfadeMs: Int = Motion.DurationPopoverEnter

    const val SheetExitMs: Int = Motion.DurationSheetExit

    const val SourcesFooterWaveCycleMs: Long = 960L
    const val SourcesFooterWaveStaggerMs: Long = 160L
    const val SourcesFooterFadeMs: Int = Motion.DurationExit
    const val SourcesFooterCollapseMs: Int = Motion.DurationEnter

    const val SourceRowArrivalPacingMs: Long = 400L
    const val SourceRowHeightExpandMs: Int = 260
    const val SourceRowFadeRiseMs: Int = Motion.DurationEnter

    const val ReduceMotionFadeInMs: Int = Motion.DurationMicro
    const val ReduceMotionFadeOutMs: Int = Motion.DurationSnap

    // Easings (Delegated to ui/theme/Motion.kt)
    val EaseOut: Easing = Motion.EaseOutQuint
    val EaseIn: Easing = HudExitEasing
    val StandardEasing: Easing = Motion.StandardEasing

    // =========================================================================
    // 5. TYPOGRAPHY (Regular & Medium only, tabular numerals on dynamic values)
    // =========================================================================
    val VideoTextShadow = Shadow(
        color = Color.Black.copy(alpha = 0.35f),
        offset = Offset(0f, 1f),
        blurRadius = 3f
    )

    val HeaderTitle: TextStyle
        get() = TextStyle(
            fontFamily = AppHeadingFontFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 15.sp,
            lineHeight = 20.sp,
            color = Color.White,
            shadow = VideoTextShadow
        )

    val HeaderSubtitle: TextStyle
        get() = TextStyle(
            fontFamily = AppFontFamily,
            fontWeight = FontWeight.Normal,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontFeatureSettings = "tnum",
            color = NetvioColors.TextWhite72,
            shadow = VideoTextShadow
        )

    val Timecode: TextStyle
        get() = TextStyle(
            fontFamily = AppFontFamily,
            fontWeight = FontWeight.Normal,
            fontSize = 13.sp,
            lineHeight = 16.sp,
            fontFeatureSettings = "tnum",
            color = NetvioColors.TextWhite82,
            shadow = VideoTextShadow
        )

    val ScrubBadgeTime: TextStyle
        get() = TextStyle(
            fontFamily = AppFontFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 15.sp,
            lineHeight = 18.sp,
            fontFeatureSettings = "tnum",
            color = Color.White
        )

    val ScrubBadgeOffset: TextStyle
        get() = TextStyle(
            fontFamily = AppFontFamily,
            fontWeight = FontWeight.Normal,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontFeatureSettings = "tnum",
            color = NetvioColors.TextWhite72
        )

    val PillText: TextStyle
        get() = TextStyle(
            fontFamily = AppSmallFontFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontFeatureSettings = "tnum",
            color = Color.White
        )

    val AspectPillText: TextStyle
        get() = TextStyle(
            fontFamily = AppSmallFontFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 13.sp,
            lineHeight = 16.sp,
            fontFeatureSettings = "tnum",
            color = Color.White
        )

    val SheetHeadline: TextStyle
        get() = TextStyle(
            fontFamily = AppHeadingFontFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 24.sp,
            lineHeight = 28.sp,
            letterSpacing = (-0.3).sp,
            color = Color.White
        )

    val SheetSubtitle: TextStyle
        get() = TextStyle(
            fontFamily = AppFontFamily,
            fontWeight = FontWeight.Normal,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontFeatureSettings = "tnum",
            color = NetvioColors.TextWhite72
        )

    val SectionLabel: TextStyle
        get() = TextStyle(
            fontFamily = AppSmallFontFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            color = NetvioColors.TextWhite72
        )

    val RowTitle: TextStyle
        get() = TextStyle(
            fontFamily = AppFontFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 15.sp,
            lineHeight = 20.sp,
            color = Color.White
        )

    val RowMeta: TextStyle
        get() = TextStyle(
            fontFamily = AppFontFamily,
            fontWeight = FontWeight.Normal,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontFeatureSettings = "tnum",
            color = NetvioColors.TextWhite72
        )

    val TabLabel: TextStyle
        get() = TextStyle(
            fontFamily = AppFontFamily,
            fontWeight = FontWeight.Medium,
            fontSize = 13.sp,
            lineHeight = 16.sp,
            color = Color.White
        )

    val TooltipLabel: TextStyle
        get() = TextStyle(
            fontFamily = AppFontFamily,
            fontWeight = FontWeight.Normal,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            fontFeatureSettings = "tnum",
            color = Color.White
        )
}

/**
 * Checks if device is low-ram/low-end to provide solid fallback.
 */
fun Context.isLowEndDevice(): Boolean = isLowEndHardware()

/**
 * Nav-bar style layered glass for player surfaces, drawn without any
 * backdrop capture: glaze fill, neutral overlay lift, top sheen and a
 * specular rim stroke (nav values scaled by [PlayerTokens.NavGlassBleedScale]
 * for slightly less bleed). True backdrop blur is impossible over the
 * SurfaceView hole-punch (haze/AGSL never see the video frame, and
 * wrapping the surface broke it twice), so this is a tint + edge
 * approximation of the nav material. Nothing here touches the surface.
 */
private fun Modifier.playerNavGlass(
    shape: Shape,
    glaze: Color,
    overlayLiftAlpha: Float,
    rimHighlightAlpha: Float,
    pressProgress: Float,
    border: Boolean
): Modifier = composed {
    val uiBlurEnabled = LocalUiBlurEnabled.current
    val glassPerfMode = LocalGlassPerformanceMode.current
    val reduceMotion = LocalReduceMotion.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val lowEnd = remember(context) { context.isLowEndDevice() }
    val rich = uiBlurEnabled && !glassPerfMode && !lowEnd
    val press = if (reduceMotion) 0f else pressProgress.coerceIn(0f, 1f)
    // Perf / blur-off / low-end: denser plain tint, hairline only.
    val fill = if (rich) {
        glaze.copy(alpha = (glaze.alpha + press * 0.08f).coerceAtMost(0.92f))
    } else {
        glaze.copy(alpha = (glaze.alpha + 0.30f).coerceAtMost(0.94f))
    }
    this
        .clip(shape)
        .drawBehind {
            drawRect(fill)
            if (rich) {
                // Neutral overlay lift (nav crystalHazeTints Overlay layer, weaker, no color cast).
                drawRect(
                    brush = Brush.linearGradient(
                        colors = listOf(
                            Color(0xFFD1D1D1).copy(alpha = overlayLiftAlpha + press * 0.06f),
                            Color.Transparent
                        ),
                        start = Offset(0f, 0f),
                        end = Offset(size.width * 0.85f, size.height)
                    )
                )
                // Top sheen (nav SheenTopAlpha 0.035, scaled down).
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            Color.White.copy(alpha = PlayerTokens.PlayerGlassSheenTopAlpha),
                            Color.Transparent
                        ),
                        startY = 0f,
                        endY = size.height * 0.55f
                    )
                )
                if (border) {
                    // Specular rim: bright top-left fading to a soft bottom
                    // edge, plus inner bleed line just inside it.
                    val outline = shape.createOutline(size, layoutDirection, this)
                    val path = Path().apply { addOutline(outline) }
                    val rimBrush = Brush.linearGradient(
                        colors = listOf(
                            Color.White.copy(alpha = rimHighlightAlpha + press * 0.14f),
                            Color.White.copy(alpha = rimHighlightAlpha * 0.35f),
                            Color.White.copy(alpha = rimHighlightAlpha * 0.55f)
                        ),
                        start = Offset(0f, 0f),
                        end = Offset(size.width, size.height)
                    )
                    drawPath(path, rimBrush, style = Stroke(width = 0.9.dp.toPx()))
                    drawPath(
                        path,
                        Color(0xFFD1D1D1).copy(alpha = PlayerTokens.PlayerGlassInnerRimBleed),
                        style = Stroke(width = 1.9.dp.toPx())
                    )
                }
            }
        }
        .then(
            if (border && !rich) {
                Modifier.border(HairlineWidth, PlayerTokens.VideoOverlayGlassBorder, shape)
            } else {
                Modifier
            }
        )
}

/**
 * Video-Overlay Glass Modifier (all player buttons, pills, dock, center
 * cluster, top bar, UpNext/skip/failover pills): nav-bar layered glass
 * with slightly less bleed. No haze/blur pass over the video surface:
 * the SurfaceView hole-punch is never captured, so blur only sampled
 * the startup backdrop while costing a full pass (and wrapping the
 * surface in haze/layers caused the black-screen bugs).
 */
fun Modifier.videoOverlayGlass(
    shape: Shape = PlayerTokens.RadiusCircle,
    pressState: LiquidPressState? = null,
    pressProgress: Float = 0f
): Modifier = composed {
    val isAmoled = LocalAmoledMode.current
    playerNavGlass(
        shape = shape,
        glaze = if (isAmoled) PlayerTokens.PlayerGlassGlazeAmoled else PlayerTokens.PlayerGlassGlazeDark,
        overlayLiftAlpha = PlayerTokens.PlayerGlassOverlayLiftAlpha,
        rimHighlightAlpha = PlayerTokens.PlayerGlassRimHighlightAlpha,
        pressProgress = pressProgress,
        border = true
    )
}

/**
 * Sheet / Panel Glass Modifier (side panels, sheets, episode/cast
 * panels): same nav material, denser glaze for reading surfaces
 * (nav sheet glaze 0.58/0.64 -> player 0.76/0.80, less bleed).
 */
fun Modifier.sheetGlass(
    shape: Shape = PlayerTokens.RadiusSheet,
    border: Boolean = true
): Modifier = composed {
    val isAmoled = LocalAmoledMode.current
    playerNavGlass(
        shape = shape,
        glaze = if (isAmoled) PlayerTokens.PlayerPanelGlazeAmoled else PlayerTokens.PlayerPanelGlazeDark,
        overlayLiftAlpha = PlayerTokens.PlayerPanelOverlayLiftAlpha,
        rimHighlightAlpha = PlayerTokens.PlayerPanelRimHighlightAlpha,
        pressProgress = 0f,
        border = border
    )
}

/**
 * Quiet 0.5dp hairline drawn only along the left edge of a docked side panel facing video.
 */
fun Modifier.sheetLeftHairline(
    color: Color = PlayerTokens.SheetGlassBorder
): Modifier = drawBehind {
    val strokePx = HairlineWidth.toPx()
    drawLine(
        color = color,
        start = Offset(strokePx / 2f, 0f),
        end = Offset(strokePx / 2f, size.height),
        strokeWidth = strokePx
    )
}

/**
 * Standardized Player Press Feedback Modifier:
 * - In [GlassStyle.LIQUID] (non-white controls): full viscoelastic directional droplet stretch,
 *   3D lens tilt, and coupled 2D elastic recoil matching the rest of the app.
 * - In [GlassStyle.FROSTED] or solid white primary controls: crisp matte press-in (`0.97f` / `0.96f`).
 * Respects `LocalReduceMotion` via instant `snap()` scale and opacity-only fade.
 */
fun Modifier.playerPressable(
    enabled: Boolean = true,
    isWhiteElement: Boolean = false,
    role: Role? = Role.Button,
    onClickLabel: String? = null,
    interactionSource: MutableInteractionSource? = null,
    debounceIntervalMs: Long = 0L,
    pressState: LiquidPressState? = null,
    liquidSwellScale: Float = NetvioMotionTokens.LiquidButtonSwellScalePill,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit
): Modifier = composed {
    val isLiquidGlass = LocalGlassStyle.current == GlassStyle.LIQUID
    if (isLiquidGlass && !isWhiteElement) {
        val activePressState = pressState ?: rememberLiquidPressState()
        return@composed this.liquidGlassPressable(
            pressState = activePressState,
            enabled = enabled,
            swellScale = liquidSwellScale,
            role = role,
            onClickLabel = onClickLabel,
            interactionSource = interactionSource,
            debounceIntervalMs = debounceIntervalMs,
            onLongClick = onLongClick,
            onClick = onClick
        )
    }

    val reduceMotion = LocalReduceMotion.current
    val actualSource = interactionSource ?: remember { MutableInteractionSource() }
    val isPressed by actualSource.collectIsPressedAsState()

    val targetScale = when {
        !isPressed || !enabled || reduceMotion -> 1f
        isWhiteElement -> NetvioMotionTokens.PressScaleLarge
        else -> PlayerTokens.PressScaleFactor
    }

    val scale by animateFloatAsState(
        targetValue = targetScale,
        animationSpec = when {
            reduceMotion -> snap()
            isPressed -> tween(PlayerTokens.PressFeedbackInMs, easing = PlayerTokens.EaseOut)
            else -> NetvioMotionTokens.SpringPress
        },
        label = "playerPressScale"
    )

    val washAlpha by animateFloatAsState(
        targetValue = if (isPressed && enabled) (if (isWhiteElement) 0.88f else 0.12f) else (if (isWhiteElement) 1f else 0f),
        animationSpec = if (isPressed) {
            tween(if (reduceMotion) PlayerTokens.ReduceMotionFadeInMs else PlayerTokens.PressFeedbackInMs)
        } else {
            tween(if (reduceMotion) PlayerTokens.ReduceMotionFadeOutMs else PlayerTokens.PressFeedbackOutMs)
        },
        label = "playerPressWash"
    )

    val lastClickTime = remember { longArrayOf(-100000L) }
    val guardedOnClick = remember(onClick, debounceIntervalMs) {
        {
            if (debounceIntervalMs <= 0L) {
                onClick()
            } else {
                val now = SystemClock.elapsedRealtime()
                if (now - lastClickTime[0] >= debounceIntervalMs) {
                    lastClickTime[0] = now
                    onClick()
                }
            }
        }
    }

    val clickModifier = if (onLongClick != null) {
        Modifier.combinedClickable(
            interactionSource = actualSource,
            indication = null,
            enabled = enabled,
            role = role,
            onClickLabel = onClickLabel,
            onLongClick = onLongClick,
            onClick = guardedOnClick
        )
    } else {
        Modifier.clickable(
            interactionSource = actualSource,
            indication = null,
            enabled = enabled,
            role = role,
            onClickLabel = onClickLabel,
            onClick = guardedOnClick
        )
    }

    this
        .graphicsLayer {
            clip = false
            scaleX = scale
            scaleY = scale
            if (isWhiteElement) {
                alpha = washAlpha
            }
        }
        .then(
            if (!isWhiteElement) {
                Modifier.drawBehind {
                    if (washAlpha > 0.001f) {
                        drawRect(Color.White.copy(alpha = washAlpha))
                    }
                }
            } else {
                Modifier
            }
        )
        .then(clickModifier)
}

private val TOKEN_4K_REGEX = Regex("""\b(?:4k|2160p?|uhd)\b""")
private val TOKEN_2K_REGEX = Regex("""\b(?:2k|1440p?|qhd)\b""")
private val TOKEN_1080_REGEX = Regex("""\b(?:1080p?|fhd)\b""")
private val TOKEN_720_REGEX = Regex("""\b(?:720p?|hd)\b""")
private val TOKEN_SD_REGEX = Regex("""\b(?:480p?|360p?|sd)\b""")
private val TOKEN_NOISE_REGEX = Regex("""(?i)\b(?:4khdhub|ds4k|hdr10\+?|hdr|hdrip|hdts|hdtv|hdtc|hdcam)\b""")

private fun cleanQualityLabelForTokenMatch(label: String): String =
    label.replace('_', ' ')
        .replace(TOKEN_NOISE_REGEX, " ")
        .lowercase(java.util.Locale.US)

/**
 * Resolves the quality icon drawable and concise badge label (e.g. 4K, 1080p, Auto).
 */
fun resolveQualityIconAndLabel(quality: VideoQualityOption?): Pair<Int, String> {
    if (quality == null || ((quality.isAuto || quality.id == "auto") && (quality.height == null || quality.height <= 0))) {
        return R.drawable.ic_quality_all to "Auto"
    }
    val h = quality.height
    val lbl = cleanQualityLabelForTokenMatch(quality.label)
    return when {
        h != null && h >= 2160 || (h == null && TOKEN_4K_REGEX.containsMatchIn(lbl)) -> {
            R.drawable.ic_quality_4k to "4K"
        }
        h != null && h >= 1440 || (h == null && TOKEN_2K_REGEX.containsMatchIn(lbl)) -> {
            R.drawable.ic_quality_2k to "1440p"
        }
        h != null && h >= 1080 || (h == null && TOKEN_1080_REGEX.containsMatchIn(lbl)) -> {
            R.drawable.ic_quality_fhd to "1080p"
        }
        h != null && h >= 720 || (h == null && TOKEN_720_REGEX.containsMatchIn(lbl)) -> {
            R.drawable.ic_quality_hd to "720p"
        }
        h != null && h <= 480 || (h == null && TOKEN_SD_REGEX.containsMatchIn(lbl)) -> {
            R.drawable.ic_quality_sd to "480p"
        }
        else -> {
            val display = if (quality.height != null) "${quality.height}p" else quality.label.take(8)
            R.drawable.ic_quality_fhd to display
        }
    }
}

/**
 * Resolves the quality icon drawable and rich human-readable title (e.g. "4K Ultra HD", "1080p Full HD").
 */
fun resolveQualityFullTitle(quality: VideoQualityOption?): Pair<Int, String> {
    if (quality == null || ((quality.isAuto || quality.id == "auto") && (quality.height == null || quality.height <= 0))) {
        return R.drawable.ic_quality_all to "Auto (Adaptive)"
    }
    val h = quality.height
    val lbl = cleanQualityLabelForTokenMatch(quality.label)
    return when {
        h != null && h >= 2160 || (h == null && TOKEN_4K_REGEX.containsMatchIn(lbl)) -> {
            R.drawable.ic_quality_4k to "4K Ultra HD"
        }
        h != null && h >= 1440 || (h == null && TOKEN_2K_REGEX.containsMatchIn(lbl)) -> {
            R.drawable.ic_quality_2k to "1440p Quad HD"
        }
        h != null && h >= 1080 || (h == null && TOKEN_1080_REGEX.containsMatchIn(lbl)) -> {
            R.drawable.ic_quality_fhd to "1080p Full HD"
        }
        h != null && h >= 720 || (h == null && TOKEN_720_REGEX.containsMatchIn(lbl)) -> {
            R.drawable.ic_quality_hd to "720p HD"
        }
        h != null && h <= 480 || (h == null && TOKEN_SD_REGEX.containsMatchIn(lbl)) -> {
            R.drawable.ic_quality_sd to "480p SD"
        }
        else -> {
            val display = if (quality.height != null) "${quality.height}p" else quality.label
            R.drawable.ic_quality_fhd to display
        }
    }
}


/**
 * Resolves the active playback resolution label for HUD / player state indicators.
 * Strictly prioritizes actual decoded engine dimensions before unverified server strings.
 */
fun resolvePlaybackResolutionLabel(
    mediaFormatInfo: MediaFormatInfo?,
    selectedQuality: VideoQualityOption?,
    selectedServer: ServerSourceOption?
): String {
    val isExplicitManualQuality = selectedQuality != null &&
        !selectedQuality.isAuto &&
        selectedQuality.id != "auto" &&
        (selectedQuality.height ?: 0) > 0

    val base = when {
        isExplicitManualQuality -> resolveQualityFullTitle(selectedQuality).second
        !mediaFormatInfo?.resolutionBadge.isNullOrBlank() -> {
            val badgeClean = cleanQualityLabelForTokenMatch(mediaFormatInfo.resolutionBadge)
            when {
                TOKEN_4K_REGEX.containsMatchIn(badgeClean) -> "4K Ultra HD"
                TOKEN_2K_REGEX.containsMatchIn(badgeClean) -> "1440p Quad HD"
                TOKEN_1080_REGEX.containsMatchIn(badgeClean) -> "1080p Full HD"
                TOKEN_720_REGEX.containsMatchIn(badgeClean) -> "720p HD"
                TOKEN_SD_REGEX.containsMatchIn(badgeClean) -> "480p SD"
                else -> mediaFormatInfo.resolutionBadge
            }
        }
        selectedQuality != null && (selectedQuality.height ?: 0) > 0 -> {
            resolveQualityFullTitle(selectedQuality).second
        }
        !selectedServer?.resolutionLabel.isNullOrBlank() -> {
            val serverClean = cleanQualityLabelForTokenMatch(selectedServer.resolutionLabel)
            when {
                TOKEN_4K_REGEX.containsMatchIn(serverClean) -> "4K Ultra HD"
                TOKEN_2K_REGEX.containsMatchIn(serverClean) -> "1440p Quad HD"
                TOKEN_1080_REGEX.containsMatchIn(serverClean) -> "1080p Full HD"
                TOKEN_720_REGEX.containsMatchIn(serverClean) -> "720p HD"
                TOKEN_SD_REGEX.containsMatchIn(serverClean) -> "480p SD"
                else -> selectedServer.resolutionLabel
            }
        }
        selectedQuality?.isAuto == true -> "Auto (Adaptive)"
        else -> "Unknown resolution"
    }

    // Dynamic range here comes from source metadata strings only; the
    // decoded stream is never verified, so label it as source-claimed.
    val hdrTag = when {
        mediaFormatInfo?.hasDolbyVision == true -> "Vision (claimed)"
        mediaFormatInfo?.dynamicRangeBadge?.contains("HDR10+", ignoreCase = true) == true -> "HDR10+ (claimed)"
        mediaFormatInfo?.hasHdr == true -> "HDR (claimed)"
        selectedServer?.resolutionLabel?.contains("HDR", ignoreCase = true) == true -> "HDR (claimed)"
        else -> null
    }

    return if (hdrTag != null && !base.contains("HDR", ignoreCase = true) && !base.contains("Vision", ignoreCase = true)) {
        "$base $hdrTag"
    } else {
        base
    }
}
