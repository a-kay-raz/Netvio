package com.netvio.ui.settings.pages

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.netvio.ui.components.NetvioGlassDialog
import com.netvio.ui.details.downloads.BestMatchMaxSize
import com.netvio.ui.details.downloads.BestMatchPick
import com.netvio.ui.details.downloads.BestMatchSourceType
import com.netvio.ui.player.PlaybackLanguageOptions
import com.netvio.ui.player.subtitles.CaptionAnimationStyle
import com.netvio.ui.player.subtitles.CaptionBackgroundStyle
import com.netvio.ui.player.subtitles.SubtitlePreset
import com.netvio.ui.settings.components.CinemaSubtitlePreviewBlock
import com.netvio.ui.settings.components.PlaybackV3Option
import com.netvio.ui.settings.components.PlaybackV3PickerDialog
import com.netvio.ui.settings.components.PlaybackV3SegmentedRow
import com.netvio.ui.settings.components.PlaybackV3StepperRow
import com.netvio.ui.settings.components.SettingsScaffold
import com.netvio.ui.settings.components.SettingsV3Divider
import com.netvio.ui.settings.components.SettingsV3DrawerWell
import com.netvio.ui.settings.components.SettingsV3NavRow
import com.netvio.ui.settings.components.SettingsV3ResetPill
import com.netvio.ui.settings.components.SettingsV3SectionLabel
import com.netvio.ui.settings.components.SettingsV3Slab
import com.netvio.ui.settings.components.SettingsV3ToggleRow
import com.netvio.ui.theme.Dimens
import com.netvio.ui.theme.LocalAmoledMode

/**
 * Option A V3.1 Playback Settings — reorganized into 4 honest categories:
 * 1. Video & streaming (Quality, Buffer, Failover, P2P, Hardware acceleration)
 * 2. Stream selection (Choose Stream ranking: max size, source type, order)
 * 3. Audio (Default language, Passthrough, Background audio)
 * 4. Controls & automations (Seek interval, Auto-play + recessed Countdown, Auto-skip + recessed Intro/Outro)
 * 5. Subtitles & captions (Redesigned 2.39:1 Dark/Bright preview right beside controls, Subtitle studio subpage, Language, Online lookup)
 *
 * Buffer size and hardware acceleration drive the mpv engine (cache / hwdec).
 */
