package com.netvio.ui.player

import android.app.Application
import android.view.SurfaceView
import androidx.lifecycle.AndroidViewModel
import com.netvio.core.model.EpisodeItem
import com.netvio.core.model.MediaType
import com.netvio.core.model.StreamSource
import com.netvio.data.local.PlaybackHistoryEntity
import com.netvio.ui.player.subtitles.SubtitleCue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class AspectRatioMode(val label: String) {
    FIT("Fit"),
    ZOOM("Zoom (Fill)"),
    FIXED_16_9("16:9 Standard"),
    STRETCH("Stretch")
}

enum class DialogueBoostLevel(val label: String, val gainMb: Int) {
    OFF("Off", 0),
    LOW("Low (+6 dB)", 600),
    MEDIUM("Medium (+9 dB)", 900),
    HIGH("High (+12 dB)", 1200)
}

enum class SleepTimerOption(val minutes: Int, val label: String) {
    OFF(0, "Off"),
    MIN_15(15, "15 Minutes"),
    MIN_30(30, "30 Minutes"),
    MIN_45(45, "45 Minutes"),
    MIN_60(60, "60 Minutes"),
    END_OF_EPISODE(-1, "End of Episode")
}

enum class ServerHealthCategory(val label: String, val colorHex: Long) {
    EXCELLENT("Excellent", 0xFF4CAF50), // Green (smooth, instant buffer <= 150ms)
    AVERAGE("Average", 0xFFFFC107),     // Amber (smooth streaming 151-350ms)
    POOR("Poor", 0xFFFF9800),           // Orange (potential buffering 351-700ms)
    UNWATCHABLE("Unwatchable", 0xFFF44336) // Red (stalled or unplayable > 700ms)
}

data class ServerSourceOption(
    val id: String,
    val serverName: String,
    val resolutionLabel: String = "Auto",
    val label: String = if (serverName.isNotBlank() && resolutionLabel.isNotBlank()) "$serverName ($resolutionLabel)" else serverName,
    val streamSource: StreamSource,
    val latencyMs: Long? = null,
    val healthCategory: ServerHealthCategory? = null,
    val audioBadge: String? = null,
    val size: String? = null,
    val seeders: Int? = null,
    val isCached: Boolean = false,
    val isTorrent: Boolean = false,
    val hdrType: String? = null,
    val codec: String? = null,
    val addonNames: List<String> = emptyList(),
    val primaryServer: String? = null,
    val subServer: String? = null,
    val streamTypeBadge: String? = null,
    val audioFormat: String? = null,
    val sourceType: String? = null,
    val technicalTags: List<String> = emptyList(),
    val languageBadge: String? = null,
    val description: String? = null,
    val isCloudStream: Boolean = false,
    val audioLanguages: List<String> = emptyList(),
    val isMultiAudio: Boolean = false,
    val matchedBadges: List<com.netvio.core.streams.MatchedStreamBadge> = emptyList(),
    val badgeCoveredSlots: Set<com.netvio.core.streams.StreamBadgeSlot> = emptySet(),
)

data class VideoQualityOption(
    val id: String,
    val label: String,
    val height: Int? = null,
    val bitrate: Int? = null,
    val groupIndex: Int = -1,
    val trackIndex: Int = -1,
    val engineTrackId: String? = null,
    val isAuto: Boolean = false,
    val latencyMs: Long? = null,
    val healthCategory: ServerHealthCategory? = null,
    val linkedServerId: String? = null,
    val isServerSwitch: Boolean = false
)

data class SubtitleOption(
    val id: String,
    val label: String,
    val language: String? = null,
    val url: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val engineTrackId: String? = null
)

data class AudioTrackOption(
    val id: String = "",
    val label: String = "",
    val language: String? = null,
    val isoCode: String = language ?: "en",
    val displayName: String = label.ifBlank { language ?: "Default" },
    val isSelected: Boolean = false,
    val trackIndex: Int = -1,
    val groupIndex: Int = -1,
    val engineTrackId: String? = null,
    val isAuto: Boolean = false
)

@androidx.compose.runtime.Immutable
data class PlaybackProgressState(
    val currentPositionMs: Long = 0L,
    val bufferedPositionMs: Long = 0L,
    val durationMs: Long = 0L
)

