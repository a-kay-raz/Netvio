package com.netvio.ui.profile

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Shuffle
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.netvio.data.profile.CustomAvatarRepository
import com.netvio.data.profile.ProfileManager
import com.netvio.data.profile.ProfileType
import com.netvio.data.profile.UserProfile
import com.netvio.data.profile.defaultAvatarPresets
import com.netvio.data.profile.hashPin
import com.netvio.ui.components.EuthopiarSlideUpSheet
import com.netvio.ui.theme.AppFontFamily
import com.netvio.ui.theme.AppGlassTypography
import com.netvio.ui.theme.Dimens
import com.netvio.ui.theme.GoldAccent
import com.netvio.ui.theme.NetvioColors
import com.netvio.ui.theme.NetvioGlassTokens
import com.netvio.ui.theme.NetvioMotionTokens
import com.netvio.ui.theme.EuthopiarSlideUpTokens
import com.netvio.ui.theme.LocalAmoledMode
import com.netvio.ui.theme.LocalReduceMotion
import com.netvio.ui.theme.Motion
import com.netvio.ui.theme.ShapeCard
import com.netvio.ui.theme.ShapeFull
import com.netvio.ui.theme.ShapeL
import com.netvio.ui.theme.ShapeM
import com.netvio.ui.theme.euthopiarGlassCard
import com.netvio.ui.theme.pressable
import com.netvio.ui.theme.tabularNumbers
import kotlinx.coroutines.launch

// Netvio: no Premium/Vault/supporter cosmetics. The only scene is the
// free Summer Meadow banner bundled with the app; locked premium
// avatars/banners are not shown at all.
private const val SUMMER_MEADOW_BANNER_KEY = "scene.summer_meadow"
private const val SUMMER_MEADOW_ASSET = "file:///android_asset/banners/scenic/summer_meadow.webp"

private data class StudioSceneItem(val key: String, val label: String)

private val freeStudioScenes = listOf(
    StudioSceneItem(SUMMER_MEADOW_BANNER_KEY, "Summer Meadow")
)

private data class ResolvedStudioBanner(
    val title: String,
    val subtitle: String,
    val accentColor: Color,
)

private fun resolveStudioBanner(key: String, label: String? = null): ResolvedStudioBanner =
    ResolvedStudioBanner(
        title = label?.takeIf { it.isNotBlank() } ?: "Summer Meadow",
        subtitle = "Vintage camper overlooking the lake",
        accentColor = Color(0xFF6AC3E8),
    )

@Composable
private fun SummerMeadowBannerImage(
    contentDescription: String?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    coil3.compose.AsyncImage(
        model = coil3.request.ImageRequest.Builder(context)
            .data(SUMMER_MEADOW_ASSET)
            .build(),
        contentDescription = contentDescription,
        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
        modifier = modifier,
    )
}

private enum class StudioTab(val label: String) {
    AVATARS("Avatars"),
    SCENES("Scenes"),
    ACCESS("Access"),
}

/**
 * Full-screen kinetic Profile Studio subpage (replaces the cramped 560dp bottom sheet).
 *
 * Awwwards product-configurator architecture:
 * - Edge-to-edge living identity hero stage with profile banner, scroll-coupled parallax,
 *   constrained ambient color bleed into pure #000000 AMOLED, spring overshoot avatar pop,
 *   and instant Shuffle look interaction.
 * - Spatial category switcher (Avatars / Scenes / Access) with spacious grids
 *   (4-col avatars, 2-col widescreen scene lookbook,
 *   and calm Settings V3 Access slabs with inline Role selector).
 * - Pinned floating bottom CTA with safe-area padding & IME headroom.
 */