@Composable
fun PlaybackSettingsPage(
    onBack: () -> Unit,
    onOpenSubtitleStudio: () -> Unit = {},
    viewModel: PlaybackSettingsViewModel = viewModel(),
    modifier: Modifier = Modifier
) {
    val haptic = LocalHapticFeedback.current
    val isAmoled = LocalAmoledMode.current

    val defaultQuality by viewModel.defaultQuality.collectAsState()
    val autoPlayNext by viewModel.autoPlayNext.collectAsState()
    val autoSkipIntro by viewModel.autoSkipIntro.collectAsState()
    val skipIntroDuration by viewModel.skipIntroDuration.collectAsState()
    val skipOutroDuration by viewModel.skipOutroDuration.collectAsState()
    val countdownDuration by viewModel.countdownDuration.collectAsState()
    val seekInterval by viewModel.seekInterval.collectAsState()
    val subtitleSize by viewModel.subtitleSize.collectAsState()
    val captionStyle by viewModel.captionStyle.collectAsState()
    val externalSubtitlesEnabled by viewModel.externalSubtitlesEnabled.collectAsState()
    val bufferSizeMb by viewModel.bufferSizeMb.collectAsState()
    val hardwareAccel by viewModel.hardwareAcceleration.collectAsState()
    val smartFailover by viewModel.smartFailover.collectAsState()
    val audioPassthrough by viewModel.audioPassthrough.collectAsState()
    val backgroundAudio by viewModel.backgroundAudio.collectAsState()
    val bestMatchMaxSize by viewModel.bestMatchMaxSize.collectAsState()
    val bestMatchSourceType by viewModel.bestMatchSourceType.collectAsState()
    val bestMatchPick by viewModel.bestMatchPick.collectAsState()
    val preferredAudioLanguage by viewModel.preferredAudioLanguage.collectAsState()
    val preferredSubtitleLanguage by viewModel.preferredSubtitleLanguage.collectAsState()
    val p2pStreamsEnabled by viewModel.p2pStreamsEnabled.collectAsState()

    var showResetDialog by remember { mutableStateOf(false) }
    var showAudioLanguageDialog by remember { mutableStateOf(false) }
    var showSubtitleLanguageDialog by remember { mutableStateOf(false) }
    var isBrightScene by rememberSaveable { mutableStateOf(false) }
    var captionReplayKey by remember { mutableIntStateOf(0) }

    val qualityOptions = remember { listOf("Auto", "1080p", "720p", "480p") }
    val bufferOptions = remember { listOf(25, 50, 75, 100) }
    val seekOptions = remember { listOf(5, 10, 15, 30) }

    val audioLanguageOptions = remember {
        PlaybackLanguageOptions.audioLanguages.map { (code, label) ->
            PlaybackV3Option(
                value = code,
                title = label,
                subtitle = if (code == "auto") "Use stream default track" else "Prefer $label audio when available"
            )
        }
    }

    val subtitleLanguageOptions = remember {
        PlaybackLanguageOptions.subtitleLanguages.map { (code, label) ->
            val desc = when (code) {
                "off" -> "Keep subtitles off unless manually turned on"
                "auto" -> "Use stream default subtitle track"
                else -> "Prefer $label subtitles; stay off if unavailable"
            }
            PlaybackV3Option(value = code, title = label, subtitle = desc)
        }
    }

    val activeAudioLangLabel = remember(preferredAudioLanguage) {
        PlaybackLanguageOptions.audioLanguages.firstOrNull { it.first == preferredAudioLanguage }?.second ?: "English"
    }
    val activeSubtitleLangLabel = remember(preferredSubtitleLanguage) {
        PlaybackLanguageOptions.subtitleLanguages.firstOrNull { it.first == preferredSubtitleLanguage }?.second ?: "English"
    }

    val matchedPreset = remember(captionStyle) { SubtitlePreset.matchingPreset(captionStyle) }
    val presetSummaryLeft = matchedPreset?.label ?: "Custom"
    val bgLabel = when (captionStyle.backgroundStyle) {
        CaptionBackgroundStyle.NONE -> "Clear"
        CaptionBackgroundStyle.SOFT_PILL -> "Dark"
        CaptionBackgroundStyle.GLASS_PILL -> "Glass"
        CaptionBackgroundStyle.SOLID_BOX -> "Solid"
    }
    val animLabel = when (captionStyle.animationStyle) {
        CaptionAnimationStyle.NONE -> "Static"
        CaptionAnimationStyle.FADE -> "Fade"
        CaptionAnimationStyle.SLIDE_UP -> "Slide Up"
        CaptionAnimationStyle.SCALE_POP -> "Soft Pop"
        CaptionAnimationStyle.OPTICAL_FOCUS -> "Focus"
        CaptionAnimationStyle.SMOOTH_WIPE -> "Wipe"
    }
    val presetSummaryRight = "${subtitleSize}sp · $bgLabel · $animLabel"

    SettingsScaffold(
        title = "Playback",
        onBack = onBack,
        modifier = modifier
    ) { hazeState ->

        // 1 · Video & streaming
        SettingsV3SectionLabel(title = "Video & streaming", topSpacing = 4.dp)
        SettingsV3Slab(isAmoled = isAmoled) {
            PlaybackV3SegmentedRow(
                title = "Default stream quality",
                subtitle = "Adaptive resolution on playback start",
                options = qualityOptions,
                selected = defaultQuality,
                onSelected = { viewModel.setDefaultQuality(it) },
                labelProvider = { it }
            )

            SettingsV3Divider()

            PlaybackV3SegmentedRow(
                title = "Video buffer size",
                readout = "$bufferSizeMb MB",
                options = bufferOptions,
                selected = bufferSizeMb,
                onSelected = { viewModel.setBufferSizeMb(it) },
                labelProvider = { "${it}M" },
                enabledProvider = { it <= viewModel.maxSupportedBufferSizeMb }
            )

            SettingsV3Divider()

            SettingsV3ToggleRow(
                title = "Smart stream failover",
                subtitle = "Switch backup links on stall",
                checked = smartFailover,
                onCheckedChange = { viewModel.setSmartFailover(it) }
            )

            SettingsV3Divider()

            SettingsV3ToggleRow(
                title = "Allow P2P torrent streams",
                subtitle = "Include BitTorrent & magnet links",
                checked = p2pStreamsEnabled,
                onCheckedChange = { viewModel.setP2pStreamsEnabled(it) }
            )

            SettingsV3Divider()

            SettingsV3ToggleRow(
                title = "Hardware acceleration",
                subtitle = "GPU decode for 4K & HEVC · Restart required",
                checked = hardwareAccel,
                onCheckedChange = { viewModel.setHardwareAcceleration(it) }
            )
        }

        // 2 · Stream selection (Choose Stream ranking; quality follows
        // "Default stream quality" above, Auto = 1080p)
        SettingsV3SectionLabel(title = "Stream selection")
        SettingsV3Slab(isAmoled = isAmoled) {
            PlaybackV3SegmentedRow(
                title = "Stream results max size",
                subtitle = "Largest file size ranked first in Choose Stream",
                options = BestMatchMaxSize.entries,
                selected = bestMatchMaxSize,
                onSelected = { viewModel.setBestMatchMaxSize(it) },
                labelProvider = {
                    when (it) {
                        BestMatchMaxSize.GB2 -> "2 GB"
                        BestMatchMaxSize.GB4 -> "4 GB"
                        BestMatchMaxSize.GB8 -> "8 GB"
                        BestMatchMaxSize.NO_LIMIT -> "No limit"
                    }
                }
            )

            SettingsV3Divider()

            PlaybackV3SegmentedRow(
                title = "Stream results source type",
                subtitle = "Which links rank first in Choose Stream",
                options = BestMatchSourceType.entries,
                selected = bestMatchSourceType,
                onSelected = { viewModel.setBestMatchSourceType(it) },
                labelProvider = {
                    when (it) {
                        BestMatchSourceType.DIRECT_FIRST -> "Direct first"
                        BestMatchSourceType.TORRENT_FIRST -> "Torrent first"
                        BestMatchSourceType.ANY -> "Any source"
                    }
                }
            )

            SettingsV3Divider()

            PlaybackV3SegmentedRow(
                title = "Stream results order",
                subtitle = "How Choose Stream results are ordered",
                options = BestMatchPick.entries,
                selected = bestMatchPick,
                onSelected = { viewModel.setBestMatchPick(it) },
                labelProvider = {
                    when (it) {
                        BestMatchPick.SMALLEST -> "Smallest file"
                        BestMatchPick.HIGHEST_SEEDS -> "Highest seeds"
                        BestMatchPick.BEST_QUALITY -> "Best quality"
                    }
                }
            )
        }

        // 3 · Audio (dedicated category)
        SettingsV3SectionLabel(title = "Audio")
        SettingsV3Slab(isAmoled = isAmoled) {
            SettingsV3NavRow(
                title = "Default audio language",
                value = activeAudioLangLabel,
                onClick = { showAudioLanguageDialog = true }
            )

            SettingsV3Divider()

            SettingsV3ToggleRow(
                title = "Audio passthrough",
                subtitle = "Send Dolby & DTS direct to receiver",
                checked = audioPassthrough,
                onCheckedChange = { viewModel.setAudioPassthrough(it) }
            )

            SettingsV3Divider()

            SettingsV3ToggleRow(
                title = "Background audio",
                subtitle = "Keep playing audio when you leave the app",
                checked = backgroundAudio,
                onCheckedChange = { viewModel.setBackgroundAudio(it) }
            )
        }

        // 4 · Controls & automations (matching recessed wells for both automations)
        SettingsV3SectionLabel(title = "Controls & automations")
        SettingsV3Slab(isAmoled = isAmoled) {
            PlaybackV3SegmentedRow(
                title = "Seek interval",
                subtitle = "Double-tap jump length",
                options = seekOptions,
                selected = seekInterval,
                onSelected = { viewModel.setSeekInterval(it) },
                labelProvider = { "${it}s" }
            )

            SettingsV3Divider()

            SettingsV3ToggleRow(
                title = "Auto-play next episode",
                subtitle = "Starts the next episode automatically",
                checked = autoPlayNext,
                onCheckedChange = { viewModel.setAutoPlayNext(it) }
            )
            SettingsV3DrawerWell(
                isAmoled = isAmoled,
                expanded = autoPlayNext
            ) {
                PlaybackV3StepperRow(
                    title = "Countdown duration",
                    value = countdownDuration,
                    unit = "s",
                    onValueChange = { viewModel.setCountdownDuration(it) },
                    min = 3,
                    max = 30,
                    step = 1,
                    inRecessedWell = true
                )
            }

            SettingsV3Divider()

            SettingsV3ToggleRow(
                title = "Auto-skip intro",
                subtitle = "Skips opening & outro credits",
                checked = autoSkipIntro,
                onCheckedChange = { viewModel.setAutoSkipIntro(it) }
            )
            SettingsV3DrawerWell(
                isAmoled = isAmoled,
                expanded = autoSkipIntro
            ) {
                PlaybackV3StepperRow(
                    title = "Intro duration",
                    value = skipIntroDuration,
                    unit = "s",
                    onValueChange = { viewModel.setSkipIntroDuration(it) },
                    min = 10,
                    max = 180,
                    step = 5,
                    inRecessedWell = true
                )
                SettingsV3Divider()
                PlaybackV3StepperRow(
                    title = "Outro duration",
                    value = skipOutroDuration,
                    unit = "s",
                    onValueChange = { viewModel.setSkipOutroDuration(it) },
                    min = 10,
                    max = 180,
                    step = 5,
                    inRecessedWell = true
                )
            }
        }

        // 5 · Subtitles & captions (redesigned preview sits right beside subtitle config!)
        SettingsV3SectionLabel(title = "Subtitles & captions")
        SettingsV3Slab(isAmoled = isAmoled) {
            CinemaSubtitlePreviewBlock(
                captionStyle = captionStyle,
                isBrightScene = isBrightScene,
                onToggleScene = { isBrightScene = it },
                replayKey = captionReplayKey,
                onReplay = { captionReplayKey++ },
                label = "Live preview",
                compact = false,
                presetSummaryLeft = presetSummaryLeft,
                presetSummaryRight = presetSummaryRight,
                modifier = Modifier.padding(horizontal = Dimens.spacing16, vertical = 14.dp)
            )

            SettingsV3Divider()

            SettingsV3NavRow(
                title = "Subtitle studio",
                onClick = onOpenSubtitleStudio
            )

            SettingsV3Divider()

            SettingsV3NavRow(
                title = "Default subtitle language",
                value = activeSubtitleLangLabel,
                onClick = { showSubtitleLanguageDialog = true }
            )

            SettingsV3Divider()

            SettingsV3ToggleRow(
                title = "External online subtitles",
                subtitle = "OpenSubtitles & SubDL lookup",
                checked = externalSubtitlesEnabled,
                onCheckedChange = { viewModel.setExternalSubtitlesEnabled(it) }
            )
        }

        if (showAudioLanguageDialog) {
            PlaybackV3PickerDialog(
                title = "Default audio language",
                subtitle = "Prefer this audio track when available",
                options = audioLanguageOptions,
                selected = preferredAudioLanguage,
                onSelect = {
                    viewModel.setPreferredAudioLanguage(it)
                    showAudioLanguageDialog = false
                },
                onDismiss = { showAudioLanguageDialog = false },
                icon = Icons.Outlined.GraphicEq,
                hazeState = hazeState
            )
        }

        if (showSubtitleLanguageDialog) {
            PlaybackV3PickerDialog(
                title = "Default subtitle language",
                subtitle = "Prefer this subtitle track when available",
                options = subtitleLanguageOptions,
                selected = preferredSubtitleLanguage,
                onSelect = {
                    viewModel.setPreferredSubtitleLanguage(it)
                    showSubtitleLanguageDialog = false
                },
                onDismiss = { showSubtitleLanguageDialog = false },
                icon = Icons.Outlined.Subtitles,
                hazeState = hazeState
            )
        }

        SettingsV3ResetPill(
            text = "Reset playback defaults",
            isAmoled = isAmoled,
            onClick = { showResetDialog = true }
        )

        if (showResetDialog) {
            NetvioGlassDialog(
                title = "Reset playback defaults?",
                message = "This will return stream quality and result ordering, buffer size, hardware acceleration, smart failover, background audio, audio passthrough, preferred languages, P2P streams, seek interval, autoplay / skip / countdown automation, external subtitles, and caption styles to their original defaults.",
                confirmText = "Reset defaults",
                dismissText = "Cancel",
                hazeState = hazeState,
                onConfirm = {
                    try { haptic.performHapticFeedback(HapticFeedbackType.LongPress) } catch (_: Throwable) {}
                    viewModel.resetDefaults()
                    showResetDialog = false
                },
                onDismiss = { showResetDialog = false }
            )
        }
    }
}