data class PlayerUiState(
    val isLoading: Boolean = true,
    val isBuffering: Boolean = false,
    val errorMessage: String? = null,
    val userError: com.netvio.ui.util.UserError? = null,
    val mediaType: MediaType = MediaType.MOVIE,
    val mediaTitle: String = "",
    val episodeTitle: String? = null,
    val providerName: String = "Universal",
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val isPlaying: Boolean = false,
    // User play intent: true while loading toward playback,
    // false only when the user paused. Lets the UI tell
    // startup loading apart from paused-while-loading.
    val playWhenReady: Boolean = true,
    val isOfflinePlayback: Boolean = false,
    val currentPositionMs: Long = 0L,
    val durationMs: Long = 0L,
    val bufferedPositionMs: Long = 0L,
    val availableServers: List<ServerSourceOption> = emptyList(),
    val selectedServer: ServerSourceOption? = null,
    val availableQualities: List<VideoQualityOption> = listOf(VideoQualityOption("auto", "Auto (Adaptive)", isAuto = true)),
    val selectedQuality: VideoQualityOption = VideoQualityOption("auto", "Auto (Adaptive)", isAuto = true),
    val availableSubtitles: List<SubtitleOption> = listOf(SubtitleOption("off", "Off")),
    val selectedSubtitle: SubtitleOption = SubtitleOption("off", "Off"),
    val availableAudioTracks: List<AudioTrackOption> = listOf(AudioTrackOption("auto", "Auto (Default)", isAuto = true)),
    val selectedAudioTrack: AudioTrackOption = AudioTrackOption("auto", "Auto (Default)", isAuto = true),
    val dialogueBoostLevel: DialogueBoostLevel = DialogueBoostLevel.OFF,
    val isNightModeDrcEnabled: Boolean = false,
    val selectedSleepTimer: SleepTimerOption = SleepTimerOption.OFF,
    val sleepTimerRemainingSeconds: Int? = null,
    val playbackSpeed: Float = 1.0f,
    val isFastForwarding2x: Boolean = false,
    val aspectRatioMode: AspectRatioMode = AspectRatioMode.FIT,
    val videoDecoderMode: VideoDecoderMode = VideoDecoderMode.AUTO,
    val activeVideoDecoderName: String? = null,
    val activeAudioDecoderName: String? = null,
    val playerInstanceVersion: Int = 0,
    val controlsVisible: Boolean = true,
    val hasPrevEpisode: Boolean = false,
    val hasNextEpisode: Boolean = false,
    val toastMessage: String? = null,
    val isScrubbing: Boolean = false,
    val scrubPositionMs: Long = 0L,
    val resumeNotice: String? = null,
    val subtitleOffsetMs: Long = 0L,
    val subtitleSizeSp: Int = 18,
    val subtitleBackgroundEnabled: Boolean = false,
    val subtitleColor: String = "WHITE",
    val subtitleOutline: Boolean = true,
    val captionStyle: com.netvio.ui.player.subtitles.CaptionStyleConfig =
        com.netvio.ui.player.subtitles.CaptionStyleConfig(),
    val seekIntervalSeconds: Int = 10,
    val availableEpisodes: List<EpisodeItem> = emptyList(),
    val availableSeasons: List<Int> = emptyList(),
    val isEpisodeSelectorOpen: Boolean = false,
    val selectedSeasonForSelector: Int = 1,
    val episodePlaybackMap: Map<Pair<Int, Int>, PlaybackHistoryEntity> = emptyMap(),
    val isEpisodesLoading: Boolean = false,
    val activeSidePanel: PlayerSidePanelType = PlayerSidePanelType.NONE,
    val smartFailoverEnabled: Boolean = false,
    val isScreenLocked: Boolean = false,
    val pinchAspectToast: String? = null,
    val qualityIndicatorToast: String? = null,
    val showUpNextCard: Boolean = false,
    val upNextCountdownSeconds: Int = 10,
    val upNextEpisode: EpisodeItem? = null,
    val isSearchingExternalSubtitles: Boolean = false,
    val showSkipIntro: Boolean = false,
    val showSkipOutro: Boolean = false,
    val skipIntroSeconds: Int = 85,
    val skipOutroSeconds: Int = 90,
    val skipIntroLabel: String = "Skip Intro",
    val backdropUrl: String? = null,
    val mediaFormatInfo: MediaFormatInfo = MediaFormatInfo(),
    val failoverNotice: FailoverNotice? = null,
    val qualityConflictNotice: com.netvio.core.network.QualityConflict? = null,
    val isP2pStream: Boolean = false,
    val p2pPeers: Int = 0,
    val p2pSeeds: Int = 0,
    val p2pDownloadSpeed: Long = 0L,
    val p2pBufferProgress: Float = 0f,
    val p2pPhaseLabel: String? = null,
    val isSearchingStreams: Boolean = false,
    val isLiveStream: Boolean = false,
    val logoUrl: String? = null,
    val genres: List<String> = emptyList(),
    val rating: String? = null,
    val contentRating: String? = null,
    val pendingCloudStreamWarning: ServerSourceOption? = null,
    val preferredAudioLanguageCode: String = "en",
    val preferredQualityLabel: String = "Auto",
    val onlyCloudStreamsFound: Boolean = false
)