@Composable
fun ProfileStudioSheet(
    existingProfile: UserProfile?,
    canDelete: Boolean,
    onDismiss: () -> Unit,
    onSave: (name: String, avatarId: String, role: ProfileType, isKids: Boolean, pin: String?, pinHash: String?, bannerKey: String?) -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val isAmoled = LocalAmoledMode.current
    val reduceMotion = LocalReduceMotion.current

    val profileManager = remember { ProfileManager.getInstance(context) }
    val preferencesRepository = remember { com.netvio.data.preferences.PreferencesRepository.getInstance(context) }
    val existingProfiles by profileManager.profiles.collectAsState()
    val hiddenDefaultAvatars by preferencesRepository.hiddenDefaultAvatarIds.collectAsState(initial = emptySet())

    val initialName = remember { existingProfile?.name ?: "" }
    val initialAvatarId = remember {
        com.netvio.data.profile.normalizeProfileAvatarId(existingProfile?.avatarId)
    }
    val initialRole = remember { existingProfile?.type ?: ProfileType.STANDARD }
    val initialIsKids = remember { existingProfile?.isKidsProfile ?: false }
    val initialPinHash = remember { existingProfile?.pinHash }
    val initialPlainPin = remember { existingProfile?.pin }

    val initialBannerKey = remember {
        existingProfile?.equippedCosmetics?.get("pixel_banner")
            ?.takeIf { it == SUMMER_MEADOW_BANNER_KEY }
    }

    var name by remember { mutableStateOf(initialName) }
    var selectedAvatarId by remember { mutableStateOf(initialAvatarId) }
    var selectedBannerKey by remember { mutableStateOf(initialBannerKey) }
    var selectedRole by remember { mutableStateOf(initialRole) }
    var isKids by remember { mutableStateOf(initialIsKids) }
    var pinHash by remember { mutableStateOf(initialPinHash) }
    var plainPin by remember { mutableStateOf(initialPlainPin) }
    var customizeAvatarRow by remember { mutableStateOf(false) }
    var pendingTransferPrompt by remember { mutableStateOf<Triple<String, String, String>?>(null) }

    val pagerState = rememberPagerState(initialPage = 0, pageCount = { StudioTab.entries.size })
    val activeTab = StudioTab.entries[pagerState.currentPage]
    val avatarsScroll = rememberScrollState()
    val scenesScroll = rememberScrollState()
    val accessScroll = rememberScrollState()
    var shuffleSpins by remember { mutableStateOf(0f) }
    val avatarPop = remember { Animatable(1f) }
    val enterAnim = remember { Animatable(if (reduceMotion) 1f else 0f) }
    var isClosing by remember { mutableStateOf(false) }

    val isPinSet = !pinHash.isNullOrBlank() || !plainPin.isNullOrBlank()

    var showPinCreator by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showDiscardConfirm by remember { mutableStateOf(false) }
    var roleDropdownExpanded by remember { mutableStateOf(false) }
    var isSaving by remember { mutableStateOf(false) }
    var validationError by remember { mutableStateOf<String?>(null) }
    var avatarError by remember { mutableStateOf<String?>(null) }
    var isNameFocused by remember { mutableStateOf(false) }

    var pendingCropBitmap by remember { mutableStateOf<Bitmap?>(null) }
    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            val bitmap = ImageCropUtils.loadBitmapFromUri(context, uri)
            if (bitmap != null) {
                avatarError = null
                pendingCropBitmap = bitmap
            } else {
                avatarError = "Unable to load that image. Choose another photo."
            }
        }
    }

    val hasUnsavedChanges = name.trim() != initialName.trim() ||
        selectedAvatarId != initialAvatarId ||
        selectedBannerKey != initialBannerKey ||
        selectedRole != initialRole ||
        isKids != initialIsKids ||
        pinHash != initialPinHash ||
        plainPin != initialPlainPin

    val coroutineScope = rememberCoroutineScope()
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    var bypassUnsavedGuard by remember { mutableStateOf(false) }

    // Free-only: no gifted/premium avatars, Summer Meadow is the one scene.
    val unlockedGiftAvatars: List<StudioSceneItem> = emptyList()
    val unlockedPixelBanners: List<StudioSceneItem> = freeStudioScenes

    val visibleDefaults = remember(defaultAvatarPresets, hiddenDefaultAvatars, selectedAvatarId) {
        defaultAvatarPresets.filter { it.id !in hiddenDefaultAvatars || it.id == selectedAvatarId }
    }

    LaunchedEffect(Unit) {
        if (!reduceMotion) {
            enterAnim.animateTo(1f, tween(260, easing = Motion.EaseOutQuint))
        }
    }

    fun triggerAvatarPop() {
        if (reduceMotion) return
        coroutineScope.launch {
            avatarPop.snapTo(0.86f)
            avatarPop.animateTo(
                targetValue = 1f,
                animationSpec = spring(dampingRatio = 0.56f, stiffness = 520f)
            )
        }
    }

    fun dismissWithMotion(afterDismiss: () -> Unit = onDismiss) {
        if (isClosing) return
        isClosing = true
        focusManager.clearFocus()
        keyboardController?.hide()
        if (reduceMotion) {
            afterDismiss()
        } else {
            coroutineScope.launch {
                enterAnim.animateTo(0f, tween(170, easing = Motion.EaseOutQuint))
                afterDismiss()
            }
        }
    }

    fun requestClose() {
        focusManager.clearFocus()
        keyboardController?.hide()
        if (!bypassUnsavedGuard && hasUnsavedChanges) {
            showDiscardConfirm = true
        } else {
            dismissWithMotion(onDismiss)
        }
    }

    fun handleSave() {
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) {
            validationError = "Enter a name"
            coroutineScope.launch { pagerState.animateScrollToPage(StudioTab.ACCESS.ordinal) }
            return
        }
        val isDuplicate = existingProfiles.any {
            it.id != existingProfile?.id && it.name.trim().equals(trimmedName, ignoreCase = true)
        }
        if (isDuplicate) {
            validationError = "That name is already taken"
            coroutineScope.launch { pagerState.animateScrollToPage(StudioTab.ACCESS.ordinal) }
            return
        }
        validationError = null
        isSaving = true
        bypassUnsavedGuard = true
        dismissWithMotion {
            onSave(trimmedName, selectedAvatarId, selectedRole, isKids, plainPin, pinHash, selectedBannerKey)
        }
    }

    fun shuffleLook() {
        val availableAvatars = buildList {
            addAll(visibleDefaults.map { it.id })
            addAll(unlockedGiftAvatars.map { it.key })
        }.filter { it != selectedAvatarId }
        val availableBanners = unlockedPixelBanners.map { it.key }
        shuffleSpins += 360f
        if (reduceMotion) {
            if (availableAvatars.isNotEmpty()) selectedAvatarId = availableAvatars.random()
            if (availableBanners.isNotEmpty()) {
                val next = availableBanners.filter { it != selectedBannerKey }
                selectedBannerKey = (if (next.isNotEmpty()) next else availableBanners).random()
            }
            haptic.performHapticFeedback(HapticFeedbackType.Confirm)
            return
        }
        coroutineScope.launch {
            val steps = 3
            repeat(steps) { step ->
                if (availableAvatars.isNotEmpty()) selectedAvatarId = availableAvatars.random()
                if (availableBanners.isNotEmpty()) {
                    val next = availableBanners.filter { it != selectedBannerKey }
                    selectedBannerKey = (if (next.isNotEmpty()) next else availableBanners).random()
                }
                if (step < steps - 1) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    avatarPop.snapTo(0.92f)
                    avatarPop.animateTo(1f, tween(55, easing = Motion.EaseOutQuint))
                    kotlinx.coroutines.delay(55L)
                } else {
                    haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                    avatarPop.snapTo(0.84f)
                    avatarPop.animateTo(1f, spring(dampingRatio = 0.50f, stiffness = 500f))
                }
            }
        }
    }

    val resolvedBannerAccent = remember(selectedBannerKey) {
        selectedBannerKey?.takeIf { it.isNotBlank() }?.let { key ->
            resolveStudioBanner(key).accentColor
        } ?: Color.White
    }
    val smoothAmbientColor by animateColorAsState(
        targetValue = if (!selectedBannerKey.isNullOrBlank()) resolvedBannerAccent else Color(0xFF9BA2B2),
        animationSpec = if (reduceMotion) snap() else tween(380, easing = Motion.EaseOutQuint),
        label = "studioAmbientColor"
    )
    val shuffleRotation by animateFloatAsState(
        targetValue = shuffleSpins,
        animationSpec = if (reduceMotion) snap() else spring(dampingRatio = 0.72f, stiffness = 360f),
        label = "studioShuffleSpin"
    )

    val canvasBg = if (isAmoled) Color.Black else Color(0xFF0A0A0D)
    val density = LocalDensity.current

    Dialog(
        onDismissRequest = ::requestClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        )
    ) {
        com.netvio.ui.components.IsolateSeparateWindowOverlayLocals {
            BackHandler { requestClose() }

            val animVal = enterAnim.value.coerceIn(0f, 1f)
            val enterShiftPx = with(density) { 28.dp.toPx() }
            val scrollY = when (activeTab) {
                StudioTab.AVATARS -> avatarsScroll.value.toFloat()
                StudioTab.SCENES -> scenesScroll.value.toFloat()
                StudioTab.ACCESS -> accessScroll.value.toFloat()
            }

            Box(
                modifier = modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        alpha = animVal
                        translationY = if (reduceMotion) 0f else (1f - animVal) * enterShiftPx
                    }
                    .background(canvasBg)
                    .drawBehind {
                        // Subtle constrained top ambient glow fading cleanly into #000000 AMOLED
                        val glowPeak = if (isAmoled) 0.19f else 0.24f
                        drawRect(
                            brush = Brush.radialGradient(
                                0.0f to smoothAmbientColor.copy(alpha = glowPeak),
                                0.55f to smoothAmbientColor.copy(alpha = glowPeak * 0.22f),
                                1.0f to Color.Transparent,
                                center = androidx.compose.ui.geometry.Offset(size.width * 0.5f, size.height * 0.08f),
                                radius = size.width * 0.92f
                            )
                        )
                    }
                    .imePadding()
            ) {
                Column(
                    modifier = Modifier.fillMaxSize()
                ) {
                    // 1 · Minimal Framed Product-Showcase Hero Stage (crisp native pixel aspect, zero stretch!)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(horizontal = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        // True dead-center top navigation bar
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.CenterStart)
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.08f))
                                    .border(0.75.dp, Color.White.copy(alpha = 0.14f), CircleShape)
                                    .pressable(scaleDown = 0.92f, role = Role.Button, onClick = ::requestClose),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                                    contentDescription = "Back",
                                    tint = Color.White,
                                    modifier = Modifier.size(18.dp)
                                )
                            }

                            Text(
                                text = if (existingProfile != null) "Edit profile" else "New profile",
                                style = TextStyle(
                                    fontFamily = AppFontFamily,
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 15.sp,
                                    color = Color.White.copy(alpha = 0.94f)
                                ),
                                modifier = Modifier.align(Alignment.Center)
                            )

                            Row(
                                modifier = Modifier
                                    .align(Alignment.CenterEnd)
                                    .height(34.dp)
                                    .clip(CircleShape)
                                    .background(Color.White.copy(alpha = 0.09f))
                                    .border(0.75.dp, Color.White.copy(alpha = 0.14f), CircleShape)
                                    .pressable(scaleDown = 0.92f, role = Role.Button, onClick = ::shuffleLook)
                                    .padding(horizontal = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Shuffle,
                                    contentDescription = "Shuffle look",
                                    tint = Color.White,
                                    modifier = Modifier
                                        .size(13.5.dp)
                                        .graphicsLayer { rotationZ = shuffleRotation }
                                )
                                Text(
                                    text = "Shuffle",
                                    style = TextStyle(
                                        fontFamily = AppFontFamily,
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 12.sp,
                                        color = Color.White
                                    )
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        // Tight Settings-matched hero banner showcase (zero top bloat, swipeable left/right!)
                        var heroDragAccum by remember { mutableStateOf(0f) }
                        val heroCycleOffset = remember { Animatable(0f) }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(142.dp),
                            contentAlignment = Alignment.TopCenter
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(100.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color(0xFF121216))
                                    .border(
                                        width = 0.75.dp,
                                        color = if (!selectedBannerKey.isNullOrBlank()) {
                                            smoothAmbientColor.copy(alpha = 0.30f)
                                        } else {
                                            Color.White.copy(alpha = 0.10f)
                                        },
                                        shape = RoundedCornerShape(14.dp)
                                    )
                                    .pointerInput(unlockedPixelBanners, selectedBannerKey) {
                                        if (unlockedPixelBanners.size <= 1) return@pointerInput
                                        detectHorizontalDragGestures(
                                            onDragStart = { heroDragAccum = 0f },
                                            onDragCancel = {
                                                heroDragAccum = 0f
                                                coroutineScope.launch { heroCycleOffset.animateTo(0f, spring(dampingRatio = 0.8f, stiffness = 420f)) }
                                            },
                                            onDragEnd = {
                                                val threshold = 64.dp.toPx()
                                                if (kotlin.math.abs(heroDragAccum) >= threshold) {
                                                    val step = if (heroDragAccum < 0f) 1 else -1
                                                    val curIdx = unlockedPixelBanners.indexOfFirst { it.key == selectedBannerKey }
                                                    val nextIdx = if (curIdx < 0) {
                                                        if (step > 0) 0 else unlockedPixelBanners.lastIndex
                                                    } else {
                                                        (curIdx + step + unlockedPixelBanners.size) % unlockedPixelBanners.size
                                                    }
                                                    val candidate = unlockedPixelBanners[nextIdx]
                                                    selectedBannerKey = candidate.key
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    triggerAvatarPop()
                                                }
                                                heroDragAccum = 0f
                                                coroutineScope.launch { heroCycleOffset.animateTo(0f, spring(dampingRatio = 0.78f, stiffness = 460f)) }
                                            },
                                            onHorizontalDrag = { _, dragAmount ->
                                                heroDragAccum += dragAmount
                                                coroutineScope.launch {
                                                    heroCycleOffset.snapTo((heroDragAccum * 0.22f).coerceIn(-28f, 28f))
                                                }
                                            }
                                        )
                                    }
                            ) {
                                if (!selectedBannerKey.isNullOrBlank()) {
                                    Crossfade(
                                        targetState = selectedBannerKey,
                                        animationSpec = if (reduceMotion) snap() else tween(220, easing = Motion.EaseOutQuint),
                                        label = "studioHeroBanner",
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .graphicsLayer {
                                                if (!reduceMotion) {
                                                    translationX = heroCycleOffset.value
                                                }
                                            }
                                    ) { key ->
                                        val safeKey = key ?: return@Crossfade
                                        val resolvedBanner = remember(safeKey) {
                                            resolveStudioBanner(safeKey)
                                        }
                                        SummerMeadowBannerImage(
                                            contentDescription = resolvedBanner.title,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(
                                                Brush.verticalGradient(
                                                    0.0f to Color.Transparent,
                                                    0.64f to Color.Transparent,
                                                    1.0f to Color.Black.copy(alpha = 0.44f)
                                                )
                                            )
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(
                                                Brush.radialGradient(
                                                    0.0f to Color.White.copy(alpha = 0.06f),
                                                    1.0f to Color.Transparent
                                                )
                                            )
                                    )
                                }
                            }

                            // Crisp cutout avatar overlapping the banner's lower edge with overshoot pop
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .size(84.dp)
                                    .clip(CircleShape)
                                    .background(canvasBg)
                                    .padding(3.5.dp)
                                    .graphicsLayer {
                                        val s = avatarPop.value
                                        scaleX = s; scaleY = s
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                AvatarWithThinRing(
                                    avatarId = selectedAvatarId,
                                    avatarSize = 74.dp,
                                    ringGap = 2.dp,
                                    ringBorderWidth = 1.5.dp,
                                    ringColor = if (!selectedBannerKey.isNullOrBlank() || selectedAvatarId.startsWith("gift:")) {
                                        smoothAmbientColor.copy(alpha = 0.78f)
                                    } else {
                                        Color.White.copy(alpha = 0.45f)
                                    },
                                    onClick = { shuffleLook() }
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = if (name.isBlank()) "Your name" else name.trim(),
                                style = TextStyle(
                                    fontFamily = AppFontFamily,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 20.sp,
                                    letterSpacing = (-0.3).sp,
                                    color = if (name.isBlank()) Color.White.copy(alpha = 0.44f) else Color.White
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            ProfileGlassChip(
                                text = if (isKids) "Kids" else selectedRole.displayName,
                                showLockIcon = isPinSet
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    // 2 · Editorial Underline Tab Bar (eliminates stacked double white pills!)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .border(0.dp, Color.Transparent),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        StudioTab.entries.forEach { tab ->
                            val isSelected = activeTab == tab
                            val labelColor by animateColorAsState(
                                targetValue = if (isSelected) Color.White else Color.White.copy(alpha = 0.50f),
                                animationSpec = if (reduceMotion) snap() else tween(170, easing = Motion.EaseOutQuint),
                                label = "studioTabFg_${tab.name}"
                            )
                            val indicatorScale by animateFloatAsState(
                                targetValue = if (isSelected) 1f else 0f,
                                animationSpec = if (reduceMotion) snap() else spring(dampingRatio = 0.78f, stiffness = 460f),
                                label = "studioTabLine_${tab.name}"
                            )
                            val countStr = when (tab) {
                                StudioTab.AVATARS -> " ${visibleDefaults.size + unlockedGiftAvatars.size}"
                                StudioTab.SCENES -> if (unlockedPixelBanners.isNotEmpty()) " ${unlockedPixelBanners.size}" else ""
                                StudioTab.ACCESS -> ""
                            }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .pressable(scaleDown = 0.96f, role = Role.Tab) {
                                        if (!isSelected) {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            coroutineScope.launch {
                                                if (reduceMotion) pagerState.scrollToPage(tab.ordinal)
                                                else pagerState.animateScrollToPage(
                                                    tab.ordinal,
                                                    animationSpec = spring(dampingRatio = 0.86f, stiffness = 420f)
                                                )
                                            }
                                        }
                                    }
                                    .padding(top = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = "${tab.label}$countStr",
                                    style = TextStyle(
                                        fontFamily = AppFontFamily,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                        fontSize = 13.sp,
                                        color = labelColor
                                    ).tabularNumbers(),
                                    maxLines = 1
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(0.72f)
                                        .height(2.dp)
                                        .graphicsLayer {
                                            scaleX = indicatorScale
                                            alpha = indicatorScale
                                        }
                                        .clip(CircleShape)
                                        .background(Color.White)
                                )
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .height(0.75.dp)
                            .background(Color.White.copy(alpha = 0.08f))
                    )

                    // 3 · Swipeable HorizontalPager (each tab has its own independent scroll state!)
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        beyondViewportPageCount = 1,
                        verticalAlignment = Alignment.Top,
                    ) { pageIndex ->
                        val tab = StudioTab.entries[pageIndex]
                        val tabScroll = when (tab) {
                            StudioTab.AVATARS -> avatarsScroll
                            StudioTab.SCENES -> scenesScroll
                            StudioTab.ACCESS -> accessScroll
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(tabScroll)
                                .padding(horizontal = 16.dp)
                                .padding(top = 16.dp)
                        ) {
                            when (tab) {
                                StudioTab.AVATARS -> {

                                    // ── Category 1: Free ───────────────────────────────
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "Free · ${visibleDefaults.size}",
                                            style = TextStyle(
                                                fontFamily = AppFontFamily,
                                                fontWeight = FontWeight.Medium,
                                                fontSize = 12.5.sp,
                                                color = Color.White.copy(alpha = 0.72f)
                                            ).tabularNumbers()
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                            if (hiddenDefaultAvatars.isNotEmpty()) {
                                                Text(
                                                    text = "Restore",
                                                    style = TextStyle(
                                                        fontFamily = AppFontFamily,
                                                        fontSize = 12.sp,
                                                        color = Color.White.copy(alpha = 0.72f)
                                                    ),
                                                    modifier = Modifier.pressable(scaleDown = 0.94f) {
                                                        coroutineScope.launch { preferencesRepository.resetHiddenDefaultAvatars() }
                                                    }
                                                )
                                            }
                                            Text(
                                                text = if (customizeAvatarRow) "Done" else "Manage",
                                                style = TextStyle(
                                                    fontFamily = AppFontFamily,
                                                    fontWeight = FontWeight.Medium,
                                                    fontSize = 12.sp,
                                                    color = if (customizeAvatarRow) Color.White else Color.White.copy(alpha = 0.56f)
                                                ),
                                                modifier = Modifier.pressable(scaleDown = 0.94f) {
                                                    customizeAvatarRow = !customizeAvatarRow
                                                }
                                            )
                                        }
                                    }

                                    val gridEntries: List<String> = remember(visibleDefaults) {
                                        listOf("__PHOTO__") + visibleDefaults.map { it.id }
                                    }
                                    gridEntries.chunked(4).forEach { rowItems ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            rowItems.forEach { id ->
                                                if (id == "__PHOTO__") {
                                                    val customSel = selectedAvatarId.startsWith("custom:")
                                                    Column(
                                                        modifier = Modifier.weight(1f),
                                                        horizontalAlignment = Alignment.CenterHorizontally
                                                    ) {
                                                        Box(modifier = Modifier.size(68.dp), contentAlignment = Alignment.Center) {
                                                            if (customSel) {
                                                                AvatarWithThinRing(
                                                                    avatarId = selectedAvatarId,
                                                                    avatarSize = 60.dp,
                                                                    ringGap = 3.dp,
                                                                    isSelected = true,
                                                                    showSelectedCheck = true,
                                                                    isAvatarOption = true,
                                                                    onClick = { galleryLauncher.launch("image/*") }
                                                                )
                                                            } else {
                                                                DashedCircleButton(
                                                                    size = 62.dp,
                                                                    iconSize = 22.dp,
                                                                    contentDescription = "Upload photo",
                                                                    onClick = { galleryLauncher.launch("image/*") }
                                                                )
                                                            }
                                                        }
                                                        Spacer(modifier = Modifier.height(6.dp))
                                                        Text(
                                                            text = if (customSel) "Change" else "Photo",
                                                            style = TextStyle(
                                                                fontFamily = AppFontFamily,
                                                                fontSize = 11.sp,
                                                                color = if (customSel) Color.White else Color.White.copy(alpha = 0.56f)
                                                            )
                                                        )
                                                    }
                                                } else {
                                                    val isSel = selectedAvatarId == id
                                                    val totalSlots = visibleDefaults.size + unlockedGiftAvatars.size
                                                    val canHide = customizeAvatarRow && totalSlots > 1 && !isSel
                                                    val itemScale by animateFloatAsState(
                                                        targetValue = if (isSel && !customizeAvatarRow) 1.06f else 1f,
                                                        animationSpec = if (reduceMotion) snap() else spring(dampingRatio = 0.68f, stiffness = 460f),
                                                        label = "avScale_$id"
                                                    )
                                                    Column(
                                                        modifier = Modifier.weight(1f),
                                                        horizontalAlignment = Alignment.CenterHorizontally
                                                    ) {
                                                        Box(
                                                            modifier = Modifier
                                                                .size(68.dp)
                                                                .graphicsLayer { scaleX = itemScale; scaleY = itemScale },
                                                            contentAlignment = Alignment.Center
                                                        ) {
                                                            AvatarWithThinRing(
                                                                avatarId = id,
                                                                avatarSize = 60.dp,
                                                                ringGap = 3.dp,
                                                                isSelected = isSel && !customizeAvatarRow,
                                                                showSelectedCheck = true,
                                                                isAvatarOption = true,
                                                                modifier = Modifier.graphicsLayer { alpha = if (canHide) 0.72f else 1f },
                                                                onClick = {
                                                                    if (canHide) {
                                                                        coroutineScope.launch { preferencesRepository.setDefaultAvatarHidden(id, true) }
                                                                    } else {
                                                                        selectedAvatarId = id
                                                                        validationError = null
                                                                        avatarError = null
                                                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                                        triggerAvatarPop()
                                                                    }
                                                                }
                                                            )
                                                            if (canHide) {
                                                                Box(
                                                                    modifier = Modifier
                                                                        .align(Alignment.TopEnd)
                                                                        .size(20.dp)
                                                                        .clip(CircleShape)
                                                                        .background(NetvioColors.SurfaceHigh)
                                                                        .border(0.75.dp, Color.White.copy(alpha = 0.28f), CircleShape),
                                                                    contentAlignment = Alignment.Center
                                                                ) {
                                                                    Icon(
                                                                        imageVector = Icons.Outlined.Remove,
                                                                        contentDescription = "Hide",
                                                                        tint = NetvioColors.DestructiveText,
                                                                        modifier = Modifier.size(12.dp)
                                                                    )
                                                                }
                                                            }
                                                        }
                                                        Spacer(modifier = Modifier.height(6.dp))
                                                        Text(
                                                            text = if (canHide) "Hide" else if (isSel) "Active" else "",
                                                            style = TextStyle(
                                                                fontFamily = AppFontFamily,
                                                                fontWeight = FontWeight.Medium,
                                                                fontSize = 10.5.sp,
                                                                color = if (canHide) NetvioColors.DestructiveText else Color.White
                                                            ),
                                                            maxLines = 1
                                                        )
                                                    }
                                                }
                                            }
                                            repeat(4 - rowItems.size) { Spacer(modifier = Modifier.weight(1f)) }
                                        }
                                    }

                                    if (avatarError != null) {
                                        Text(
                                            text = avatarError!!,
                                            style = AppGlassTypography.caption.copy(color = NetvioColors.DestructiveText),
                                            modifier = Modifier.padding(top = 8.dp)
                                        )
                                    }
                                }

                                StudioTab.SCENES -> {
                                    // Top swipeable peeking carousel — free scenes.
                                    val initialCarouselIndex = remember(unlockedPixelBanners) {
                                        unlockedPixelBanners.indexOfFirst { it.key == selectedBannerKey }.coerceAtLeast(0)
                                    }
                                    val showcasePager = rememberPagerState(
                                        initialPage = initialCarouselIndex,
                                        pageCount = { unlockedPixelBanners.size }
                                    )
                                    LaunchedEffect(selectedBannerKey, unlockedPixelBanners) {
                                        val idx = unlockedPixelBanners.indexOfFirst { it.key == selectedBannerKey }
                                        if (idx >= 0 && idx != showcasePager.currentPage && !showcasePager.isScrollInProgress) {
                                            if (reduceMotion) showcasePager.scrollToPage(idx)
                                            else showcasePager.animateScrollToPage(
                                                idx,
                                                animationSpec = spring(dampingRatio = 0.85f, stiffness = 400f)
                                            )
                                        }
                                    }
                                    LaunchedEffect(showcasePager, unlockedPixelBanners) {
                                        var didDrag = false
                                        snapshotFlow { showcasePager.isScrollInProgress to showcasePager.settledPage }
                                            .collect { (scrolling, settled) ->
                                                if (scrolling) {
                                                    didDrag = true
                                                } else if (didDrag) {
                                                    didDrag = false
                                                    val item = unlockedPixelBanners.getOrNull(settled) ?: return@collect
                                                    if (selectedBannerKey != item.key) {
                                                        selectedBannerKey = item.key
                                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    }
                                                }
                                            }
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "Featured · ${showcasePager.currentPage + 1}/${unlockedPixelBanners.size}",
                                            style = TextStyle(fontFamily = AppFontFamily, fontWeight = FontWeight.Medium, fontSize = 12.5.sp, color = Color.White.copy(alpha = 0.82f)).tabularNumbers()
                                        )
                                        Text(
                                            text = "Swipe or tap",
                                            style = TextStyle(fontFamily = AppFontFamily, fontSize = 11.sp, color = Color.White.copy(alpha = 0.44f))
                                        )
                                    }

                                    HorizontalPager(
                                        state = showcasePager,
                                        contentPadding = PaddingValues(horizontal = 30.dp),
                                        pageSpacing = 12.dp,
                                        beyondViewportPageCount = 2,
                                        modifier = Modifier.fillMaxWidth().height(112.dp)
                                    ) { idx ->
                                        val item = unlockedPixelBanners[idx]
                                        val resolvedCard = remember(item.key, item.label) {
                                            resolveStudioBanner(item.key, item.label)
                                        }
                                        val isFree = item.key == SUMMER_MEADOW_BANNER_KEY
                                        val cardOwner: UserProfile? = null
                                        val isSel = selectedBannerKey == item.key
                                        val pageOffset = ((showcasePager.currentPage - idx) + showcasePager.currentPageOffsetFraction)
                                        val absOff = kotlin.math.abs(pageOffset).coerceIn(0f, 1.5f)
                                        val cardScale = 1f - (absOff * 0.10f).coerceAtMost(0.14f)
                                        val cardAlpha = 1f - (absOff * 0.42f).coerceAtMost(0.48f)
                                        val cardRot = (pageOffset * -3.5f).coerceIn(-5f, 5f)

                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(100.dp)
                                                .graphicsLayer {
                                                    if (!reduceMotion) {
                                                        scaleX = cardScale
                                                        scaleY = cardScale
                                                        alpha = cardAlpha
                                                        rotationZ = cardRot
                                                        shadowElevation = if (isSel) 26f else 10f
                                                    }
                                                    shape = RoundedCornerShape(14.dp)
                                                    clip = true
                                                }
                                                .border(
                                                    width = if (isSel) 1.5.dp else 0.75.dp,
                                                    color = if (isSel) Color.White else Color.White.copy(alpha = 0.16f),
                                                    shape = RoundedCornerShape(14.dp)
                                                )
                                                .pressable(scaleDown = 0.96f) {
                                                        selectedBannerKey = item.key
                                                        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                                                        triggerAvatarPop()
                                                        coroutineScope.launch {
                                                            if (reduceMotion) showcasePager.scrollToPage(idx)
                                                            else showcasePager.animateScrollToPage(idx)
                                                        }
                                                }
                                        ) {
                                            SummerMeadowBannerImage(
                                                contentDescription = resolvedCard.title,
                                                modifier = Modifier.fillMaxSize()
                                            )
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxSize()
                                                    .background(
                                                        Brush.verticalGradient(
                                                            0.0f to Color.Transparent,
                                                            0.50f to Color.Transparent,
                                                            1.0f to Color.Black.copy(alpha = 0.72f)
                                                        )
                                                    )
                                            )
                                            Row(
                                                modifier = Modifier
                                                    .align(Alignment.BottomStart)
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = resolvedCard.title,
                                                    style = TextStyle(fontFamily = AppFontFamily, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, color = Color.White),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                Spacer(modifier = Modifier.width(6.dp))
                                                val badgeLabel = when {
                                                    isSel -> "Active"
                                                    cardOwner != null -> "On ${cardOwner.name}"
                                                    isFree -> "Free"
                                                    else -> "Scene"
                                                }
                                                Text(
                                                    text = badgeLabel,
                                                    style = TextStyle(
                                                        fontFamily = AppFontFamily,
                                                        fontWeight = FontWeight.Medium,
                                                        fontSize = 10.sp,
                                                        color = when {
                                                            isSel -> Color.White
                                                            cardOwner != null -> GoldAccent
                                                            else -> Color.White.copy(alpha = 0.76f)
                                                        }
                                                    )
                                                )
                                            }
                                        }
                                    }

                                    Spacer(modifier = Modifier.height(14.dp))

                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = "All scenes · ${unlockedPixelBanners.size}",
                                            style = TextStyle(fontFamily = AppFontFamily, fontWeight = FontWeight.Medium, fontSize = 12.5.sp, color = Color.White.copy(alpha = 0.72f)).tabularNumbers()
                                        )
                                        Text(
                                            text = "Free",
                                            style = TextStyle(fontFamily = AppFontFamily, fontSize = 11.sp, color = Color.White.copy(alpha = 0.44f))
                                        )
                                    }

                                    // Compact 2-col widescreen grid (3.4:1 fits both 3.15:1 scenic and 4.5:1 pixel banners!)
                                    val noneEntry: StudioSceneItem? = null
                                    val gridScenes = remember(unlockedPixelBanners) { listOf(noneEntry) + unlockedPixelBanners }
                                    gridScenes.chunked(2).forEach { pair ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            pair.forEach { slotItem ->
                                                if (slotItem == null) {
                                                    val noneSel = selectedBannerKey.isNullOrBlank()
                                                    Column(
                                                        modifier = Modifier
                                                            .weight(1f)
                                                            .clip(RoundedCornerShape(12.dp))
                                                            .background(Color(0xFF141418))
                                                            .border(
                                                                width = if (noneSel) 1.5.dp else 0.75.dp,
                                                                color = if (noneSel) Color.White else Color.White.copy(alpha = 0.09f),
                                                                shape = RoundedCornerShape(12.dp)
                                                            )
                                                            .pressable(scaleDown = 0.96f) {
                                                                selectedBannerKey = null
                                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                            }
                                                    ) {
                                                        Box(
                                                            modifier = Modifier.fillMaxWidth().aspectRatio(3.4f).background(Color(0xFF0A0A0D)),
                                                            contentAlignment = Alignment.Center
                                                        ) {
                                                            Text("Minimal", style = TextStyle(fontFamily = AppFontFamily, fontSize = 11.sp, color = Color.White.copy(alpha = 0.46f)))
                                                        }
                                                        Text(
                                                            text = "None",
                                                            style = TextStyle(fontFamily = AppFontFamily, fontWeight = FontWeight.Medium, fontSize = 11.5.sp, color = Color.White),
                                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                                                        )
                                                    }
                                                } else {
                                                    val isSel = selectedBannerKey == slotItem.key
                                                    val isFree = slotItem.key == SUMMER_MEADOW_BANNER_KEY
                                                    val bannerOwner: UserProfile? = null
                                                    val resolved = remember(slotItem.key, slotItem.label) {
                                                        resolveStudioBanner(slotItem.key, slotItem.label)
                                                    }
                                                    Column(
                                                        modifier = Modifier
                                                            .weight(1f)
                                                            .clip(RoundedCornerShape(12.dp))
                                                            .background(Color(0xFF141418))
                                                            .border(
                                                                width = if (isSel) 1.5.dp else 0.75.dp,
                                                                color = if (isSel) Color.White else Color.White.copy(alpha = 0.09f),
                                                                shape = RoundedCornerShape(12.dp)
                                                            )
                                                            .pressable(scaleDown = 0.96f) {
                                                                    selectedBannerKey = if (isSel) null else slotItem.key
                                                                    haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                                                                    triggerAvatarPop()
                                                            }
                                                    ) {
                                                        Box(modifier = Modifier.fillMaxWidth().aspectRatio(3.4f)) {
                                                            SummerMeadowBannerImage(
                                                                contentDescription = resolved.title,
                                                                modifier = Modifier.fillMaxSize()
                                                            )
                                                            if (isSel) {
                                                                Box(
                                                                    modifier = Modifier
                                                                        .align(Alignment.TopEnd)
                                                                        .padding(6.dp)
                                                                        .size(18.dp)
                                                                        .clip(CircleShape)
                                                                        .background(Color.White),
                                                                    contentAlignment = Alignment.Center
                                                                ) {
                                                                    Icon(Icons.Outlined.Check, contentDescription = null, tint = Color(0xFF0A0A0D), modifier = Modifier.size(11.dp))
                                                                }
                                                            } else if (isFree) {
                                                                Text(
                                                                    text = "Free",
                                                                    style = TextStyle(fontFamily = AppFontFamily, fontSize = 9.sp, color = Color.White),
                                                                    modifier = Modifier
                                                                        .align(Alignment.TopStart)
                                                                        .padding(6.dp)
                                                                        .clip(CircleShape)
                                                                        .background(Color.Black.copy(alpha = 0.62f))
                                                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                                                )
                                                            } else if (bannerOwner != null) {
                                                                Text(
                                                                    text = "On ${bannerOwner.name}",
                                                                    style = TextStyle(fontFamily = AppFontFamily, fontSize = 9.sp, color = GoldAccent),
                                                                    modifier = Modifier
                                                                        .align(Alignment.TopStart)
                                                                        .padding(6.dp)
                                                                            .clip(ShapeFull)
                                                                            .background(Color.Black.copy(alpha = 0.72f))
                                                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                                                    )
                                                                }
                                                            }
                                                            Text(
                                                                text = resolved.title,
                                                                style = TextStyle(fontFamily = AppFontFamily, fontWeight = FontWeight.Medium, fontSize = 11.5.sp, color = Color.White),
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis,
                                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                                                            )
                                                        }
                                                    }
                                                }
                                                if (pair.size == 1) Spacer(modifier = Modifier.weight(1f))
                                            }
                                        }

                                }

                                StudioTab.ACCESS -> {
                                    ProfileStudioNameFieldSection(
                                        name = name,
                                        onNameChange = {
                                            if (it.length <= 20) {
                                                name = it
                                                if (validationError != null) validationError = null
                                            }
                                        },
                                        onClearName = {
                                            name = ""
                                            validationError = null
                                        },
                                        isNameFocused = isNameFocused,
                                        onFocusChanged = { isNameFocused = it },
                                        validationError = validationError,
                                    )
                                    Spacer(modifier = Modifier.height(20.dp))
                                    ProfileStudioRoleSelectorSection(
                                        selectedRole = selectedRole,
                                        roleDropdownExpanded = roleDropdownExpanded,
                                        onToggleDropdown = { roleDropdownExpanded = !roleDropdownExpanded },
                                        onDismissDropdown = { roleDropdownExpanded = false },
                                        onSelectRole = { roleOption ->
                                            selectedRole = roleOption
                                            isKids = (roleOption == ProfileType.KIDS)
                                            roleDropdownExpanded = false
                                        },
                                        reduceMotion = reduceMotion,
                                    )
                                    Spacer(modifier = Modifier.height(20.dp))
                                    ProfileStudioTogglesSection(
                                        isKids = isKids,
                                        onKidsChange = { checked ->
                                            isKids = checked
                                            selectedRole = if (checked) ProfileType.KIDS else ProfileType.STANDARD
                                        },
                                        isPinSet = isPinSet,
                                        onPinToggle = { checked ->
                                            if (checked) showPinCreator = true
                                            else {
                                                pinHash = null
                                                plainPin = null
                                            }
                                        },
                                        onChangePin = { showPinCreator = true },
                                        onRemovePin = {
                                            pinHash = null
                                            plainPin = null
                                        },
                                        reduceMotion = reduceMotion,
                                    )
                                    if (canDelete) {
                                        Spacer(modifier = Modifier.height(12.dp))
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .defaultMinSize(minHeight = 48.dp)
                                                .clip(CircleShape)
                                                .background(NetvioColors.DestructiveText.copy(alpha = 0.12f))
                                                .border(0.75.dp, NetvioColors.DestructiveText.copy(alpha = 0.34f), CircleShape)
                                                .pressable(scaleDown = 0.97f, role = Role.Button) { showDeleteConfirm = true },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = "Delete profile",
                                                style = TextStyle(fontFamily = AppFontFamily, fontWeight = FontWeight.Medium, fontSize = 13.5.sp, color = NetvioColors.DestructiveText)
                                            )
                                        }
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(112.dp))
                        }
                    }
                }

                // 4 · Floating Bottom Action Bar
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color.Transparent,
                                0.38f to canvasBg.copy(alpha = 0.90f),
                                1.0f to canvasBg
                            )
                        )
                        .navigationBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 14.dp)
                ) {
                    ProfileWhitePillButton(
                        text = if (existingProfile != null) "Save changes" else "Create profile",
                        onClick = ::handleSave,
                        isLoading = isSaving,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }

    if (showPinCreator) {
        PinCreatorDialog(
            onDismissRequest = { showPinCreator = false },
            onPinConfirmed = { confirmedPin ->
                plainPin = null
                pinHash = hashPin(confirmedPin)
                showPinCreator = false
            }
        )
    }

    pendingCropBitmap?.let { bitmap ->
        DetroitCircleCropDialog(
            sourceBitmap = bitmap,
            onDismissRequest = { pendingCropBitmap = null },
            onCropConfirmed = { cropped ->
                val savedId = CustomAvatarRepository.saveCroppedAvatar(context, cropped)
                selectedAvatarId = savedId
                pendingCropBitmap = null
                triggerAvatarPop()
            }
        )
    }

    pendingTransferPrompt?.let { (slot, cosmeticKey, promptMsg) ->
        GlassConfirmDialog(
            title = "Move look?",
            message = promptMsg,
            confirmText = "Move here",
            cancelText = "Cancel",
            isDestructive = false,
            onConfirm = {
                if (slot == "avatar_preset") {
                    selectedAvatarId = cosmeticKey
                    validationError = null
                    avatarError = null
                    triggerAvatarPop()
                } else {
                    selectedBannerKey = cosmeticKey
                }
                pendingTransferPrompt = null
            },
            onDismiss = { pendingTransferPrompt = null }
        )
    }

    if (showDeleteConfirm) {
        GlassConfirmDialog(
            title = "Delete this profile?",
            message = "Watch history and personal settings will be permanently removed. This cannot be undone.",
            confirmText = "Delete",
            cancelText = "Cancel",
            isDestructive = true,
            onConfirm = {
                showDeleteConfirm = false
                bypassUnsavedGuard = true
                dismissWithMotion(onDelete)
            },
            onDismiss = { showDeleteConfirm = false }
        )
    }

    if (showDiscardConfirm) {
        GlassConfirmDialog(
            title = "Discard changes?",
            message = "You have unsaved changes that will be lost.",
            confirmText = "Keep editing",
            cancelText = "Discard",
            onConfirm = { showDiscardConfirm = false },
            onDismiss = { showDiscardConfirm = false },
            onCancelAction = {
                showDiscardConfirm = false
                bypassUnsavedGuard = true
                dismissWithMotion(onDismiss)
            }
        )
    }
}

