package com.netvio.ui.settings.pages

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.netvio.data.preferences.*
import com.netvio.ui.longpress.LongPressSheetStyle
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class AppearanceSettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = PreferencesRepository.getInstance(application)

    private val _cardScaleMode = kotlinx.coroutines.flow.MutableStateFlow(CardScaleMode.COMPACT)
    val cardScaleMode: StateFlow<CardScaleMode> = _cardScaleMode

    private val _navbarStyle = kotlinx.coroutines.flow.MutableStateFlow(NavbarStyle.FLOATING)
    val navbarStyle: StateFlow<NavbarStyle> = _navbarStyle

    private val _top10Style = kotlinx.coroutines.flow.MutableStateFlow(Top10Style.PosterTinted)
    val top10Style: StateFlow<Top10Style> = _top10Style

    private val _sectionLabelStyle = kotlinx.coroutines.flow.MutableStateFlow(SectionLabelStyle.AccentBar)
    val sectionLabelStyle: StateFlow<SectionLabelStyle> = _sectionLabelStyle

    private val _longPressStyle = kotlinx.coroutines.flow.MutableStateFlow(LongPressSheetStyle.GLASS_MENU)
    val longPressStyle: StateFlow<LongPressSheetStyle> = _longPressStyle

    private val _reduceMotion = kotlinx.coroutines.flow.MutableStateFlow(false)
    val reduceMotion: StateFlow<Boolean> = _reduceMotion

    private val _hapticFeedbackEnabled = kotlinx.coroutines.flow.MutableStateFlow(true)
    val hapticFeedbackEnabled: StateFlow<Boolean> = _hapticFeedbackEnabled

    private val _amoledMode = kotlinx.coroutines.flow.MutableStateFlow(true)
    val amoledMode: StateFlow<Boolean> = _amoledMode

    private val _uiBlurEnabled = kotlinx.coroutines.flow.MutableStateFlow(true)
    val uiBlurEnabled: StateFlow<Boolean> = _uiBlurEnabled

    private val _glassStyle = kotlinx.coroutines.flow.MutableStateFlow(GlassStyle.LIQUID)
    val glassStyle: StateFlow<GlassStyle> = _glassStyle

    private val _settingsAmbienceSource = kotlinx.coroutines.flow.MutableStateFlow(SettingsAmbienceSource.BANNER)
    val settingsAmbienceSource: StateFlow<SettingsAmbienceSource> = _settingsAmbienceSource

    private val _glassPerformanceMode = kotlinx.coroutines.flow.MutableStateFlow(false)
    val glassPerformanceMode: StateFlow<Boolean> = _glassPerformanceMode

    private val _progressiveTopBlur = kotlinx.coroutines.flow.MutableStateFlow(false)
    val progressiveTopBlur: StateFlow<Boolean> = _progressiveTopBlur

    private val _preferredRefreshRateHz = kotlinx.coroutines.flow.MutableStateFlow(0)
    val preferredRefreshRateHz: StateFlow<Int> = _preferredRefreshRateHz

    private val _mediaDetailsLayoutStyle = kotlinx.coroutines.flow.MutableStateFlow(prefs.cachedMediaDetailsLayoutStyle)
    val mediaDetailsLayoutStyle: StateFlow<MediaDetailsLayoutStyle> = _mediaDetailsLayoutStyle

    private val _episodeLayoutStyle = kotlinx.coroutines.flow.MutableStateFlow(EpisodeLayoutStyle.HORIZONTAL)
    val episodeLayoutStyle: StateFlow<EpisodeLayoutStyle> = _episodeLayoutStyle

    private val _appIconId = kotlinx.coroutines.flow.MutableStateFlow(
        com.netvio.data.icons.AppIconManager.getActiveIconId(application)
    )
    val appIconId: StateFlow<String> = _appIconId

    val typographyState: StateFlow<TypographyPreferencesState> = prefs.typographyState
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = AppFontManager.readSyncState(application)
        )

    init {
        viewModelScope.launch {
            prefs.cardScaleMode.collect { _cardScaleMode.value = it }
        }
        viewModelScope.launch {
            prefs.navbarStyle.collect { _navbarStyle.value = it }
        }
        viewModelScope.launch {
            prefs.top10Style.collect { _top10Style.value = it }
        }
        viewModelScope.launch {
            prefs.sectionLabelStyle.collect { _sectionLabelStyle.value = it }
        }
        viewModelScope.launch {
            prefs.longPressStyle.collect { _longPressStyle.value = it }
        }
        viewModelScope.launch {
            prefs.reduceMotion.collect { _reduceMotion.value = it }
        }
        viewModelScope.launch {
            prefs.hapticFeedbackEnabled.collect { _hapticFeedbackEnabled.value = it }
        }
        viewModelScope.launch {
            prefs.amoledMode.collect { _amoledMode.value = it }
        }
        viewModelScope.launch {
            prefs.uiBlurEnabled.collect { _uiBlurEnabled.value = it }
        }
        viewModelScope.launch {
            prefs.glassStyle.collect { _glassStyle.value = it }
        }
        viewModelScope.launch {
            prefs.settingsAmbienceSource.collect { _settingsAmbienceSource.value = it }
        }
        viewModelScope.launch {
            prefs.glassPerformanceMode.collect { _glassPerformanceMode.value = it }
        }
        viewModelScope.launch {
            prefs.progressiveTopBlur.collect { _progressiveTopBlur.value = it }
        }
        viewModelScope.launch {
            prefs.preferredRefreshRateHz.collect { _preferredRefreshRateHz.value = it }
        }
        viewModelScope.launch {
            prefs.mediaDetailsLayoutStyle.collect { _mediaDetailsLayoutStyle.value = it }
        }
        viewModelScope.launch {
            prefs.episodeLayoutStyle.collect { _episodeLayoutStyle.value = it }
        }
    }

    fun setCardScaleMode(mode: CardScaleMode) {
        _cardScaleMode.value = mode
        viewModelScope.launch { prefs.setCardScaleMode(mode) }
    }

    fun setNavbarStyle(style: NavbarStyle) {
        _navbarStyle.value = style
        viewModelScope.launch { prefs.setNavbarStyle(style) }
    }

    fun setTop10Style(style: Top10Style) {
        _top10Style.value = style
        viewModelScope.launch { prefs.setTop10Style(style) }
    }

    fun setSectionLabelStyle(style: SectionLabelStyle) {
        _sectionLabelStyle.value = style
        viewModelScope.launch { prefs.setSectionLabelStyle(style) }
    }

    fun setLongPressStyle(style: LongPressSheetStyle) {
        _longPressStyle.value = style
        viewModelScope.launch { prefs.setLongPressStyle(style) }
    }

    fun setReduceMotion(enabled: Boolean) {
        _reduceMotion.value = enabled
        viewModelScope.launch { prefs.setReduceMotion(enabled) }
    }

    fun setHapticFeedbackEnabled(enabled: Boolean) {
        _hapticFeedbackEnabled.value = enabled
        viewModelScope.launch { prefs.setHapticFeedbackEnabled(enabled) }
    }

    fun setAmoledMode(enabled: Boolean) {
        _amoledMode.value = enabled
        viewModelScope.launch { prefs.setAmoledMode(enabled) }
    }

    fun setUiBlurEnabled(enabled: Boolean) {
        _uiBlurEnabled.value = enabled
        viewModelScope.launch { prefs.setUiBlurEnabled(enabled) }
    }

    fun setGlassStyle(style: GlassStyle) {
        _glassStyle.value = style
        viewModelScope.launch {
            prefs.setGlassStyle(style)
        }
    }

    fun setSettingsAmbienceSource(source: SettingsAmbienceSource) {
        _settingsAmbienceSource.value = source
        viewModelScope.launch { prefs.setSettingsAmbienceSource(source) }
    }

    fun setGlassPerformanceMode(enabled: Boolean) {
        _glassPerformanceMode.value = enabled
        viewModelScope.launch { prefs.setGlassPerformanceMode(enabled) }
    }

    fun setProgressiveTopBlur(enabled: Boolean) {
        _progressiveTopBlur.value = enabled
        viewModelScope.launch { prefs.setProgressiveTopBlur(enabled) }
    }

    fun setPreferredRefreshRateHz(hz: Int) {
        val clean = hz.coerceAtLeast(0)
        _preferredRefreshRateHz.value = clean
        viewModelScope.launch { prefs.setPreferredRefreshRateHz(clean) }
    }

    fun setMediaDetailsLayoutStyle(style: MediaDetailsLayoutStyle) {
        _mediaDetailsLayoutStyle.value = style
        viewModelScope.launch { prefs.setMediaDetailsLayoutStyle(style) }
    }

    fun setEpisodeLayoutStyle(style: EpisodeLayoutStyle) {
        _episodeLayoutStyle.value = style
        viewModelScope.launch { prefs.setEpisodeLayoutStyle(style) }
    }

    fun selectAppIcon(iconId: String): Boolean {
        val option = com.netvio.data.icons.AppIconManager.findById(iconId) ?: return false
        val applied = com.netvio.data.icons.AppIconManager.applyAppIcon(getApplication(), option.id)
        if (applied) {
            _appIconId.value = option.id
        }
        return applied
    }

    fun resetDefaults() {
        setNavbarStyle(NavbarStyle.FLOATING)
        setCardScaleMode(CardScaleMode.COMPACT)
        setSectionLabelStyle(SectionLabelStyle.AccentBar)
        setTop10Style(Top10Style.PosterTinted)
        setLongPressStyle(LongPressSheetStyle.GLASS_MENU)
        setUiBlurEnabled(true)
        setGlassStyle(GlassStyle.LIQUID)
        setSettingsAmbienceSource(SettingsAmbienceSource.BANNER)
        setGlassPerformanceMode(false)
        setProgressiveTopBlur(false)
        setPreferredRefreshRateHz(0)
        setMediaDetailsLayoutStyle(MediaDetailsLayoutStyle.MONOGRAPH)
        setEpisodeLayoutStyle(EpisodeLayoutStyle.HORIZONTAL)
        setReduceMotion(false)
        setHapticFeedbackEnabled(true)
        setAmoledMode(true)
        selectAppIcon(com.netvio.data.icons.AppIconManager.DEFAULT_ICON_ID)
    }
}