data class MediaFormatInfo(
    val resolutionBadge: String? = null, // "4K", "1080p", "720p"
    val dynamicRangeBadge: String? = null, // "DOLBY VISION", "HDR10+", "HDR10", "HDR"
    val audioBadge: String? = null, // "DOLBY ATMOS", "DOLBY AUDIO 5.1", "DOLBY AUDIO", "7.1 SURROUND", "5.1 SURROUND"
    val hasDolbyVision: Boolean = false,
    val hasDolbyAudio: Boolean = false,
    val hasAtmos: Boolean = false,
    val hasHdr: Boolean = false
) {
    val hasAnyBadge: Boolean
        get() = !resolutionBadge.isNullOrBlank() || !dynamicRangeBadge.isNullOrBlank() || !audioBadge.isNullOrBlank()
}


data class PlayerVideoSize(
    val width: Int,
    val height: Int,
    val rotationDegrees: Int = 0,
) {
    val aspectRatio: Float
        get() = if (width > 0 && height > 0) {
            if (rotationDegrees % 180 != 0) {
                height.toFloat() / width.toFloat()
            } else {
                width.toFloat() / height.toFloat()
            }
        } else {
            0f
        }
}

/**
 * Layout-only player state. The playback engine was removed;
 * the player screen, buttons and sheets remain as UI only.
 * No stream is loaded and nothing plays.
 */
