package com.netvio.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeTint

/**
 * Optical geometry presets for Apple Liquid Glass surfaces.
 */
enum class LiquidGlassPreset {
    /** Primary floating navigation bar or bottom capsule (~64dp height, fluid edge lens). */
    FLOATING_CHROME,
    /** Compact floating pills, action buttons, and search/filter chips. */
    COMPACT_PILL,
    /** Vertical tablet/TV navigation rail with tall vertical refraction edges. */
    RAIL,
    /** Top-docked sticky header bar: bends scrolling backdrop light cleanly along its bottom meniscus. */
    HEADER_BAR
}

/**
 * Surface material tone variant for Liquid Glass buttons and capsules.
 */
enum class LiquidGlassVariant {
    /** Clear dark optical crystal (secondary pills, circular icon droplets). */
    DARK_CRYSTAL,
    /** High-prominence pearl liquid crystal (primary CTA like Hero Play while keeping ink legibility). */
    PROMINENT_LIGHT
}

/**
 * Resolved optical shader parameters for a [LiquidGlassPreset].
 */
@Immutable
data class LiquidGlassSpec(
    val refractionHeight: Dp,
    val refractionAmount: Dp,
    val pressRefractionBoost: Dp,
    val opticalBlurRadius: Dp,
    val hardwarePreBlurRadius: Dp = 1.6.dp,
    val dispersion: Float,
    val depthEffect: Float,
    val strokeWidth: Dp,
    val strokeBlurRadius: Dp
)

/**
 * Centralized Apple Liquid Glass design tokens for floating capsules, rails, and interactive buttons.
 * Top-docked headers use dedicated smoked-grey tokens in [EuthopiarHeaderLiquidTokens].
 */
object EuthopiarLiquidGlassTokens {
    // Backdrop Vibrancy ColorMatrix (clean Apple luminance-preserving transmission without oversaturating posters)
    const val VibrancySaturation: Float = 1.20f
    const val VibrancyContrast: Float = 1.04f
    const val VibrancyBrightness: Float = 4f

    // Primary Key Light Direction (~10:30 o'clock overhead-left; paired in shader with 4:30 counter-TIR bounce)
    const val KeyLightDirX: Float = -0.58f
    const val KeyLightDirY: Float = -0.815f
    const val KeyLightFalloff: Float = 1.85f
    const val CounterLightScale: Float = 0.52f
    const val CounterLightFalloff: Float = 2.25f
    const val AmbientPerimeterRim: Float = 0.08f

    // Rim Specular & Overhead Ambient Surface Sheen
    const val HighlightAlphaBaseDark: Float = 0.56f
    const val HighlightAlphaBaseAmoled: Float = 0.48f
    const val HighlightAlphaPressBoost: Float = 0.24f
    const val HighlightAlphaMax: Float = 0.88f
    const val SheenTopAlpha: Float = 0.035f
    const val SheenMidAlpha: Float = 0.010f

    // Interactive Button Radial Touch Glow & Rim Illumination (translucent glass surge, never flat paper)
    const val ButtonCrystalBlurRadiusAlphaTint: Float = 0.22f
    const val PressGlassLiftAlpha: Float = 0.16f
    const val TouchGlowCenterAlpha: Float = 0.46f
    const val TouchGlowMidAlpha: Float = 0.16f
    const val TouchRimBoostAlpha: Float = 0.42f
    const val ProminentLightRestTintAlpha: Float = 0.84f
    const val ProminentLightPressedTintAlpha: Float = 0.92f

    // Optical Glaze Tints (clear dark water-crystal transmission matching iPadOS Liquid Glass)
    val GlazeDark: Color = Color(0xFF14161D).copy(alpha = 0.24f)
    val GlazeAmoled: Color = Color(0xFF0A0C12).copy(alpha = 0.30f)
    val BackdropBaseDark: Color = Color(0xFF101218)
    val BackdropBaseAmoled: Color = Color(0xFF06070B)

    // Crystal optical transmission for inline non-nested buttons (zero Frosted Haze grain in Liquid mode)
    val CrystalBlurRadius: Dp = 2.8.dp
    const val CrystalNoiseFactor: Float = 0f
    val OverlayCrystalBlurRadius: Dp = 8.dp

    // API 31–32 / Disabled Fallback Haze (preserves Apple clarity when AGSL unavailable)
    val FallbackHazeTint: Color = Color(0xFF0E1016).copy(alpha = 0.38f)
    val FallbackHazeBlur: Dp = 20.dp
    const val FallbackHazeNoise: Float = 0.018f

    // Active Liquid Droplet Indicator Alphas (calm frosted rest -> glowing crystal lens while sliding/pressed)
    const val DropletRestFillAlpha: Float = 0.18f
    const val DropletActiveFillBoost: Float = 0.14f
    const val DropletRimHighlightAlpha: Float = 0.72f
    const val DropletRimLowlightAlpha: Float = 0.26f
    const val DropletUndersideShadowAlpha: Float = 0.20f