@Composable
private fun ProfileStudioLivePreviewCard(
    name: String,
    selectedAvatarId: String,
    isKids: Boolean,
    selectedRole: ProfileType,
    isPinSet: Boolean,
    reduceMotion: Boolean,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 104.dp)
            .clip(ShapeCard)
            .background(NetvioColors.SurfaceLow)
            .border(
                width = NetvioGlassTokens.HairlineWidth,
                color = NetvioGlassTokens.HairlineBorder,
                shape = ShapeCard
            ),
        contentAlignment = Alignment.CenterStart
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AvatarWithThinRing(
                avatarId = selectedAvatarId,
                avatarSize = 58.dp,
                ringGap = 3.dp,
                ringBorderWidth = NetvioGlassTokens.HairlineWidth,
                ringColor = Color.White.copy(alpha = 0.45f)
            )

            Spacer(modifier = Modifier.width(14.dp))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = if (name.isBlank()) "Profile name" else name.trim(),
                    style = TextStyle(
                        fontFamily = AppFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 19.sp,
                        color = if (name.isBlank()) NetvioColors.TextWhite42 else Color.White
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(modifier = Modifier.height(6.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ProfileGlassChip(
                        text = if (isKids) "Kids" else selectedRole.displayName,
                        showLockIcon = isPinSet
                    )
                }
            }
        }
    }
}