class PlayerViewModel(
    application: Application
) : AndroidViewModel(application) {

    private val _uiState = MutableStateFlow(
        PlayerUiState(isLoading = false, playWhenReady = false, controlsVisible = true)
    )
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    private val _playbackProgress = MutableStateFlow(PlaybackProgressState())
    val playbackProgress: StateFlow<PlaybackProgressState> = _playbackProgress.asStateFlow()

    private val _videoSize = MutableStateFlow<PlayerVideoSize?>(null)
    val videoSize: StateFlow<PlayerVideoSize?> = _videoSize.asStateFlow()

    private val _currentSubtitleText = MutableStateFlow<String?>(null)
    val currentSubtitleText: StateFlow<String?> = _currentSubtitleText.asStateFlow()

    private val _currentSubtitleCue = MutableStateFlow<SubtitleCue?>(null)
    val currentSubtitleCue: StateFlow<SubtitleCue?> = _currentSubtitleCue.asStateFlow()

    fun loadStream(
        mediaId: String,
        episodeData: String?,
        provider: String?,
        type: MediaType = MediaType.MOVIE,
        title: String? = null,
        epTitle: String? = null,
        season: Int? = null,
        episode: Int? = null,
        year: Int? = null,
        preselectedStreamKey: String? = null
    ) {
        _uiState.update {
            it.copy(
                isLoading = false,
                isBuffering = false,
                isPlaying = false,
                playWhenReady = false,
                mediaType = type,
                mediaTitle = title ?: it.mediaTitle,
                episodeTitle = epTitle,
                providerName = provider ?: it.providerName,
                seasonNumber = season,
                episodeNumber = episode,
                controlsVisible = true
            )
        }
    }

    fun attachSurface(view: SurfaceView) {}
    fun detachSurface(view: SurfaceView) {}
    fun play() {}
    fun pause() {}
    fun togglePlayPause() {}
    fun seekTo(positionMs: Long) {}
    fun seekRelative(deltaMs: Long) {}
    fun retry() {}
    fun restartFromBeginning() {}
    fun playNextEpisode() {}
    fun playPrevEpisode() {}
    fun playUpNextNow() {}
    fun skipIntro() {}
    fun skipOutro() {}
    fun selectServer(
        serverOption: ServerSourceOption,
        isUserExplicit: Boolean = true,
        skipCloudWarning: Boolean = false,
        respectExplicitPick: Boolean = false
    ) {
        _uiState.update { it.copy(selectedServer = serverOption) }
    }
    fun selectQuality(option: VideoQualityOption) {
        _uiState.update { it.copy(selectedQuality = option) }
    }
    fun selectSubtitle(option: SubtitleOption) {
        _uiState.update { it.copy(selectedSubtitle = option) }
    }
    fun selectAudioTrack(option: AudioTrackOption, isUserExplicit: Boolean = true) {
        _uiState.update { it.copy(selectedAudioTrack = option) }
    }
    fun selectEpisode(episode: EpisodeItem) {}
    fun selectSeasonInSelector(season: Int) {
        _uiState.update { it.copy(selectedSeasonForSelector = season) }
    }
    fun setEpisodeSelectorOpen(isOpen: Boolean) {
        _uiState.update { it.copy(isEpisodeSelectorOpen = isOpen) }
    }
    fun openSidePanel(panel: PlayerSidePanelType) {
        _uiState.update { it.copy(activeSidePanel = panel) }
    }
    fun closeSidePanel() {
        _uiState.update { it.copy(activeSidePanel = PlayerSidePanelType.NONE) }
    }
    fun showControls() { _uiState.update { it.copy(controlsVisible = true) } }
    fun hideControls() { _uiState.update { it.copy(controlsVisible = false) } }
    fun toggleControls() { _uiState.update { it.copy(controlsVisible = !it.controlsVisible) } }
    fun resetAutoHideTimer(customDelayMs: Long? = null) {}
    fun setScreenLocked(locked: Boolean) {
        _uiState.update { it.copy(isScreenLocked = locked) }
    }
    fun cycleAspectRatio() {
        val modes = AspectRatioMode.entries
        _uiState.update {
            it.copy(aspectRatioMode = modes[(modes.indexOf(it.aspectRatioMode) + 1) % modes.size])
        }
    }
    fun setAspectRatio(mode: AspectRatioMode) {
        _uiState.update { it.copy(aspectRatioMode = mode) }
    }
    fun triggerPinchAspect(mode: AspectRatioMode, label: String) {
        _uiState.update { it.copy(aspectRatioMode = mode, pinchAspectToast = label) }
    }
    fun showPinchBadge(label: String) {
        _uiState.update { it.copy(pinchAspectToast = label) }
    }
    fun dismissAspectToast() { _uiState.update { it.copy(pinchAspectToast = null) } }
    fun setPlaybackSpeed(speed: Float) {
        _uiState.update { it.copy(playbackSpeed = speed) }
    }
    fun onHold2xStart() { _uiState.update { it.copy(isFastForwarding2x = true) } }
    fun onHold2xEnd() { _uiState.update { it.copy(isFastForwarding2x = false) } }
    fun setSeekInterval(seconds: Int) {
        _uiState.update { it.copy(seekIntervalSeconds = seconds) }
    }
    fun setVideoDecoderMode(mode: VideoDecoderMode) {
        _uiState.update { it.copy(videoDecoderMode = mode) }
    }
    fun setDialogueBoostLevel(level: DialogueBoostLevel) {
        _uiState.update { it.copy(dialogueBoostLevel = level) }
    }
    fun setNightModeDrc(enabled: Boolean) {
        _uiState.update { it.copy(isNightModeDrcEnabled = enabled) }
    }
    fun setSleepTimer(option: SleepTimerOption) {
        _uiState.update { it.copy(selectedSleepTimer = option, sleepTimerRemainingSeconds = null) }
    }
    fun setSmartFailoverEnabled(enabled: Boolean) {
        _uiState.update { it.copy(smartFailoverEnabled = enabled) }
    }
    fun onScrubStart(positionMs: Long) {
        _uiState.update { it.copy(isScrubbing = true, scrubPositionMs = positionMs) }
    }
    fun onScrubProgress(positionMs: Long) {
        _uiState.update { it.copy(scrubPositionMs = positionMs) }
    }
    fun onScrubEnd(positionMs: Long) {
        _uiState.update { it.copy(isScrubbing = false, scrubPositionMs = positionMs) }
    }
    fun onScrubCancel() { _uiState.update { it.copy(isScrubbing = false) } }
    fun adjustSubtitleOffset(deltaMs: Long) {
        _uiState.update { it.copy(subtitleOffsetMs = it.subtitleOffsetMs + deltaMs) }
    }
    fun resetSubtitleOffset() { _uiState.update { it.copy(subtitleOffsetMs = 0L) } }
    fun setSubtitleSize(sizeSp: Int) {
        _uiState.update { it.copy(subtitleSizeSp = sizeSp) }
    }
    fun setSubtitleColor(color: String) {
        _uiState.update { it.copy(subtitleColor = color) }
    }
    fun searchExternalSubtitles() {}
    fun applySubtitlePreset(preset: com.netvio.ui.player.subtitles.SubtitlePreset) {}
    fun resetCaptionStyleDefaults() {
        _uiState.update {
            it.copy(captionStyle = com.netvio.ui.player.subtitles.CaptionStyleConfig())
        }
    }
    fun setCaptionAnimationStyle(style: com.netvio.ui.player.subtitles.CaptionAnimationStyle) {
        _uiState.update { it.copy(captionStyle = it.captionStyle.copy(animationStyle = style)) }
    }
    fun setCaptionBackgroundOpacity(opacityPercent: Int) {
        _uiState.update { it.copy(captionStyle = it.captionStyle.copy(backgroundOpacityPercent = opacityPercent)) }
    }
    fun setCaptionBackgroundStyle(style: com.netvio.ui.player.subtitles.CaptionBackgroundStyle) {
        _uiState.update { it.copy(captionStyle = it.captionStyle.copy(backgroundStyle = style)) }
    }
    fun setCaptionBold(bold: Boolean) {
        _uiState.update { it.copy(captionStyle = it.captionStyle.copy(isBold = bold)) }
    }
    fun setCaptionEdgeStyle(style: com.netvio.ui.player.subtitles.CaptionEdgeStyle) {
        _uiState.update { it.copy(captionStyle = it.captionStyle.copy(edgeStyle = style)) }
    }
    fun setCaptionFontStyle(style: com.netvio.ui.player.subtitles.CaptionFontStyle) {
        _uiState.update { it.copy(captionStyle = it.captionStyle.copy(fontStyle = style)) }
    }
    fun setCaptionHorizontalAlign(align: com.netvio.ui.player.subtitles.CaptionHorizontalAlign) {
        _uiState.update { it.copy(captionStyle = it.captionStyle.copy(horizontalAlign = align)) }
    }
    fun setCaptionVerticalOffsetPercent(offsetPercent: Int) {
        _uiState.update { it.copy(captionStyle = it.captionStyle.copy(verticalOffsetPercent = offsetPercent)) }
    }
    fun setCaptionVerticalPosition(position: com.netvio.ui.player.subtitles.CaptionVerticalPosition) {
        _uiState.update { it.copy(captionStyle = it.captionStyle.copy(verticalPosition = position)) }
    }
    fun confirmPlayPendingCloudStream() {
        _uiState.update { it.copy(pendingCloudStreamWarning = null) }
    }
    fun dismissCloudStreamWarning() {
        _uiState.update { it.copy(pendingCloudStreamWarning = null) }
    }
    fun confirmSwitchToRecommendedQuality() {
        _uiState.update { it.copy(qualityConflictNotice = null) }
    }
    fun continueAnywayWithConflictQuality() {
        _uiState.update { it.copy(qualityConflictNotice = null) }
    }
    fun dismissQualityConflictNotice() {
        _uiState.update { it.copy(qualityConflictNotice = null) }
    }
    fun dismissFailoverNotice() { _uiState.update { it.copy(failoverNotice = null) } }
    fun dismissQualityIndicator() { _uiState.update { it.copy(qualityIndicatorToast = null) } }
    fun dismissResumeNotice() { _uiState.update { it.copy(resumeNotice = null) } }
    fun dismissSkipIntro() {
        _uiState.update { it.copy(showSkipIntro = false, showSkipOutro = false) }
    }
    fun dismissUpNextCard() { _uiState.update { it.copy(showUpNextCard = false) } }
    fun onAppStartedWhileVisible() {}
    fun onAppStoppedWhileVisible() {}
    fun onExitPlayer(reason: String = "unknown") {}
    fun onPipDismissed() {}
    fun onTrimMemory(level: Int) {}
}