    fun crystalHazeTints(
        isAmoled: Boolean,
        variant: LiquidGlassVariant = LiquidGlassVariant.DARK_CRYSTAL,
        pressProgress: Float = 0f
    ): List<HazeTint> {
        val t = pressProgress.coerceIn(0f, 1f)
        return when (variant) {
            LiquidGlassVariant.PROMINENT_LIGHT -> listOf(
                HazeTint(Color.White.copy(alpha = ProminentLightRestTintAlpha + (ProminentLightPressedTintAlpha - ProminentLightRestTintAlpha) * t))
            )
            LiquidGlassVariant.DARK_CRYSTAL -> listOf(
                HazeTint(
                    color = Color(0xFFC4CEE2).copy(alpha = 0.24f + 0.14f * t),
                    blendMode = androidx.compose.ui.graphics.BlendMode.Overlay
                ),
                HazeTint(
                    color = if (isAmoled) {
                        Color(0xFF0B0E16).copy(alpha = (0.28f - 0.08f * t).coerceAtLeast(0.14f))
                    } else {
                        Color(0xFF121622).copy(alpha = (ButtonCrystalBlurRadiusAlphaTint - 0.06f * t).coerceAtLeast(0.12f))
                    }
                )
            )
        }
    }

    fun glazeFill(
        isAmoled: Boolean,
        variant: LiquidGlassVariant = LiquidGlassVariant.DARK_CRYSTAL,
        pressProgress: Float = 0f
    ): Color = when (variant) {
        LiquidGlassVariant.DARK_CRYSTAL -> if (isAmoled) GlazeAmoled else GlazeDark
        LiquidGlassVariant.PROMINENT_LIGHT -> Color.White.copy(
            alpha = ProminentLightRestTintAlpha + (ProminentLightPressedTintAlpha - ProminentLightRestTintAlpha) * pressProgress.coerceIn(0f, 1f)
        )
    }

    fun backdropBaseFill(isAmoled: Boolean): Color = if (isAmoled) BackdropBaseAmoled else BackdropBaseDark

    fun highlightAlpha(isAmoled: Boolean, pressProgress: Float = 0f): Float {
        val base = if (isAmoled) HighlightAlphaBaseAmoled else HighlightAlphaBaseDark
        return (base + HighlightAlphaPressBoost * pressProgress.coerceIn(0f, 1f))
            .coerceAtMost(HighlightAlphaMax)
    }

    fun specFor(preset: LiquidGlassPreset): LiquidGlassSpec = when (preset) {
        LiquidGlassPreset.FLOATING_CHROME -> LiquidGlassSpec(
            refractionHeight = 22.dp,
            refractionAmount = 26.dp,
            pressRefractionBoost = 3.5.dp,
            opticalBlurRadius = 11.dp,
            hardwarePreBlurRadius = 2.4.dp,
            dispersion = 0.15f,
            depthEffect = 0.24f,
            strokeWidth = 0.85.dp,
            strokeBlurRadius = 0.40.dp
        )
        LiquidGlassPreset.COMPACT_PILL -> LiquidGlassSpec(
            refractionHeight = 14.dp,
            refractionAmount = 15.dp,
            pressRefractionBoost = 2.5.dp,
            opticalBlurRadius = 8.5.dp,
            hardwarePreBlurRadius = 2.0.dp,
            dispersion = 0.11f,
            depthEffect = 0.18f,
            strokeWidth = 0.80.dp,
            strokeBlurRadius = 0.35.dp
        )
        LiquidGlassPreset.RAIL -> LiquidGlassSpec(
            refractionHeight = 20.dp,
            refractionAmount = 22.dp,
            pressRefractionBoost = 2.5.dp,
            opticalBlurRadius = 11.dp,
            hardwarePreBlurRadius = 2.6.dp,
            dispersion = 0.13f,
            depthEffect = 0.22f,
            strokeWidth = 0.85.dp,
            strokeBlurRadius = 0.40.dp
        )
        LiquidGlassPreset.HEADER_BAR -> LiquidGlassSpec(
            refractionHeight = 20.dp,
            refractionAmount = 24.dp,
            pressRefractionBoost = 0.dp,
            opticalBlurRadius = 11.dp,
            hardwarePreBlurRadius = 3.0.dp,
            dispersion = 0.12f,
            depthEffect = 0.14f,
            strokeWidth = 0.85.dp,
            strokeBlurRadius = 0.35.dp
        )
    }
}

/**
 * Dedicated Liquid Glass tokens for top-docked header bars (`TopHeaderBar`).
 * Uses a smoked cool-grey tint and bottom-directed (`0, +1`) grey specular meniscus rim (zero catchlight
 * along `y = 0`) paired with subtle bottom-edge optical refraction and clear water-glass diffusion.
 */
object EuthopiarHeaderLiquidTokens {
    val Preset: LiquidGlassPreset = LiquidGlassPreset.HEADER_BAR
    val GlazeDark: Color = Color(0xFF161922).copy(alpha = 0.26f)
    val GlazeAmoled: Color = Color(0xFF0D0F16).copy(alpha = 0.32f)
    val BackdropBaseDark: Color = Color(0xFF101218)
    val BackdropBaseAmoled: Color = Color(0xFF06070B)
    val RimColor: Color = Color(0xFFB4BCCB)
    val BottomSheenColor: Color = Color(0xFF9EA6B6).copy(alpha = 0.05f)
    const val BottomRimAlphaDark: Float = 0.38f
    const val BottomRimAlphaAmoled: Float = 0.32f
    const val BottomRimFalloff: Float = 1.65f

    /** Calibration for optical meniscus appear/disappear motion in Liquid Glass headers. */
    val Motion: HeaderMotionSpec get() = NetvioHeaderTokens.LiquidMotion

    fun glazeFill(isAmoled: Boolean): Color = if (isAmoled) GlazeAmoled else GlazeDark

    fun backdropBaseFill(isAmoled: Boolean): Color = if (isAmoled) BackdropBaseAmoled else BackdropBaseDark

    fun rimAlpha(isAmoled: Boolean): Float = if (isAmoled) BottomRimAlphaAmoled else BottomRimAlphaDark
}
