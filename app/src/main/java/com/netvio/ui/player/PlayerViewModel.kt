package com.netvio.ui.player

import android.app.Application
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.view.SurfaceView
import androidx.media3.common.PlaybackException
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.netvio.core.network.AppUserAgent
import com.netvio.core.model.EpisodeItem
import com.netvio.core.model.MediaDetail
import com.netvio.core.model.MediaType
import com.netvio.core.model.StreamResult
import com.netvio.core.model.StreamSource
import com.netvio.core.model.SubtitleTrack
import com.netvio.core.repository.ProviderRepository
import com.netvio.core.util.CharsetNormalizer
import com.netvio.ui.util.UserError
import com.netvio.ui.util.toUserError
import com.netvio.data.local.PlaybackHistoryEntity
import com.netvio.ui.player.subtitles.AssSubtitleParser
import com.netvio.data.preferences.PreferencesRepository
import com.netvio.ui.details.downloads.BestMatchConfig
import com.netvio.ui.details.downloads.BestMatchSourceType
import com.netvio.ui.details.downloads.DownloadTokens
import com.netvio.ui.player.subtitles.SubtitleCue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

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

class PlayerViewModel(
    application: Application
) : AndroidViewModel(application) {

    private val playbackSyncCoordinator by lazy { com.netvio.data.sync.supabase.PlaybackSyncCoordinator(getApplication()) }
    private val repository: ProviderRepository = ProviderRepository.Default
    private val downloadRepository: com.netvio.download.DownloadRepository =
        com.netvio.download.DownloadRepository.getInstance(application)
    private val libraryRepository: com.netvio.data.repository.LibraryRepository =
        com.netvio.data.repository.LibraryRepository.getInstance(application)
    private val preferencesRepository: PreferencesRepository =
        PreferencesRepository.getInstance(application)

    private val persistenceScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private var currentPosterUrl: String? = null
    private var currentBackdropUrl: String? = null
    private var lastProgressSaveTimestamp: Long = 0L
    private var lastScrobbleTimestampMs: Long = 0L
    private var lastScrobbleAction: String? = null
    private var lastScrobbleMediaKey: String? = null
    private var completedScrobbleKey: String? = null
    private var resumeDismissJob: Job? = null
    private var currentCanonicalStream: com.netvio.core.model.CanonicalStream? = null
    fun getCurrentCanonicalStream(): com.netvio.core.model.CanonicalStream? = currentCanonicalStream

    private val _uiState = MutableStateFlow(PlayerUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    // The one live controller (Exo). Created lazily by
    // ensureController().
    private var controller: MpvPlayerController? = null
    private var controllerJobs: List<Job> = emptyList()
    private var attachedSurface: SurfaceView? = null
    private val _videoSize = MutableStateFlow<PlayerVideoSize?>(null)
    val videoSize: StateFlow<PlayerVideoSize?> = _videoSize.asStateFlow()
    private var activePlaybackSource: StreamSource? = null
    private var activePlaybackSubtitles: List<SubtitleTrack> = emptyList()
    private var activePlaybackIsOffline: Boolean = false
    private var attemptedSoftwareFallbackForCurrentSource: Boolean = false
    private var autoAudioAppliedForSourceUrl: String? = null
    private val foundExternalSubtitles = mutableListOf<SubtitleTrack>()
    private var subtitleReselectForUrl: String? = null
    // True while loadStream resets for a new title, so the
    // pause it causes does not save old position under the
    // new media id.
    private var suppressPauseSave: Boolean = false
    private var downgradedToCompatibilityModeForCurrentSource: Boolean = false
    private var attemptedFfmpegAudioFallbackForCurrentSource: Boolean = false
    private val resumeGuard = SessionResumeGuard()
    private val hasExitedPlayer = java.util.concurrent.atomic.AtomicBoolean(false)
    private var lastTickerWallMs: Long = 0L
    private var readySettleElapsedMs: Long = 0L
    private var awaitingReadySettle: Boolean = false
    private var unseekableNoticeShown: Boolean = false
    private var shorterCutNoticeShown: Boolean = false
    private var userPreferredSubtitleLanguage: String = "en"
    private val sessionServerPositions = mutableMapOf<String, Long>()
    private var preloadedNextEpisodeKey: String? = null
    private var preloadedNextEpisodeJob: Job? = null
    private var preloadedNextEpisodeStreams: List<StreamSource> = emptyList()
    private var episodeProgressJob: Job? = null
    private var userDefaultQuality: String = "Auto"
    private var streamJob: Job? = null
    private var tickerJob: Job? = null
    private var autoHideJob: Job? = null
    private var toastJob: Job? = null
    private var subtitleJob: Job? = null
    private var p2pStateJob: Job? = null
    private var sourcePrepJob: Job? = null
    private var fastStartJob: Job? = null
    private val probeSemaphore = Semaphore(permits = 3)
    private var currentYear: Int? = null

    private var pre2xSpeed: Float = 1.0f
    private var videoFrameRendered: Boolean = false
    @Volatile
    private var pendingDeferredSeekMs: Long? = null
    private var activeSubtitleCues: List<SubtitleCue> = emptyList()
    private val _currentSubtitleCue = MutableStateFlow<SubtitleCue?>(null)
    val currentSubtitleCue: StateFlow<SubtitleCue?> = _currentSubtitleCue.asStateFlow()
    private val _currentSubtitleText = MutableStateFlow<String?>(null)
    val currentSubtitleText: StateFlow<String?> = _currentSubtitleText.asStateFlow()
    private val _playbackProgress = MutableStateFlow(PlaybackProgressState())
    val playbackProgress: StateFlow<PlaybackProgressState> = _playbackProgress.asStateFlow()

    private fun updatePlaybackProgressState(
        positionMs: Long = _playbackProgress.value.currentPositionMs,
        bufferedMs: Long = _playbackProgress.value.bufferedPositionMs,
        durationMs: Long = _playbackProgress.value.durationMs
    ) {
        val prev = _playbackProgress.value
        if (prev.currentPositionMs != positionMs || prev.bufferedPositionMs != bufferedMs || prev.durationMs != durationMs) {
            _playbackProgress.value = PlaybackProgressState(
                currentPositionMs = positionMs,
                bufferedPositionMs = bufferedMs,
                durationMs = durationMs
            )
        }
    }

    private var currentMediaId: String? = null
    private var currentEpisodeData: String? = null
    private var currentImdbId: String? = null
    private var currentProvider: String? = null
    private var currentType: MediaType = MediaType.MOVIE
    @Volatile
    private var loadedEpisodes: List<EpisodeItem> = emptyList()
    @Volatile
    private var currentLoadedDetail: com.netvio.core.model.MediaDetail? = null
    private val loadingSelectorSeasons = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private var streamResult: StreamResult? = null

    private val streamingHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(12, 5, TimeUnit.MINUTES))
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile
    private var lastPlayerTracks: List<PlayerTrack> = emptyList()
    private val failedServerIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val failedAudioTrackIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val probedHlsAudioUrls = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val inFlightLatencyUrls = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var hasManualAudioTrackSelection: Boolean = false
    private var pendingSeekTargetMs: Long? = null
    private var pendingSeekFromMs: Long = 0L
    private var pendingSeekAtMs: Long = 0L
    private var seekDebounceJob: Job? = null
    // True between a source/episode switch decision and
    // the new source actually reaching the controller
    // (playStreamSourceInternal). Until then the controller
    // still reports the OLD source's position/duration:
    // the ticker must not publish that stale duration,
    // fake-land the resume guard on the old position, or
    // fire Up Next from it.
    private var awaitingSourceLoad: Boolean = false

    // Seek hold: from the moment a seek/start position is
    // requested until the controller position actually lands
    // there, the UI shows the target. Engine position
    // readings in between are the stale pre-seek position;
    // publishing them made the seekbar jump back to the
    // old spot and then forward again (scrub release,
    // double-tap, resume start).
    private fun armSeekHold(targetMs: Long, fromMs: Long) {
        if (pendingSeekTargetMs == null) {
            pendingSeekFromMs = fromMs
        }
        pendingSeekTargetMs = targetMs
        pendingSeekAtMs = System.currentTimeMillis()
    }

    private fun clearSeekHold() {
        pendingSeekTargetMs = null
        pendingSeekAtMs = 0L
    }

    private fun seekHoldLanded(
        posMs: Long,
        state: PlayerPlaybackState,
        buffering: Boolean
    ): Boolean {
        val target = pendingSeekTargetMs ?: return true
        val ageMs = System.currentTimeMillis() - pendingSeekAtMs
        // Timeout extends while buffering (hard cap 60s).
        if ((ageMs > 20_000L && !buffering) || ageMs > 60_000L) {
            return true
        }
        // Engines publish the held target as their position
        // until the seek lands, so pos == target on the
        // first tick proves nothing: require a settled
        // controller (READY, not buffering) plus a minimum age
        // before near/passed counts as landed, or the hold
        // clears instantly and the resume guard marks a
        // fake LANDED on the held value.
        val settled = state == PlayerPlaybackState.READY &&
            !buffering && ageMs >= 350L
        if (!settled) return false
        val nearTarget = when {
            target > pendingSeekFromMs -> posMs >= target - 500L
            target < pendingSeekFromMs -> posMs <= target + 500L
            else -> kotlin.math.abs(posMs - target) <= 500L
        }
        if (nearTarget) return true
        val passed = (target > pendingSeekFromMs && posMs > target) ||
            (target < pendingSeekFromMs && posMs < target)
        if (passed) return true
        // Keyframe landing can sit a few seconds off the
        // target; once the controller is READY and not
        // buffering and the position moved toward the
        // target, the seek has landed where it will land.
        val movedToward = (target > pendingSeekFromMs &&
            posMs > pendingSeekFromMs) ||
            (target < pendingSeekFromMs && posMs < pendingSeekFromMs)
        return state == PlayerPlaybackState.READY && !buffering &&
            ageMs >= 1_000L && movedToward
    }
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private data class VideoTrackCandidate(
        val engineTrackId: String,
        val height: Int,
        val bitrate: Int?
    )
    private var activeRefreshableSource: com.netvio.core.streams.RefreshableSource? = null
    private var bufferingStallStartTime: Long? = null
    // Unconditional startup watchdog: loading/buffering with
    // no READY and no buffered/position growth must end in
    // failover or the error screen, never a forever spinner.
    // Independent of the smart-failover setting.
    private var startupStallStartMs: Long? = null
    private var startupStallBufferedMs: Long = 0L
    private var startupStallPosMs: Long = 0L
    private var loadingPauseIntent: Boolean = false
    private var transientIoRetryCount: Int = 0
    // Per-source transient budget: a source switch resets
    // the global counter, never this map, so ping-ponging
    // between two flaky sources cannot retry forever.
    private val transientRetriesByServer =
        java.util.concurrent.ConcurrentHashMap<String, Int>()
    private var sustainedPlayMs: Long = 0L
    private var lastSustainedTickMs: Long = 0L
    private var failoverAttemptCount: Int = 0
    private var lastAutoSwitchAtMs: Long = 0L
    private var loadStartedAtMs: Long = 0L
    private var blackScreenFirstPosMs: Long = -1L
    private var lastNetworkClearMs: Long = 0L
    @Volatile private var loadToken: Long = 0L
    private var userExplicitServerSelection: Boolean = false
    // "addonId|url" key of the stream picked in the long-press stream picker, if any.
    // While set, normal auto-pick is suppressed so the picked stream plays instead.
    // Cleared once the picked stream starts, or when playback falls back to auto-pick.
    private var preselectedStreamKey: String? = null
    private var preselectedWatchdogJob: Job? = null
    private var isCurrentLiveStream: Boolean = false
    private var hasStartedPlayback: Boolean = false
    private var playbackStartTimestampMs: Long = 0L
    private var autoUpgradedOnce: Boolean = false
    private var userPreferredAudioLanguage: String? = null
    // Volume composition: audio-focus duck and the
    // sleep-timer fade share the controller's one volume
    // slot, so each owns a factor and the applied
    // volume is their product (neither overwrites the
    // other back to full).
    private var duckVolumeFactor = 1.0f
    private var sleepFadeVolumeFactor = 1.0f
    private var sleepTimerJob: Job? = null
    private var upNextJob: Job? = null
    private var isUpNextDismissed: Boolean = false
    // User play/pause intent, preserved across source and
    // decoder switches (a paused player must not restart
    // playing just because a new source loaded).
    private var playWhenReadyIntent: Boolean = true
        set(value) {
            field = value
            _uiState.update { it.copy(playWhenReady = value) }
        }
    private var hasPromptedSkipOutro: Boolean = false
    // Explicit subtitle Off in this title: the default
    // subtitle language must not re-select on source switch.
    private var userSubtitleOffExplicit: Boolean = false
    private var subtitleAutoAppliedForUrl: String? = null
    private var isAutoPlayNextEnabled: Boolean = true
    private var isAutoSkipIntroEnabled: Boolean = false
    private var isExternalSubtitlesEnabled: Boolean = true

    private var lastBufferedGrowthMs: Long = 0L
    private var currentGracePeriodMs: Long = 5_000L
    private var lastBufferedPositionMs: Long = 0L
    private var lastP2pBufferProgress: Float = 0f
    private var lastPeerCount: Int = 0
    private var starvationConsecutiveSeconds: Int = 0
    private var continuousPlayTimeMs: Long = 0L
    private val boostedTiersForSession = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var pendingQualityOption: VideoQualityOption? = null
    private var pendingServerOption: ServerSourceOption? = null
    private var currentOriginalLanguage: String? = null
    @Volatile
    private var isUserDebridActiveCached: Boolean = false
    @Volatile
    private var debridStreamsFirstCached: Boolean = true

    private fun isUserDebridActive(): Boolean {
        if (isUserDebridActiveCached) return true
        if (com.netvio.core.debrid.DebridManager.hasActiveDebrid()) return true
        return false
    }

    private suspend fun resolveUserHasDebrid(): Boolean {
        val debridEnabled = preferencesRepository.debridEnabled.firstOrNull() ?: false
        if (!debridEnabled) {
            isUserDebridActiveCached = false
            com.netvio.core.debrid.DebridManager.getInstance().setActiveProviders(emptyList())
            return false
        }
        val providerStr = preferencesRepository.activeDebridProvider.firstOrNull() ?: "NONE"
        val pType = com.netvio.core.debrid.DebridProviderType.fromId(providerStr)
        val key = when (pType) {
            com.netvio.core.debrid.DebridProviderType.REAL_DEBRID -> preferencesRepository.realDebridApiKey.firstOrNull() ?: ""
            com.netvio.core.debrid.DebridProviderType.ALL_DEBRID -> preferencesRepository.allDebridApiKey.firstOrNull() ?: ""
            com.netvio.core.debrid.DebridProviderType.TORBOX -> preferencesRepository.torBoxApiKey.firstOrNull() ?: ""
            com.netvio.core.debrid.DebridProviderType.NONE -> ""
        }
        val active = pType != com.netvio.core.debrid.DebridProviderType.NONE && key.isNotBlank()
        isUserDebridActiveCached = active
        if (active) {
            com.netvio.core.debrid.DebridManager.getInstance().setActiveProviders(
                listOf(com.netvio.core.debrid.DebridManager.ActiveDebridProvider(pType, true))
            )
        } else {
            com.netvio.core.debrid.DebridManager.getInstance().setActiveProviders(emptyList())
        }
        return active
    }

    /**
     * Stream & Quality configuration (Settings > Playback > Streaming &
     * Quality) — the same rules that order the Choose Stream link box.
     * Details Play auto-pick, prime fast-start, auto-upgrade and the
     * sources order all follow this ranking; there is no separate
     * audio/seek scoring for auto-play anymore.
     */
    @Volatile private var streamConfig: BestMatchConfig = BestMatchConfig()

    init {
        // Engine is created lazily on surface attach / first
        // load, so the idle controller never exists.
        // Seed persisted speed / dialogue boost / Night DRC
        // / manual audio language before the first load so
        // the first controller instance already carries them.
        try {
            kotlinx.coroutines.runBlocking {
                val speed = preferencesRepository.playerPlaybackSpeed.first()
                val boost = preferencesRepository.playerDialogueBoostLevel.first()
                val drc = preferencesRepository.playerNightModeDrc.first()
                val manualAudio =
                    preferencesRepository.playerManualAudioLanguage.first()
                // Seed failover + stream config before the
                // first load: the async collectors land too
                // late and the first pick/failover decision
                // would run on defaults.
                val smartFailover =
                    preferencesRepository.smartFailoverEnabled.first()
                streamConfig =
                    preferencesRepository.bestMatchConfig.first()
                pre2xSpeed = speed
                if (manualAudio.isNotBlank() && manualAudio != "auto") {
                    hasManualAudioTrackSelection = true
                    userPreferredAudioLanguage = manualAudio
                }
                _uiState.update {
                    it.copy(
                        playbackSpeed = speed,
                        dialogueBoostLevel = DialogueBoostLevel.entries
                            .getOrElse(boost) { DialogueBoostLevel.OFF },
                        isNightModeDrcEnabled = drc,
                        smartFailoverEnabled = smartFailover
                    )
                }
            }
        } catch (_: Throwable) {
        }
        registerNoisyReceiver()
        observeUserPreferences()
        registerNetworkCallback()
        viewModelScope.launch {
            preferencesRepository.bestMatchConfig.collect { config ->
                streamConfig = config
            }
        }
        viewModelScope.launch {
            com.netvio.data.badges.StreamBadgeManager.getInstance(getApplication())
                .activeRuleset
                .collect { ruleset ->
                    val currentServers = _uiState.value.availableServers
                    if (currentServers.isEmpty()) return@collect
                    val restamped = kotlinx.coroutines.withContext(Dispatchers.Default) {
                        currentServers.map { stampStreamBadges(it, ruleset) }
                    }
                    _uiState.update { state ->
                        val updatedSelected = state.selectedServer?.let { sel ->
                            restamped.firstOrNull { it.id == sel.id } ?: stampStreamBadges(sel, ruleset)
                        }
                        state.copy(
                            availableServers = restamped,
                            selectedServer = updatedSelected,
                        )
                    }
                }
        }
    }

    private fun registerNetworkCallback() {
        try {
            val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    // Debounce: registration + network flaps
                    // fire onAvailable repeatedly; clearing
                    // the failed set each time resurrects
                    // dead sources into the failover pool.
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastNetworkClearMs < 30_000L) return
                    lastNetworkClearMs = nowMs
                    if (failedServerIds.isNotEmpty()) {
                        android.util.Log.i("PlayerViewModel", "Network restored: clearing ${failedServerIds.size} failed server IDs")
                        failedServerIds.clear()
                    }
                }
            }
            cm.registerNetworkCallback(request, callback)
            networkCallback = callback
        } catch (_: Throwable) {
            // Ignore in restricted sandbox or unit test
        }
    }

    private fun unregisterNetworkCallback() {
        try {
            networkCallback?.let { cb ->
                val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.unregisterNetworkCallback(cb)
            }
        } catch (_: Throwable) {}
        networkCallback = null
    }

    private fun observeUserPreferences() {
        viewModelScope.launch {
            preferencesRepository.captionStyleConfig.collect { config ->
                _uiState.update {
                    it.copy(
                        captionStyle = config,
                        subtitleSizeSp = config.safeFontSizeSp,
                        subtitleBackgroundEnabled = config.backgroundEnabled,
                        subtitleColor = config.color,
                        subtitleOutline = config.outlineEnabled
                    )
                }
            }
        }
        viewModelScope.launch {
            preferencesRepository.seekIntervalSeconds.collect { interval ->
                _uiState.update { it.copy(seekIntervalSeconds = interval) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.playerAspectRatio.collect { savedMode ->
                val resolved = AspectRatioMode.entries.firstOrNull { it.name == savedMode }
                    ?: AspectRatioMode.FIT
                _uiState.update { it.copy(aspectRatioMode = resolved) }
                controller?.setAspectMode(aspectModeString(resolved))
            }
        }
        viewModelScope.launch {
            preferencesRepository.defaultQuality.collect { q ->
                userDefaultQuality = q
                _uiState.update { it.copy(preferredQualityLabel = q) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.preferredAudioLanguage.collect { code ->
                if (!hasManualAudioTrackSelection) {
                    userPreferredAudioLanguage = code.takeIf { it != "auto" }
                }
                _uiState.update { it.copy(preferredAudioLanguageCode = code) }
                applyPreferredTrackLanguages()
            }
        }
        viewModelScope.launch {
            preferencesRepository.preferredSubtitleLanguage.collect { code ->
                // Default subtitle language: auto-selected
                // when a specific language is set (off/auto
                // keep subtitles off / stream default).
                userPreferredSubtitleLanguage = code
                maybeAutoSelectDefaultSubtitle()
            }
        }
        viewModelScope.launch {
            preferencesRepository.autoPlayNextEpisode.collect { enabled ->
                isAutoPlayNextEnabled = enabled
                if (!enabled && upNextJob != null) {
                    upNextJob?.cancel()
                    upNextJob = null
                    _uiState.update { it.copy(showUpNextCard = false) }
                }
            }
        }
        viewModelScope.launch {
            preferencesRepository.countdownNextEpisodeSeconds.collect { sec ->
                if (!_uiState.value.showUpNextCard) {
                    _uiState.update { it.copy(upNextCountdownSeconds = sec) }
                }
            }
        }
        viewModelScope.launch {
            preferencesRepository.autoSkipIntro.collect { enabled ->
                isAutoSkipIntroEnabled = enabled
            }
        }
        viewModelScope.launch {
            preferencesRepository.skipIntroDurationSeconds.collect { durSec ->
                _uiState.update { it.copy(skipIntroSeconds = durSec) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.skipOutroDurationSeconds.collect { durSec ->
                _uiState.update { it.copy(skipOutroSeconds = durSec) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.externalSubtitlesEnabled.collect { enabled ->
                isExternalSubtitlesEnabled = enabled
            }
        }
        viewModelScope.launch {
            preferencesRepository.smartFailoverEnabled.collect { enabled ->
                _uiState.update { it.copy(smartFailoverEnabled = enabled) }
            }
        }
        viewModelScope.launch {
            preferencesRepository.backgroundAudioEnabled.collect { enabled ->
                BackgroundPlaybackController.setEnabled(enabled)
                if (!enabled) {
                    backgroundPlaybackActive = false
                }
            }
        }
        viewModelScope.launch {
            preferencesRepository.debridStreamsFirst.collect { enabled ->
                val changed = debridStreamsFirstCached != enabled
                debridStreamsFirstCached = enabled
                if (changed) {
                    val hasDebrid = isUserDebridActive()
                    _uiState.update { state ->
                        if (state.availableServers.size > 1) {
                            state.copy(
                                availableServers = deduplicateAndSortServers(
                                    options = state.availableServers,
                                    hasDebrid = hasDebrid,
                                    debridStreamsFirst = enabled
                                )
                            )
                        } else state
                    }

                }
            }
        }
        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(
                preferencesRepository.debridEnabled,
                preferencesRepository.activeDebridProvider,
                preferencesRepository.realDebridApiKey,
                preferencesRepository.allDebridApiKey,
                preferencesRepository.torBoxApiKey
            ) { debridEnabled, providerStr, rdKey, adKey, tbKey ->
                if (!debridEnabled) {
                    isUserDebridActiveCached = false
                    com.netvio.core.debrid.DebridManager.getInstance().setActiveProviders(emptyList())
                    return@combine
                }
                val pType = com.netvio.core.debrid.DebridProviderType.fromId(providerStr)
                val key = when (pType) {
                    com.netvio.core.debrid.DebridProviderType.REAL_DEBRID -> rdKey
                    com.netvio.core.debrid.DebridProviderType.ALL_DEBRID -> adKey
                    com.netvio.core.debrid.DebridProviderType.TORBOX -> tbKey
                    com.netvio.core.debrid.DebridProviderType.NONE -> ""
                }
                val active = pType != com.netvio.core.debrid.DebridProviderType.NONE && key.isNotBlank()
                isUserDebridActiveCached = active
                if (active) {
                    com.netvio.core.debrid.DebridManager.getInstance().setActiveProviders(
                        listOf(com.netvio.core.debrid.DebridManager.ActiveDebridProvider(pType, true))
                    )
                } else {
                    com.netvio.core.debrid.DebridManager.getInstance().setActiveProviders(emptyList())
                }
            }.collect { }
        }
    }

    // ---- Player wiring -------------------------------------------
    // One live Exo controller for every source, DRM
    // included.


    private fun decoderMode(): VideoDecoderMode = try {
        kotlinx.coroutines.runBlocking {
            // Existing Netvio decoder pref mapping:
            // SOFTWARE (or HW acceleration off with no
            // explicit mode) is SW, else HW.
            val raw = preferencesRepository.playerDecoderMode.first()
            val hw = preferencesRepository.hardwareAccelerationEnabled.first()
            if (VideoDecoderMode.fromPreference(raw, hw) ==
                VideoDecoderMode.SOFTWARE
            ) {
                VideoDecoderMode.SOFTWARE
            } else {
                VideoDecoderMode.HARDWARE
            }
        }
    } catch (_: Throwable) {
        VideoDecoderMode.HARDWARE
    }

    private fun decoderString(mode: VideoDecoderMode): String =
        if (mode == VideoDecoderMode.SOFTWARE) {
            DecoderModes.SW
        } else {
            DecoderModes.HW
        }

    private fun aspectModeString(mode: AspectRatioMode): String = when (mode) {
        AspectRatioMode.FIT -> AspectModes.ORIGINAL
        AspectRatioMode.ZOOM -> AspectModes.FILL
        AspectRatioMode.FIXED_16_9 -> AspectModes.RATIO_16_9
        AspectRatioMode.STRETCH -> AspectModes.STRETCH
    }


    fun onTrimMemory(level: Int) {
        com.netvio.core.logs.NetvioLog.playerEvent(
            "Trim memory level=$level ${memorySnapshot()}"
        )
        if (level >= android.content.ComponentCallbacks2
                .TRIM_MEMORY_RUNNING_LOW
        ) {
            // Poster bitmaps are reloadable; playback is not.
            runCatching {
                coil3.SingletonImageLoader
                    .get(getApplication())
                    .memoryCache?.clear()
            }
        }
        controller?.onTrimMemory(level)
    }

    // Light memory snapshot for the player log: own PSS
    // plus system available memory. Evidence for kill
    // reports instead of guessing.
    private fun memorySnapshot(): String = runCatching {
        val am = getApplication<android.app.Application>()
            .getSystemService(android.app.ActivityManager::class.java)
        val info = android.app.ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        val pssKb = android.os.Debug.getPss()
        "pssMb=${pssKb / 1024} availMb=" +
            "${info.availMem / 1048576} low=${info.lowMemory}"
    }.getOrDefault("pssMb=?")

    @Volatile private var lastMemoryLogMs = 0L

    // Audio focus + becoming-noisy policy lives here, one
    // policy for both engines (they own no focus handling).
    private val audioFocusController by lazy {
        AudioFocusController(
            context = getApplication(),
            isPlaying = { controller?.isPlaying?.value == true },
            onPause = { controller?.pause() },
            onResume = {
                if (playWhenReadyIntent) controller?.play()
            },
            onDuckVolume = { factor ->
                duckVolumeFactor = factor
                applyComposedVolume()
            }
        )
    }
    private var noisyReceiver: android.content.BroadcastReceiver? = null

    // True between an app-stop that kept audio playing in the
    // background and the return to foreground / exit / stop.
    // Lets a next episode that autoplays while backgrounded
    // re-raise the foreground service after the ended one
    // dropped it.
    private var backgroundPlaybackActive = false

    private fun applyComposedVolume() {
        controller?.setVolume(
            (duckVolumeFactor * sleepFadeVolumeFactor)
                .coerceIn(0.0f, 1.0f)
        )
    }

    private fun requestAudioFocus() {
        audioFocusController.requestFocus()
    }

    private fun abandonAudioFocus() {
        audioFocusController.abandonFocus()
    }

    private fun registerBackgroundPlaybackCallbacks() {
        BackgroundPlaybackController.onTogglePlayPause = {
            togglePlayPause()
        }
        BackgroundPlaybackController.onStopPlayback = {
            backgroundPlaybackActive = false
            pause()
        }
        BackgroundPlaybackController.isPlaying = {
            controller?.isPlaying?.value == true
        }
        BackgroundPlaybackController.currentTitle = {
            _uiState.value.mediaTitle.ifBlank { "Netvio" }
        }
        BackgroundPlaybackController.positionMs = {
            controller?.positionMs?.value ?: 0L
        }
        BackgroundPlaybackController.durationMs = {
            controller?.durationMs?.value ?: 0L
        }
    }

    private fun stopBackgroundAudioService() {
        if (BackgroundPlaybackController.isServiceRunning.value) {
            BackgroundPlaybackController.stop(getApplication())
        }
    }

    fun onAppStartedWhileVisible() {
        backgroundPlaybackActive = false
        if (controller?.isPlaying?.value == true) {
            BackgroundPlaybackController.start(getApplication())
        } else {
            BackgroundPlaybackController.refreshNotification(getApplication())
        }
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiver != null) return
        try {
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(
                    context: Context?,
                    intent: android.content.Intent?
                ) {
                    controller?.pause()
                }
            }
            noisyReceiver = receiver
            getApplication<Application>().registerReceiver(
                receiver,
                android.content.IntentFilter(
                    android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY
                )
            )
        } catch (_: Throwable) {}
    }

    private fun unregisterNoisyReceiver() {
        try {
            noisyReceiver?.let {
                getApplication<Application>().unregisterReceiver(it)
            }
        } catch (_: Throwable) {}
        noisyReceiver = null
    }

    fun attachSurface(view: SurfaceView) {
        val previousView = attachedSurface
        attachedSurface = view
        val live = ensureController()
        // Re-attach when the controller OR the SurfaceView
        // instance changed: after activity recreate the
        // remembered view is a new instance and the controller
        // must not stay bound to the dead one.
        if (surfaceAttachedTo !== live || previousView !== view) {
            live.attachSurface(view)
            surfaceAttachedTo = live
        }
    }

    fun detachSurface(view: SurfaceView) {
        if (attachedSurface === view) {
            controller?.detachSurface()
            attachedSurface = null
            surfaceAttachedTo = null
        }
    }

    private var surfaceAttachedTo: MpvPlayerController? = null

    private fun releaseController(old: MpvPlayerController) {
        controllerJobs.forEach { it.cancel() }
        controllerJobs = emptyList()
        if (surfaceAttachedTo === old) {
            runCatching { old.detachSurface() }
            surfaceAttachedTo = null
        }
        runCatching { old.release() }
        if (controller === old) controller = null
        lastPlayerTracks = emptyList()
        _videoSize.value = null
    }

    private fun ensureController(): MpvPlayerController {
        controller?.let { return it }
        // Poster bitmaps are reloadable and can hold tens
        // of MB; shed them before playback starts so the
        // player process peak stays lower.
        runCatching {
            coil3.SingletonImageLoader
                .get(getApplication())
                .memoryCache?.clear()
        }
        // Light footprint during playback: plugin
        // classloaders and catalog page cache shed;
        // source switch reloads providers on demand.
        runCatching {
            com.netvio.core.cs3.Cs3Manager.shedForPlayback()
        }
        val created = MpvPlayerController(getApplication<Application>())
        controller = created
        val mode = decoderMode()
        // Decoder mode before any load: Exo SW is
        // session-scoped and must be set first.
        created.setDecoderMode(decoderString(mode))
        created.setAspectMode(aspectModeString(_uiState.value.aspectRatioMode))
        created.setSpeed(_uiState.value.playbackSpeed.coerceIn(0.25f, 3.0f))
        // Settings wiring, before any load: buffer size
        // and audio passthrough are construction-time,
        // dialogue boost / Night DRC
        // carry the current in-player toggle state onto
        // the new controller instance.
        try {
            kotlinx.coroutines.runBlocking {
                created.setBufferSizeMb(
                    preferencesRepository.playbackBufferSizeMb.first()
                )
                created.setAudioPassthrough(
                    preferencesRepository.audioPassthroughEnabled.first()
                )
            }
        } catch (_: Throwable) {
        }
        created.setAudioDsp(
            _uiState.value.dialogueBoostLevel.ordinal,
            _uiState.value.isNightModeDrcEnabled
        )
        applySubtitleDelayToController(created)
        _uiState.update {
            it.copy(
                videoDecoderMode = mode,
                activeVideoDecoderName = null,
                activeAudioDecoderName = null,
                playerInstanceVersion = it.playerInstanceVersion + 1
            )
        }
        collectController(created)
        attachedSurface?.let { surface ->
            created.attachSurface(surface)
            surfaceAttachedTo = created
        }
        // A fresh controller starts at full volume; carry a
        // live duck/fade across the switch.
        if (duckVolumeFactor != 1.0f ||
            sleepFadeVolumeFactor != 1.0f
        ) {
            applyComposedVolume()
        }
        startPositionTicker()
        return created
    }

    private fun collectController(live: MpvPlayerController) {
        controllerJobs.forEach { it.cancel() }
        var wasPlaying = false
        controllerJobs = listOf(
            viewModelScope.launch {
                live.isPlaying.collect { playing ->
                    if (controller !== live) return@collect
                    _uiState.update { it.copy(isPlaying = playing) }
                    if (!playing && !playWhenReadyIntent &&
                        upNextJob != null &&
                        live.playbackState.value !=
                        PlayerPlaybackState.ENDED
                    ) {
                        // Pause cancels the Up Next countdown;
                        // it re-arms from the ticker on resume
                        // if still inside the window.
                        cancelUpNextCountdown()
                    }
                    if (playing && !wasPlaying) {
                        requestAudioFocus()
                        BackgroundPlaybackController.start(
                            getApplication(),
                            background = backgroundPlaybackActive
                        )
                        resetAutoHideTimer()
                        playbackSyncCoordinator.onPlaybackResumed()
                        val pos = live.positionMs.value
                        val dur = live.durationMs.value
                            .takeIf { it > 0L } ?: _uiState.value.durationMs
                        val pct = if (dur > 0L) {
                            (pos.toFloat() / dur.toFloat()) * 100f
                        } else {
                            0f
                        }
                        if (resumeGuard.canTriggerScrobble("start")) {
                            persistenceScope.launch {
                                dispatchScrobble("start", pct, forceAction = false)
                            }
                        }
                    } else if (!playing && wasPlaying) {
                        BackgroundPlaybackController.refreshNotification(getApplication())
                        if (!suppressPauseSave) {
                        savePlaybackProgress(
                            notifyCloud = false,
                            triggerScrobble = true,
                            scrobbleAction = "pause",
                            isExplicitUserSave = true
                        )
                        if (resumeGuard.phase == ResumeGuardPhase.LANDED) {
                            playbackSyncCoordinator.onPlaybackPaused()
                        }
                        }
                    }
                    wasPlaying = playing
                }
            },
            viewModelScope.launch {
                live.activeDecoderName.collect { name ->
                    if (controller !== live) return@collect
                    _uiState.update {
                        it.copy(activeVideoDecoderName = name)
                    }
                }
            },
            viewModelScope.launch {
                live.isBuffering.collect { buffering ->
                    if (controller !== live) return@collect
                    if (buffering && awaitingReadySettle) {
                        readySettleElapsedMs = 0L
                        resumeGuard.onSeekCommitted()
                    }
                    _uiState.update {
                        it.copy(
                            isBuffering = buffering &&
                                playWhenReadyIntent
                        )
                    }
                }
            },
            viewModelScope.launch {
                live.playbackState.collect { state ->
                    if (controller !== live) return@collect
                    when (state) {
                        PlayerPlaybackState.READY -> onControllerReady(live)
                        PlayerPlaybackState.LOADING ->
                            _uiState.update {
                                it.copy(
                                    isBuffering = playWhenReadyIntent
                                )
                            }
                        PlayerPlaybackState.IDLE ->
                            _uiState.update { it.copy(isBuffering = false) }
                        PlayerPlaybackState.ENDED -> {
                            stopBackgroundAudioService()
                            _uiState.update {
                                it.copy(isBuffering = false, isPlaying = false)
                            }
                        }
                        PlayerPlaybackState.ERROR -> Unit
                    }
                }
            },
            viewModelScope.launch {
                live.durationMs.collect { duration ->
                    if (controller !== live) return@collect
                    if (duration > 0L && !isCurrentLiveStream &&
                        !_uiState.value.isLiveStream
                    ) {
                        _uiState.update {
                            if (it.durationMs == duration) {
                                it
                            } else {
                                it.copy(durationMs = duration)
                            }
                        }
                    }
                }
            },
            viewModelScope.launch {
                live.tracks.collect { tracks ->
                    if (controller !== live) return@collect
                    lastPlayerTracks = tracks
                    if (tracks.isNotEmpty()) {
                        extractEngineTracks(tracks)
                    }
                }
            },
            viewModelScope.launch {
                live.cues.collect { cues ->
                    if (controller !== live) return@collect
                    // External sidecar cues parsed by the
                    // caption studio win (offset support);
                    // controller cues feed embedded tracks.
                    if (activeSubtitleCues.isNotEmpty()) return@collect
                    if (_uiState.value.selectedSubtitle.id == "off") {
                        if (_currentSubtitleText.value != null) {
                            _currentSubtitleText.value = null
                            _currentSubtitleCue.value = null
                        }
                        return@collect
                    }
                    val rawText = cues.joinToString("\n") { it.text }.trim()
                    val sanitized = if (rawText.isNotBlank()) {
                        SubtitleParser.sanitizeSubtitleText(
                            rawText
                                .replace(Regex("<[^>]*>"), "")
                                .replace(Regex("\\{[^}]*\\}"), "")
                        )
                    } else {
                        null
                    }
                    val clean = sanitized?.takeIf { it.isNotBlank() }
                    if (_currentSubtitleText.value != clean) {
                        _currentSubtitleText.value = clean
                        _currentSubtitleCue.value = clean?.let { text ->
                            SubtitleCue(
                                startMs = cues.firstOrNull()?.startMs
                                    ?.takeIf { it >= 0L } ?: 0L,
                                endMs = cues.firstOrNull()?.endMs
                                    ?.takeIf { it >= 0L } ?: 0L,
                                text = text
                            )
                        }
                    }
                }
            },
            viewModelScope.launch {
                // Coalesce: size reports can arrive as
                // separate events, so a source switch briefly
                // published a mixed old/new aspect and the
                // surface resized twice (zoom glitch). Publish
                // only the settled size; null (new load) is
                // immediate.
                var pendingSizeJob: Job? = null
                live.videoSize.collect { size ->
                    if (controller !== live) return@collect
                    pendingSizeJob?.cancel()
                    if (size == null) {
                        _videoSize.value = null
                    } else {
                        pendingSizeJob = viewModelScope.launch {
                            delay(60L)
                            if (controller === live) {
                                _videoSize.value = size
                                updateMediaFormatInfo()
                            }
                        }
                    }
                }
            },
            viewModelScope.launch {
                live.events.collect { event ->
                    if (controller !== live) return@collect
                    when (event) {
                        PlayerEvent.Ready -> Unit
                        PlayerEvent.FirstFrame -> {
                            videoFrameRendered = true
                            _uiState.update {
                                it.copy(userError = null, errorMessage = null)
                            }
                            updateMediaFormatInfo()
                        }
                        PlayerEvent.Ended -> onEngineEnded()
                        is PlayerEvent.Error ->
                            onEngineError(event.message, event.httpCode)
                    }
                }
            }
        )
    }

    private fun onControllerReady(live: MpvPlayerController) {
        starvationConsecutiveSeconds = 0
        val duration = live.durationMs.value.takeIf { it > 0L }
            ?: _uiState.value.durationMs
        val isLiveOrOffline = activePlaybackIsOffline ||
            _uiState.value.isOfflinePlayback ||
            currentType == MediaType.LIVE_TV || isCurrentLiveStream ||
            _uiState.value.isLiveStream

        // Classify duration BEFORE any deferred seek so bogus
        // notice/short clips never mark complete or auto-advance.
        val clipClass = if (_uiState.value.mediaType in listOf(
                MediaType.MOVIE, MediaType.TV_SERIES, MediaType.ANIME
            )
        ) {
            resumeGuard.classifyActiveDuration(
                duration,
                isLiveOrOffline = isLiveOrOffline
            )
        } else {
            ClipDurationClass.NORMAL
        }

        if (clipClass == ClipDurationClass.BOGUS_SHORT) {
            val badServer = _uiState.value.selectedServer
            if (badServer != null && badServer.id !in failedServerIds) {
                failedServerIds.add(badServer.id)
            }
            val remaining = _uiState.value.availableServers
                .filter { it.id !in failedServerIds && !it.isCloudStream }
            if (remaining.isNotEmpty() &&
                _uiState.value.smartFailoverEnabled
            ) {
                val nextServer = remaining.first()
                showToast(
                    "Short/notice clip detected (${duration / 1000}s). " +
                        "Switching to ${nextServer.serverName}..."
                )
                selectServer(nextServer, isUserExplicit = false, respectExplicitPick = true)
                return
            } else {
                showToast(
                    "Warning: this source is only ${duration / 1000}s " +
                        "- saved progress is protected."
                )
            }
        } else if (clipClass == ClipDurationClass.PLAUSIBLE_SHORTER_CUT &&
            !shorterCutNoticeShown
        ) {
            shorterCutNoticeShown = true
            showToast("Different cut length detected - adjusting resume safely.")
        }

        // Carried position at/past this cut's end (the new
        // source is shorter than the one the position came
        // from): seek back to the safe tail instead of
        // sitting at the end, where ENDED would mark the
        // title complete / auto-advance. Exact carry is
        // kept whenever the target is inside the duration.
        val resumeTarget = resumeGuard.activeSeekTargetMs
        if (clipClass != ClipDurationClass.BOGUS_SHORT &&
            !isLiveOrOffline &&
            duration > 35_000L &&
            resumeTarget != null &&
            resumeTarget >= duration - 1_000L &&
            (resumeGuard.phase == ResumeGuardPhase.SEEKING_RESUME ||
                resumeGuard.phase == ResumeGuardPhase.SEEKING_USER)
        ) {
            val clamped = resumeGuard.clampTargetForDuration(
                resumeTarget, duration
            )
            resumeGuard.prepareSourceSwitch(clamped)
            readySettleElapsedMs = 0L
            awaitingReadySettle = true
            resumeGuard.onSeekDispatched()
            armSeekHold(
                clamped,
                live.positionMs.value.coerceAtLeast(0L)
            )
            live.seekTo(clamped)
            if (!shorterCutNoticeShown) {
                shorterCutNoticeShown = true
                showToast(
                    "Different cut length detected - adjusting resume safely."
                )
            }
            _uiState.update {
                it.copy(
                    isLoading = false,
                    isBuffering = playWhenReadyIntent,
                    currentPositionMs = clamped,
                    durationMs = duration
                )
            }
            updatePlaybackProgressState(
                positionMs = clamped,
                durationMs = duration
            )
            return
        }

        val deferredSeek = pendingDeferredSeekMs
        if (deferredSeek != null && deferredSeek > 0L) {
            pendingDeferredSeekMs = null
            val safeSeek = if (duration > 0L) {
                resumeGuard.clampTargetForDuration(deferredSeek, duration)
            } else {
                deferredSeek
            }
            readySettleElapsedMs = 0L
            awaitingReadySettle = true
            resumeGuard.onSeekDispatched()
            live.seekTo(safeSeek)
            _uiState.update {
                it.copy(
                    isBuffering = playWhenReadyIntent,
                    currentPositionMs = safeSeek,
                    durationMs = if (duration > 0L) duration else it.durationMs
                )
            }
            return
        }

        if (resumeGuard.phase == ResumeGuardPhase.SEEKING_RESUME ||
            resumeGuard.phase == ResumeGuardPhase.SEEKING_USER
        ) {
            awaitingReadySettle = true
        }

        _uiState.update {
            it.copy(
                isLoading = false,
                isBuffering = false,
                durationMs = if (isCurrentLiveStream || it.isLiveStream) {
                    0L
                } else {
                    duration
                },
                isPlaying = live.isPlaying.value,
                userError = null,
                errorMessage = null
            )
        }
        probeAllPendingServers()
        updateMediaFormatInfo()
        resetAutoHideTimer()
    }

    private fun onEngineEnded() {
        com.netvio.core.logs.NetvioLog.playerEvent(
            "Engine ended pos=${controller?.positionMs?.value} " +
                "dur=${controller?.durationMs?.value}"
        )
        stopBackgroundAudioService()
        _uiState.update { it.copy(isBuffering = false, isPlaying = false) }
        val isOfflineEnded = activePlaybackIsOffline ||
            _uiState.value.isOfflinePlayback
        val isLiveOrOfflineEnded = isOfflineEnded ||
            currentType == MediaType.LIVE_TV || isCurrentLiveStream ||
            _uiState.value.isLiveStream
        val endedDuration = controller?.durationMs?.value
            ?.takeIf { it > 0L } ?: _uiState.value.durationMs
        val endedClipClass = if (_uiState.value.mediaType in listOf(
                MediaType.MOVIE, MediaType.TV_SERIES, MediaType.ANIME
            )
        ) {
            resumeGuard.classifyOnEnded(
                endedDuration,
                isLiveOrOffline = isLiveOrOfflineEnded
            )
        } else {
            resumeGuard.clipClass
        }
        if (endedClipClass == ClipDurationClass.BOGUS_SHORT) {
            val badServer = _uiState.value.selectedServer
            if (badServer != null) failedServerIds.add(badServer.id)
            val remaining = if (!isOfflineEnded) {
                _uiState.value.availableServers
                    .filter { it.id !in failedServerIds && !it.isCloudStream }
            } else {
                emptyList()
            }
            if (remaining.isNotEmpty() &&
                _uiState.value.smartFailoverEnabled
            ) {
                val nextServer = remaining.first()
                showToast("Notice/short clip ended — trying ${nextServer.serverName}...")
                selectServer(
                    nextServer, isUserExplicit = false,
                    respectExplicitPick = true
                )
            } else {
                showToast(
                    "Warning: this source ended early — saved progress is protected.",
                    durationMs = 4000L
                )
            }
            return
        }
        // ENDED before the resume seek could land because
        // the carried position is at/past this shorter
        // cut's end: reload the SAME source at the safe
        // tail and play from there. This is not a dead
        // source (no failover, no error screen, no
        // complete/next), and the clamped target is inside
        // the duration, so a second ENDED falls through to
        // the ended-early handling below instead of looping.
        val endedResumeTarget = resumeGuard.activeSeekTargetMs
        if (!isLiveOrOfflineEnded &&
            endedDuration > 35_000L &&
            endedResumeTarget != null &&
            endedResumeTarget >= endedDuration - 1_000L &&
            (resumeGuard.phase == ResumeGuardPhase.SEEKING_RESUME ||
                resumeGuard.phase == ResumeGuardPhase.SEEKING_USER)
        ) {
            val reloadSource = activePlaybackSource
                ?: _uiState.value.selectedServer?.streamSource
            if (reloadSource != null) {
                val clamped = resumeGuard.clampTargetForDuration(
                    endedResumeTarget, endedDuration
                )
                resumeGuard.prepareSourceSwitch(clamped)
                if (!shorterCutNoticeShown) {
                    shorterCutNoticeShown = true
                    showToast(
                        "Different cut length detected - adjusting resume safely."
                    )
                }
                playStreamSourceInternal(
                    source = reloadSource,
                    subtitles = activePlaybackSubtitles,
                    seekToPosition = clamped.takeIf { it > 0L },
                    isOffline = activePlaybackIsOffline
                )
                return
            }
        }
        if (!isOfflineEnded &&
            resumeGuard.phase != ResumeGuardPhase.LANDED
        ) {
            val badServer = _uiState.value.selectedServer
            if (badServer != null) failedServerIds.add(badServer.id)
            val remaining = _uiState.value.availableServers
                .filter { it.id !in failedServerIds && !it.isCloudStream }
            if (remaining.isNotEmpty() &&
                _uiState.value.smartFailoverEnabled
            ) {
                val nextServer = remaining.first()
                showToast("Stream ended early — trying ${nextServer.serverName}...")
                selectServer(
                    nextServer, isUserExplicit = false,
                    respectExplicitPick = true
                )
            } else {
                showToast(
                    "Playback ended before resume position — saved progress is protected.",
                    durationMs = 4000L
                )
            }
            return
        }
        // Truncated stream: ENDED far before the expected
        // duration while LANDED is a dead source, not a
        // finished title -- fail over (smart ON only)
        // instead of marking complete / auto-advancing.
        val endedPosMs = controller?.positionMs?.value
            ?.takeIf { it > 0L } ?: _uiState.value.currentPositionMs
        val expectedEndMs = maxOf(
            endedDuration, resumeGuard.expectedDurationMs
        )
        if (!isLiveOrOfflineEnded && expectedEndMs > 60_000L &&
            endedPosMs in 1L until (expectedEndMs - 15_000L)
        ) {
            val badServer = _uiState.value.selectedServer
            if (badServer != null) failedServerIds.add(badServer.id)
            val remaining = _uiState.value.availableServers
                .filter { it.id !in failedServerIds && !it.isCloudStream }
            if (remaining.isNotEmpty() &&
                _uiState.value.smartFailoverEnabled
            ) {
                val nextServer = remaining.first()
                showToast("Stream ended early — trying ${nextServer.serverName}...")
                selectServer(
                    nextServer, isUserExplicit = false,
                    respectExplicitPick = true
                )
            } else {
                showToast(
                    "Stream ended early — saved progress is protected.",
                    durationMs = 4000L
                )
                _uiState.update {
                    it.copy(
                        isLoading = false, isBuffering = false,
                        userError =
                            com.netvio.ui.util.UserError.SourceUnavailable,
                        errorMessage = null
                    )
                }
            }
            return
        }
        if (resumeGuard.canTriggerUpNextOrAutoAdvance()) {
            val endSaveJob = savePlaybackProgress(
                notifyCloud = false,
                triggerScrobble = true,
                scrobbleAction = "stop"
            )
            playbackSyncCoordinator.onPlaybackEndedOrExited(endSaveJob)
            if (_uiState.value.selectedSleepTimer == SleepTimerOption.END_OF_EPISODE) {
                _uiState.update { it.copy(selectedSleepTimer = SleepTimerOption.OFF) }
                showToast("Bedtime sleep timer: paused at end of episode")
            } else if (isAutoPlayNextEnabled &&
                !isUpNextDismissed &&
                _uiState.value.hasNextEpisode
            ) {
                // A dismissed Up Next card means no autoplay
                // at the end either.
                cancelUpNextCountdown()
                playNextEpisode()
            } else {
                cancelUpNextCountdown()
            }
        } else if (resumeGuard.phase != ResumeGuardPhase.LANDED) {
            showToast(
                "Playback ended before resume position — saved progress is protected.",
                durationMs = 4000L
            )
        }
    }

    private fun onEngineError(message: String, httpCode: Int) {
        android.util.Log.e(
            "PlayerViewModel",
            "Engine error (http=$httpCode): $message"
        )
        val lower = message.lowercase()
        val currentServer = _uiState.value.selectedServer

        // Unrecognized container on an AUTO source: probe /
        // promote to HLS or DASH once and retry (the promoted
        // container stops a second pass through here).
        val isUnrecognizedFormat =
            lower.contains("none of the available extractors") ||
                lower.contains("unrecognizedinputformat") ||
                lower.contains("unrecognized input format") ||
                lower.contains("parsing_container_unsupported")
        if (isUnrecognizedFormat && currentServer != null) {
            val src = currentServer.streamSource
            val isAutoOrUnpromoted =
                src.container == com.netvio.core.model.StreamContainer.AUTO ||
                    (!src.isM3u8 &&
                        src.container != com.netvio.core.model.StreamContainer.HLS &&
                        src.container != com.netvio.core.model.StreamContainer.DASH)
            if (isAutoOrUnpromoted) {
                val probeText = src.manifestContent?.trim() ?: ""
                val promotedContainer = when {
                    probeText.contains("<MPD", ignoreCase = true) ||
                        isDashStream(src.url, src.container) ->
                        com.netvio.core.model.StreamContainer.DASH
                    probeText.contains("#EXTM3U", ignoreCase = true) ||
                        looksLikeHlsUrl(src.url, src.headers, src.responseHeaders) ->
                        com.netvio.core.model.StreamContainer.HLS
                    else -> com.netvio.core.model.StreamContainer.AUTO
                }
                if (promotedContainer !=
                    com.netvio.core.model.StreamContainer.AUTO
                ) {
                    android.util.Log.i(
                        "PlayerViewModel",
                        "Unrecognized input format on AUTO stream. " +
                            "Self-healing promotion to $promotedContainer..."
                    )
                    val updatedSource = src.copy(
                        container = promotedContainer,
                        isM3u8 = promotedContainer ==
                            com.netvio.core.model.StreamContainer.HLS
                    )
                    _uiState.update {
                        it.copy(
                            selectedServer = currentServer.copy(
                                streamSource = updatedSource
                            )
                        )
                    }
                    playStreamSource(
                        updatedSource,
                        streamResult?.subtitles ?: emptyList(),
                        seekToPosition = resolveResumePositionForSwitch()
                    )
                    return
                }
                if (probeText.isBlank() &&
                    (src.url.startsWith("http://", ignoreCase = true) ||
                        src.url.startsWith("https://", ignoreCase = true))
                ) {
                    val probeToken = loadToken
                    val probeServerId = currentServer.id
                    viewModelScope.launch(Dispatchers.IO) {
                        var probedContainer =
                            com.netvio.core.model.StreamContainer.AUTO
                        try {
                            val (cleanProbeUrl, inlineHeaders) =
                                com.netvio.core.network.PlayerPlaybackNetworking
                                    .extractUrlAndInlineHeaders(src.url, src.headers)
                            val req = okhttp3.Request.Builder()
                                .url(cleanProbeUrl.substringBefore('#'))
                                .header("Range", "bytes=0-511")
                                .apply {
                                    (src.headers + inlineHeaders)
                                        .forEach { (k, v) -> header(k, v) }
                                }
                                .build()
                            com.netvio.core.network.PlayerPlaybackNetworking
                                .playbackHttpClient.newCall(req).execute()
                                .use { resp ->
                                    val ct = resp.header("Content-Type")
                                        ?.lowercase() ?: ""
                                    val peek = resp.peekBody(512).string()
                                    if (peek.contains("<MPD", ignoreCase = true) ||
                                        ct.contains("dash") || ct.contains("mpd")
                                    ) {
                                        probedContainer =
                                            com.netvio.core.model.StreamContainer.DASH
                                    } else if (
                                        peek.contains("#EXTM3U", ignoreCase = true) ||
                                        ct.contains("mpegurl") ||
                                        ct.contains("m3u8")
                                    ) {
                                        probedContainer =
                                            com.netvio.core.model.StreamContainer.HLS
                                    }
                                }
                        } catch (_: Throwable) {}
                        withContext(Dispatchers.Main) {
                            // User switched server/episode while probing:
                            // acting on the stale source would hijack the
                            // new playback (or failover away from it).
                            if (loadToken != probeToken ||
                                _uiState.value.selectedServer?.id != probeServerId
                            ) {
                                return@withContext
                            }
                            if (probedContainer ==
                                com.netvio.core.model.StreamContainer.AUTO
                            ) {
                                fallbackToNextServer(
                                    currentServer, message, httpCode
                                )
                                return@withContext
                            }
                            android.util.Log.i(
                                "PlayerViewModel",
                                "Probed AUTO stream format: " +
                                    "$probedContainer. Retrying playback..."
                            )
                            val updatedSource = src.copy(
                                container = probedContainer,
                                isM3u8 = probedContainer ==
                                    com.netvio.core.model.StreamContainer.HLS
                            )
                            _uiState.update {
                                it.copy(
                                    selectedServer = currentServer.copy(
                                        streamSource = updatedSource
                                    )
                                )
                            }
                            playStreamSource(
                                updatedSource,
                                streamResult?.subtitles ?: emptyList(),
                                seekToPosition = resolveResumePositionForSwitch()
                            )
                        }
                    }
                    return
                }
            }
        }

        // Audio renderer/codec failure: mark the selected
        // track failed, switch to a compatible audio track;
        // else one SW (FFmpeg on Exo) decoder retry; else the
        // upstream muted-playback warning + next server (the
        // controller contract has no disable-audio call).
        val looksExplicitlyVideo = lower.contains("mediacodecvideorenderer") ||
            lower.contains("video/")
        val looksAudioCause = lower.contains("mediacodecaudiorenderer") ||
            lower.contains("audiorenderer") ||
            lower.contains("audiotrack") ||
            lower.contains("audio/") ||
            lower.contains("audio_track")
        if (!looksExplicitlyVideo && looksAudioCause) {
            _uiState.value.availableAudioTracks
                .filter { it.isSelected && !it.isAuto }
                .forEach { failedAudioTrackIds.add(it.id) }
            val selectedTrack = _uiState.value.selectedAudioTrack
            if (!selectedTrack.isAuto && selectedTrack.id.isNotBlank()) {
                failedAudioTrackIds.add(selectedTrack.id)
            }
            val fallbackAudio = _uiState.value.availableAudioTracks
                .firstOrNull { opt ->
                    opt.id !in failedAudioTrackIds && !opt.isSelected &&
                        !opt.isAuto && opt.engineTrackId != null
                }
            if (fallbackAudio != null) {
                showToast(
                    "Switching to compatible audio track: " +
                        "${fallbackAudio.displayName}..."
                )
                selectAudioTrack(fallbackAudio, isUserExplicit = false)
                if (playWhenReadyIntent) controller?.play()
                return
            }
            if (!attemptedFfmpegAudioFallbackForCurrentSource &&
                _uiState.value.videoDecoderMode != VideoDecoderMode.SOFTWARE &&
                activePlaybackSource != null
            ) {
                attemptedFfmpegAudioFallbackForCurrentSource = true
                showToast("Audio codec unsupported — retrying with FFmpeg decoder...")
                switchDecoderRuntime(
                    mode = VideoDecoderMode.SOFTWARE,
                    persistPreference = false,
                    resumePositionMs = resolveResumePositionForSwitch()
                )
                return
            }
            showToast(
                "Audio format unsupported on this device — playing muted. " +
                    "Try another source or Audio Decoder in Settings.",
                durationMs = 5000L
            )
            fallbackToNextServer(currentServer, message, httpCode)
            return
        }

        // Subtitle track failure: drop subtitles, keep playing.
        if (lower.contains("subtitle") || lower.contains("subrip") ||
            lower.contains("webvtt") || lower.contains("textrenderer")
        ) {
            controller?.disableSubtitles()
            _uiState.update { it.copy(selectedSubtitle = SubtitleOption("off", "Off")) }
            showToast("Subtitle parsing error. Disabling subtitle track.")
            if (playWhenReadyIntent) controller?.play()
            return
        }

        // HTTP 401/403 token auto-refresh via RefreshableSource.
        val isHttpAuthError = httpCode == 401 || httpCode == 403 ||
            lower.contains("401") || lower.contains("403")
        val refreshable = activeRefreshableSource
        if (isHttpAuthError && refreshable != null && currentServer != null &&
            !failedServerIds.contains(currentServer.id + "_refreshed")
        ) {
            failedServerIds.add(currentServer.id + "_refreshed")
            val staleUrl = currentServer.streamSource.url
            val refreshToken = loadToken
            val refreshServerId = currentServer.id
            viewModelScope.launch(Dispatchers.IO) {
                val refreshedUrl = refreshable.refreshOnExpiredToken(staleUrl)
                if (!refreshedUrl.isNullOrBlank() && refreshedUrl != staleUrl) {
                    withContext(Dispatchers.Main) {
                        // Stale callback: user already switched
                        // source/title while refreshing.
                        if (loadToken != refreshToken ||
                            _uiState.value.selectedServer?.id !=
                            refreshServerId
                        ) {
                            return@withContext
                        }
                        showToast("Token refreshed. Resuming playback...")
                        val updatedSource = currentServer.streamSource.copy(
                            url = refreshedUrl,
                            headers = refreshable.currentHeaders
                        )
                        val updatedServer = currentServer.copy(
                            streamSource = updatedSource
                        )
                        _uiState.update { it.copy(selectedServer = updatedServer) }
                        playStreamSource(
                            updatedSource,
                            streamResult?.subtitles ?: emptyList(),
                            seekToPosition = resolveResumePositionForSwitch()
                        )
                    }
                    return@launch
                } else {
                    withContext(Dispatchers.Main) {
                        if (loadToken == refreshToken &&
                            _uiState.value.selectedServer?.id ==
                            refreshServerId
                        ) {
                            fallbackToNextServer(
                                currentServer, message, httpCode
                            )
                        }
                    }
                }
            }
            return
        }

        // Decoder failure: one live switch to SW decoding.
        val looksDecoder = lower.contains("decoder") ||
            lower.contains("mediacodec") || lower.contains("codec") ||
            lower.contains("hwdec") || lower.contains("no_exceeds_capabilities")
        if (looksDecoder && !attemptedSoftwareFallbackForCurrentSource &&
            _uiState.value.videoDecoderMode != VideoDecoderMode.SOFTWARE &&
            activePlaybackSource != null
        ) {
            attemptedSoftwareFallbackForCurrentSource = true
            val resumePos = resolveResumePositionForSwitch()
            showToast("Hardware decoder failed - switching to Software (SW)...")
            switchDecoderRuntime(
                mode = VideoDecoderMode.SOFTWARE,
                persistPreference = false,
                resumePositionMs = resumePos
            )
            return
        }

        // Option C one-shot compatibility downgrade: a remote
        // progressive source that explicitly refuses seeking
        // (405/501, mid-stream out-of-range, non-transient seek
        // parser failure) is marked non-seekable cloud once and
        // reloaded at the seek target on the same controller
        // (direct-seek or fail once more into normal
        // failover). Transient drops / past-EOF 416
        // never poison a healthy server.
        val isSeekingPhase =
            resumeGuard.phase == ResumeGuardPhase.SEEKING_USER ||
                resumeGuard.phase == ResumeGuardPhase.SEEKING_RESUME
        val activeSrcForDowngrade = currentServer?.streamSource
            ?: activePlaybackSource
        val seekTargetForDowngrade = (if (isSeekingPhase) {
            resumeGuard.activeSeekTargetMs?.takeIf { it > 0L }
        } else {
            null
        }) ?: pendingDeferredSeekMs?.takeIf { it > 0L }
            ?: pendingSeekTargetMs?.takeIf { it > 0L }
        val isTransientCause = lower.contains("eof") ||
            lower.contains("socket") || lower.contains("timeout") ||
            lower.contains("timed out") ||
            lower.contains("connection reset") ||
            lower.contains("unknownhost") ||
            lower.contains("connectexception") ||
            lower.contains("interruptedio")
        val isSeekRefusal = isOptionCSeekDowngradeTrigger(
            errorCode = when {
                httpCode == 405 || httpCode == 501 || httpCode == 416 ->
                    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
                lower.contains("read position out of range") ||
                    lower.contains("out of range") ->
                    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
                lower.contains("parsing_container_malformed") ||
                    lower.contains("parser") ->
                    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
                else -> PlaybackException.ERROR_CODE_UNSPECIFIED
            },
            httpErrorCode = httpCode.takeIf { it > 0 },
            isSeekingPhase = isSeekingPhase,
            isParserException = lower.contains("parser"),
            isTransientNetworkCause = isTransientCause,
            seekTargetMs = seekTargetForDowngrade
                ?: _uiState.value.currentPositionMs.takeIf { it > 0L },
            durationMs = _uiState.value.durationMs
        )
        val downgradeUrlLower = activeSrcForDowngrade?.url
            ?.trim()?.lowercase().orEmpty()
        val isRemoteProgressiveForDowngrade =
            activeSrcForDowngrade != null &&
                (downgradeUrlLower.startsWith("http://") ||
                    downgradeUrlLower.startsWith("https://")) &&
                !downgradeUrlLower.contains("://127.0.0.1") &&
                !downgradeUrlLower.contains("://localhost") &&
                !downgradeUrlLower.contains("://[::1]") &&
                !activeSrcForDowngrade.isM3u8 &&
                !looksLikeHlsUrl(
                    activeSrcForDowngrade.url,
                    activeSrcForDowngrade.headers,
                    activeSrcForDowngrade.responseHeaders
                ) &&
                !isDashStream(
                    activeSrcForDowngrade.url,
                    activeSrcForDowngrade.container
                ) &&
                activeSrcForDowngrade.container !=
                    com.netvio.core.model.StreamContainer.P2P &&
                activeSrcForDowngrade.container !=
                    com.netvio.core.model.StreamContainer.TS
        if (isSeekRefusal &&
            !downgradedToCompatibilityModeForCurrentSource &&
            !_uiState.value.isOfflinePlayback &&
            !isCurrentLiveStream &&
            currentServer != null &&
            !currentServer.isTorrent &&
            isRemoteProgressiveForDowngrade
        ) {
            downgradedToCompatibilityModeForCurrentSource = true
            val src = currentServer.streamSource
            recordProbedSeekability(
                src.url, SeekabilityStatus.NON_SEEKABLE_CLOUD
            )
            _uiState.update { state ->
                val updatedServers = state.availableServers.map { srv ->
                    if (srv.id == currentServer.id) {
                        srv.copy(isCloudStream = true)
                    } else {
                        srv
                    }
                }
                val updatedSelected =
                    if (state.selectedServer?.id == currentServer.id) {
                        state.selectedServer.copy(isCloudStream = true)
                    } else {
                        state.selectedServer
                    }
                state.copy(
                    availableServers = updatedServers,
                    selectedServer = updatedSelected,
                    onlyCloudStreamsFound = updatedServers.isNotEmpty() &&
                        updatedServers.none { !it.isCloudStream }
                )
            }
            val targetPos = seekTargetForDowngrade
                ?: resolveResumePositionForSwitch()
            android.util.Log.w(
                "PlayerViewModel",
                "Option C compatibility downgrade: " +
                    "${currentServer.serverName} refused seeking " +
                    "(http=$httpCode); reloading once at ${targetPos}ms"
            )
            showToast(
                "Server blocked seeking — switched to compatibility mode.",
                durationMs = 4000L
            )
            if (isSeekingPhase) {
                readySettleElapsedMs = 0L
                awaitingReadySettle = true
                resumeGuard.onSeekDispatched()
            }
            playStreamSourceInternal(
                source = src,
                subtitles = activePlaybackSubtitles,
                seekToPosition = targetPos.takeIf { it > 0L },
                isOffline = false
            )
            return
        }

        // Transient IO: reload the same source at the resume
        // position, up to 3 times.
        val isTransientIo = lower.contains("eof") ||
            lower.contains("socket") || lower.contains("timeout") ||
            lower.contains("timed out") || lower.contains("connection reset") ||
            lower.contains("network")
        val perSourceRetries = currentServer?.let {
            transientRetriesByServer[it.id] ?: 0
        } ?: 0
        if (isTransientIo && currentServer != null &&
            transientIoRetryCount < 3 && perSourceRetries < 3
        ) {
            transientIoRetryCount++
            transientRetriesByServer[currentServer.id] =
                perSourceRetries + 1
            val activeSeekTarget = when (resumeGuard.phase) {
                ResumeGuardPhase.SEEKING_USER,
                ResumeGuardPhase.SEEKING_RESUME ->
                    resumeGuard.activeSeekTargetMs?.takeIf { it > 0L }
                else -> null
            }
            val resumePos = activeSeekTarget
                ?: pendingDeferredSeekMs?.takeIf { it > 0L }
                ?: pendingSeekTargetMs?.takeIf { it > 0L }
                ?: resolveResumePositionForSwitch()
            val source = activePlaybackSource ?: currentServer.streamSource
            val serverIdAtError = currentServer.id
            android.util.Log.i(
                "PlayerViewModel",
                "Transient IO error ($transientIoRetryCount/3) on " +
                    "${currentServer.serverName}. Reloading at " +
                    "${resumePos}ms (phase=${resumeGuard.phase})..."
            )
            viewModelScope.launch {
                delay(200L)
                if (hasExitedPlayer.get() ||
                    _uiState.value.selectedServer?.id != serverIdAtError
                ) {
                    return@launch
                }
                if (resumeGuard.phase == ResumeGuardPhase.SEEKING_USER ||
                    resumeGuard.phase == ResumeGuardPhase.SEEKING_RESUME
                ) {
                    readySettleElapsedMs = 0L
                    awaitingReadySettle = true
                    resumeGuard.onSeekDispatched()
                }
                playStreamSourceInternal(
                    source = source,
                    subtitles = activePlaybackSubtitles,
                    seekToPosition = resumePos.takeIf { it > 0L },
                    isOffline = activePlaybackIsOffline
                )
            }
            return
        }

        fallbackToNextServer(currentServer, message, httpCode)
    }

    fun setVideoDecoderMode(mode: VideoDecoderMode) {
        val currentMode = _uiState.value.videoDecoderMode
        if (currentMode == mode && _uiState.value.userError == null) {
            resetAutoHideTimer()
            return
        }
        attemptedSoftwareFallbackForCurrentSource =
            mode == VideoDecoderMode.SOFTWARE
        val toastText = when (mode) {
            VideoDecoderMode.SOFTWARE -> "Switched to Software (SW) video decoder"
            VideoDecoderMode.HARDWARE -> "Switched to Hardware (HW) video decoder"
            VideoDecoderMode.AUTO -> "Video decoder set to Auto"
        }
        showToast(toastText)
        switchDecoderRuntime(mode = mode, persistPreference = true)
        resetAutoHideTimer()
    }

    private fun switchDecoderRuntime(
        mode: VideoDecoderMode,
        persistPreference: Boolean,
        resumePositionMs: Long? = null
    ) {
                // Preserve paused state across the decoder switch
        // (explicit switch only; auto SW fallback after an
        // error keeps the previous intent).
        if (persistPreference) {
            playWhenReadyIntent = controller?.isPlaying?.value == true ||
                _uiState.value.isPlaying ||
                ((_uiState.value.isLoading ||
                    _uiState.value.isBuffering) && !loadingPauseIntent)
        }
        if (persistPreference) {
            // Persist synchronously: an Exo SW switch
            // recreates the controller and reads the pref back.
            try {
                kotlinx.coroutines.runBlocking {
                    preferencesRepository.setPlayerDecoderMode(
                        mode.prefValue
                    )
                }
            } catch (_: Throwable) {}
        }
        _uiState.update {
            it.copy(
                videoDecoderMode = mode,
                activeVideoDecoderName = null,
                userError = null,
                errorMessage = null
            )
        }
        // Exo SW/HW is session-scoped: recreate the
        // controller, set the mode before load, reload
        // the same source at the resume position.
        val savedSource = activePlaybackSource
            ?: _uiState.value.selectedServer?.streamSource
        val savedSubtitles = activePlaybackSubtitles
        val savedOffline = activePlaybackIsOffline ||
            _uiState.value.isOfflinePlayback
        val savedPos = (resumePositionMs
            ?: resolveResumePositionForSwitch()).coerceAtLeast(0L)
        // The reload is a resume seek like a source
        // switch: guard verifies the landing (and
        // the end-clamp can pull a near-end position
        // back) instead of treating an instant ENDED
        // on the recreated controller as a finished title.
        resumeGuard.prepareSourceSwitch(savedPos)
        controller?.let { releaseController(it) }
        val created = ensureController()
        created.setDecoderMode(decoderString(mode))
        _uiState.update { it.copy(videoDecoderMode = mode) }
        if (savedSource != null) {
            _uiState.update {
                it.copy(
                    isLoading = true,
                    isBuffering = playWhenReadyIntent
                )
            }
            playStreamSourceInternal(
                source = savedSource,
                subtitles = savedSubtitles,
                seekToPosition = savedPos.takeIf { it > 0L },
                isOffline = savedOffline
            )
        }
    }

    private fun applyPreferredTrackLanguages() {
        // Audio: pick the preferred-language track when one
        // exists and the user has not picked manually. The
        // engines already auto-pick Hindi; this honours the
        // Netvio preference on top, once per source.
        // Subtitles: never auto-selected (OFF by default).
        val pref = userPreferredAudioLanguage
        if (hasManualAudioTrackSelection || pref.isNullOrBlank() ||
            pref == "auto"
        ) {
            return
        }
        val sourceUrl = activePlaybackSource?.url ?: return
        if (autoAudioAppliedForSourceUrl == sourceUrl) return
        val match = selectPreferredAudioTrack(
            detectedAudio = _uiState.value.availableAudioTracks,
            preferredLanguage = pref,
            failedTrackIds = failedAudioTrackIds,
            isSupported = { _, _ -> true }
        )?.takeIf { it.engineTrackId != null } ?: return
        autoAudioAppliedForSourceUrl = sourceUrl
        if (!match.isSelected) {
            selectAudioTrack(match, isUserExplicit = false)
        }
    }

    // Default subtitle language auto-select (item: when a
    // specific language is set). Runs when tracks/subtitle
    // options arrive and when the setting changes; an
    // explicit Off in this title always wins.
    private fun maybeAutoSelectDefaultSubtitle() {
        val lang = userPreferredSubtitleLanguage.takeIf {
            it.isNotBlank() && it != "off" && it != "auto"
        } ?: return
        if (userSubtitleOffExplicit) return
        if (_uiState.value.selectedSubtitle.id != "off") return
        val sourceUrl = activePlaybackSource?.url ?: return
        if (subtitleAutoAppliedForUrl == sourceUrl) return
        val match = _uiState.value.availableSubtitles.firstOrNull { opt ->
            opt.id != "off" && (
                PlaybackLanguageOptions.matchesLanguage(opt.language, lang) ||
                    PlaybackLanguageOptions.matchesLanguage(opt.label, lang)
                )
        } ?: return
        subtitleAutoAppliedForUrl = sourceUrl
        selectSubtitle(match)
    }

    // Embedded subtitles take the offset through the
    // controller; external sidecars are offset in the cue
    // lookup here. Never both (double offset). UI offset
    // positive = subtitles earlier, controller delay positive
    // = later, hence the sign flip.
    private fun applySubtitleDelayToController(
        live: MpvPlayerController? = controller
    ) {
        val selected = _uiState.value.selectedSubtitle
        val embedded = selected.id != "off" &&
            selected.url.isNullOrBlank() &&
            selected.engineTrackId != null
        live?.setSubtitleDelayMs(
            if (embedded) -_uiState.value.subtitleOffsetMs else 0L
        )
    }

    private fun resolveResumePositionForSwitch(): Long {
        return resumeGuard.resolveResumePositionForSwitch(
            pendingSeekTargetMs = pendingDeferredSeekMs ?: pendingSeekTargetMs,
            playerPositionMs = controller?.positionMs?.value,
            liveProgressMs = _playbackProgress.value.currentPositionMs
        )
    }

    private fun isInstantFailure(message: String, httpCode: Int): Boolean {
        if (httpCode == 401 || httpCode == 403 || httpCode == 404 ||
            httpCode == 410 || httpCode in 500..599
        ) {
            return true
        }
        val msg = message.lowercase()
        return msg.contains("eof") || msg.contains("end of file") ||
            msg.contains("dead host") || msg.contains("unknownhost") ||
            msg.contains("connection refused") ||
            msg.contains("connection reset") ||
            msg.contains("401") || msg.contains("403") ||
            msg.contains("404") || msg.contains("410") ||
            msg.contains("500") || msg.contains("502") ||
            msg.contains("503") || msg.contains("decoder")
    }

    private fun fallbackToNextServer(
        currentServer: ServerSourceOption?,
        message: String,
        httpCode: Int = 0
    ) {
        val instant = isInstantFailure(message, httpCode)
        if (instant) {
            android.util.Log.d(
                "PlayerViewModel",
                "Instant failover triggered (0ms) for error: $message"
            )
        }
        if (_uiState.value.isOfflinePlayback &&
            _uiState.value.videoDecoderMode != VideoDecoderMode.SOFTWARE &&
            !attemptedSoftwareFallbackForCurrentSource &&
            activePlaybackSource != null
        ) {
            attemptedSoftwareFallbackForCurrentSource = true
            val resumePos = resolveResumePositionForSwitch()
            android.util.Log.w(
                "PlayerViewModel",
                "Offline playback error ($message); retrying with " +
                    "Software (SW) decoder at ${resumePos}ms"
            )
            showToast("Retrying download with Software (SW) decoder...")
            switchDecoderRuntime(
                mode = VideoDecoderMode.SOFTWARE,
                persistPreference = false,
                resumePositionMs = resumePos
            )
            return
        }
        // Explicit pick policy: a source the user picked
        // themselves is never auto-switched away, smart
        // failover or not -- error screen, user re-picks.
        if (userExplicitServerSelection) {
            _uiState.update {
                it.copy(
                    isLoading = false,
                    isBuffering = false,
                    userError =
                        com.netvio.ui.util.UserError.SourceUnavailable,
                    errorMessage = null
                )
            }
            return
        }
        if (!_uiState.value.smartFailoverEnabled) {
            android.util.Log.w(
                "PlayerViewModel",
                "Smart failover disabled; playback error on " +
                    "${currentServer?.serverName}: $message"
            )
            _uiState.update {
                it.copy(
                    isLoading = false,
                    isBuffering = false,
                    userError = com.netvio.ui.util.UserError.SourceUnavailable,
                    errorMessage = null
                )
            }
            return
        }
        if (currentServer != null) {
            failedServerIds.add(currentServer.id)
        }
        val otherServers = _uiState.value.availableServers
            .filter { it.id !in failedServerIds && !it.isCloudStream }
            .sortedBy {
                if (it.healthCategory == ServerHealthCategory.UNWATCHABLE) 1 else 0
            }
        if (otherServers.isNotEmpty()) {
            val fallback = otherServers.first()
            val name = currentServer?.serverName ?: "Server"
            showToast("$name error. Switching to ${fallback.serverName}...")
            selectServer(
                fallback, isUserExplicit = false,
                respectExplicitPick = true
            )
        } else {
            if (streamJob?.isActive == true) {
                android.util.Log.d(
                    "PlayerViewModel",
                    "No fallback available yet, but streamJob is active. " +
                        "Waiting for more sources..."
                )
                _uiState.update {
                    it.copy(
                        isLoading = true,
                        isBuffering = true,
                        userError = null,
                        errorMessage = null
                    )
                }
            } else {
                android.util.Log.w(
                    "PlayerViewModel",
                    "Playback error: $message"
                )
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        isBuffering = false,
                        userError = com.netvio.ui.util.UserError.SourceUnavailable,
                        errorMessage = null
                    )
                }
            }
        }
    }


    fun initializePlayer(
        mediaId: String,
        episodeData: String?,
        provider: String?,
        type: MediaType = MediaType.MOVIE,
        title: String? = null,
        epTitle: String? = null,
        season: Int? = null,
        episode: Int? = null,
        year: Int? = null
    ) = loadStream(mediaId, episodeData, provider, type, title, epTitle, season, episode, year)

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
        val isTv = (type == MediaType.TV_SERIES || type == MediaType.ANIME) && type != MediaType.LIVE_TV
        val isSameShowTransition = isTv && !currentMediaId.isNullOrBlank() && currentMediaId == mediaId
        hasExitedPlayer.set(false)
        registerBackgroundPlaybackCallbacks()
        viewModelScope.launch {
            BackgroundPlaybackController.setEnabled(
                preferencesRepository.backgroundAudioEnabled.first()
            )
        }
        unseekableNoticeShown = false
        shorterCutNoticeShown = false
        awaitingReadySettle = false
        readySettleElapsedMs = 0L
        // No position state from the previous title/episode
        // may carry into this one: a stale seek hold or a
        // pending debounced seek would publish/seek the old
        // position on the new episode, and the ticker must
        // not read the old controller position/duration until
        // the new source actually loads.
        clearSeekHold()
        pendingDeferredSeekMs = null
        seekDebounceJob?.cancel()
        awaitingSourceLoad = true
        if (!isSameShowTransition) {
            currentOriginalLanguage = null
            sessionServerPositions.clear()
        }
        // Playback speed persists across titles/sessions.
        val nextSessionSpeed = pre2xSpeed.coerceIn(0.25f, 3.0f)
        playWhenReadyIntent = true
        hasPromptedSkipOutro = false
        userSubtitleOffExplicit = false
        subtitleAutoAppliedForUrl = null
        val requestedEpisodeKey = "${mediaId}_s${season ?: 0}_e${episode ?: 0}"
        var consumedPreloadedStreams = if (preloadedNextEpisodeKey == requestedEpisodeKey && preloadedNextEpisodeStreams.isNotEmpty()) {
            preloadedNextEpisodeStreams
        } else {
            emptyList()
        }
        preloadedNextEpisodeJob?.cancel()
        preloadedNextEpisodeJob = null
        preloadedNextEpisodeKey = null
        preloadedNextEpisodeStreams = emptyList()
        val targetEpisodeData = when {
            isTv && season != null && episode != null -> {
                if (!episodeData.isNullOrBlank() && episodeData.contains(":")) episodeData else "$mediaId:$season:$episode"
            }
            !episodeData.isNullOrBlank() -> episodeData
            else -> mediaId
        }
        currentMediaId = mediaId
        currentEpisodeData = targetEpisodeData
        currentProvider = provider
        currentType = type
        isCurrentLiveStream = (type == MediaType.LIVE_TV)
        currentYear = year
        sourcePrepJob?.cancel()
        sourcePrepJob = null
        fastStartJob?.cancel()
        fastStartJob = null
        preselectedWatchdogJob?.cancel()
        preselectedWatchdogJob = null
        // Register the picked stream BEFORE the getStreamFlow collect starts, so the
        // match check in the SourceFound handler runs ahead of the 0ms prime-candidate
        // auto-pick in the same emission.
        this.preselectedStreamKey = preselectedStreamKey?.takeIf { it.isNotBlank() }
        failedServerIds.clear()
        failedAudioTrackIds.clear()
        failoverAttemptCount = 0
        transientIoRetryCount = 0
        transientRetriesByServer.clear()
        sustainedPlayMs = 0L
        loadToken++
        activeRefreshableSource = null
        bufferingStallStartTime = null
        isUpNextDismissed = false
        upNextJob?.cancel()
        upNextJob = null
        hasPromptedSkipIntro = false
        hasPromptedSkipOutro = false
        clearP2pTelemetry()
        currentAniSkipTimestamps = null
        currentImdbId = Regex("""tt\d+""").find("$mediaId $targetEpisodeData")?.value

        // Check in-memory TMDB enriched & catalog caches (0ms lookup, 0 network bytes)
        val cachedEnriched = com.netvio.core.util.TmdbBridge.getCachedEnrichedDetails(mediaId, isTv)
        val cachedCatalogItem = com.netvio.core.util.TmdbBridge.getCachedCatalogItem(mediaId, isTv)
        val cachedLogo = cachedEnriched?.logoUrl?.takeIf { it.isNotBlank() }
            ?: cachedCatalogItem?.logoUrl?.takeIf { it.isNotBlank() }
            ?: com.netvio.core.util.TmdbBridge.getCachedLogo(mediaId, isTv)
        currentPosterUrl = cachedEnriched?.posterUrl?.takeIf { it.isNotBlank() }
            ?: cachedCatalogItem?.posterUrl?.takeIf { it.isNotBlank() }
        currentBackdropUrl = cachedEnriched?.backdropUrl?.takeIf { it.isNotBlank() }
            ?: cachedCatalogItem?.backdropUrl?.takeIf { it.isNotBlank() }
            ?: currentPosterUrl
        if (cachedEnriched != null) {
            if (currentImdbId == null && !cachedEnriched.imdbId.isNullOrBlank()) {
                currentImdbId = cachedEnriched.imdbId
            }
            if (currentOriginalLanguage == null && !cachedEnriched.originalLanguage.isNullOrBlank()) {
                currentOriginalLanguage = cachedEnriched.originalLanguage
            }
            if (currentYear == null && (cachedEnriched.premiereYear != null || cachedEnriched.year != null)) {
                currentYear = cachedEnriched.premiereYear ?: cachedEnriched.year
            }
        } else if (currentYear == null && cachedCatalogItem?.year != null) {
            currentYear = cachedCatalogItem.year
        }

        if (isTv && episode != null) {
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val rawTitle = title ?: mediaId
                    val sTitle = cleanAnimeTitle(rawTitle)
                    if (sTitle.isNotBlank()) {
                        val res = com.netvio.core.aniskip.AniSkipClient.getInstance().getSkipTimesByTitle(sTitle, episode)
                        if (res.isSuccess) {
                            currentAniSkipTimestamps = res.getOrNull()
                        }
                    }
                } catch (_: Exception) {}
            }
        }
        android.util.Log.d("PlayerViewModel", "loadStream: mediaId=$mediaId, targetEpisodeData=$targetEpisodeData, provider=$provider, year=$currentYear, imdbId=$currentImdbId")

        // 1. Cancel previous stream collection, clear player items, and reset cues
        try {
            com.netvio.core.network.PlayerPlaybackNetworking.cancelLoopbackPlaybackCalls()
        } catch (_: Throwable) {}
        try {
            com.netvio.core.p2p.P2pStreamingEngine.stopStream(evictTorrent = false)
        } catch (_: Throwable) {}
        p2pStateJob?.cancel()
        streamJob?.cancel()
        episodeProgressJob?.cancel()
        subtitleJob?.cancel()
        currentLoadedDetail = null
        lastPlayerTracks = emptyList()
        foundExternalSubtitles.clear()
        suppressPauseSave = true
        controller?.pause()
        controller?.setSpeed(nextSessionSpeed)
        pre2xSpeed = nextSessionSpeed
        activeSubtitleCues = emptyList()
        _currentSubtitleCue.value = null
        _uiState.update {
            it.copy(
                playbackSpeed = nextSessionSpeed,
                isLoading = true,
                isBuffering = true,
                userError = null,
                errorMessage = null,
                mediaType = type,
                isLiveStream = (type == MediaType.LIVE_TV),
                mediaTitle = title ?: cachedEnriched?.title ?: cachedCatalogItem?.title ?: mediaId,
                backdropUrl = currentBackdropUrl ?: cachedEnriched?.backdropUrl ?: cachedCatalogItem?.backdropUrl,
                logoUrl = cachedLogo,
                genres = cachedEnriched?.genres?.takeIf { it.isNotEmpty() } ?: cachedCatalogItem?.genres ?: emptyList(),
                rating = cachedEnriched?.rating ?: cachedCatalogItem?.rating,
                contentRating = cachedEnriched?.contentRating ?: cachedCatalogItem?.contentRating,
                episodeTitle = if (isTv) epTitle else null,
                seasonNumber = if (isTv) season else null,
                episodeNumber = if (isTv) episode else null,
                providerName = provider ?: "Universal",
                controlsVisible = true,
                hasNextEpisode = false,
                hasPrevEpisode = false,
                showUpNextCard = false,
                upNextCountdownSeconds = 10,
                upNextEpisode = null,
                isEpisodeSelectorOpen = false,
                selectedSeasonForSelector = if (isTv) (season ?: 1) else 1,
                availableServers = emptyList(),
                selectedServer = null,
                availableSubtitles = listOf(SubtitleOption("off", "Off")),
                selectedSubtitle = SubtitleOption("off", "Off"),
                availableQualities = listOf(VideoQualityOption("auto", "Auto (Adaptive)", isAuto = true)),
                selectedQuality = VideoQualityOption("auto", "Auto (Adaptive)", isAuto = true),
                availableAudioTracks = listOf(AudioTrackOption("auto", "Auto (Default)", isAuto = true)),
                selectedAudioTrack = AudioTrackOption("auto", "Auto (Default)", isAuto = true),
                currentPositionMs = 0L,
                bufferedPositionMs = 0L,
                durationMs = 0L,
                isOfflinePlayback = false
            )
        }
        _playbackProgress.value = PlaybackProgressState()

        streamJob = viewModelScope.launch(Dispatchers.IO) {
            val activeProfileId = com.netvio.data.profile.ProfileManager.getInstance(getApplication()).activeProfile.value?.id ?: "default_user"
            val historyId = PlaybackHistoryEntity.buildId(provider, mediaId, season, episode, activeProfileId)
            val legacyId = if (isTv && season != null && episode != null) "${mediaId}_s${season}_e${episode}" else mediaId
            val savedProgress = libraryRepository.getPlaybackProgress(historyId, provider, mediaId, season, episode)
                ?: libraryRepository.getPlaybackProgress(legacyId)
            if (savedProgress != null) {
                if (currentPosterUrl.isNullOrBlank() && !savedProgress.posterUrl.isNullOrBlank()) {
                    currentPosterUrl = savedProgress.posterUrl
                }
                if (currentBackdropUrl.isNullOrBlank()) {
                    currentBackdropUrl = savedProgress.backdropUrl?.takeIf { it.isNotBlank() } ?: savedProgress.posterUrl?.takeIf { it.isNotBlank() }
                }
            }

            val effectiveEnriched = cachedEnriched
                ?: com.netvio.core.util.TmdbBridge.loadCachedEnrichedDetails(mediaId, isTv)
            val initialMetadataRuntimeMs = (effectiveEnriched?.runtimeMinutes?.takeIf { it > 0 }?.toLong() ?: 0L) * 60_000L
            resumeGuard.beginSession(
                savedPositionMs = if (savedProgress != null && !savedProgress.isCompleted) savedProgress.currentPositionMs else 0L,
                savedDurationMs = savedProgress?.durationMs ?: 0L,
                metadataDurationMs = initialMetadataRuntimeMs
            )
            val resumePosition = resumeGuard.coldResumeTargetMs
            if (cachedEnriched == null && effectiveEnriched != null) {
                if (currentImdbId == null && !effectiveEnriched.imdbId.isNullOrBlank()) {
                    currentImdbId = effectiveEnriched.imdbId
                }
                if (currentOriginalLanguage == null && !effectiveEnriched.originalLanguage.isNullOrBlank()) {
                    currentOriginalLanguage = effectiveEnriched.originalLanguage
                }
                if (currentYear == null && (effectiveEnriched.premiereYear != null || effectiveEnriched.year != null)) {
                    currentYear = effectiveEnriched.premiereYear ?: effectiveEnriched.year
                }
                currentPosterUrl = effectiveEnriched.posterUrl?.takeIf { it.isNotBlank() } ?: currentPosterUrl
                currentBackdropUrl = effectiveEnriched.backdropUrl?.takeIf { it.isNotBlank() }
                    ?: currentBackdropUrl
                    ?: currentPosterUrl
                _uiState.update {
                    it.copy(
                        mediaTitle = title ?: effectiveEnriched.title.ifBlank { it.mediaTitle },
                        backdropUrl = currentBackdropUrl ?: it.backdropUrl,
                        logoUrl = effectiveEnriched.logoUrl?.takeIf { l -> l.isNotBlank() } ?: it.logoUrl,
                        genres = effectiveEnriched.genres.ifEmpty { it.genres },
                        rating = effectiveEnriched.rating ?: it.rating,
                        contentRating = effectiveEnriched.contentRating ?: it.contentRating
                    )
                }
            }

            if (isTv) {
                _uiState.update { it.copy(isEpisodesLoading = true) }
                launch {
                    try {
                        val detail = repository.getDetails(mediaId, type, provider, preferredSeason = season)
                        currentLoadedDetail = detail
                        loadedEpisodes = detail.episodes
                        val seasons = detail.episodes.map { it.seasonNumber }.distinct().sorted()
                        val curSeason = season ?: 1
                        val curEpisode = episode ?: 1
                        val currentEpItem = loadedEpisodes.firstOrNull {
                            it.seasonNumber == curSeason && it.episodeNumber == curEpisode
                        }
                        val epExpectedMs = StreamDurationGuard.parseDurationTextToMs(currentEpItem?.duration)
                            .takeIf { it > 0L }
                            ?: StreamDurationGuard.parseDurationTextToMs(detail.duration)
                        if (epExpectedMs > resumeGuard.expectedDurationMs) {
                            withContext(Dispatchers.Main) {
                                if (!this@launch.isActive || currentMediaId != mediaId ||
                                    _uiState.value.seasonNumber != curSeason || _uiState.value.episodeNumber != curEpisode
                                ) {
                                    return@withContext
                                }
                                val liveDuration = controller?.durationMs?.value?.takeIf { it > 0L } ?: _uiState.value.durationMs
                                val isLiveOrOffline = activePlaybackIsOffline || _uiState.value.isOfflinePlayback ||
                                    currentType == MediaType.LIVE_TV || isCurrentLiveStream || _uiState.value.isLiveStream
                                val reclassified = resumeGuard.updateExpectedDurationAndReclassify(
                                    metadataDurationMs = epExpectedMs,
                                    actualDurationMs = liveDuration,
                                    isLiveOrOffline = isLiveOrOffline
                                )
                                if (liveDuration > 0L && _uiState.value.mediaType in listOf(MediaType.MOVIE, MediaType.TV_SERIES, MediaType.ANIME)) {
                                    if (reclassified == ClipDurationClass.BOGUS_SHORT) {
                                        val badServer = _uiState.value.selectedServer
                                        if (badServer != null && badServer.id !in failedServerIds) {
                                            failedServerIds.add(badServer.id)
                                        }
                                        val remaining = _uiState.value.availableServers.filter { it.id !in failedServerIds && !it.isCloudStream }
                                        if (remaining.isNotEmpty() && _uiState.value.smartFailoverEnabled) {
                                            val nextServer = remaining.first()
                                            showToast("Short/notice clip detected (${liveDuration / 1000}s). Switching to ${nextServer.serverName}...")
                                            selectServer(
                                                nextServer,
                                                isUserExplicit = false,
                                                respectExplicitPick = true
                                            )
                                        } else {
                                            showToast("Warning: this source is only ${liveDuration / 1000}s — saved progress is protected.", durationMs = 4000L)
                                        }
                                    } else if (reclassified == ClipDurationClass.PLAUSIBLE_SHORTER_CUT && !shorterCutNoticeShown) {
                                        shorterCutNoticeShown = true
                                        showToast("Different cut length detected — adjusting resume safely.")
                                    }
                                }
                            }
                        }
                        val nextEp = findNextEpisode(loadedEpisodes, curSeason, curEpisode)
                        val prevEp = findPrevEpisode(loadedEpisodes, curSeason, curEpisode)

                        currentPosterUrl = detail.posterUrl?.takeIf { it.isNotBlank() } ?: currentPosterUrl
                        currentBackdropUrl = (detail.backdropUrl ?: detail.posterUrl ?: currentEpItem?.thumbnail)?.takeIf { it.isNotBlank() } ?: currentBackdropUrl

                        _uiState.update {
                            it.copy(
                                mediaTitle = detail.title.ifBlank { it.mediaTitle },
                                episodeTitle = currentEpItem?.title ?: it.episodeTitle,
                                logoUrl = detail.logoUrl ?: effectiveEnriched?.logoUrl ?: it.logoUrl,
                                genres = if (detail.genres.isNotEmpty()) detail.genres else (effectiveEnriched?.genres ?: it.genres),
                                rating = detail.rating ?: effectiveEnriched?.rating ?: it.rating,
                                contentRating = detail.contentRating ?: effectiveEnriched?.contentRating ?: it.contentRating,
                                hasNextEpisode = nextEp != null,
                                upNextEpisode = nextEp,
                                hasPrevEpisode = prevEp != null,
                                availableEpisodes = detail.episodes,
                                availableSeasons = seasons.ifEmpty { listOf(1) },
                                isEpisodesLoading = false,
                                backdropUrl = currentBackdropUrl
                            )
                        }
                    } catch (e: Exception) {
                        _uiState.update { it.copy(isEpisodesLoading = false) }
                    }
                }
                episodeProgressJob?.cancel()
                episodeProgressJob = viewModelScope.launch(Dispatchers.IO) {
                    libraryRepository.getPlaybackForMedia(mediaId).collect { list ->
                        val map = list.mapNotNull { item ->
                            val s = item.seasonNumber
                            val e = item.episodeNumber
                            if (s != null && e != null) (s to e) to item else null
                        }.toMap()
                        _uiState.update { it.copy(episodePlaybackMap = map) }
                    }
                }
            } else {
                val hasCachedMovieMeta = effectiveEnriched != null ||
                    (cachedCatalogItem != null && !cachedLogo.isNullOrBlank() &&
                        !cachedCatalogItem.rating.isNullOrBlank() && cachedCatalogItem.genres.isNotEmpty())
                if (hasCachedMovieMeta) {
                    _uiState.update {
                        it.copy(
                            episodeTitle = null,
                            seasonNumber = null,
                            episodeNumber = null,
                            hasNextEpisode = false,
                            hasPrevEpisode = false,
                            availableEpisodes = emptyList(),
                            availableSeasons = emptyList(),
                            isEpisodesLoading = false,
                            backdropUrl = currentBackdropUrl
                        )
                    }
                } else {
                    launch {
                        try {
                            val detail = repository.getDetails(mediaId, type, provider)
                            // Movie runtime feeds the bogus-clip
                            // guard like the TV episode path.
                            val movieExpectedMs =
                                StreamDurationGuard
                                    .parseDurationTextToMs(detail.duration)
                            if (movieExpectedMs >
                                resumeGuard.expectedDurationMs
                            ) {
                                withContext(Dispatchers.Main) {
                                    if (currentMediaId != mediaId) {
                                        return@withContext
                                    }
                                    val liveDuration =
                                        controller?.durationMs?.value
                                            ?.takeIf { it > 0L }
                                            ?: _uiState.value.durationMs
                                    val isLiveOrOffline =
                                        activePlaybackIsOffline ||
                                            _uiState.value
                                                .isOfflinePlayback ||
                                            isCurrentLiveStream ||
                                            _uiState.value.isLiveStream
                                    val reclassified = resumeGuard
                                        .updateExpectedDurationAndReclassify(
                                            metadataDurationMs =
                                                movieExpectedMs,
                                            actualDurationMs = liveDuration,
                                            isLiveOrOffline =
                                                isLiveOrOffline
                                        )
                                    if (liveDuration > 0L &&
                                        reclassified ==
                                        ClipDurationClass.BOGUS_SHORT
                                    ) {
                                        val badServer =
                                            _uiState.value.selectedServer
                                        if (badServer != null) {
                                            failedServerIds
                                                .add(badServer.id)
                                        }
                                        val remaining = _uiState.value
                                            .availableServers.filter {
                                                it.id !in failedServerIds &&
                                                    !it.isCloudStream
                                            }
                                        if (remaining.isNotEmpty() &&
                                            _uiState.value
                                                .smartFailoverEnabled
                                        ) {
                                            val nextServer =
                                                remaining.first()
                                            showToast(
                                                "Short/notice clip detected " +
                                                    "(${liveDuration / 1000}s). " +
                                                    "Switching to " +
                                                    "${nextServer.serverName}..."
                                            )
                                            selectServer(
                                                nextServer,
                                                isUserExplicit = false,
                                                respectExplicitPick = true
                                            )
                                        } else {
                                            showToast(
                                                "Warning: this source is " +
                                                    "only " +
                                                    "${liveDuration / 1000}s" +
                                                    " — saved progress " +
                                                    "is protected.",
                                                durationMs = 4000L
                                            )
                                        }
                                    }
                                }
                            }
                            currentPosterUrl = detail.posterUrl?.takeIf { it.isNotBlank() } ?: currentPosterUrl
                            currentBackdropUrl = (detail.backdropUrl ?: detail.posterUrl)?.takeIf { it.isNotBlank() } ?: currentBackdropUrl
                            _uiState.update {
                                it.copy(
                                    mediaTitle = detail.title.ifBlank { it.mediaTitle },
                                    episodeTitle = null,
                                    logoUrl = detail.logoUrl ?: effectiveEnriched?.logoUrl ?: it.logoUrl,
                                    genres = if (detail.genres.isNotEmpty()) detail.genres else (effectiveEnriched?.genres ?: it.genres),
                                    rating = detail.rating ?: effectiveEnriched?.rating ?: it.rating,
                                    contentRating = detail.contentRating ?: effectiveEnriched?.contentRating ?: it.contentRating,
                                    seasonNumber = null,
                                    episodeNumber = null,
                                    hasNextEpisode = false,
                                    hasPrevEpisode = false,
                                    availableEpisodes = emptyList(),
                                    availableSeasons = emptyList(),
                                    isEpisodesLoading = false,
                                    backdropUrl = currentBackdropUrl
                                )
                            }
                        } catch (_: Exception) {}
                    }
                }
            }

            if (resumePosition != null) {
                withContext(Dispatchers.Main) {
                    _uiState.update { it.copy(resumeNotice = "Resumed from ${formatTimecode(resumePosition)}") }
                    resumeDismissJob?.cancel()
                    resumeDismissJob = viewModelScope.launch {
                        delay(3500)
                        _uiState.update { it.copy(resumeNotice = null) }
                    }
                }
            }

            // Check if media is downloaded locally for seamless offline playback
            val downloadedItem = if (isTv) {
                downloadRepository.getDownloadedItem(mediaId, targetEpisodeData)
                    ?: downloadRepository.downloads.value.firstOrNull { item ->
                        downloadRepository.matchesItem(item, mediaId, targetEpisodeData) &&
                                item.state == com.netvio.download.DownloadState.COMPLETED
                    }
            } else {
                downloadRepository.getDownloadedItem(mediaId, null)
                    ?: downloadRepository.downloads.value.firstOrNull { item ->
                        downloadRepository.matchesItem(item, mediaId, null) &&
                                item.state == com.netvio.download.DownloadState.COMPLETED
                    }
            }
            if (downloadedItem != null) {
                currentPosterUrl = downloadedItem.posterUrl?.takeIf { it.isNotBlank() } ?: currentPosterUrl
                currentBackdropUrl = downloadedItem.backdropUrl?.takeIf { it.isNotBlank() } ?: currentBackdropUrl
                val downloadDir = try {
                    com.netvio.download.DownloadEngine(getApplication()).getDownloadDirectory()
                } catch (_: Exception) {
                    null
                }
                when (val resolution =
                    com.netvio.download.DownloadPlaybackResolver.resolve(
                        downloadedItem, downloadDir
                    )) {
                    is com.netvio.download.DownloadPlaybackResolver
                        .Resolution.MissingFile -> {
                        // No Offline label and no silent online
                        // fallback dressed as offline: warn, then
                        // fall through to normal stream resolution.
                        activePlaybackIsOffline = false
                        _uiState.update {
                            it.copy(
                                isOfflinePlayback = false,
                                mediaTitle = downloadedItem.title.ifBlank { it.mediaTitle },
                                episodeTitle = downloadedItem.subtitle ?: it.episodeTitle,
                                backdropUrl = currentBackdropUrl
                            )
                        }
                        showToast(resolution.warningMessage, durationMs = 4000L)
                    }
                    is com.netvio.download.DownloadPlaybackResolver
                        .Resolution.Ready -> {
                        val localFile = resolution.file
                        _uiState.update {
                            it.copy(
                                isOfflinePlayback = true,
                                mediaTitle = downloadedItem.title.ifBlank { it.mediaTitle },
                                episodeTitle = downloadedItem.subtitle ?: it.episodeTitle,
                                backdropUrl = currentBackdropUrl
                            )
                        }
                        var localDurationMs = 0L
                        run {
                            if (localFile.name.endsWith(".m3u8", ignoreCase = true) || localFile.name.contains("index.m3u8")) {
                                try {
                                    fun sumExtInfDurationMs(playlistText: String): Long {
                                        var sumDuration = 0.0
                                        playlistText.lineSequence().forEach { line ->
                                            if (line.startsWith("#EXTINF:")) {
                                                val sec = line.removePrefix("#EXTINF:").substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                                                sumDuration += sec
                                            }
                                        }
                                        return (sumDuration * 1000.0).toLong()
                                    }
                                    val rawPlaylist = localFile.readText()
                                    if (rawPlaylist.contains("#EXT-X-STREAM-INF")) {
                                        // Multivariant master playlist: never rewrite with VOD/ENDLIST tags (RFC 8216).
                                        // Resolve referenced local video media playlist (default video.m3u8) for duration.
                                        val lines = rawPlaylist.lines()
                                        val referencedVideoUri = lines.indices.firstNotNullOfOrNull { idx ->
                                            if (lines[idx].trimStart().startsWith("#EXT-X-STREAM-INF")) {
                                                lines.drop(idx + 1)
                                                    .map { it.trim() }
                                                    .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                                            } else null
                                        }?.substringBefore('?')?.substringBefore('#')
                                        val parentDir = localFile.parentFile
                                        val videoPlaylistFile = parentDir?.let { dir ->
                                            val candidate = if (!referencedVideoUri.isNullOrBlank()) java.io.File(dir, referencedVideoUri) else null
                                            if (candidate != null && candidate.exists() && candidate.isFile) {
                                                candidate
                                            } else {
                                                java.io.File(dir, "video.m3u8").takeIf { it.exists() && it.isFile }
                                            }
                                        }
                                        if (videoPlaylistFile != null) {
                                            localDurationMs = sumExtInfDurationMs(videoPlaylistFile.readText())
                                        }
                                    } else {
                                        val normalizedPlaylist = com.netvio.download.DownloadEngine.normalizeDownloadedHlsPlaylistToVod(rawPlaylist)
                                        if (normalizedPlaylist != rawPlaylist) {
                                            val tmpPlaylist = java.io.File(localFile.parentFile, "${localFile.name}.tmp")
                                            tmpPlaylist.writeText(normalizedPlaylist)
                                            if (!tmpPlaylist.renameTo(localFile)) {
                                                localFile.writeText(normalizedPlaylist)
                                            }
                                            tmpPlaylist.delete()
                                        }
                                        localDurationMs = sumExtInfDurationMs(normalizedPlaylist)
                                    }
                                } catch (_: Throwable) {}
                            } else {
                                val retriever = MediaMetadataRetriever()
                                try {
                                    retriever.setDataSource(localFile.absolutePath)
                                    val durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                                    localDurationMs = durStr?.toLongOrNull() ?: 0L
                                } catch (e: Throwable) {
                                    android.util.Log.w("PlayerViewModel", "MediaMetadataRetriever error: ${e.message}")
                                } finally {
                                    try { retriever.release() } catch (_: Throwable) {}
                                }
                                // Containers the retriever cannot measure (some MKV/TS)
                                // keep localDurationMs at 0 here; the player controller
                                // reports the real duration once the file loads and
                                // the duration collector updates the UI state.
                            }
                        }
                        val targetUrl = android.net.Uri.fromFile(localFile).toString()
                        val isLocalPlaylist = targetUrl.contains(".m3u8", ignoreCase = true) ||
                            localFile.name.endsWith(".m3u8", ignoreCase = true)
                        val offlineSource = StreamSource(
                            url = targetUrl,
                            quality = "${downloadedItem.qualityLabel} (Offline)",
                            isM3u8 = isLocalPlaylist,
                            headers = downloadedItem.headers,
                            container = if (!isLocalPlaylist &&
                                downloadedItem.container ==
                                com.netvio.core.model.StreamContainer.HLS
                            ) {
                                com.netvio.core.model.StreamContainer.AUTO
                            } else {
                                downloadedItem.container
                            }
                        )
                        val serverOption = ServerSourceOption(
                            id = "offline_cache",
                            serverName = "Offline Storage",
                            label = "Offline File (${downloadedItem.qualityLabel})",
                            streamSource = offlineSource,
                            latencyMs = 0L,
                            healthCategory = ServerHealthCategory.EXCELLENT
                        )
                        val offlineSubtitles = resolution.subtitleUrl?.let { subUrl ->
                            listOf(
                                SubtitleTrack(
                                    url = subUrl,
                                    language = resolution.subtitleLabel ?: "Subtitle",
                                    name = resolution.subtitleLabel ?: "Subtitle"
                                )
                            )
                        } ?: emptyList()
                        withContext(Dispatchers.Main) {
                            _uiState.update {
                                it.copy(
                                    availableServers = listOf(serverOption),
                                    selectedServer = serverOption,
                                    durationMs = if (localDurationMs > 0L) localDurationMs else it.durationMs,
                                    // Pre-select the sidecar so
                                    // playStreamSourceInternal matches
                                    // it by URL and loads its cues.
                                    selectedSubtitle = offlineSubtitles.firstOrNull()?.let { sub ->
                                        SubtitleOption(
                                            id = "offline_subtitle",
                                            label = sub.name,
                                            language = sub.language,
                                            url = sub.url
                                        )
                                    } ?: it.selectedSubtitle
                                )
                            }
                            playStreamSource(offlineSource, offlineSubtitles, seekToPosition = resumePosition, isOffline = true)
                        }
                        return@launch
                    }
                }
            }

            // Resolve streaming links progressively via getStreamFlow
            hasStartedPlayback = false
            playbackStartTimestampMs = 0L
            autoUpgradedOnce = false
            _uiState.update { it.copy(isSearchingStreams = true) }
            try {
                val hasDebrid = resolveUserHasDebrid()
                android.util.Log.d("PlayerViewModel", "Calling getStreamFlow for $targetEpisodeData on provider $provider (hasDebrid=$hasDebrid)")
                val collectedStreams = mutableListOf<StreamSource>()
                val collectedSubtitles = mutableListOf<SubtitleTrack>()

                // Pre-selected stream watchdog: while a picked stream is pending, the
                // auto-pick below is suppressed so a slow scraper cannot steal the
                // start. Bound the wait to 8s — the picked stream was already fetched
                // once by the picker sheet, so it normally arrives within a second.
                // After 8s play the picked stream if it arrived, else the best
                // available server, exactly like the post-collect fallback.
                if (preselectedStreamKey != null) {
                    preselectedWatchdogJob = launch {
                        delay(8_000L)
                        if (!hasStartedPlayback && preselectedStreamKey != null) {
                            val servers = _uiState.value.availableServers
                            if (servers.isNotEmpty()) {
                                val key = preselectedStreamKey
                                val matched = key?.let { k ->
                                    servers.firstOrNull { matchesPreselectedStreamKey(it.streamSource, k) }
                                }
                                val target = matched
                                    ?: pickBestAutoPlayCandidate(servers)
                                    ?: servers.firstOrNull { it.id !in failedServerIds }
                                    ?: servers.firstOrNull()
                                if (target != null) {
                                    if (matched != null) userExplicitServerSelection = true
                                    this@PlayerViewModel.preselectedStreamKey = null
                                    hasStartedPlayback = true
                                    playbackStartTimestampMs = System.currentTimeMillis()
                                    withContext(Dispatchers.Main) {
                                        _uiState.update { it.copy(isLoading = false, userError = null, errorMessage = null, selectedServer = target) }
                                        playStreamSource(target.streamSource, collectedSubtitles, seekToPosition = resumePosition)
                                    }
                                }
                            }
                        }
                    }
                }

                val streamTitle = _uiState.value.mediaTitle.takeIf { it.isNotBlank() }
                val candidateImdbId = currentImdbId ?: currentMediaId?.takeIf { it.startsWith("tt") }
                val candidateMediaType = when (_uiState.value.mediaType) {
                    MediaType.LIVE_TV -> "live"
                    MediaType.TV_SERIES, MediaType.ANIME -> "tv"
                    MediaType.MOVIE -> "movie"
                }

                if (consumedPreloadedStreams.isNotEmpty()) {
                    val preloadedBatch = consumedPreloadedStreams
                    consumedPreloadedStreams = emptyList()
                    val preloadedOptions = preloadedBatch.mapIndexed { idx, s ->
                        collectedStreams.add(s)
                        createServerSourceOption(
                            s = s,
                            sIndex = idx + 1,
                            originalLanguage = currentOriginalLanguage,
                            mediaType = currentType,
                            hasDebrid = hasDebrid
                        )
                    }
                    streamResult = StreamResult(collectedStreams, collectedSubtitles)
                    val sortedPreloaded = deduplicateAndSortServers(preloadedOptions, hasDebrid = hasDebrid)
                    val bestPreloaded = pickBestAutoPlayCandidate(sortedPreloaded)
                    if (bestPreloaded != null) {
                        hasStartedPlayback = true
                        playbackStartTimestampMs = System.currentTimeMillis()
                        withContext(Dispatchers.Main) {
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    userError = null,
                                    errorMessage = null,
                                    onlyCloudStreamsFound = false,
                                    availableServers = sortedPreloaded,
                                    selectedServer = bestPreloaded
                                )
                            }
                            playStreamSource(bestPreloaded.streamSource, collectedSubtitles, seekToPosition = resumePosition)
                        }
                        rebuildUnifiedQualityOptions()
                    }
                }

                repository.getStreamFlow(
                    episodeData = targetEpisodeData,
                    providerName = provider,
                    mediaType = candidateMediaType,
                    imdbId = candidateImdbId,
                    title = streamTitle,
                    year = currentYear,
                    originalLanguage = currentOriginalLanguage,
                    // A picked stream is pending: reuse the picker sheet's
                    // already-fetched streams instead of force-refreshing, so
                    // the picked stream matches by its exact URL and arrives
                    // immediately instead of after a slow re-fetch.
                    forceRefresh = preselectedStreamKey == null
                )
                    .collect { emission ->
                        when (emission) {
                            is com.netvio.core.model.StreamEmission.SourceFound -> {
                                if (!this@launch.isActive) return@collect
                                val s = emission.source
                                collectedStreams.add(s)
                                streamResult = StreamResult(collectedStreams, collectedSubtitles)

                                val sIndex = collectedStreams.size
                                val option = createServerSourceOption(
                                    s = s,
                                    sIndex = sIndex,
                                    originalLanguage = currentOriginalLanguage,
                                    mediaType = currentType,
                                    hasDebrid = hasDebrid
                                )

                                if (!this@launch.isActive) return@collect
                                _uiState.update { state ->
                                    if (!this@launch.isActive) return@update state
                                    val updatedList = deduplicateAndSortServers(state.availableServers + option, hasDebrid = hasDebrid)
                                    if (updatedList.size > state.availableServers.size) {
                                        android.util.Log.i("PlayerViewModel", "SourceFound: total=${updatedList.size}, torrents=${updatedList.count { it.streamSource.infoHash != null || it.streamSource.url.startsWith("magnet:") }}, latest=${option.label}")
                                    }
                                    val updatedSelected = updatedList.find { it.id == state.selectedServer?.id }
                                        ?: updatedList.find { computeTransportKey(it.streamSource) == state.selectedServer?.let { s -> computeTransportKey(s.streamSource) } }
                                        ?: state.selectedServer
                                        ?: option.takeUnless { it.isCloudStream }
                                    state.copy(
                                        availableServers = updatedList,
                                        selectedServer = updatedSelected,
                                        onlyCloudStreamsFound = if (!option.isCloudStream) false else state.onlyCloudStreamsFound
                                    )
                                }
                                if (!this@launch.isActive) return@collect
                                rebuildUnifiedQualityOptions()

                                // Throttle latency probes: probe only top 8 servers initially, defer rest until Sources panel or STATE_READY
                                val top8 = _uiState.value.availableServers.take(8)
                                if (top8.any { it.id == option.id }) {
                                    probeServerLatency(option)
                                }

                                // Pre-selected stream (long-press picker): play the picked stream
                                // immediately when this emission is it, ahead of auto-pick below.
                                playPreselectedIfMatch(option, collectedSubtitles, resumePosition)

                                // FAST PLAYBACK: Readiness Window (450ms) & Auto-Start (never auto-plays cloud download streams)
                                val curSelected = _uiState.value.selectedServer
                                // Suppressed while a picked stream is pending: the picked stream
                                // must win over the 0ms prime candidate and the 450ms window.
                                val needsStart = preselectedStreamKey == null && !userExplicitServerSelection && (!hasStartedPlayback || (_uiState.value.smartFailoverEnabled && (_uiState.value.errorMessage != null || _uiState.value.userError != null || (curSelected != null && curSelected.id in failedServerIds))))
                                if (needsStart && !option.isCloudStream) {
                                    if (isPrimeCandidate(option, hasDebrid)) {
                                        // Immediate 0ms start for prime candidate
                                        fastStartJob?.cancel()
                                        fastStartJob = null
                                        // Capture before setting: reading
                                        // hasStartedPlayback after setting
                                        // it made every first start a
                                        // "recovery" carrying the previous
                                        // title/episode controller position
                                        // instead of the cold resume.
                                        val wasStarted = hasStartedPlayback
                                        hasStartedPlayback = true
                                        playbackStartTimestampMs = System.currentTimeMillis()
                                        withContext(Dispatchers.Main) {
                                            _uiState.update { it.copy(isLoading = false, userError = null, errorMessage = null, onlyCloudStreamsFound = false, selectedServer = option) }
                                            // Recovery prime carries the
                                            // current position, not the
                                            // cold resume position.
                                            val primePos = if (wasStarted) {
                                                resolveResumePositionForSwitch()
                                                    .takeIf { it > 0L }
                                                    ?: resumePosition
                                            } else {
                                                resumePosition
                                            }
                                            playStreamSource(option.streamSource, collectedSubtitles, seekToPosition = primePos)
                                        }
                                    } else if (!hasStartedPlayback) {
                                        // Dynamic readiness window: wait longer if first arrival is unverified 3rd-party
                                        val isLowConfidenceThirdParty = !option.streamSource.isOfficialProvider && option.streamSource.matchScore < 0.80
                                        val readinessWindowMs = if (isLowConfidenceThirdParty) 1400L else 450L
                                        if (fastStartJob == null || !fastStartJob!!.isActive) {
                                            fastStartJob = viewModelScope.launch {
                                                delay(readinessWindowMs)
                                                if (isActive && !hasStartedPlayback) {
                                                    val bestServer = pickBestAutoPlayCandidate(_uiState.value.availableServers)
                                                    if (bestServer != null) {
                                                        hasStartedPlayback = true
                                                        playbackStartTimestampMs = System.currentTimeMillis()
                                                        withContext(Dispatchers.Main) {
                                                            _uiState.update { it.copy(isLoading = false, userError = null, errorMessage = null, onlyCloudStreamsFound = false, selectedServer = bestServer) }
                                                            playStreamSource(bestServer.streamSource, collectedSubtitles, seekToPosition = resumePosition)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    } else {
                                        // Recovery from failed server:
                                        // carry the position reached
                                        // on the failed source.
                                        val bestServer = pickBestAutoPlayCandidate(_uiState.value.availableServers)
                                        if (bestServer != null) {
                                            playbackStartTimestampMs = System.currentTimeMillis()
                                            withContext(Dispatchers.Main) {
                                                val carryPos =
                                                    resolveResumePositionForSwitch()
                                                        .takeIf { it > 0L }
                                                        ?: resumePosition
                                                _uiState.update { it.copy(isLoading = false, userError = null, errorMessage = null, onlyCloudStreamsFound = false, selectedServer = bestServer) }
                                                playStreamSource(bestServer.streamSource, collectedSubtitles, seekToPosition = carryPos)
                                            }
                                        }
                                    }
                                } else if (hasStartedPlayback && !userExplicitServerSelection && !autoUpgradedOnce && curSelected != null && !option.isCloudStream && _uiState.value.smartFailoverEnabled) {
                                    // Bounded window only: no frame
                                    // yet must not keep the upgrade
                                    // armed for the whole session.
                                    val withinUpgradeWindow = System.currentTimeMillis() - playbackStartTimestampMs <= 8_000L
                                    if (withinUpgradeWindow && option.id !in failedServerIds && option.healthCategory != ServerHealthCategory.UNWATCHABLE) {
                                        // Same Stream & Quality rules as the link box: upgrade
                                        // only when the newly arrived stream ranks ahead of the
                                        // playing one under the user's configuration.
                                        val rankedIds = rankServerOptions(
                                            _uiState.value.availableServers.filter { !it.isCloudStream && it.id !in failedServerIds }
                                        ).map { it.id }
                                        val curRank = rankedIds.indexOf(curSelected.id)
                                        val newRank = rankedIds.indexOf(option.id)
                                        val shouldUpgrade = newRank >= 0 && curRank > newRank &&
                                                option.streamSource.matchScore >= 0.70
                                        if (shouldUpgrade) {
                                            autoUpgradedOnce = true
                                            fastStartJob?.cancel()
                                            fastStartJob = null
                                            android.util.Log.i("PlayerViewModel", "Auto-upgrading initial stream from ${curSelected.label} to config-ranked ${option.label}")
                                            withContext(Dispatchers.Main) {
                                                // Common switch path:
                                                // position carry, prep
                                                // and notice included.
                                                selectServer(
                                                    option,
                                                    isUserExplicit = false,
                                                    respectExplicitPick = true
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            is com.netvio.core.model.StreamEmission.SubtitleFound -> {
                                val rawLang = emission.track.language.trim()
                                val isCc = rawLang.contains("[CC]", ignoreCase = true)
                                val baseLang = rawLang.replace(Regex("""\s*\[CC\]""", RegexOption.IGNORE_CASE), "").replace(Regex("""\s*#\d+"""), "").trim().lowercase()

                                val alreadyHasRegular = collectedSubtitles.any {
                                    val b = it.language.replace(Regex("""\s*\[CC\]""", RegexOption.IGNORE_CASE), "").replace(Regex("""\s*#\d+"""), "").trim().lowercase()
                                    b == baseLang && !it.language.contains("[CC]", ignoreCase = true)
                                }
                                val alreadyHasCc = collectedSubtitles.any {
                                    val b = it.language.replace(Regex("""\s*\[CC\]""", RegexOption.IGNORE_CASE), "").replace(Regex("""\s*#\d+"""), "").trim().lowercase()
                                    b == baseLang && it.language.contains("[CC]", ignoreCase = true)
                                }

                                val isDuplicateVariant = (isCc && alreadyHasCc) || (!isCc && alreadyHasRegular)
                                if (!isDuplicateVariant && collectedSubtitles.none { it.url == emission.track.url }) {
                                    collectedSubtitles.add(emission.track)
                                    streamResult = StreamResult(collectedStreams, collectedSubtitles)
                                    val opt = SubtitleOption(
                                        id = "sub_${collectedSubtitles.size}",
                                        label = emission.track.language,
                                        language = emission.track.language,
                                        url = emission.track.url,
                                        headers = emission.track.headers
                                    )
                                    // Subtitles stay OFF until picked.
                                    foundExternalSubtitles.add(emission.track)
                                    _uiState.update { state ->
                                        state.copy(
                                            availableSubtitles = (state.availableSubtitles + opt).distinctBy { it.url ?: it.id }
                                        )
                                    }
                                }
                            }
                            is com.netvio.core.model.StreamEmission.StatusUpdate -> {
                                android.util.Log.d("PlayerViewModel", "StatusUpdate [${emission.serverName}]: ${emission.message}")
                            }
                        }
                    }

                if (!hasStartedPlayback && _uiState.value.availableServers.isEmpty()) {
                    if (isTv) {
                        val curSeason = season ?: 1
                        val curEpisode = episode ?: 1
                        val backupEp = loadedEpisodes.firstOrNull { it.seasonNumber == curSeason && it.episodeNumber == curEpisode }
                            ?: run {
                                try {
                                    val detail = repository.getDetails(mediaId, type, provider, preferredSeason = curSeason)
                                    currentLoadedDetail = detail
                                    loadedEpisodes = detail.episodes
                                    detail.episodes.firstOrNull { it.seasonNumber == curSeason && it.episodeNumber == curEpisode }
                                } catch (_: Exception) { null }
                            }

                        if (backupEp != null && backupEp.data.isNotBlank() && backupEp.data != targetEpisodeData) {
                            android.util.Log.i("PlayerViewModel", "Retrying getStreamFlow with fresh episode data for S${curSeason}E$curEpisode")
                            if (consumedPreloadedStreams.isNotEmpty()) {
                    val preloadedBatch = consumedPreloadedStreams
                    consumedPreloadedStreams = emptyList()
                    val preloadedOptions = preloadedBatch.mapIndexed { idx, s ->
                        collectedStreams.add(s)
                        createServerSourceOption(
                            s = s,
                            sIndex = idx + 1,
                            originalLanguage = currentOriginalLanguage,
                            mediaType = currentType,
                            hasDebrid = hasDebrid
                        )
                    }
                    streamResult = StreamResult(collectedStreams, collectedSubtitles)
                    val sortedPreloaded = deduplicateAndSortServers(preloadedOptions, hasDebrid = hasDebrid)
                    val bestPreloaded = pickBestAutoPlayCandidate(sortedPreloaded)
                    if (bestPreloaded != null) {
                        hasStartedPlayback = true
                        playbackStartTimestampMs = System.currentTimeMillis()
                        withContext(Dispatchers.Main) {
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    userError = null,
                                    errorMessage = null,
                                    availableServers = sortedPreloaded,
                                    selectedServer = bestPreloaded
                                )
                            }
                            playStreamSource(bestPreloaded.streamSource, collectedSubtitles, seekToPosition = resumePosition)
                        }
                        rebuildUnifiedQualityOptions()
                    }
                }

                repository.getStreamFlow(
                                episodeData = backupEp.data,
                                providerName = provider,
                                mediaType = candidateMediaType,
                                imdbId = candidateImdbId,
                                title = streamTitle,
                                year = currentYear,
                                originalLanguage = currentOriginalLanguage
                            )
                                .collect { emission ->
                                    when (emission) {
                                        is com.netvio.core.model.StreamEmission.SourceFound -> {
                                            if (!this@launch.isActive) return@collect
                                            val s = emission.source
                                            collectedStreams.add(s)
                                            streamResult = StreamResult(collectedStreams, collectedSubtitles)
                                            val sIndex = collectedStreams.size
                                            val option = createServerSourceOption(
                                                s = s,
                                                sIndex = sIndex,
                                                originalLanguage = currentOriginalLanguage,
                                                mediaType = currentType,
                                                hasDebrid = hasDebrid
                                            )
                                            if (!this@launch.isActive) return@collect
                                            _uiState.update { state ->
                                                if (!this@launch.isActive) return@update state
                                                val updatedList = deduplicateAndSortServers(state.availableServers + option, hasDebrid = hasDebrid)
                                                val updatedSelected = updatedList.find { it.id == state.selectedServer?.id }
                                                    ?: updatedList.find { computeTransportKey(it.streamSource) == state.selectedServer?.let { s -> computeTransportKey(s.streamSource) } }
                                                    ?: state.selectedServer
                                                    ?: option
                                                state.copy(availableServers = updatedList, selectedServer = updatedSelected)
                                            }
                                            if (!this@launch.isActive) return@collect
                                            val top8 = _uiState.value.availableServers.take(8)
                                            if (top8.any { it.id == option.id }) {
                                                probeServerLatency(option)
                                            }
                                            // Pre-selected stream (long-press picker): same match
                                            // check as the main collect, ahead of auto-pick.
                                            playPreselectedIfMatch(option, collectedSubtitles, resumePosition)
                                            val curSelected = _uiState.value.selectedServer
                                            val needsStart = preselectedStreamKey == null && !userExplicitServerSelection && (!hasStartedPlayback || (_uiState.value.smartFailoverEnabled && (_uiState.value.errorMessage != null || _uiState.value.userError != null || (curSelected != null && curSelected.id in failedServerIds))))
                                            if (needsStart && !option.isCloudStream) {
                                                val targetServer = _uiState.value.availableServers.firstOrNull { it.id !in failedServerIds && !it.isCloudStream } ?: option
                                                val wasStarted = hasStartedPlayback
                                                hasStartedPlayback = true
                                                withContext(Dispatchers.Main) {
                                                    val carryPos = if (wasStarted) {
                                                        resolveResumePositionForSwitch()
                                                            .takeIf { it > 0L }
                                                            ?: resumePosition
                                                    } else {
                                                        resumePosition
                                                    }
                                                    _uiState.update { it.copy(isLoading = false, userError = null, errorMessage = null, onlyCloudStreamsFound = false, selectedServer = targetServer) }
                                                    playStreamSource(targetServer.streamSource, collectedSubtitles, seekToPosition = carryPos)
                                                }
                                                if (isExternalSubtitlesEnabled && collectedSubtitles.isEmpty()) {
                                                    launch(Dispatchers.IO) {
                                                        autoFetchExternalSubtitlesIfNeeded(title ?: mediaId, season, episode)
                                                    }
                                                }
                                            }
                                        }
                                        is com.netvio.core.model.StreamEmission.SubtitleFound -> {
                                            val rawLang = emission.track.language.trim()
                                            val isCc = rawLang.contains("[CC]", ignoreCase = true)
                                            val baseLang = rawLang.replace(Regex("""\s*\[CC\]""", RegexOption.IGNORE_CASE), "").replace(Regex("""\s*#\d+"""), "").trim().lowercase()

                                            val alreadyHasRegular = collectedSubtitles.any {
                                                val b = it.language.replace(Regex("""\s*\[CC\]""", RegexOption.IGNORE_CASE), "").replace(Regex("""\s*#\d+"""), "").trim().lowercase()
                                                b == baseLang && !it.language.contains("[CC]", ignoreCase = true)
                                            }
                                            val alreadyHasCc = collectedSubtitles.any {
                                                val b = it.language.replace(Regex("""\s*\[CC\]""", RegexOption.IGNORE_CASE), "").replace(Regex("""\s*#\d+"""), "").trim().lowercase()
                                                b == baseLang && it.language.contains("[CC]", ignoreCase = true)
                                            }

                                            val isDuplicateVariant = (isCc && alreadyHasCc) || (!isCc && alreadyHasRegular)
                                            if (!isDuplicateVariant && collectedSubtitles.none { it.url == emission.track.url }) {
                                                collectedSubtitles.add(emission.track)
                                                streamResult = StreamResult(collectedStreams, collectedSubtitles)
                                                val opt = SubtitleOption(
                                                    id = "sub_${collectedSubtitles.size}",
                                                    label = emission.track.language,
                                                    language = emission.track.language,
                                                    url = emission.track.url,
                                                    headers = emission.track.headers
                                                )
                                                foundExternalSubtitles.add(emission.track)
                                                _uiState.update { state ->
                                                    state.copy(
                                                        availableSubtitles = (state.availableSubtitles + opt).distinctBy { it.url ?: it.id }
                                                    )
                                                }
                                            }
                                        }
                                        is com.netvio.core.model.StreamEmission.StatusUpdate -> {}
                                    }
                                }
                        }
                    }
                }

                if (fastStartJob?.isActive == true) {
                    fastStartJob?.join()
                }

                if (!hasStartedPlayback && _uiState.value.availableServers.isNotEmpty()) {
                    val hasDebrid = isUserDebridActive()
                    val prefQualityStr = preferencesRepository.defaultQuality.firstOrNull() ?: "Auto"
                    val prefHeight = qualityPreferenceHeight(prefQualityStr)
                    // Pre-selected stream (long-press picker): if the picked stream arrived
                    // but never matched during the collect (e.g. it came from the retry
                    // flow), play it here. A stale key degrades gracefully to best-server
                    // auto-pick.
                    val preselectedKey = preselectedStreamKey
                    val preselectedServer = preselectedKey?.let { key ->
                        _uiState.value.availableServers.firstOrNull { matchesPreselectedStreamKey(it.streamSource, key) }
                    }
                    val bestServer = preselectedServer
                        ?: pickBestAutoPlayCandidate(_uiState.value.availableServers)
                    if (bestServer != null) {
                        if (preselectedServer != null) userExplicitServerSelection = true
                        this@PlayerViewModel.preselectedStreamKey = null
                        hasStartedPlayback = true
                        withContext(Dispatchers.Main) {
                            _uiState.update { it.copy(isLoading = false, userError = null, errorMessage = null, onlyCloudStreamsFound = false, selectedServer = bestServer) }
                            playStreamSource(bestServer.streamSource, collectedSubtitles, seekToPosition = resumePosition)
                        }
                    } else if (_uiState.value.availableServers.any { it.isCloudStream } && _uiState.value.availableServers.none { !it.isCloudStream }) {
                        // Owner spec: never auto-play download-style cloud streams — open Sources so user chooses explicitly
                        withContext(Dispatchers.Main) {
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    isBuffering = false,
                                    userError = null,
                                    errorMessage = null,
                                    onlyCloudStreamsFound = true,
                                    activeSidePanel = PlayerSidePanelType.SOURCES,
                                    controlsVisible = true
                                )
                            }
                            showToast("Only cloud download streams found — pick one manually")
                        }
                    }
                }

                // Waiting-for-recovery with the stream job
                // finished: no more sources are coming, end
                // in the error screen, not a forever spinner.
                if (hasStartedPlayback && _uiState.value.isLoading &&
                    (_uiState.value.selectedServer?.id in failedServerIds ||
                        _uiState.value.userError != null ||
                        _uiState.value.errorMessage != null)
                ) {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            isBuffering = false,
                            userError =
                                com.netvio.ui.util.UserError
                                    .SourceUnavailable,
                            errorMessage = null
                        )
                    }
                }

                if (!hasStartedPlayback && _uiState.value.availableServers.isEmpty()) {
                    android.util.Log.w("PlayerViewModel", "getStreamFlow yielded 0 streams for $targetEpisodeData")
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            userError = com.netvio.ui.util.UserError.NoSources,
                            errorMessage = null
                        )
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) {
                    throw e
                }
                android.util.Log.w("PlayerViewModel", "Stream extraction failed for $targetEpisodeData", e)
                if (!hasStartedPlayback && _uiState.value.selectedServer == null && _uiState.value.availableServers.isEmpty() && !_uiState.value.isPlaying) {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            userError = e.toUserError(),
                            errorMessage = null
                        )
                    }
                }
            } finally {
                _uiState.update { it.copy(isSearchingStreams = false) }
            }
        }
    }

    private fun looksLikeHlsUrl(
        url: String,
        headers: Map<String, String> = emptyMap(),
        responseHeaders: Map<String, String> = emptyMap()
    ): Boolean {
        val lower = url.lowercase()
        val cleanPath = lower.substringBefore('?').substringBefore('#')
        if (cleanPath.endsWith(".m3u8") || cleanPath.endsWith(".m3u")) return true
        if (lower.contains(".m3u8") || lower.contains("%2em3u8") || lower.contains("/hls/") || lower.contains("/hls?") || lower.contains("/hls") ||
            lower.contains("format=hls") || lower.contains("type=hls") || lower.contains("output=hls") ||
            lower.contains("format=m3u8") || lower.contains("type=m3u8") ||
            lower.contains("playlist.m3u8") || lower.contains("master.m3u8") ||
            lower.contains("mime=application%2f") || lower.contains("mpegurl")) {
            return true
        }
        val contentType = (responseHeaders["Content-Type"]
            ?: headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value)?.lowercase()
        if (contentType != null && (contentType.contains("mpegurl") || contentType.contains("m3u8") || contentType.contains("application/vnd.apple"))) {
            return true
        }
        return false
    }

    private fun isDashStream(url: String, container: com.netvio.core.model.StreamContainer? = null): Boolean {
        if (container == com.netvio.core.model.StreamContainer.MKV ||
            container == com.netvio.core.model.StreamContainer.MP4 ||
            container == com.netvio.core.model.StreamContainer.WEBM
        ) return false
        val urlLower = url.lowercase()
        val path = urlLower.substringBefore('?')
        return urlLower.contains(".mpd") ||
                urlLower.contains("format=mpd") ||
                urlLower.contains("type=mpd") ||
                path.contains("/dash/") ||
                path.endsWith("/dash")
    }

    private fun extractP2pStreamRequest(
        rawUrl: String?,
        fallbackInfoHash: String? = null,
        defaultFileIdx: Int? = null,
        defaultSeason: Int? = null,
        defaultEpisode: Int? = null,
        trackers: List<String> = emptyList()
    ): com.netvio.core.p2p.P2pStreamRequest? =
        com.netvio.core.p2p.extractP2pStreamRequest(rawUrl, fallbackInfoHash, defaultFileIdx, defaultSeason, defaultEpisode, trackers)

    private fun playStreamSource(
        source: StreamSource,
        subtitles: List<SubtitleTrack>,
        seekToPosition: Long? = null,
        isOffline: Boolean = false
    ) {
        try {
            com.netvio.core.network.PlayerPlaybackNetworking.cancelLoopbackPlaybackCalls()
        } catch (_: Throwable) {}
        sourcePrepJob?.cancel()
        sourcePrepJob = null
        fastStartJob?.cancel()
        fastStartJob = null
        loadToken++
        val prepToken = loadToken
        attemptedSoftwareFallbackForCurrentSource = false
        attemptedFfmpegAudioFallbackForCurrentSource = false
        downgradedToCompatibilityModeForCurrentSource = false
        awaitingReadySettle = false
        readySettleElapsedMs = 0L
        unseekableNoticeShown = false
        shorterCutNoticeShown = false
        _uiState.update { it.copy(userError = null, errorMessage = null) }

        val cs3Ref = com.netvio.core.util.parseCs3AddonId(source.addonId)
        currentCanonicalStream = com.netvio.core.model.CanonicalStream(
            mediaId = currentMediaId.orEmpty(),
            title = _uiState.value.mediaTitle,
            uri = source.url,
            headers = source.headers,
            responseHeaders = source.responseHeaders,
            quality = source.resolutionLabel.ifBlank { source.quality }.ifBlank { "Auto" },
            isM3u8 = source.isM3u8,
            repoId = cs3Ref?.let { ref ->
                com.netvio.core.cs3.Cs3Manager.plugins.value
                    .firstOrNull { it.id == ref.pluginId }?.repoUrl
            },
            pluginId = cs3Ref?.pluginId ?: currentProvider
        )

        val cleanUrl = source.url.trim()
        val isHttp = cleanUrl.startsWith("http://", ignoreCase = true) || cleanUrl.startsWith("https://", ignoreCase = true)
        val isTorrent = cleanUrl.startsWith("magnet:", ignoreCase = true) ||
                cleanUrl.startsWith("torrent://", ignoreCase = true) ||
                cleanUrl.startsWith("torrent:", ignoreCase = true) ||
                com.netvio.core.p2p.extractP2pStreamRequest(cleanUrl, source.infoHash) != null
        val isP2pOrTorrent = isTorrent || (_uiState.value.selectedServer?.isTorrent == true) || !source.infoHash.isNullOrBlank()

        if (!isOffline && !userExplicitServerSelection && !isP2pOrTorrent) {
            val selServer = _uiState.value.selectedServer
            val cachedLatency = probedLatencies[source.url]
            val isUnwatchable = selServer?.healthCategory == ServerHealthCategory.UNWATCHABLE ||
                    cachedLatency?.healthCategory == ServerHealthCategory.UNWATCHABLE
            if (isUnwatchable) {
                if (selServer != null) failedServerIds.add(selServer.id)
                triggerFailover("Source unreachable")
                return
            }
        }

        if (!isTorrent && !source.url.startsWith("http://127.0.0.1") && !source.url.startsWith("http://localhost") && !source.url.startsWith("http://[::1]")) {
            try {
                com.netvio.core.p2p.P2pStreamingEngine.stopStream()
            } catch (_: Throwable) {}
            p2pStateJob?.cancel()
            p2pStateJob = null
            clearP2pTelemetry()
        }

        val urlLower = source.url.lowercase()
        val isLoopback = urlLower.contains("://127.0.0.1") || urlLower.contains("://localhost") || urlLower.contains("://[::1]")
        val isLive = source.isLive || currentType == MediaType.LIVE_TV || isCurrentLiveStream
        val isAmbiguousHttp = isHttp && !isLoopback && !isLive && !source.isM3u8 &&
                !urlLower.contains(".m3u8") &&
                !urlLower.contains(".mpd") &&
                !urlLower.contains(".mp4") &&
                !urlLower.contains(".mkv") &&
                !urlLower.contains(".webm")
        val isAddonStream = (!source.addonId.isNullOrBlank() || !source.addonName.isNullOrBlank() || isTorrent) && !isLoopback

        if (isTorrent || isAmbiguousHttp || isAddonStream) {
            sourcePrepJob = viewModelScope.launch {
                ensureActive()
                // Prep is loading from the start, so the
                // stall watchdog cannot fire on the previous
                // source's state mid-prep.
                _uiState.update {
                    it.copy(
                        isLoading = true,
                        isBuffering = playWhenReadyIntent
                    )
                }
                var currentSource = source

                // 1. Debrid unrestrict for magnets or info hashes
                if (isTorrent) {
                    _uiState.update { it.copy(isLoading = true, isBuffering = true) }
                    val debridEnabled = preferencesRepository.debridEnabled.firstOrNull() ?: false
                    val activeProviderStr = if (debridEnabled) preferencesRepository.activeDebridProvider.firstOrNull() ?: "NONE" else "NONE"
                    val pType = com.netvio.core.debrid.DebridProviderType.fromId(activeProviderStr)
                    var apiKey = if (!debridEnabled) "" else when (pType) {
                        com.netvio.core.debrid.DebridProviderType.REAL_DEBRID -> preferencesRepository.realDebridApiKey.firstOrNull() ?: ""
                        com.netvio.core.debrid.DebridProviderType.ALL_DEBRID -> preferencesRepository.allDebridApiKey.firstOrNull() ?: ""
                        com.netvio.core.debrid.DebridProviderType.TORBOX -> preferencesRepository.torBoxApiKey.firstOrNull() ?: ""
                        com.netvio.core.debrid.DebridProviderType.NONE -> ""
                    }
                    var effectiveProvider = pType
                    if (debridEnabled && apiKey.isBlank()) {
                        val rdKey = preferencesRepository.realDebridApiKey.firstOrNull() ?: ""
                        if (rdKey.isNotBlank()) {
                            apiKey = rdKey
                            effectiveProvider = com.netvio.core.debrid.DebridProviderType.REAL_DEBRID
                        }
                    }

                    val allowP2p = com.netvio.core.p2p.P2pSettingsRepository.isP2pEnabled()
                    if (apiKey.isBlank()) {
                        if (!allowP2p) {
                            val err = "P2P streams are disabled in settings (configure Debrid or enable P2P)"
                            val srv = _uiState.value.selectedServer
                            if (srv != null) failedServerIds.add(srv.id)
                            if (_uiState.value.smartFailoverEnabled) {
                                triggerFailover(err)
                            } else {
                                showToast(err)
                                _uiState.update { it.copy(isLoading = false, isBuffering = false, userError = com.netvio.ui.util.UserError.SourceUnavailable, errorMessage = err) }
                            }
                            return@launch
                        }
                        // Route through P2P Streaming Engine when no Debrid key is present
                        val p2pRequest = extractP2pStreamRequest(
                            rawUrl = currentSource.url,
                            fallbackInfoHash = currentSource.infoHash,
                            defaultFileIdx = currentSource.fileIdx,
                            defaultSeason = currentSource.season,
                            defaultEpisode = currentSource.episode,
                            trackers = currentSource.trackers
                        )
                        if (p2pRequest == null) {
                            val err = "Real-Debrid API Key required or invalid torrent link"
                            val srv = _uiState.value.selectedServer
                            if (srv != null) failedServerIds.add(srv.id)
                            if (_uiState.value.smartFailoverEnabled) {
                                triggerFailover(err)
                            } else {
                                showToast(err)
                                _uiState.update { it.copy(isLoading = false, isBuffering = false, userError = com.netvio.ui.util.UserError.SourceUnavailable, errorMessage = err) }
                            }
                            return@launch
                        }

                        try {
                            _uiState.update { it.copy(isLoading = true, isBuffering = true) }
                            com.netvio.core.p2p.P2pStreamingEngine.initialize(getApplication())
                            val loopbackUrl = kotlinx.coroutines.withTimeout(30_000L) {
                                com.netvio.core.p2p.P2pStreamingEngine.startStream(p2pRequest)
                            }
                            ensureActive()
                            observeP2pEngineState()
                            currentSource = currentSource.copy(url = loopbackUrl)
                        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                            try { com.netvio.core.p2p.P2pStreamingEngine.stopStream(evictTorrent = true) } catch (_: Throwable) {}
                            val err = "No active P2P peers found — try a Direct server, a higher-seed source, or connect Debrid in Settings."
                            val srv = _uiState.value.selectedServer
                            if (srv != null) failedServerIds.add(srv.id)
                            if (_uiState.value.smartFailoverEnabled) {
                                triggerFailover(err)
                            } else {
                                showToast(err)
                                _uiState.update { it.copy(isLoading = false, isBuffering = false, userError = com.netvio.ui.util.UserError.SourceUnavailable, errorMessage = err) }
                            }
                            return@launch
                        } catch (e: Exception) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            val err = e.message ?: "Failed to start P2P stream"
                            val srv = _uiState.value.selectedServer
                            if (srv != null) failedServerIds.add(srv.id)
                            if (_uiState.value.smartFailoverEnabled) {
                                triggerFailover(err)
                            } else {
                                showToast(err)
                                _uiState.update { it.copy(isLoading = false, isBuffering = false, userError = com.netvio.ui.util.UserError.SourceUnavailable, errorMessage = err) }
                            }
                            return@launch
                        }
                    } else {
                        val resolveResult = withContext(Dispatchers.IO) {
                            com.netvio.core.debrid.DebridManager.getInstance().resolveStream(
                                providerType = effectiveProvider,
                                apiKey = apiKey,
                                linkOrMagnet = currentSource.url,
                                fileIdx = currentSource.fileIdx,
                                season = currentSource.season,
                                episode = currentSource.episode,
                                originalResolutionLabel = currentSource.resolutionLabel.takeIf { it.isNotBlank() && !it.equals("Auto", ignoreCase = true) },
                                originalQuality = currentSource.quality.takeIf { it.isNotBlank() && !it.equals("Auto", ignoreCase = true) }
                            )
                        }
                        ensureActive()

                        if (resolveResult.isSuccess) {
                            val resolved = resolveResult.getOrThrow()
                            currentSource = resolved.copy(
                                addonId = currentSource.addonId,
                                addonName = currentSource.addonName,
                                container = if (currentSource.container != com.netvio.core.model.StreamContainer.AUTO) currentSource.container else resolved.container
                            )
                        } else {
                            // If Debrid resolution fails, attempt fallback to native P2P controller only if P2P is allowed
                            val p2pRequest = if (allowP2p) {
                                extractP2pStreamRequest(
                                    rawUrl = currentSource.url,
                                    fallbackInfoHash = currentSource.infoHash,
                                    defaultFileIdx = currentSource.fileIdx,
                                    defaultSeason = currentSource.season,
                                    defaultEpisode = currentSource.episode,
                                    trackers = currentSource.trackers
                                )
                            } else null
                            if (p2pRequest != null) {
                                try {
                                    com.netvio.core.p2p.P2pStreamingEngine.initialize(getApplication())
                                    val loopbackUrl = kotlinx.coroutines.withTimeout(30_000L) {
                                        com.netvio.core.p2p.P2pStreamingEngine.startStream(p2pRequest)
                                    }
                                    ensureActive()
                                    observeP2pEngineState()
                                    currentSource = currentSource.copy(url = loopbackUrl)
                                } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                                    try { com.netvio.core.p2p.P2pStreamingEngine.stopStream(evictTorrent = true) } catch (_: Throwable) {}
                                    val err = "No active P2P peers found — try a Direct server, a higher-seed source, or connect Debrid in Settings."
                                    val srv = _uiState.value.selectedServer
                                    if (srv != null) failedServerIds.add(srv.id)
                                    if (_uiState.value.smartFailoverEnabled) {
                                        triggerFailover(err)
                                    } else {
                                        showToast(err)
                                        _uiState.update { it.copy(isLoading = false, isBuffering = false, userError = com.netvio.ui.util.UserError.SourceUnavailable, errorMessage = err) }
                                    }
                                    return@launch
                                } catch (p2pErr: Exception) {
                                    if (p2pErr is kotlinx.coroutines.CancellationException) throw p2pErr
                                    val err = resolveResult.exceptionOrNull()?.message ?: "Debrid resolution failed"
                                    val srv = _uiState.value.selectedServer
                                    if (srv != null) failedServerIds.add(srv.id)
                                    if (_uiState.value.smartFailoverEnabled) {
                                        triggerFailover(err)
                                    } else {
                                        showToast("Debrid resolution failed: $err")
                                        _uiState.update { it.copy(isLoading = false, isBuffering = false, userError = com.netvio.ui.util.UserError.SourceUnavailable, errorMessage = err) }
                                    }
                                    return@launch
                                }
                            } else {
                                val err = resolveResult.exceptionOrNull()?.message
                                    ?: if (!allowP2p) "Debrid failed (P2P fallback disabled)" else "Unknown Debrid error"
                                val srv = _uiState.value.selectedServer
                                if (srv != null) failedServerIds.add(srv.id)
                                if (_uiState.value.smartFailoverEnabled) {
                                    triggerFailover(err)
                                } else {
                                    showToast(if (!allowP2p) err else "Debrid resolution failed: $err")
                                    _uiState.update { it.copy(isLoading = false, isBuffering = false, userError = com.netvio.ui.util.UserError.SourceUnavailable, errorMessage = err) }

                                }
                                return@launch
                            }
                        }
                    }
                }

                // 2. Active HEAD probe and byte-sniffing for ambiguous HTTP URLs to detect HLS/DASH playlists
                val effectiveUrlLower = currentSource.url.lowercase()
                val isEffectiveLoopback = effectiveUrlLower.contains("://127.0.0.1") ||
                        effectiveUrlLower.contains("://localhost") ||
                        effectiveUrlLower.contains("://[::1]")
                val isProbeLive = currentSource.isLive || currentType == MediaType.LIVE_TV || isCurrentLiveStream
                val needsCloudSeekProbe = SmartStreamSelection.classifyHostSeekTier(currentSource.url) == HostSeekTier.PROBE_REQUIRED &&
                        lookupProbedSeekability(currentSource.url) == null
                val hasKnownExtension = effectiveUrlLower.contains(".mp4") ||
                        effectiveUrlLower.contains(".mkv") ||
                        effectiveUrlLower.contains(".webm")
                if (!isEffectiveLoopback && !isProbeLive && currentSource.url.startsWith("http", ignoreCase = true) && !currentSource.isM3u8 &&
                    !effectiveUrlLower.contains(".m3u8") && !effectiveUrlLower.contains(".mpd") &&
                    (!hasKnownExtension || needsCloudSeekProbe)) {
                    val (cleanProbeUrl, rawProbeHeaders) = com.netvio.core.network.PlayerPlaybackNetworking.extractUrlAndInlineHeaders(currentSource.url, currentSource.headers)
                    val safeProbeHeaders = com.netvio.core.network.PlayerPlaybackNetworking.sanitizeHeaders(rawProbeHeaders)
                    var shouldPeekBytes = false
                    try {
                        val probeRequest = Request.Builder()
                            .url(cleanProbeUrl)
                            .head()
                            .apply {
                                safeProbeHeaders.forEach { (k, v) -> addHeader(k, v) }
                            }
                            .build()
                        val response = withContext(Dispatchers.IO) {
                            com.netvio.core.network.PlayerPlaybackNetworking.probeHttpClient.newCall(probeRequest).execute()
                        }
                        val statusCode = response.code
                        if (statusCode == 403) {
                            response.close()
                            shouldPeekBytes = true
                        } else if (!userExplicitServerSelection && (statusCode in listOf(404, 410) || statusCode >= 500)) {
                            response.close()
                            val selServer = _uiState.value.selectedServer
                            if (selServer != null) failedServerIds.add(selServer.id)
                            triggerFailover("Source unreachable")
                            return@launch
                        }

                        if (!shouldPeekBytes) {
                            val ct = response.header("Content-Type")?.lowercase() ?: ""
                            val headFinalUrlRaw = response.request.url.toString()
                            val finalUrl = headFinalUrlRaw.lowercase()
                            val isSuccessful = response.isSuccessful
                            val headStatus = response.code
                            val headAcceptRanges = response.header("Accept-Ranges")
                            val headContentRange = response.header("Content-Range")
                            val headContentType = response.header("Content-Type")
                            response.close()
                            if (isSuccessful && !ct.contains("text/html") && !ct.contains("mpegurl") && !ct.contains("m3u8")) {
                                val headSeekability = SmartStreamSelection.evaluateHttpSeekability(
                                    statusCode = headStatus,
                                    acceptRangesHeader = headAcceptRanges,
                                    contentRangeHeader = headContentRange,
                                    contentTypeHeader = headContentType,
                                    finalUrl = headFinalUrlRaw,
                                    wasRangeGet = false
                                )
                                recordProbedSeekability(currentSource.url, headSeekability)
                                if (headSeekability == SeekabilityStatus.UNKNOWN &&
                                    SmartStreamSelection.classifyHostSeekTier(headFinalUrlRaw) == HostSeekTier.PROBE_REQUIRED
                                ) {
                                    shouldPeekBytes = true
                                }
                            }

                            if (isSuccessful && ct.contains("text/html")) {
                                try {
                                    val resolver = com.netvio.core.browser.HeadlessWebResolver.getInstance(getApplication())
                                    val resolveRes = resolver.resolve(
                                        com.netvio.core.browser.BrowserResolveRequest(
                                            url = currentSource.url,
                                            headers = currentSource.headers,
                                            urlSniffRegex = Regex("""\.(?:m3u8|mpd|mp4|mkv)(?:\?|$|#)|(?:master|playlist|index)\.(?:m3u8|txt)|/hls/""", RegexOption.IGNORE_CASE),
                                            stopOnFirstMediaMatch = true,
                                            timeoutMs = 12000L
                                        )
                                    )
                                    val sniffed = resolveRes.sniffedMedia.firstOrNull { !it.isSubtitles } ?: resolveRes.sniffedMedia.firstOrNull()
                                    val sniffedUrl = sniffed?.url ?: resolveRes.sniffedUrls.firstOrNull()
                                    if (sniffedUrl != null) {
                                        val isHls = sniffedUrl.contains(".m3u8", ignoreCase = true) ||
                                                sniffedUrl.contains("/hls/", ignoreCase = true) ||
                                                sniffed?.mimeType?.contains("mpegurl", ignoreCase = true) == true
                                        currentSource = currentSource.copy(
                                            url = sniffedUrl,
                                            headers = currentSource.headers + (sniffed?.headers ?: emptyMap()),
                                            isM3u8 = isHls
                                        )
                                    }
                                } catch (_: Throwable) {}
                            }

                            val confirmedKnownFormat = isSuccessful && (
                                    ct.contains("video/mp4") || ct.contains("video/x-matroska") ||
                                    ct.contains("video/webm") || finalUrl.contains(".mp4") ||
                                    finalUrl.contains(".mkv") || finalUrl.contains(".webm")
                            )

                            if (isSuccessful && (ct.contains("mpegurl") || ct.contains("m3u8") || finalUrl.contains(".m3u8"))) {
                                currentSource = currentSource.copy(isM3u8 = true)
                            } else if (isSuccessful && (ct.contains("dash") || ct.contains("mpd") || finalUrl.contains(".mpd"))) {
                                currentSource = currentSource.copy(headers = currentSource.headers + ("Content-Type" to "application/dash+xml"))
                            } else if (!confirmedKnownFormat) {
                                shouldPeekBytes = true
                            }
                        }
                    } catch (e: Throwable) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        shouldPeekBytes = true
                    }

                    if (shouldPeekBytes && !currentSource.isM3u8) {
                        try {
                            val (cleanPeekUrl, rawPeekHeaders) = com.netvio.core.network.PlayerPlaybackNetworking.extractUrlAndInlineHeaders(currentSource.url, currentSource.headers)
                            val safePeekHeaders = com.netvio.core.network.PlayerPlaybackNetworking.sanitizeHeaders(rawPeekHeaders)
                            val peekRequest = Request.Builder()
                                .url(cleanPeekUrl)
                                .header("Range", "bytes=0-127")
                                .apply {
                                    safePeekHeaders.forEach { (k, v) ->
                                        if (!k.equals("Range", ignoreCase = true)) {
                                            addHeader(k, v)
                                        }
                                    }
                                }
                                .build()
                            val peekResponse = withContext(Dispatchers.IO) {
                                com.netvio.core.network.PlayerPlaybackNetworking.probeHttpClient.newCall(peekRequest).execute()
                            }
                            val peekStatusCode = peekResponse.code
                            if (!userExplicitServerSelection && (peekStatusCode in listOf(403, 404, 410) || peekStatusCode >= 500)) {
                                peekResponse.close()
                                val selServer = _uiState.value.selectedServer
                                if (selServer != null) failedServerIds.add(selServer.id)
                                triggerFailover("Source unreachable")
                                return@launch
                            }
                            val peekCt = peekResponse.header("Content-Type")?.lowercase() ?: ""
                            val peekFinalUrlRaw = peekResponse.request.url.toString()
                            val peekFinalUrl = peekFinalUrlRaw.lowercase()
                            if (!peekCt.contains("text/html") && !peekCt.contains("mpegurl") && !peekCt.contains("m3u8")) {
                                val headRangeHeader = peekResponse.header("Content-Range")
                                var peekSeekability = SmartStreamSelection.evaluateHttpSeekability(
                                    statusCode = peekStatusCode,
                                    acceptRangesHeader = peekResponse.header("Accept-Ranges"),
                                    contentRangeHeader = headRangeHeader,
                                    contentTypeHeader = peekResponse.header("Content-Type"),
                                    finalUrl = peekFinalUrlRaw,
                                    wasRangeGet = true,
                                    expectedRangeStart = 0L
                                )
                                if (peekSeekability == SeekabilityStatus.SEEKABLE &&
                                    SmartStreamSelection.classifyHostSeekTier(peekFinalUrlRaw) == HostSeekTier.PROBE_REQUIRED
                                ) {
                                    val parsedHead = SmartStreamSelection.parseStrictContentRange(headRangeHeader, expectedStart = 0L)
                                    if (parsedHead != null && parsedHead.total >= 65_536L) {
                                        peekSeekability = probeTailRangeSeekability(peekFinalUrlRaw, safePeekHeaders, parsedHead.total)
                                    }
                                }
                                recordProbedSeekability(currentSource.url, peekSeekability)
                            }
                            val peekBody = peekResponse.body
                            if (peekBody != null) {
                                val peekBytes = ByteArray(128)
                                val bytesRead = peekBody.byteStream().use { stream ->
                                    var total = 0
                                    while (total < 128) {
                                        val r = stream.read(peekBytes, total, 128 - total)
                                        if (r == -1) break
                                        total += r
                                    }
                                    total
                                }
                                peekResponse.close()
                                if (bytesRead > 0) {
                                    val peekText = String(peekBytes, 0, bytesRead, Charsets.UTF_8)
                                    val trimmed = peekText.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                                    if (peekCt.contains("text/html") || trimmed.startsWith("<!DOCTYPE", ignoreCase = true) || trimmed.startsWith("<html", ignoreCase = true)) {
                                        try {
                                            val resolver = com.netvio.core.browser.HeadlessWebResolver.getInstance(getApplication())
                                            val resolveRes = resolver.resolve(
                                                com.netvio.core.browser.BrowserResolveRequest(
                                                    url = currentSource.url,
                                                    headers = currentSource.headers,
                                                    urlSniffRegex = Regex("""\.(?:m3u8|mpd|mp4|mkv)(?:\?|$|#)|(?:master|playlist|index)\.(?:m3u8|txt)|/hls/""", RegexOption.IGNORE_CASE),
                                                    stopOnFirstMediaMatch = true,
                                                    timeoutMs = 12000L
                                                )
                                            )
                                            val sniffed = resolveRes.sniffedMedia.firstOrNull { !it.isSubtitles } ?: resolveRes.sniffedMedia.firstOrNull()
                                            val sniffedUrl = sniffed?.url ?: resolveRes.sniffedUrls.firstOrNull()
                                            if (sniffedUrl != null) {
                                                val isHls = sniffedUrl.contains(".m3u8", ignoreCase = true) ||
                                                        sniffedUrl.contains("/hls/", ignoreCase = true) ||
                                                        sniffed?.mimeType?.contains("mpegurl", ignoreCase = true) == true
                                                currentSource = currentSource.copy(
                                                    url = sniffedUrl,
                                                    headers = currentSource.headers + (sniffed?.headers ?: emptyMap()),
                                                    isM3u8 = isHls
                                                )
                                            }
                                        } catch (_: Throwable) {}
                                    } else if (trimmed.startsWith("#EXTM3U") || peekText.contains("#EXTM3U") || peekText.contains("#EXT-X-") ||
                                        peekCt.contains("mpegurl") || peekCt.contains("m3u8") || peekFinalUrl.contains(".m3u8")) {
                                        currentSource = currentSource.copy(isM3u8 = true)
                                    } else if (peekText.contains("<MPD", ignoreCase = true) || peekCt.contains("dash") || peekCt.contains("mpd") || peekFinalUrl.contains(".mpd")) {
                                        currentSource = currentSource.copy(headers = currentSource.headers + ("Content-Type" to "application/dash+xml"))
                                    }
                                }
                            } else {
                                peekResponse.close()
                                if (peekCt.contains("mpegurl") || peekCt.contains("m3u8") || peekFinalUrl.contains(".m3u8")) {
                                    currentSource = currentSource.copy(isM3u8 = true)
                                } else if (peekCt.contains("dash") || peekCt.contains("mpd") || peekFinalUrl.contains(".mpd")) {
                                    currentSource = currentSource.copy(headers = currentSource.headers + ("Content-Type" to "application/dash+xml"))
                                }
                            }
                        } catch (e: Throwable) {
                            if (e is kotlinx.coroutines.CancellationException) throw e
                            // Keep source as-is on peek failure
                        }
                    }
                }

                val (rawCleanUrl, inlineHeaders) = com.netvio.core.network.PlayerPlaybackNetworking.extractUrlAndInlineHeaders(
                    currentSource.url,
                    currentSource.headers
                )
                val cleanSeqUrl = rawCleanUrl.substringBefore('#')
                val sanitizedHeaders = com.netvio.core.network.PlayerPlaybackNetworking.sanitizeHeaders(inlineHeaders).toMutableMap()
                if (sanitizedHeaders.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                    sanitizedHeaders["User-Agent"] = AppUserAgent.get(getApplication())
                }
                currentSource = currentSource.copy(url = cleanSeqUrl, headers = sanitizedHeaders)

                val isExplicitVod = isOffline || currentType == MediaType.MOVIE || currentType == MediaType.TV_SERIES || currentType == MediaType.ANIME || currentEpisodeData != null
                val isLiveTv = if (isOffline) {
                    false
                } else if (isExplicitVod && !currentSource.isLive) {
                    false
                } else {
                    currentSource.isLive || currentType == MediaType.LIVE_TV ||
                            currentSource.url.contains("stremio_type:channel", ignoreCase = true) ||
                            currentSource.url.contains("stremio_type:tv_channel", ignoreCase = true) ||
                            currentSource.url.contains("stremio_type:live", ignoreCase = true)
                }
                isCurrentLiveStream = isLiveTv
                val effectiveSeek = if (isLiveTv) 0L else seekToPosition

                ensureActive()
                if (loadToken != prepToken) return@launch
                playStreamSourceInternal(currentSource, subtitles, effectiveSeek, isOffline)
            }
            return
        }

        val (rawCleanUrl, inlineHeaders) = com.netvio.core.network.PlayerPlaybackNetworking.extractUrlAndInlineHeaders(
            source.url,
            source.headers
        )
        val cleanSeqUrl = rawCleanUrl.substringBefore('#')
        val sanitizedHeaders = com.netvio.core.network.PlayerPlaybackNetworking.sanitizeHeaders(inlineHeaders).toMutableMap()
        if (sanitizedHeaders.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            sanitizedHeaders["User-Agent"] = AppUserAgent.get(getApplication())
        }
        val cleanSource = source.copy(url = cleanSeqUrl, headers = sanitizedHeaders)

        val isExplicitVod = isOffline || currentType == MediaType.MOVIE || currentType == MediaType.TV_SERIES || currentType == MediaType.ANIME || currentEpisodeData != null
        val isLiveTv = if (isOffline) {
            false
        } else if (isExplicitVod && !cleanSource.isLive) {
            false
        } else {
            cleanSource.isLive || currentType == MediaType.LIVE_TV ||
                    cleanSource.url.contains("stremio_type:channel", ignoreCase = true) ||
                    cleanSource.url.contains("stremio_type:tv_channel", ignoreCase = true) ||
                    cleanSource.url.contains("stremio_type:live", ignoreCase = true)
        }
        isCurrentLiveStream = isLiveTv
        val effectiveSeek = if (isLiveTv) 0L else seekToPosition
        playStreamSourceInternal(cleanSource, subtitles, effectiveSeek, isOffline)
    }

    private fun playStreamSourceInternal(
        source: StreamSource,
        subtitles: List<SubtitleTrack>,
        seekToPosition: Long? = null,
        isOffline: Boolean = false
    ) {
        val live = ensureController()
        activePlaybackSource = source
        activePlaybackSubtitles = subtitles
        activePlaybackIsOffline = isOffline
        // The new source reaches the controller below; from
        // here controller position/duration are this source's.
        awaitingSourceLoad = false
        // A pending debounced seek from the previous source
        // must not re-fire on this load: its target was
        // already carried into seekToPosition by the switch
        // paths, so firing again would apply it twice and
        // flip the guard to a user seek.
        seekDebounceJob?.cancel()
        suppressPauseSave = false
        loadingPauseIntent = false
        startupStallStartMs = null
        videoFrameRendered = false
        lastPlayerTracks = emptyList()
        loadStartedAtMs = System.currentTimeMillis()
        blackScreenFirstPosMs = -1L
        sustainedPlayMs = 0L
        continuousPlayTimeMs = 0L
        failedAudioTrackIds.clear()
        autoAudioAppliedForSourceUrl = null
        pendingDeferredSeekMs = null

        val cs3Ref = com.netvio.core.util.parseCs3AddonId(source.addonId)
        currentCanonicalStream = com.netvio.core.model.CanonicalStream(
            mediaId = currentMediaId.orEmpty(),
            title = _uiState.value.mediaTitle,
            uri = source.url,
            headers = source.headers,
            responseHeaders = source.responseHeaders,
            quality = source.resolutionLabel.ifBlank { source.quality }.ifBlank { "Auto" },
            isM3u8 = source.isM3u8,
            repoId = cs3Ref?.let { ref ->
                com.netvio.core.cs3.Cs3Manager.plugins.value
                    .firstOrNull { it.id == ref.pluginId }?.repoUrl
            },
            pluginId = cs3Ref?.pluginId ?: currentProvider
        )

        val mId = currentMediaId
        if (mId != null && !isOffline) {
            val mType = if (currentType == MediaType.TV_SERIES || currentType == MediaType.ANIME) "tv" else "movie"
            activeRefreshableSource = com.netvio.core.streams.RefreshableSource(
                scraperId = source.addonId ?: currentProvider ?: "tmdb",
                mediaType = mType,
                videoId = mId,
                season = _uiState.value.seasonNumber,
                episode = _uiState.value.episodeNumber,
                quality = source.resolutionLabel.ifBlank { null },
                host = try { java.net.URI(source.url).host } catch (_: Exception) { null },
                name = source.serverName.ifBlank { null },
                initialUrl = source.url,
                initialHeaders = source.headers,
                imdbId = currentImdbId,
                title = _uiState.value.mediaTitle
            )
        } else {
            activeRefreshableSource = null
        }

        // External subtitles ride the load request: both
        // engines list them in the subtitle panel, OFF
        // until picked. Found-online subs join the same list.
        val effectiveSubtitles =
            (subtitles + source.subtitles + foundExternalSubtitles)
                .distinctBy { it.url }
        val subtitleOptions = mutableListOf(SubtitleOption("off", "Off"))
        effectiveSubtitles.forEachIndexed { idx, sub ->
            subtitleOptions.add(
                SubtitleOption(
                    id = "sub_$idx",
                    label = sub.name.ifBlank { sub.language },
                    language = sub.language,
                    url = sub.url,
                    headers = sub.headers
                )
            )
        }

        // A subtitle the user already picked this session
        // carries over a source switch; otherwise the
        // default subtitle language auto-selects a matching
        // sidecar when a specific language is set (off/auto
        // stay off), unless the user explicitly turned
        // subtitles off in this title. Embedded matches are
        // picked in extractEngineTracks once tracks arrive.
        val prevSelectedSubtitle = _uiState.value.selectedSubtitle
        val defaultSubLang = userPreferredSubtitleLanguage
            .takeIf {
                it.isNotBlank() && it != "off" && it != "auto" &&
                    !userSubtitleOffExplicit
            }
        val initialSubtitle = if (prevSelectedSubtitle.id != "off") {
            subtitleOptions.find { it.url == prevSelectedSubtitle.url }
                ?: subtitleOptions.find {
                    !it.language.isNullOrBlank() &&
                        it.language.equals(
                            prevSelectedSubtitle.language,
                            ignoreCase = true
                        )
                }
                ?: subtitleOptions.find {
                    it.label.equals(prevSelectedSubtitle.label, ignoreCase = true)
                }
                ?: SubtitleOption("off", "Off")
        } else if (defaultSubLang != null) {
            subtitleOptions.firstOrNull { opt ->
                opt.url != null && (
                    PlaybackLanguageOptions.matchesLanguage(
                        opt.language, defaultSubLang
                    ) || PlaybackLanguageOptions.matchesLanguage(
                        opt.label, defaultSubLang
                    )
                    )
            } ?: SubtitleOption("off", "Off")
        } else {
            SubtitleOption("off", "Off")
        }
        if (initialSubtitle.id != "off") {
            subtitleAutoAppliedForUrl = source.url
        }
        if (initialSubtitle.url != null) {
            loadSubtitleCues(initialSubtitle.url, initialSubtitle.headers)
        } else {
            activeSubtitleCues = emptyList()
            _currentSubtitleCue.value = null
            _currentSubtitleText.value = null
        }

        _uiState.update {
            it.copy(
                availableSubtitles = subtitleOptions,
                selectedSubtitle = initialSubtitle,
                availableAudioTracks = listOf(
                    AudioTrackOption("auto", "Auto (Default)", isAuto = true)
                ),
                selectedAudioTrack = AudioTrackOption(
                    "auto", "Auto (Default)", isAuto = true
                ),
                userError = null,
                errorMessage = null,
                isLoading = false,
                isBuffering = playWhenReadyIntent,
                isLiveStream = isCurrentLiveStream
            )
        }
        rebuildUnifiedQualityOptions()

        val (cleanUrl, inlineHeaders) =
            com.netvio.core.network.PlayerPlaybackNetworking
                .extractUrlAndInlineHeaders(source.url, source.headers)
        val requestHeaders =
            com.netvio.core.network.PlayerPlaybackNetworking
                .sanitizeHeaders(inlineHeaders).toMutableMap()
        if (requestHeaders.keys.none {
                it.equals("User-Agent", ignoreCase = true)
            }
        ) {
            requestHeaders["User-Agent"] = AppUserAgent.get(getApplication())
        }
        val playUrl = when {
            cleanUrl.startsWith("/") ->
                android.net.Uri.fromFile(java.io.File(cleanUrl)).toString()
            else -> cleanUrl.substringBefore('#')
        }
        val isLive = !isOffline && (source.isLive ||
            currentType == MediaType.LIVE_TV || isCurrentLiveStream)
        // Only an actual measured duration may clamp the
        // carried position (same-source reloads, offline
        // file). The metadata/saved expected duration is an
        // estimate that can sit minutes below the real cut;
        // clamping to it rewound an exact carry. A target
        // past the NEW source's real duration is pulled
        // back on READY/ENDED once that duration is known.
        val knownDurationMs = _uiState.value.durationMs
        val startMs = if (isLive) {
            0L
        } else if (knownDurationMs > 1_000L) {
            (seekToPosition ?: 0L).coerceIn(0L, knownDurationMs - 1_000L)
        } else {
            (seekToPosition ?: 0L).coerceAtLeast(0L)
        }
        clearSeekHold()
        if (startMs > 0L) {
            awaitingReadySettle = true
            readySettleElapsedMs = 0L
            resumeGuard.onSeekDispatched()
            armSeekHold(startMs, 0L)
            _uiState.update { it.copy(currentPositionMs = startMs) }
            updatePlaybackProgressState(positionMs = startMs)
        } else {
            _uiState.update { it.copy(currentPositionMs = 0L) }
            updatePlaybackProgressState(positionMs = 0L)
        }

        live.setAspectMode(aspectModeString(_uiState.value.aspectRatioMode))
        live.setSpeed(_uiState.value.playbackSpeed.coerceIn(0.25f, 3.0f))
        live.load(
            PlayerLoadRequest(
                url = playUrl,
                headers = requestHeaders,
                startMs = startMs,
                externalSubtitles = effectiveSubtitles.map { sub ->
                    ExternalSubtitle(
                        url = sub.url,
                        language = sub.language,
                        label = sub.name.ifBlank { sub.language },
                        mimeType = sub.mimeType,
                        headers = sub.headers
                    )
                },
                isLive = isLive,
                drm = source.drm?.let { drm ->
                    DrmConfig(
                        scheme = drm.scheme,
                        licenseUrl = drm.licenseUrl,
                        headers = drm.headers,
                        clearKeys = drm.clearKeys
                    )
                },
                userAgent = requestHeaders.entries.firstOrNull {
                    it.key.equals("User-Agent", ignoreCase = true)
                }?.value,
                playWhenReady = playWhenReadyIntent
            )
        )
        applySubtitleDelayToController(live)
        // A carried-over subtitle pick re-selects on the new
        // load once tracks arrive (see extractEngineTracks);
        // until then the controller keeps subtitles OFF.
    }

    private fun extractEngineTracks(tracks: List<PlayerTrack>) {
        // Audio panel: Auto + controller audio tracks.
        val detectedAudio = mutableListOf<AudioTrackOption>()
        detectedAudio.add(AudioTrackOption("auto", "Auto (Default)", isAuto = true))
        tracks.filter { it.kind == TrackKind.AUDIO }.forEach { track ->
            val lang = track.language?.takeIf {
                it.isNotBlank() && !it.equals("und", ignoreCase = true)
            }
            detectedAudio.add(
                AudioTrackOption(
                    id = "audio_${track.id}",
                    label = track.label,
                    language = lang,
                    isoCode = lang ?: "und",
                    displayName = track.label,
                    isSelected = track.selected,
                    engineTrackId = track.id,
                    isAuto = false
                )
            )
        }
        if (detectedAudio.size > 1) {
            val selected = detectedAudio.firstOrNull {
                it.isSelected && it.id !in failedAudioTrackIds
            } ?: detectedAudio.firstOrNull {
                !it.isAuto && it.id !in failedAudioTrackIds
            } ?: detectedAudio.first()
            _uiState.update {
                it.copy(
                    availableAudioTracks = detectedAudio.map { opt ->
                        opt.copy(isSelected = opt.id == selected.id)
                    },
                    selectedAudioTrack = selected
                )
            }
            applyPreferredTrackLanguages()
        }

        // Subtitle panel: Off + external sidecars (already
        // listed at load) + embedded controller tracks. External
        // subs also appear as controller tracks; attach their
        // controller id to the sidecar option instead of
        // listing them twice.
        val playerSubs = tracks.filter { it.kind == TrackKind.SUBTITLE }
        if (playerSubs.isNotEmpty()) {
            _uiState.update { state ->
                val external = state.availableSubtitles.filter { it.url != null }
                val merged = mutableListOf(SubtitleOption("off", "Off"))
                val claimedEngineIds = mutableSetOf<String>()
                external.forEach { opt ->
                    val match = playerSubs.firstOrNull { track ->
                        track.id !in claimedEngineIds && (
                            track.label.equals(opt.label, ignoreCase = true) ||
                                (!opt.language.isNullOrBlank() &&
                                    track.label.equals(
                                        opt.language,
                                        ignoreCase = true
                                    ))
                            )
                    }
                    if (match != null) claimedEngineIds.add(match.id)
                    merged.add(
                        if (match != null) {
                            opt.copy(engineTrackId = match.id)
                        } else {
                            opt
                        }
                    )
                }
                playerSubs.filter { it.id !in claimedEngineIds }
                    .forEach { track ->
                        merged.add(
                            SubtitleOption(
                                id = "eng_${track.id}",
                                label = "${track.label} (Embedded)",
                                language = track.language,
                                url = null,
                                engineTrackId = track.id
                            )
                        )
                    }
                // Keep found-online options that are not in
                // the current load request yet.
                state.availableSubtitles
                    .filter { opt ->
                        opt.url != null &&
                            merged.none { it.url == opt.url }
                    }
                    .forEach { merged.add(it) }
                // Duplicate subtitle labels get their track
                // id/index appended (panel rows unambiguous).
                val labelCounts = merged.filter { it.id != "off" }
                    .groupingBy { it.label }.eachCount()
                val disambiguated = merged.mapIndexed { idx, opt ->
                    if (opt.id != "off" &&
                        (labelCounts[opt.label] ?: 0) > 1
                    ) {
                        opt.copy(
                            label = "${opt.label} · #" +
                                (opt.engineTrackId ?: idx.toString())
                        )
                    } else {
                        opt
                    }
                }
                val selected = disambiguated.firstOrNull {
                    it.id == state.selectedSubtitle.id ||
                        (it.url != null && it.url == state.selectedSubtitle.url)
                } ?: state.selectedSubtitle
                state.copy(
                    availableSubtitles = disambiguated,
                    selectedSubtitle = selected
                )
            }

            // Carried-over user pick: re-select it on this
            // load if the controller has subtitles off.
            val picked = _uiState.value.selectedSubtitle
            val sourceUrl = activePlaybackSource?.url
            if (picked.id != "off" && sourceUrl != null &&
                subtitleReselectForUrl != sourceUrl &&
                playerSubs.none { it.selected }
            ) {
                val target = _uiState.value.availableSubtitles
                    .firstOrNull { it.id == picked.id }
                    ?.engineTrackId
                    ?: playerSubs.firstOrNull { track ->
                        track.label.equals(picked.label, ignoreCase = true) ||
                            (!picked.language.isNullOrBlank() &&
                                track.language.equals(
                                    picked.language,
                                    ignoreCase = true
                                ))
                    }?.id
                if (target != null) {
                    subtitleReselectForUrl = sourceUrl
                    controller?.selectTrack(target)
                }
            }
            // Subtitle Off syncs the controller: a default-
            // selected embedded track must not keep feeding
            // cues while the panel says Off.
            if (picked.id == "off" && playerSubs.any { it.selected }) {
                controller?.disableSubtitles()
            }
        }
        maybeAutoSelectDefaultSubtitle()

        rebuildUnifiedQualityOptions(tracks)
        updateMediaFormatInfo()
    }

    fun updateMediaFormatInfo() {
        val size = _videoSize.value
        val server = _uiState.value.selectedServer
        val serverName = server?.serverName ?: ""
        val resLabel = server?.resolutionLabel ?: ""
        val currentAudioLabel = _uiState.value.selectedAudioTrack.label
        val combinedMeta = listOfNotNull(
            serverName,
            server?.description,
            server?.hdrType,
            server?.audioFormat,
            resLabel,
            currentAudioLabel
        ).joinToString(" ")

        // Resolution: actual decoded dimensions first; fall
        // back to metadata parsing before frames arrive.
        val resolutionBadge = resolveAccurateResolutionBadge(
            decodedWidth = size?.width ?: 0,
            decodedHeight = size?.height ?: 0,
            selectedQualityHeight =
                _uiState.value.selectedQuality.height?.takeIf { it > 0 } ?: 0,
            fallbackMeta = combinedMeta
        )

        val isDv = combinedMeta.contains("Dolby Vision", ignoreCase = true) ||
            combinedMeta.matches(
                Regex(".*\\b(DV|DoVi)\\b.*", RegexOption.IGNORE_CASE)
            )
        val isHdr10Plus = combinedMeta.contains("HDR10+", ignoreCase = true)
        val isHdr10 = combinedMeta.contains("HDR10", ignoreCase = true)
        val isHlg = combinedMeta.contains("HLG", ignoreCase = true)
        val isGenericHdr = combinedMeta.contains("HDR", ignoreCase = true)
        val dynamicRangeBadge = when {
            isDv -> "DOLBY VISION"
            isHdr10Plus -> "HDR10+"
            isHdr10 -> "HDR10"
            isHlg -> "HLG HDR"
            isGenericHdr -> "HDR"
            else -> null
        }

        val channelCount = when {
            combinedMeta.contains("7.1", ignoreCase = true) -> 8
            combinedMeta.contains("5.1", ignoreCase = true) -> 6
            else -> 2
        }
        val isAtmos = combinedMeta.contains("Atmos", ignoreCase = true)
        val isDolbyAudio = isAtmos ||
            combinedMeta.contains("Dolby", ignoreCase = true) ||
            combinedMeta.contains("DDP", ignoreCase = true) ||
            combinedMeta.contains("AC3", ignoreCase = true) ||
            combinedMeta.contains("EAC3", ignoreCase = true)
        val audioBadge = when {
            isAtmos -> "DOLBY ATMOS"
            isDolbyAudio && channelCount >= 8 -> "DOLBY AUDIO 7.1"
            isDolbyAudio && channelCount >= 6 -> "DOLBY AUDIO 5.1"
            isDolbyAudio -> "DOLBY AUDIO"
            channelCount >= 8 -> "7.1 SURROUND"
            channelCount >= 6 -> "5.1 SURROUND"
            else -> null
        }

        _uiState.update {
            it.copy(
                mediaFormatInfo = MediaFormatInfo(
                    resolutionBadge = resolutionBadge,
                    dynamicRangeBadge = dynamicRangeBadge,
                    audioBadge = audioBadge,
                    hasDolbyVision = isDv,
                    hasDolbyAudio = isDolbyAudio,
                    hasAtmos = isAtmos,
                    hasHdr = isDv || isHdr10Plus || isHdr10 || isHlg ||
                        isGenericHdr
                )
            )
        }
    }

    private data class UrlProbeResult(
        val latencyMs: Long,
        val healthCategory: ServerHealthCategory,
        val seekability: SeekabilityStatus = SeekabilityStatus.UNKNOWN
    )

    private val probedLatencies = java.util.concurrent.ConcurrentHashMap<String, UrlProbeResult>()
    private val probedSeekability = java.util.concurrent.ConcurrentHashMap<String, SeekabilityStatus>()

    private fun recordProbedSeekability(url: String, seekability: SeekabilityStatus) {
        if (url.isBlank() || seekability == SeekabilityStatus.UNKNOWN) return
        probedSeekability[url] = seekability
        probedSeekability[normalizePlaybackUrl(url)] = seekability
    }

    private fun lookupProbedSeekability(url: String): SeekabilityStatus? {
        if (url.isBlank()) return null
        return probedSeekability[url]
            ?: probedSeekability[normalizePlaybackUrl(url)]
            ?: probedLatencies[url]?.seekability?.takeIf { it != SeekabilityStatus.UNKNOWN }
    }

    private fun probeServerLatency(option: ServerSourceOption) {
        val url = option.streamSource.url
        if (url.startsWith("file://") || url.startsWith("content://") || option.id == "offline_cache") {
            updateServerProbeResult(option.id, 0L, ServerHealthCategory.EXCELLENT, SeekabilityStatus.SEEKABLE)
            return
        }

        val cachedFast = probedLatencies[url]
        if (cachedFast != null) {
            updateServerProbeResult(option.id, cachedFast.latencyMs, cachedFast.healthCategory, cachedFast.seekability)
            return
        }
        if (!inFlightLatencyUrls.add(url)) return

        viewModelScope.launch(Dispatchers.IO) {
            try {
                probeSemaphore.withPermit {
                    val cachedAgain = probedLatencies[url]
                    if (cachedAgain != null) {
                        updateServerProbeResult(option.id, cachedAgain.latencyMs, cachedAgain.healthCategory, cachedAgain.seekability)
                        return@withPermit
                    }

                    val result = measureUrlLatency(
                        url = url,
                        headers = option.streamSource.headers,
                        seeders = option.seeders ?: option.streamSource.seeders,
                        isTorrent = option.isTorrent,
                        infoHash = option.streamSource.infoHash,
                        container = option.streamSource.container,
                        isLive = option.streamSource.isLive
                    )
                    probedLatencies[url] = result
                    recordProbedSeekability(url, result.seekability)
                    updateServerProbeResult(option.id, result.latencyMs, result.healthCategory, result.seekability)
                }
            } finally {
                inFlightLatencyUrls.remove(url)
            }
        }
    }

    fun probeAllPendingServers() {
        val servers = _uiState.value.availableServers
        servers.asSequence()
            .filter { option ->
                val url = option.streamSource.url
                !url.startsWith("file://") &&
                    !url.startsWith("content://") &&
                    option.id != "offline_cache" &&
                    probedLatencies[url] == null &&
                    url !in inFlightLatencyUrls
            }
            .take(24)
            .forEach { probeServerLatency(it) }
    }

    // P2P telemetry never outlives its stream: cleared on
    // stop, source/title change and exit so stale peer
    // counts/labels cannot show on a direct source.
    private fun clearP2pTelemetry() {
        lastP2pBufferProgress = 0f
        lastPeerCount = 0
        _uiState.update {
            if (!it.isP2pStream && it.p2pPhaseLabel == null &&
                it.p2pPeers == 0 && it.p2pSeeds == 0
            ) {
                it
            } else {
                it.copy(
                    isP2pStream = false,
                    p2pPeers = 0,
                    p2pSeeds = 0,
                    p2pDownloadSpeed = 0L,
                    p2pBufferProgress = 0f,
                    p2pPhaseLabel = null
                )
            }
        }
    }

    private fun observeP2pEngineState() {
        p2pStateJob?.cancel()
        p2pStateJob = viewModelScope.launch {
            com.netvio.core.p2p.P2pStreamingEngine.state.collect { st ->
                when (st) {
                    is com.netvio.core.p2p.P2pStreamingState.Streaming -> {
                        val phase = when {
                            st.peers == 0 && st.seeds == 0 -> "Searching DHT & trackers for peers..."
                            st.bufferProgress < 0.05f && st.downloadSpeed <= 0L -> "Retrieving torrent metadata..."
                            _uiState.value.isBuffering && _uiState.value.currentPositionMs == 0L && st.bufferProgress < 0.05f ->
                                if (st.seeds > 0) "Preparing stream index (${st.seeds} seeds)..." else "Preparing stream index..."
                            _uiState.value.isPlaying && !_uiState.value.isBuffering ->
                                "Streaming · ${st.peers} peers"
                            else -> "Pre-buffering video pieces · ${(st.bufferProgress * 100).toInt()}%"
                        }
                        _uiState.update {
                            it.copy(
                                isP2pStream = true,
                                p2pPeers = st.peers,
                                p2pSeeds = st.seeds,
                                p2pDownloadSpeed = st.downloadSpeed,
                                p2pBufferProgress = st.bufferProgress,
                                p2pPhaseLabel = phase
                            )
                        }
                    }
                    is com.netvio.core.p2p.P2pStreamingState.Connecting -> {
                        val phase = when {
                            st.peers == 0 && st.seeds == 0 -> "Searching DHT & trackers for peers..."
                            else -> "Retrieving torrent metadata..."
                        }
                        _uiState.update {
                            it.copy(
                                isP2pStream = true,
                                p2pPeers = st.peers,
                                p2pSeeds = st.seeds,
                                p2pDownloadSpeed = st.downloadSpeed,
                                p2pBufferProgress = 0f,
                                p2pPhaseLabel = phase
                            )
                        }
                    }
                    is com.netvio.core.p2p.P2pStreamingState.Error -> {
                        val err = st.message.ifBlank { "P2P streaming session error" }
                        showToast(err)
                        clearP2pTelemetry()
                        _uiState.update { it.copy(isLoading = false, isBuffering = false, errorMessage = err) }
                    }
                    is com.netvio.core.p2p.P2pStreamingState.Idle -> {
                        clearP2pTelemetry()
                    }
                }
            }
        }
    }

    private suspend fun measureUrlLatency(
        url: String,
        headers: Map<String, String>,
        seeders: Int? = null,
        isTorrent: Boolean = false,
        infoHash: String? = null,
        container: com.netvio.core.model.StreamContainer = com.netvio.core.model.StreamContainer.AUTO,
        isLive: Boolean = false
    ): UrlProbeResult = withContext(Dispatchers.IO) {
        val urlLower = url.lowercase()
        if (isLive || isCurrentLiveStream || currentType == MediaType.LIVE_TV) {
            return@withContext UrlProbeResult(100L, ServerHealthCategory.EXCELLENT, SeekabilityStatus.SEEKABLE)
        }
        if (isTorrent ||
            !infoHash.isNullOrBlank() ||
            extractP2pStreamRequest(url, infoHash) != null ||
            urlLower.startsWith("magnet:") ||
            urlLower.startsWith("torrent:") ||
            urlLower.startsWith("torrent://") ||
            urlLower.contains("127.0.0.1") ||
            urlLower.contains("localhost") ||
            urlLower.contains("[::1]")
        ) {
            val s = seeders ?: 0
            val (estLatency, cat) = when {
                s >= 10 -> 250L to ServerHealthCategory.AVERAGE
                else -> 500L to ServerHealthCategory.POOR
            }
            return@withContext UrlProbeResult(estLatency, cat, SeekabilityStatus.UNKNOWN)
        }

        val isAdaptiveKnown = container == com.netvio.core.model.StreamContainer.HLS ||
            container == com.netvio.core.model.StreamContainer.DASH ||
            urlLower.contains(".m3u8") ||
            urlLower.contains(".mpd")

        val (cleanTargetUrl, extractedHeaders) = com.netvio.core.network.PlayerPlaybackNetworking.extractUrlAndInlineHeaders(url, headers)
        val safeHeaders = com.netvio.core.network.PlayerPlaybackNetworking.sanitizeHeaders(extractedHeaders)
        val start = System.currentTimeMillis()
        var headResult: UrlProbeResult? = null
        val requiresStrictRangeProbe = !isAdaptiveKnown &&
            SmartStreamSelection.classifyHostSeekTier(cleanTargetUrl) == HostSeekTier.PROBE_REQUIRED

        if (!requiresStrictRangeProbe) {
            try {
                val req = Request.Builder()
                    .url(cleanTargetUrl)
                    .head()
                    .apply { safeHeaders.forEach { (k, v) -> header(k, v) } }
                    .build()

                com.netvio.core.network.PlayerPlaybackNetworking.probeHttpClient.newCall(req).execute().use { resp ->
                    if (resp.code == 405 || resp.code == 403 || resp.code == 501) {
                        throw java.io.IOException("HEAD ${resp.code} fallback to Range GET")
                    }
                    if (!resp.isSuccessful && resp.code !in 200..399) {
                        return@withContext UrlProbeResult(999L, ServerHealthCategory.UNWATCHABLE, SeekabilityStatus.UNKNOWN)
                    }
                    val duration = (System.currentTimeMillis() - start).coerceAtLeast(1L)
                    val cat = when {
                        duration <= 150L -> ServerHealthCategory.EXCELLENT
                        duration <= 350L -> ServerHealthCategory.AVERAGE
                        duration <= 700L -> ServerHealthCategory.POOR
                        else -> ServerHealthCategory.UNWATCHABLE
                    }
                    val headSeekability = if (isAdaptiveKnown) {
                        SeekabilityStatus.SEEKABLE
                    } else {
                        SmartStreamSelection.evaluateHttpSeekability(
                            statusCode = resp.code,
                            acceptRangesHeader = resp.header("Accept-Ranges"),
                            contentRangeHeader = resp.header("Content-Range"),
                            contentTypeHeader = resp.header("Content-Type"),
                            finalUrl = resp.request.url.toString(),
                            wasRangeGet = false
                        )
                    }
                    headResult = UrlProbeResult(duration, cat, headSeekability)
                }
            } catch (_: Exception) {
                // Fall through to lightweight Range GET below
            }

            headResult?.let { res ->
                if (isAdaptiveKnown || res.seekability != SeekabilityStatus.UNKNOWN) {
                    return@withContext res
                }
            }
        }

        // Lightweight Range GET: bytes=0-0 (+ tail verify on PROBE_REQUIRED hosts) to detect lying
        // HEAD responses, 200-ignoring-Range servers, and redirected hosts. Zero body is read.
        val call2 = try {
            val req2 = Request.Builder()
                .url(cleanTargetUrl)
                .header("Range", if (requiresStrictRangeProbe) "bytes=0-0" else "bytes=0-1")
                .apply { safeHeaders.forEach { (k, v) -> if (!k.equals("Range", ignoreCase = true)) header(k, v) } }
                .build()
            com.netvio.core.network.PlayerPlaybackNetworking.probeHttpClient.newCall(req2)
        } catch (_: Exception) {
            return@withContext headResult ?: UrlProbeResult(999L, ServerHealthCategory.UNWATCHABLE, SeekabilityStatus.UNKNOWN)
        }

        try {
            val start2 = System.currentTimeMillis()
            call2.execute().use { resp2 ->
                val duration = headResult?.latencyMs ?: (System.currentTimeMillis() - start2).coerceAtLeast(1L)
                if (resp2.code == 429 || resp2.code >= 500) {
                    call2.cancel()
                    return@withContext headResult ?: UrlProbeResult(duration, ServerHealthCategory.POOR, SeekabilityStatus.UNKNOWN)
                }
                if (!resp2.isSuccessful && resp2.code != 206 && resp2.code !in 200..399) {
                    call2.cancel()
                    return@withContext headResult ?: UrlProbeResult(999L, ServerHealthCategory.UNWATCHABLE, SeekabilityStatus.UNKNOWN)
                }
                val cat = headResult?.healthCategory ?: when {
                    duration <= 150L -> ServerHealthCategory.EXCELLENT
                    duration <= 350L -> ServerHealthCategory.AVERAGE
                    duration <= 700L -> ServerHealthCategory.POOR
                    else -> ServerHealthCategory.UNWATCHABLE
                }
                val finalUrl2 = resp2.request.url.toString()
                val contentRange2 = resp2.header("Content-Range")
                var seekability = if (isAdaptiveKnown) {
                    SeekabilityStatus.SEEKABLE
                } else {
                    SmartStreamSelection.evaluateHttpSeekability(
                        statusCode = resp2.code,
                        acceptRangesHeader = resp2.header("Accept-Ranges"),
                        contentRangeHeader = contentRange2,
                        contentTypeHeader = resp2.header("Content-Type"),
                        finalUrl = finalUrl2,
                        wasRangeGet = true,
                        expectedRangeStart = 0L
                    )
                }
                call2.cancel()
                if (seekability == SeekabilityStatus.SEEKABLE &&
                    !isAdaptiveKnown &&
                    (requiresStrictRangeProbe || SmartStreamSelection.classifyHostSeekTier(finalUrl2) == HostSeekTier.PROBE_REQUIRED)
                ) {
                    val parsedHead = SmartStreamSelection.parseStrictContentRange(contentRange2, expectedStart = 0L)
                    if (parsedHead != null && parsedHead.total >= 65_536L) {
                        seekability = probeTailRangeSeekability(finalUrl2, safeHeaders, parsedHead.total)
                    }
                }
                UrlProbeResult(duration, cat, seekability)
            }
        } catch (_: Exception) {
            call2.cancel()
            headResult ?: UrlProbeResult(999L, ServerHealthCategory.UNWATCHABLE, SeekabilityStatus.UNKNOWN)
        }
    }

    private suspend fun probeTailRangeSeekability(
        targetUrl: String,
        safeHeaders: Map<String, String>,
        totalBytes: Long
    ): SeekabilityStatus = withContext(Dispatchers.IO) {
        val tailStart = (totalBytes - 1024L).coerceAtLeast(1L)
        val tailEnd = (totalBytes - 1L).coerceAtLeast(tailStart)
        val call = try {
            val req = Request.Builder()
                .url(targetUrl)
                .header("Range", "bytes=$tailStart-$tailEnd")
                .apply { safeHeaders.forEach { (k, v) -> if (!k.equals("Range", ignoreCase = true)) header(k, v) } }
                .build()
            com.netvio.core.network.PlayerPlaybackNetworking.probeHttpClient.newCall(req)
        } catch (_: Exception) {
            return@withContext SeekabilityStatus.UNKNOWN
        }
        try {
            call.execute().use { resp ->
                if (resp.code == 429 || resp.code >= 500) {
                    call.cancel()
                    return@withContext SeekabilityStatus.UNKNOWN
                }
                val result = SmartStreamSelection.evaluateHttpSeekability(
                    statusCode = resp.code,
                    acceptRangesHeader = resp.header("Accept-Ranges"),
                    contentRangeHeader = resp.header("Content-Range"),
                    contentTypeHeader = resp.header("Content-Type"),
                    finalUrl = resp.request.url.toString(),
                    wasRangeGet = true,
                    expectedRangeStart = tailStart
                )
                call.cancel()
                result
            }
        } catch (_: Exception) {
            call.cancel()
            SeekabilityStatus.UNKNOWN
        }
    }

    private fun updateServerProbeResult(
        optionId: String,
        latencyMs: Long,
        category: ServerHealthCategory,
        seekability: SeekabilityStatus
    ) {
        _uiState.update { state ->
            var cloudChanged = false
            val updatedServers = state.availableServers.map { s ->
                if (s.id == optionId) {
                    val updatedCloud = when {
                        s.isTorrent || s.streamSource.isLive -> false
                        seekability == SeekabilityStatus.NON_SEEKABLE_CLOUD -> true
                        seekability == SeekabilityStatus.SEEKABLE -> false
                        else -> s.isCloudStream
                    }
                    if (updatedCloud != s.isCloudStream) cloudChanged = true
                    s.copy(
                        latencyMs = latencyMs,
                        healthCategory = category,
                        isCloudStream = updatedCloud
                    )
                } else s
            }
            val orderedServers = if (cloudChanged) {
                updatedServers.sortedBy { if (it.isCloudStream) 1 else 0 }
            } else {
                updatedServers
            }
            val isSelectedMatch = state.selectedServer?.id == optionId
            val updatedSelected = if (isSelectedMatch) {
                orderedServers.firstOrNull { it.id == optionId } ?: state.selectedServer?.copy(latencyMs = latencyMs, healthCategory = category)
            } else state.selectedServer

            val updatedQualities = if (isSelectedMatch) {
                state.availableQualities.map { q ->
                    q.copy(latencyMs = latencyMs, healthCategory = category)
                }
            } else state.availableQualities

            val updatedSelectedQuality = if (isSelectedMatch) {
                state.selectedQuality.copy(latencyMs = latencyMs, healthCategory = category)
            } else state.selectedQuality

            val onlyCloud = orderedServers.isNotEmpty() && orderedServers.none { !it.isCloudStream }
            state.copy(
                availableServers = orderedServers,
                selectedServer = updatedSelected,
                availableQualities = updatedQualities,
                selectedQuality = updatedSelectedQuality,
                onlyCloudStreamsFound = if (orderedServers.any { !it.isCloudStream }) false else (state.onlyCloudStreamsFound || onlyCloud)
            )
        }
        rebuildUnifiedQualityOptions()
    }

    private fun heightFromWidth(width: Int): Int = when {
        width >= 3800 -> 2160
        width >= 2500 -> 1440
        width >= 1900 -> 1080
        width >= 1200 -> 720
        width >= 800 -> 480
        width >= 600 -> 360
        width > 0 -> (width * 9) / 16
        else -> 0
    }

    fun parseResolutionHeight(label: String): Int = parseResolutionHeightFromMeta(label)

    fun labelForHeight(h: Int): String {
        return when {
            h >= 2160 -> "4K (2160p)"
            h >= 1440 -> "2K (1440p)"
            h >= 1080 -> "1080p (Full HD)"
            h >= 720 -> "720p (HD)"
            h >= 480 -> "480p (SD)"
            h >= 360 -> "360p (SD)"
            else -> "${h}p"
        }
    }

    /**
     * Size number with comma handling: "1,024" is thousands grouping,
     * "1,5" is a decimal comma. Blindly dropping commas read 1,5 GB
     * as 15 GB; ignoring them read it as 5 GB.
     */
    private fun parseSizeNumber(raw: String): Double? {
        val token = raw.trim().trim('.', ',')
        if (token.isEmpty()) return null
        val normalized = when {
            Regex("""^\d{1,3}(,\d{3})+(\.\d+)?$""").matches(token) ->
                token.replace(",", "")
            token.contains(',') && !token.contains('.') ->
                token.replace(',', '.')
            else -> token.replace(",", "")
        }
        return normalized.toDoubleOrNull()
    }

    fun parseSizeToGb(sizeStr: String): Double? {
        if (sizeStr.isBlank()) return null
        val match = Regex("""([\d.,]+)\s*(gb|mb|tb|g|m|t)""", RegexOption.IGNORE_CASE).find(sizeStr) ?: return null
        val num = parseSizeNumber(match.groupValues[1]) ?: return null
        val unit = match.groupValues[2].lowercase()
        return when {
            unit.startsWith("t") -> num * 1024.0
            unit.startsWith("g") -> num
            unit.startsWith("m") -> num / 1024.0
            else -> num
        }
    }

    /**
     * Ranks player server options with the exact Choose Stream link-box
     * rules ([DownloadTokens.rankPlaybackStreams] + [streamConfig]):
     * quality tier, size cap, source type, then pick order. The first
     * result is the stream Details Play auto-plays.
     */
    internal fun rankServerOptions(
        options: List<ServerSourceOption>
    ): List<ServerSourceOption> {
        if (options.size <= 1) return options
        val items = options.map { option ->
            com.netvio.core.streams.StreamItem(
                name = option.label,
                title = option.description,
                url = option.streamSource.url,
                infoHash = option.streamSource.infoHash,
                quality = option.resolutionLabel.ifBlank { option.streamSource.quality },
                size = option.size ?: option.streamSource.size,
                addonName = option.addonNames.firstOrNull() ?: option.serverName,
                addonId = option.streamSource.addonId ?: "",
                streamType = if (option.isTorrent) "torrent" else option.streamSource.streamType,
                seeders = option.seeders ?: option.streamSource.seeders,
                isCached = option.isCached || option.streamSource.isCached
            )
        }
        val ranked = DownloadTokens.rankPlaybackStreams(items, streamConfig)
        val position = java.util.IdentityHashMap<com.netvio.core.streams.StreamItem, Int>()
        ranked.forEachIndexed { index, item -> position[item] = index }
        return options
            .mapIndexed { index, option -> option to (position[items[index]] ?: Int.MAX_VALUE) }
            .sortedBy { it.second }
            .map { it.first }
    }

    private fun pickBestAutoPlayCandidate(
        servers: List<ServerSourceOption>
    ): ServerSourceOption? {
        // Safety guards stay: cloud download streams are manual-pick only,
        // failed and unwatchable sources never auto-play. Within the
        // eligible pool the Stream & Quality configuration decides —
        // no audio/seek scoring on top of it.
        val eligible = servers.filter { !it.isCloudStream && it.id !in failedServerIds }
        if (eligible.isEmpty()) return null
        val healthy = eligible.filter { it.healthCategory != ServerHealthCategory.UNWATCHABLE }
        val pool = healthy.ifEmpty { eligible }
        return rankServerOptions(pool).firstOrNull()
    }

    fun isPrimeCandidate(
        option: ServerSourceOption,
        hasDebrid: Boolean
    ): Boolean {
        if (option.isCloudStream) return false
        val src = option.streamSource
        if (!src.isOfficialProvider && src.matchScore < 0.80) return false
        if (src.matchScore < 0.75) return false
        // Instant start only for a stream the Stream & Quality rules rank
        // first among what has arrived so far, in the preferred quality
        // tier. Audio-language scoring no longer gates auto-play.
        val arrived = _uiState.value.availableServers.filter { !it.isCloudStream }
        if (arrived.isNotEmpty() && rankServerOptions(arrived).firstOrNull()?.id != option.id) {
            return false
        }
        val url = src.url.lowercase()
        val isTorrent = src.infoHash != null || url.startsWith("magnet:") || url.startsWith("torrent:") || url.startsWith("torrent://") || com.netvio.core.p2p.extractP2pStreamRequest(src.url, src.infoHash) != null
        if (isTorrent && !hasDebrid) {
            val seeders = src.seeders ?: option.seeders ?: 0
            val isPrimary = _uiState.value.availableServers.firstOrNull()?.id == option.id
            if (seeders < 3 && !isPrimary) return false
        }
        val configHeight = streamConfig.qualityHeight
        val h = parseResolutionHeight(option.resolutionLabel.ifBlank { src.quality })
        val matchesPreferred = when {
            h <= 0 -> false
            configHeight >= 2160 -> h >= 2160
            else -> h == configHeight
        }
        if (!matchesPreferred) return false
        // Preferred source class only: with direct-first a peer torrent
        // waits for the readiness window; torrent-first flips that.
        val isPeerTorrent = isTorrent && !option.isCached && !src.isCached
        when (streamConfig.sourceType) {
            BestMatchSourceType.DIRECT_FIRST -> if (isPeerTorrent) return false
            BestMatchSourceType.TORRENT_FIRST -> if (!isPeerTorrent) return false
            BestMatchSourceType.ANY -> Unit
        }
        val capGb = streamConfig.maxSize.maxSizeGb
        if (capGb != null) {
            val sizeGb = parseSizeToGb(option.size ?: src.size ?: "")
            if (sizeGb != null && sizeGb > capGb) return false
        }
        val combinedText = "${option.serverName} ${option.label}".lowercase()
        if (combinedText.contains("remux")) {
            val sizeGb = parseSizeToGb(option.label) ?: parseSizeToGb(option.serverName) ?: 0.0
            if (sizeGb > 20.0 || sizeGb == 0.0) return false
        }
        val probed = probedLatencies[src.url]
        if (probed != null && probed.healthCategory == ServerHealthCategory.UNWATCHABLE) return false
        // Option C: hold unverified PROBE_REQUIRED hosts from 0ms instant auto-play while ALLOW_DIRECT exists
        if (SmartStreamSelection.classifyHostSeekTier(src.url) == HostSeekTier.PROBE_REQUIRED &&
            lookupProbedSeekability(src.url) != SeekabilityStatus.SEEKABLE
        ) {
            return false
        }
        return true
    }

    fun rebuildUnifiedQualityOptions(
        currentTracks: List<PlayerTrack> = lastPlayerTracks
    ) {
        val activeServer = _uiState.value.selectedServer
        val availableServers = _uiState.value.availableServers
        val videoTracks = currentTracks.filter { it.kind == TrackKind.VIDEO }
        val exoTracks = videoTracks.mapNotNull { track ->
            val h = track.height?.takeIf { it > 0 }
                ?: heightFromWidth(track.width ?: 0)
            val bitrate = track.bitrate?.takeIf { it > 0 }
            if (h > 0 || (videoTracks.size > 1 && bitrate != null)) {
                VideoTrackCandidate(track.id, h, bitrate)
            } else {
                null
            }
        }.sortedWith(
            compareByDescending<VideoTrackCandidate> { it.height }
                .thenByDescending { it.bitrate ?: 0 }
        )

        val resultQualities = mutableListOf<VideoQualityOption>()

        val source = activeServer?.streamSource
        val isHlsOrDash = source?.isM3u8 == true ||
                source?.container in listOf(
                    com.netvio.core.model.StreamContainer.HLS,
                    com.netvio.core.model.StreamContainer.DASH
                )
        val hasDiscoveredTracks = exoTracks.isNotEmpty()
        val isAdaptiveStream = when {
            exoTracks.size > 1 -> true
            source?.isAdaptive == false -> false
            hasDiscoveredTracks && exoTracks.size <= 1 -> false
            isHlsOrDash && source?.isAdaptive == true -> true
            else -> false
        }

        if (isAdaptiveStream) {
            // Adaptive multi-rendition stream (HLS / DASH)
            resultQualities.add(
                VideoQualityOption(
                    id = "auto",
                    label = "Auto (Adaptive)",
                    height = null,
                    bitrate = null,
                    groupIndex = -1,
                    trackIndex = -1,
                    isAuto = true,
                    latencyMs = activeServer?.latencyMs,
                    healthCategory = activeServer?.healthCategory
                )
            )
            val heightCounts = mutableMapOf<Int, Int>()
            for (cand in exoTracks) {
                heightCounts[cand.height] = (heightCounts[cand.height] ?: 0) + 1
            }
            for (cand in exoTracks) {
                val baseLabel = if (cand.height > 0) labelForHeight(cand.height) else "Adaptive"
                val label = if (cand.bitrate != null && cand.bitrate > 0) {
                    val mbpsStr = if (cand.bitrate >= 1_000_000) {
                        String.format(java.util.Locale.US, "%.1f Mbps", cand.bitrate / 1_000_000.0)
                    } else {
                        "${cand.bitrate / 1000} kbps"
                    }
                    if (cand.height <= 0) {
                        "Adaptive ($mbpsStr)"
                    } else if ((heightCounts[cand.height] ?: 0) > 1) {
                        "${cand.height}p ($mbpsStr)"
                    } else {
                        baseLabel
                    }
                } else {
                    baseLabel
                }
                resultQualities.add(
                    VideoQualityOption(
                        id = "video_${cand.engineTrackId}",
                        label = label,
                        height = cand.height.takeIf { it > 0 },
                        bitrate = cand.bitrate,
                        engineTrackId = cand.engineTrackId,
                        isAuto = false,
                        isServerSwitch = false,
                        latencyMs = activeServer?.latencyMs,
                        healthCategory = activeServer?.healthCategory
                    )
                )
            }
        } else {
            // Single-resolution direct / debrid / P2P / single-variant HLS stream
            val single = exoTracks.firstOrNull()
            val activeHeight = single?.height?.takeIf { it > 0 } ?: parseResolutionHeight(
                activeServer?.resolutionLabel.orEmpty().ifBlank { activeServer?.streamSource?.quality.orEmpty() }
            )

            val activeBaseName = activeServer?.serverName?.substringBefore("•")?.trim().orEmpty()
            val activeAddon = activeServer?.streamSource?.addonName ?: activeServer?.streamSource?.addonId ?: currentProvider
            val healthyServers = availableServers.filter { s ->
                s.id !in failedServerIds &&
                s.healthCategory != ServerHealthCategory.UNWATCHABLE &&
                s.id != activeServer?.id &&
                activeBaseName.isNotBlank() &&
                s.serverName.substringBefore("•").trim().equals(activeBaseName, ignoreCase = true) &&
                (s.streamSource.addonName?.equals(activeAddon, ignoreCase = true) == true ||
                 (s.streamSource.addonId != null && s.streamSource.addonId.equals(activeAddon, ignoreCase = true)))
            }

            val otherTiers = healthyServers.groupBy {
                parseResolutionHeight(it.resolutionLabel.ifBlank { it.streamSource.quality })
            }.filter { (tierHeight, _) ->
                tierHeight > 0 && tierHeight != activeHeight
            }

            val isFixedSingleVariant = activeHeight > 0 && otherTiers.isEmpty()
            resultQualities.add(
                VideoQualityOption(
                    id = "auto",
                    label = if (isFixedSingleVariant) labelForHeight(activeHeight) else "Auto (Recommended)",
                    height = if (isFixedSingleVariant) activeHeight else null,
                    bitrate = if (isFixedSingleVariant) single?.bitrate else null,
                    groupIndex = -1,
                    trackIndex = -1,
                    isAuto = true,
                    latencyMs = activeServer?.latencyMs,
                    healthCategory = activeServer?.healthCategory
                )
            )

            if (activeHeight > 0 && !isFixedSingleVariant) {
                resultQualities.add(
                    VideoQualityOption(
                        id = single?.let { "video_${it.engineTrackId}" } ?: "current_res_$activeHeight",
                        label = "${labelForHeight(activeHeight)} (Current)",
                        height = activeHeight,
                        bitrate = single?.bitrate,
                        engineTrackId = single?.engineTrackId,
                        isAuto = false,
                        linkedServerId = activeServer?.id,
                        isServerSwitch = false,
                        latencyMs = activeServer?.latencyMs,
                        healthCategory = activeServer?.healthCategory
                    )
                )
            }

            for ((tierHeight, tierServers) in otherTiers) {
                val bestServer = tierServers.maxWithOrNull(
                    compareBy<ServerSourceOption> {
                        when (it.healthCategory) {
                            ServerHealthCategory.EXCELLENT -> 3
                            ServerHealthCategory.AVERAGE -> 2
                            null -> 1
                            ServerHealthCategory.POOR -> 0
                            else -> -1
                        }
                    }
                    .thenBy { it.streamSource.matchScore }
                    .thenBy { it.streamSource.seeders ?: 0 }
                )
                if (bestServer != null) {
                    resultQualities.add(
                        VideoQualityOption(
                            id = "server_res_$tierHeight",
                            label = "${labelForHeight(tierHeight)} · ${bestServer.serverName}",
                            height = tierHeight,
                            linkedServerId = bestServer.id,
                            isServerSwitch = true,
                            latencyMs = bestServer.latencyMs,
                            healthCategory = bestServer.healthCategory
                        )
                    )
                }
            }
        }

        val autoOpt = resultQualities.firstOrNull { it.id == "auto" }
        val nonAuto = resultQualities.filter { it.id != "auto" }.sortedWith(
            compareByDescending<VideoQualityOption> { it.height ?: 0 }.thenByDescending { it.bitrate ?: 0 }
        )
        val finalQualities = if (autoOpt != null) listOf(autoOpt) + nonAuto else nonAuto

        _uiState.update { state ->
            val prevSelected = state.selectedQuality
            val updatedSelected = when {
                prevSelected.id == "auto" -> autoOpt ?: prevSelected
                finalQualities.any { it.id == prevSelected.id } -> {
                    finalQualities.first { it.id == prevSelected.id }
                }
                prevSelected.linkedServerId != null && prevSelected.linkedServerId == activeServer?.id -> {
                    finalQualities.firstOrNull { it.linkedServerId == activeServer.id } ?: prevSelected
                }
                prevSelected.height != null -> {
                    finalQualities.firstOrNull { it.height == prevSelected.height } ?: prevSelected
                }
                else -> autoOpt ?: finalQualities.firstOrNull() ?: prevSelected
            }
            state.copy(
                availableQualities = finalQualities,
                selectedQuality = updatedSelected
            )
        }
    }

    fun selectServer(
        serverOption: ServerSourceOption,
        isUserExplicit: Boolean = true,
        skipCloudWarning: Boolean = false,
        respectExplicitPick: Boolean = false
    ) {
        if (respectExplicitPick && !isUserExplicit) {
            // Explicit pick is never auto-switched; auto
            // failover attempts are capped per title.
            if (userExplicitServerSelection ||
                failoverAttemptCount >= 8
            ) {
                showToast(
                    "Source failed — pick another source.",
                    durationMs = 4000L
                )
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        isBuffering = false,
                        userError =
                            com.netvio.ui.util.UserError
                                .SourceUnavailable,
                        errorMessage = null
                    )
                }
                return
            }
            failoverAttemptCount++
            lastAutoSwitchAtMs = System.currentTimeMillis()
        }
        if (isUserExplicit) failoverAttemptCount = 0
        if (serverOption.isCloudStream) {
            if (!isUserExplicit) return
            if (!skipCloudWarning) {
                _uiState.update { it.copy(pendingCloudStreamWarning = serverOption) }
                return
            }
        }
        // Quality-conflict gate BEFORE any mutation: it used to run
        // after cancelling prep jobs and setting hasStartedPlayback /
        // userExplicitServerSelection, so dismissing the dialog on a
        // first pick left a dead player (nothing loaded, auto-pick
        // permanently blocked).
        if (isUserExplicit && serverOption.resolutionLabel.isNotBlank() && !serverOption.resolutionLabel.contains("Auto", ignoreCase = true)) {
            val estimated = com.netvio.core.network.BandwidthEstimator.Default.getEstimatedBandwidthBps(getApplication())
            val conflict = com.netvio.core.network.BandwidthEstimator.Default.checkQualityConflict(serverOption.resolutionLabel, estimated)
            if (conflict != null) {
                pendingServerOption = serverOption
                _uiState.update { it.copy(qualityConflictNotice = conflict) }
                return
            }
        }

        sourcePrepJob?.cancel()
        sourcePrepJob = null
        fastStartJob?.cancel()
        fastStartJob = null
        bufferingStallStartTime = null
        transientIoRetryCount = 0
        userExplicitServerSelection = isUserExplicit
        if (isUserExplicit) {
            hasStartedPlayback = true
            _uiState.update { it.copy(onlyCloudStreamsFound = false) }
        }
        failedServerIds.remove(serverOption.id)
        failedAudioTrackIds.clear()

        // Preserve paused state across the switch: capture
        // intent before the pause below. Failover switches
        // after an error keep the previous intent instead.
        if (isUserExplicit || controller?.isPlaying?.value == true) {
            playWhenReadyIntent = controller?.isPlaying?.value == true ||
                _uiState.value.isPlaying ||
                ((_uiState.value.isLoading ||
                    _uiState.value.isBuffering) && !loadingPauseIntent)
        }
        clearP2pTelemetry()
        val previousServerId = _uiState.value.selectedServer?.id
        val currentPos = resolveResumePositionForSwitch()
        if (previousServerId != null && resumeGuard.phase == ResumeGuardPhase.LANDED && currentPos > 0L) {
            sessionServerPositions[previousServerId] = currentPos
        }
        // Carry the resolved position exactly in every
        // phase: resolve already returns the in-flight
        // seek/resume target (including an explicit rewind
        // below canonical) or canonical when blocked.
        // Forcing it up to canonical here discarded a
        // seek-back and jumped forward on source switch.
        val targetPosForNewServer = currentPos
        resumeGuard.prepareSourceSwitch(targetPosForNewServer)
        unseekableNoticeShown = false
        shorterCutNoticeShown = false
        readySettleElapsedMs = 0L
        awaitingReadySettle = false
        lastTickerWallMs = 0L
        // Until the new source loads, the controller still
        // reports the old source's position/duration; the
        // ticker must not republish that stale duration or
        // fake-land the guard on the old position.
        awaitingSourceLoad = true
        seekDebounceJob?.cancel()
        // Hold the UI at the carried position from the
        // switch decision until the new source lands
        // there; without this the ticker could publish
        // the old controller position (or, with duration
        // reset below, a position past a zero duration,
        // which the scrubber renders as the end).
        armSeekHold(
            targetPosForNewServer,
            targetPosForNewServer
        )

        // 1. Pause immediately to prevent old audio/video bleed;
        // the new load replaces the current one on the controller.
        controller?.pause()

        // 2. Stop P2P streaming when switching away from it
        try {
            com.netvio.core.network.PlayerPlaybackNetworking.cancelLoopbackPlaybackCalls()
        } catch (_: Throwable) {}
        val isTargetP2p = serverOption.isTorrent
        try {
            // Evict torrent when switching away from P2P to a CDN/HLS stream to eliminate background swarm downloading
            com.netvio.core.p2p.P2pStreamingEngine.stopStream(evictTorrent = !isTargetP2p)
        } catch (_: Throwable) {}
        p2pStateJob?.cancel()
        p2pStateJob = null

        val defaultAutoQuality = VideoQualityOption(
            id = "auto",
            label = "Auto (Adaptive)",
            isAuto = true,
            latencyMs = serverOption.latencyMs,
            healthCategory = serverOption.healthCategory
        )
        _uiState.update { state ->
            val updatedQualities = state.availableQualities.map { q ->
                q.copy(latencyMs = serverOption.latencyMs, healthCategory = serverOption.healthCategory)
            }
            val keepQuality = state.selectedQuality.takeIf { it.linkedServerId == serverOption.id }
            state.copy(
                selectedServer = serverOption,
                availableQualities = updatedQualities,
                selectedQuality = keepQuality ?: defaultAutoQuality,
                userError = null,
                errorMessage = null,
                // Duration belongs to the old source until
                // the new one reports its own; keeping it
                // made the scrubber/seek clamp/Up Next use a
                // stale length for the new cut.
                durationMs = 0L,
                currentPositionMs = targetPosForNewServer
            )
        }
        // Progress duration keeps the previous source's
        // length as a display placeholder until the new
        // source reports its own: publishing position
        // with a zero duration made the scrubber jump to
        // the end, then back to the resume position once
        // the real duration arrived. Logic duration
        // (uiState) stays zeroed above.
        updatePlaybackProgressState(
            positionMs = targetPosForNewServer,
            bufferedMs = 0L,
            durationMs = _playbackProgress.value.durationMs
        )
        rebuildUnifiedQualityOptions()
        playStreamSource(
            source = serverOption.streamSource,
            subtitles = streamResult?.subtitles ?: emptyList(),
            seekToPosition = targetPosForNewServer.takeIf { it > 0L }
        )
        updateMediaFormatInfo()
        if (!isUserExplicit) {
            _uiState.update {
                it.copy(
                    failoverNotice = FailoverNotice(
                        serverName = serverOption.serverName,
                        resolutionLabel = serverOption.resolutionLabel.ifBlank { "Auto" }
                    )
                )
            }
        } else {
            showToast("Switched to ${serverOption.serverName}")
        }
    }

    fun dismissFailoverNotice() {
        _uiState.update { it.copy(failoverNotice = null) }
    }

    fun confirmPlayPendingCloudStream() {
        val pending = _uiState.value.pendingCloudStreamWarning ?: return
        _uiState.update { it.copy(pendingCloudStreamWarning = null, activeSidePanel = PlayerSidePanelType.NONE) }
        selectServer(pending, isUserExplicit = true, skipCloudWarning = true)
    }

    fun dismissCloudStreamWarning() {
        _uiState.update { it.copy(pendingCloudStreamWarning = null) }
    }

    fun selectQuality(option: VideoQualityOption) {
        if (option.id != "auto" && option.label.isNotBlank() && !option.label.contains("Auto", ignoreCase = true)) {
            val estimated = com.netvio.core.network.BandwidthEstimator.Default.getEstimatedBandwidthBps(getApplication())
            val conflict = com.netvio.core.network.BandwidthEstimator.Default.checkQualityConflict(option.label, estimated)
            if (conflict != null) {
                pendingQualityOption = option
                _uiState.update { it.copy(qualityConflictNotice = conflict) }
                return
            }
        }
        applyQuality(option)
    }

    fun confirmSwitchToRecommendedQuality() {
        val conflict = _uiState.value.qualityConflictNotice ?: return
        val rec = conflict.recommendedQuality
        _uiState.update { it.copy(qualityConflictNotice = null) }
        val targetServer = pendingServerOption
        val targetOpt = pendingQualityOption
        pendingServerOption = null
        pendingQualityOption = null

        if (targetServer != null) {
            val alternative = _uiState.value.availableServers.firstOrNull {
                it.resolutionLabel.contains(rec, ignoreCase = true)
            }
            if (alternative != null) {
                selectServer(alternative, isUserExplicit = false)
            } else {
                selectServer(targetServer, isUserExplicit = false)
                val targetQuality = _uiState.value.availableQualities.firstOrNull {
                    it.label.contains(rec, ignoreCase = true)
                } ?: VideoQualityOption(id = "auto", label = "Auto ($rec)")
                applyQuality(targetQuality)
            }
        } else {
            val finalTargetOpt = targetOpt ?: _uiState.value.availableQualities.firstOrNull {
                it.label.contains(rec, ignoreCase = true)
            } ?: _uiState.value.availableQualities.firstOrNull { it.id == "auto" }
              ?: VideoQualityOption(id = "auto", label = "Auto ($rec)")
            applyQuality(finalTargetOpt)
        }
    }

    fun continueAnywayWithConflictQuality() {
        val conflict = _uiState.value.qualityConflictNotice
        if (conflict != null) {
            com.netvio.core.network.BandwidthEstimator.Default.suppressConflictForSession(conflict.requestedQuality)
        }
        val targetServer = pendingServerOption
        val targetQuality = pendingQualityOption
        _uiState.update { it.copy(qualityConflictNotice = null) }
        pendingServerOption = null
        pendingQualityOption = null

        if (targetServer != null) {
            selectServer(targetServer, isUserExplicit = true)
        } else if (targetQuality != null) {
            applyQuality(targetQuality)
        }
    }

    fun dismissQualityConflictNotice() {
        _uiState.update { it.copy(qualityConflictNotice = null) }
        pendingQualityOption = null
        pendingServerOption = null
    }

    private fun applyQuality(option: VideoQualityOption, isUserExplicit: Boolean = true) {
        _uiState.update { it.copy(selectedQuality = option) }

        if (option.isServerSwitch && option.linkedServerId != null) {
            val targetServer = _uiState.value.availableServers.find { it.id == option.linkedServerId }
            if (targetServer != null && targetServer.id != _uiState.value.selectedServer?.id) {
                selectServer(targetServer, isUserExplicit = isUserExplicit)
            }
            return
        }

        val live = controller ?: return
        when {
            option.isAuto -> live.selectTrack("video:auto")
            option.engineTrackId != null -> live.selectTrack(option.engineTrackId)
            option.height != null -> {
                // Height-only pick (server tier without an
                // controller track): nearest controller video track.
                val target = lastPlayerTracks
                    .filter { it.kind == TrackKind.VIDEO }
                    .minByOrNull {
                        kotlin.math.abs((it.height ?: 0) - option.height)
                    }
                if (target != null) {
                    live.selectTrack(target.id)
                } else {
                    live.selectTrack("video:auto")
                }
            }
            else -> live.selectTrack("video:auto")
        }
        updateMediaFormatInfo()
        showQualityIndicator(option)
    }

    private fun stepDownQualityOnStarvation() {
        // Same-tick guard: a failover switch just happened,
        // do not stack a quality switch on top of it.
        if (System.currentTimeMillis() - lastAutoSwitchAtMs < 2_000L) {
            return
        }
        val curOpt = _uiState.value.selectedQuality
        // Actual playing height, not the selected label
        // (Auto has no height and defaulted to 1080).
        val actualHeight = lastPlayerTracks
            .firstOrNull { it.kind == TrackKind.VIDEO && it.selected }
            ?.height
            ?: _videoSize.value?.height
        val curHeight = actualHeight ?: curOpt.height ?: 1080
        val nextOption = _uiState.value.availableQualities.firstOrNull { opt ->
            val h = opt.height ?: 0
            // Server-switch step-down is failover: gated by
            // smart failover OFF. Same-source adaptive
            // step-down stays allowed.
            h > 0 && h < curHeight &&
                (!opt.isServerSwitch ||
                    _uiState.value.smartFailoverEnabled) &&
                !(opt.isServerSwitch && userExplicitServerSelection)
        }
        if (nextOption != null) {
            lastAutoSwitchAtMs = System.currentTimeMillis()
            android.util.Log.w("PlayerViewModel", "Sub-bitrate starvation detected: stepping down from ${curOpt.label} to ${nextOption.label}")
            showQualityIndicator(nextOption, isAutoStepDown = true)
            applyQuality(nextOption, isUserExplicit = false)
        }
    }

    fun selectAudioLanguage(isoCode: String) {
        if (isoCode.equals("auto", ignoreCase = true) || isoCode.isBlank()) {
            hasManualAudioTrackSelection = false
            autoAudioAppliedForSourceUrl = null
            viewModelScope.launch {
                preferencesRepository.setPlayerManualAudioLanguage("")
            }
            // Reset the controller track too, not just the UI.
            controller?.selectAudioTrack(null)
            _uiState.update { state ->
                val updated = state.availableAudioTracks.map {
                    it.copy(isSelected = it.isAuto)
                }
                state.copy(
                    availableAudioTracks = updated,
                    selectedAudioTrack = updated.firstOrNull { it.isSelected }
                        ?: state.selectedAudioTrack
                )
            }
            updateMediaFormatInfo()
            showToast("Audio: Auto (Default)")
            return
        }
        val match = _uiState.value.availableAudioTracks.firstOrNull { opt ->
            !opt.isAuto && (
                opt.isoCode.equals(isoCode, ignoreCase = true) ||
                    opt.language.equals(isoCode, ignoreCase = true) ||
                    PlaybackLanguageOptions.matchesLanguage(opt.language, isoCode) ||
                    PlaybackLanguageOptions.matchesLanguage(opt.isoCode, isoCode)
                )
        }
        if (match != null) {
            selectAudioTrack(match, isUserExplicit = true)
            return
        }
        hasManualAudioTrackSelection = true
        userPreferredAudioLanguage = isoCode
        viewModelScope.launch {
            preferencesRepository.setPlayerManualAudioLanguage(isoCode)
        }
        showToast("Audio: ${PlaybackLanguageOptions.labelForAudio(isoCode)}")
    }

    fun selectAudioTrack(option: AudioTrackOption, isUserExplicit: Boolean = true) {
        val prefLang = option.language?.takeIf { it.isNotBlank() && it != "und" }
            ?: option.isoCode.takeIf { it.isNotBlank() && it != "und" && it != "auto" }
        if (isUserExplicit && prefLang != null) {
            hasManualAudioTrackSelection = true
            userPreferredAudioLanguage = prefLang
            // Manual pick persists across sessions by
            // language and wins over the preferred-audio
            // setting until Auto is picked again.
            viewModelScope.launch {
                preferencesRepository.setPlayerManualAudioLanguage(prefLang)
            }
        } else if (isUserExplicit && option.isAuto) {
            hasManualAudioTrackSelection = false
            viewModelScope.launch {
                preferencesRepository.setPlayerManualAudioLanguage("")
            }
        }
        _uiState.update { state ->
            state.copy(
                selectedAudioTrack = option,
                availableAudioTracks = state.availableAudioTracks.map {
                    it.copy(isSelected = it.id == option.id)
                }
            )
        }
        updateMediaFormatInfo()
        val live = controller ?: return
        when {
            option.isAuto -> {
                live.selectAudioTrack(null)
                showToast("Audio: Auto (Default)")
            }
            option.engineTrackId != null -> {
                live.selectAudioTrack(option.engineTrackId)
                showToast("Audio: ${option.label}")
            }
            prefLang != null ->
                selectAudioLanguage(prefLang)
            else -> showToast("Audio: Auto (Default)")
        }
    }

    fun selectSubtitle(option: SubtitleOption) {
        try {
            _uiState.update { it.copy(selectedSubtitle = option) }
            val live = controller
            if (option.id == "off") {
                userSubtitleOffExplicit = true
            } else {
                userSubtitleOffExplicit = false
            }
            when {
                option.id == "off" -> {
                    activeSubtitleCues = emptyList()
                    _currentSubtitleCue.value = null
                    _currentSubtitleText.value = null
                    subtitleJob?.cancel()
                    live?.disableSubtitles()
                    showToast("Subtitles turned off")
                }
                !option.url.isNullOrBlank() -> {
                    // External sidecar: caption studio renders
                    // the parsed cues (styling + offset); the
                    // controller track is selected too when this
                    // sidecar rode the load request.
                    loadSubtitleCues(option.url, option.headers)
                    option.engineTrackId?.let { live?.selectTrack(it) }
                    showToast("Subtitles: ${option.label}")
                }
                option.engineTrackId != null -> {
                    // Embedded track: controller cues feed the
                    // caption studio (single renderer).
                    activeSubtitleCues = emptyList()
                    _currentSubtitleCue.value = null
                    _currentSubtitleText.value = null
                    live?.selectTrack(option.engineTrackId)
                    showToast("Subtitles: ${option.label}")
                }
                else -> {
                    // Language-only pick without an controller
                    // track yet: match by language/label.
                    val match = lastPlayerTracks.firstOrNull { track ->
                        track.kind == TrackKind.SUBTITLE && (
                            track.language.equals(option.language, ignoreCase = true) ||
                                track.label.equals(option.label, ignoreCase = true)
                            )
                    }
                    if (match != null) {
                        activeSubtitleCues = emptyList()
                        live?.selectTrack(match.id)
                    }
                    showToast("Subtitles: ${option.label}")
                }
            }
            applySubtitleDelayToController(live)
        } catch (t: Throwable) {
            android.util.Log.e("PlayerViewModel", "selectSubtitle failed: ${t.message}", t)
            showToast("Failed to enable subtitle")
        }
    }

    private fun loadSubtitleCues(url: String, headers: Map<String, String> = emptyMap()) {
        subtitleJob?.cancel()
        subtitleJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                var parsedCues: List<SubtitleCue>? = null
                var errorCode: Int? = null
                val localSubPath = when {
                    url.startsWith("file://") ->
                        android.net.Uri.parse(url).path
                    url.startsWith("/") -> url
                    else -> null
                }
                if (localSubPath != null) {
                    // Offline sidecar subtitle next to a download.
                    val maxSubBytes = 4 * 1024 * 1024
                    val rawBytes = java.io.File(localSubPath)
                        .inputStream().use { input ->
                            val out = java.io.ByteArrayOutputStream(
                                minOf(maxSubBytes, 16384)
                            )
                            val buf = ByteArray(8192)
                            var total = 0
                            while (total < maxSubBytes) {
                                val n = input.read(
                                    buf, 0,
                                    minOf(buf.size, maxSubBytes - total)
                                )
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                total += n
                            }
                            out.toByteArray()
                        }
                    val bytes = SubtitleParser.unwrapSubtitleBytes(rawBytes)
                    val langHint = _uiState.value.selectedSubtitle.language
                        ?: _uiState.value.selectedSubtitle.label
                    val content = CharsetNormalizer.decodeBytes(bytes, langHint)
                    parsedCues = if (AssSubtitleParser.isAss(content)) {
                        AssSubtitleParser.parse(content)
                    } else {
                        SubtitleParser.parse(content)
                    }
                } else {
                    val (cleanSubUrl, inlineHeaders) = com.netvio.core.network.PlayerPlaybackNetworking.extractUrlAndInlineHeaders(url, headers)
                    val reqBuilder = Request.Builder()
                        .url(cleanSubUrl)
                        .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                    inlineHeaders.forEach { (k, v) ->
                        reqBuilder.header(k, v)
                    }
                    com.netvio.core.network.PlayerPlaybackNetworking.playbackHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val body = resp.body ?: return@use
                            val maxSubBytes = 4 * 1024 * 1024
                            val out = java.io.ByteArrayOutputStream(minOf(maxSubBytes, 16384))
                            val src = body.source()
                            val buf = ByteArray(8192)
                            var total = 0
                            while (total < maxSubBytes) {
                                val n = src.read(buf, 0, minOf(buf.size, maxSubBytes - total))
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                total += n
                            }
                            val rawBytes = out.toByteArray()
                            val bytes = SubtitleParser.unwrapSubtitleBytes(rawBytes)
                            val langHint = _uiState.value.selectedSubtitle.language ?: _uiState.value.selectedSubtitle.label
                            val content = CharsetNormalizer.decodeBytes(bytes, langHint)
                            parsedCues = if (AssSubtitleParser.isAss(content)) {
                                AssSubtitleParser.parse(content)
                            } else {
                                SubtitleParser.parse(content)
                            }
                        } else {
                            errorCode = resp.code
                        }
                    }
                }
                val cues = parsedCues
                if (cues != null) {
                    withContext(Dispatchers.Main) {
                        activeSubtitleCues = cues
                        val currentPos = (controller?.positionMs?.value ?: 0L) + _uiState.value.subtitleOffsetMs
                        val active = cues.firstOrNull { currentPos in it.startMs..it.endMs }
                        _currentSubtitleCue.value = active
                        _currentSubtitleText.value = active?.text
                        android.util.Log.d("PlayerViewModel", "Loaded ${cues.size} subtitle cues for $url")
                        if (cues.isEmpty()) {
                            showToast("Selected subtitle track has no displayable cues")
                        }
                    }
                } else if (errorCode != null) {
                    android.util.Log.w("PlayerViewModel", "Failed to load subtitles HTTP $errorCode: $url")
                    withContext(Dispatchers.Main) {
                        showToast("Subtitle source returned error $errorCode")
                    }
                }
            } catch (e: Exception) {
                // Gracefully ignore network or parsing errors for subtitles
            }
        }
    }

    private fun updateSubtitleForPosition(positionMs: Long) {
        if (activeSubtitleCues.isEmpty()) {
            if (_currentSubtitleText.value != null && _uiState.value.selectedSubtitle.id == "off") {
                _currentSubtitleText.value = null
                _currentSubtitleCue.value = null
            }
            return
        }
        val effectivePosition = positionMs + _uiState.value.subtitleOffsetMs
        val matchingCue = activeSubtitleCues.firstOrNull { effectivePosition in it.startMs..it.endMs }
        if (_currentSubtitleCue.value != matchingCue) {
            _currentSubtitleCue.value = matchingCue
            _currentSubtitleText.value = matchingCue?.text
        }
    }

    fun adjustSubtitleOffset(deltaMs: Long) {
        _uiState.update { it.copy(subtitleOffsetMs = it.subtitleOffsetMs + deltaMs) }
        // Embedded: controller delay. Sidecar: cue lookup
        // offset in updateSubtitleForPosition. Never both.
        applySubtitleDelayToController()
        updateSubtitleForPosition(controller?.positionMs?.value ?: 0L)
    }

    fun resetSubtitleOffset() {
        _uiState.update { it.copy(subtitleOffsetMs = 0L) }
        applySubtitleDelayToController()
        updateSubtitleForPosition(controller?.positionMs?.value ?: 0L)
    }

    fun setSubtitleSize(sizeSp: Int) {
        val clamped = sizeSp.coerceIn(
            com.netvio.ui.player.subtitles.CaptionStyleConfig.MIN_FONT_SIZE_SP,
            com.netvio.ui.player.subtitles.CaptionStyleConfig.MAX_FONT_SIZE_SP
        )
        _uiState.update {
            it.copy(
                subtitleSizeSp = clamped,
                captionStyle = it.captionStyle.copy(fontSizeSp = clamped)
            )
        }
        viewModelScope.launch { preferencesRepository.setSubtitleSizeSp(clamped) }
    }

    fun setSubtitleBackground(enabled: Boolean) {
        _uiState.update { it.copy(subtitleBackgroundEnabled = enabled) }
        viewModelScope.launch { preferencesRepository.setSubtitleBackgroundEnabled(enabled) }
    }

    fun togglePlayPause() {
        audioFocusController.onUserPlaybackChanged()
        val live = controller ?: return
        if (live.isPlaying.value) {
            loadingPauseIntent = false
            playWhenReadyIntent = false
            cancelUpNextCountdown()
            live.pause()
        } else if (_uiState.value.isLoading || _uiState.value.isBuffering) {
            // Still loading: the tap flips the pause intent
            // instead of being a dead button.
            loadingPauseIntent = !loadingPauseIntent
            playWhenReadyIntent = !loadingPauseIntent
            if (loadingPauseIntent) {
                cancelUpNextCountdown()
                live.pause()
            } else {
                live.play()
            }
        } else {
            loadingPauseIntent = false
            playWhenReadyIntent = true
            live.play()
        }
        resetAutoHideTimer()
    }

    fun play() {
        audioFocusController.onUserPlaybackChanged()
        val live = controller ?: return
        playWhenReadyIntent = true
        loadingPauseIntent = false
        if (!live.isPlaying.value) {
            live.play()
            resetAutoHideTimer()
        }
    }

    fun pause() {
        audioFocusController.onUserPlaybackChanged()
        val live = controller ?: return
        playWhenReadyIntent = false
        // Paused while loading counts as loading-pause, or
        // the startup watchdog fires under the user.
        if (_uiState.value.isLoading || _uiState.value.isBuffering) {
            loadingPauseIntent = true
        }
        cancelUpNextCountdown()
        live.pause()
        resetAutoHideTimer()
    }

    fun restartFromBeginning() {
        val live = controller ?: return
        seekDebounceJob?.cancel()
        clearSeekHold()
        armSeekHold(0L, live.positionMs.value.coerceAtLeast(0L))
        pendingDeferredSeekMs = null
        awaitingReadySettle = false
        readySettleElapsedMs = 0L
        unseekableNoticeShown = false
        resumeGuard.restartFromBeginning()
        live.seekTo(0L)
        updatePlaybackProgressState(positionMs = 0L)
        _uiState.update { it.copy(currentPositionMs = 0L, isScrubbing = false) }
        updateSubtitleForPosition(0L)
        resetAutoHideTimer()
    }

    fun onAppStoppedWhileVisible() {
        com.netvio.core.logs.NetvioLog.playerEvent(
            "App stopped while player visible playing=" +
                "${controller?.isPlaying?.value}"
        )
        val live = controller
        if (live != null && live.isPlaying.value &&
            BackgroundPlaybackController.shouldKeepPlayingInBackground()
        ) {
            // Background audio on: keep playing, FGS keeps the
            // process alive; stopped on foreground return / end.
            backgroundPlaybackActive = true
            BackgroundPlaybackController.start(getApplication(), background = true)
        } else if (live != null && live.isPlaying.value) {
            live.pause()
            stopBackgroundAudioService()
        } else {
            val saveJob = savePlaybackProgress(notifyCloud = false, triggerScrobble = true, scrobbleAction = "pause", isExplicitUserSave = true)
            playbackSyncCoordinator.onPlaybackEndedOrExited(saveJob)
        }
    }

    fun onPipDismissed() {
        com.netvio.core.logs.NetvioLog.playerEvent("PiP dismissed")
        onAppStoppedWhileVisible()
    }

    fun seekTo(positionMs: Long) {
        // Clear scrubbing before anything can early-return,
        // or a cancelled/controller-less seek leaves it stuck.
        _uiState.update { it.copy(isScrubbing = false) }
        val live = controller ?: return
        seekDebounceJob?.cancel()
        clearSeekHold()
        pendingDeferredSeekMs = null
        unseekableNoticeShown = false
        val effectiveDuration = live.durationMs.value.takeIf { it > 0L }
            ?: _playbackProgress.value.durationMs.takeIf { it > 0L }
            ?: _uiState.value.durationMs
        val clamped = if (effectiveDuration > 1_000L) {
            positionMs.coerceIn(0L, effectiveDuration - 1_000L)
        } else if (effectiveDuration > 0) {
            positionMs.coerceIn(0L, effectiveDuration)
        } else {
            positionMs.coerceAtLeast(0L)
        }
        if (clamped < live.positionMs.value) {
            // Seek-back cancels the Up Next countdown; the
            // ticker re-arms it if still inside the window.
            cancelUpNextCountdown()
        }
        resumeGuard.onUserSeekRequested(clamped)
        awaitingReadySettle = true
        readySettleElapsedMs = 0L
        armSeekHold(clamped, live.positionMs.value.coerceAtLeast(0L))
        // Plain controller seek: exact/keyframe rules live
        // inside the engines, never in the UI.
        resumeGuard.onSeekDispatched()
        live.seekTo(clamped)
        playbackSyncCoordinator.onPlaybackSeeked()
        updatePlaybackProgressState(
            positionMs = clamped,
            durationMs = effectiveDuration
        )
        _uiState.update { it.copy(currentPositionMs = clamped, isScrubbing = false) }
        updateSubtitleForPosition(clamped)
        resetAutoHideTimer()
    }

    fun seekRelative(deltaMs: Long) {
        val live = controller ?: return
        val playerPos = live.positionMs.value.coerceAtLeast(0L)
        unseekableNoticeShown = false
        val current = pendingSeekTargetMs ?: playerPos
        val effectiveDuration = live.durationMs.value.takeIf { it > 0L }
            ?: _playbackProgress.value.durationMs.takeIf { it > 0L }
            ?: _uiState.value.durationMs
        val target = current + deltaMs
        val newPos = if (effectiveDuration > 1_000L) {
            target.coerceIn(0L, effectiveDuration - 1_000L)
        } else if (effectiveDuration > 0) {
            target.coerceIn(0L, effectiveDuration)
        } else {
            target.coerceAtLeast(0L)
        }
        if (deltaMs < 0L) cancelUpNextCountdown()
        armSeekHold(newPos, playerPos)
        updatePlaybackProgressState(
            positionMs = newPos,
            durationMs = effectiveDuration
        )
        _uiState.update { it.copy(currentPositionMs = newPos) }
        updateSubtitleForPosition(newPos)
        resetAutoHideTimer()

        seekDebounceJob?.cancel()
        seekDebounceJob = viewModelScope.launch {
            // Exo coalesces far seeks inside the controller
            // (StremBox rule, 300ms last-target-only); a
            // second 300ms debounce here made far seeks
            // land after 600ms.
            val seekTarget = pendingSeekTargetMs ?: newPos
            resumeGuard.onUserSeekRequested(seekTarget)
            awaitingReadySettle = true
            readySettleElapsedMs = 0L
            resumeGuard.onSeekDispatched()
            live.seekTo(seekTarget)
            playbackSyncCoordinator.onPlaybackSeeked()
            // The hold clears in the ticker once the controller
            // position lands; clearing it on a timer let
            // stale pre-seek positions jump the UI back and
            // made the next double-tap accumulate from the
            // old position.
            savePlaybackProgress(notifyCloud = false, triggerScrobble = false)
        }
    }

    fun onScrubStart(positionMs: Long) {
        // A pending double-tap seek debounce must not fire
        // mid-scrub and fight the drag target.
        seekDebounceJob?.cancel()
        _uiState.update { it.copy(isScrubbing = true, scrubPositionMs = positionMs) }
        autoHideJob?.cancel()
    }

    fun onScrubCancel() {
        _uiState.update {
            it.copy(
                isScrubbing = false,
                scrubPositionMs = it.currentPositionMs
            )
        }
        resetAutoHideTimer()
    }

    fun onScrubProgress(positionMs: Long) {
        _uiState.update { it.copy(scrubPositionMs = positionMs) }
        updateSubtitleForPosition(positionMs)
    }

    fun onScrubEnd(positionMs: Long) {
        seekTo(positionMs)
    }

    private var aspectToastDismissJob: Job? = null
    private var qualityToastDismissJob: Job? = null

    fun showQualityIndicator(option: VideoQualityOption, isAutoStepDown: Boolean = false) {
        val (_, fullTitle) = resolveQualityFullTitle(option)
        val text = if (isAutoStepDown) "Auto-Adjusted · $fullTitle" else fullTitle
        _uiState.update { it.copy(qualityIndicatorToast = text) }
        qualityToastDismissJob?.cancel()
        qualityToastDismissJob = viewModelScope.launch {
            delay(4000L)
            _uiState.update {
                if (it.qualityIndicatorToast == text) it.copy(qualityIndicatorToast = null) else it
            }
        }
    }

    fun dismissQualityIndicator() {
        qualityToastDismissJob?.cancel()
        _uiState.update { it.copy(qualityIndicatorToast = null) }
    }

    fun dismissAspectToast() {
        aspectToastDismissJob?.cancel()
        _uiState.update { it.copy(pinchAspectToast = null) }
    }

    fun showAspectIndicator(mode: AspectRatioMode) {
        val label = when (mode) {
            AspectRatioMode.FIT -> "Fit to Screen"
            AspectRatioMode.ZOOM -> "Fill Screen"
            AspectRatioMode.FIXED_16_9 -> "16:9 Widescreen"
            AspectRatioMode.STRETCH -> "Stretch to Fill"
        }
        _uiState.update { it.copy(pinchAspectToast = label) }
        aspectToastDismissJob?.cancel()
        aspectToastDismissJob = viewModelScope.launch {
            delay(4000L)
            _uiState.update {
                if (it.pinchAspectToast == label) it.copy(pinchAspectToast = null) else it
            }
        }
    }

    fun cycleAspectRatio() {
        val nextMode = when (_uiState.value.aspectRatioMode) {
            AspectRatioMode.FIT -> AspectRatioMode.ZOOM
            AspectRatioMode.ZOOM -> AspectRatioMode.FIXED_16_9
            AspectRatioMode.FIXED_16_9 -> AspectRatioMode.STRETCH
            AspectRatioMode.STRETCH -> AspectRatioMode.FIT
        }
        _uiState.update { it.copy(aspectRatioMode = nextMode) }
        controller?.setAspectMode(aspectModeString(nextMode))
        viewModelScope.launch {
            preferencesRepository.setPlayerAspectRatio(nextMode.name)
        }
        showAspectIndicator(nextMode)
        resetAutoHideTimer()
    }

     private fun findNextEpisode(episodes: List<EpisodeItem>, curSeason: Int, curEpisode: Int): EpisodeItem? {
        return episodes
            .filter { it.seasonNumber == curSeason && it.episodeNumber > curEpisode }
            .minByOrNull { it.episodeNumber }
            ?: episodes
                .filter { it.seasonNumber > curSeason }
                .minWithOrNull(compareBy({ it.seasonNumber }, { it.episodeNumber }))
    }

    private fun findPrevEpisode(episodes: List<EpisodeItem>, curSeason: Int, curEpisode: Int): EpisodeItem? {
        return episodes
            .filter { it.seasonNumber == curSeason && it.episodeNumber < curEpisode }
            .maxByOrNull { it.episodeNumber }
            ?: episodes
                .filter { it.seasonNumber < curSeason }
                .maxWithOrNull(compareBy({ it.seasonNumber }, { it.episodeNumber }))
    }

    fun playNextEpisode() {
        val saveJob = savePlaybackProgress(notifyCloud = false, triggerScrobble = true, isExplicitUserSave = true)
        playbackSyncCoordinator.onPlaybackEndedOrExited(saveJob)
        val curSeason = _uiState.value.seasonNumber ?: 1
        val curEpisode = _uiState.value.episodeNumber ?: 1
        val eps = loadedEpisodes.ifEmpty { _uiState.value.availableEpisodes }
        val nextEp = findNextEpisode(eps, curSeason, curEpisode) ?: return

        loadStream(
            mediaId = currentMediaId ?: "",
            episodeData = nextEp.data,
            provider = currentProvider,
            type = currentType,
            title = _uiState.value.mediaTitle,
            epTitle = nextEp.title,
            season = nextEp.seasonNumber,
            episode = nextEp.episodeNumber
        )
    }

    fun playPrevEpisode() {
        val saveJob = savePlaybackProgress(notifyCloud = false, triggerScrobble = true, isExplicitUserSave = true)
        playbackSyncCoordinator.onPlaybackEndedOrExited(saveJob)
        val curSeason = _uiState.value.seasonNumber ?: 1
        val curEpisode = _uiState.value.episodeNumber ?: 1
        val eps = loadedEpisodes.ifEmpty { _uiState.value.availableEpisodes }
        val prevEp = findPrevEpisode(eps, curSeason, curEpisode) ?: return

        loadStream(
            mediaId = currentMediaId ?: "",
            episodeData = prevEp.data,
            provider = currentProvider,
            type = currentType,
            title = _uiState.value.mediaTitle,
            epTitle = prevEp.title,
            season = prevEp.seasonNumber,
            episode = prevEp.episodeNumber
        )
    }

    fun toggleControls() {
        if (_uiState.value.isScreenLocked) return
        val nextVisible = !_uiState.value.controlsVisible
        _uiState.update {
            it.copy(
                controlsVisible = nextVisible,
                isEpisodeSelectorOpen = if (!nextVisible) false else it.isEpisodeSelectorOpen,
                activeSidePanel = if (!nextVisible) PlayerSidePanelType.NONE else it.activeSidePanel
            )
        }
        if (nextVisible) {
            resetAutoHideTimer()
        } else {
            autoHideJob?.cancel()
        }
    }

    fun showControls() {
        if (_uiState.value.isScreenLocked) return
        _uiState.update { it.copy(controlsVisible = true) }
        resetAutoHideTimer()
    }

    fun hideControls() {
        _uiState.update {
            it.copy(
                controlsVisible = false,
                isEpisodeSelectorOpen = false,
                activeSidePanel = PlayerSidePanelType.NONE
            )
        }
        autoHideJob?.cancel()
    }

    fun resetAutoHideTimer(customDelayMs: Long? = null) {
        autoHideJob?.cancel()
        val isCurrentlyPlaying = controller?.isPlaying?.value == true || _uiState.value.isPlaying
        val isBufferingOrLoading = _uiState.value.isLoading || _uiState.value.isBuffering
        val isScrubbing = _uiState.value.isScrubbing
        val isPanelOpen = _uiState.value.isEpisodeSelectorOpen || _uiState.value.activeSidePanel != PlayerSidePanelType.NONE
        val isLocked = _uiState.value.isScreenLocked

        // Controls hide after 3.5 seconds of idle, but never while paused, buffering, scrubbing, or panel open
        if (isCurrentlyPlaying && !isBufferingOrLoading && !isScrubbing && !isPanelOpen && !isLocked) {
            val timeout = customDelayMs ?: if (_uiState.value.isEpisodeSelectorOpen) 8000L else 3500L
            autoHideJob = viewModelScope.launch {
                delay(timeout)
                _uiState.update {
                    it.copy(
                        controlsVisible = false,
                        isEpisodeSelectorOpen = false,
                        activeSidePanel = PlayerSidePanelType.NONE
                    )
                }
            }
        }
    }

    fun openSidePanel(panel: PlayerSidePanelType) {
        if (panel == PlayerSidePanelType.SOURCES) {
            probeAllPendingServers()
            probeUnlabeledHlsAudioInBackground()
        }
        _uiState.update {
            it.copy(
                activeSidePanel = panel,
                isEpisodeSelectorOpen = false,
                controlsVisible = true
            )
        }
        resetAutoHideTimer()
    }

    /**
     * Non-blocking capped background probe for unlabeled HLS playlists when user opens Sources.
     * Never probes cloud/download streams and never blocks initial auto-play.
     */
    private fun probeUnlabeledHlsAudioInBackground() {
        val candidates = _uiState.value.availableServers.filter { opt ->
            val src = opt.streamSource
            val url = src.url.trim()
            val isHls = src.container == com.netvio.core.model.StreamContainer.HLS ||
                src.isM3u8 ||
                url.contains(".m3u8", ignoreCase = true)
            !opt.isCloudStream &&
                !opt.isTorrent &&
                isHls &&
                opt.audioLanguages.isEmpty() &&
                url.startsWith("http", ignoreCase = true) &&
                probedHlsAudioUrls.add(url)
        }.take(4)

        if (candidates.isEmpty()) return
        candidates.forEach { opt ->
            viewModelScope.launch(Dispatchers.IO) {
                val detected = probeSemaphore.withPermit {
                    com.netvio.core.streams.AudioLanguageDiscovery.probeHlsAudioTracks(
                        m3u8Url = opt.streamSource.url,
                        headers = opt.streamSource.headers
                    )
                }
                if (detected.isNotEmpty()) {
                    val isMulti = SmartStreamSelection.isMultiAudioFlagged(detected, false)
                    val aBadge = com.netvio.core.streams.AudioLanguageDiscovery.formatLanguageBadges(detected)
                    val compactBadge = formatCompactLanguageBadge(detected, aBadge)
                    val updatedAudioBadge = when {
                        opt.audioFormat != null && aBadge != null -> "${opt.audioFormat} • $aBadge"
                        opt.audioFormat != null -> opt.audioFormat
                        else -> aBadge
                    }
                    _uiState.update { state ->
                        val updatedList = state.availableServers.map { existing ->
                            if (existing.id == opt.id && existing.audioLanguages.isEmpty()) {
                                existing.copy(
                                    audioLanguages = detected,
                                    isMultiAudio = isMulti,
                                    audioBadge = updatedAudioBadge ?: existing.audioBadge,
                                    languageBadge = compactBadge ?: existing.languageBadge
                                )
                            } else existing
                        }
                        state.copy(availableServers = updatedList)
                    }
                }
            }
        }
    }

    fun closeSidePanel() {
        _uiState.update { it.copy(activeSidePanel = PlayerSidePanelType.NONE) }
        resetAutoHideTimer()
    }

    fun setSmartFailoverEnabled(enabled: Boolean) {
        _uiState.update { it.copy(smartFailoverEnabled = enabled) }
        viewModelScope.launch { preferencesRepository.setSmartFailoverEnabled(enabled) }
    }

    fun setScreenLocked(locked: Boolean) {
        _uiState.update {
            it.copy(
                isScreenLocked = locked,
                controlsVisible = if (locked) false else true,
                activeSidePanel = PlayerSidePanelType.NONE,
                isEpisodeSelectorOpen = false
            )
        }
        if (!locked) {
            resetAutoHideTimer()
        } else {
            autoHideJob?.cancel()
        }
    }

    fun toggleScreenLock() {
        setScreenLocked(!_uiState.value.isScreenLocked)
    }

    fun showPinchBadge(label: String) {
        val cleanLabel = when (label.trim().uppercase()) {
            "FIT" -> "Fit to Screen"
            "FILL" -> "Fill Screen"
            else -> label
        }
        _uiState.update { it.copy(pinchAspectToast = cleanLabel) }
    }

    fun showOrientationIndicator(isPortrait: Boolean) {
        val label = if (isPortrait) "Portrait" else "Landscape"
        _uiState.update { it.copy(pinchAspectToast = label) }
        aspectToastDismissJob?.cancel()
        aspectToastDismissJob = viewModelScope.launch {
            delay(1400L)
            _uiState.update {
                if (it.pinchAspectToast == label) it.copy(pinchAspectToast = null) else it
            }
        }
    }

    fun triggerPinchAspect(mode: AspectRatioMode, label: String) {
        _uiState.update { it.copy(aspectRatioMode = mode) }
        controller?.setAspectMode(aspectModeString(mode))
        viewModelScope.launch {
            preferencesRepository.setPlayerAspectRatio(mode.name)
        }
        showAspectIndicator(mode)
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.25f, 3.0f)
        controller?.setSpeed(clamped)
        pre2xSpeed = clamped
        _uiState.update { it.copy(playbackSpeed = clamped) }
        viewModelScope.launch {
            preferencesRepository.setPlayerPlaybackSpeed(clamped)
        }
        resetAutoHideTimer()
    }

    fun onHold2xStart() {
        val live = controller ?: return
        if (!_uiState.value.isFastForwarding2x) {
            pre2xSpeed = _uiState.value.playbackSpeed
            live.setSpeed(2.0f)
            _uiState.update { it.copy(isFastForwarding2x = true) }
        }
    }

    fun onHold2xEnd() {
        val live = controller ?: return
        if (_uiState.value.isFastForwarding2x) {
            live.setSpeed(pre2xSpeed)
            _uiState.update { it.copy(isFastForwarding2x = false) }
        }
    }

    fun setSeekInterval(seconds: Int) {
        viewModelScope.launch {
            preferencesRepository.setSeekIntervalSeconds(seconds)
        }
        _uiState.update { it.copy(seekIntervalSeconds = seconds) }
    }

    fun setAspectRatio(mode: AspectRatioMode) {
        _uiState.update { it.copy(aspectRatioMode = mode) }
        controller?.setAspectMode(aspectModeString(mode))
        viewModelScope.launch {
            preferencesRepository.setPlayerAspectRatio(mode.name)
        }
        showAspectIndicator(mode)
        resetAutoHideTimer()
    }

    fun toggleEpisodeSelector() {
        setEpisodeSelectorOpen(!_uiState.value.isEpisodeSelectorOpen)
    }

    fun setEpisodeSelectorOpen(isOpen: Boolean) {
        _uiState.update {
            it.copy(
                isEpisodeSelectorOpen = isOpen,
                selectedSeasonForSelector = if (isOpen) {
                    it.seasonNumber ?: it.selectedSeasonForSelector
                } else {
                    it.selectedSeasonForSelector
                },
                activeSidePanel = if (isOpen) PlayerSidePanelType.NONE else it.activeSidePanel,
                controlsVisible = if (isOpen) true else it.controlsVisible
            )
        }
        resetAutoHideTimer(if (isOpen) null else 3500L)
    }

    fun selectSeasonInSelector(season: Int) {
        _uiState.update { it.copy(selectedSeasonForSelector = season) }
        resetAutoHideTimer()

        val detail = currentLoadedDetail
        if (detail != null && season > 0 && !repository.isSeasonLoaded(detail, season)) {
            val key = "${detail.id}:$season"
            if (loadingSelectorSeasons.add(key)) {
                _uiState.update { it.copy(isEpisodesLoading = true) }
                viewModelScope.launch(Dispatchers.IO) {
                    try {
                        val enriched = repository.loadSeasonEpisodes(detail, season)
                        val loadedSeasonEps = enriched.episodes.filter { it.seasonNumber == season }
                        if (loadedSeasonEps.isNotEmpty() && currentLoadedDetail?.id == detail.id) {
                            val currentEps = currentLoadedDetail?.episodes ?: loadedEpisodes
                            val merged = (currentEps.filter { it.seasonNumber != season } + loadedSeasonEps)
                                .distinctBy { it.seasonNumber to it.episodeNumber }
                                .sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
                            loadedEpisodes = merged
                            currentLoadedDetail = currentLoadedDetail?.copy(episodes = merged)
                            _uiState.update { it.copy(availableEpisodes = merged) }
                        }
                    } catch (_: Throwable) {
                    } finally {
                        loadingSelectorSeasons.remove(key)
                        if (loadingSelectorSeasons.isEmpty()) {
                            _uiState.update { it.copy(isEpisodesLoading = false) }
                        }
                    }
                }
            }
        }
    }

    fun selectEpisode(episode: EpisodeItem) {
        if (episode.seasonNumber == _uiState.value.seasonNumber &&
            episode.episodeNumber == _uiState.value.episodeNumber
        ) {
            setEpisodeSelectorOpen(false)
            return
        }
        val saveJob = savePlaybackProgress(notifyCloud = false, triggerScrobble = true, isExplicitUserSave = true)
        playbackSyncCoordinator.onPlaybackEndedOrExited(saveJob)
        _uiState.update {
            it.copy(
                isEpisodeSelectorOpen = false,
                activeSidePanel = PlayerSidePanelType.NONE,
                controlsVisible = false
            )
        }
        autoHideJob?.cancel()
        val mediaId = currentMediaId ?: return
        loadStream(
            mediaId = mediaId,
            episodeData = episode.data,
            provider = currentProvider,
            type = if (currentType == MediaType.ANIME) MediaType.ANIME else MediaType.TV_SERIES,
            title = _uiState.value.mediaTitle,
            epTitle = episode.title,
            season = episode.seasonNumber,
            episode = episode.episodeNumber
        )
    }

    fun showToast(message: String, durationMs: Long = 1500L) {
        toastJob?.cancel()
        _uiState.update { it.copy(toastMessage = message) }
        toastJob = viewModelScope.launch {
            delay(durationMs)
            _uiState.update { it.copy(toastMessage = null) }
        }
    }

    fun retry() {
        currentMediaId?.let { mediaId ->
            loadStream(
                mediaId = mediaId,
                episodeData = currentEpisodeData,
                provider = currentProvider,
                type = currentType,
                title = _uiState.value.mediaTitle,
                epTitle = _uiState.value.episodeTitle,
                season = _uiState.value.seasonNumber,
                episode = _uiState.value.episodeNumber
            )
        }
    }

    private fun startPositionTicker() {
        tickerJob?.cancel()
        tickerJob = viewModelScope.launch {
            while (isActive) {
              // A ticker exception must never kill the
              // process mid-playback (both engines share
              // this loop): log it and keep ticking.
              try {
                val live = controller
                if (live != null) {
                    val pos = live.positionMs.value.coerceAtLeast(0L)
                    val buffered = live.bufferedMs.value.coerceAtLeast(0L)
                    val engineDuration = live.durationMs.value
                    val playing = live.isPlaying.value
                    val state = live.playbackState.value
                    // Paused (incl. paused seek) is not
                    // buffering: stall/starvation watchdogs
                    // must not fire while the user holds pause.
                    val isBuffering = playWhenReadyIntent &&
                        (_uiState.value.isBuffering ||
                            live.isBuffering.value ||
                            state == PlayerPlaybackState.LOADING)
                    val nowMs = System.currentTimeMillis()
                    if (playing && nowMs - lastMemoryLogMs >= 60_000L) {
                        lastMemoryLogMs = nowMs
                        com.netvio.core.logs.NetvioLog.playerEvent(
                            "Memory ${memorySnapshot()} " +
                                "pos=${pos}ms"
                        )
                    }

                    if (buffered > lastBufferedPositionMs) {
                        lastBufferedGrowthMs = nowMs
                    }

                    // Unconditional startup watchdog (not gated
                    // by smart failover): no READY and no
                    // buffered/position growth for 45s (60s
                    // while sources are still resolving) ends
                    // in failover or the error screen instead
                    // of a forever spinner with dead controls.
                    val startupStalled = (isBuffering ||
                        _uiState.value.isLoading) && !playing &&
                        state != PlayerPlaybackState.READY &&
                        _uiState.value.userError == null &&
                        !loadingPauseIntent
                    if (startupStalled) {
                        val stallStart = startupStallStartMs
                        if (stallStart == null ||
                            buffered > startupStallBufferedMs ||
                            pos > startupStallPosMs
                        ) {
                            startupStallStartMs = nowMs
                            startupStallBufferedMs = buffered
                            startupStallPosMs = pos
                        } else {
                            val limitMs = if (
                                _uiState.value.selectedServer == null
                            ) {
                                60_000L
                            } else {
                                45_000L
                            }
                            if (nowMs - stallStart >= limitMs) {
                                startupStallStartMs = null
                                android.util.Log.w(
                                    "PlayerViewModel",
                                    "Startup watchdog: no READY for " +
                                        "${nowMs - stallStart}ms, " +
                                        "buffered=${buffered}ms pos=${pos}ms"
                                )
                                fallbackToNextServer(
                                    _uiState.value.selectedServer,
                                    "Source did not start"
                                )
                            }
                        }
                    } else {
                        startupStallStartMs = null
                    }

                    // Smart failover stall watchdog. Progress
                    // signal is buffered-range growth (the
                    // engines own IO; no byte counters here).
                    if (_uiState.value.smartFailoverEnabled && isBuffering &&
                        !_uiState.value.isLoading
                    ) {
                        continuousPlayTimeMs = 0L
                        val curServer = _uiState.value.selectedServer
                        val urlLower = curServer?.streamSource?.url
                            ?.lowercase().orEmpty()
                        val isP2p = _uiState.value.isP2pStream ||
                            urlLower.startsWith("magnet:") ||
                            urlLower.contains("127.0.0.1") ||
                            urlLower.contains("localhost") ||
                            com.netvio.core.p2p.extractP2pStreamRequest(urlLower) != null
                        val isCloud = curServer?.isCloudStream == true ||
                            curServer?.streamSource?.isSequential == true
                        val is4k = curServer?.resolutionLabel
                            ?.contains("2160") == true ||
                            curServer?.resolutionLabel
                                ?.contains("4k", ignoreCase = true) == true
                        val isStartup = !videoFrameRendered
                        val isLive = isCurrentLiveStream ||
                            _uiState.value.isLiveStream
                        val maxGraceMs = when {
                            isLive && isStartup -> 15_000L
                            isP2p -> 40_000L
                            isCloud -> 35_000L
                            isStartup && is4k -> 40_000L
                            isStartup -> 30_000L
                            is4k -> 20_000L
                            else -> 15_000L
                        }

                        val startTime = bufferingStallStartTime
                        if (startTime == null) {
                            bufferingStallStartTime = nowMs
                            lastBufferedPositionMs = buffered
                            lastBufferedGrowthMs = nowMs
                            lastP2pBufferProgress =
                                _uiState.value.p2pBufferProgress
                            lastPeerCount = _uiState.value.p2pPeers
                            currentGracePeriodMs = when {
                                isLive && isStartup -> 10_000L
                                isP2p -> 14_000L
                                isStartup && is4k -> 25_000L
                                isStartup -> 15_000L
                                isCloud -> 15_000L
                                else -> 5_000L
                            }
                        } else {
                            val elapsedMs = nowMs - startTime

                            // Dead-swarm circuit breaker.
                            if (isP2p && elapsedMs >= 8_000L &&
                                _uiState.value.p2pPeers == 0 &&
                                _uiState.value.p2pSeeds == 0
                            ) {
                                android.util.Log.w(
                                    "PlayerViewModel",
                                    "Dead swarm detected at ${elapsedMs}ms " +
                                        "(0 peers, 0 seeds). Failover."
                                )
                                bufferingStallStartTime = null
                                triggerFailover(
                                    "Dead torrent swarm (no seeds or peers)"
                                )
                            } else if (!isP2p && isStartup &&
                                elapsedMs >= 6_500L && buffered <= 0L &&
                                pos <= 0L
                            ) {
                                // Zero-progress startup breaker.
                                android.util.Log.w(
                                    "PlayerViewModel",
                                    "No buffered data at ${elapsedMs}ms on " +
                                        "${curServer?.serverName}. Failover."
                                )
                                bufferingStallStartTime = null
                                triggerFailover("No data received from source")
                            } else {
                                // Buffered range still growing (or
                                // P2P swarm ramping) extends grace.
                                val bufferGrowing =
                                    buffered > lastBufferedPositionMs
                                if (bufferGrowing) {
                                    lastBufferedPositionMs = buffered
                                }
                                val p2pProgressing = isP2p && (
                                    _uiState.value.p2pDownloadSpeed >
                                        50 * 1024L ||
                                        _uiState.value.p2pBufferProgress >
                                        lastP2pBufferProgress ||
                                        _uiState.value.p2pPeers > lastPeerCount
                                    )
                                if (p2pProgressing) {
                                    lastP2pBufferProgress =
                                        _uiState.value.p2pBufferProgress
                                    lastPeerCount = _uiState.value.p2pPeers
                                }
                                if (bufferGrowing || p2pProgressing) {
                                    currentGracePeriodMs =
                                        (currentGracePeriodMs + 3_000L)
                                            .coerceAtMost(maxGraceMs)
                                }
                                if (elapsedMs > currentGracePeriodMs) {
                                    bufferingStallStartTime = null
                                    triggerFailover("Buffering stalled")
                                }
                            }
                        }
                    } else if (!_uiState.value.smartFailoverEnabled ||
                        state == PlayerPlaybackState.READY || playing
                    ) {
                        bufferingStallStartTime = null
                        lastBufferedPositionMs = buffered
                    }

                    // Transient budget resets only after 30s
                    // of sustained play, never on first frame
                    // or READY (that made retries infinite).
                    if (playing && videoFrameRendered) {
                        failoverSurfacedServerId = null
                        if (lastSustainedTickMs > 0L) {
                            sustainedPlayMs +=
                                (nowMs - lastSustainedTickMs)
                                    .coerceIn(0L, 2_000L)
                        }
                        lastSustainedTickMs = nowMs
                        if (sustainedPlayMs >= 30_000L &&
                            transientIoRetryCount > 0
                        ) {
                            transientIoRetryCount = 0
                            _uiState.value.selectedServer?.id?.let {
                                transientRetriesByServer.remove(it)
                            }
                        }
                    } else {
                        lastSustainedTickMs = 0L
                        if (!playing) sustainedPlayMs = 0L
                    }

                    // Continuous playback 90s bandwidth booster.
                    if (playing) {
                        continuousPlayTimeMs += 500L
                        if (continuousPlayTimeMs >= 90_000L) {
                            val tier = _uiState.value.selectedServer
                                ?.resolutionLabel
                                ?: _uiState.value.selectedQuality.label
                            val normTier = com.netvio.core.network
                                .BandwidthEstimator.Default.normalizeTier(tier)
                            if (boostedTiersForSession.add(normTier)) {
                                com.netvio.core.network.BandwidthEstimator
                                    .Default.onUnbufferedPlaybackAchieved(normTier)
                            }
                        }
                    }

                    // Starvation: buffering with no buffered
                    // growth for 5s steps quality down.
                    val starvationCandidate = isBuffering && !playing &&
                        state != PlayerPlaybackState.READY &&
                        videoFrameRendered
                    if (starvationCandidate) {
                        if (nowMs - lastBufferedGrowthMs >= 1_000L) {
                            starvationConsecutiveSeconds++
                            lastBufferedGrowthMs = nowMs
                            if (starvationConsecutiveSeconds >= 5) {
                                starvationConsecutiveSeconds = 0
                                stepDownQualityOnStarvation()
                            }
                        }
                    } else {
                        starvationConsecutiveSeconds = 0
                    }

                    // Black screen recovery: playing with a
                    // video track but no first frame. Grace
                    // 5s after load plus position actually
                    // advancing past 2.5s, so a slow first
                    // frame or a held resume position is not
                    // a false positive.
                    if (playing && pos > 2_500L &&
                        !videoFrameRendered &&
                        _uiState.value.userError == null &&
                        nowMs - loadStartedAtMs >= 5_000L
                    ) {
                        if (blackScreenFirstPosMs < 0L) {
                            blackScreenFirstPosMs = pos
                        }
                        val hasVideoTrack = lastPlayerTracks.any {
                            it.kind == TrackKind.VIDEO
                        }
                        val currentServer = _uiState.value.selectedServer
                        if (hasVideoTrack && currentServer != null &&
                            currentServer.id !in failedServerIds &&
                            pos >= blackScreenFirstPosMs + 2_000L
                        ) {
                            android.util.Log.w(
                                "PlayerViewModel",
                                "Black screen detected: playing at " +
                                    "${pos}ms but no frame. Switching..."
                            )
                            failedServerIds.add(currentServer.id)
                            val fallback = _uiState.value.availableServers
                                .firstOrNull {
                                    it.id !in failedServerIds &&
                                        !it.isCloudStream &&
                                        !it.resolutionLabel.contains("2160") &&
                                        !it.resolutionLabel.contains(
                                            "4k",
                                            ignoreCase = true
                                        )
                                } ?: _uiState.value.availableServers
                                .firstOrNull {
                                    it.id !in failedServerIds &&
                                        !it.isCloudStream
                                }
                            if (fallback != null &&
                                _uiState.value.smartFailoverEnabled
                            ) {
                                showToast(
                                    "Video stream unsupported. Switching " +
                                        "to ${fallback.serverName} " +
                                        "(${fallback.resolutionLabel})..."
                                )
                                selectServer(
                                    fallback,
                                    isUserExplicit = false,
                                    respectExplicitPick = true
                                )
                            } else {
                                // No fallback (or failover OFF):
                                // error screen, not black forever.
                                _uiState.update {
                                    it.copy(
                                        isLoading = false,
                                        isBuffering = false,
                                        userError =
                                            com.netvio.ui.util.UserError
                                                .SourceUnavailable,
                                        errorMessage = null
                                    )
                                }
                            }
                        }
                    }

                    val deferred = pendingDeferredSeekMs
                    if (pendingSeekTargetMs != null &&
                        seekHoldLanded(pos, state, isBuffering)
                    ) {
                        clearSeekHold()
                    }
                    val seekHold = pendingSeekTargetMs
                    if (!_uiState.value.isScrubbing &&
                        (state == PlayerPlaybackState.READY || playing ||
                            deferred != null || seekHold != null ||
                            awaitingSourceLoad)
                    ) {
                        val currentState = _uiState.value
                        val prevProgress = _playbackProgress.value
                        // While a switch is awaiting its load,
                        // controller pos/duration are still the OLD
                        // source's: hold the carried position
                        // and publish no duration.
                        val effectivePos = seekHold ?: deferred
                            ?: if (awaitingSourceLoad) {
                                prevProgress.currentPositionMs
                            } else {
                                pos
                            }
                        val resolvedDurationMs = when {
                            currentState.isLiveStream ||
                                isCurrentLiveStream -> 0L
                            // Switch awaiting its load: keep
                            // the previous duration as the
                            // display placeholder (position is
                            // held at the carry); zero here
                            // rendered the scrubber at the end.
                            awaitingSourceLoad ->
                                prevProgress.durationMs
                            engineDuration > 0L -> engineDuration
                            else -> maxOf(
                                currentState.durationMs,
                                prevProgress.durationMs
                            )
                        }
                        val resolvedBufferedMs = if (deferred != null) {
                            prevProgress.bufferedPositionMs
                        } else {
                            buffered
                        }
                        updatePlaybackProgressState(
                            positionMs = effectivePos,
                            bufferedMs = resolvedBufferedMs,
                            durationMs = resolvedDurationMs
                        )
                        if ((currentState.currentPositionMs == 0L &&
                                effectivePos > 0L) ||
                            (!awaitingSourceLoad &&
                                resolvedDurationMs > 0L &&
                                currentState.durationMs != resolvedDurationMs)
                        ) {
                            _uiState.update {
                                it.copy(
                                    currentPositionMs =
                                        if (it.currentPositionMs == 0L &&
                                            effectivePos > 0L
                                        ) {
                                            effectivePos
                                        } else {
                                            it.currentPositionMs
                                        },
                                    durationMs =
                                        if (resolvedDurationMs > 0L) {
                                            resolvedDurationMs
                                        } else {
                                            it.durationMs
                                        }
                                )
                            }
                        }
                        if (!currentState.isLiveStream &&
                            !isCurrentLiveStream
                        ) {
                            val tickNow = System.currentTimeMillis()
                            val deltaWallMs = if (lastTickerWallMs > 0L) {
                                (tickNow - lastTickerWallMs)
                                    .coerceIn(0L, 2_000L)
                            } else {
                                0L
                            }
                            lastTickerWallMs = tickNow
                            if (deferred == null && seekHold == null &&
                                !awaitingSourceLoad &&
                                state == PlayerPlaybackState.READY
                            ) {
                                val isRemoteProgressive = !activePlaybackIsOffline && !currentState.isOfflinePlayback &&
                                    currentState.selectedServer?.streamSource?.let { src ->
                                        val u = src.url.lowercase()
                                        u.startsWith("http") && !u.contains(".m3u8") && !u.contains(".mpd") &&
                                            !src.isM3u8 &&
                                            src.container != com.netvio.core.model.StreamContainer.HLS &&
                                            src.container != com.netvio.core.model.StreamContainer.DASH
                                    } == true
                                val hasPassedReadySettle = if (awaitingReadySettle) {
                                    readySettleElapsedMs += deltaWallMs
                                    resumeGuard.advanceReadySettle(
                                        deltaWallMs = deltaWallMs,
                                        isBuffering = false,
                                        isRemoteProgressive = isRemoteProgressive
                                    )
                                } else {
                                    false
                                }
                                val prevPhase = resumeGuard.phase
                                resumeGuard.onPlaybackPositionObserved(
                                    actualPositionMs = pos,
                                    actualDurationMs = resolvedDurationMs,
                                    isPlaying = playing,
                                    deltaWallMs = deltaWallMs,
                                    hasPassedReadySettle = hasPassedReadySettle
                                )
                                if (resumeGuard.phase ==
                                    ResumeGuardPhase.LANDED
                                ) {
                                    awaitingReadySettle = false
                                    readySettleElapsedMs = 0L
                                } else if (resumeGuard.phase ==
                                    ResumeGuardPhase.BLOCKED_UNSEEKABLE &&
                                    prevPhase !=
                                    ResumeGuardPhase.BLOCKED_UNSEEKABLE &&
                                    !unseekableNoticeShown
                                ) {
                                    unseekableNoticeShown = true
                                    awaitingReadySettle = false
                                    val msg = if (prevPhase == ResumeGuardPhase.SEEKING_USER) {
                                        val seekTarget = resumeGuard.activeSeekTargetMs
                                        if (seekTarget != null && seekTarget > 0L) {
                                            "This source can't seek to ${formatTimecode(seekTarget)} — saved progress is protected."
                                        } else {
                                            "This source can't seek — saved progress is protected."
                                        }
                                    } else {
                                        val protectedTime = formatTimecode(resumeGuard.canonicalProgressMs)
                                        "This source can't resume at $protectedTime — saved progress is protected."
                                    }
                                    showToast(msg, durationMs = 4000L)
                                }
                            }
                            if (seekHold == null && !awaitingSourceLoad) {
                                if (resumeGuard.canTriggerUpNextOrAutoAdvance()) {
                                    checkAndTriggerUpNext(
                                        effectivePos,
                                        resolvedDurationMs
                                    )
                                }
                                preloadNextEpisodeIfNeeded(
                                    effectivePos,
                                    resolvedDurationMs
                                )
                                checkSkipIntroAndOutro(
                                    effectivePos,
                                    resolvedDurationMs
                                )
                            }
                        }
                    }
                    updateSubtitleForPosition(
                        pendingSeekTargetMs ?: deferred ?: pos
                    )

                    val now = System.currentTimeMillis()
                    if (now - lastProgressSaveTimestamp >= 5_000L &&
                        playing && pos > 0L && deferred == null
                    ) {
                        if (resumeGuard.canPersistProgress(pos)) {
                            lastProgressSaveTimestamp = now
                            savePlaybackProgress(
                                notifyCloud = false,
                                triggerScrobble = false
                            )
                        }
                    }
                }
                val currentSpeed = _uiState.value.playbackSpeed
                val delayMs = when {
                    _uiState.value.isScrubbing -> 100L
                    activeSubtitleCues.isNotEmpty() ||
                        _uiState.value.selectedSubtitle.id != "off" ->
                        (50L / currentSpeed.coerceAtLeast(0.25f)).toLong()
                            .coerceIn(20L, 100L)
                    _uiState.value.controlsVisible -> 250L
                    else -> 500L
                }
                delay(delayMs)
              } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
              } catch (e: Throwable) {
                com.netvio.core.logs.NetvioLog.playerError(
                    "Ticker error: ${e.javaClass.simpleName} ${e.message}"
                )
                delay(500L)
              }
            }
        }
    }

    private var lastFailoverKey: String? = null
    private var lastFailoverAtMs = 0L
    // Server whose error was already surfaced (failover
    // disabled / explicit pick / no fallback): the stall
    // watchdog must not re-trigger every grace period
    // while the controller keeps buffering behind the error.
    // Cleared once playback is actually playing again.
    private var failoverSurfacedServerId: String? = null

    private fun triggerFailover(reason: String = "Buffering stalled") {
        // Same source failing through several probe paths
        // at once must fail over once, not three times.
        val failoverKey = reason + "|" +
            (_uiState.value.selectedServer?.id ?: "")
        val nowMs = System.currentTimeMillis()
        if (failoverKey == lastFailoverKey &&
            nowMs - lastFailoverAtMs < 1500
        ) {
            return
        }
        lastFailoverKey = failoverKey
        lastFailoverAtMs = nowMs
        val serverId = _uiState.value.selectedServer?.id
        if (serverId != null && serverId == failoverSurfacedServerId) {
            return
        }
        com.netvio.core.logs.NetvioLog.playerEvent(
            "Failover trigger: $reason"
        )
        if (userExplicitServerSelection) {
            failoverSurfacedServerId = serverId
            _uiState.update {
                it.copy(
                    isLoading = false,
                    isBuffering = false,
                    userError =
                        com.netvio.ui.util.UserError.SourceUnavailable,
                    errorMessage = null
                )
            }
            return
        }
        // Smart failover OFF is respected fully: no silent
        // source switch from any caller, error state only.
        if (!_uiState.value.smartFailoverEnabled) {
            failoverSurfacedServerId = serverId
            android.util.Log.w(
                "PlayerViewModel",
                "Smart failover disabled; not switching ($reason)"
            )
            _uiState.update {
                it.copy(
                    isLoading = false,
                    isBuffering = false,
                    userError = com.netvio.ui.util.UserError.SourceUnavailable,
                    errorMessage = null
                )
            }
            return
        }
        val currentServer = _uiState.value.selectedServer
        if (currentServer != null) {
            failedServerIds.add(currentServer.id)
        }
        val otherServers = _uiState.value.availableServers
            .filter { it.id !in failedServerIds && !it.isCloudStream }
            .sortedBy { if (it.healthCategory == ServerHealthCategory.UNWATCHABLE) 1 else 0 }
        if (otherServers.isNotEmpty()) {
            val fallback = otherServers.first()
            showToast("$reason. Switching to ${fallback.serverName}…")
            selectServer(
                fallback, isUserExplicit = false,
                respectExplicitPick = true
            )
        } else {
            if (streamJob?.isActive == true) {
                android.util.Log.d("PlayerViewModel", "triggerFailover: No fallback available yet, but streamJob is active. Waiting for more sources...")
                _uiState.update {
                    it.copy(
                        isLoading = true,
                        isBuffering = true,
                        userError = null,
                        errorMessage = null
                    )
                }
            } else {
                failoverSurfacedServerId = serverId
                android.util.Log.w("PlayerViewModel", "Stream source unreachable for ${currentServer?.serverName} ($reason)")
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        isBuffering = false,
                        userError = com.netvio.ui.util.UserError.SourceUnavailable,
                        errorMessage = null
                    )
                }
            }
        }
    }

    fun setDialogueBoostLevel(level: DialogueBoostLevel) {
        _uiState.update { it.copy(dialogueBoostLevel = level) }
        applyDialogueBoost(level)
        viewModelScope.launch {
            preferencesRepository.setPlayerDialogueBoostLevel(level.ordinal)
        }
        showToast("Dialogue Boost: ${level.label}")
    }

    // Live: AudioDspManager runs on the audio session.
    private fun applyDialogueBoost(
        level: DialogueBoostLevel = _uiState.value.dialogueBoostLevel
    ) {
        controller?.setAudioDsp(
            level.ordinal,
            _uiState.value.isNightModeDrcEnabled
        )
    }

    private fun applyNightModeDrc(
        enabled: Boolean = _uiState.value.isNightModeDrcEnabled
    ) {
        controller?.setAudioDsp(
            _uiState.value.dialogueBoostLevel.ordinal,
            enabled
        )
    }

     fun setNightModeDrc(enabled: Boolean) {
        _uiState.update { it.copy(isNightModeDrcEnabled = enabled) }
        applyNightModeDrc(enabled)
        viewModelScope.launch {
            preferencesRepository.setPlayerNightModeDrc(enabled)
        }
        showToast(if (enabled) "Night Mode DRC: On (Dialogue boosted, spikes limited)" else "Night Mode DRC: Off")
    }

     fun setSleepTimer(option: SleepTimerOption) {
        sleepTimerJob?.cancel()
        _uiState.update { it.copy(selectedSleepTimer = option) }

        if (option == SleepTimerOption.OFF) {
            _uiState.update { it.copy(sleepTimerRemainingSeconds = null) }
            sleepFadeVolumeFactor = 1.0f
            applyComposedVolume()
            showToast("Sleep timer turned off")
            return
        }

        if (option == SleepTimerOption.END_OF_EPISODE) {
            _uiState.update { it.copy(sleepTimerRemainingSeconds = null) }
            showToast("Playback will stop at end of episode")
            return
        }

        val totalSeconds = option.minutes * 60
        _uiState.update { it.copy(sleepTimerRemainingSeconds = totalSeconds) }
        showToast("Sleep timer set for ${option.label}")

        sleepTimerJob = viewModelScope.launch {
            var remaining = totalSeconds
            while (remaining > 0 && isActive) {
                delay(1000L)
                remaining--
                _uiState.update { it.copy(sleepTimerRemainingSeconds = remaining) }

                // In last 10 seconds, smoothly fade audio volume
                if (remaining <= 10) {
                    sleepFadeVolumeFactor =
                        (remaining / 10f).coerceIn(0f, 1f)
                    applyComposedVolume()
                }
            }

            if (isActive) {
                com.netvio.core.logs.NetvioLog.playerEvent(
                    "Sleep timer fired: pausing (no exit)"
                )
                controller?.pause()
                sleepFadeVolumeFactor = 1.0f
                applyComposedVolume()
                _uiState.update {
                    it.copy(
                        selectedSleepTimer = SleepTimerOption.OFF,
                        sleepTimerRemainingSeconds = null
                    )
                }
                showToast("Bedtime sleep timer: playback paused")
            }
        }
    }

    fun setSubtitleColor(color: String) {
        val clean = color.trim().uppercase()
        _uiState.update {
            it.copy(
                subtitleColor = clean,
                captionStyle = it.captionStyle.copy(color = clean)
            )
        }
        viewModelScope.launch {
            preferencesRepository.setSubtitleColor(clean)
        }
    }

    fun setSubtitleOutline(enabled: Boolean) {
        _uiState.update { it.copy(subtitleOutline = enabled) }
        viewModelScope.launch {
            preferencesRepository.setSubtitleOutline(enabled)
        }
    }

    fun playUpNextNow() {
        cancelUpNextCountdown()
        playNextEpisode()
    }

    fun dismissUpNextCard() {
        isUpNextDismissed = true
        cancelUpNextCountdown()
    }

    // Cancels the countdown and hides the card without
    // marking it dismissed (pause / seek-back): the ticker
    // re-arms it on resume if still inside the window.
    private fun cancelUpNextCountdown() {
        upNextJob?.cancel()
        upNextJob = null
        if (_uiState.value.showUpNextCard) {
            _uiState.update { it.copy(showUpNextCard = false) }
        }
    }

    private fun getNextEpisode(): EpisodeItem? {
        val curSeason = _uiState.value.seasonNumber ?: 1
        val curEpisode = _uiState.value.episodeNumber ?: 1
        val eps = loadedEpisodes.ifEmpty { _uiState.value.availableEpisodes }
        return findNextEpisode(eps, curSeason, curEpisode)
    }

    private fun preloadNextEpisodeIfNeeded(pos: Long, duration: Long) {
        if (!_uiState.value.hasNextEpisode || duration <= 0L || isCurrentLiveStream || _uiState.value.isLiveStream) return
        val remaining = duration - pos
        if (remaining !in 1L..90_000L) return
        val nextEp = _uiState.value.upNextEpisode ?: getNextEpisode() ?: return
        val mediaId = currentMediaId ?: return
        val key = "${mediaId}_s${nextEp.seasonNumber}_e${nextEp.episodeNumber}"
        if (preloadedNextEpisodeKey == key) return
        preloadedNextEpisodeKey = key
        preloadedNextEpisodeJob?.cancel()
        preloadedNextEpisodeJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val cType = if (currentType == MediaType.ANIME || currentType == MediaType.TV_SERIES) "tv" else "movie"
                val snapshot = com.netvio.core.streams.StreamsRepository.fetchStreamsSnapshot(
                    type = cType,
                    videoId = mediaId,
                    season = nextEp.seasonNumber,
                    episode = nextEp.episodeNumber,
                    title = _uiState.value.mediaTitle,
                    year = currentYear,
                    originalLanguage = currentOriginalLanguage,
                    imdbId = currentImdbId,
                    timeoutMs = 25_000L
                )
                val mapped = snapshot.mapNotNull { item ->
                    val rawUrl = item.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val subTracks = item.subtitles.map { sub ->
                        SubtitleTrack(
                            language = sub.name ?: sub.language,
                            url = sub.url,
                            headers = sub.headers ?: emptyMap()
                        )
                    }
                    StreamSource(
                        serverName = item.server ?: item.addonName ?: "Server",
                        url = rawUrl,
                        quality = item.quality ?: "Auto",
                        isM3u8 = item.container == com.netvio.core.model.StreamContainer.HLS || rawUrl.contains(".m3u8", ignoreCase = true),
                        headers = item.headers,
                        subtitles = subTracks,
                        infoHash = item.infoHash,
                        seeders = item.seeders,
                        fileIdx = item.fileIdx,
                        addonId = item.addonId,
                        season = nextEp.seasonNumber,
                        episode = nextEp.episodeNumber,
                        responseHeaders = item.responseHeaders,
                        resolutionLabel = item.quality ?: "",
                        matchScore = item.matchScore,
                        size = item.size,
                        isCached = item.isCached,
                        addonName = item.addonName,
                        container = item.container,
                        trackers = item.trackers,
                        isLive = item.isLive,
                        description = item.description,
                        primaryServer = item.server,
                        subServer = item.subServer,
                        streamType = item.streamType,
                        isAdaptive = item.isAdaptive,
                        audioFormat = item.audioFormat,
                        sourceType = item.sourceType,
                        tags = item.tags,
                        language = item.audioLanguages.firstOrNull(),
                        isOfficialProvider = item.isOfficialProvider
                    )
                }
                if (preloadedNextEpisodeKey == key) {
                    preloadedNextEpisodeStreams = mapped
                    android.util.Log.i("PlayerViewModel", "Preloaded ${mapped.size} stream(s) for next episode $key")
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun checkAndTriggerUpNext(pos: Long, duration: Long) {
        if (!resumeGuard.canTriggerUpNextOrAutoAdvance()) return
        if (!isAutoPlayNextEnabled || isUpNextDismissed ||
            !_uiState.value.hasNextEpisode || duration <= 0L ||
            _uiState.value.selectedSleepTimer ==
            SleepTimerOption.END_OF_EPISODE
        ) {
            return
        }
        val remaining = duration - pos
        if (remaining !in 1L..35_000L) {
            // Seeked back out of the window (or past the
            // end): countdown cancels, card hides.
            if (upNextJob != null) cancelUpNextCountdown()
            return
        }
        // Card shows at remaining <= 35s; the countdown is
        // aligned to the actual end so autoplay never cuts
        // the episode early. Paused playback never arms it.
        if (!playWhenReadyIntent ||
            controller?.isPlaying?.value != true
        ) {
            if (upNextJob != null) cancelUpNextCountdown()
            return
        }
        if (upNextJob != null) return
        val nextEp = _uiState.value.upNextEpisode ?: getNextEpisode() ?: return
        _uiState.update {
            it.copy(
                showUpNextCard = true,
                upNextCountdownSeconds =
                    ((remaining + 999L) / 1000L).toInt(),
                upNextEpisode = nextEp
            )
        }
        upNextJob = viewModelScope.launch {
            while (isActive) {
                delay(250L)
                if (isUpNextDismissed || !isAutoPlayNextEnabled) {
                    cancelUpNextCountdown()
                    return@launch
                }
                val live = controller ?: return@launch
                if (!playWhenReadyIntent) {
                    // Pause cancels; ticker re-arms on resume.
                    // Buffering alone does not: position is
                    // frozen, so the countdown simply waits.
                    cancelUpNextCountdown()
                    return@launch
                }
                val dur = live.durationMs.value
                    .takeIf { it > 0L } ?: _uiState.value.durationMs
                if (dur <= 0L) return@launch
                val rem = dur - live.positionMs.value
                if (rem > 35_000L) {
                    cancelUpNextCountdown()
                    return@launch
                }
                if (rem <= 0L) {
                    _uiState.update {
                        it.copy(
                            showUpNextCard = false,
                            upNextCountdownSeconds = 0
                        )
                    }
                    upNextJob = null
                    playNextEpisode()
                    return@launch
                }
                val secs = ((rem + 999L) / 1000L).toInt()
                if (_uiState.value.upNextCountdownSeconds != secs) {
                    _uiState.update {
                        it.copy(upNextCountdownSeconds = secs)
                    }
                }
            }
        }
    }

    private var hasPromptedSkipIntro = false
    private var currentAniSkipTimestamps: com.netvio.core.aniskip.SkipTimestamps? = null

    fun skipIntro() {
        hasPromptedSkipIntro = true
        _uiState.update { it.copy(showSkipIntro = false) }
        viewModelScope.launch {
            val aniEnd = currentAniSkipTimestamps?.introEndSeconds
            if (aniEnd != null && aniEnd > 0) {
                seekTo((aniEnd * 1000).toLong())
                showToast("Skipped intro (AniSkip)")
            } else {
                val introDur = _uiState.value.skipIntroSeconds
                seekRelative(introDur * 1000L)
                showToast("Skipped intro (+${introDur}s)")
            }
        }
    }

    fun dismissSkipIntro() {
        hasPromptedSkipIntro = true
        // The overlay X calls this for both intro and
        // outro; dismiss whichever is showing and keep it
        // dismissed (ticker must not re-set it).
        if (_uiState.value.showSkipOutro) {
            hasPromptedSkipOutro = true
        }
        _uiState.update {
            it.copy(showSkipIntro = false, showSkipOutro = false)
        }
    }

    fun dismissSkipOutro() {
        hasPromptedSkipOutro = true
        _uiState.update { it.copy(showSkipOutro = false) }
    }

    fun skipOutro() {
        hasPromptedSkipOutro = true
        if (_uiState.value.hasNextEpisode) {
            playNextEpisode()
        } else {
            val dur = _playbackProgress.value.durationMs.takeIf { it > 0L } ?: _uiState.value.durationMs
            val outroDurMs = _uiState.value.skipOutroSeconds.coerceIn(10, 180) * 1000L
            if (dur > 0L) {
                val target = ((controller?.positionMs?.value ?: _playbackProgress.value.currentPositionMs) + outroDurMs)
                    .coerceAtMost((dur - 2000L).coerceAtLeast(0L))
                seekTo(target)
                showToast("Skipped outro (+${_uiState.value.skipOutroSeconds}s)")
            }
        }
        _uiState.update { it.copy(showSkipOutro = false) }
    }

    private fun checkSkipIntroAndOutro(pos: Long, duration: Long) {
        // Skip intro/outro is series-only: movies and live
        // never show either prompt.
        val isSeries = currentType == MediaType.TV_SERIES ||
            currentType == MediaType.ANIME
        if (!isSeries || duration <= 180_000L) {
            if (_uiState.value.showSkipIntro ||
                _uiState.value.showSkipOutro
            ) {
                _uiState.update {
                    it.copy(showSkipIntro = false, showSkipOutro = false)
                }
            }
            return
        }
        val ani = currentAniSkipTimestamps
        val introStart = ani?.introStartSeconds
        val introEnd = ani?.introEndSeconds
        val outroStart = ani?.outroStartSeconds

        val isIntroRange = if (introStart != null && introEnd != null) {
            val startMs = (introStart * 1000).toLong()
            val endMs = (introEnd * 1000).toLong()
            pos in (startMs - 1000L)..endMs
        } else {
            pos in 3_000L..120_000L
        }

        val outroWindowMs = (_uiState.value.skipOutroSeconds.coerceIn(10, 180) * 1000L)
        val isOutroRange = if (outroStart != null) {
            val startMs = (outroStart * 1000).toLong()
            pos >= startMs
        } else {
            (duration - pos) in 5_000L..outroWindowMs
        }

        val dynamicIntroLabel = if (introStart != null && introStart > 20.0 && pos < (introStart * 1000).toLong()) {
            "Skip Recap"
        } else {
            "Skip Intro"
        }

        if (isIntroRange && !hasPromptedSkipIntro) {
            if (isAutoSkipIntroEnabled) {
                skipIntro()
            } else if (!_uiState.value.showSkipIntro) {
                _uiState.update { it.copy(showSkipIntro = true, skipIntroLabel = dynamicIntroLabel) }
            }
        } else if (!isIntroRange && _uiState.value.showSkipIntro) {
            _uiState.update { it.copy(showSkipIntro = false) }
        }

        if (!isOutroRange) {
            // Leaving the outro window (seek back) re-arms
            // the prompt for the next pass.
            hasPromptedSkipOutro = false
        }
        val showOutro = isOutroRange && !hasPromptedSkipOutro
        if (_uiState.value.showSkipOutro != showOutro) {
            _uiState.update { state ->
                state.copy(showSkipOutro = showOutro)
            }
        }
    }

    fun applySubtitlePreset(preset: com.netvio.ui.player.subtitles.SubtitlePreset) {
        _uiState.update { state ->
            val updated = preset.toConfigPreservingPlacement(state.captionStyle)
            state.copy(
                captionStyle = updated,
                subtitleSizeSp = updated.safeFontSizeSp,
                subtitleColor = updated.color,
                subtitleBackgroundEnabled = updated.backgroundEnabled,
                subtitleOutline = updated.outlineEnabled
            )
        }
        viewModelScope.launch {
            preferencesRepository.applyCaptionPreset(preset)
        }
    }

    fun setCaptionFontStyle(style: com.netvio.ui.player.subtitles.CaptionFontStyle) {
        _uiState.update { it.copy(captionStyle = it.captionStyle.copy(fontStyle = style)) }
        viewModelScope.launch { preferencesRepository.setCaptionFontStyle(style) }
    }

    fun setCaptionBold(bold: Boolean) {
        _uiState.update { it.copy(captionStyle = it.captionStyle.copy(isBold = bold)) }
        viewModelScope.launch { preferencesRepository.setCaptionBold(bold) }
    }

    fun setCaptionEdgeStyle(style: com.netvio.ui.player.subtitles.CaptionEdgeStyle) {
        _uiState.update {
            it.copy(
                captionStyle = it.captionStyle.copy(edgeStyle = style),
                subtitleOutline = style != com.netvio.ui.player.subtitles.CaptionEdgeStyle.NONE
            )
        }
        viewModelScope.launch { preferencesRepository.setCaptionEdgeStyle(style) }
    }

    fun setCaptionBackgroundStyle(style: com.netvio.ui.player.subtitles.CaptionBackgroundStyle) {
        _uiState.update {
            it.copy(
                captionStyle = it.captionStyle.copy(backgroundStyle = style),
                subtitleBackgroundEnabled = style != com.netvio.ui.player.subtitles.CaptionBackgroundStyle.NONE
            )
        }
        viewModelScope.launch { preferencesRepository.setCaptionBackgroundStyle(style) }
    }

    fun setCaptionBackgroundOpacity(opacityPercent: Int) {
        val clamped = opacityPercent.coerceIn(0, 100)
        _uiState.update { it.copy(captionStyle = it.captionStyle.copy(backgroundOpacityPercent = clamped)) }
        viewModelScope.launch { preferencesRepository.setCaptionBackgroundOpacity(clamped) }
    }

    fun setCaptionAnimationStyle(style: com.netvio.ui.player.subtitles.CaptionAnimationStyle) {
        _uiState.update { it.copy(captionStyle = it.captionStyle.copy(animationStyle = style)) }
        viewModelScope.launch { preferencesRepository.setCaptionAnimationStyle(style) }
    }

    fun setCaptionVerticalPosition(position: com.netvio.ui.player.subtitles.CaptionVerticalPosition) {
        _uiState.update { it.copy(captionStyle = it.captionStyle.copy(verticalPosition = position)) }
        viewModelScope.launch { preferencesRepository.setCaptionVerticalPosition(position) }
    }

    fun setCaptionHorizontalAlign(align: com.netvio.ui.player.subtitles.CaptionHorizontalAlign) {
        _uiState.update { it.copy(captionStyle = it.captionStyle.copy(horizontalAlign = align)) }
        viewModelScope.launch { preferencesRepository.setCaptionHorizontalAlign(align) }
    }

    fun setCaptionVerticalOffsetPercent(offsetPercent: Int) {
        val clamped = offsetPercent.coerceIn(
            0,
            com.netvio.ui.player.subtitles.CaptionStyleConfig.MAX_VERTICAL_OFFSET_PERCENT
        )
        _uiState.update { it.copy(captionStyle = it.captionStyle.copy(verticalOffsetPercent = clamped)) }
        viewModelScope.launch { preferencesRepository.setCaptionVerticalOffsetPercent(clamped) }
    }

    fun resetCaptionStyleDefaults() {
        val def = com.netvio.ui.player.subtitles.CaptionStyleConfig()
        _uiState.update {
            it.copy(
                captionStyle = def,
                subtitleSizeSp = def.safeFontSizeSp,
                subtitleColor = def.color,
                subtitleBackgroundEnabled = def.backgroundEnabled,
                subtitleOutline = def.outlineEnabled
            )
        }
        viewModelScope.launch { preferencesRepository.resetCaptionStyleDefaults() }
    }

    private fun dispatchScrobble(action: String, progressPercent: Float, forceAction: Boolean = false) {
        val mediaId = currentMediaId ?: return
        val profileType = com.netvio.data.profile.ProfileManager.getInstance(getApplication()).activeProfile.value?.type
        if (!com.netvio.data.sync.TrackerReconciliationPolicy.shouldSyncTrackersForProfile(profileType)) return

        val mediaKey = "${mediaId}_s${_uiState.value.seasonNumber ?: -1}_e${_uiState.value.episodeNumber ?: -1}"
        synchronized(this) {
            if (action == "start" && progressPercent < 10f && completedScrobbleKey == mediaKey) {
                completedScrobbleKey = null
            }
            if (action == "stop" && completedScrobbleKey == mediaKey) return

            val now = System.currentTimeMillis()
            if (!forceAction && action == lastScrobbleAction && mediaKey == lastScrobbleMediaKey && now - lastScrobbleTimestampMs < 15_000L) {
                return
            }
            lastScrobbleTimestampMs = now
            lastScrobbleAction = action
            lastScrobbleMediaKey = mediaKey
            if (action == "stop") {
                completedScrobbleKey = mediaKey
            }
        }

        scrobbleToTrakt(action, progressPercent)
        scrobbleToSimkl(action, progressPercent)
    }

    private fun scrobbleToTrakt(action: String, progressPercent: Float) {
        persistenceScope.launch {
            try {
                val token = preferencesRepository.traktAccessToken.first()
                val enabled = preferencesRepository.traktScrobbleEnabled.first()
                if (!enabled || token.isBlank()) return@launch
                val isTv = currentType == MediaType.TV_SERIES ||
                    (currentType == MediaType.ANIME && (_uiState.value.seasonNumber != null || _uiState.value.episodeNumber != null || _uiState.value.availableEpisodes.isNotEmpty()))
                val cleanId = currentMediaId?.trim()?.removePrefix("tmdb:")?.removePrefix("tmdb/")
                val tmdbLong = cleanId?.toLongOrNull()
                val imdbStr = currentImdbId?.takeIf { it.startsWith("tt") } ?: cleanId?.takeIf { it.startsWith("tt") }
                val traktIds = com.netvio.core.sync.trakt.TraktIds(tmdb = tmdbLong, imdb = imdbStr)
                val body = if (isTv) {
                    com.netvio.core.sync.trakt.TraktScrobbleBody(
                        show = com.netvio.core.sync.trakt.TraktShow(
                            title = _uiState.value.mediaTitle,
                            year = currentYear,
                            ids = traktIds
                        ),
                        episode = com.netvio.core.sync.trakt.TraktEpisode(
                            season = _uiState.value.seasonNumber ?: 1,
                            number = _uiState.value.episodeNumber ?: 1,
                            title = _uiState.value.episodeTitle
                        ),
                        progress = progressPercent.coerceIn(0f, 100f)
                    )
                } else {
                    com.netvio.core.sync.trakt.TraktScrobbleBody(
                        movie = com.netvio.core.sync.trakt.TraktMovie(
                            title = _uiState.value.mediaTitle,
                            year = currentYear,
                            ids = traktIds
                        ),
                        progress = progressPercent.coerceIn(0f, 100f)
                    )
                }
                val result = com.netvio.core.sync.trakt.TraktClient.getInstance().scrobble(action, token, body)
                if (result.isFailure && result.exceptionOrNull()?.message?.contains("401") == true) {
                    val refreshed = com.netvio.data.sync.MediaSyncManager
                        .getInstance(getApplication())
                        .refreshTraktTokenOnUnauthorized(token)
                    if (!refreshed.isNullOrBlank()) {
                        com.netvio.core.sync.trakt.TraktClient.getInstance().scrobble(action, refreshed, body)

                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun scrobbleToSimkl(action: String, progressPercent: Float) {

        persistenceScope.launch {
            try {
                val token = preferencesRepository.simklAccessToken.first()
                val enabled = preferencesRepository.simklScrobbleEnabled.first()
                if (!enabled || token.isBlank()) return@launch
                val isTv = currentType == MediaType.TV_SERIES ||
                    (currentType == MediaType.ANIME && (_uiState.value.seasonNumber != null || _uiState.value.episodeNumber != null || _uiState.value.availableEpisodes.isNotEmpty()))
                val cleanId = currentMediaId?.trim()?.removePrefix("tmdb:")?.removePrefix("tmdb/")
                val tmdbLong = cleanId?.toLongOrNull()
                val imdbStr = currentImdbId?.takeIf { it.startsWith("tt") } ?: cleanId?.takeIf { it.startsWith("tt") }
                val simklIds = com.netvio.core.sync.simkl.SimklIds(tmdb = tmdbLong, imdb = imdbStr)
                val clampedProgress = progressPercent.coerceIn(0f, 100f)

                val payload = if (isTv) {
                    com.netvio.core.sync.simkl.SimklScrobblePayload(
                        show = com.netvio.core.sync.simkl.SimklScrobbleItem(
                            title = _uiState.value.mediaTitle,
                            year = currentYear,
                            ids = simklIds
                        ),
                        episode = com.netvio.core.sync.simkl.SimklEpisodeItem(
                            season = _uiState.value.seasonNumber ?: 1,
                            number = _uiState.value.episodeNumber ?: 1
                        ),
                        progress = clampedProgress
                    )
                } else {
                    com.netvio.core.sync.simkl.SimklScrobblePayload(
                        movie = com.netvio.core.sync.simkl.SimklScrobbleItem(
                            title = _uiState.value.mediaTitle,
                            year = currentYear,
                            ids = simklIds
                        ),
                        progress = clampedProgress
                    )
                }
                com.netvio.core.sync.simkl.SimklClient.getInstance().scrobble(action, token, payload)

                if (action == "pause" || action == "stop") {
                    val toStatus = if (!isTv && clampedProgress >= 90f) "completed" else "watching"
                    val syncItem = com.netvio.core.sync.simkl.SimklSyncItem(
                        title = _uiState.value.mediaTitle,
                        to = toStatus,
                        ids = simklIds
                    )
                    val listPayload = if (isTv) {
                        com.netvio.core.sync.simkl.SimklSyncPayload(shows = listOf(syncItem))
                    } else {
                        com.netvio.core.sync.simkl.SimklSyncPayload(movies = listOf(syncItem))
                    }
                    com.netvio.core.sync.simkl.SimklClient.getInstance().addToLibrary(token, listPayload)
                }

            } catch (_: Exception) {}
        }
    }

    fun searchExternalSubtitles() {
        val title = _uiState.value.mediaTitle
        if (title.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(isSearchingExternalSubtitles = true) }
                showToast("Searching subtitles online...")
            }
            val foundSubs = try {
                val imdb = currentImdbId ?: Regex("""tt\d+""").find("${currentMediaId.orEmpty()} ${currentEpisodeData.orEmpty()}")?.value
                val curUrl = _uiState.value.selectedServer?.streamSource?.url
                val fname = curUrl?.let { urlStr ->
                    if (urlStr.startsWith("file://") || urlStr.startsWith("/")) {
                        java.io.File(urlStr.removePrefix("file://")).name
                    } else {
                        try { android.net.Uri.parse(urlStr).lastPathSegment } catch (_: Exception) { null }
                    }
                }
                val vSize = curUrl?.let { urlStr ->
                    if (urlStr.startsWith("file://") || urlStr.startsWith("/")) {
                        val f = java.io.File(urlStr.removePrefix("file://"))
                        if (f.exists()) f.length() else null
                    } else null
                }
                ExternalSubtitleEngine.searchSubtitles(
                    title = title,
                    season = _uiState.value.seasonNumber,
                    episode = _uiState.value.episodeNumber,
                    imdbId = imdb,
                    videoSize = vSize,
                    filename = fname
                )
            } catch (_: Exception) {
                emptyList()
            }
            withContext(Dispatchers.Main) {
                _uiState.update { it.copy(isSearchingExternalSubtitles = false) }
                if (foundSubs.isEmpty()) {
                    showToast("No external subtitles found")
                } else {
                    val existingUrls = _uiState.value.availableSubtitles.mapNotNull { it.url }.toSet()
                    val newOptions = foundSubs.filter { it.url !in existingUrls }.mapIndexed { index, sub ->
                        SubtitleOption(
                            id = "ext_${System.currentTimeMillis()}_$index",
                            label = sub.language,
                            language = sub.language,
                            url = sub.url
                        )
                    }
                    if (newOptions.isNotEmpty()) {
                        newOptions.forEach { opt ->
                            opt.url?.let { url ->
                                foundExternalSubtitles.add(
                                    SubtitleTrack(
                                        url = url,
                                        language = opt.language ?: opt.label,
                                        name = opt.label
                                    )
                                )
                            }
                        }
                        _uiState.update { state ->
                            state.copy(availableSubtitles = state.availableSubtitles + newOptions)
                        }
                        showToast("Added ${newOptions.size} external subtitles")
                    } else {
                        showToast("External subtitles already loaded")
                    }
                }
            }
        }
    }

    private suspend fun autoFetchExternalSubtitlesIfNeeded(title: String, season: Int?, episode: Int?) {
        if (!isExternalSubtitlesEnabled) return
        if (_uiState.value.availableSubtitles.size > 1) return
        try {
            val imdb = currentImdbId ?: Regex("""tt\d+""").find("${currentMediaId.orEmpty()} ${currentEpisodeData.orEmpty()}")?.value
            val curUrl = _uiState.value.selectedServer?.streamSource?.url
            val fname = curUrl?.let { urlStr ->
                if (urlStr.startsWith("file://") || urlStr.startsWith("/")) {
                    java.io.File(urlStr.removePrefix("file://")).name
                } else {
                    try { android.net.Uri.parse(urlStr).lastPathSegment } catch (_: Exception) { null }
                }
            }
            val vSize = curUrl?.let { urlStr ->
                if (urlStr.startsWith("file://") || urlStr.startsWith("/")) {
                    val f = java.io.File(urlStr.removePrefix("file://"))
                    if (f.exists()) f.length() else null
                } else null
            }
            val foundSubs = ExternalSubtitleEngine.searchSubtitles(
                title = title,
                season = season,
                episode = episode,
                imdbId = imdb,
                videoSize = vSize,
                filename = fname,
                preferredLanguage = userPreferredSubtitleLanguage
            )
            if (foundSubs.isNotEmpty()) {
                val existingUrls = _uiState.value.availableSubtitles.mapNotNull { it.url }.toSet()
                val newOptions = foundSubs.filter { it.url !in existingUrls }.mapIndexed { index, sub ->
                    SubtitleOption(
                        id = "ext_auto_${System.currentTimeMillis()}_$index",
                        label = sub.language,
                        language = sub.language,
                        url = sub.url
                    )
                }
                if (newOptions.isNotEmpty()) {
                    // Subtitles stay OFF: found subs only join
                    // the panel (and the next load request).
                    newOptions.forEach { opt ->
                        opt.url?.let { url ->
                            foundExternalSubtitles.add(
                                SubtitleTrack(
                                    url = url,
                                    language = opt.language ?: opt.label,
                                    name = opt.label
                                )
                            )
                        }
                    }
                    withContext(Dispatchers.Main) {
                        _uiState.update { state ->
                            state.copy(
                                availableSubtitles = (state.availableSubtitles + newOptions).distinctBy { it.url ?: it.id }
                            )
                        }
                    }
                }
            }
        } catch (_: Exception) {}
    }

    fun savePlaybackProgress(
        notifyCloud: Boolean = false,
        triggerScrobble: Boolean = false,
        scrobbleAction: String? = null,
        isExplicitUserSave: Boolean = false
    ): Job? {
        if (isCurrentLiveStream || currentType == MediaType.LIVE_TV || _uiState.value.isLiveStream) return null
        val mediaId = currentMediaId ?: return null
        if (pendingDeferredSeekMs != null) return null
        val rawPos = controller?.positionMs?.value?.takeIf { it > 0L }
            ?: _playbackProgress.value.currentPositionMs.takeIf { it > 0L }
            ?: _uiState.value.currentPositionMs
        // Explicit exit/pause save after a seek-back (seek
        // may not have landed yet) persists the rewound
        // position; canonical decreases with it.
        val pos = if (isExplicitUserSave) {
            resumeGuard.explicitSavePositionMs(rawPos)
        } else {
            rawPos
        }
        val duration = controller?.durationMs?.value?.takeIf { it > 0L } ?: _playbackProgress.value.durationMs.takeIf { it > 0L } ?: _uiState.value.durationMs
        if (!resumeGuard.canPersistProgress(
                pos,
                isExplicitUserSave = isExplicitUserSave
            )
        ) {
            return null
        }

        val isTv = currentType == MediaType.TV_SERIES ||
            (currentType == MediaType.ANIME && (_uiState.value.seasonNumber != null || _uiState.value.episodeNumber != null || _uiState.value.availableEpisodes.isNotEmpty()))
        val s = if (isTv) _uiState.value.seasonNumber else null
        val e = if (isTv) _uiState.value.episodeNumber else null
        val epTitle = if (isTv) _uiState.value.episodeTitle else null

        val progressPercent = if (duration > 0L) (pos.toFloat() / duration.toFloat()) * 100f else 0f
        val isCompletedThreshold = resumeGuard.canMarkCompleted(pos, duration)
        val resolvedAction = when {
            isCompletedThreshold -> "stop"
            scrobbleAction != null && scrobbleAction != "stop" -> scrobbleAction
            else -> "pause"
        }

        if (triggerScrobble && resumeGuard.canTriggerScrobble(resolvedAction)) {
            dispatchScrobble(
                action = resolvedAction,
                progressPercent = progressPercent,
                forceAction = (resolvedAction == "stop" || scrobbleAction == null)
            )
        }

        return persistenceScope.launch {
            libraryRepository.updatePlaybackProgress(
                mediaId = mediaId,
                title = _uiState.value.mediaTitle,
                episodeTitle = epTitle,
                seasonNumber = s,
                episodeNumber = e,
                currentPositionMs = pos,
                durationMs = duration,
                backdropUrl = currentBackdropUrl,
                posterUrl = currentPosterUrl,
                provider = currentProvider ?: _uiState.value.providerName,
                mediaType = currentType.name,
                episodeData = currentEpisodeData,
                notifyCloud = notifyCloud,
                allowComplete = isCompletedThreshold
            )
        }
    }

    private fun cleanAnimeTitle(raw: String): String {
        var s = raw.replace(Regex("(?i)\\(.*?\\)|\\[.*?\\]"), " ")
        s = s.replace(Regex("""(?i)\b(?:4k|2160p|1080p|720p|480p|uhd|fhd|hd|bluray|blu-ray|web-dl|webrip|brrip|dvdrip|hdtv|remux|hevc|x265|x264|avc|10bit|hdr|dovi|sdr|aac|atmos|ddp|truehd|multi|dual\s*audio|hindi|english|season\s*\d+|s\d+e\d+|series)\b"""), " ")
        s = s.replace(Regex("[^a-zA-Z0-9 ]"), " ")
        return s.replace(Regex("\\s+"), " ").trim()
    }

    fun dismissResumeNotice() {
        resumeDismissJob?.cancel()
        _uiState.update { it.copy(resumeNotice = null) }
    }

    fun onExitPlayer(reason: String = "unknown") {
        if (!hasExitedPlayer.compareAndSet(false, true)) {
            com.netvio.core.logs.NetvioLog.playerEvent(
                "Player exit ignored (already exited) reason=$reason"
            )
            return
        }
        com.netvio.core.logs.NetvioLog.playerEvent(
            "Player exit reason=$reason pos=" +
                "${controller?.positionMs?.value} dur=" +
                "${controller?.durationMs?.value} playing=" +
                "${controller?.isPlaying?.value}"
        )
        backgroundPlaybackActive = false
        stopBackgroundAudioService()
        BackgroundPlaybackController.clearCallbacks()
        val saveJob = savePlaybackProgress(notifyCloud = false, triggerScrobble = true, isExplicitUserSave = true)
        playbackSyncCoordinator.onPlaybackEndedOrExited(saveJob)
        seekDebounceJob?.cancel()
        clearSeekHold()
        pendingDeferredSeekMs = null
        unregisterNetworkCallback()
        sourcePrepJob?.cancel()
        fastStartJob?.cancel()
        preselectedWatchdogJob?.cancel()
        streamJob?.cancel()
        episodeProgressJob?.cancel()
        preloadedNextEpisodeJob?.cancel()
        try {
            com.netvio.core.network.PlayerPlaybackNetworking.cancelLoopbackPlaybackCalls()
        } catch (_: Throwable) {}
        val hadP2p = _uiState.value.isP2pStream
        try {
            com.netvio.core.p2p.P2pStreamingEngine.stopStream(evictTorrent = true)
        } catch (_: Throwable) {}
        if (hadP2p) {
            persistenceScope.launch {
                try {
                    if (preferencesRepository.autoClearP2pOnExit.first()) {
                        delay(450L)
                        com.netvio.data.cache.AppCacheManager.cleanP2pCacheIfIdle(getApplication())
                    }
                } catch (_: Throwable) {}
            }
        }
        p2pStateJob?.cancel()
        clearP2pTelemetry()
        cancelUpNextCountdown()
        tickerJob?.cancel()
        autoHideJob?.cancel()
        toastJob?.cancel()
        subtitleJob?.cancel()
        resumeDismissJob?.cancel()
        upNextJob?.cancel()
        sleepTimerJob?.cancel()
        controller?.let { live ->
            runCatching { live.pause() }
            releaseController(live)
        }
        attachedSurface = null
        abandonAudioFocus()
        unregisterNoisyReceiver()
    }

    internal fun deduplicateAndSortServers(
        options: List<ServerSourceOption>,
        hasDebrid: Boolean = isUserDebridActive(),
        debridStreamsFirst: Boolean = debridStreamsFirstCached,
        addonOrderIndex: Map<String, Int> = com.netvio.core.streams.StreamPriorityPolicy.buildAddonOrderIndex(
            com.netvio.core.addons.AddonRepository.getInstanceOrNull()?.uiState?.value?.addons.orEmpty()
        )
    ): List<ServerSourceOption> {
        if (options.isEmpty()) return emptyList()

        // Tier 1: Exact Transport Deduplication
        // Group by exact transport identifier:
        // - Torrent: "torrent:<lower-infoHash>:<fileIdx>"
        // - Direct URL: "url:<normalized-playback-url>"
        // When transport keys match, keep the option with the highest seeders or richer metadata.
        val transportGroups = options.groupBy { opt ->
            computeTransportKey(opt.streamSource)
        }

        val tier1Deduped = transportGroups.values.map { group ->
            if (group.size == 1) {
                val single = group.first()
                val rawIsTorrent = single.isTorrent || single.streamSource.infoHash != null ||
                    single.streamSource.url.startsWith("magnet:", ignoreCase = true) ||
                    single.streamSource.url.startsWith("torrent:", ignoreCase = true) ||
                    single.streamSource.url.startsWith("torrent://", ignoreCase = true) ||
                    com.netvio.core.p2p.extractP2pStreamRequest(single.streamSource.url, single.streamSource.infoHash) != null
                val effectiveIsTorrent = if (!hasDebrid && (single.isCached || single.streamSource.isCached)) rawIsTorrent else single.isTorrent
                val probedSeek = lookupProbedSeekability(single.streamSource.url)
                val updatedCloud = when {
                    effectiveIsTorrent || single.streamSource.isLive -> false
                    probedSeek == SeekabilityStatus.NON_SEEKABLE_CLOUD -> true
                    probedSeek == SeekabilityStatus.SEEKABLE -> false
                    else -> single.isCloudStream
                }
                if ((!hasDebrid && (single.isCached || single.streamSource.isCached)) || updatedCloud != single.isCloudStream) {
                    single.copy(
                        isCached = if (!hasDebrid) false else single.isCached,
                        isTorrent = effectiveIsTorrent,
                        isCloudStream = updatedCloud
                    )
                } else {
                    single
                }
            } else {
                val best = group.maxWith(
                    compareBy<ServerSourceOption> { if (hasDebrid && it.isCached) 1 else 0 }
                        .thenBy { it.seeders ?: it.streamSource.seeders ?: 0 }
                        .thenBy { it.label.length }
                )
                val aggregatedAddons = group.flatMap { it.addonNames }.distinct().filter { it.isNotBlank() }
                val mergedSize = group.firstNotNullOfOrNull { it.size?.takeIf { s -> s.isNotBlank() } }
                    ?: best.size
                val mergedSeeders = group.mapNotNull { it.seeders ?: it.streamSource.seeders }.maxOrNull()
                    ?: best.seeders
                val mergedCached = if (hasDebrid) group.any { it.isCached || it.streamSource.isCached } else false
                val rawIsTorrent = group.any { it.isTorrent } || best.streamSource.infoHash != null ||
                        best.streamSource.url.startsWith("magnet:", ignoreCase = true) ||
                        best.streamSource.url.startsWith("torrent:", ignoreCase = true) ||
                        best.streamSource.url.startsWith("torrent://", ignoreCase = true) ||
                        com.netvio.core.p2p.extractP2pStreamRequest(best.streamSource.url, best.streamSource.infoHash) != null
                val mergedTorrent = if (hasDebrid) (!mergedCached && rawIsTorrent) else rawIsTorrent
                val mergedHdr = group.firstNotNullOfOrNull { it.hdrType?.takeIf { h -> h.isNotBlank() } }
                    ?: best.hdrType
                val mergedCodec = group.firstNotNullOfOrNull { it.codec?.takeIf { c -> c.isNotBlank() } }
                    ?: best.codec
                val mergedAudioBadge = group.firstNotNullOfOrNull { it.audioBadge?.takeIf { a -> a.isNotBlank() } }
                    ?: best.audioBadge
                val mergedAudioFormat = group.firstNotNullOfOrNull { it.audioFormat?.takeIf { a -> a.isNotBlank() } }
                    ?: best.audioFormat
                val mergedSourceType = group.firstNotNullOfOrNull { it.sourceType?.takeIf { st -> st.isNotBlank() } }
                    ?: best.sourceType
                val mergedLanguageBadge = group.firstNotNullOfOrNull { it.languageBadge?.takeIf { l -> l.isNotBlank() } }
                    ?: best.languageBadge
                val mergedStreamTypeBadge = group.firstNotNullOfOrNull { it.streamTypeBadge?.takeIf { s -> s.isNotBlank() } }
                    ?: best.streamTypeBadge
                val mergedPrimaryServer = group.firstNotNullOfOrNull { it.primaryServer?.takeIf { p -> p.isNotBlank() } }
                    ?: best.primaryServer
                val mergedSubServer = group.firstNotNullOfOrNull { it.subServer?.takeIf { s -> s.isNotBlank() } }
                    ?: best.subServer
                val mergedDescription = group.firstNotNullOfOrNull { it.description?.takeIf { d -> d.isNotBlank() } }
                    ?: best.description
                val mergedTags = group.flatMap { it.technicalTags }.distinctBy { it.uppercase(java.util.Locale.US) }
                val mergedAudioLangs = group.flatMap { it.audioLanguages }.distinct()
                val mergedIsMulti = group.any { it.isMultiAudio } ||
                    SmartStreamSelection.isMultiAudioFlagged(mergedAudioLangs, false)
                val mergedProbedSeek = group.firstNotNullOfOrNull { lookupProbedSeekability(it.streamSource.url) }
                val mergedIsCloud = when {
                    mergedTorrent || best.streamSource.isLive -> false
                    mergedProbedSeek == SeekabilityStatus.NON_SEEKABLE_CLOUD -> true
                    mergedProbedSeek == SeekabilityStatus.SEEKABLE -> false
                    else -> group.any {
                        SmartStreamSelection.hasAcceptRangesNone(it.streamSource.responseHeaders)
                    } || SmartStreamSelection.isCloudDownloadStream(
                        url = best.streamSource.url,
                        container = best.streamSource.container,
                        responseHeaders = best.streamSource.responseHeaders,
                        isLive = best.streamSource.isLive,
                        isSequentialFlag = group.any { it.streamSource.isSequential } &&
                            !SmartStreamSelection.isSeekableAllowedCloudHost(best.streamSource.url),
                        sourceLabel = listOfNotNull(mergedPrimaryServer, mergedSubServer, best.serverName, mergedDescription).joinToString(" ")
                    )
                }

                best.copy(
                    size = mergedSize,
                    seeders = mergedSeeders,
                    isCached = mergedCached,
                    isTorrent = mergedTorrent,
                    hdrType = mergedHdr,
                    codec = mergedCodec,
                    audioBadge = mergedAudioBadge,
                    addonNames = if (aggregatedAddons.isNotEmpty()) aggregatedAddons else best.addonNames,
                    primaryServer = mergedPrimaryServer,
                    subServer = mergedSubServer,
                    streamTypeBadge = mergedStreamTypeBadge,
                    audioFormat = mergedAudioFormat,
                    sourceType = mergedSourceType,
                    technicalTags = if (mergedTags.isNotEmpty()) mergedTags else best.technicalTags,
                    languageBadge = mergedLanguageBadge,
                    description = mergedDescription,
                    isCloudStream = mergedIsCloud,
                    audioLanguages = mergedAudioLangs,
                    isMultiAudio = mergedIsMulti
                )
            }
        }

        // Tier 2: Preserve Distinct Release Variants.
        // Order follows the same Stream & Quality rules as the Choose
        // Stream link box, so the first source here is the one Details
        // Play auto-plays and failover tries next. Cloud download
        // streams stay strictly at the bottom (manual pick only).
        val (cloud, playable) = tier1Deduped.partition { it.isCloudStream }
        fun ranked(options: List<ServerSourceOption>): List<ServerSourceOption> {
            val rankedOptions = rankServerOptions(options)
            return if (hasDebrid && debridStreamsFirst) {
                val (cached, rest) = rankedOptions.partition { it.isCached }
                cached + rest
            } else {
                rankedOptions
            }
        }
        return (ranked(playable) + ranked(cloud))
            .distinctBy { it.id }
    }

    /**
     * Pre-selected stream handoff (long-press stream picker): the details screen hands
     * the player a "addonId|url" key built by StreamItem.preselectedStreamKey(). The URL
     * component is the playable direct URL for direct streams and the effective
     * magnet/hash for torrents, which is exactly what ProviderRepository puts into
     * StreamSource.url — so addonId + url identifies the picked stream. The info-hash
     * fallback covers magnet re-encoding differences between the two sides.
     */
    /**
     * Normalizes an http(s) URL for pre-selected matching: fragment and
     * transient signed-token query params stripped (file-identifying
     * params kept), scheme and host lowercased, trailing slash removed. Two fetches
     * of the same file differ only in the signed query token, so the normalized
     * forms are equal while different files stay different.
     */
    private fun normalizeStreamUrlForMatch(raw: String): String {
        val withoutFragment = raw.substringBefore('#').trim()
        val withoutQuery = withoutFragment.substringBefore('?')
        val schemeEnd = withoutQuery.indexOf("://")
        if (schemeEnd <= 0) return withoutQuery.removeSuffix("/")
        val scheme = withoutQuery.substring(0, schemeEnd).lowercase()
        val rest = withoutQuery.substring(schemeEnd + 3)
        val hostEnd = rest.indexOf('/')
        val host = (if (hostEnd >= 0) rest.substring(0, hostEnd) else rest).lowercase()
        val path = if (hostEnd >= 0) rest.substring(hostEnd) else ""
        // Strip only transient signed-token params. Stripping the whole
        // query made different files that differ only in ?file=/?id=
        // compare equal and play the wrong pre-selected stream.
        val transientParams = setOf(
            "token", "_t", "expires", "auth", "sign", "signature",
            "key", "timestamp", "session", "sig", "h", "ip"
        )
        val keptQuery = withoutFragment.substringAfter('?', "")
            .split('&')
            .filter { it.isNotBlank() }
            .filterNot { it.substringBefore('=').lowercase().trim() in transientParams }
            .sorted()
            .joinToString("&")
        val base = "$scheme://$host$path".removeSuffix("/")
        return if (keptQuery.isEmpty()) base else "$base?$keptQuery"
    }

    private fun matchesPreselectedStreamKey(source: StreamSource, key: String): Boolean {
        val separator = key.indexOf('|')
        if (separator <= 0) return false
        val keyAddonId = key.substring(0, separator)
        val keyUrl = key.substring(separator + 1)
        if (keyUrl.isBlank()) return false
        if (source.addonId != keyAddonId) return false
        // Same magnet, different fileIdx is a different episode file:
        // never match across an explicit index mismatch.
        val keyFileIdx = Regex(
            """[?&](?:index|fileIdx|indices)=(\d+)""", RegexOption.IGNORE_CASE
        ).find(keyUrl)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (keyFileIdx != null && source.fileIdx != null && keyFileIdx != source.fileIdx) {
            return false
        }
        if (source.url == keyUrl) return true
        // Signed direct links change only their query token between the picker's
        // fetch and the player's re-fetch, so an exact URL match fails even
        // though it is the same file. Compare http(s) URLs with the query and
        // fragment stripped as well; magnets keep the hash fallback below.
        if (source.url.startsWith("http", ignoreCase = true) &&
            keyUrl.startsWith("http", ignoreCase = true) &&
            normalizeStreamUrlForMatch(source.url) == normalizeStreamUrlForMatch(keyUrl)
        ) return true
        val hashRegex = Regex("""xt=urn:btih:([a-zA-Z0-9]+)""", RegexOption.IGNORE_CASE)
        val keyHash = hashRegex.find(keyUrl)?.groupValues?.getOrNull(1)
        val sourceHash = source.infoHash?.takeIf { it.isNotBlank() }
            ?: hashRegex.find(source.url)?.groupValues?.getOrNull(1)
        return keyHash != null && sourceHash != null && keyHash.equals(sourceHash, ignoreCase = true)
    }

    /**
     * Plays [option] immediately when it is the pre-selected stream, ahead of any
     * auto-pick. Marks the selection explicit so the auto-upgrade and smart-failover
     * paths never switch away from the stream the user picked. Returns true when it
     * played the option, false when there is no pending pre-selection or no match.
     * Must be called before the prime-candidate / 450ms auto-pick in the same emission.
     */
    private suspend fun playPreselectedIfMatch(
        option: ServerSourceOption,
        collectedSubtitles: List<SubtitleTrack>,
        resumePosition: Long?
    ): Boolean {
        val key = preselectedStreamKey ?: return false
        if (hasStartedPlayback || !matchesPreselectedStreamKey(option.streamSource, key)) return false
        preselectedWatchdogJob?.cancel()
        preselectedWatchdogJob = null
        fastStartJob?.cancel()
        fastStartJob = null
        userExplicitServerSelection = true
        hasStartedPlayback = true
        playbackStartTimestampMs = System.currentTimeMillis()
        preselectedStreamKey = null
        android.util.Log.i("PlayerViewModel", "Playing pre-selected stream ${option.label}")
        withContext(Dispatchers.Main) {
            _uiState.update { it.copy(isLoading = false, userError = null, errorMessage = null, selectedServer = option) }
            playStreamSource(option.streamSource, collectedSubtitles, seekToPosition = resumePosition)
        }
        return true
    }

    private fun computeTransportKey(source: StreamSource): String {
        val hash = source.infoHash?.trim()?.lowercase()
        if (!hash.isNullOrBlank()) {
            // fileIdx field wins: it is not always encoded in the URL,
            // and ignoring it merged different episode files of one
            // torrent into a single server option.
            val idx = source.fileIdx ?: extractFileIndex(source.url)
            return "torrent:$hash:$idx"
        }

        val url = source.url.trim()
        val p2pReq = com.netvio.core.p2p.extractP2pStreamRequest(url, source.infoHash, trackers = source.trackers)
        if (p2pReq != null) {
            return "torrent:${p2pReq.infoHash.lowercase()}:${p2pReq.fileIdx ?: 0}"
        }

        if (url.startsWith("magnet:", ignoreCase = true)) {
            val btih = Regex("""xt=urn:btih:([a-zA-Z0-9]+)""", RegexOption.IGNORE_CASE)
                .find(url)?.groupValues?.get(1)?.lowercase()
            val idx = extractFileIndex(url)
            return "torrent:${btih ?: url.lowercase()}:$idx"
        }

        if (url.startsWith("torrent://", ignoreCase = true) || url.startsWith("torrent:", ignoreCase = true)) {
            // Mixed-case scheme ("Torrent://"): strip by length, not
            // by exact-case prefix, or the scheme leaks into the hash.
            val raw = url.substring(
                if (url.startsWith("torrent://", ignoreCase = true)) "torrent://".length
                else "torrent:".length
            ).substringBefore('/').substringBefore('?').trim().lowercase()
            val idx = extractFileIndex(url)
            return "torrent:$raw:$idx"
        }

        val clean = url.substringBefore('?')
        if (((clean.length == 40 || clean.length == 64) && clean.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }) ||
            (clean.length == 32 && clean.all { it.uppercaseChar() in 'A'..'Z' || it in '2'..'7' })) {
            return "torrent:${clean.lowercase()}:0"
        }

        return "url:${normalizePlaybackUrl(url)}"
    }

    private fun extractFileIndex(url: String): Int {
        val match = Regex("""(?:index|fileIdx|indices)=(\d+)""", RegexOption.IGNORE_CASE).find(url)
        return match?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun normalizePlaybackUrl(url: String): String {
        val clean = url.trim()
        val qIdx = clean.indexOf('?')
        if (qIdx == -1) return clean.lowercase().trimEnd('/')
        val base = clean.substring(0, qIdx).lowercase().trimEnd('/')
        val query = clean.substring(qIdx + 1)
        val transientParams = setOf(
            "token", "_t", "expires", "auth", "sign", "signature",
            "key", "timestamp", "session", "sig", "h", "ip"
        )
        val filteredQuery = query.split('&').filterNot { param ->
            val paramKey = param.substringBefore('=').lowercase().trim()
            paramKey in transientParams
        }.sorted().joinToString("&")
        return if (filteredQuery.isEmpty()) base else "$base?$filteredQuery"
    }

    private fun computeServerOptionId(source: StreamSource): String {
        val transportKey = computeTransportKey(source)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(transportKey.toByteArray(Charsets.UTF_8))
        val hex = CharArray(24)
        val digits = "0123456789abcdef"
        for (i in 0 until 12) {
            val b = digest[i].toInt() and 0xFF
            hex[i * 2] = digits[b ushr 4]
            hex[i * 2 + 1] = digits[b and 0x0F]
        }
        return "server_${String(hex)}"
    }

    private fun createServerSourceOption(
        s: StreamSource,
        sIndex: Int,
        originalLanguage: String?,
        mediaType: MediaType,
        hasDebrid: Boolean = isUserDebridActive()
    ): ServerSourceOption {
        val rLabel = if (s.resolutionLabel.isNotBlank()) s.resolutionLabel else "Auto"
        val cleanServerName = when {
            s.serverName.isNotBlank() && !s.serverName.equals("default", ignoreCase = true) && !s.serverName.startsWith("http") -> s.serverName
            s.quality.isNotBlank() && !s.quality.startsWith("http") -> s.quality
            else -> "Source $sIndex"
        }
        val (resolvedPrimaryServer, resolvedSubServer) = parseServerHierarchy(
            serverName = cleanServerName,
            primaryServer = s.primaryServer,
            subServer = s.subServer
        )
        val parsedLangs = buildList {
            if (s.audioTracks.isNotEmpty()) {
                s.audioTracks.forEach { add(it.isoCode.ifBlank { it.languageName }) }
            }
            s.audioLanguages.forEach { add(it) }
            com.netvio.core.streams.AudioLanguageDiscovery.parseAudioLanguagesFromMetadata(
                listOfNotNull(cleanServerName, s.description, s.language, s.url).joinToString(" "),
                originalLanguage ?: if (mediaType == MediaType.ANIME) "ja" else null
            ).forEach { add(it) }
        }.mapNotNull {
            com.netvio.core.streams.AudioLanguageDiscovery.normalizeLanguageCode(it) ?: it.trim().uppercase(java.util.Locale.US).takeIf { code -> code.length in 2..6 && code != "UND" }
        }.distinct()
        val isMultiAudio = SmartStreamSelection.isMultiAudioFlagged(parsedLangs, s.isMultiAudio)
        val aBadge = com.netvio.core.streams.AudioLanguageDiscovery.formatLanguageBadges(parsedLangs)
        val compactLanguageBadge = formatCompactLanguageBadge(parsedLangs, aBadge)

        val rawMeta = listOfNotNull(
            cleanServerName,
            s.description,
            s.tags.takeIf { it.isNotEmpty() }?.joinToString(" "),
            s.url,
            s.quality,
            s.resolutionLabel
        ).joinToString(" ")
        val parsedHdr = s.hdrType?.takeIf { it.isNotBlank() } ?: extractHdrType(rawMeta)
        val parsedCodec = s.codec?.takeIf { it.isNotBlank() } ?: extractCodec(rawMeta)
        val parsedAudioFormat = s.audioFormat?.takeIf { it.isNotBlank() } ?: extractAudioFormat(rawMeta)
        val parsedSourceType = s.sourceType?.takeIf { it.isNotBlank() } ?: extractSourceType(rawMeta)
        val parsedSize = s.size ?: extractSizeFromText(rawMeta)
        val rawIsTorrent = s.infoHash != null ||
                s.url.startsWith("magnet:", ignoreCase = true) ||
                s.url.startsWith("torrent:", ignoreCase = true) ||
                s.url.startsWith("torrent://", ignoreCase = true) ||
                com.netvio.core.p2p.extractP2pStreamRequest(s.url, s.infoHash) != null
        val isCached = if (hasDebrid) {
            s.isCached || extractIsCached(rawMeta)
        } else {
            false
        }
        val isTorrent = if (hasDebrid) {
            !isCached && rawIsTorrent
        } else {
            rawIsTorrent
        }
        val initialAddon = s.addonName?.takeIf { it.isNotBlank() } ?: s.addonId?.takeIf { it.isNotBlank() } ?: extractAddonName(cleanServerName)
        val addonList = listOfNotNull(initialAddon)
        val finalAudioBadge = when {
            parsedAudioFormat != null && aBadge != null -> "$parsedAudioFormat • $aBadge"
            parsedAudioFormat != null -> parsedAudioFormat
            else -> aBadge
        }

        val knownStructuredUpper = listOfNotNull(
            parsedHdr,
            parsedCodec,
            parsedAudioFormat,
            parsedSourceType
        ).map { it.uppercase(java.util.Locale.US) }.toSet()
        val mergedTags = (s.tags + extractExtraTechnicalTags(rawMeta))
            .map { it.trim() }
            .filter { tag ->
                tag.isNotBlank() &&
                    tag.uppercase(java.util.Locale.US) !in knownStructuredUpper
            }
            .distinctBy { it.uppercase(java.util.Locale.US) }

        val streamTypeBadge = resolveStreamTypeBadge(s, isTorrent)
        val isCloudStream = !isTorrent && !s.isLive && SmartStreamSelection.isCloudDownloadStream(
            url = s.url,
            container = s.container,
            responseHeaders = s.responseHeaders,
            isLive = s.isLive,
            isSequentialFlag = s.isSequential,
            sourceLabel = listOfNotNull(resolvedPrimaryServer, resolvedSubServer, cleanServerName, s.sourceType, s.description).joinToString(" ")
        )

        val rawOption = ServerSourceOption(
            id = computeServerOptionId(s),
            serverName = cleanServerName,
            resolutionLabel = rLabel,
            label = if (finalAudioBadge != null) "$cleanServerName · $rLabel • $finalAudioBadge" else if (cleanServerName.contains(rLabel, ignoreCase = true)) cleanServerName else "$cleanServerName · $rLabel",
            streamSource = s,
            latencyMs = null,
            healthCategory = null,
            audioBadge = finalAudioBadge,
            size = parsedSize,
            seeders = s.seeders,
            isCached = isCached,
            isTorrent = isTorrent,
            hdrType = parsedHdr,
            codec = parsedCodec,
            addonNames = addonList,
            primaryServer = resolvedPrimaryServer,
            subServer = resolvedSubServer,
            streamTypeBadge = streamTypeBadge,
            audioFormat = parsedAudioFormat,
            sourceType = parsedSourceType,
            technicalTags = mergedTags,
            languageBadge = compactLanguageBadge,
            description = s.description?.trim()?.takeIf { it.isNotBlank() },
            isCloudStream = isCloudStream,
            audioLanguages = parsedLangs,
            isMultiAudio = isMultiAudio
        )
        return stampStreamBadges(
            rawOption,
            com.netvio.data.badges.StreamBadgeManager.getInstance(getApplication()).activeRuleset.value
        )
    }

    private fun stampStreamBadges(
        option: ServerSourceOption,
        ruleset: com.netvio.core.streams.CompiledStreamBadgeRuleset,
    ): ServerSourceOption {
        if (ruleset.isEmpty) {
            return if (option.matchedBadges.isEmpty() && option.badgeCoveredSlots.isEmpty()) option
            else option.copy(matchedBadges = emptyList(), badgeCoveredSlots = emptySet())
        }
        val matchText = com.netvio.core.streams.StreamBadgeEngine.buildSourceMatchText(
            serverName = option.serverName,
            label = option.label,
            resolutionLabel = option.resolutionLabel,
            description = option.description,
            hdrType = option.hdrType,
            codec = option.codec,
            audioFormat = option.audioFormat,
            streamTypeBadge = option.streamTypeBadge,
            sourceType = option.sourceType,
            technicalTags = option.technicalTags,
            addonNames = option.addonNames,
            streamSource = option.streamSource,
        )
        val matched = com.netvio.core.streams.StreamBadgeEngine.matchText(matchText, ruleset)
        return option.copy(
            matchedBadges = matched,
            badgeCoveredSlots = ruleset.coveredSlots,
        )
    }

    private fun parseServerHierarchy(
        serverName: String,
        primaryServer: String?,
        subServer: String?
    ): Pair<String, String?> {
        val explicitPrimary = primaryServer?.trim()?.takeIf { it.isNotBlank() }
        val explicitSub = subServer?.trim()?.takeIf { it.isNotBlank() }
        if (explicitPrimary != null) {
            val cleanSub = explicitSub?.takeUnless { it.equals(explicitPrimary, ignoreCase = true) }
            return explicitPrimary to cleanSub
        }
        val trimmed = serverName.trim()
        if (trimmed.contains("›")) {
            val parts = trimmed.split("›").map { it.trim() }.filter { it.isNotBlank() }
            if (parts.size >= 2) {
                return parts[0] to parts.drop(1).joinToString(" › ")
            }
        }
        val parenMatch = Regex("""^(.+?)\s*\(([^()]{2,32})\)\s*$""").find(trimmed)
        if (parenMatch != null) {
            val main = parenMatch.groupValues[1].trim()
            val inner = parenMatch.groupValues[2].trim()
            val isTransportOnly = inner.equals("P2P", ignoreCase = true) ||
                inner.equals("Debrid", ignoreCase = true) ||
                inner.equals("Debrid/P2P", ignoreCase = true)
            if (main.isNotBlank() && !isTransportOnly && !inner.equals(main, ignoreCase = true)) {
                return main to inner
            }
        }
        if (trimmed.contains(" • ")) {
            val left = trimmed.substringBefore(" • ").trim()
            val right = trimmed.substringAfter(" • ").trim()
            if (left.isNotBlank() && right.isNotBlank() && !left.equals(right, ignoreCase = true) && right.length <= 42) {
                return left to right
            }
        }
        return trimmed to explicitSub
    }

    private fun resolveStreamTypeBadge(source: StreamSource, isTorrent: Boolean = false): String? {
        if (isTorrent || source.container == com.netvio.core.model.StreamContainer.P2P) return "P2P"
        val rawType = source.streamType?.trim()?.lowercase(java.util.Locale.US).orEmpty()
        return when {
            source.container == com.netvio.core.model.StreamContainer.HLS || source.isM3u8 || rawType == "hls" || rawType == "m3u8" || rawType.contains("adaptive") -> {
                if (source.isAdaptive == true) "Adaptive HLS" else "HLS"
            }
            source.container == com.netvio.core.model.StreamContainer.DASH || rawType == "dash" || rawType == "mpd" -> "DASH"
            source.container == com.netvio.core.model.StreamContainer.MKV || rawType == "mkv" -> "Direct MKV"
            source.container == com.netvio.core.model.StreamContainer.MP4 || rawType == "mp4" -> "Direct MP4"
            source.container == com.netvio.core.model.StreamContainer.WEBM || rawType == "webm" -> "Direct WebM"
            source.container == com.netvio.core.model.StreamContainer.TS || rawType == "ts" -> "MPEG-TS"
            rawType == "direct" -> "Direct"
            else -> null
        }
    }

    private fun formatCompactLanguageBadge(langs: List<String>, fallbackBadge: String?): String? {
        val normalized = langs.mapNotNull { raw ->
            val clean = raw.trim().lowercase(java.util.Locale.US)
            when {
                clean.isBlank() || clean == "und" -> null
                clean == "multi" || clean.contains("multi") -> "MULTI"
                clean == "dual" || clean.contains("dual") -> "MULTI"
                clean.startsWith("en") -> "ENG"
                clean.startsWith("hi") -> "HIN"
                clean.startsWith("ja") || clean.startsWith("jp") -> "JPN"
                clean.startsWith("ko") -> "KOR"
                clean.startsWith("es") -> "SPA"
                clean.startsWith("fr") -> "FRE"
                clean.startsWith("de") -> "GER"
                clean.startsWith("ta") -> "TAM"
                clean.startsWith("te") -> "TEL"
                clean.startsWith("ml") -> "MAL"
                clean.startsWith("kn") -> "KAN"
                clean.length <= 3 -> clean.uppercase(java.util.Locale.US)
                else -> clean.take(3).uppercase(java.util.Locale.US)
            }
        }.distinct()
        return when {
            "MULTI" in normalized -> "[MULTI]"
            normalized.size >= 3 -> "[MULTI]"
            normalized.size == 2 -> "[${normalized.joinToString("/")}]"
            normalized.size == 1 -> "[${normalized.first()}]"
            !fallbackBadge.isNullOrBlank() -> fallbackBadge
            else -> null
        }
    }

    private fun extractSourceType(text: String): String? {
        val upper = text.uppercase(java.util.Locale.US)
        return when {
            Regex("""\bREMUX\b""").containsMatchIn(upper) -> "REMUX"
            Regex("""\b(?:BLU-?RAY|BDRIP|BRRIP)\b""").containsMatchIn(upper) -> "BluRay"
            Regex("""\bWEB-?DL\b""").containsMatchIn(upper) -> "WEB-DL"
            Regex("""\bWEB-?RIP\b""").containsMatchIn(upper) -> "WEBRip"
            Regex("""\bHDTV\b""").containsMatchIn(upper) -> "HDTV"
            Regex("""\bDVDRIP\b""").containsMatchIn(upper) -> "DVDRip"
            else -> null
        }
    }

    private fun extractExtraTechnicalTags(text: String): List<String> {
        val upper = text.uppercase(java.util.Locale.US)
        val out = mutableListOf<String>()
        if (Regex("""\b10-?BIT\b""").containsMatchIn(upper)) out.add("10bit")
        if (Regex("""\bIMAX\b""").containsMatchIn(upper)) out.add("IMAX")
        if (Regex("""\bHYBRID\b""").containsMatchIn(upper)) out.add("Hybrid")
        return out
    }

    private fun extractHdrType(text: String): String? {
        val upper = text.uppercase(java.util.Locale.US)
        return when {
            upper.contains("DOLBY VISION") || upper.contains("DOVI") || Regex("""\bDV\b""").containsMatchIn(upper) -> "DV"
            upper.contains("HDR10+") || upper.contains("HDR10PLUS") -> "HDR10+"
            upper.contains("HDR10") -> "HDR10"
            Regex("""\bHDR\b""").containsMatchIn(upper) -> "HDR"
            upper.contains("HLG") -> "HLG"
            upper.contains("SDR") -> "SDR"
            else -> null
        }
    }

    private fun extractCodec(text: String): String? {
        val upper = text.uppercase(java.util.Locale.US)
        return when {
            upper.contains("AV1") -> "AV1"
            upper.contains("HEVC") || upper.contains("H.265") || upper.contains("H265") || upper.contains("X265") -> "HEVC"
            upper.contains("AVC") || upper.contains("H.264") || upper.contains("H264") || upper.contains("X264") -> "AVC"
            upper.contains("VP9") -> "VP9"
            else -> null
        }
    }

    private fun extractAudioFormat(text: String): String? {
        val upper = text.uppercase(java.util.Locale.US)
        val hasAtmos = upper.contains("ATMOS")
        val has71 = upper.contains("7.1") || upper.contains("7_1") || upper.contains("8CH")
        val has51 = upper.contains("5.1") || upper.contains("5_1") || upper.contains("6CH")
        val hasTrueHd = upper.contains("TRUEHD")
        val hasDdp = upper.contains("DDP") || upper.contains("DD+") || upper.contains("EAC3") || upper.contains("E-AC-3")
        val hasDts = upper.contains("DTS-HD") || upper.contains("DTS")

        return when {
            hasAtmos && has71 -> "Atmos 7.1"
            hasAtmos && has51 -> "Atmos 5.1"
            hasAtmos -> "Atmos"
            hasTrueHd && has71 -> "TrueHD 7.1"
            hasTrueHd -> "TrueHD"
            hasDdp && has51 -> "DDP 5.1"
            hasDdp -> "DDP"
            hasDts -> if (has71) "DTS-HD 7.1" else if (has51) "DTS 5.1" else "DTS"
            has71 -> "7.1"
            has51 -> "5.1"
            upper.contains("AAC") -> "AAC"
            else -> null
        }
    }

    private fun extractIsCached(text: String): Boolean {
        val upper = text.uppercase(java.util.Locale.US)
        return upper.contains("[RD+]") || upper.contains("RD+") ||
                upper.contains("[TB+]") || upper.contains("TB+") ||
                upper.contains("[AD+]") || upper.contains("AD+") ||
                upper.contains("[PM+]") || upper.contains("PM+") ||
                upper.contains("REAL-DEBRID") || upper.contains("REALDEBRID") ||
                upper.contains("TORBOX") || upper.contains("ALLDEBRID") ||
                upper.contains("PREMIUMIZE") ||
                upper.contains("⚡")
    }

    private fun extractSizeFromText(text: String): String? {
        val match = Regex("""([0-9]+(?:\.[0-9]+)?)\s*(GB|MB|GiB|MiB)""", RegexOption.IGNORE_CASE).find(text)
        return match?.let {
            val num = it.groupValues[1]
            val unit = it.groupValues[2].uppercase(java.util.Locale.US).replace("GIB", "GB").replace("MIB", "MB")
            "$num $unit"
        }
    }

    private fun extractAddonName(text: String): String? {
        val firstPart = text.substringBefore("•").substringBefore("·").substringBefore("|").trim()
        val knownAddons = listOf("Torrentio", "Comet", "MediaFusion", "KnightCrawler", "Annatar", "Jackett", "Torbox", "StremThru")
        return knownAddons.firstOrNull { firstPart.contains(it, ignoreCase = true) }
    }

    override fun onCleared() {
        onExitPlayer("vm-cleared")
        super.onCleared()
    }
}

private val RESOLUTION_BRAND_NOISE_REGEX =
    Regex("""(?i)\b(?:4khdhub|ds4k|4k\s*remaster(?:ed)?|hdr10\+?|hdr|hdrip|hdts|hdtv|hdtc|hdcam)\b""")

private fun heightToBadge(height: Int): String? = when {
    height >= 2160 -> "4K"
    height >= 1440 -> "1440p"
    height >= 1080 -> "1080p"
    height >= 720 -> "720p"
    height in 1..719 -> "${height}p"
    else -> null
}

internal fun parseResolutionHeightFromMeta(label: String): Int {
    if (label.isBlank()) return 0
    val cleaned = label
        .replace('_', ' ')
        .replace(RESOLUTION_BRAND_NOISE_REGEX, " ")
        .lowercase(java.util.Locale.US)
    return when {
        Regex("""\b2160p?\b(?!\s*(?:mb|gb|kb|kbps|mbps|hz|fps))""").containsMatchIn(cleaned) ||
            Regex("""\b(?:4k|uhd)\b""").containsMatchIn(cleaned) -> 2160
        Regex("""\b1440p?\b(?!\s*(?:mb|gb|kb|kbps|mbps|hz|fps))""").containsMatchIn(cleaned) ||
            Regex("""\b(?:2k|qhd)\b""").containsMatchIn(cleaned) -> 1440
        Regex("""\b1080p?\b(?!\s*(?:mb|gb|kb|kbps|mbps|hz|fps))""").containsMatchIn(cleaned) ||
            Regex("""\bfhd\b""").containsMatchIn(cleaned) -> 1080
        Regex("""\b720p?\b(?!\s*(?:mb|gb|kb|kbps|mbps|hz|fps))""").containsMatchIn(cleaned) ||
            Regex("""\bhd\b""").containsMatchIn(cleaned) -> 720
        Regex("""\b480p?\b(?!\s*(?:mb|gb|kb|kbps|mbps|hz|fps))""").containsMatchIn(cleaned) ||
            Regex("""\bsd\b""").containsMatchIn(cleaned) -> 480
        Regex("""\b360p?\b(?!\s*(?:mb|gb|kb|kbps|mbps|hz|fps))""").containsMatchIn(cleaned) -> 360
        else -> Regex("""\b(\d{3,4})p\b""").find(cleaned)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }
}

internal fun resolveAccurateResolutionBadge(
    decodedWidth: Int,
    decodedHeight: Int,
    selectedQualityHeight: Int = 0,
    fallbackMeta: String = ""
): String? {
    // 1. Actual decoded frame dimensions (CinemaScope-aware width thresholds)
    if (decodedHeight > 0 || decodedWidth > 0) {
        return when {
            decodedHeight >= 2100 || decodedWidth >= 3800 -> "4K"
            decodedHeight >= 1400 || decodedWidth >= 2500 -> "1440p"
            decodedHeight >= 1000 || decodedWidth >= 1900 -> "1080p"
            decodedHeight >= 680 || decodedWidth >= 1200 -> "720p"
            decodedHeight in 1..679 -> "${decodedHeight}p"
            else -> null
        }
    }
    // 2. Explicitly selected quality height
    if (selectedQualityHeight > 0) {
        return heightToBadge(selectedQualityHeight)
    }
    // 3. Brand-stripped word-boundary fallback (ignores "4KHDHub", "1440MB", "2kbps", etc.)
    return heightToBadge(parseResolutionHeightFromMeta(fallbackMeta))
}

internal fun isTransientNetworkPlaybackError(error: PlaybackException): Boolean {
    if (error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
    ) {
        return true
    }
    var cause: Throwable? = error.cause
    var depth = 0
    while (cause != null && depth < 6) {
        if (cause is java.io.EOFException ||
            cause is java.net.SocketException ||
            cause is java.net.SocketTimeoutException ||
            cause is java.net.UnknownHostException ||
            cause is java.net.ConnectException ||
            cause is java.io.InterruptedIOException
        ) {
            return true
        }
        cause = cause.cause
        depth++
    }
    return false
}

internal fun isOptionCSeekDowngradeTrigger(
    errorCode: Int,
    httpErrorCode: Int?,
    isSeekingPhase: Boolean,
    isParserException: Boolean,
    isTransientNetworkCause: Boolean,
    seekTargetMs: Long?,
    durationMs: Long
): Boolean {
    if (isTransientNetworkCause) return false
    if (httpErrorCode == 405 || httpErrorCode == 501) return true
    if (httpErrorCode == 416) return false
    val isNearOrPastEof = durationMs > 0L && seekTargetMs != null && seekTargetMs >= (durationMs - 2_000L)
    if (errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE && !isNearOrPastEof) {
        return true
    }
    return isSeekingPhase && (
        errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
            isParserException
        )
}

internal fun selectPreferredAudioTrack(
    detectedAudio: List<AudioTrackOption>,
    preferredLanguage: String?,
    failedTrackIds: Set<String>,
    isSupported: (groupIndex: Int, trackIndex: Int) -> Boolean
): AudioTrackOption? {
    val prefLang = preferredLanguage?.takeIf { it.isNotBlank() && it != "auto" } ?: return null
    return detectedAudio.firstOrNull { opt ->
        !opt.isAuto &&
            opt.id !in failedTrackIds &&
            isSupported(opt.groupIndex, opt.trackIndex) && (
                PlaybackLanguageOptions.matchesLanguage(opt.language, prefLang) ||
                PlaybackLanguageOptions.matchesLanguage(opt.isoCode, prefLang)
            )
    }
}