@Composable
private fun ProfileStudioAvatarRails(
    defaultAvatarPresets: List<com.netvio.data.profile.ProfileAvatarPreset>,
    hiddenDefaultAvatars: Set<String>,
    selectedAvatarId: String,
    customizeAvatarRow: Boolean,
    onToggleCustomizeAvatarRow: () -> Unit,
    onRestoreDefaultAvatars: () -> Unit,
    onLaunchGallery: () -> Unit,
    onHideDefaultAvatar: (String) -> Unit,
    onSelectAvatar: (String) -> Unit,
    avatarError: String?,
) {
    val visibleDefaults = remember(defaultAvatarPresets, hiddenDefaultAvatars, selectedAvatarId) {
        defaultAvatarPresets.filter { it.id !in hiddenDefaultAvatars || it.id == selectedAvatarId }
    }
    val isCustomAvatarSelected = selectedAvatarId.startsWith("custom:")
    val totalAvatarSlots = visibleDefaults.size

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "Avatars",
                style = AppGlassTypography.sectionLabel
            )
            Text(
                text = "${visibleDefaults.size}",
                style = AppGlassTypography.caption.tabularNumbers().copy(
                    fontSize = 11.sp,
                    color = NetvioColors.TextWhite45
                )
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (hiddenDefaultAvatars.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .defaultMinSize(minHeight = 36.dp)
                        .pressable(
                            scaleDown = NetvioMotionTokens.PressScaleCompact,
                            role = Role.Button,
                            onClick = onRestoreDefaultAvatars
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Restore",
                        style = AppGlassTypography.caption.copy(
                            fontSize = 12.sp,
                            color = NetvioColors.TextWhite72
                        )
                    )
                }
            }
            Box(
                modifier = Modifier
                    .defaultMinSize(minHeight = 36.dp)
                    .pressable(
                        scaleDown = NetvioMotionTokens.PressScaleCompact,
                        role = Role.Button,
                        onClick = onToggleCustomizeAvatarRow
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (customizeAvatarRow) "Done" else "Manage",
                    style = AppGlassTypography.caption.copy(
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (customizeAvatarRow) Color.White else NetvioColors.TextWhite54
                    )
                )
            }
        }
    }

    Spacer(modifier = Modifier.height(Dimens.spacing8))
    HairlineDivider()
    Spacer(modifier = Modifier.height(14.dp))

    LazyRow(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        item(key = "custom_photo_slot") {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.width(62.dp)
            ) {
                Box(
                    modifier = Modifier.size(58.dp),
                    contentAlignment = Alignment.Center
                ) {
                    if (isCustomAvatarSelected) {
                        AvatarWithThinRing(
                            avatarId = selectedAvatarId,
                            avatarSize = 50.dp,
                            ringGap = 3.dp,
                            isSelected = true,
                            showSelectedCheck = true,
                            isAvatarOption = true,
                            onClick = onLaunchGallery
                        )
                    } else {
                        DashedCircleButton(
                            size = 52.dp,
                            iconSize = Dimens.iconM,
                            contentDescription = "Upload custom photo",
                            onClick = onLaunchGallery
                        )
                    }
                }
                Spacer(modifier = Modifier.height(5.dp))
                Text(
                    text = if (isCustomAvatarSelected) "Change" else "Photo",
                    style = AppGlassTypography.caption.copy(
                        fontSize = 10.sp,
                        color = if (isCustomAvatarSelected) Color.White else NetvioColors.TextWhite54
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        items(visibleDefaults, key = { it.id }) { preset ->
            val isSelected = selectedAvatarId == preset.id
            val canHideThis = customizeAvatarRow && totalAvatarSlots > 1 && !isSelected
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.width(62.dp)
            ) {
                Box(
                    modifier = Modifier.size(58.dp),
                    contentAlignment = Alignment.Center
                ) {
                    AvatarWithThinRing(
                        avatarId = preset.id,
                        avatarSize = 50.dp,
                        ringGap = 3.dp,
                        isSelected = isSelected && !customizeAvatarRow,
                        showSelectedCheck = true,
                        isAvatarOption = true,
                        modifier = Modifier.graphicsLayer {
                            alpha = if (canHideThis) 0.78f else 1f
                        },
                        onClick = {
                            if (canHideThis) {
                                onHideDefaultAvatar(preset.id)
                            } else {
                                onSelectAvatar(preset.id)
                            }
                        }
                    )
                    if (canHideThis) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .size(18.dp)
                                .clip(CircleShape)
                                .background(NetvioColors.SurfaceHigh)
                                .border(0.75.dp, Color.White.copy(alpha = 0.28f), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Remove,
                                contentDescription = "Hide avatar",
                                tint = NetvioColors.DestructiveText,
                                modifier = Modifier.size(11.dp)
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(5.dp))
                Text(
                    text = if (canHideThis) "Hide" else if (isSelected) "Active" else "",
                    style = AppGlassTypography.caption.copy(
                        fontSize = 10.sp,
                        color = if (canHideThis) NetvioColors.DestructiveText else Color.White
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }

    if (avatarError != null) {
        Spacer(modifier = Modifier.height(Dimens.spacing8))
        Text(
            text = avatarError,
            style = AppGlassTypography.caption.copy(color = NetvioColors.DestructiveText)
        )
    }
}

@Composable
private fun ProfileStudioNameFieldSection(
    name: String,
    onNameChange: (String) -> Unit,
    onClearName: () -> Unit,
    isNameFocused: Boolean,
    onFocusChanged: (Boolean) -> Unit,
    validationError: String?,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "Profile name",
            style = AppGlassTypography.sectionLabel
        )

        Text(
            text = "${name.length}/20",
            style = AppGlassTypography.caption.copy(
                fontSize = 11.sp,
                color = NetvioColors.TextWhite45
            ).tabularNumbers(),
            modifier = Modifier.semantics {
                this.contentDescription = if (name.length >= 18) {
                    "${name.length} of 20 characters, approaching limit"
                } else {
                    "${name.length} of 20 characters"
                }
            }
        )
    }

    Spacer(modifier = Modifier.height(Dimens.spacing8))

    val fieldBorderColor = when {
        validationError != null -> NetvioColors.DestructiveText
        isNameFocused -> NetvioColors.HairlineBorderActive
        else -> NetvioGlassTokens.HairlineBorder
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(Dimens.buttonHeight)
            .clip(ShapeM)
            .background(NetvioColors.SurfaceSubtle)
            .border(NetvioGlassTokens.HairlineWidth, fieldBorderColor, ShapeM)
            .padding(start = Dimens.spacing16, end = Dimens.spacing4),
        contentAlignment = Alignment.CenterStart
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart
            ) {
                if (name.isEmpty()) {
                    Text(
                        text = "Living Room",
                        style = TextStyle(
                            fontFamily = AppFontFamily,
                            fontWeight = FontWeight.Normal,
                            fontSize = 15.sp,
                            color = NetvioColors.TextWhite42
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                BasicTextField(
                    value = name,
                    onValueChange = onNameChange,
                    singleLine = true,
                    cursorBrush = SolidColor(Color.White),
                    textStyle = TextStyle(
                        fontFamily = AppFontFamily,
                        fontWeight = FontWeight.Normal,
                        fontSize = 15.sp,
                        color = Color.White
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { onFocusChanged(it.isFocused) }
                )
            }

            if (name.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(Dimens.minTouchTarget)
                        .pressable(
                            scaleDown = NetvioMotionTokens.PressScaleCompact,
                            role = Role.Button,
                            onClickLabel = "Clear text",
                            onClick = onClearName
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Clear",
                        tint = NetvioColors.TextWhite54,
                        modifier = Modifier.size(Dimens.iconM)
                    )
                }
            }
        }
    }

    if (validationError != null) {
        Spacer(modifier = Modifier.height(Dimens.spacing4))
        Text(
            text = validationError,
            style = AppGlassTypography.caption.copy(color = NetvioColors.DestructiveText),
            modifier = Modifier.padding(start = Dimens.spacing4)
        )
    }
}

@Composable
private fun ProfileStudioRoleSelectorSection(
    selectedRole: ProfileType,
    roleDropdownExpanded: Boolean,
    onToggleDropdown: () -> Unit,
    onDismissDropdown: () -> Unit,
    onSelectRole: (ProfileType) -> Unit,
    reduceMotion: Boolean,
) {
    val density = LocalDensity.current
    Text(
        text = "Profile role",
        style = AppGlassTypography.sectionLabel
    )

    Spacer(modifier = Modifier.height(Dimens.spacing8))

    var fieldWidthPx by remember { mutableStateOf(0) }
    var isRolePopupRendered by remember { mutableStateOf(false) }
    val rolePopupProgress = remember { Animatable(0f) }

    val chevronRotation by animateFloatAsState(
        targetValue = if (roleDropdownExpanded) 180f else 0f,
        animationSpec = if (reduceMotion) snap() else tween(Motion.DurationPopoverEnter, easing = Motion.EaseOutQuint),
        label = "chevronRotation"
    )

    LaunchedEffect(roleDropdownExpanded, reduceMotion) {
        if (roleDropdownExpanded) {
            isRolePopupRendered = true
            if (reduceMotion) {
                rolePopupProgress.snapTo(1f)
            } else {
                rolePopupProgress.animateTo(1f, NetvioMotionTokens.SpringDialogScale)
            }
        } else if (isRolePopupRendered) {
            if (reduceMotion) {
                rolePopupProgress.snapTo(0f)
                isRolePopupRendered = false
            } else {
                rolePopupProgress.animateTo(0f, tween(Motion.DurationPopoverExit, easing = Motion.EaseOutQuint))
                isRolePopupRendered = false
            }
        }
    }

    val roles = ProfileType.entries
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Dimens.spacing8)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(CircleShape)
                .background(NetvioColors.SurfaceSubtle)
                .border(NetvioGlassTokens.HairlineWidth, NetvioGlassTokens.HairlineBorder, CircleShape)
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            roles.forEach { roleOption ->
                val isSelected = selectedRole == roleOption
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .clip(CircleShape)
                        .background(if (isSelected) Color.White else Color.Transparent)
                        .pressable(
                            scaleDown = NetvioMotionTokens.PressScaleLarge,
                            role = Role.Tab,
                            onClick = { onSelectRole(roleOption) }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = roleOption.displayName,
                        style = TextStyle(
                            fontFamily = AppFontFamily,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            fontSize = 12.5.sp,
                            color = if (isSelected) NetvioColors.TextDark else NetvioColors.TextWhite72
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        Text(
            text = selectedRole.description,
            style = AppGlassTypography.caption.copy(color = NetvioColors.TextWhite54),
            modifier = Modifier.padding(horizontal = Dimens.spacing4),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ProfileStudioTogglesSection(
    isKids: Boolean,
    onKidsChange: (Boolean) -> Unit,
    isPinSet: Boolean,
    onPinToggle: (Boolean) -> Unit,
    onChangePin: () -> Unit,
    onRemovePin: () -> Unit,
    reduceMotion: Boolean,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Dimens.spacing12),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = Dimens.spacing12)
        ) {
            Text(
                text = "PIN lock",
                style = TextStyle(
                    fontFamily = AppFontFamily,
                    fontWeight = FontWeight.Medium,
                    fontSize = 15.sp,
                    lineHeight = 18.sp,
                    color = Color.White
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(Dimens.spacing2))
            Text(
                text = "Require a 4-digit PIN to switch in",
                style = AppGlassTypography.caption,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }

        ProfileGlassToggle(
            checked = isPinSet,
            onCheckedChange = onPinToggle
        )
    }

    AnimatedVisibility(
        visible = isPinSet,
        enter = if (reduceMotion) fadeIn(snap()) else fadeIn(tween(Motion.DurationEnter, easing = Motion.EaseOutQuint)),
        exit = if (reduceMotion) fadeOut(snap()) else fadeOut(tween(Motion.DurationExit, easing = Motion.EaseOutQuint))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = Dimens.spacing12),
            horizontalArrangement = Arrangement.spacedBy(Dimens.spacing8)
        ) {
            ProfileGlassPill(
                text = "Change PIN",
                onClick = onChangePin,
                visualHeight = Dimens.spacing32,
                fontSize = 12
            )

            ProfileGlassPill(
                text = "Remove PIN",
                onClick = onRemovePin,
                visualHeight = Dimens.spacing32,
                fontSize = 12
            )
        }
    }

}

@Composable
private fun ProfileStudioPinnedFooter(
    isEditing: Boolean,
    isSaving: Boolean,
    canDelete: Boolean,
    onSave: () -> Unit,
    onDeleteClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimens.spacing24)
    ) {
        HairlineDivider()

        Spacer(modifier = Modifier.height(Dimens.spacing12))

        ProfileWhitePillButton(
            text = if (isEditing) "Save changes" else "Create profile",
            onClick = onSave,
            isLoading = isSaving
        )

        if (canDelete) {
            Spacer(modifier = Modifier.height(Dimens.spacing8))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = Dimens.minTouchTarget)
                    .pressable(
                        scaleDown = NetvioMotionTokens.PressScaleLarge,
                        role = Role.Button,
                        onClickLabel = "Delete profile",
                        onClick = onDeleteClick
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Delete profile",
                    style = TextStyle(
                        fontFamily = AppFontFamily,
                        fontWeight = FontWeight.Normal,
                        fontSize = 13.sp,
                        color = NetvioColors.DestructiveText
                    )
                )
            }
        }

        Spacer(modifier = Modifier.height(Dimens.spacing20))
    }
}
