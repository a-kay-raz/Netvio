package com.netvio.ui.player

import android.content.pm.ActivityInfo
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.KeyEvent as AndroidKeyEvent
import android.view.SurfaceView
import android.view.WindowManager
import com.netvio.MainActivity
import com.netvio.data.preferences.PreferencesRepository
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.outlined.WifiOff
import com.netvio.ui.icons.LucideIcons
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.zIndex
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.request.transformations
import com.netvio.ui.components.AppAsyncImage
import com.netvio.ui.util.PosterBlurTransformation
import com.netvio.core.model.EpisodeItem
import com.netvio.ui.components.VelvetAlertDialog
import com.netvio.ui.util.UserError
import com.netvio.ui.player.subtitles.AnimatedCaptionCue
import com.netvio.ui.player.subtitles.CaptionStyleConfig
import com.netvio.ui.player.subtitles.CaptionVerticalPosition
import com.netvio.ui.player.subtitles.SubtitleCue
import com.netvio.ui.player.subtitles.resolveEffectiveCaptionAlignment
import com.netvio.ui.util.findActivity
import androidx.compose.ui.res.stringResource
import com.netvio.R
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import com.netvio.core.model.MediaType
import com.netvio.ui.theme.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun PlayerScreen(
    mediaId: String,
    provider: String? = null,
    type: String? = null,
    episodeData: String? = null,
    mediaTitle: String? = null,
    episodeTitle: String? = null,
    initialSeason: Int? = null,
    initialEpisode: Int? = null,
    preselectedStreamKey: String? = null,
    onBack: () -> Unit,
    onNavigateToPluginManager: (() -> Unit)? = null,
    viewModel: PlayerViewModel = viewModel()
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val preferencesRepository = remember(context) { PreferencesRepository.getInstance(context.applicationContext) }
    val activeBrightnessOverrideRef = remember { AtomicReference<Float?>(null) }
    val uiState by viewModel.uiState.collectAsState()
    val isInPip by PipController.isInPipMode.collectAsState()
    val isPipSupported by PipController.isPipSupported.collectAsState()
    val coroutineScope = rememberCoroutineScope()

    var showUnlockButton by remember { mutableStateOf(false) }
    var unlockDismissJob by remember { mutableStateOf<Job?>(null) }
    var showCastPickerSheet by remember { mutableStateOf(false) }
    var showTvCompanionSheet by remember { mutableStateOf(false) }
    var preselectedTvForSheet by remember { mutableStateOf<com.netvio.data.tv.TvDevice?>(null) }
    var showRemainingTime by remember { mutableStateOf(true) }
    var hudInteractionTick by remember { mutableIntStateOf(0) }
    val playerHaptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val playerFocusRequester = remember { FocusRequester() }

    // Decoded video size from the live engine.
    val engineVideoSize by viewModel.videoSize.collectAsState()
    val videoWidth = engineVideoSize?.width ?: 0
    val videoHeight = engineVideoSize?.height ?: 0

    // Startup backdrop latch: until the first frame is on screen the
    // SurfaceView is an opaque black rectangle, so the blurred-poster
    // backdrop (Layer 1.5, above the surface) covers it. Latches on
    // playing + decoded video size; a stream that never reports a size
    // (audio-only) still releases it after a short playing grace.
    // A fresh load (startup, source switch, next episode) re-arms it;
    // mid-playback buffering/seek never does, so the paused frame and
    // the breathing logo stay as they were there.
    var hasFirstFrame by remember { mutableStateOf(false) }
    var lastBackdropPosMs by remember { mutableLongStateOf(-1L) }
    LaunchedEffect(
        uiState.isPlaying,
        engineVideoSize,
        uiState.currentPositionMs,
        uiState.isLoading
    ) {
        val posMs = uiState.currentPositionMs
        val advancing = lastBackdropPosMs >= 0L && posMs > lastBackdropPosMs
        lastBackdropPosMs = posMs
        when {
            // Playing, or position advancing with a decoded
            // video size: a frame is definitely on screen.
            uiState.isPlaying && engineVideoSize != null ->
                hasFirstFrame = true
            advancing && engineVideoSize != null ->
                hasFirstFrame = true
            // Loaded (not loading) with a video size: paused
            // first frame is rendered too.
            !uiState.isLoading && engineVideoSize != null -> {
                delay(600L)
                hasFirstFrame = true
            }
            // Audio-only / no size ever reported: short
            // playing grace, as before.
            uiState.isPlaying -> {
                delay(1200L)
                hasFirstFrame = true
            }
        }
    }
    // Re-arm only on a fresh load: video size resets to null
    // per load, while mid-playback buffering/seek keeps it,
    // so the backdrop never re-shows over playing video.
    LaunchedEffect(uiState.isLoading, engineVideoSize) {
        if (uiState.isLoading && engineVideoSize == null) {
            hasFirstFrame = false
            lastBackdropPosMs = -1L
        }
    }

    val playerViewportConfig = androidx.compose.ui.platform.LocalConfiguration.current
    val isPortraitViewport = playerViewportConfig.screenHeightDp > playerViewportConfig.screenWidthDp
    // Fill scale must match the actual player box, not the
    // raw display: cutout/inset/pip-sized windows differ
    // from displayMetrics, and using the display aspect
    // left black bars (or over-cropped) in Fill mode.
    var playerBoxSize by remember { mutableStateOf(IntSize.Zero) }
    val displayMetrics = androidx.compose.ui.platform.LocalContext.current.resources.displayMetrics
    val boxW = if (playerBoxSize.width > 0) playerBoxSize.width.toFloat() else displayMetrics.widthPixels.toFloat()
    val boxH = if (playerBoxSize.height > 0) playerBoxSize.height.toFloat() else displayMetrics.heightPixels.toFloat()
    val boxAspectForFill = if (boxH > 0f) boxW / boxH else (16f / 9f)
    val videoAspect = engineVideoSize?.aspectRatio?.takeIf { it > 0f } ?: (16f / 9f)
    // Exact cover scale: an exact-aspect video fills at 1.0 with no crop.
    val fillScale = if (videoAspect > 0f && boxAspectForFill > 0f) {
        maxOf(boxAspectForFill / videoAspect, videoAspect / boxAspectForFill).coerceIn(1.0f, 3.0f)
    } else {
        1.0f
    }

    var isPinchGestureInProgress by remember { mutableStateOf(false) }
    var videoSurfaceScale by remember {
        mutableFloatStateOf(if (uiState.aspectRatioMode == AspectRatioMode.ZOOM) fillScale else 1.0f)
    }

    // Snap, never spring-animate the surface size: every
    // animated frame resized the SurfaceView, which fired
    // surfaceChanged + engine reconfig per frame (flicker)
    // and bounced past Fill (overshoot crop). Mode changes,
    // video-size arrival and pinch release all land in one
    // resize. Pinch itself still follows the fingers live.
    LaunchedEffect(uiState.aspectRatioMode, fillScale, isPinchGestureInProgress) {
        if (!isPinchGestureInProgress) {
            videoSurfaceScale = when (uiState.aspectRatioMode) {
                AspectRatioMode.ZOOM -> fillScale
                else -> 1.0f
            }
        }
    }
    val playPauseFocusRequester = remember { FocusRequester() }
    val windowDimensions = com.netvio.ui.theme.rememberWindowDimensions()

    fun triggerShowUnlockButton() {
        showUnlockButton = true
        unlockDismissJob?.cancel()
        unlockDismissJob = coroutineScope.launch {
            delay(3500L)
            showUnlockButton = false
        }
    }

    val handleBackNavigation: () -> Unit = {
        when {
            showTvCompanionSheet -> showTvCompanionSheet = false
            showCastPickerSheet -> showCastPickerSheet = false
            uiState.isEpisodeSelectorOpen -> viewModel.setEpisodeSelectorOpen(false)
            uiState.activeSidePanel != PlayerSidePanelType.NONE -> viewModel.closeSidePanel()
            uiState.isScreenLocked -> triggerShowUnlockButton()
            else -> {
                com.netvio.core.logs.NetvioLog.playerEvent(
                    "Player back pressed: exiting"
                )
                onBack()
            }
        }
    }

    LaunchedEffect(Unit) {
        playerFocusRequester.requestFocus()
    }

    LaunchedEffect(windowDimensions.isTV, uiState.controlsVisible) {
        if (windowDimensions.isTV && uiState.controlsVisible) {
            delay(100L)
            try {
                playPauseFocusRequester.requestFocus()
            } catch (_: Exception) {}
        }
    }

    LaunchedEffect(showCastPickerSheet, showTvCompanionSheet, uiState.activeSidePanel, uiState.isEpisodeSelectorOpen) {
        if (!showCastPickerSheet && !showTvCompanionSheet && uiState.activeSidePanel == PlayerSidePanelType.NONE && !uiState.isEpisodeSelectorOpen) {
            playerFocusRequester.requestFocus()
        }
    }

    LaunchedEffect(isInPip) {
        if (isInPip) {
            viewModel.closeSidePanel()
            viewModel.setEpisodeSelectorOpen(false)
        }
    }

    // PiP params follow the real video aspect; auto-enter is armed only
    // while playing (paused must not auto-enter PiP).
    LaunchedEffect(videoWidth, videoHeight, uiState.isPlaying) {
        (activity as? MainActivity)?.updatePipVideoSize(
            videoWidth = videoWidth,
            videoHeight = videoHeight,
            isPlaying = uiState.isPlaying
        )
    }

    // HUD auto-hide while paused (the ViewModel timer only runs while
    // playing). Any open sheet/panel keeps the HUD up and restarts the
    // countdown when it closes; interactions restart it too.
    val anyPlayerSheetOpen = showCastPickerSheet || showTvCompanionSheet ||
        uiState.activeSidePanel != PlayerSidePanelType.NONE ||
        uiState.isEpisodeSelectorOpen
    LaunchedEffect(anyPlayerSheetOpen) {
        if (anyPlayerSheetOpen) viewModel.resetAutoHideTimer()
    }
    LaunchedEffect(
        uiState.controlsVisible,
        uiState.isPlaying,
        uiState.isBuffering,
        uiState.isLoading,
        uiState.isScrubbing,
        uiState.isScreenLocked,
        anyPlayerSheetOpen,
        hudInteractionTick
    ) {
        if (uiState.controlsVisible && !uiState.isPlaying &&
            !uiState.isBuffering && !uiState.isLoading && !uiState.isScrubbing &&
            !uiState.isScreenLocked && !anyPlayerSheetOpen
        ) {
            delay(PlayerTokens.ControlsAutoHideMs)
            viewModel.hideControls()
        }
    }

    // Intercept hardware / gesture back button:
    // First Back hides open sheets, panels or controls; second exits.
    BackHandler {
        handleBackNavigation()
    }

    // Register PiP callbacks with PipController
    DisposableEffect(viewModel, uiState.isPlaying, uiState.seekIntervalSeconds) {
        PipController.onTogglePlayPause = { viewModel.togglePlayPause() }
        PipController.onSeekRelative = { deltaMs -> viewModel.seekRelative(deltaMs) }
        PipController.onPipDismissed = { viewModel.onPipDismissed() }
        PipController.seekIntervalMs = uiState.seekIntervalSeconds * 1000L
        PipController.isPlaying = { uiState.isPlaying }
        (activity as? MainActivity)?.updatePipActions(uiState.isPlaying)
        onDispose {
            PipController.clearCallbacks()
        }
    }

    // Memory pressure: let the engine shed cache ceilings.
    DisposableEffect(context, viewModel) {
        val callbacks = object : android.content.ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                viewModel.onTrimMemory(level)
            }

            override fun onConfigurationChanged(
                newConfig: android.content.res.Configuration
            ) {
            }

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() {
            }
        }
        context.registerComponentCallbacks(callbacks)
        onDispose { context.unregisterComponentCallbacks(callbacks) }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                if (!PipController.isInPipMode()) {
                    viewModel.onAppStoppedWhileVisible()
                }
            } else if (event == Lifecycle.Event.ON_START) {
                viewModel.onAppStartedWhileVisible()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Restore recent (<= 2h) manual player brightness override if present; otherwise stay on System Brightness
    LaunchedEffect(activity) {
        val window = activity?.window ?: return@LaunchedEffect
        val (savedBrightness, savedUpdatedAtMs) = preferencesRepository.getSavedPlayerBrightness()
        val restored = PlayerBrightnessHelper.resolveInitialPlayerBrightness(
            savedBrightness = savedBrightness,
            savedUpdatedAtMs = savedUpdatedAtMs,
            nowMs = System.currentTimeMillis(),
        )
        if (restored != null) {
            activeBrightnessOverrideRef.set(restored)
            val lp = window.attributes
            lp.screenBrightness = restored
            window.attributes = lp
        } else {
            activeBrightnessOverrideRef.set(null)
            if (savedBrightness >= 0f || savedUpdatedAtMs > 0L) {
                preferencesRepository.clearSavedPlayerBrightness()
            }
        }
    }

    // Forced Immersive Landscape Setup & Teardown (AMOLED canvas incl. cutout band)
    DisposableEffect(activity) {
        val window = activity?.window
        val originalOrientation = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val originalWindowBg = window?.decorView?.background
        val originalCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && window != null) {
            window.attributes.layoutInDisplayCutoutMode
        } else {
            0
        }

        // Lock landscape & Keep screen on
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Hide status & navigation bars (immersive sticky) + extend into
        // display cutout. Window bg is a near-black tint, not pure black:
        // it is what shows before the first Compose frame (nav fade,
        // rotation), and pure black there read as a black box flash.
        // The root Box still paints the playback letterbox pure black.
        if (window != null) {
            window.setBackgroundDrawable(ColorDrawable(0xFF0B0D12.toInt()))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val lp = window.attributes
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                window.attributes = lp
            }
            WindowCompat.setDecorFitsSystemWindows(window, false)
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        onDispose {
            // Sliding 2-hour TTL: refresh timestamp on exit if an explicit override was used during playback
            val lastUsedOverride = activeBrightnessOverrideRef.get()
            if (lastUsedOverride != null) {
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    runCatching {
                        preferencesRepository.setSavedPlayerBrightness(
                            brightness = lastUsedOverride,
                            updatedAtMs = System.currentTimeMillis(),
                        )
                    }
                }
            }
            // Restore original orientation and System Brightness for the rest of the app
            activity?.requestedOrientation = originalOrientation
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (window != null) {
                val lp = window.attributes
                lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    lp.layoutInDisplayCutoutMode = originalCutoutMode
                }
                window.attributes = lp
                if (originalWindowBg != null) {
                    window.setBackgroundDrawable(originalWindowBg)
                }
                // Keep edge-to-edge ON (same as enableEdgeToEdge() in
                // MainActivity): setting this to true insets the whole
                // app below the status bar and leaves a black band on
                // top of Home after every player visit.
                WindowCompat.setDecorFitsSystemWindows(window, false)
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    // Load stream on initial launch or key parameter changes
    LaunchedEffect(mediaId, episodeData, preselectedStreamKey) {
        val mediaType = try {
            if (type != null) MediaType.valueOf(type) else MediaType.MOVIE
        } catch (e: Exception) {
            MediaType.MOVIE
        }
        viewModel.loadStream(
            mediaId = mediaId,
            episodeData = episodeData,
            provider = provider,
            type = mediaType,
            title = mediaTitle,
            epTitle = episodeTitle,
            season = initialSeason,
            episode = initialEpisode,
            preselectedStreamKey = preselectedStreamKey
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            viewModel.onExitPlayer("screen-disposed")
            (activity as? MainActivity)?.disableAutoPip()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(playerFocusRequester)
            .focusable()
            .onKeyEvent { event ->
                val keyCode = event.nativeKeyEvent.keyCode
                val isDown = event.type == KeyEventType.KeyDown
                val isUp = event.type == KeyEventType.KeyUp

                val isSeekLeft = event.key == Key.DirectionLeft || keyCode == AndroidKeyEvent.KEYCODE_DPAD_LEFT
                val isSeekRight = event.key == Key.DirectionRight || keyCode == AndroidKeyEvent.KEYCODE_DPAD_RIGHT
                val isUpKey = event.key == Key.DirectionUp || keyCode == AndroidKeyEvent.KEYCODE_DPAD_UP
                val isDownKey = event.key == Key.DirectionDown || keyCode == AndroidKeyEvent.KEYCODE_DPAD_DOWN
                val isPlayPauseKey = event.key == Key.DirectionCenter ||
                        keyCode == AndroidKeyEvent.KEYCODE_DPAD_CENTER ||
                        event.key == Key.Enter || keyCode == AndroidKeyEvent.KEYCODE_ENTER ||
                        event.key == Key.NumPadEnter || keyCode == AndroidKeyEvent.KEYCODE_NUMPAD_ENTER ||
                        event.key == Key.Spacebar || keyCode == AndroidKeyEvent.KEYCODE_SPACE ||
                        event.key == Key.MediaPlayPause || keyCode == AndroidKeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                        keyCode == AndroidKeyEvent.KEYCODE_HEADSETHOOK
                val isMediaPlay = event.key == Key.MediaPlay || keyCode == AndroidKeyEvent.KEYCODE_MEDIA_PLAY
                val isMediaPause = event.key == Key.MediaPause || keyCode == AndroidKeyEvent.KEYCODE_MEDIA_PAUSE
                val isMediaStop = event.key == Key.MediaStop || keyCode == AndroidKeyEvent.KEYCODE_MEDIA_STOP
                val isFastForward = event.key == Key.MediaFastForward ||
                        keyCode == AndroidKeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
                        keyCode == AndroidKeyEvent.KEYCODE_MEDIA_STEP_FORWARD
                val isRewind = event.key == Key.MediaRewind ||
                        keyCode == AndroidKeyEvent.KEYCODE_MEDIA_REWIND ||
                        keyCode == AndroidKeyEvent.KEYCODE_MEDIA_STEP_BACKWARD
                val isNextKey = event.key == Key.MediaNext || keyCode == AndroidKeyEvent.KEYCODE_MEDIA_NEXT
                val isPrevKey = event.key == Key.MediaPrevious || keyCode == AndroidKeyEvent.KEYCODE_MEDIA_PREVIOUS
                val isBackOrEscape = event.key == Key.Escape || keyCode == AndroidKeyEvent.KEYCODE_ESCAPE ||
                        event.key == Key.Back || keyCode == AndroidKeyEvent.KEYCODE_BACK

                if (isUp) {
                    return@onKeyEvent isSeekLeft || isSeekRight || isUpKey || isDownKey ||
                            isPlayPauseKey || isMediaPlay || isMediaPause || isMediaStop ||
                            isFastForward || isRewind || isNextKey || isPrevKey || isBackOrEscape
                }

                if (!isDown) return@onKeyEvent false

                if (isBackOrEscape) {
                    handleBackNavigation()
                    return@onKeyEvent true
                }

                if (uiState.isScreenLocked) {
                    if (isSeekLeft || isSeekRight || isUpKey || isDownKey || isPlayPauseKey ||
                        isMediaPlay || isMediaPause || isMediaStop || isFastForward ||
                        isRewind || isNextKey || isPrevKey
                    ) {
                        triggerShowUnlockButton()
                        return@onKeyEvent true
                    }
                    return@onKeyEvent false
                }

                val baseStepMs = (uiState.seekIntervalSeconds * 1000L).coerceAtLeast(5000L)
                val multiplier = when {
                    event.nativeKeyEvent.repeatCount >= 10 -> 4L
                    event.nativeKeyEvent.repeatCount >= 5 -> 2L
                    else -> 1L
                }
                val seekDeltaMs = baseStepMs * multiplier

                when {
                    isSeekLeft -> {
                        viewModel.seekRelative(-seekDeltaMs)
                        viewModel.showControls()
                        true
                    }
                    isSeekRight -> {
                        viewModel.seekRelative(seekDeltaMs)
                        viewModel.showControls()
                        true
                    }
                    isUpKey -> {
                        if (!uiState.controlsVisible) {
                            viewModel.showControls()
                        }
                        true
                    }
                    isDownKey -> {
                        if (uiState.controlsVisible) {
                            viewModel.hideControls()
                            true
                        } else {
                            false
                        }
                    }
                    isPlayPauseKey -> {
                        viewModel.togglePlayPause()
                        true
                    }
                    isMediaPlay -> {
                        viewModel.play()
                        true
                    }
                    isMediaPause -> {
                        viewModel.pause()
                        true
                    }
                    isMediaStop -> {
                        viewModel.pause()
                        true
                    }
                    isFastForward -> {
                        viewModel.seekRelative(baseStepMs)
                        viewModel.showControls()
                        true
                    }
                    isRewind -> {
                        viewModel.seekRelative(-baseStepMs)
                        viewModel.showControls()
                        true
                    }
                    isNextKey -> {
                        if (uiState.hasNextEpisode) {
                            viewModel.playNextEpisode()
                        }
                        true
                    }
                    isPrevKey -> {
                        if (uiState.hasPrevEpisode) {
                            viewModel.playPrevEpisode()
                        }
                        true
                    }
                    else -> false
                }
            }
    ) {
        // Multi-episode check supporting both TV series and episodic anime
        val isMultiEpisode = uiState.mediaType == MediaType.TV_SERIES ||
            (uiState.mediaType == MediaType.ANIME && (uiState.seasonNumber != null || uiState.availableEpisodes.isNotEmpty()))
        val isEpisodeOverlayActive = isMultiEpisode && uiState.isEpisodeSelectorOpen && !uiState.isScreenLocked
        // Player glass is tint-only: no haze/blur pass over the video
        // surface (haze never captures the SurfaceView hole-punch).
        Box(modifier = Modifier.fillMaxSize()) {
        // Layer 1: Engine video surface. The engine renders
        // into a SurfaceView; aspect sizing is done here.
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { if (it != playerBoxSize) playerBoxSize = it },
            contentAlignment = Alignment.Center
        ) {
            val boxAspect = if (maxHeight.value > 0f) {
                maxWidth.value / maxHeight.value
            } else {
                16f / 9f
            }
            val targetAspect = when (uiState.aspectRatioMode) {
                AspectRatioMode.FIXED_16_9 -> 16f / 9f
                AspectRatioMode.STRETCH -> boxAspect
                else -> videoAspect
            }
            val surfaceWidth = if (targetAspect > boxAspect) {
                maxWidth
            } else {
                maxHeight * targetAspect
            }
            val surfaceHeight = if (targetAspect > boxAspect) {
                maxWidth / targetAspect
            } else {
                maxHeight
            }
            // Single crop path for Fill/pinch: the surface
            // keeps the video aspect and is laid out larger than the
            // parent (overflow), centered, so the window clips the excess.
            // A plain width/height modifier is capped by the parent
            // constraints and could never exceed the screen.
            // Never a graphicsLayer/clip on the SurfaceView itself: a
            // RenderNode layer around a raw SurfaceView breaks its
            // hole-punch on some devices (black video, audio playing).
            val surfaceScale = when {
                isInPip -> 1.0f
                uiState.aspectRatioMode == AspectRatioMode.ZOOM ||
                    isPinchGestureInProgress -> videoSurfaceScale
                else -> 1.0f
            }
            val surfaceDensity = LocalDensity.current
            val surfaceWidthPx = with(surfaceDensity) {
                (surfaceWidth * surfaceScale).roundToPx()
            }.coerceAtLeast(1)
            val surfaceHeightPx = with(surfaceDensity) {
                (surfaceHeight * surfaceScale).roundToPx()
            }.coerceAtLeast(1)
            val surfaceView = remember { createNetvioMpvView(context) }
            DisposableEffect(surfaceView) {
                onDispose { viewModel.detachSurface(surfaceView) }
            }
            AndroidView(
                factory = { surfaceView },
                update = { view ->
                    // Re-attach after an engine recreate.
                    viewModel.attachSurface(view)
                },
                modifier = Modifier.layout { measurable, constraints ->
                    val placeable = measurable.measure(
                        Constraints.fixed(surfaceWidthPx, surfaceHeightPx)
                    )
                    layout(constraints.maxWidth, constraints.maxHeight) {
                        placeable.place(
                            x = (constraints.maxWidth - surfaceWidthPx) / 2,
                            y = (constraints.maxHeight - surfaceHeightPx) / 2
                        )
                    }
                }
            )
        }

        // Slight 25% black dim when video is paused
        if (!uiState.isPlaying && !uiState.isLoading && !uiState.isBuffering && !isInPip) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.25f))
            )
        }

        // Layer 1.5: Startup/loading backdrop, ABOVE the surface.
        // Before the first frame the SurfaceView is an opaque black
        // rectangle (default 16:9 box); a backdrop behind it (the old
        // Layer 0) was hidden by that box, so startup showed a black
        // box with the breathing logo on top. This layer covers the
        // surface with the blurred backdrop/poster (backdropUrl
        // already falls back to the poster in the ViewModel), dimmed,
        // and fades out on first frame/playing (hasFirstFrame latch).
        // No haze/graphicsLayer/clip touches the SurfaceView itself;
        // the blur is a load-time Coil transformation on the image.
        // Enter is instant (no fade-in over the black box); the dark
        // gradient base is always painted, so even before the image
        // loads — or with no artwork at all — there is no pure-black
        // rectangle. Gestures/controls/logo all sit above this layer.
        AnimatedVisibility(
            visible = !hasFirstFrame && !isInPip,
            enter = EnterTransition.None,
            exit = fadeOut(animationSpec = tween(500))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color(0xFF232733),
                                Color(0xFF14161D),
                                Color(0xFF0B0D12)
                            )
                        )
                    )
            ) {
                val backdropUrl = uiState.backdropUrl?.takeIf { it.isNotBlank() }
                if (backdropUrl != null) {
                    val backdropRequest = remember(backdropUrl) {
                        ImageRequest.Builder(context)
                            .data(backdropUrl)
                            .crossfade(300)
                            .transformations(
                                PosterBlurTransformation(
                                    targetWidthPx = 96,
                                    radius = 5,
                                    passes = 3
                                )
                            )
                            .build()
                    }
                    AsyncImage(
                        model = backdropRequest,
                        contentDescription = null, // decorative
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            // Slight overscale hides blur edge bleed.
                            .graphicsLayer {
                                scaleX = 1.06f
                                scaleY = 1.06f
                            }
                    )
                }
                // Dim + vignette so the title logo and HUD stay legible.
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color.Black.copy(alpha = 0.55f),
                                    Color.Black.copy(alpha = 0.35f),
                                    Color.Black.copy(alpha = 0.65f)
                                )
                            )
                        )
                )
            }
        }
        }

        if (!isInPip) {
            // Layer 2: Gesture Detection Matrix (Taps, Pinch Zoom, Double-Tap Seek, Brightness & Volume Swipes, Hold to 2X)
            val isGesturesPaused = isEpisodeOverlayActive || uiState.activeSidePanel != PlayerSidePanelType.NONE
            PlayerGestureOverlay(
                controlsVisible = uiState.controlsVisible,
                isHolding2x = uiState.isFastForwarding2x,
                isGesturesPaused = isGesturesPaused,
                isScreenLocked = uiState.isScreenLocked,
                currentAspectRatioMode = uiState.aspectRatioMode,
                fillScale = fillScale,
                onHold2xStart = { viewModel.onHold2xStart() },
                onHold2xEnd = { viewModel.onHold2xEnd() },
                onSingleTap = { viewModel.toggleControls() },
                onDoubleTapSeek = { deltaMs -> viewModel.seekRelative(deltaMs) },
                currentPositionMs = uiState.currentPositionMs,
                durationMs = uiState.durationMs,
                onPinchAspect = { mode, label -> viewModel.triggerPinchAspect(mode, label) },
                onPinchBadgeLabel = { label -> viewModel.showPinchBadge(label) },
                onPinchScaleChanged = { scale -> videoSurfaceScale = scale },
                onPinchGestureActiveChanged = { active -> isPinchGestureInProgress = active },
                onLockedScreenTap = { triggerShowUnlockButton() },
                onBrightnessAdjusted = { newLevel ->
                    activeBrightnessOverrideRef.set(newLevel)
                    coroutineScope.launch(Dispatchers.IO) {
                        runCatching {
                            preferencesRepository.setSavedPlayerBrightness(
                                brightness = newLevel,
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        }
                    }
                },
                seekIntervalSeconds = uiState.seekIntervalSeconds,
                modifier = Modifier.fillMaxSize()
            )

            // Layer 3: Isolated Leaf Subtitle Overlay (collects cues locally so root PlayerScreen never recomposes per cue)
            PlayerSubtitleLayer(
                viewModel = viewModel,
                isEpisodeOverlayActive = isEpisodeOverlayActive,
                controlsVisible = uiState.controlsVisible && !isEpisodeOverlayActive,
                captionStyle = uiState.captionStyle,
                hasResumeNotice = uiState.resumeNotice != null && !isEpisodeOverlayActive,
                modifier = Modifier.fillMaxSize()
            )

            // Layer 4: Playback Error Screen (safe/primary = solid white pill, secondary = glass pill)
            val activeError = uiState.userError ?: uiState.errorMessage?.let { UserError.SourceUnavailable }
            if (activeError != null && !uiState.isLoading && !uiState.isBuffering && !uiState.isPlaying) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.92f))
                        .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                        .padding(Dimens.spacing32),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.widthIn(max = 520.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WifiOff,
                            contentDescription = null,
                            tint = NetvioColors.TextWhite72,
                            modifier = Modifier.size(Dimens.spacing48)
                        )
                        Spacer(modifier = Modifier.height(Dimens.spacing16))
                        Text(
                            text = if (activeError is UserError.NoSources) "No Stream Providers Installed" else stringResource(R.string.error_source_failed_title),
                            style = PlayerTokens.SheetHeadline.copy(fontSize = 20.sp, lineHeight = 24.sp),
                            color = Color.White,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(Dimens.spacing8))
                        Text(
                            text = if (activeError is UserError.NoSources) "Install a provider plugin or Stremio addon in settings to stream content." else stringResource(R.string.error_source_failed_hint),
                            style = PlayerTokens.HeaderSubtitle,
                            color = NetvioColors.TextWhite72,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(Dimens.spacing24))
                        Row(horizontalArrangement = Arrangement.spacedBy(Dimens.spacing12)) {
                            Box(
                                modifier = Modifier
                                    .height(Dimens.buttonHeight)
                                    .playerPressable(
                                        isWhiteElement = true,
                                        role = Role.Button,
                                        onClick = {
                                            if (uiState.isOfflinePlayback && uiState.videoDecoderMode != VideoDecoderMode.SOFTWARE) {
                                                viewModel.setVideoDecoderMode(VideoDecoderMode.SOFTWARE)
                                            } else if (activeError is UserError.NoSources && onNavigateToPluginManager != null) {
                                                onNavigateToPluginManager()
                                            } else if (uiState.availableServers.isNotEmpty() && !uiState.isOfflinePlayback) {
                                                viewModel.openSidePanel(PlayerSidePanelType.SOURCES)
                                            } else {
                                                viewModel.retry()
                                            }
                                        }
                                    )
                                    .clip(PlayerTokens.RadiusPill)
                                    .background(Color.White)
                                    .padding(horizontal = Dimens.spacing20),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = when {
                                        uiState.isOfflinePlayback && uiState.videoDecoderMode != VideoDecoderMode.SOFTWARE -> "Play with SW Decoder"
                                        activeError is UserError.NoSources && onNavigateToPluginManager != null -> "Open Addons / Plugins"
                                        uiState.isOfflinePlayback -> "Retry Playback"
                                        else -> stringResource(R.string.action_try_another_source)
                                    },
                                    style = PlayerTokens.RowTitle.copy(fontSize = 14.sp),
                                    color = PlayerTokens.LabelDark,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (!uiState.isOfflinePlayback && uiState.videoDecoderMode != VideoDecoderMode.SOFTWARE) {
                                val swFallbackPressState = rememberLiquidPressState()
                                val swFallbackPressProgress = animateLiquidPressProgress(swFallbackPressState.isPressed)
                                Box(
                                    modifier = Modifier
                                        .height(Dimens.buttonHeight)
                                        .playerPressable(
                                            pressState = swFallbackPressState,
                                            role = Role.Button,
                                            onClickLabel = "Try Software Decoder",
                                            onClick = { viewModel.setVideoDecoderMode(VideoDecoderMode.SOFTWARE) }
                                        )
                                        .videoOverlayGlass(
                                            shape = PlayerTokens.RadiusPill,
                                            pressState = swFallbackPressState,
                                            pressProgress = swFallbackPressProgress
                                        )
                                        .padding(horizontal = Dimens.spacing16),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "Try SW",
                                        style = PlayerTokens.RowTitle.copy(fontSize = 14.sp),
                                        color = Color.White,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                            val goBackPressState = rememberLiquidPressState()
                            val goBackPressProgress = animateLiquidPressProgress(goBackPressState.isPressed)
                            Box(
                                modifier = Modifier
                                    .height(Dimens.buttonHeight)
                                    .playerPressable(
                                        pressState = goBackPressState,
                                        role = Role.Button,
                                        onClick = onBack
                                    )
                                    .videoOverlayGlass(
                                        shape = PlayerTokens.RadiusPill,
                                        pressState = goBackPressState,
                                        pressProgress = goBackPressProgress
                                    )
                                    .padding(horizontal = Dimens.spacing20),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = stringResource(R.string.action_go_back),
                                    style = PlayerTokens.RowTitle.copy(fontSize = 14.sp),
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // Layer 5: Top & Bottom Soft Gradients (yield cleanly whenever Cinema Episode Carousel is open)
            val showHud = uiState.controlsVisible && !uiState.isScreenLocked && !isEpisodeOverlayActive
            PlayerTopGradient(
                visible = showHud,
                modifier = Modifier.align(Alignment.TopCenter)
            )
            PlayerBottomGradient(
                visible = showHud,
                modifier = Modifier.align(Alignment.BottomCenter)
            )

            // Layer 6: Top Bar
            PlayerTopBar(
                visible = showHud,
                isScrubbing = uiState.isScrubbing,
                title = uiState.mediaTitle,
                subtitle = uiState.episodeTitle,
                isTvSeries = isMultiEpisode,
                isLiveStream = uiState.isLiveStream,
                seasonNumber = uiState.seasonNumber,
                episodeNumber = uiState.episodeNumber,
                isOfflinePlayback = uiState.isOfflinePlayback,
                selectedServer = uiState.selectedServer,
                isScreenLocked = uiState.isScreenLocked,
                onToggleLock = { viewModel.setScreenLocked(!uiState.isScreenLocked) },
                onCastClick = { showCastPickerSheet = true },
                isPipSupported = isPipSupported,
                onEnterPip = {
                    val mainAct = activity as? MainActivity
                    if (mainAct != null) {
                        mainAct.enterPipMode()
                    } else {
                        PipController.requestPip()
                    }
                },
                onBack = {
                    handleBackNavigation()
                },
                modifier = Modifier.align(Alignment.TopCenter)
            )

            // Active HUD Toast: Yield TopCenter to FailoverPill when active; Aspect ratio pinch takes next priority.
            // Quality toast only appears on explicit manual quality change or adaptive step-down.
            val activeHudToast = when {
                isEpisodeOverlayActive -> null
                uiState.isFastForwarding2x -> null
                uiState.failoverNotice != null -> null
                !uiState.pinchAspectToast.isNullOrBlank() -> uiState.pinchAspectToast
                !uiState.qualityIndicatorToast.isNullOrBlank() -> uiState.qualityIndicatorToast
                else -> null
            }

            // Loading/buffering indicator: breathing title logo in the
            // center; center transport buttons hide while it shows.
            // Startup loading shows it at once; mid-playback buffering
            // waits BufferingDelayMs so sub-second stalls don't flash it.
            var showLoadingLogo by remember { mutableStateOf(false) }
            LaunchedEffect(uiState.isLoading, uiState.isBuffering) {
                when {
                    uiState.isLoading -> showLoadingLogo = true
                    uiState.isBuffering -> {
                        delay(PlayerTokens.BufferingDelayMs)
                        showLoadingLogo = true
                    }
                    else -> showLoadingLogo = false
                }
            }

            // Layer 7: Center Cluster (optically centered at ~44% height in landscape)
            val playerConfig = androidx.compose.ui.platform.LocalConfiguration.current
            val isLandscapePlayer = playerConfig.screenWidthDp > playerConfig.screenHeightDp
            val isCompactLandscapeHeight = playerConfig.screenHeightDp < 360
            val density = LocalDensity.current
            val isOutro = uiState.showSkipOutro
            val isIntroOrOutroVisible = (uiState.showSkipIntro || uiState.showSkipOutro) &&
                !uiState.isScreenLocked && !uiState.isLiveStream && !isEpisodeOverlayActive
            val skipDockTopEnd = isCompactLandscapeHeight && showHud
            val skipAlignment = when {
                skipDockTopEnd -> Alignment.TopEnd
                isOutro && uiState.showUpNextCard -> Alignment.BottomStart
                else -> Alignment.BottomEnd
            }
            val rightOverlayActive = (isIntroOrOutroVisible && skipAlignment == Alignment.BottomEnd) ||
                (uiState.showUpNextCard && !uiState.isLiveStream && !uiState.isScreenLocked)

            // Paused while the loading logo shows: center play stays
            // visible and clickable (logo shifts up, below). Playing +
            // buffering keeps the logo-only rule.
            val pausedWithLoadingLogo = showLoadingLogo && !uiState.isPlaying && !uiState.playWhenReady
            PlayerCenterCluster(
                visible = !uiState.isScreenLocked && !isEpisodeOverlayActive &&
                    (pausedWithLoadingLogo || (showHud && !showLoadingLogo)),
                isScrubbing = uiState.isScrubbing,
                isPlaying = uiState.isPlaying,
                isLoading = uiState.isLoading,
                isBuffering = uiState.isBuffering,
                seekIntervalSeconds = uiState.seekIntervalSeconds,
                isLiveStream = uiState.isLiveStream,
                // Center episode nav is series-only: never on movies
                // (incl. anime movies), only with a real season/episode
                // and more than one episode available.
                hasPreviousEpisode = uiState.mediaType != MediaType.MOVIE &&
                    uiState.mediaType != MediaType.LIVE_TV &&
                    uiState.seasonNumber != null && uiState.episodeNumber != null &&
                    uiState.availableEpisodes.size > 1 && uiState.hasPrevEpisode,
                hasNextEpisode = uiState.mediaType != MediaType.MOVIE &&
                    uiState.mediaType != MediaType.LIVE_TV &&
                    uiState.seasonNumber != null && uiState.episodeNumber != null &&
                    uiState.availableEpisodes.size > 1 && uiState.hasNextEpisode,
                onPreviousEpisode = { hudInteractionTick++; viewModel.playPrevEpisode() },
                onNextEpisode = { hudInteractionTick++; viewModel.playNextEpisode() },
                onTogglePlayPause = { hudInteractionTick++; viewModel.togglePlayPause() },
                onSeekRelative = { deltaMs -> hudInteractionTick++; viewModel.seekRelative(deltaMs) },
                playPauseFocusRequester = playPauseFocusRequester,
                modifier = Modifier
                    .align(Alignment.Center)
                    .graphicsLayer {
                        translationY = if (isLandscapePlayer) with(density) { (-14).dp.toPx() } else 0f
                    }
            )

            // Layer 7.5: Breathing title logo while loading/buffering
            // (replaces the old center spinner; error UI takes over
            // when loading ends in failure, so the logo never blocks it)
            if (showLoadingLogo && !isEpisodeOverlayActive && !uiState.isScreenLocked && activeError == null) {
                BreathingTitleLogo(
                    // Nav title until the ViewModel publishes its own,
                    // so the logo/text is there from the first frame.
                    title = uiState.mediaTitle.ifBlank { mediaTitle.orEmpty() },
                    logoUrl = uiState.logoUrl,
                    isP2p = uiState.isP2pStream,
                    p2pPhaseLabel = uiState.p2pPhaseLabel,
                    p2pPeers = uiState.p2pPeers,
                    p2pSeeds = uiState.p2pSeeds,
                    p2pDownloadSpeed = uiState.p2pDownloadSpeed,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .graphicsLayer {
                            translationY = if (!uiState.isPlaying && !uiState.playWhenReady) {
                                with(density) { (-96).dp.toPx() }
                            } else {
                                0f
                            }
                        }
                )
            }

            // Layer 8: Isolated Leaf Bottom Controls (collects high-frequency playbackProgress locally!)
            PlayerBottomControlsWithProgress(
                viewModel = viewModel,
                visible = showHud,
                isScrubbing = uiState.isScrubbing,
                scrubPositionMs = uiState.scrubPositionMs,
                playbackSpeed = uiState.playbackSpeed,
                isTvSeries = isMultiEpisode,
                isLiveStream = uiState.isLiveStream,
                genres = uiState.genres,
                rating = uiState.rating,
                contentRating = uiState.contentRating,
                showRemainingTime = showRemainingTime,
                aspectRatioMode = uiState.aspectRatioMode,
                videoDecoderMode = uiState.videoDecoderMode,
                activeVideoDecoderName = uiState.activeVideoDecoderName,
                selectedQuality = uiState.selectedQuality,
                activeSidePanel = uiState.activeSidePanel,
                isEpisodeSelectorOpen = uiState.isEpisodeSelectorOpen,
                sleepTimerRemainingSeconds = uiState.sleepTimerRemainingSeconds,
                onToggleRemainingTime = { showRemainingTime = !showRemainingTime },
                onScrubStart = { pos -> viewModel.onScrubStart(pos) },
                onScrubProgress = { pos -> viewModel.onScrubProgress(pos) },
                onScrubEnd = { pos -> viewModel.onScrubEnd(pos) },
                onScrubCancel = { viewModel.onScrubCancel() },
                onOpenEpisodes = {
                    viewModel.closeSidePanel()
                    viewModel.setEpisodeSelectorOpen(true)
                },
                onOpenSources = { viewModel.openSidePanel(PlayerSidePanelType.SOURCES) },
                onOpenSpeed = { viewModel.openSidePanel(PlayerSidePanelType.SPEED) },
                onOpenAudioSubtitles = { viewModel.openSidePanel(PlayerSidePanelType.AUDIO) },
                onOpenAudio = { viewModel.openSidePanel(PlayerSidePanelType.AUDIO) },
                onOpenSubtitles = { viewModel.openSidePanel(PlayerSidePanelType.SUBTITLES) },
                onOpenQuality = { viewModel.openSidePanel(PlayerSidePanelType.VIDEO_QUALITY) },
                onCycleAspectRatio = { viewModel.cycleAspectRatio() },
                onSelectAspectRatio = { mode -> viewModel.setAspectRatio(mode) },
                onSelectVideoDecoderMode = { mode -> viewModel.setVideoDecoderMode(mode) },
                onSelectSpeed = { speed -> viewModel.setPlaybackSpeed(speed) },
                onLockScreen = { viewModel.setScreenLocked(true) },
                isPortraitMode = isPortraitViewport,
                onToggleOrientation = if (windowDimensions.isTV) null else {
                    {
                        if (!isInPip) {
                            val nextPortrait = !isPortraitViewport
                            try {
                                playerHaptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.TextHandleMove)
                            } catch (_: Exception) {}
                            activity?.requestedOrientation = if (nextPortrait) {
                                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                            } else {
                                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            }
                            viewModel.showOrientationIndicator(nextPortrait)
                            viewModel.resetAutoHideTimer()
                        }
                    }
                },
                onOpenSettings = { viewModel.openSidePanel(PlayerSidePanelType.SETTINGS) },
                subtitlesActive = uiState.selectedSubtitle.id != "off" && !uiState.selectedSubtitle.label.equals("Off", ignoreCase = true),
                hideRightQuickPills = rightOverlayActive,
                onInteraction = { hudInteractionTick++; viewModel.resetAutoHideTimer() },
                modifier = Modifier.align(Alignment.BottomCenter)
            )

            // Layer 9.5: Unlock Button
            PlayerUnlockCircle(
                visible = uiState.isScreenLocked && showUnlockButton,
                onUnlocked = {
                    viewModel.setScreenLocked(false)
                    showUnlockButton = false
                },
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Start))
                    .padding(start = 24.dp)
            )

            // Layer 10: Top HUD Indicator (Aspect Ratio & Quality Badge)
            PinchAspectBadge(
                label = activeHudToast,
                controlsVisible = showHud,
                onDismissed = {
                    viewModel.dismissQualityIndicator()
                    viewModel.dismissAspectToast()
                },
                modifier = Modifier.align(Alignment.TopCenter)
            )

            // Layer 10.5: Frameless Cinema Episode & Season Carousel (smoothly replaces HUD with zero overlap)
            if (isMultiEpisode) {
                EpisodeSelectorPanel(
                    isOpen = isEpisodeOverlayActive,
                    currentSeason = uiState.seasonNumber,
                    currentEpisode = uiState.episodeNumber,
                    selectedSeasonInPanel = uiState.selectedSeasonForSelector,
                    availableSeasons = uiState.availableSeasons,
                    episodes = uiState.availableEpisodes,
                    playbackMap = uiState.episodePlaybackMap,
                    fallbackBackdropUrl = uiState.backdropUrl,
                    isLoading = uiState.isEpisodesLoading,
                    onSeasonSelect = { season -> viewModel.selectSeasonInSelector(season) },
                    onEpisodeSelect = { ep -> viewModel.selectEpisode(ep) },
                    onDismiss = { viewModel.setEpisodeSelectorOpen(false) },
                    onInteraction = { viewModel.resetAutoHideTimer() },
                    seriesTitle = uiState.mediaTitle,
                    modifier = Modifier.fillMaxSize().zIndex(22f)
                )
            }

            // Layer 11: Side Panel for Choices (Speed, Audio & Subtitles, Settings, Sleep Timer)
            PlayerSidePanel(
                activePanel = uiState.activeSidePanel,
                playbackSpeed = uiState.playbackSpeed,
                onSelectSpeed = { speed -> viewModel.setPlaybackSpeed(speed) },
                audioTracks = uiState.availableAudioTracks,
                selectedAudioTrack = uiState.selectedAudioTrack,
                onSelectAudioTrack = { track -> viewModel.selectAudioTrack(track) },
                dialogueBoostLevel = uiState.dialogueBoostLevel,
                onSelectDialogueBoost = { boost -> viewModel.setDialogueBoostLevel(boost) },
                isNightModeDrcEnabled = uiState.isNightModeDrcEnabled,
                onToggleNightModeDrc = { enabled -> viewModel.setNightModeDrc(enabled) },
                selectedSleepTimer = uiState.selectedSleepTimer,
                sleepTimerRemainingSeconds = uiState.sleepTimerRemainingSeconds,
                onSelectSleepTimer = { opt -> viewModel.setSleepTimer(opt) },
                subtitles = uiState.availableSubtitles,
                selectedSubtitle = uiState.selectedSubtitle,
                onSelectSubtitle = { sub -> viewModel.selectSubtitle(sub) },
                subtitleOffsetMs = uiState.subtitleOffsetMs,
                onAdjustSubtitleOffset = { delta -> viewModel.adjustSubtitleOffset(delta) },
                onResetSubtitleOffset = { viewModel.resetSubtitleOffset() },
                isSearchingExternalSubtitles = uiState.isSearchingExternalSubtitles,
                onSearchExternalSubtitles = { viewModel.searchExternalSubtitles() },
                subtitleSizeSp = uiState.subtitleSizeSp,
                subtitleColor = uiState.subtitleColor,
                subtitleBackgroundEnabled = uiState.subtitleBackgroundEnabled,
                subtitleOutline = uiState.subtitleOutline,
                captionStyle = uiState.captionStyle,
                onApplySubtitlePreset = { preset -> viewModel.applySubtitlePreset(preset) },
                onSubtitleSizeChange = { size -> viewModel.setSubtitleSize(size) },
                onSubtitleColorChange = { color -> viewModel.setSubtitleColor(color) },
                onCaptionFontStyleChange = { style -> viewModel.setCaptionFontStyle(style) },
                onCaptionBoldChange = { bold -> viewModel.setCaptionBold(bold) },
                onCaptionEdgeStyleChange = { edge -> viewModel.setCaptionEdgeStyle(edge) },
                onCaptionBackgroundStyleChange = { bg -> viewModel.setCaptionBackgroundStyle(bg) },
                onCaptionBackgroundOpacityChange = { op -> viewModel.setCaptionBackgroundOpacity(op) },
                onCaptionAnimationStyleChange = { anim -> viewModel.setCaptionAnimationStyle(anim) },
                onCaptionVerticalPositionChange = { pos -> viewModel.setCaptionVerticalPosition(pos) },
                onCaptionHorizontalAlignChange = { align -> viewModel.setCaptionHorizontalAlign(align) },
                onCaptionVerticalOffsetChange = { pct -> viewModel.setCaptionVerticalOffsetPercent(pct) },
                onResetCaptionStyle = { viewModel.resetCaptionStyleDefaults() },
                isSearchingStreams = uiState.isSearchingStreams,
                servers = uiState.availableServers,
                selectedServer = uiState.selectedServer,
                preferredAudioLanguage = uiState.preferredAudioLanguageCode,
                preferredQualityLabel = uiState.preferredQualityLabel,
                onlyCloudStreamsFound = uiState.onlyCloudStreamsFound,
                onSelectServer = { server ->
                    viewModel.selectServer(server)
                    if (!server.isCloudStream) {
                        viewModel.closeSidePanel()
                    }
                },
                qualities = uiState.availableQualities,
                selectedQuality = uiState.selectedQuality,
                onSelectQuality = { q -> viewModel.selectQuality(q) },
                aspectRatioMode = uiState.aspectRatioMode,
                onSelectAspectRatio = { ar -> viewModel.setAspectRatio(ar) },
                videoDecoderMode = uiState.videoDecoderMode,
                activeVideoDecoderName = uiState.activeVideoDecoderName,
                onSelectVideoDecoderMode = { mode -> viewModel.setVideoDecoderMode(mode) },
                onOpenSleepTimer = { viewModel.openSidePanel(PlayerSidePanelType.SLEEP_TIMER) },
                isPipSupported = isPipSupported,
                onEnterPip = {
                    PipController.onRequestPip?.invoke() ?: (activity as? MainActivity)?.enterPipMode()
                },
                onLockScreen = { viewModel.setScreenLocked(true) },
                onResetBrightness = {
                    activeBrightnessOverrideRef.set(null)
                    activity?.window?.let { win ->
                        val lp = win.attributes
                        lp.screenBrightness =
                            WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                        win.attributes = lp
                    }
                    coroutineScope.launch(Dispatchers.IO) {
                        runCatching { preferencesRepository.clearSavedPlayerBrightness() }
                    }
                },
                seekIntervalSeconds = uiState.seekIntervalSeconds,
                onSelectSeekInterval = { sec -> viewModel.setSeekInterval(sec) },
                smartFailoverEnabled = uiState.smartFailoverEnabled,
                onToggleSmartFailover = { enabled -> viewModel.setSmartFailoverEnabled(enabled) },
                onDismiss = { viewModel.closeSidePanel() },
                onInteraction = { viewModel.resetAutoHideTimer() },
                modifier = Modifier.zIndex(20f)
            )

            val controlsVisible = showHud
            val reduceMotion = LocalReduceMotion.current
            val targetLiftPx = with(density) { (if (controlsVisible && !uiState.isScreenLocked) -74.dp else 0.dp).toPx() }
            val overlayLiftPx by animateFloatAsState(
                targetValue = targetLiftPx,
                animationSpec = if (reduceMotion) snap() else spring(dampingRatio = 0.80f, stiffness = 400f),
                label = "overlayLiftPx"
            )

            // Layer 11.5: Up Next Episode Countdown Card
            UpNextCountdownCard(
                visible = uiState.showUpNextCard && !uiState.isLiveStream && !isEpisodeOverlayActive && !uiState.isScreenLocked,
                nextEpisode = uiState.upNextEpisode,
                countdownSeconds = uiState.upNextCountdownSeconds,
                onPlayNow = { viewModel.playUpNextNow() },
                onDismiss = { viewModel.dismissUpNextCard() },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                    .padding(end = Dimens.spacing20, bottom = Dimens.spacing24)
                    .graphicsLayer { translationY = overlayLiftPx }
                    .zIndex(18f)
            )

            // Layer 12: Transient Frosted Glass Resume Notice Snackbar
            ResumeNoticeSnackbar(
                resumeNotice = if (isEpisodeOverlayActive) null else uiState.resumeNotice,
                onStartOver = {
                    viewModel.restartFromBeginning()
                    viewModel.dismissResumeNotice()
                },
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .navigationBarsPadding()
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                    .padding(start = Dimens.spacing24, bottom = Dimens.spacing24)
                    .graphicsLayer { translationY = overlayLiftPx }
            )

            // Layer 12.5: In-Player Automatic Failover Notification Pill
            FailoverPill(
                notice = if (!uiState.isFastForwarding2x && !isEpisodeOverlayActive && !uiState.isScreenLocked) uiState.failoverNotice else null,
                controlsVisible = showHud,
                onDismiss = { viewModel.dismissFailoverNotice() },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .zIndex(19f)
            )

            // Layer 12.6: Pre-Play Quality Conflict Alert Dialog
            uiState.qualityConflictNotice?.let { conflict ->
                val reqMbps = (conflict.requiredBitrateBps / 1_000_000L).coerceAtLeast(1)
                val estMbps = (conflict.estimatedBitrateBps / 1_000_000L).coerceAtLeast(1)
                VelvetAlertDialog(
                    onDismissRequest = { viewModel.dismissQualityConflictNotice() },
                    title = stringResource(R.string.player_bandwidth_warning_title),
                    message = stringResource(
                        R.string.player_bandwidth_warning_msg,
                        conflict.requestedQuality,
                        reqMbps,
                        estMbps
                    ),
                    confirmText = stringResource(R.string.player_switch_to_quality, conflict.recommendedQuality),
                    dismissText = stringResource(R.string.player_continue_anyway),
                    icon = Icons.Outlined.WifiOff,
                    onConfirm = { viewModel.confirmSwitchToRecommendedQuality() },
                    onDismiss = { viewModel.continueAnywayWithConflictQuality() }
                )
            }

            // Layer 12.7: Deliberate Cloud Download Stream Confirmation Dialog
            uiState.pendingCloudStreamWarning?.let { pendingCloud ->
                VelvetAlertDialog(
                    onDismissRequest = { viewModel.dismissCloudStreamWarning() },
                    title = "Cloud download stream",
                    message = "\"${pendingCloud.serverName}\" is hosted on a download-style server that may not support skipping or seeking. Playback position may not resume reliably here, though your previously saved progress stays protected.",
                    confirmText = "Play anyway",
                    dismissText = "Cancel",
                    icon = Icons.Outlined.WarningAmber,
                    onConfirm = { viewModel.confirmPlayPendingCloudStream() },
                    onDismiss = { viewModel.dismissCloudStreamWarning() }
                )
            }

            // Layer 13: Toast Message
            AnimatedVisibility(
                visible = uiState.toastMessage != null,
                enter = if (reduceMotion) {
                    fadeIn(tween(PlayerTokens.ReduceMotionFadeInMs))
                } else {
                    fadeIn(tween(PlayerTokens.HudEnterMs, easing = PlayerTokens.EaseOut)) +
                        slideInVertically(tween(PlayerTokens.HudEnterMs, easing = PlayerTokens.EaseOut)) { -it / 2 }
                },
                exit = fadeOut(tween(if (reduceMotion) PlayerTokens.ReduceMotionFadeOutMs else PlayerTokens.HudExitMs)),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                    .padding(top = Dimens.spacing72, start = Dimens.spacing16, end = Dimens.spacing16)
            ) {
                uiState.toastMessage?.let { msg ->
                    Box(
                        modifier = Modifier
                            .widthIn(max = 360.dp)
                            .videoOverlayGlass(shape = PlayerTokens.RadiusPill)
                            .padding(horizontal = Dimens.spacing16, vertical = Dimens.spacing8)
                    ) {
                        Text(
                            text = msg,
                            style = AppTypography.bodyMedium.copy(fontFeatureSettings = "tnum"),
                            color = TextPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // Layer 13.5: Skip Intro / Skip Outro Floating Overlay (with 6s perimeter countdown)
            val extraStackShiftPx = with(density) {
                (if (!skipDockTopEnd && skipAlignment == Alignment.BottomEnd && uiState.showUpNextCard) -68.dp else 0.dp).toPx()
            }

            SkipIntroOverlay(
                visible = isIntroOrOutroVisible,
                isOutro = isOutro,
                skipLabel = if (isOutro) stringResource(R.string.player_skip_outro) else uiState.skipIntroLabel,
                onSkip = {
                    if (isOutro) viewModel.skipOutro() else viewModel.skipIntro()
                },
                onDismiss = { viewModel.dismissSkipIntro() },
                modifier = Modifier
                    .align(skipAlignment)
                    .then(if (skipDockTopEnd) Modifier.statusBarsPadding() else Modifier.navigationBarsPadding())
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                    .padding(
                        top = if (skipDockTopEnd) Dimens.spacing64 else 0.dp,
                        start = if (skipAlignment == Alignment.BottomStart) Dimens.spacing24 else 0.dp,
                        end = if (skipAlignment == Alignment.BottomEnd || skipDockTopEnd) Dimens.spacing24 else 0.dp,
                        bottom = if (skipDockTopEnd) 0.dp else Dimens.spacing24
                    )
                    .graphicsLayer {
                        translationY = if (skipDockTopEnd) 0f else overlayLiftPx + extraStackShiftPx
                    }
                    .zIndex(18f)
            )

            // Layer 14: Cast & External Playback Picker Sheet & TV Companion
            if (showCastPickerSheet || showTvCompanionSheet) {
                val companionContext = androidx.compose.ui.platform.LocalContext.current
                val activeStreamSource = uiState.selectedServer?.streamSource
                val activeSub = uiState.selectedSubtitle.takeIf { it.id != "off" && !it.url.isNullOrBlank() }
                val activeProfileId = com.netvio.data.profile.ProfileManager
                    .getInstance(companionContext)
                    .activeProfile
                    .value
                    .id
                    .ifBlank { "default_user" }
                val liveProgress = viewModel.playbackProgress.value
                val currentHandoffContext = com.netvio.data.tv.TvHandoffPayload(
                    action = "play",
                    mediaId = mediaId,
                    title = uiState.mediaTitle,
                    mediaType = uiState.mediaType.name,
                    provider = provider ?: uiState.providerName,
                    episodeData = episodeData,
                    episodeTitle = uiState.episodeTitle,
                    seasonNumber = uiState.seasonNumber,
                    episodeNumber = uiState.episodeNumber,
                    positionMs = liveProgress.currentPositionMs.takeIf { it > 0L } ?: uiState.currentPositionMs,
                    durationMs = liveProgress.durationMs.takeIf { it > 0L } ?: uiState.durationMs,
                    posterUrl = uiState.backdropUrl,
                    backdropUrl = uiState.backdropUrl,
                    streamUrl = activeStreamSource?.url,
                    streamHeaders = activeStreamSource?.headers ?: emptyMap(),
                    isM3u8 = activeStreamSource?.isM3u8 ?: false,
                    subtitleUrl = activeSub?.url,
                    subtitleLabel = activeSub?.label,
                    profileId = activeProfileId
                )

                if (showCastPickerSheet) {
                    CastPickerSheet(
                        streamSource = activeStreamSource,
                        mediaTitle = uiState.mediaTitle,
                        handoffContext = currentHandoffContext,
                        onPlaybackHandedOffToTv = { viewModel.pause() },
                        onResumeLocalPlayback = { posMs ->
                            viewModel.seekTo(posMs)
                            viewModel.play()
                        },
                        onOpenTvRemote = { tv ->
                            preselectedTvForSheet = tv
                            showCastPickerSheet = false
                            showTvCompanionSheet = true
                        },
                        onDismiss = { showCastPickerSheet = false }
                    )
                }

                if (showTvCompanionSheet) {
                    com.netvio.ui.tv.TvCompanionSheet(
                        pendingHandoff = currentHandoffContext,
                        preselectedTv = preselectedTvForSheet,
                        isOverVideo = true,
                        onHandoffSent = { viewModel.pause() },
                        onDismiss = {
                            preselectedTvForSheet = null
                            showTvCompanionSheet = false
                        }
                    )
                }
            }
        }

        // PiP keeps subtitles (smaller, no HUD lift) over the video.
        if (isInPip) {
            PlayerSubtitleLayer(
                viewModel = viewModel,
                isEpisodeOverlayActive = false,
                controlsVisible = false,
                captionStyle = uiState.captionStyle.copy(
                    fontSizeSp = 12,
                    verticalOffsetPercent = 0
                ),
                hasResumeNotice = false,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

/**
 * Modern Subtitle Overlay with customizable typography, GPU-only cue animations,
 * precision viewport-relative placement, and smooth HUD collision avoidance.
 */
@Composable
private fun SubtitleOverlay(
    text: String?,
    cue: SubtitleCue? = null,
    alignment: Alignment = Alignment.BottomCenter,
    controlsVisible: Boolean,
    captionStyle: CaptionStyleConfig = CaptionStyleConfig(),
    hasResumeNotice: Boolean = false,
    modifier: Modifier = Modifier
) {
    val isTop = alignment == Alignment.TopCenter || alignment == Alignment.TopStart || alignment == Alignment.TopEnd
    val reduceMotion = LocalReduceMotion.current
    val density = LocalDensity.current

    val targetBottomShiftPx = with(density) {
        when {
            controlsVisible && hasResumeNotice -> -112.dp
            controlsVisible -> -68.dp
            hasResumeNotice -> -44.dp
            else -> 0.dp
        }.toPx()
    }
    val bottomShiftPx by animateFloatAsState(
        targetValue = targetBottomShiftPx,
        animationSpec = if (reduceMotion) snap() else tween(Motion.DurationStandard, easing = Motion.EaseOutQuint),
        label = "subBottomShiftPx"
    )
    val targetTopShiftPx = with(density) { (if (controlsVisible) 56.dp else 0.dp).toPx() }
    val topShiftPx by animateFloatAsState(
        targetValue = targetTopShiftPx,
        animationSpec = if (reduceMotion) snap() else tween(Motion.DurationStandard, easing = Motion.EaseOutQuint),
        label = "subTopShiftPx"
    )

    val cleanText = remember(text) {
        if (text.isNullOrBlank()) ""
        else SubtitleParser.sanitizeSubtitleText(text)
    }

    val effectiveTextAlign = when (alignment) {
        Alignment.TopStart, Alignment.CenterStart, Alignment.BottomStart -> TextAlign.Start
        Alignment.TopEnd, Alignment.CenterEnd, Alignment.BottomEnd -> TextAlign.End
        else -> TextAlign.Center
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val userPlacementIsDefault =
            captionStyle.verticalPosition == CaptionVerticalPosition.BOTTOM &&
                captionStyle.horizontalAlign ==
                com.netvio.ui.player.subtitles.CaptionHorizontalAlign.CENTER
        val cuePosX = cue?.posXFraction?.takeIf { userPlacementIsDefault }
        val cuePosY = cue?.posYFraction?.takeIf { userPlacementIsDefault }
        val cueAlignment: Alignment = if (cuePosX != null || cuePosY != null) {
            BiasAlignment(
                horizontalBias = ((cuePosX ?: 0.5f).coerceIn(0f, 1f) * 2f) - 1f,
                verticalBias = ((cuePosY ?: 0.92f).coerceIn(0f, 1f) * 2f) - 1f
            )
        } else {
            alignment
        }
        val viewportHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
        val userOffsetFraction = captionStyle.safeVerticalOffsetPercent / 100f
        val lowerThirdExtra = if (!isTop && captionStyle.verticalPosition == CaptionVerticalPosition.LOWER_THIRD) 0.14f else 0f
        val userVerticalShiftPx = (viewportHeightPx * (userOffsetFraction + lowerThirdExtra).coerceAtMost(0.54f))
        val effectiveShiftPx = if (cuePosX != null || cuePosY != null) {
            // Authored \pos wins; no user/HUD shift on top of it.
            0f
        } else if (isTop) {
            userVerticalShiftPx + topShiftPx
        } else {
            -userVerticalShiftPx + bottomShiftPx
        }

        AnimatedVisibility(
            visible = cleanText.isNotBlank(),
            enter = fadeIn(tween(if (reduceMotion) PlayerTokens.ReduceMotionFadeInMs else 110)),
            exit = fadeOut(tween(if (reduceMotion) PlayerTokens.ReduceMotionFadeOutMs else 110)),
            modifier = Modifier
                .align(cueAlignment)
                .padding(
                    start = Dimens.spacing32,
                    end = Dimens.spacing32,
                    top = if (isTop) Dimens.spacing16 else 0.dp,
                    bottom = if (!isTop) Dimens.spacing16 else 0.dp
                )
                .graphicsLayer {
                    translationY = effectiveShiftPx
                }
        ) {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = alignment
            ) {
                AnimatedCaptionCue(
                    text = cleanText,
                    config = captionStyle,
                    textAlign = effectiveTextAlign,
                    cueStyle = cue
                )
            }
        }
    }
}

@Composable
fun UpNextCountdownCard(
    visible: Boolean,
    nextEpisode: EpisodeItem?,
    countdownSeconds: Int,
    onPlayNow: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val reduceMotion = LocalReduceMotion.current

    AnimatedVisibility(
        visible = visible && nextEpisode != null,
        enter = if (reduceMotion) {
            fadeIn(tween(PlayerTokens.ReduceMotionFadeInMs))
        } else {
            fadeIn(tween(PlayerTokens.ControlsShowDuration, easing = PlayerTokens.EaseOut)) +
                slideInHorizontally(tween(PlayerTokens.ControlsShowDuration, easing = PlayerTokens.EaseOut)) { it / 2 }
        },
        exit = if (reduceMotion) {
            fadeOut(tween(PlayerTokens.ReduceMotionFadeOutMs))
        } else {
            fadeOut(tween(PlayerTokens.ControlsHideDuration, easing = PlayerTokens.EaseIn)) +
                slideOutHorizontally(tween(PlayerTokens.ControlsHideDuration, easing = PlayerTokens.EaseIn)) { it / 2 }
        },
        modifier = modifier
    ) {
        if (nextEpisode == null) return@AnimatedVisibility

        Box(
            modifier = Modifier
                .width(320.dp)
                .videoOverlayGlass(PlayerTokens.RadiusMedium)
                .padding(Dimens.spacing16)
        ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.player_up_next_in, countdownSeconds),
                        color = NetvioColors.TextWhite72,
                        style = PlayerTokens.SheetSubtitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    val dismissNextPressState = rememberLiquidPressState()
                    val dismissNextPressProgress = animateLiquidPressProgress(dismissNextPressState.isPressed)
                    val dismissUpNextDesc = stringResource(R.string.player_dismiss_up_next_desc)
                    Box(
                        modifier = Modifier
                            .size(Dimens.minTouchTarget)
                            .playerPressable(
                                pressState = dismissNextPressState,
                                liquidSwellScale = NetvioMotionTokens.LiquidButtonSwellScaleCircle,
                                role = Role.Button,
                                onClickLabel = dismissUpNextDesc
                            ) { onDismiss() },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(Dimens.iconL)
                                .videoOverlayGlass(
                                    shape = CircleShape,
                                    pressState = dismissNextPressState,
                                    pressProgress = dismissNextPressProgress
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = stringResource(R.string.player_dismiss_desc),
                                tint = NetvioColors.TextWhite72,
                                modifier = Modifier.size(Dimens.iconS)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(Dimens.spacing8))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(width = 80.dp, height = 45.dp)
                            .clip(ShapeS)
                            .background(Color.White.copy(alpha = 0.05f))
                            .border(HairlineWidth, PlayerTokens.StandardGlassBorder, ShapeS)
                    ) {
                        AppAsyncImage(
                            model = nextEpisode.thumbnail,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            titleForFallback = stringResource(R.string.details_episode_fallback_short, nextEpisode.episodeNumber),
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    Spacer(modifier = Modifier.width(Dimens.spacing12))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "S${nextEpisode.seasonNumber} E${nextEpisode.episodeNumber}",
                            color = NetvioColors.TextWhite72,
                            style = PlayerTokens.RowMeta,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = nextEpisode.title.ifBlank {
                                stringResource(R.string.details_episode_number, nextEpisode.episodeNumber)
                            },
                            color = Color.White,
                            style = PlayerTokens.RowTitle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Spacer(modifier = Modifier.height(Dimens.spacing12))

                // Solid white primary pill (48dp height)
                val playNowLabel = stringResource(R.string.player_play_now)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(Dimens.buttonHeight)
                        .playerPressable(
                            isWhiteElement = true,
                            role = Role.Button,
                            onClickLabel = playNowLabel
                        ) {
                            onPlayNow()
                        }
                        .clip(CircleShape)
                        .background(Color.White),
                    contentAlignment = Alignment.Center
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = LucideIcons.Play,
                            contentDescription = null,
                            tint = PlayerTokens.LabelDark,
                            modifier = Modifier.size(Dimens.iconM)
                        )
                        Spacer(modifier = Modifier.width(Dimens.spacing8))
                        Text(
                            text = playNowLabel,
                            color = PlayerTokens.LabelDark,
                            style = AppTypography.labelLarge.copy(fontWeight = FontWeight.Medium),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerSubtitleLayer(
    viewModel: PlayerViewModel,
    isEpisodeOverlayActive: Boolean,
    controlsVisible: Boolean,
    captionStyle: CaptionStyleConfig,
    hasResumeNotice: Boolean,
    modifier: Modifier = Modifier
) {
    val subtitleText by viewModel.currentSubtitleText.collectAsState()
    val currentCue by viewModel.currentSubtitleCue.collectAsState()
    val alignment = resolveEffectiveCaptionAlignment(captionStyle, currentCue?.alignment)
    Box(modifier = modifier) {
        SubtitleOverlay(
            text = if (isEpisodeOverlayActive) null else (currentCue?.text ?: subtitleText),
            cue = if (isEpisodeOverlayActive) null else currentCue,
            alignment = alignment,
            controlsVisible = controlsVisible,
            captionStyle = captionStyle,
            hasResumeNotice = hasResumeNotice,
            modifier = Modifier.fillMaxSize()
        )
    }
}

@Composable
private fun PlayerBottomControlsWithProgress(
    viewModel: PlayerViewModel,
    visible: Boolean,
    isScrubbing: Boolean,
    scrubPositionMs: Long,
    playbackSpeed: Float,
    isTvSeries: Boolean,
    isLiveStream: Boolean,
    genres: List<String>,
    rating: String?,
    contentRating: String?,
    showRemainingTime: Boolean,
    aspectRatioMode: AspectRatioMode,
    videoDecoderMode: VideoDecoderMode,
    activeVideoDecoderName: String?,
    selectedQuality: VideoQualityOption,
    activeSidePanel: PlayerSidePanelType,
    isEpisodeSelectorOpen: Boolean,
    sleepTimerRemainingSeconds: Int?,
    onToggleRemainingTime: () -> Unit,
    onScrubStart: (Long) -> Unit,
    onScrubProgress: (Long) -> Unit,
    onScrubEnd: (Long) -> Unit,
    onScrubCancel: () -> Unit = {},
    onOpenEpisodes: () -> Unit,
    onOpenSources: () -> Unit,
    onOpenSpeed: () -> Unit,
    onOpenAudioSubtitles: () -> Unit,
    onOpenAudio: () -> Unit,
    onOpenSubtitles: () -> Unit,
    onOpenQuality: () -> Unit,
    onCycleAspectRatio: () -> Unit,
    onSelectAspectRatio: (AspectRatioMode) -> Unit,
    onSelectVideoDecoderMode: (VideoDecoderMode) -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onLockScreen: () -> Unit,
    isPortraitMode: Boolean = false,
    onToggleOrientation: (() -> Unit)? = null,
    onOpenSettings: () -> Unit,
    subtitlesActive: Boolean,
    hideRightQuickPills: Boolean,
    onInteraction: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Only subscribe to the 20-50Hz progress stream while HUD is visible (or during scrubbing)
    val progress = if (visible || isScrubbing) {
        viewModel.playbackProgress.collectAsState().value
    } else {
        remember(visible) { viewModel.playbackProgress.value }
    }
    PlayerBottomControls(
        visible = visible,
        isScrubbing = isScrubbing,
        currentPositionMs = progress.currentPositionMs,
        durationMs = progress.durationMs,
        bufferedPositionMs = progress.bufferedPositionMs,
        scrubPositionMs = scrubPositionMs,
        playbackSpeed = playbackSpeed,
        isTvSeries = isTvSeries,
        isLiveStream = isLiveStream,
        genres = genres,
        rating = rating,
        contentRating = contentRating,
        showRemainingTime = showRemainingTime,
        aspectRatioMode = aspectRatioMode,
        videoDecoderMode = videoDecoderMode,
        activeVideoDecoderName = activeVideoDecoderName,
        selectedQuality = selectedQuality,
        activeSidePanel = activeSidePanel,
        isEpisodeSelectorOpen = isEpisodeSelectorOpen,
        sleepTimerRemainingSeconds = sleepTimerRemainingSeconds,
        onToggleRemainingTime = onToggleRemainingTime,
        onScrubStart = onScrubStart,
        onScrubProgress = onScrubProgress,
        onScrubEnd = onScrubEnd,
        onScrubCancel = onScrubCancel,
        onOpenEpisodes = onOpenEpisodes,
        onOpenSources = onOpenSources,
        onOpenSpeed = onOpenSpeed,
        onOpenAudioSubtitles = onOpenAudioSubtitles,
        onOpenAudio = onOpenAudio,
        onOpenSubtitles = onOpenSubtitles,
        onOpenQuality = onOpenQuality,
        onCycleAspectRatio = onCycleAspectRatio,
        onSelectAspectRatio = onSelectAspectRatio,
        onSelectVideoDecoderMode = onSelectVideoDecoderMode,
        onSelectSpeed = onSelectSpeed,
        onLockScreen = onLockScreen,
        isPortraitMode = isPortraitMode,
        onToggleOrientation = onToggleOrientation,
        onOpenSettings = onOpenSettings,
        subtitlesActive = subtitlesActive,
        hideRightQuickPills = hideRightQuickPills,
        onInteraction = onInteraction,
        modifier = modifier
    )
}
