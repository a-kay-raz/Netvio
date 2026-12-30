package com.netvio.data.preferences

import android.app.ActivityManager
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.netvio.core.addons.CatalogPreference
import com.netvio.core.sync.supabase.SupabaseSession
import com.netvio.ui.details.downloads.BestMatchConfig
import com.netvio.ui.details.downloads.BestMatchMaxSize
import com.netvio.ui.details.downloads.BestMatchPick
import com.netvio.ui.details.downloads.BestMatchSourceType
import com.netvio.ui.longpress.LongPressSheetStyle
import com.netvio.ui.player.qualityPreferenceHeight
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

val Context.preferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "netvio_settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

internal fun Preferences.getLongSafe(key: Preferences.Key<Long>, default: Long = 0L): Long {
    val raw = asMap()[key] ?: asMap().entries.firstOrNull { it.key.name == key.name }?.value
    return when (raw) {
        is Long -> raw
        is Number -> raw.toLong()
        is String -> raw.toLongOrNull() ?: default
        else -> default
    }
}

internal fun Preferences.getFloatSafe(key: Preferences.Key<Float>, default: Float = 0f): Float {
    val raw = asMap()[key] ?: asMap().entries.firstOrNull { it.key.name == key.name }?.value
    return when (raw) {
        is Float -> raw
        is Number -> raw.toFloat()
        is String -> raw.toFloatOrNull() ?: default
        else -> default
    }
}

enum class CardScaleMode(
    val id: String,
    val label: String,
    val description: String,
    val verticalFactor: Float,
    val horizontalFactor: Float
) {
    FLAGSHIP("flagship", "Large", "Largest posters, about 2 per row", 1.25f, 1.25f),
    BALANCED("balanced", "Balanced", "Medium posters, about 3 per row", 1.0f, 1.0f),
    COMPACT("compact", "Compact (Default)", "Small posters, about 3-4 per row", 0.8f, 0.85f);

    companion object {
        fun fromId(id: String?): CardScaleMode = entries.firstOrNull { it.id == id } ?: COMPACT
    }
}

enum class NavbarStyle(
    val id: String,
    val label: String,
    val description: String
) {
    FLOATING("floating", "Floating glass pill", "Rounded floating pill above the navigation bar"),
    @Deprecated("Docked style is removed; silently falls back to FLOATING")
    DOCKED("docked", "Edge-to-edge bar", "Full width docked at the bottom of the screen");

    companion object {
        fun fromId(id: String?): NavbarStyle = FLOATING
    }
}

enum class Top10Style(
    val id: String,
    val label: String,
    val description: String = ""
) {
    PosterTinted("poster_tinted", "Poster-tinted", "Dynamic poster color bleed and glowing numerals"),
    CinemaOutline("cinema_outline", "Cinema outline", "Architectural etched monochrome numerals with clean OLED contrast");

    companion object {
        fun fromId(id: String?): Top10Style = when (id) {
            CinemaOutline.id, "glass_tab" -> CinemaOutline
            else -> PosterTinted
        }
    }
}

enum class SectionLabelStyle(
    val id: String,
    val label: String,
    val description: String = ""
) {
    AccentBar("accent_bar", "Accent bar", "3dp accent colored bar beside header"),
    Eyebrow("eyebrow", "Eyebrow", "Uppercase tracking label above title"),
    RuleLine("rule_line", "Rule line", "Subtle horizontal divider extending right");

    companion object {
        fun fromId(id: String?): SectionLabelStyle = entries.firstOrNull { it.id == id } ?: AccentBar
    }
}

enum class GlassStyle(
    val id: String,
    val label: String,
    val description: String
) {
    FROSTED("frosted", "Frosted glass", "Subtle 24dp frosted acrylic backdrop blur"),
    LIQUID("liquid", "Liquid glass", "Optical light bending, edge refraction, and fluid lens morphing");

    companion object {
        fun fromId(id: String?): GlassStyle = entries.firstOrNull { it.id == id } ?: LIQUID
    }
}

enum class SettingsAmbienceSource(
    val id: String,
    val label: String,
    val description: String
) {
    BANNER("banner", "Banner", "Ambient glow follows your active profile banner"),
    PROFILE("profile", "Profile", "Ambient glow follows your active profile avatar");

    companion object {
        fun fromId(id: String?): SettingsAmbienceSource =
            entries.firstOrNull { it.id == id } ?: BANNER
    }
}

enum class MediaDetailsLayoutStyle(
    val id: String,
    val label: String,
    val description: String
) {
    CLASSIC("classic", "Classic", "Current title header, metadata chips, and 5 action tiles"),
    MONOGRAPH("monograph", "Monograph", "Centered editorial serif rhythm with open ghost actions"),
    POSTER_LEDGER("poster_ledger", "Poster", "Flush 2:3 key art beside the title with a quiet utility strip"),
    SCREENING_ROOM("screening_room", "Screening", "Synopsis hook above Play with tonal Save and bare utility row"),
    KEY_ART_STAGE("key_art_stage", "Key-Art", "Full-bleed key-art backdrop that transitions to trailers, plus 3-fact credits");

    companion object {
        fun fromId(id: String?): MediaDetailsLayoutStyle = when (id) {
            "centered_cinema" -> MONOGRAPH
            "poster_lockup" -> POSTER_LEDGER
            "glass_rail" -> SCREENING_ROOM
            else -> entries.firstOrNull { it.id == id } ?: MONOGRAPH
        }
    }
}

enum class EpisodeLayoutStyle(
    val id: String,
    val label: String,
    val description: String
) {
    HORIZONTAL("horizontal", "Horizontal", "Wide cards with liquid inline See all transition"),
    VERTICAL("vertical", "Vertical", "Classic stacked episode rows with descriptions");

    companion object {
        fun fromId(id: String?): EpisodeLayoutStyle =
            entries.firstOrNull { it.id == id } ?: HORIZONTAL
    }
}

/**
 * Thread-safe preferences repository backed by Jetpack DataStore Preferences.
 */
class PreferencesRepository private constructor(private val context: Context) {

    private val safeData: Flow<Preferences> = context.preferencesDataStore.data
        .catch { ex -> if (ex is IOException) emit(emptyPreferences()) else throw ex }

    private object PreferencesKeys {
        val DEFAULT_QUALITY = stringPreferencesKey("default_quality")
        val AUTO_PLAY_NEXT_EPISODE = booleanPreferencesKey("auto_play_next_episode")
        val SEEK_INTERVAL_SECONDS = intPreferencesKey("seek_interval_seconds")
        val PLAYER_ASPECT_RATIO = stringPreferencesKey("player_aspect_ratio")
        // 1.9.2 Local-only sliding 2-hour player brightness memory (never cloud-synced)
        val PLAYER_BRIGHTNESS_OVERRIDE = floatPreferencesKey("player_brightness_override")
        val PLAYER_BRIGHTNESS_UPDATED_AT_MS = longPreferencesKey("player_brightness_updated_at_ms")
        val SUBTITLE_SIZE_SP = intPreferencesKey("subtitle_size_sp")
        val SUBTITLE_BACKGROUND_ENABLED = booleanPreferencesKey("subtitle_background_enabled")
        val SUBTITLE_COLOR = stringPreferencesKey("subtitle_color")
        val SUBTITLE_OUTLINE = booleanPreferencesKey("subtitle_outline")
        // 1.9 Caption Style, Animation & Placement Studio
        val SUBTITLE_FONT_STYLE = stringPreferencesKey("subtitle_font_style")
        val SUBTITLE_BOLD = booleanPreferencesKey("subtitle_bold")
        val SUBTITLE_EDGE_STYLE = stringPreferencesKey("subtitle_edge_style")
        val SUBTITLE_BG_STYLE = stringPreferencesKey("subtitle_bg_style")
        val SUBTITLE_BG_OPACITY = intPreferencesKey("subtitle_bg_opacity")
        val SUBTITLE_ANIMATION_STYLE = stringPreferencesKey("subtitle_animation_style")
        val SUBTITLE_VERTICAL_POSITION = stringPreferencesKey("subtitle_vertical_position")
        val SUBTITLE_HORIZONTAL_ALIGN = stringPreferencesKey("subtitle_horizontal_align")
        val SUBTITLE_VERTICAL_OFFSET_PCT = intPreferencesKey("subtitle_vertical_offset_pct")
        val WIFI_ONLY_DOWNLOADS = booleanPreferencesKey("wifi_only_downloads")
        val CUSTOM_DOWNLOAD_DIR = stringPreferencesKey("custom_download_dir")
        val FIRST_DOWNLOAD_ALERT_DISMISSED = booleanPreferencesKey("first_download_alert_dismissed")
        val EXTRA_CONTENT_ENABLED = booleanPreferencesKey("extra_content_enabled")
        val CARD_SCALE_MODE = stringPreferencesKey("card_scale_mode")
        val NAVBAR_STYLE = stringPreferencesKey("navbar_style")
        val RECENT_SEARCHES = stringPreferencesKey("recent_searches_csv")
        val DOH_PROVIDER = stringPreferencesKey("doh_provider")
        val FAVORITE_MEDIA_IDS = stringPreferencesKey("favorite_media_ids")
        val REDUCE_MOTION = booleanPreferencesKey("reduce_motion")
        val HAPTIC_FEEDBACK_ENABLED = booleanPreferencesKey("haptic_feedback_enabled")
        val HIDDEN_DEFAULT_AVATAR_IDS = stringSetPreferencesKey("hidden_default_avatar_ids")
        val LIBRARY_LAST_TAB = intPreferencesKey("library_last_tab")
        val LIBRARY_OFFLINE_ONLY = booleanPreferencesKey("library_offline_only")

        // 1.1 Ecosystem & External Sync
        val TRAKT_ACCESS_TOKEN = stringPreferencesKey("trakt_access_token")
        val TRAKT_REFRESH_TOKEN = stringPreferencesKey("trakt_refresh_token")
        val TRAKT_USERNAME = stringPreferencesKey("trakt_username")
        val TRAKT_SCROBBLE_ENABLED = booleanPreferencesKey("trakt_scrobble_enabled")
        val TRAKT_CODE_VERIFIER = stringPreferencesKey("trakt_code_verifier")
        val SIMKL_ACCESS_TOKEN = stringPreferencesKey("simkl_access_token")
        val SIMKL_SCROBBLE_ENABLED = booleanPreferencesKey("simkl_scrobble_enabled")
        val SIMKL_CODE_VERIFIER = stringPreferencesKey("simkl_code_verifier")
        val TRAKT_SYNC_WATCHLIST = booleanPreferencesKey("trakt_sync_watchlist")
        val TRAKT_SYNC_PLAYBACK = booleanPreferencesKey("trakt_sync_playback")
        val TRAKT_SYNC_HISTORY = booleanPreferencesKey("trakt_sync_history")
        val TRAKT_SYNC_LISTS = booleanPreferencesKey("trakt_sync_lists")
        val SIMKL_SYNC_WATCHLIST = booleanPreferencesKey("simkl_sync_watchlist")
        val SIMKL_SYNC_HISTORY = booleanPreferencesKey("simkl_sync_history")
        val LAST_MEDIA_SYNC_TIMESTAMP = longPreferencesKey("last_media_sync_timestamp")
        val TRAKT_LAST_SYNC_TIMESTAMP = longPreferencesKey("trakt_last_sync_timestamp")
        val SIMKL_LAST_SYNC_TIMESTAMP = longPreferencesKey("simkl_last_sync_timestamp")
        val REAL_DEBRID_API_KEY = stringPreferencesKey("real_debrid_api_key")
        val ALL_DEBRID_API_KEY = stringPreferencesKey("all_debrid_api_key")
        val TORBOX_API_KEY = stringPreferencesKey("torbox_api_key")
        val ACTIVE_DEBRID_PROVIDER = stringPreferencesKey("active_debrid_provider")
        val DEBRID_ENABLED = booleanPreferencesKey("debrid_enabled")
        val DEBRID_STREAMS_FIRST = booleanPreferencesKey("debrid_streams_first")

        // 1.3 Player Automations & External Subtitles
        val AUTO_SKIP_INTRO = booleanPreferencesKey("auto_skip_intro")
        val SKIP_INTRO_DURATION_SECONDS = intPreferencesKey("skip_intro_duration_seconds")
        val SKIP_OUTRO_DURATION_SECONDS = intPreferencesKey("skip_outro_duration_seconds")
        val COUNTDOWN_NEXT_EPISODE_SECONDS = intPreferencesKey("countdown_next_episode_seconds")
        val EXTERNAL_SUBTITLES_ENABLED = booleanPreferencesKey("external_subtitles_enabled")
        val TOP_10_STYLE = stringPreferencesKey("top_10_style")
        val SECTION_LABEL_STYLE = stringPreferencesKey("section_label_style")
        val LONG_PRESS_STYLE = stringPreferencesKey("long_press_style")
        val SELECTED_STREAMING_PROVIDER = stringPreferencesKey("selected_streaming_provider_id")
        val MEDIA_REACTIONS = stringPreferencesKey("media_reactions")
        val CATALOG_PREFERENCES = stringPreferencesKey("catalog_preferences")
        val PLAYBACK_BUFFER_SIZE_MB = intPreferencesKey("playback_buffer_size_mb")
        val HARDWARE_ACCELERATION_ENABLED = booleanPreferencesKey("hardware_acceleration_enabled")
        val PLAYER_DECODER_MODE = stringPreferencesKey("player_decoder_mode")
        val AUDIO_DECODER_MODE = stringPreferencesKey("audio_decoder_mode")
        val PREFERRED_AUDIO_LANGUAGE = stringPreferencesKey("preferred_audio_language")
        val PREFERRED_SUBTITLE_LANGUAGE = stringPreferencesKey("preferred_subtitle_language")
        val AMOLED_MODE = booleanPreferencesKey("amoled_mode")
        val APP_LANGUAGE_TAG = stringPreferencesKey("app_language_tag")
        val APP_FONT_ID = stringPreferencesKey("app_font_id")
        val USE_CONDENSED_METADATA = booleanPreferencesKey("use_condensed_metadata")
        val APP_TEXT_SCALE = stringPreferencesKey("app_text_scale")
        val CUSTOM_FONT_SCOPE = stringPreferencesKey("custom_font_scope")
        val CUSTOM_FONTS_JSON = stringPreferencesKey("custom_fonts_json")
        val DISPLAY_NORMALIZE_ENABLED = booleanPreferencesKey("display_normalize_enabled")
        val UI_BLUR_ENABLED = booleanPreferencesKey("ui_blur_enabled")
        val GLASS_STYLE = stringPreferencesKey("glass_style")
        val SETTINGS_AMBIENCE_SOURCE = stringPreferencesKey("settings_ambience_source")
        val GLASS_PERFORMANCE_MODE = booleanPreferencesKey("glass_performance_mode")
        val PROGRESSIVE_TOP_BLUR = booleanPreferencesKey("progressive_top_blur")
        val PREFERRED_REFRESH_RATE_HZ = intPreferencesKey("preferred_refresh_rate_hz")
        val MEDIA_DETAILS_LAYOUT_STYLE = stringPreferencesKey("media_details_layout_style")
        val EPISODE_LAYOUT_STYLE = stringPreferencesKey("episode_layout_style")
        val LIQUID_GLASS_DEFAULT_V170_MIGRATED = booleanPreferencesKey("liquid_glass_default_v170_migrated")
        val SMART_FAILOVER_ENABLED = booleanPreferencesKey("smart_failover_enabled")
        val BACKGROUND_AUDIO_ENABLED = booleanPreferencesKey("background_audio_enabled")
        // In-player audio/speed state persisted across
        // sessions: playback speed, dialogue boost level
        // (ordinal), Night Mode DRC, and the manual audio
        // track language pick (empty = no manual pick).
        val PLAYER_PLAYBACK_SPEED = floatPreferencesKey("player_playback_speed")
        val PLAYER_DIALOGUE_BOOST_LEVEL = intPreferencesKey("player_dialogue_boost_level")
        val PLAYER_NIGHT_MODE_DRC = booleanPreferencesKey("player_night_mode_drc")
        val PLAYER_MANUAL_AUDIO_LANGUAGE = stringPreferencesKey("player_manual_audio_language")
        val AUDIO_PASSTHROUGH_ENABLED = booleanPreferencesKey("audio_passthrough_enabled")
        // Choose Stream results configuration (defaults = original rule).
        // Quality is not duplicated here: it reuses "Default stream quality".
        val BEST_MATCH_MAX_SIZE = stringPreferencesKey("best_match_max_size")
        val BEST_MATCH_SOURCE_TYPE = stringPreferencesKey("best_match_source_type")
        val BEST_MATCH_PICK = stringPreferencesKey("best_match_pick")

        val STREAM_BADGES_ENABLED = booleanPreferencesKey("stream_badges_enabled")
        val STREAM_BADGE_URLS_JSON = stringPreferencesKey("stream_badge_urls_json")
        // 1.6 Supabase Cloud Sync
        val SUPABASE_ACCESS_TOKEN = stringPreferencesKey("supabase_access_token")
        val SUPABASE_REFRESH_TOKEN = stringPreferencesKey("supabase_refresh_token")
        val SUPABASE_EXPIRES_IN = longPreferencesKey("supabase_expires_in")
        val SUPABASE_EXPIRES_AT = longPreferencesKey("supabase_expires_at")
        val SUPABASE_USER_ID = stringPreferencesKey("supabase_user_id")
        val SUPABASE_USER_EMAIL = stringPreferencesKey("supabase_user_email")
        val SUPABASE_USER_DISPLAY_NAME = stringPreferencesKey("supabase_user_display_name")
        val SUPABASE_USER_AVATAR = stringPreferencesKey("supabase_user_avatar")
        val SUPABASE_LAST_SYNC_TIMESTAMP = longPreferencesKey("supabase_last_sync_timestamp")
        val SUPABASE_LAST_SYNCED_USER_ID = stringPreferencesKey("supabase_last_synced_user_id")
        val SUPABASE_PLAYBACK_WATERMARK = stringPreferencesKey("supabase_playback_watermark")
        val SUPABASE_WATCHLIST_WATERMARK = stringPreferencesKey("supabase_watchlist_watermark")
        val SUPABASE_PLAYLISTS_WATERMARK = stringPreferencesKey("supabase_playlists_watermark")
        val SUPABASE_ADDONS_WATERMARK = stringPreferencesKey("supabase_addons_watermark")
        val SUPABASE_SYNC_ADDONS = booleanPreferencesKey("supabase_sync_addons")
        val SUPABASE_PENDING_DELETED_ADDON_URLS = stringSetPreferencesKey("supabase_pending_deleted_addon_urls")
        val SUPABASE_CLOUD_SYNC_ENABLED = booleanPreferencesKey("supabase_cloud_sync_enabled")
        val SUPABASE_SYNC_PLAYBACK = booleanPreferencesKey("supabase_sync_playback")
        val SUPABASE_SYNC_WATCHLIST = booleanPreferencesKey("supabase_sync_watchlist")
        val SUPABASE_SYNC_PLAYLISTS = booleanPreferencesKey("supabase_sync_playlists")
        val SUPABASE_SYNC_SETTINGS = booleanPreferencesKey("supabase_sync_settings")
        val SUPABASE_LAST_PULL_TIMESTAMP = longPreferencesKey("supabase_last_pull_timestamp")
        val SUPABASE_HASH_PROFILES = stringPreferencesKey("supabase_hash_profiles")
        val SUPABASE_HASH_SETTINGS = stringPreferencesKey("supabase_hash_settings")
        val SUPABASE_HASH_ADDONS = stringPreferencesKey("supabase_hash_addons")
        val SUPABASE_HASH_PLAYLISTS = stringPreferencesKey("supabase_hash_playlists")
        val SUPABASE_LAST_SYNCED_SETTINGS_JSON = stringPreferencesKey("supabase_last_synced_settings_json")

        // 1.7 Stream Source Policy & Smart Cache Management
        val P2P_STREAMS_ENABLED = booleanPreferencesKey("p2p_streams_enabled")
        val AUTO_CACHE_CLEANUP_ENABLED = booleanPreferencesKey("auto_cache_cleanup_enabled")
        val MAX_CACHE_LIMIT_MB = intPreferencesKey("max_cache_limit_mb")
        val CACHE_RETENTION_DAYS = intPreferencesKey("cache_retention_days")
        val AUTO_CLEAR_P2P_ON_EXIT = booleanPreferencesKey("auto_clear_p2p_on_exit")
        val LAST_CACHE_CLEANUP_TIMESTAMP = longPreferencesKey("last_cache_cleanup_timestamp")
        val LAST_CACHE_RECLAIMED_BYTES = longPreferencesKey("last_cache_reclaimed_bytes")
    }
    val dohProvider: Flow<String> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.DOH_PROVIDER] ?: "CLOUDFLARE"
        }
        .distinctUntilChanged()

    suspend fun setDohProvider(provider: String) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.DOH_PROVIDER] = provider
        }
    }

    val p2pStreamsEnabled: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.P2P_STREAMS_ENABLED] ?: true
        }
        .distinctUntilChanged()

    suspend fun setP2pStreamsEnabled(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.P2P_STREAMS_ENABLED] = enabled
        }
        scheduleSettingsSync()
    }

    val autoCacheCleanupEnabled: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.AUTO_CACHE_CLEANUP_ENABLED] ?: true
        }
        .distinctUntilChanged()

    suspend fun setAutoCacheCleanupEnabled(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.AUTO_CACHE_CLEANUP_ENABLED] = enabled
        }
        scheduleSettingsSync()
    }

    val maxCacheLimitMb: Flow<Int> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            (preferences[PreferencesKeys.MAX_CACHE_LIMIT_MB] ?: 500).coerceIn(250, 2048)
        }
        .distinctUntilChanged()

    suspend fun setMaxCacheLimitMb(limitMb: Int) {
        val clamped = limitMb.coerceIn(250, 2048)
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.MAX_CACHE_LIMIT_MB] = clamped
        }
        scheduleSettingsSync()
    }

    val cacheRetentionDays: Flow<Int> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            (preferences[PreferencesKeys.CACHE_RETENTION_DAYS] ?: 7).coerceIn(1, 90)
        }
        .distinctUntilChanged()

    suspend fun setCacheRetentionDays(days: Int) {
        val clamped = days.coerceIn(1, 90)
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.CACHE_RETENTION_DAYS] = clamped
        }
        scheduleSettingsSync()
    }

    val autoClearP2pOnExit: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.AUTO_CLEAR_P2P_ON_EXIT] ?: true
        }
        .distinctUntilChanged()

    suspend fun setAutoClearP2pOnExit(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.AUTO_CLEAR_P2P_ON_EXIT] = enabled
        }
        scheduleSettingsSync()
    }

    val lastCacheCleanupTimestamp: Flow<Long> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences.getLongSafe(PreferencesKeys.LAST_CACHE_CLEANUP_TIMESTAMP, 0L)
        }
        .distinctUntilChanged()

    val lastCacheReclaimedBytes: Flow<Long> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences.getLongSafe(PreferencesKeys.LAST_CACHE_RECLAIMED_BYTES, 0L)
        }
        .distinctUntilChanged()

    suspend fun recordCacheCleanupResult(timestampMs: Long, reclaimedBytes: Long) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.LAST_CACHE_CLEANUP_TIMESTAMP] = timestampMs
            if (reclaimedBytes >= 0L) {
                preferences[PreferencesKeys.LAST_CACHE_RECLAIMED_BYTES] = reclaimedBytes
            }
        }
    }

    val defaultQuality: Flow<String> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.DEFAULT_QUALITY] ?: "Auto"
        }

    val autoPlayNextEpisode: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.AUTO_PLAY_NEXT_EPISODE] ?: true
        }

    val seekIntervalSeconds: Flow<Int> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SEEK_INTERVAL_SECONDS] ?: 10
        }

    val playerAspectRatio: Flow<String> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.PLAYER_ASPECT_RATIO] ?: "FIT"
        }

    val subtitleSizeSp: Flow<Int> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SUBTITLE_SIZE_SP] ?: 18
        }

    val subtitleBackgroundEnabled: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SUBTITLE_BACKGROUND_ENABLED] ?: true
        }

    val wifiOnlyDownloads: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.WIFI_ONLY_DOWNLOADS] ?: false
        }

    val customDownloadDir: Flow<String?> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.CUSTOM_DOWNLOAD_DIR]
        }

    val firstDownloadAlertDismissed: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.FIRST_DOWNLOAD_ALERT_DISMISSED] ?: false
        }

    val extraContentEnabled: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.EXTRA_CONTENT_ENABLED] ?: false
        }

    val cardScaleMode: Flow<CardScaleMode> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            CardScaleMode.fromId(preferences[PreferencesKeys.CARD_SCALE_MODE])
        }

    val subtitleColor: Flow<String> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SUBTITLE_COLOR] ?: "WHITE"
        }

    val subtitleOutline: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SUBTITLE_OUTLINE] ?: true
        }

    val captionStyleConfig: Flow<com.netvio.ui.player.subtitles.CaptionStyleConfig> =
        context.preferencesDataStore.data
            .catch { exception ->
                if (exception is IOException) emit(emptyPreferences()) else throw exception
            }
            .map { preferences ->
                val legacyBgEnabled = preferences[PreferencesKeys.SUBTITLE_BACKGROUND_ENABLED] ?: false
                val legacyOutline = preferences[PreferencesKeys.SUBTITLE_OUTLINE] ?: true
                val edgeStyle = preferences[PreferencesKeys.SUBTITLE_EDGE_STYLE]
                    ?.let { com.netvio.ui.player.subtitles.CaptionEdgeStyle.fromId(it) }
                    ?: if (legacyOutline) {
                        com.netvio.ui.player.subtitles.CaptionEdgeStyle.DROP_SHADOW
                    } else {
                        com.netvio.ui.player.subtitles.CaptionEdgeStyle.NONE
                    }
                val bgStyle = preferences[PreferencesKeys.SUBTITLE_BG_STYLE]
                    ?.let { com.netvio.ui.player.subtitles.CaptionBackgroundStyle.fromId(it) }
                    ?: if (legacyBgEnabled) {
                        com.netvio.ui.player.subtitles.CaptionBackgroundStyle.SOFT_PILL
                    } else {
                        com.netvio.ui.player.subtitles.CaptionBackgroundStyle.NONE
                    }
                com.netvio.ui.player.subtitles.CaptionStyleConfig(
                    fontSizeSp = (preferences[PreferencesKeys.SUBTITLE_SIZE_SP] ?: 18)
                        .coerceIn(
                            com.netvio.ui.player.subtitles.CaptionStyleConfig.MIN_FONT_SIZE_SP,
                            com.netvio.ui.player.subtitles.CaptionStyleConfig.MAX_FONT_SIZE_SP
                        ),
                    color = preferences[PreferencesKeys.SUBTITLE_COLOR] ?: "WHITE",
                    fontStyle = com.netvio.ui.player.subtitles.CaptionFontStyle.fromId(
                        preferences[PreferencesKeys.SUBTITLE_FONT_STYLE]
                    ),
                    isBold = preferences[PreferencesKeys.SUBTITLE_BOLD] ?: true,
                    edgeStyle = edgeStyle,
                    backgroundStyle = bgStyle,
                    backgroundOpacityPercent = (preferences[PreferencesKeys.SUBTITLE_BG_OPACITY] ?: 60)
                        .coerceIn(0, 100),
                    animationStyle = com.netvio.ui.player.subtitles.CaptionAnimationStyle.fromId(
                        preferences[PreferencesKeys.SUBTITLE_ANIMATION_STYLE]
                    ),
                    verticalPosition = com.netvio.ui.player.subtitles.CaptionVerticalPosition.fromId(
                        preferences[PreferencesKeys.SUBTITLE_VERTICAL_POSITION]
                    ),
                    horizontalAlign = com.netvio.ui.player.subtitles.CaptionHorizontalAlign.fromId(
                        preferences[PreferencesKeys.SUBTITLE_HORIZONTAL_ALIGN]
                    ),
                    verticalOffsetPercent = (preferences[PreferencesKeys.SUBTITLE_VERTICAL_OFFSET_PCT] ?: 6)
                        .coerceIn(0, com.netvio.ui.player.subtitles.CaptionStyleConfig.MAX_VERTICAL_OFFSET_PERCENT)
                )
            }
            .distinctUntilChanged()

    val recentSearches: Flow<List<String>> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            val raw = preferences[PreferencesKeys.RECENT_SEARCHES] ?: ""
            if (raw.isBlank()) emptyList()
            else raw.split("\u001F").filter { it.isNotBlank() }
        }

    suspend fun setCardScaleMode(mode: CardScaleMode) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.CARD_SCALE_MODE] = mode.id
        }
        scheduleSettingsSync()
    }

    suspend fun setSubtitleColor(colorName: String) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUBTITLE_COLOR] = colorName.trim().uppercase()
        }
        scheduleSettingsSync()
    }

    suspend fun setSubtitleOutline(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUBTITLE_OUTLINE] = enabled
            val currentEdge = preferences[PreferencesKeys.SUBTITLE_EDGE_STYLE]
                ?.let { com.netvio.ui.player.subtitles.CaptionEdgeStyle.fromId(it) }
            preferences[PreferencesKeys.SUBTITLE_EDGE_STYLE] = if (enabled) {
                if (currentEdge == null || currentEdge == com.netvio.ui.player.subtitles.CaptionEdgeStyle.NONE) {
                    com.netvio.ui.player.subtitles.CaptionEdgeStyle.DROP_SHADOW.id
                } else {
                    currentEdge.id
                }
            } else {
                com.netvio.ui.player.subtitles.CaptionEdgeStyle.NONE.id
            }
        }
    }

    suspend fun setCaptionFontStyle(style: com.netvio.ui.player.subtitles.CaptionFontStyle) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUBTITLE_FONT_STYLE] = style.id
        }
    }

    suspend fun setCaptionBold(bold: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUBTITLE_BOLD] = bold
        }
    }

    suspend fun setCaptionEdgeStyle(style: com.netvio.ui.player.subtitles.CaptionEdgeStyle) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUBTITLE_EDGE_STYLE] = style.id
            preferences[PreferencesKeys.SUBTITLE_OUTLINE] =
                style != com.netvio.ui.player.subtitles.CaptionEdgeStyle.NONE
        }
    }

    suspend fun setCaptionBackgroundStyle(style: com.netvio.ui.player.subtitles.CaptionBackgroundStyle) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUBTITLE_BG_STYLE] = style.id
            preferences[PreferencesKeys.SUBTITLE_BACKGROUND_ENABLED] =
                style != com.netvio.ui.player.subtitles.CaptionBackgroundStyle.NONE
        }
    }

    suspend fun setCaptionBackgroundOpacity(opacityPercent: Int) {
        val clamped = opacityPercent.coerceIn(0, 100)
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUBTITLE_BG_OPACITY] = clamped
        }
    }

    suspend fun setCaptionAnimationStyle(style: com.netvio.ui.player.subtitles.CaptionAnimationStyle) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUBTITLE_ANIMATION_STYLE] = style.id
        }
    }

    suspend fun setCaptionVerticalPosition(position: com.netvio.ui.player.subtitles.CaptionVerticalPosition) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUBTITLE_VERTICAL_POSITION] = position.id
        }
    }

    suspend fun setCaptionHorizontalAlign(align: com.netvio.ui.player.subtitles.CaptionHorizontalAlign) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUBTITLE_HORIZONTAL_ALIGN] = align.id
        }
    }

    suspend fun setCaptionVerticalOffsetPercent(offsetPercent: Int) {
        val clamped = offsetPercent.coerceIn(
            0,
            com.netvio.ui.player.subtitles.CaptionStyleConfig.MAX_VERTICAL_OFFSET_PERCENT
        )
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUBTITLE_VERTICAL_OFFSET_PCT] = clamped
        }
    }

    suspend fun applyCaptionPreset(preset: com.netvio.ui.player.subtitles.SubtitlePreset) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUBTITLE_SIZE_SP] = preset.sizeSp
            preferences[PreferencesKeys.SUBTITLE_COLOR] = preset.color
            preferences[PreferencesKeys.SUBTITLE_FONT_STYLE] = preset.fontStyle.id
            preferences[PreferencesKeys.SUBTITLE_BOLD] = preset.isBold
            preferences[PreferencesKeys.SUBTITLE_EDGE_STYLE] = preset.edgeStyle.id
            preferences[PreferencesKeys.SUBTITLE_OUTLINE] = preset.outline
            preferences[PreferencesKeys.SUBTITLE_BG_STYLE] = preset.backgroundStyle.id
            preferences[PreferencesKeys.SUBTITLE_BACKGROUND_ENABLED] = preset.backgroundEnabled
            preferences[PreferencesKeys.SUBTITLE_BG_OPACITY] = preset.backgroundOpacityPercent
            preferences[PreferencesKeys.SUBTITLE_ANIMATION_STYLE] = preset.animationStyle.id
        }
    }

    suspend fun resetCaptionStyleDefaults() {
        val def = com.netvio.ui.player.subtitles.CaptionStyleConfig()
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUBTITLE_SIZE_SP] = def.fontSizeSp
            preferences[PreferencesKeys.SUBTITLE_COLOR] = def.color
            preferences[PreferencesKeys.SUBTITLE_FONT_STYLE] = def.fontStyle.id
            preferences[PreferencesKeys.SUBTITLE_BOLD] = def.isBold
            preferences[PreferencesKeys.SUBTITLE_EDGE_STYLE] = def.edgeStyle.id
            preferences[PreferencesKeys.SUBTITLE_OUTLINE] = def.outlineEnabled
            preferences[PreferencesKeys.SUBTITLE_BG_STYLE] = def.backgroundStyle.id
            preferences[PreferencesKeys.SUBTITLE_BACKGROUND_ENABLED] = def.backgroundEnabled
            preferences[PreferencesKeys.SUBTITLE_BG_OPACITY] = def.backgroundOpacityPercent
            preferences[PreferencesKeys.SUBTITLE_ANIMATION_STYLE] = def.animationStyle.id
            preferences[PreferencesKeys.SUBTITLE_VERTICAL_POSITION] = def.verticalPosition.id
            preferences[PreferencesKeys.SUBTITLE_HORIZONTAL_ALIGN] = def.horizontalAlign.id
            preferences[PreferencesKeys.SUBTITLE_VERTICAL_OFFSET_PCT] = def.verticalOffsetPercent
        }
    }

    suspend fun addRecentSearch(query: String) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return
        context.preferencesDataStore.edit { preferences ->
            val raw = preferences[PreferencesKeys.RECENT_SEARCHES] ?: ""
            val current = raw.split("\u001F").filter { it.isNotBlank() && !it.equals(trimmed, ignoreCase = true) }
            val updated = listOf(trimmed) + current.take(9)
            preferences[PreferencesKeys.RECENT_SEARCHES] = updated.joinToString("\u001F")
        }
    }

    suspend fun removeRecentSearch(query: String) {
        context.preferencesDataStore.edit { preferences ->
            val raw = preferences[PreferencesKeys.RECENT_SEARCHES] ?: ""
            val current = raw.split("\u001F").filter { it.isNotBlank() && !it.equals(query.trim(), ignoreCase = true) }
            preferences[PreferencesKeys.RECENT_SEARCHES] = current.joinToString("\u001F")
        }
    }

    suspend fun clearRecentSearches() {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.RECENT_SEARCHES] = ""
        }
    }

    suspend fun restoreRecentSearches(items: List<String>) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.RECENT_SEARCHES] = items.joinToString("\u001F")
        }
    }

    /**
     * Profile-aware recent searches stream.
     * Falls back to default recent searches if profile-specific recents do not exist yet.
     */
    fun recentSearchesForProfile(profileId: String): Flow<List<String>> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            val profileKey = stringPreferencesKey("recent_searches_csv_$profileId")
            val raw = preferences[profileKey] ?: preferences[PreferencesKeys.RECENT_SEARCHES] ?: ""
            if (raw.isBlank()) emptyList()
            else raw.split("\u001F").filter { it.isNotBlank() }
        }

    suspend fun addRecentSearchForProfile(profileId: String, query: String) {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return
        context.preferencesDataStore.edit { preferences ->
            val profileKey = stringPreferencesKey("recent_searches_csv_$profileId")
            val raw = preferences[profileKey] ?: preferences[PreferencesKeys.RECENT_SEARCHES] ?: ""
            val current = raw.split("\u001F").filter { it.isNotBlank() && !it.equals(trimmed, ignoreCase = true) }
            val updated = listOf(trimmed) + current.take(9)
            val joined = updated.joinToString("\u001F")
            preferences[profileKey] = joined
            preferences[PreferencesKeys.RECENT_SEARCHES] = joined
        }
    }

    suspend fun removeRecentSearchForProfile(profileId: String, query: String) {
        context.preferencesDataStore.edit { preferences ->
            val profileKey = stringPreferencesKey("recent_searches_csv_$profileId")
            val raw = preferences[profileKey] ?: preferences[PreferencesKeys.RECENT_SEARCHES] ?: ""
            val current = raw.split("\u001F").filter { it.isNotBlank() && !it.equals(query.trim(), ignoreCase = true) }
            val joined = current.joinToString("\u001F")
            preferences[profileKey] = joined
            preferences[PreferencesKeys.RECENT_SEARCHES] = joined
        }
    }

    suspend fun clearRecentSearchesForProfile(profileId: String) {
        context.preferencesDataStore.edit { preferences ->
            val profileKey = stringPreferencesKey("recent_searches_csv_$profileId")
            preferences[profileKey] = ""
            preferences[PreferencesKeys.RECENT_SEARCHES] = ""
        }
    }

    suspend fun restoreRecentSearchesForProfile(profileId: String, items: List<String>) {
        context.preferencesDataStore.edit { preferences ->
            val profileKey = stringPreferencesKey("recent_searches_csv_$profileId")
            val joined = items.joinToString("\u001F")
            preferences[profileKey] = joined
            preferences[PreferencesKeys.RECENT_SEARCHES] = joined
        }
    }

    suspend fun setDefaultQuality(quality: String) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.DEFAULT_QUALITY] = quality
        }
        scheduleSettingsSync()
    }

    suspend fun setAutoPlayNextEpisode(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.AUTO_PLAY_NEXT_EPISODE] = enabled
        }
        scheduleSettingsSync()
    }

    suspend fun setSeekIntervalSeconds(seconds: Int) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SEEK_INTERVAL_SECONDS] = seconds
        }
        scheduleSettingsSync()
    }

    suspend fun setPlayerAspectRatio(modeName: String) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.PLAYER_ASPECT_RATIO] = modeName
        }
    }

    suspend fun setSubtitleSizeSp(sizeSp: Int) {
        val clamped = sizeSp.coerceIn(
            com.netvio.ui.player.subtitles.CaptionStyleConfig.MIN_FONT_SIZE_SP,
            com.netvio.ui.player.subtitles.CaptionStyleConfig.MAX_FONT_SIZE_SP
        )
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUBTITLE_SIZE_SP] = clamped
        }
        scheduleSettingsSync()
    }

    suspend fun setSubtitleBackgroundEnabled(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUBTITLE_BACKGROUND_ENABLED] = enabled
            val currentBg = preferences[PreferencesKeys.SUBTITLE_BG_STYLE]
                ?.let { com.netvio.ui.player.subtitles.CaptionBackgroundStyle.fromId(it) }
            preferences[PreferencesKeys.SUBTITLE_BG_STYLE] = if (enabled) {
                if (currentBg == null || currentBg == com.netvio.ui.player.subtitles.CaptionBackgroundStyle.NONE) {
                    com.netvio.ui.player.subtitles.CaptionBackgroundStyle.SOFT_PILL.id
                } else {
                    currentBg.id
                }
            } else {
                com.netvio.ui.player.subtitles.CaptionBackgroundStyle.NONE.id
            }
        }
    }

    suspend fun setWifiOnlyDownloads(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.WIFI_ONLY_DOWNLOADS] = enabled
        }
        scheduleSettingsSync()
    }

    suspend fun setCustomDownloadDir(path: String?) {
        context.preferencesDataStore.edit { preferences ->
            if (path.isNullOrBlank()) {
                preferences.remove(PreferencesKeys.CUSTOM_DOWNLOAD_DIR)
            } else {
                preferences[PreferencesKeys.CUSTOM_DOWNLOAD_DIR] = path
            }
        }
    }

    suspend fun setFirstDownloadAlertDismissed(dismissed: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.FIRST_DOWNLOAD_ALERT_DISMISSED] = dismissed
        }
    }

    suspend fun setExtraContentEnabled(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.EXTRA_CONTENT_ENABLED] = enabled
        }
        scheduleSettingsSync()
    }

    // Trakt Preferences
    val traktAccessToken: Flow<String> = safeData.map { it[PreferencesKeys.TRAKT_ACCESS_TOKEN] ?: "" }.distinctUntilChanged()
    val traktRefreshToken: Flow<String> = safeData.map { it[PreferencesKeys.TRAKT_REFRESH_TOKEN] ?: "" }.distinctUntilChanged()
    val traktUsername: Flow<String> = safeData.map { it[PreferencesKeys.TRAKT_USERNAME] ?: "" }.distinctUntilChanged()
    val traktScrobbleEnabled: Flow<Boolean> = safeData.map { it[PreferencesKeys.TRAKT_SCROBBLE_ENABLED] ?: true }.distinctUntilChanged()

    suspend fun setTraktAuth(accessToken: String, refreshToken: String, username: String) {
        context.preferencesDataStore.edit { prefs ->
            prefs[PreferencesKeys.TRAKT_ACCESS_TOKEN] = accessToken
            prefs[PreferencesKeys.TRAKT_REFRESH_TOKEN] = refreshToken
            prefs[PreferencesKeys.TRAKT_USERNAME] = username
        }
    }

    suspend fun clearTraktAuth() {
        context.preferencesDataStore.edit { prefs ->
            prefs.remove(PreferencesKeys.TRAKT_ACCESS_TOKEN)
            prefs.remove(PreferencesKeys.TRAKT_REFRESH_TOKEN)
            prefs.remove(PreferencesKeys.TRAKT_USERNAME)
            prefs[PreferencesKeys.TRAKT_LAST_SYNC_TIMESTAMP] = 0L
        }
    }

    suspend fun setTraktScrobbleEnabled(enabled: Boolean) {
        context.preferencesDataStore.edit { it[PreferencesKeys.TRAKT_SCROBBLE_ENABLED] = enabled }
    }


    val traktCodeVerifier: Flow<String> = safeData.map { it[PreferencesKeys.TRAKT_CODE_VERIFIER] ?: "" }.distinctUntilChanged()

    suspend fun setTraktCodeVerifier(verifier: String) {
        context.preferencesDataStore.edit { it[PreferencesKeys.TRAKT_CODE_VERIFIER] = verifier }
    }

    suspend fun clearTraktCodeVerifier() {
        context.preferencesDataStore.edit { it.remove(PreferencesKeys.TRAKT_CODE_VERIFIER) }
    }

    // Simkl Preferences
    val simklAccessToken: Flow<String> = safeData.map { it[PreferencesKeys.SIMKL_ACCESS_TOKEN] ?: "" }.distinctUntilChanged()
    val simklScrobbleEnabled: Flow<Boolean> = safeData.map { it[PreferencesKeys.SIMKL_SCROBBLE_ENABLED] ?: true }.distinctUntilChanged()

    suspend fun setSimklAuth(token: String) {
        context.preferencesDataStore.edit { it[PreferencesKeys.SIMKL_ACCESS_TOKEN] = token }
    }

    suspend fun clearSimklAuth() {
        context.preferencesDataStore.edit { prefs ->
            prefs.remove(PreferencesKeys.SIMKL_ACCESS_TOKEN)
            prefs[PreferencesKeys.SIMKL_LAST_SYNC_TIMESTAMP] = 0L
        }
    }

    suspend fun setSimklScrobbleEnabled(enabled: Boolean) {
        context.preferencesDataStore.edit { it[PreferencesKeys.SIMKL_SCROBBLE_ENABLED] = enabled }
    }

    val simklCodeVerifier: Flow<String> = safeData.map { it[PreferencesKeys.SIMKL_CODE_VERIFIER] ?: "" }.distinctUntilChanged()

    suspend fun setSimklCodeVerifier(verifier: String) {
        context.preferencesDataStore.edit { it[PreferencesKeys.SIMKL_CODE_VERIFIER] = verifier }
    }

    suspend fun clearSimklCodeVerifier() {
        context.preferencesDataStore.edit { it.remove(PreferencesKeys.SIMKL_CODE_VERIFIER) }
    }

    // Media Sync Customization Preferences (Trakt & Simkl)
    val traktSyncWatchlist: Flow<Boolean> = safeData.map {
        it[PreferencesKeys.TRAKT_SYNC_WATCHLIST] ?: true
    }.distinctUntilChanged()

    suspend fun setTraktSyncWatchlist(enabled: Boolean) {
        context.preferencesDataStore.edit { it[PreferencesKeys.TRAKT_SYNC_WATCHLIST] = enabled }
    }

    val traktSyncPlayback: Flow<Boolean> = safeData.map {
        it[PreferencesKeys.TRAKT_SYNC_PLAYBACK] ?: true
    }.distinctUntilChanged()

    suspend fun setTraktSyncPlayback(enabled: Boolean) {
        context.preferencesDataStore.edit { it[PreferencesKeys.TRAKT_SYNC_PLAYBACK] = enabled }
    }

    val traktSyncHistory: Flow<Boolean> = safeData.map {
        it[PreferencesKeys.TRAKT_SYNC_HISTORY] ?: true
    }.distinctUntilChanged()

    suspend fun setTraktSyncHistory(enabled: Boolean) {
        context.preferencesDataStore.edit { it[PreferencesKeys.TRAKT_SYNC_HISTORY] = enabled }
    }

    val traktSyncLists: Flow<Boolean> = safeData.map {
        it[PreferencesKeys.TRAKT_SYNC_LISTS] ?: true
    }.distinctUntilChanged()

    suspend fun setTraktSyncLists(enabled: Boolean) {
        context.preferencesDataStore.edit { it[PreferencesKeys.TRAKT_SYNC_LISTS] = enabled }
    }

    val simklSyncWatchlist: Flow<Boolean> = safeData.map {
        it[PreferencesKeys.SIMKL_SYNC_WATCHLIST] ?: true
    }.distinctUntilChanged()

    suspend fun setSimklSyncWatchlist(enabled: Boolean) {
        context.preferencesDataStore.edit { it[PreferencesKeys.SIMKL_SYNC_WATCHLIST] = enabled }
    }

    val simklSyncHistory: Flow<Boolean> = safeData.map {
        it[PreferencesKeys.SIMKL_SYNC_HISTORY] ?: true
    }.distinctUntilChanged()

    suspend fun setSimklSyncHistory(enabled: Boolean) {
        context.preferencesDataStore.edit { it[PreferencesKeys.SIMKL_SYNC_HISTORY] = enabled }
    }

    val lastMediaSyncTimestamp: Flow<Long> = safeData.map {
        it.getLongSafe(PreferencesKeys.LAST_MEDIA_SYNC_TIMESTAMP, 0L)
    }.distinctUntilChanged()

    suspend fun setLastMediaSyncTimestamp(timestamp: Long) {
        context.preferencesDataStore.edit { it[PreferencesKeys.LAST_MEDIA_SYNC_TIMESTAMP] = timestamp }
    }

    val traktLastSyncTimestamp: Flow<Long> = safeData.map {
        it.getLongSafe(PreferencesKeys.TRAKT_LAST_SYNC_TIMESTAMP, 0L)
    }.distinctUntilChanged()

    suspend fun setTraktLastSyncTimestamp(timestamp: Long) {
        context.preferencesDataStore.edit { it[PreferencesKeys.TRAKT_LAST_SYNC_TIMESTAMP] = timestamp }
    }

    val simklLastSyncTimestamp: Flow<Long> = safeData.map {
        it.getLongSafe(PreferencesKeys.SIMKL_LAST_SYNC_TIMESTAMP, 0L)
    }.distinctUntilChanged()

    suspend fun setSimklLastSyncTimestamp(timestamp: Long) {
        context.preferencesDataStore.edit { it[PreferencesKeys.SIMKL_LAST_SYNC_TIMESTAMP] = timestamp }
    }

    // Debrid Preferences
    val realDebridApiKey: Flow<String> = safeData.map { it[PreferencesKeys.REAL_DEBRID_API_KEY] ?: "" }.distinctUntilChanged()
    val allDebridApiKey: Flow<String> = safeData.map { it[PreferencesKeys.ALL_DEBRID_API_KEY] ?: "" }.distinctUntilChanged()
    val torBoxApiKey: Flow<String> = safeData.map { it[PreferencesKeys.TORBOX_API_KEY] ?: "" }.distinctUntilChanged()
    val activeDebridProvider: Flow<String> = safeData.map { it[PreferencesKeys.ACTIVE_DEBRID_PROVIDER] ?: "NONE" }.distinctUntilChanged()
    val debridEnabled: Flow<Boolean> = safeData.map { it[PreferencesKeys.DEBRID_ENABLED] ?: false }.distinctUntilChanged()
    val debridStreamsFirst: Flow<Boolean> = safeData.map { it[PreferencesKeys.DEBRID_STREAMS_FIRST] ?: true }.distinctUntilChanged()

    suspend fun setRealDebridApiKey(key: String) {
        context.preferencesDataStore.edit { it[PreferencesKeys.REAL_DEBRID_API_KEY] = key }
    }

    suspend fun setAllDebridApiKey(key: String) {
        context.preferencesDataStore.edit { it[PreferencesKeys.ALL_DEBRID_API_KEY] = key }
    }

    suspend fun setTorBoxApiKey(key: String) {
        context.preferencesDataStore.edit { it[PreferencesKeys.TORBOX_API_KEY] = key }
    }

    suspend fun setActiveDebridProvider(provider: String) {
        context.preferencesDataStore.edit { it[PreferencesKeys.ACTIVE_DEBRID_PROVIDER] = provider }
    }

    suspend fun setDebridEnabled(enabled: Boolean) {
        context.preferencesDataStore.edit { it[PreferencesKeys.DEBRID_ENABLED] = enabled }
    }

    suspend fun setDebridStreamsFirst(enabled: Boolean) {
        context.preferencesDataStore.edit { it[PreferencesKeys.DEBRID_STREAMS_FIRST] = enabled }
        scheduleSettingsSync()
    }


    // Player Automations Preferences
    val autoSkipIntro: Flow<Boolean> = safeData.map { it[PreferencesKeys.AUTO_SKIP_INTRO] ?: false }.distinctUntilChanged()
    val skipIntroDurationSeconds: Flow<Int> = safeData.map { it[PreferencesKeys.SKIP_INTRO_DURATION_SECONDS] ?: 85 }.distinctUntilChanged()
    val skipOutroDurationSeconds: Flow<Int> = safeData.map { it[PreferencesKeys.SKIP_OUTRO_DURATION_SECONDS] ?: 90 }.distinctUntilChanged()
    val countdownNextEpisodeSeconds: Flow<Int> = safeData.map { it[PreferencesKeys.COUNTDOWN_NEXT_EPISODE_SECONDS] ?: 10 }.distinctUntilChanged()
    val externalSubtitlesEnabled: Flow<Boolean> = safeData.map { it[PreferencesKeys.EXTERNAL_SUBTITLES_ENABLED] ?: true }.distinctUntilChanged()

    suspend fun setAutoSkipIntro(enabled: Boolean) {
        context.preferencesDataStore.edit { it[PreferencesKeys.AUTO_SKIP_INTRO] = enabled }
        scheduleSettingsSync()
    }

    suspend fun setSkipIntroDurationSeconds(seconds: Int) {
        context.preferencesDataStore.edit { it[PreferencesKeys.SKIP_INTRO_DURATION_SECONDS] = seconds }
        scheduleSettingsSync()
    }

    suspend fun setSkipOutroDurationSeconds(seconds: Int) {
        context.preferencesDataStore.edit { it[PreferencesKeys.SKIP_OUTRO_DURATION_SECONDS] = seconds }
        scheduleSettingsSync()
    }

    suspend fun setCountdownNextEpisodeSeconds(seconds: Int) {
        context.preferencesDataStore.edit { it[PreferencesKeys.COUNTDOWN_NEXT_EPISODE_SECONDS] = seconds }
        scheduleSettingsSync()
    }

    suspend fun setExternalSubtitlesEnabled(enabled: Boolean) {
        context.preferencesDataStore.edit { it[PreferencesKeys.EXTERNAL_SUBTITLES_ENABLED] = enabled }
        scheduleSettingsSync()
    }

    val navbarStyle: Flow<NavbarStyle> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            NavbarStyle.fromId(preferences[PreferencesKeys.NAVBAR_STYLE])
        }
        .distinctUntilChanged()

    suspend fun setNavbarStyle(style: NavbarStyle) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.NAVBAR_STYLE] = style.id
        }
        scheduleSettingsSync()
    }

    val top10Style: Flow<Top10Style> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            Top10Style.fromId(preferences[PreferencesKeys.TOP_10_STYLE])
        }
        .distinctUntilChanged()

    suspend fun setTop10Style(style: Top10Style) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.TOP_10_STYLE] = style.id
        }
        scheduleSettingsSync()
    }

    val sectionLabelStyle: Flow<SectionLabelStyle> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            SectionLabelStyle.fromId(preferences[PreferencesKeys.SECTION_LABEL_STYLE])
        }
        .distinctUntilChanged()

    suspend fun setSectionLabelStyle(style: SectionLabelStyle) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SECTION_LABEL_STYLE] = style.id
        }
        scheduleSettingsSync()
    }

    val selectedStreamingProviderId: Flow<String> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SELECTED_STREAMING_PROVIDER] ?: "all"
        }
        .distinctUntilChanged()

    suspend fun setSelectedStreamingProviderId(providerId: String) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SELECTED_STREAMING_PROVIDER] = providerId.trim().lowercase().ifEmpty { "all" }
        }
        scheduleSettingsSync()
    }

    val longPressStyle: Flow<LongPressSheetStyle> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            LongPressSheetStyle.fromId(preferences[PreferencesKeys.LONG_PRESS_STYLE])
        }
        .distinctUntilChanged()

    suspend fun setLongPressStyle(style: LongPressSheetStyle) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.LONG_PRESS_STYLE] = style.id
        }
        scheduleSettingsSync()
    }

    val mediaReactions: Flow<Map<String, String>> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            val raw = preferences[PreferencesKeys.MEDIA_REACTIONS] ?: ""
            if (raw.isBlank()) {
                emptyMap()
            } else {
                raw.split(";").mapNotNull { entry ->
                    val parts = entry.split("=")
                    if (parts.size == 2 && parts[0].isNotBlank()) parts[0] to parts[1] else null
                }.toMap()
            }
        }
        .distinctUntilChanged()

    suspend fun setMediaReaction(mediaId: String, reaction: String?) {
        context.preferencesDataStore.edit { preferences ->
            val raw = preferences[PreferencesKeys.MEDIA_REACTIONS] ?: ""
            val current = if (raw.isBlank()) {
                mutableMapOf()
            } else {
                raw.split(";").mapNotNull { entry ->
                    val parts = entry.split("=")
                    if (parts.size == 2 && parts[0].isNotBlank()) parts[0] to parts[1] else null
                }.toMap().toMutableMap()
            }
            if (reaction != null && reaction != "none") {
                current[mediaId] = reaction
            } else {
                current.remove(mediaId)
            }
            preferences[PreferencesKeys.MEDIA_REACTIONS] = current.entries.joinToString(";") { "${it.key}=${it.value}" }
        }
        com.netvio.data.sync.supabase.SupabaseSyncManager.getInstance(context).scheduleSync()
    }

    /**
     * Saved Catalog Manager preferences, keyed by [CatalogPreference.catalogKey].
     * Stored as one JSON array string so the whole order/visibility map is
     * written atomically. A blank or malformed value reads as no preferences.
     */
    val catalogPreferences: Flow<Map<String, CatalogPreference>> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            parseCatalogPreferences(preferences[PreferencesKeys.CATALOG_PREFERENCES] ?: "")
        }
        .distinctUntilChanged()

    suspend fun getCatalogPreferences(): Map<String, CatalogPreference> =
        catalogPreferences.first()

    suspend fun saveCatalogPreferences(preferences: Map<String, CatalogPreference>) {
        context.preferencesDataStore.edit { prefs ->
            prefs[PreferencesKeys.CATALOG_PREFERENCES] = encodeCatalogPreferences(preferences)
        }
        com.netvio.data.sync.supabase.SupabaseSyncManager.getInstance(context).scheduleSync()
    }

    /**
     * Deletes the saved Catalog Manager preferences (order, visibility,
     * rename) for one Stremio addon's catalogs, identified by the addon's
     * manifest id. Stremio catalog keys are
     * "<manifestId>:<type>:<catalogId>", so the "<manifestId>:" prefix
     * matches exactly that addon's catalogs and nothing else.
     *
     * Call this ONLY at a real removal point (addon removed by the user,
     * removed by a cloud-sync deletion, or dropped by a backup restore).
     * A failed manifest refresh never removes the addon from the installed
     * list, so it can never trigger this cleanup — that is what keeps the
     * 1ba2837 fix intact: transient failures keep the user's preferences.
     * If the manifest id is unknown (manifest never loaded), nothing is
     * deleted; keeping possibly-stale preferences is safer than deleting
     * preferences for an addon that may still be installed.
     */
    suspend fun removeCatalogPreferencesForManifestId(manifestId: String) {
        if (manifestId.isBlank()) return
        val prefix = "$manifestId:"
        val current = getCatalogPreferences()
        val pruned = current.filterKeys { !it.startsWith(prefix) }
        if (pruned.keys != current.keys) {
            saveCatalogPreferences(pruned)
        }
    }

    val reduceMotion: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            val value = preferences[PreferencesKeys.REDUCE_MOTION] ?: false
            cacheReduceMotionSync(context, value)
            value
        }
        .distinctUntilChanged()

    suspend fun setReduceMotion(enabled: Boolean) {
        cacheReduceMotionSync(context, enabled)
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.REDUCE_MOTION] = enabled
        }
        scheduleSettingsSync()
    }

    val hapticFeedbackEnabled: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.HAPTIC_FEEDBACK_ENABLED] ?: true
        }
        .distinctUntilChanged()

    suspend fun setHapticFeedbackEnabled(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.HAPTIC_FEEDBACK_ENABLED] = enabled
        }
        scheduleSettingsSync()
    }

    val hiddenDefaultAvatarIds: Flow<Set<String>> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.HIDDEN_DEFAULT_AVATAR_IDS] ?: emptySet()
        }
        .distinctUntilChanged()

    suspend fun setDefaultAvatarHidden(avatarId: String, hidden: Boolean) {
        val clean = avatarId.trim()
        if (clean.isBlank()) return
        context.preferencesDataStore.edit { preferences ->
            val current = preferences[PreferencesKeys.HIDDEN_DEFAULT_AVATAR_IDS] ?: emptySet()
            preferences[PreferencesKeys.HIDDEN_DEFAULT_AVATAR_IDS] = if (hidden) current + clean else current - clean
        }
        com.netvio.data.sync.supabase.SupabaseSyncManager.getInstance(context).scheduleSync()
    }

    suspend fun resetHiddenDefaultAvatars() {
        context.preferencesDataStore.edit { preferences ->
            preferences.remove(PreferencesKeys.HIDDEN_DEFAULT_AVATAR_IDS)
        }
        com.netvio.data.sync.supabase.SupabaseSyncManager.getInstance(context).scheduleSync()
    }

    val uiBlurEnabled: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            resolveUiBlurEnabledPreference(
                storedBlurEnabled = preferences[PreferencesKeys.UI_BLUR_ENABLED],
                migratedToV170Default = preferences[PreferencesKeys.LIQUID_GLASS_DEFAULT_V170_MIGRATED] == true
            )
        }
        .distinctUntilChanged()

    suspend fun setUiBlurEnabled(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.UI_BLUR_ENABLED] = enabled
            preferences[PreferencesKeys.LIQUID_GLASS_DEFAULT_V170_MIGRATED] = true
        }
        scheduleSettingsSync()
    }

    val glassStyle: Flow<GlassStyle> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            resolveGlassStylePreference(
                storedStyleId = preferences[PreferencesKeys.GLASS_STYLE],
                migratedToV170Default = preferences[PreferencesKeys.LIQUID_GLASS_DEFAULT_V170_MIGRATED] == true
            )
        }
        .distinctUntilChanged()

    suspend fun setGlassStyle(style: GlassStyle) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.GLASS_STYLE] = style.id
            preferences[PreferencesKeys.LIQUID_GLASS_DEFAULT_V170_MIGRATED] = true
        }
        scheduleSettingsSync()
    }

    val settingsAmbienceSource: Flow<SettingsAmbienceSource> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            SettingsAmbienceSource.fromId(preferences[PreferencesKeys.SETTINGS_AMBIENCE_SOURCE])
        }
        .distinctUntilChanged()

    suspend fun setSettingsAmbienceSource(source: SettingsAmbienceSource) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SETTINGS_AMBIENCE_SOURCE] = source.id
        }
        scheduleSettingsSync()
    }

    val glassPerformanceMode: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.GLASS_PERFORMANCE_MODE] ?: false
        }
        .distinctUntilChanged()

    suspend fun setGlassPerformanceMode(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.GLASS_PERFORMANCE_MODE] = enabled
        }
    }

    val progressiveTopBlur: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.PROGRESSIVE_TOP_BLUR] ?: false
        }
        .distinctUntilChanged()

    suspend fun setProgressiveTopBlur(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.PROGRESSIVE_TOP_BLUR] = enabled
        }
    }

    val preferredRefreshRateHz: Flow<Int> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            (preferences[PreferencesKeys.PREFERRED_REFRESH_RATE_HZ] ?: 0).coerceAtLeast(0)
        }
        .distinctUntilChanged()

    suspend fun setPreferredRefreshRateHz(hz: Int) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.PREFERRED_REFRESH_RATE_HZ] = hz.coerceAtLeast(0)
        }
    }

    @Volatile
    var cachedMediaDetailsLayoutStyle: MediaDetailsLayoutStyle = MediaDetailsLayoutStyle.MONOGRAPH
        private set

    val mediaDetailsLayoutStyle: Flow<MediaDetailsLayoutStyle> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            MediaDetailsLayoutStyle.fromId(preferences[PreferencesKeys.MEDIA_DETAILS_LAYOUT_STYLE]).also {
                cachedMediaDetailsLayoutStyle = it
            }
        }
        .distinctUntilChanged()

    suspend fun setMediaDetailsLayoutStyle(style: MediaDetailsLayoutStyle) {
        cachedMediaDetailsLayoutStyle = style
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.MEDIA_DETAILS_LAYOUT_STYLE] = style.id
        }
    }

    @Volatile
    var cachedEpisodeLayoutStyle: EpisodeLayoutStyle = EpisodeLayoutStyle.HORIZONTAL
        private set

    val episodeLayoutStyle: Flow<EpisodeLayoutStyle> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            EpisodeLayoutStyle.fromId(preferences[PreferencesKeys.EPISODE_LAYOUT_STYLE]).also {
                cachedEpisodeLayoutStyle = it
            }
        }

    suspend fun setEpisodeLayoutStyle(style: EpisodeLayoutStyle) {
        cachedEpisodeLayoutStyle = style
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.EPISODE_LAYOUT_STYLE] = style.id
        }
    }

    val streamBadgesEnabled: Flow<Boolean> = safeData
        .map { it[PreferencesKeys.STREAM_BADGES_ENABLED] ?: true }
        .distinctUntilChanged()

    suspend fun setStreamBadgesEnabled(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.STREAM_BADGES_ENABLED] = enabled
        }
    }

    val streamBadgeUrls: Flow<List<String>> = safeData
        .map { prefs ->
            val raw = prefs[PreferencesKeys.STREAM_BADGE_URLS_JSON].orEmpty().trim()
            if (raw.isBlank()) {
                emptyList()
            } else {
                raw.lines().map { it.trim() }.filter { it.isNotBlank() }.distinct()
            }
        }
        .distinctUntilChanged()

    suspend fun setStreamBadgeUrls(urls: List<String>) {
        val clean = urls.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.STREAM_BADGE_URLS_JSON] = clean.joinToString("\n")
        }
    }

    /**
     * One-time upgrade migration for v1.7.0: sets [GlassStyle.LIQUID] and [uiBlurEnabled] = true
     * as the active appearance defaults even for existing users upgrading from <= 1.6.0 whose
     * DataStore previously stored "frosted" or blur disabled. Subsequent user changes are preserved.
     */
    suspend fun ensureLiquidGlassDefaultV170(): Boolean {
        var didMigrate = false
        context.preferencesDataStore.edit { preferences ->
            if (preferences[PreferencesKeys.LIQUID_GLASS_DEFAULT_V170_MIGRATED] != true) {
                preferences[PreferencesKeys.GLASS_STYLE] = GlassStyle.LIQUID.id
                preferences[PreferencesKeys.UI_BLUR_ENABLED] = true
                preferences[PreferencesKeys.LIQUID_GLASS_DEFAULT_V170_MIGRATED] = true
                didMigrate = true
            }
        }
        return didMigrate
    }

    val favoriteMediaIds: Flow<Set<String>> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            val raw = preferences[PreferencesKeys.FAVORITE_MEDIA_IDS] ?: ""
            if (raw.isBlank()) emptySet() else raw.split(",").filter { it.isNotBlank() }.toSet()
        }
        .distinctUntilChanged()

    suspend fun toggleFavorite(mediaId: String) {
        context.preferencesDataStore.edit { preferences ->
            val raw = preferences[PreferencesKeys.FAVORITE_MEDIA_IDS] ?: ""
            val current = if (raw.isBlank()) emptySet() else raw.split(",").filter { it.isNotBlank() }.toSet()
            val updated = if (mediaId in current) current - mediaId else current + mediaId
            preferences[PreferencesKeys.FAVORITE_MEDIA_IDS] = updated.joinToString(",")
        }
        com.netvio.data.sync.supabase.SupabaseSyncManager.getInstance(context).scheduleSync()
    }

    suspend fun setFavorite(mediaId: String, isFavorite: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            val raw = preferences[PreferencesKeys.FAVORITE_MEDIA_IDS] ?: ""
            val current = if (raw.isBlank()) emptySet() else raw.split(",").filter { it.isNotBlank() }.toSet()
            val updated = if (isFavorite) current + mediaId else current - mediaId
            preferences[PreferencesKeys.FAVORITE_MEDIA_IDS] = updated.joinToString(",")
        }
        com.netvio.data.sync.supabase.SupabaseSyncManager.getInstance(context).scheduleSync()
    }

    suspend fun setFavoritesBatch(mediaIds: Collection<String>, isFavorite: Boolean) {
        if (mediaIds.isEmpty()) return
        context.preferencesDataStore.edit { preferences ->
            val raw = preferences[PreferencesKeys.FAVORITE_MEDIA_IDS] ?: ""
            val current = if (raw.isBlank()) emptySet() else raw.split(",").filter { it.isNotBlank() }.toSet()
            val updated = if (isFavorite) current + mediaIds else current - mediaIds
            preferences[PreferencesKeys.FAVORITE_MEDIA_IDS] = updated.joinToString(",")
        }
        com.netvio.data.sync.supabase.SupabaseSyncManager.getInstance(context).scheduleSync()
    }

    val playbackBufferSizeMb: Flow<Int> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.PLAYBACK_BUFFER_SIZE_MB] ?: 50
        }
        .distinctUntilChanged()

    suspend fun setPlaybackBufferSizeMb(sizeMb: Int) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.PLAYBACK_BUFFER_SIZE_MB] = sizeMb
        }
    }

    val hardwareAccelerationEnabled: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.HARDWARE_ACCELERATION_ENABLED] ?: true
        }
        .distinctUntilChanged()

    suspend fun setHardwareAccelerationEnabled(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.HARDWARE_ACCELERATION_ENABLED] = enabled
            preferences[PreferencesKeys.PLAYER_DECODER_MODE] = if (enabled) "AUTO" else "SOFTWARE"
        }
        scheduleSettingsSync()
    }

    val playerDecoderMode: Flow<String> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            val explicit = preferences[PreferencesKeys.PLAYER_DECODER_MODE]
            val hwEnabled = preferences[PreferencesKeys.HARDWARE_ACCELERATION_ENABLED] ?: true
            com.netvio.ui.player.VideoDecoderMode.fromPreference(explicit, hwEnabled).prefValue
        }
        .distinctUntilChanged()

    suspend fun setPlayerDecoderMode(mode: String) {
        val normalized = com.netvio.ui.player.VideoDecoderMode.fromPreference(mode).prefValue
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.PLAYER_DECODER_MODE] = normalized
            preferences[PreferencesKeys.HARDWARE_ACCELERATION_ENABLED] = normalized != "SOFTWARE"
        }
    }

    // Choose Stream results configuration. Defaults reproduce the
    // original hardcoded best-match rule exactly (see BestMatchConfig).
    // Quality reuses the existing "Default stream quality" preference.
    val bestMatchMaxSize: Flow<BestMatchMaxSize> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            BestMatchMaxSize.fromPreference(preferences[PreferencesKeys.BEST_MATCH_MAX_SIZE])
        }
        .distinctUntilChanged()

    suspend fun setBestMatchMaxSize(maxSize: BestMatchMaxSize) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.BEST_MATCH_MAX_SIZE] = maxSize.prefValue
        }
    }

    val bestMatchSourceType: Flow<BestMatchSourceType> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            BestMatchSourceType.fromPreference(preferences[PreferencesKeys.BEST_MATCH_SOURCE_TYPE])
        }
        .distinctUntilChanged()

    suspend fun setBestMatchSourceType(sourceType: BestMatchSourceType) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.BEST_MATCH_SOURCE_TYPE] = sourceType.prefValue
        }
    }

    val bestMatchPick: Flow<BestMatchPick> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            BestMatchPick.fromPreference(preferences[PreferencesKeys.BEST_MATCH_PICK])
        }
        .distinctUntilChanged()

    suspend fun setBestMatchPick(pick: BestMatchPick) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.BEST_MATCH_PICK] = pick.prefValue
        }
    }

    /** Combined stream-results configuration for Choose Stream ranking. */
    val bestMatchConfig: Flow<BestMatchConfig> = combine(
        defaultQuality,
        bestMatchMaxSize,
        bestMatchSourceType,
        bestMatchPick
    ) { quality, maxSize, sourceType, pick ->
        BestMatchConfig(
            qualityHeight = qualityPreferenceHeight(quality),
            maxSize = maxSize,
            sourceType = sourceType,
            pick = pick
        )
    }.distinctUntilChanged()

    val audioDecoderMode: Flow<String> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            com.netvio.ui.player.AudioDecoderMode.fromPreference(
                preferences[PreferencesKeys.AUDIO_DECODER_MODE]
            ).prefValue
        }
        .distinctUntilChanged()

    suspend fun setAudioDecoderMode(mode: String) {
        val normalized = com.netvio.ui.player.AudioDecoderMode.fromPreference(mode).prefValue
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.AUDIO_DECODER_MODE] = normalized
        }
        scheduleSettingsSync()
    }

    val preferredAudioLanguage: Flow<String> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.PREFERRED_AUDIO_LANGUAGE]?.takeIf { it.isNotBlank() } ?: "en"
        }
        .distinctUntilChanged()

    suspend fun setPreferredAudioLanguage(code: String) {
        val normalized = code.trim().lowercase().ifBlank { "en" }
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.PREFERRED_AUDIO_LANGUAGE] = normalized
        }
        scheduleSettingsSync()
    }

    val preferredSubtitleLanguage: Flow<String> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.PREFERRED_SUBTITLE_LANGUAGE]?.takeIf { it.isNotBlank() } ?: "en"
        }
        .distinctUntilChanged()

    suspend fun setPreferredSubtitleLanguage(code: String) {
        val normalized = code.trim().lowercase().ifBlank { "en" }
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.PREFERRED_SUBTITLE_LANGUAGE] = normalized
        }
        scheduleSettingsSync()
    }

    val libraryLastTab: Flow<Int> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.LIBRARY_LAST_TAB] ?: 1
        }
        .distinctUntilChanged()

    suspend fun setLibraryLastTab(tabIndex: Int) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.LIBRARY_LAST_TAB] = tabIndex.coerceIn(0, 2)
        }
    }

    val libraryOfflineOnly: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.LIBRARY_OFFLINE_ONLY] ?: false
        }
        .distinctUntilChanged()

    suspend fun setLibraryOfflineOnly(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.LIBRARY_OFFLINE_ONLY] = enabled
        }
    }

    val amoledMode: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.AMOLED_MODE] ?: true
        }
        .distinctUntilChanged()

    suspend fun setAmoledMode(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.AMOLED_MODE] = enabled
        }
        scheduleSettingsSync()
    }

    val appLanguageTag: Flow<String> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            val raw = preferences[PreferencesKeys.APP_LANGUAGE_TAG]
                ?: AppLocaleManager.readSavedTagSync(context)
            AppLanguage.fromTag(raw).tag
        }
        .distinctUntilChanged()

    suspend fun setAppLanguageTag(tag: String) {
        val clean = AppLanguage.fromTag(tag).tag
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.APP_LANGUAGE_TAG] = clean
        }
        AppLocaleManager.saveTagSync(context, clean)
        com.netvio.core.addons.CatalogMetadataMediator.updateLocaleAndRegion(
            appLanguageTag = clean
        )
        scheduleSettingsSync()
    }

    val typographyState: Flow<TypographyPreferencesState> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            val sync = AppFontManager.readSyncState(context)
            TypographyPreferencesState(
                selectedFontId = preferences[PreferencesKeys.APP_FONT_ID] ?: sync.selectedFontId,
                useCondensedMetadata = preferences[PreferencesKeys.USE_CONDENSED_METADATA] ?: sync.useCondensedMetadata,
                textScale = AppTextScale.fromId(preferences[PreferencesKeys.APP_TEXT_SCALE] ?: sync.textScale.id),
                customFontScope = CustomFontScope.fromId(preferences[PreferencesKeys.CUSTOM_FONT_SCOPE] ?: sync.customFontScope.id),
                customFonts = AppFontManager.decodeRecords(preferences[PreferencesKeys.CUSTOM_FONTS_JSON] ?: AppFontManager.encodeRecords(sync.customFonts)),
                displayNormalizeEnabled = preferences[PreferencesKeys.DISPLAY_NORMALIZE_ENABLED] ?: sync.displayNormalizeEnabled
            )
        }
        .distinctUntilChanged()

    suspend fun setTypographyState(state: TypographyPreferencesState) {
        AppFontManager.saveSyncState(context, state)
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.APP_FONT_ID] = state.selectedFontId
            preferences[PreferencesKeys.USE_CONDENSED_METADATA] = state.useCondensedMetadata
            preferences[PreferencesKeys.APP_TEXT_SCALE] = state.textScale.id
            preferences[PreferencesKeys.CUSTOM_FONT_SCOPE] = state.customFontScope.id
            preferences[PreferencesKeys.CUSTOM_FONTS_JSON] = AppFontManager.encodeRecords(state.customFonts)
            preferences[PreferencesKeys.DISPLAY_NORMALIZE_ENABLED] = state.displayNormalizeEnabled
        }
        AppFontManager.resolveAndApplyTypography(context, state)
    }

    suspend fun updateTypographyState(
        transform: (TypographyPreferencesState) -> TypographyPreferencesState
    ): TypographyPreferencesState {
        var resolved: TypographyPreferencesState? = null
        context.preferencesDataStore.edit { preferences ->
            val sync = AppFontManager.readSyncState(context)
            val current = TypographyPreferencesState(
                selectedFontId = preferences[PreferencesKeys.APP_FONT_ID] ?: sync.selectedFontId,
                useCondensedMetadata = preferences[PreferencesKeys.USE_CONDENSED_METADATA] ?: sync.useCondensedMetadata,
                textScale = AppTextScale.fromId(preferences[PreferencesKeys.APP_TEXT_SCALE] ?: sync.textScale.id),
                customFontScope = CustomFontScope.fromId(preferences[PreferencesKeys.CUSTOM_FONT_SCOPE] ?: sync.customFontScope.id),
                customFonts = AppFontManager.decodeRecords(
                    preferences[PreferencesKeys.CUSTOM_FONTS_JSON] ?: AppFontManager.encodeRecords(sync.customFonts)
                ),
                displayNormalizeEnabled = preferences[PreferencesKeys.DISPLAY_NORMALIZE_ENABLED] ?: sync.displayNormalizeEnabled
            )
            val next = transform(current)
            preferences[PreferencesKeys.APP_FONT_ID] = next.selectedFontId
            preferences[PreferencesKeys.USE_CONDENSED_METADATA] = next.useCondensedMetadata
            preferences[PreferencesKeys.APP_TEXT_SCALE] = next.textScale.id
            preferences[PreferencesKeys.CUSTOM_FONT_SCOPE] = next.customFontScope.id
            preferences[PreferencesKeys.CUSTOM_FONTS_JSON] = AppFontManager.encodeRecords(next.customFonts)
            preferences[PreferencesKeys.DISPLAY_NORMALIZE_ENABLED] = next.displayNormalizeEnabled
            resolved = next
        }
        val finalState = resolved ?: AppFontManager.readSyncState(context)
        AppFontManager.saveSyncState(context, finalState)
        AppFontManager.resolveAndApplyTypography(context, finalState)
        return finalState
    }

    val smartFailoverEnabled: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SMART_FAILOVER_ENABLED] ?: false
        }
        .distinctUntilChanged()

    suspend fun setSmartFailoverEnabled(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SMART_FAILOVER_ENABLED] = enabled
        }
        scheduleSettingsSync()
    }

    /** Keep audio playing when the app goes to background (default off). */
    val backgroundAudioEnabled: Flow<Boolean> = safeData
        .map { it[PreferencesKeys.BACKGROUND_AUDIO_ENABLED] ?: false }
        .distinctUntilChanged()

    suspend fun setBackgroundAudioEnabled(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.BACKGROUND_AUDIO_ENABLED] = enabled
        }
    }

    val playerPlaybackSpeed: Flow<Float> = safeData
        .map { (it[PreferencesKeys.PLAYER_PLAYBACK_SPEED] ?: 1.0f).coerceIn(0.25f, 3.0f) }
        .distinctUntilChanged()

    suspend fun setPlayerPlaybackSpeed(speed: Float) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.PLAYER_PLAYBACK_SPEED] =
                speed.coerceIn(0.25f, 3.0f)
        }
    }

    val playerDialogueBoostLevel: Flow<Int> = safeData
        .map { (it[PreferencesKeys.PLAYER_DIALOGUE_BOOST_LEVEL] ?: 0).coerceIn(0, 3) }
        .distinctUntilChanged()

    suspend fun setPlayerDialogueBoostLevel(level: Int) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.PLAYER_DIALOGUE_BOOST_LEVEL] =
                level.coerceIn(0, 3)
        }
    }

    val playerNightModeDrc: Flow<Boolean> = safeData
        .map { it[PreferencesKeys.PLAYER_NIGHT_MODE_DRC] ?: false }
        .distinctUntilChanged()

    suspend fun setPlayerNightModeDrc(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.PLAYER_NIGHT_MODE_DRC] = enabled
        }
    }

    // Manual audio track language picked in the player;
    // empty means no manual pick (preferred/default rules
    // apply). A manual pick wins over the preferred-audio
    // setting until the user picks Auto again.
    val playerManualAudioLanguage: Flow<String> = safeData
        .map { it[PreferencesKeys.PLAYER_MANUAL_AUDIO_LANGUAGE]?.trim()?.lowercase().orEmpty() }
        .distinctUntilChanged()

    suspend fun setPlayerManualAudioLanguage(code: String) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.PLAYER_MANUAL_AUDIO_LANGUAGE] =
                code.trim().lowercase()
        }
    }

    val audioPassthroughEnabled: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.AUDIO_PASSTHROUGH_ENABLED] ?: false
        }
        .distinctUntilChanged()

    suspend fun setAudioPassthroughEnabled(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.AUDIO_PASSTHROUGH_ENABLED] = enabled
        }
        scheduleSettingsSync()
    }

    val supabaseSession: Flow<SupabaseSession?> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            val token = preferences[PreferencesKeys.SUPABASE_ACCESS_TOKEN]
            val refresh = preferences[PreferencesKeys.SUPABASE_REFRESH_TOKEN]
            val userId = preferences[PreferencesKeys.SUPABASE_USER_ID]
            if (token != null && refresh != null && userId != null) {
                SupabaseSession(
                    accessToken = token,
                    refreshToken = refresh,
                    expiresIn = preferences.getLongSafe(PreferencesKeys.SUPABASE_EXPIRES_IN, 3600L),
                    expiresAtMs = preferences.getLongSafe(PreferencesKeys.SUPABASE_EXPIRES_AT, System.currentTimeMillis() + 3600_000L),
                    userId = userId,
                    email = preferences[PreferencesKeys.SUPABASE_USER_EMAIL],
                    displayName = preferences[PreferencesKeys.SUPABASE_USER_DISPLAY_NAME],
                    avatarUrl = preferences[PreferencesKeys.SUPABASE_USER_AVATAR]
                )
            } else null
        }
        .distinctUntilChanged()

    suspend fun setSupabaseSession(session: SupabaseSession?) {
        context.preferencesDataStore.edit { preferences ->
            if (session != null) {
                preferences[PreferencesKeys.SUPABASE_ACCESS_TOKEN] = session.accessToken
                preferences[PreferencesKeys.SUPABASE_REFRESH_TOKEN] = session.refreshToken
                preferences[PreferencesKeys.SUPABASE_EXPIRES_IN] = session.expiresIn
                preferences[PreferencesKeys.SUPABASE_EXPIRES_AT] = session.expiresAtMs
                preferences[PreferencesKeys.SUPABASE_USER_ID] = session.userId
                val email = session.email
                if (email != null) preferences[PreferencesKeys.SUPABASE_USER_EMAIL] = email else preferences.remove(PreferencesKeys.SUPABASE_USER_EMAIL)
                val displayName = session.displayName
                if (displayName != null) preferences[PreferencesKeys.SUPABASE_USER_DISPLAY_NAME] = displayName else preferences.remove(PreferencesKeys.SUPABASE_USER_DISPLAY_NAME)
                val avatarUrl = session.avatarUrl
                if (avatarUrl != null) preferences[PreferencesKeys.SUPABASE_USER_AVATAR] = avatarUrl else preferences.remove(PreferencesKeys.SUPABASE_USER_AVATAR)
                preferences[PreferencesKeys.SUPABASE_LAST_SYNCED_USER_ID] = session.userId
            } else {
                preferences.remove(PreferencesKeys.SUPABASE_ACCESS_TOKEN)
                preferences.remove(PreferencesKeys.SUPABASE_REFRESH_TOKEN)
                preferences.remove(PreferencesKeys.SUPABASE_EXPIRES_IN)
                preferences.remove(PreferencesKeys.SUPABASE_EXPIRES_AT)
                preferences.remove(PreferencesKeys.SUPABASE_USER_ID)
                preferences.remove(PreferencesKeys.SUPABASE_USER_EMAIL)
                preferences.remove(PreferencesKeys.SUPABASE_USER_DISPLAY_NAME)
                preferences.remove(PreferencesKeys.SUPABASE_USER_AVATAR)
            }
        }
    }

    suspend fun clearSupabaseSession() {
        setSupabaseSession(null)
        clearSupabaseSyncCache()
    }

    val supabaseLastPullTimestamp: Flow<Long> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences.getLongSafe(PreferencesKeys.SUPABASE_LAST_PULL_TIMESTAMP, 0L)
        }
        .distinctUntilChanged()

    suspend fun setSupabaseLastPullTimestamp(timestamp: Long) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUPABASE_LAST_PULL_TIMESTAMP] = timestamp
        }
    }

    val supabaseHashProfiles: Flow<String?> = context.preferencesDataStore.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { it[PreferencesKeys.SUPABASE_HASH_PROFILES] }
        .distinctUntilChanged()

    suspend fun setSupabaseHashProfiles(hash: String?) {
        context.preferencesDataStore.edit { prefs ->
            if (hash != null) prefs[PreferencesKeys.SUPABASE_HASH_PROFILES] = hash
            else prefs.remove(PreferencesKeys.SUPABASE_HASH_PROFILES)
        }
    }

    val supabaseHashSettings: Flow<String?> = context.preferencesDataStore.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { it[PreferencesKeys.SUPABASE_HASH_SETTINGS] }
        .distinctUntilChanged()

    suspend fun setSupabaseHashSettings(hash: String?) {
        context.preferencesDataStore.edit { prefs ->
            if (hash != null) prefs[PreferencesKeys.SUPABASE_HASH_SETTINGS] = hash
            else prefs.remove(PreferencesKeys.SUPABASE_HASH_SETTINGS)
        }
    }

    val supabaseHashAddons: Flow<String?> = context.preferencesDataStore.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { it[PreferencesKeys.SUPABASE_HASH_ADDONS] }
        .distinctUntilChanged()

    suspend fun setSupabaseHashAddons(hash: String?) {
        context.preferencesDataStore.edit { prefs ->
            if (hash != null) prefs[PreferencesKeys.SUPABASE_HASH_ADDONS] = hash
            else prefs.remove(PreferencesKeys.SUPABASE_HASH_ADDONS)
        }
    }

    val supabaseHashPlaylists: Flow<String?> = context.preferencesDataStore.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { it[PreferencesKeys.SUPABASE_HASH_PLAYLISTS] }
        .distinctUntilChanged()

    suspend fun setSupabaseHashPlaylists(hash: String?) {
        context.preferencesDataStore.edit { prefs ->
            if (hash != null) prefs[PreferencesKeys.SUPABASE_HASH_PLAYLISTS] = hash
            else prefs.remove(PreferencesKeys.SUPABASE_HASH_PLAYLISTS)
        }
    }

    private fun scheduleSettingsSync(delayMs: Long = 4_000L) {
        runCatching {
            com.netvio.data.sync.supabase.SupabaseSyncManager.getInstance(context).scheduleSync(delayMs)
        }
    }

    val supabaseLastSyncedSettingsMap: Flow<Map<String, String>?> = context.preferencesDataStore.data
        .catch { if (it is IOException) emit(emptyPreferences()) else throw it }
        .map { prefs ->
            val raw = prefs[PreferencesKeys.SUPABASE_LAST_SYNCED_SETTINGS_JSON]
            if (raw.isNullOrBlank()) null
            else runCatching {
                kotlinx.serialization.json.Json.decodeFromString<Map<String, String>>(raw)
            }.getOrNull()
        }

    suspend fun setSupabaseLastSyncedSettingsMap(settings: Map<String, String>?) {
        context.preferencesDataStore.edit { prefs ->
            if (settings != null) {
                prefs[PreferencesKeys.SUPABASE_LAST_SYNCED_SETTINGS_JSON] =
                    kotlinx.serialization.json.JsonObject(
                        settings.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) }
                    ).toString()
            } else {
                prefs.remove(PreferencesKeys.SUPABASE_LAST_SYNCED_SETTINGS_JSON)
            }
        }
    }

    suspend fun clearSupabaseSyncCache() {
        context.preferencesDataStore.edit { prefs ->
            prefs.remove(PreferencesKeys.SUPABASE_LAST_PULL_TIMESTAMP)
            prefs.remove(PreferencesKeys.SUPABASE_HASH_PROFILES)
            prefs.remove(PreferencesKeys.SUPABASE_HASH_SETTINGS)
            prefs.remove(PreferencesKeys.SUPABASE_HASH_ADDONS)
            prefs.remove(PreferencesKeys.SUPABASE_HASH_PLAYLISTS)
            prefs.remove(PreferencesKeys.SUPABASE_LAST_SYNCED_SETTINGS_JSON)
        }
    }

    val supabaseLastSyncTimestamp: Flow<Long> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences.getLongSafe(PreferencesKeys.SUPABASE_LAST_SYNC_TIMESTAMP, 0L)
        }
        .distinctUntilChanged()

    suspend fun setSupabaseLastSyncTimestamp(timestamp: Long) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUPABASE_LAST_SYNC_TIMESTAMP] = timestamp
        }
    }

    val supabaseCloudSyncEnabled: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SUPABASE_CLOUD_SYNC_ENABLED] ?: true
        }
        .distinctUntilChanged()

    suspend fun setSupabaseCloudSyncEnabled(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUPABASE_CLOUD_SYNC_ENABLED] = enabled
        }
    }

    val supabaseLastSyncedUserId: Flow<String?> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SUPABASE_LAST_SYNCED_USER_ID]
        }
        .distinctUntilChanged()

    suspend fun setSupabaseLastSyncedUserId(userId: String?) {
        context.preferencesDataStore.edit { preferences ->
            if (userId != null) preferences[PreferencesKeys.SUPABASE_LAST_SYNCED_USER_ID] = userId else preferences.remove(PreferencesKeys.SUPABASE_LAST_SYNCED_USER_ID)
        }
    }

    val supabasePlaybackWatermark: Flow<String?> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SUPABASE_PLAYBACK_WATERMARK]
        }
        .distinctUntilChanged()

    suspend fun setSupabasePlaybackWatermark(watermark: String?) {
        context.preferencesDataStore.edit { preferences ->
            if (watermark != null) preferences[PreferencesKeys.SUPABASE_PLAYBACK_WATERMARK] = watermark else preferences.remove(PreferencesKeys.SUPABASE_PLAYBACK_WATERMARK)
        }
    }

    val supabaseWatchlistWatermark: Flow<String?> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SUPABASE_WATCHLIST_WATERMARK]
        }
        .distinctUntilChanged()

    suspend fun setSupabaseWatchlistWatermark(watermark: String?) {
        context.preferencesDataStore.edit { preferences ->
            if (watermark != null) preferences[PreferencesKeys.SUPABASE_WATCHLIST_WATERMARK] = watermark else preferences.remove(PreferencesKeys.SUPABASE_WATCHLIST_WATERMARK)
        }
    }

    val supabasePlaylistsWatermark: Flow<String?> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SUPABASE_PLAYLISTS_WATERMARK]
        }
        .distinctUntilChanged()

    suspend fun setSupabasePlaylistsWatermark(watermark: String?) {
        context.preferencesDataStore.edit { preferences ->
            if (watermark != null) preferences[PreferencesKeys.SUPABASE_PLAYLISTS_WATERMARK] = watermark else preferences.remove(PreferencesKeys.SUPABASE_PLAYLISTS_WATERMARK)
        }
    }

    val supabaseSyncPlayback: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SUPABASE_SYNC_PLAYBACK] ?: true
        }
        .distinctUntilChanged()

    suspend fun setSupabaseSyncPlayback(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUPABASE_SYNC_PLAYBACK] = enabled
        }
    }

    val supabaseSyncWatchlist: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SUPABASE_SYNC_WATCHLIST] ?: true
        }
        .distinctUntilChanged()

    suspend fun setSupabaseSyncWatchlist(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUPABASE_SYNC_WATCHLIST] = enabled
        }
    }

    val supabaseSyncPlaylists: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SUPABASE_SYNC_PLAYLISTS] ?: true
        }
        .distinctUntilChanged()

    suspend fun setSupabaseSyncPlaylists(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUPABASE_SYNC_PLAYLISTS] = enabled
        }
    }

    val supabaseSyncSettings: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SUPABASE_SYNC_SETTINGS] ?: true
        }
        .distinctUntilChanged()

    suspend fun setSupabaseSyncSettings(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUPABASE_SYNC_SETTINGS] = enabled
        }
    }

    val supabaseAddonsWatermark: Flow<String?> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SUPABASE_ADDONS_WATERMARK]
        }
        .distinctUntilChanged()

    suspend fun setSupabaseAddonsWatermark(watermark: String?) {
        context.preferencesDataStore.edit { preferences ->
            if (watermark != null) preferences[PreferencesKeys.SUPABASE_ADDONS_WATERMARK] = watermark else preferences.remove(PreferencesKeys.SUPABASE_ADDONS_WATERMARK)
        }
    }

    val supabaseSyncAddons: Flow<Boolean> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SUPABASE_SYNC_ADDONS] ?: true
        }
        .distinctUntilChanged()

    suspend fun setSupabaseSyncAddons(enabled: Boolean) {
        context.preferencesDataStore.edit { preferences ->
            preferences[PreferencesKeys.SUPABASE_SYNC_ADDONS] = enabled
        }
    }

    val supabasePendingDeletedAddonUrls: Flow<Set<String>> = context.preferencesDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[PreferencesKeys.SUPABASE_PENDING_DELETED_ADDON_URLS] ?: emptySet()
        }
        .distinctUntilChanged()

    suspend fun addPendingDeletedAddonUrl(url: String, addonType: String? = null) {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return
        val norm = com.netvio.core.addons.AddonRepository.normalizeAddonUrl(trimmed)
        val entry = if (!addonType.isNullOrBlank()) "$addonType|$trimmed" else trimmed
        context.preferencesDataStore.edit { preferences ->
            val current = preferences[PreferencesKeys.SUPABASE_PENDING_DELETED_ADDON_URLS] ?: emptySet()
            val filtered = current.filterNot { existing ->
                val rawUrl = existing.substringAfter('|', existing).trim()
                rawUrl == trimmed || com.netvio.core.addons.AddonRepository.normalizeAddonUrl(rawUrl) == norm
            }.toSet()
            preferences[PreferencesKeys.SUPABASE_PENDING_DELETED_ADDON_URLS] = filtered + entry
        }
    }

    suspend fun removePendingDeletedAddonUrl(url: String) {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return
        val norm = com.netvio.core.addons.AddonRepository.normalizeAddonUrl(trimmed)
        context.preferencesDataStore.edit { preferences ->
            val current = preferences[PreferencesKeys.SUPABASE_PENDING_DELETED_ADDON_URLS] ?: emptySet()
            val filtered = current.filterNot { existing ->
                val rawUrl = existing.substringAfter('|', existing).trim()
                rawUrl == trimmed || com.netvio.core.addons.AddonRepository.normalizeAddonUrl(rawUrl) == norm
            }.toSet()
            preferences[PreferencesKeys.SUPABASE_PENDING_DELETED_ADDON_URLS] = filtered
        }
    }

    suspend fun clearPendingDeletedAddonUrls(urls: Set<String>) {
        if (urls.isEmpty()) return
        context.preferencesDataStore.edit { preferences ->
            val current = preferences[PreferencesKeys.SUPABASE_PENDING_DELETED_ADDON_URLS] ?: emptySet()
            preferences[PreferencesKeys.SUPABASE_PENDING_DELETED_ADDON_URLS] = current - urls
        }
    }

    suspend fun getAllSyncableSettings(): Map<String, String> {
        val prefs = safeData.first()
        val result = mutableMapOf<String, String>()
        prefs[PreferencesKeys.CARD_SCALE_MODE]?.let { result["card_scale_mode"] = it }
        prefs[PreferencesKeys.NAVBAR_STYLE]?.let { result["navbar_style"] = it }
        prefs[PreferencesKeys.TOP_10_STYLE]?.let { result["top_10_style"] = it }
        prefs[PreferencesKeys.SECTION_LABEL_STYLE]?.let { result["section_label_style"] = it }
        prefs[PreferencesKeys.LONG_PRESS_STYLE]?.let { result["long_press_style"] = it }
        prefs[PreferencesKeys.SELECTED_STREAMING_PROVIDER]?.let { result["selected_streaming_provider_id"] = it }
        prefs[PreferencesKeys.DEBRID_STREAMS_FIRST]?.let { result["debrid_streams_first"] = it.toString() }
        prefs[PreferencesKeys.SETTINGS_AMBIENCE_SOURCE]?.let { result["settings_ambience_source"] = it }
        prefs[PreferencesKeys.AMOLED_MODE]?.let { result["amoled_mode"] = it.toString() }
        val rawLang = prefs[PreferencesKeys.APP_LANGUAGE_TAG] ?: AppLocaleManager.readSavedTagSync(context)
        result["app_language_tag"] = AppLanguage.fromTag(rawLang).tag
        val migratedV170 = prefs[PreferencesKeys.LIQUID_GLASS_DEFAULT_V170_MIGRATED] == true
        val effectiveUiBlur = resolveUiBlurEnabledPreference(
            storedBlurEnabled = prefs[PreferencesKeys.UI_BLUR_ENABLED],
            migratedToV170Default = migratedV170
        )
        result["ui_blur_enabled"] = effectiveUiBlur.toString()
        val effectiveGlassStyle = resolveGlassStylePreference(
            storedStyleId = prefs[PreferencesKeys.GLASS_STYLE],
            migratedToV170Default = migratedV170
        )
        result["glass_style"] = effectiveGlassStyle.id
        result["glass_style_default_epoch"] = LIQUID_GLASS_DEFAULT_EPOCH
        prefs[PreferencesKeys.DEFAULT_QUALITY]?.let { result["default_quality"] = it }
        prefs[PreferencesKeys.AUTO_PLAY_NEXT_EPISODE]?.let { result["auto_play_next_episode"] = it.toString() }
        prefs[PreferencesKeys.SEEK_INTERVAL_SECONDS]?.let { result["seek_interval_seconds"] = it.toString() }
        prefs[PreferencesKeys.AUTO_SKIP_INTRO]?.let { result["auto_skip_intro"] = it.toString() }
        prefs[PreferencesKeys.SKIP_INTRO_DURATION_SECONDS]?.let { result["skip_intro_duration_seconds"] = it.toString() }
        prefs[PreferencesKeys.SKIP_OUTRO_DURATION_SECONDS]?.let { result["skip_outro_duration_seconds"] = it.toString() }
        prefs[PreferencesKeys.COUNTDOWN_NEXT_EPISODE_SECONDS]?.let { result["countdown_next_episode_seconds"] = it.toString() }
        prefs[PreferencesKeys.SUBTITLE_SIZE_SP]?.let { result["subtitle_size_sp"] = it.toString() }
        prefs[PreferencesKeys.SUBTITLE_COLOR]?.let { result["subtitle_color"] = it }
        prefs[PreferencesKeys.SUBTITLE_OUTLINE]?.let { result["subtitle_outline"] = it.toString() }
        prefs[PreferencesKeys.SUBTITLE_BACKGROUND_ENABLED]?.let { result["subtitle_background_enabled"] = it.toString() }
        prefs[PreferencesKeys.SUBTITLE_FONT_STYLE]?.let { result["subtitle_font_style"] = it }
        prefs[PreferencesKeys.SUBTITLE_BOLD]?.let { result["subtitle_bold"] = it.toString() }
        prefs[PreferencesKeys.SUBTITLE_EDGE_STYLE]?.let { result["subtitle_edge_style"] = it }
        prefs[PreferencesKeys.SUBTITLE_BG_STYLE]?.let { result["subtitle_bg_style"] = it }
        prefs[PreferencesKeys.SUBTITLE_BG_OPACITY]?.let { result["subtitle_bg_opacity"] = it.toString() }
        prefs[PreferencesKeys.SUBTITLE_ANIMATION_STYLE]?.let { result["subtitle_animation_style"] = it }
        prefs[PreferencesKeys.SUBTITLE_VERTICAL_POSITION]?.let { result["subtitle_vertical_position"] = it }
        prefs[PreferencesKeys.SUBTITLE_HORIZONTAL_ALIGN]?.let { result["subtitle_horizontal_align"] = it }
        prefs[PreferencesKeys.SUBTITLE_VERTICAL_OFFSET_PCT]?.let { result["subtitle_vertical_offset_pct"] = it.toString() }
        prefs[PreferencesKeys.EXTERNAL_SUBTITLES_ENABLED]?.let { result["external_subtitles_enabled"] = it.toString() }
        prefs[PreferencesKeys.HARDWARE_ACCELERATION_ENABLED]?.let { result["hardware_acceleration_enabled"] = it.toString() }
        prefs[PreferencesKeys.AUDIO_DECODER_MODE]?.let { result["audio_decoder_mode"] = it }
        prefs[PreferencesKeys.PREFERRED_AUDIO_LANGUAGE]?.let { result["preferred_audio_language"] = it }
        prefs[PreferencesKeys.PREFERRED_SUBTITLE_LANGUAGE]?.let { result["preferred_subtitle_language"] = it }
        prefs[PreferencesKeys.SMART_FAILOVER_ENABLED]?.let { result["smart_failover_enabled"] = it.toString() }
        prefs[PreferencesKeys.AUDIO_PASSTHROUGH_ENABLED]?.let { result["audio_passthrough_enabled"] = it.toString() }
        prefs[PreferencesKeys.BEST_MATCH_MAX_SIZE]?.let { result["best_match_max_size"] = it }
        prefs[PreferencesKeys.BEST_MATCH_SOURCE_TYPE]?.let { result["best_match_source_type"] = it }
        prefs[PreferencesKeys.BEST_MATCH_PICK]?.let { result["best_match_pick"] = it }
        prefs[PreferencesKeys.WIFI_ONLY_DOWNLOADS]?.let { result["wifi_only_downloads"] = it.toString() }
        prefs[PreferencesKeys.P2P_STREAMS_ENABLED]?.let { result["p2p_streams_enabled"] = it.toString() }
        prefs[PreferencesKeys.AUTO_CACHE_CLEANUP_ENABLED]?.let { result["auto_cache_cleanup_enabled"] = it.toString() }
        prefs[PreferencesKeys.MAX_CACHE_LIMIT_MB]?.let { result["max_cache_limit_mb"] = it.toString() }
        prefs[PreferencesKeys.CACHE_RETENTION_DAYS]?.let { result["cache_retention_days"] = it.toString() }
        prefs[PreferencesKeys.AUTO_CLEAR_P2P_ON_EXIT]?.let { result["auto_clear_p2p_on_exit"] = it.toString() }
        prefs[PreferencesKeys.EXTRA_CONTENT_ENABLED]?.let { result["extra_content_enabled"] = it.toString() }
        prefs[PreferencesKeys.REDUCE_MOTION]?.let { result["reduce_motion"] = it.toString() }
        prefs[PreferencesKeys.HAPTIC_FEEDBACK_ENABLED]?.let { result["haptic_feedback_enabled"] = it.toString() }
        prefs[PreferencesKeys.MEDIA_DETAILS_LAYOUT_STYLE]?.let { result["media_details_layout_style"] = it }
        prefs[PreferencesKeys.EPISODE_LAYOUT_STYLE]?.let { result["episode_layout_style"] = it }
        result["hidden_default_avatar_ids"] = (prefs[PreferencesKeys.HIDDEN_DEFAULT_AVATAR_IDS] ?: emptySet()).sorted().joinToString(",")
        result["favorite_media_ids"] = prefs[PreferencesKeys.FAVORITE_MEDIA_IDS] ?: ""
        result["media_reactions"] = prefs[PreferencesKeys.MEDIA_REACTIONS] ?: ""
        prefs[PreferencesKeys.CATALOG_PREFERENCES]?.let { raw ->
            if (raw.isNotBlank()) result["catalog_preferences"] = raw
        }
        return result
    }

    suspend fun applySyncableSettings(
        settings: Map<String, String>,
        isInitialRestore: Boolean = false
    ) {
        context.preferencesDataStore.edit { prefs ->
            settings["card_scale_mode"]?.let { prefs[PreferencesKeys.CARD_SCALE_MODE] = it }
            settings["navbar_style"]?.let { prefs[PreferencesKeys.NAVBAR_STYLE] = it }
            settings["top_10_style"]?.let { prefs[PreferencesKeys.TOP_10_STYLE] = it }
            settings["section_label_style"]?.let { prefs[PreferencesKeys.SECTION_LABEL_STYLE] = it }
            settings["long_press_style"]?.let { prefs[PreferencesKeys.LONG_PRESS_STYLE] = it }
            settings["selected_streaming_provider_id"]?.takeIf { it.isNotBlank() }?.let {
                prefs[PreferencesKeys.SELECTED_STREAMING_PROVIDER] = it.trim().lowercase()
            }
            settings["debrid_streams_first"]?.toBooleanStrictOrNull()?.let {
                prefs[PreferencesKeys.DEBRID_STREAMS_FIRST] = it
            }
            settings["settings_ambience_source"]?.let {
                prefs[PreferencesKeys.SETTINGS_AMBIENCE_SOURCE] = SettingsAmbienceSource.fromId(it).id
            }
            settings["amoled_mode"]?.toBooleanStrictOrNull()?.let { prefs[PreferencesKeys.AMOLED_MODE] = it }
            settings["app_language_tag"]?.let { rawTag ->
                val cleanTag = AppLanguage.fromTag(rawTag).tag
                prefs[PreferencesKeys.APP_LANGUAGE_TAG] = cleanTag
                AppLocaleManager.saveTagSync(context, cleanTag)
            }
            com.netvio.core.addons.CatalogMetadataMediator.updateLocaleAndRegion(
                appLanguageTag = AppLocaleManager.readSavedTagSync(context)
            )
            val resolvedSyncBlur = resolveSyncableUiBlurEnabled(
                incomingBlurEnabled = settings["ui_blur_enabled"]?.toBooleanStrictOrNull(),
                incomingEpoch = settings["glass_style_default_epoch"]
            )
            if (resolvedSyncBlur != null) {
                prefs[PreferencesKeys.UI_BLUR_ENABLED] = resolvedSyncBlur
            }
            val resolvedSyncGlass = resolveSyncableGlassStyle(
                incomingStyleId = settings["glass_style"],
                incomingEpoch = settings["glass_style_default_epoch"]
            )
            if (resolvedSyncGlass != null) {
                prefs[PreferencesKeys.GLASS_STYLE] = resolvedSyncGlass.id
                prefs[PreferencesKeys.LIQUID_GLASS_DEFAULT_V170_MIGRATED] = true
            }
            settings["default_quality"]?.let { prefs[PreferencesKeys.DEFAULT_QUALITY] = it }
            settings["auto_play_next_episode"]?.toBooleanStrictOrNull()?.let { prefs[PreferencesKeys.AUTO_PLAY_NEXT_EPISODE] = it }
            settings["seek_interval_seconds"]?.toIntOrNull()?.let { prefs[PreferencesKeys.SEEK_INTERVAL_SECONDS] = it }
            settings["auto_skip_intro"]?.toBooleanStrictOrNull()?.let { prefs[PreferencesKeys.AUTO_SKIP_INTRO] = it }
            settings["skip_intro_duration_seconds"]?.toIntOrNull()?.let { prefs[PreferencesKeys.SKIP_INTRO_DURATION_SECONDS] = it }
            settings["skip_outro_duration_seconds"]?.toIntOrNull()?.let { prefs[PreferencesKeys.SKIP_OUTRO_DURATION_SECONDS] = it }
            settings["countdown_next_episode_seconds"]?.toIntOrNull()?.let { prefs[PreferencesKeys.COUNTDOWN_NEXT_EPISODE_SECONDS] = it }
            settings["subtitle_size_sp"]?.toIntOrNull()?.let {
                prefs[PreferencesKeys.SUBTITLE_SIZE_SP] = it.coerceIn(
                    com.netvio.ui.player.subtitles.CaptionStyleConfig.MIN_FONT_SIZE_SP,
                    com.netvio.ui.player.subtitles.CaptionStyleConfig.MAX_FONT_SIZE_SP
                )
            }
            settings["subtitle_color"]?.let { prefs[PreferencesKeys.SUBTITLE_COLOR] = it.trim().uppercase() }
            settings["subtitle_outline"]?.toBooleanStrictOrNull()?.let { prefs[PreferencesKeys.SUBTITLE_OUTLINE] = it }
            settings["subtitle_background_enabled"]?.toBooleanStrictOrNull()?.let { prefs[PreferencesKeys.SUBTITLE_BACKGROUND_ENABLED] = it }
            settings["subtitle_font_style"]?.let {
                prefs[PreferencesKeys.SUBTITLE_FONT_STYLE] = com.netvio.ui.player.subtitles.CaptionFontStyle.fromId(it).id
            }
            settings["subtitle_bold"]?.toBooleanStrictOrNull()?.let { prefs[PreferencesKeys.SUBTITLE_BOLD] = it }
            settings["subtitle_edge_style"]?.let {
                val edge = com.netvio.ui.player.subtitles.CaptionEdgeStyle.fromId(it)
                prefs[PreferencesKeys.SUBTITLE_EDGE_STYLE] = edge.id
                prefs[PreferencesKeys.SUBTITLE_OUTLINE] = edge != com.netvio.ui.player.subtitles.CaptionEdgeStyle.NONE
            }
            settings["subtitle_bg_style"]?.let {
                val bg = com.netvio.ui.player.subtitles.CaptionBackgroundStyle.fromId(it)
                prefs[PreferencesKeys.SUBTITLE_BG_STYLE] = bg.id
                prefs[PreferencesKeys.SUBTITLE_BACKGROUND_ENABLED] = bg != com.netvio.ui.player.subtitles.CaptionBackgroundStyle.NONE
            }
            settings["subtitle_bg_opacity"]?.toIntOrNull()?.let {
                prefs[PreferencesKeys.SUBTITLE_BG_OPACITY] = it.coerceIn(0, 100)
            }
            settings["subtitle_animation_style"]?.let {
                prefs[PreferencesKeys.SUBTITLE_ANIMATION_STYLE] = com.netvio.ui.player.subtitles.CaptionAnimationStyle.fromId(it).id
            }
            settings["subtitle_vertical_position"]?.let {
                prefs[PreferencesKeys.SUBTITLE_VERTICAL_POSITION] = com.netvio.ui.player.subtitles.CaptionVerticalPosition.fromId(it).id
            }
            settings["subtitle_horizontal_align"]?.let {
                prefs[PreferencesKeys.SUBTITLE_HORIZONTAL_ALIGN] = com.netvio.ui.player.subtitles.CaptionHorizontalAlign.fromId(it).id
            }
            settings["subtitle_vertical_offset_pct"]?.toIntOrNull()?.let {
                prefs[PreferencesKeys.SUBTITLE_VERTICAL_OFFSET_PCT] = it.coerceIn(
                    0,
                    com.netvio.ui.player.subtitles.CaptionStyleConfig.MAX_VERTICAL_OFFSET_PERCENT
                )
            }
            settings["external_subtitles_enabled"]?.toBooleanStrictOrNull()?.let { prefs[PreferencesKeys.EXTERNAL_SUBTITLES_ENABLED] = it }
            settings["hardware_acceleration_enabled"]?.toBooleanStrictOrNull()?.let { prefs[PreferencesKeys.HARDWARE_ACCELERATION_ENABLED] = it }
            settings["audio_decoder_mode"]?.let {
                prefs[PreferencesKeys.AUDIO_DECODER_MODE] = com.netvio.ui.player.AudioDecoderMode.fromPreference(it).prefValue
            }
            settings["preferred_audio_language"]?.takeIf { it.isNotBlank() }?.let {
                prefs[PreferencesKeys.PREFERRED_AUDIO_LANGUAGE] = it.trim().lowercase()
            }
            settings["preferred_subtitle_language"]?.takeIf { it.isNotBlank() }?.let {
                prefs[PreferencesKeys.PREFERRED_SUBTITLE_LANGUAGE] = it.trim().lowercase()
            }
            settings["smart_failover_enabled"]?.toBooleanStrictOrNull()?.let { prefs[PreferencesKeys.SMART_FAILOVER_ENABLED] = it }
            settings["audio_passthrough_enabled"]?.toBooleanStrictOrNull()?.let { prefs[PreferencesKeys.AUDIO_PASSTHROUGH_ENABLED] = it }
            settings["best_match_max_size"]?.let {
                prefs[PreferencesKeys.BEST_MATCH_MAX_SIZE] = BestMatchMaxSize.fromPreference(it).prefValue
            }
            settings["best_match_source_type"]?.let {
                prefs[PreferencesKeys.BEST_MATCH_SOURCE_TYPE] = BestMatchSourceType.fromPreference(it).prefValue
            }
            settings["best_match_pick"]?.let {
                prefs[PreferencesKeys.BEST_MATCH_PICK] = BestMatchPick.fromPreference(it).prefValue
            }
            settings["wifi_only_downloads"]?.toBooleanStrictOrNull()?.let { prefs[PreferencesKeys.WIFI_ONLY_DOWNLOADS] = it }
            settings["p2p_streams_enabled"]?.toBooleanStrictOrNull()?.let { enabled ->
                prefs[PreferencesKeys.P2P_STREAMS_ENABLED] = enabled
                com.netvio.core.p2p.P2pSettingsRepository.ensureLoaded()
                com.netvio.core.p2p.P2pSettingsRepository.setP2pEnabled(enabled)
            }
            settings["auto_cache_cleanup_enabled"]?.toBooleanStrictOrNull()?.let { prefs[PreferencesKeys.AUTO_CACHE_CLEANUP_ENABLED] = it }
            settings["max_cache_limit_mb"]?.toIntOrNull()?.let { prefs[PreferencesKeys.MAX_CACHE_LIMIT_MB] = it.coerceIn(250, 2048) }
            settings["cache_retention_days"]?.toIntOrNull()?.let { prefs[PreferencesKeys.CACHE_RETENTION_DAYS] = it.coerceIn(1, 90) }
            settings["auto_clear_p2p_on_exit"]?.toBooleanStrictOrNull()?.let { prefs[PreferencesKeys.AUTO_CLEAR_P2P_ON_EXIT] = it }
            settings["extra_content_enabled"]?.toBooleanStrictOrNull()?.let { prefs[PreferencesKeys.EXTRA_CONTENT_ENABLED] = it }
            settings["reduce_motion"]?.toBooleanStrictOrNull()?.let { prefs[PreferencesKeys.REDUCE_MOTION] = it }
            settings["haptic_feedback_enabled"]?.toBooleanStrictOrNull()?.let { prefs[PreferencesKeys.HAPTIC_FEEDBACK_ENABLED] = it }
            settings["media_details_layout_style"]?.let {
                prefs[PreferencesKeys.MEDIA_DETAILS_LAYOUT_STYLE] = MediaDetailsLayoutStyle.fromId(it).id
            }
            settings["episode_layout_style"]?.let {
                prefs[PreferencesKeys.EPISODE_LAYOUT_STYLE] = EpisodeLayoutStyle.fromId(it).id
            }

            settings["favorite_media_ids"]?.let { remoteFavsRaw ->
                if (isInitialRestore) {
                    val localFavsRaw = prefs[PreferencesKeys.FAVORITE_MEDIA_IDS] ?: ""
                    val mergedFavs = (localFavsRaw.split(",") + remoteFavsRaw.split(","))
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .toSet()
                    prefs[PreferencesKeys.FAVORITE_MEDIA_IDS] = mergedFavs.joinToString(",")
                } else {
                    prefs[PreferencesKeys.FAVORITE_MEDIA_IDS] = remoteFavsRaw
                }
            }

            settings["media_reactions"]?.let { remoteReactions ->
                if (isInitialRestore) {
                    if (remoteReactions.isNotBlank()) {
                        val localRaw = prefs[PreferencesKeys.MEDIA_REACTIONS] ?: ""
                        val mergedMap = mutableMapOf<String, String>()
                        localRaw.split(";").forEach { entry ->
                            val parts = entry.split("=")
                            if (parts.size == 2 && parts[0].isNotBlank()) mergedMap[parts[0]] = parts[1]
                        }
                        remoteReactions.split(";").forEach { entry ->
                            val parts = entry.split("=")
                            if (parts.size == 2 && parts[0].isNotBlank()) mergedMap[parts[0]] = parts[1]
                        }
                        prefs[PreferencesKeys.MEDIA_REACTIONS] = mergedMap.entries.joinToString(";") { "${it.key}=${it.value}" }
                    }
                } else {
                    prefs[PreferencesKeys.MEDIA_REACTIONS] = remoteReactions
                }
            }

            // Catalog Manager preferences sync last-write-wins as one JSON value.
            settings["catalog_preferences"]?.let { raw ->
                if (raw.isNotBlank()) prefs[PreferencesKeys.CATALOG_PREFERENCES] = raw
            }
            settings["hidden_default_avatar_ids"]?.let { hiddenCsv ->
                val hiddenIds = hiddenCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                prefs[PreferencesKeys.HIDDEN_DEFAULT_AVATAR_IDS] = hiddenIds
            }
        }
    }

    suspend fun getSavedPlayerBrightness(): Pair<Float, Long> {
        val prefs = context.preferencesDataStore.data
            .catch { exception ->
                if (exception is IOException) emit(emptyPreferences()) else throw exception
            }
            .first()
        val level = prefs.getFloatSafe(PreferencesKeys.PLAYER_BRIGHTNESS_OVERRIDE, -1f)
        val updatedAtMs = prefs.getLongSafe(PreferencesKeys.PLAYER_BRIGHTNESS_UPDATED_AT_MS, 0L)
        return level to updatedAtMs
    }

    suspend fun setSavedPlayerBrightness(brightness: Float, updatedAtMs: Long = System.currentTimeMillis()) {
        val clamped = brightness.coerceIn(0.01f, 1.0f)
        context.preferencesDataStore.edit { prefs ->
            prefs[PreferencesKeys.PLAYER_BRIGHTNESS_OVERRIDE] = clamped
            prefs[PreferencesKeys.PLAYER_BRIGHTNESS_UPDATED_AT_MS] = updatedAtMs
        }
    }

    suspend fun clearSavedPlayerBrightness() {
        context.preferencesDataStore.edit { prefs ->
            prefs.remove(PreferencesKeys.PLAYER_BRIGHTNESS_OVERRIDE)
            prefs.remove(PreferencesKeys.PLAYER_BRIGHTNESS_UPDATED_AT_MS)
        }
    }

    companion object {
        private const val REDUCE_MOTION_SYNC_PREFS = "netvio_sync_ui_prefs"
        private const val REDUCE_MOTION_SYNC_KEY = "reduce_motion"

        fun readReduceMotionSync(context: Context): Boolean = try {
            context.applicationContext
                .getSharedPreferences(REDUCE_MOTION_SYNC_PREFS, Context.MODE_PRIVATE)
                .getBoolean(REDUCE_MOTION_SYNC_KEY, false)
        } catch (_: Throwable) {
            false
        }

        internal fun cacheReduceMotionSync(context: Context, enabled: Boolean) {
            try {
                context.applicationContext
                    .getSharedPreferences(REDUCE_MOTION_SYNC_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(REDUCE_MOTION_SYNC_KEY, enabled)
                    .apply()
            } catch (_: Throwable) {}
        }

        internal const val LIQUID_GLASS_DEFAULT_EPOCH = "1.7.0"

        internal fun resolveGlassStylePreference(
            storedStyleId: String?,
            migratedToV170Default: Boolean
        ): GlassStyle = if (!migratedToV170Default) {
            GlassStyle.LIQUID
        } else {
            GlassStyle.fromId(storedStyleId)
        }

        internal fun resolveUiBlurEnabledPreference(
            storedBlurEnabled: Boolean?,
            migratedToV170Default: Boolean
        ): Boolean = if (!migratedToV170Default) {
            true
        } else {
            storedBlurEnabled ?: true
        }

        internal fun resolveSyncableGlassStyle(
            incomingStyleId: String?,
            incomingEpoch: String?
        ): GlassStyle? {
            if (incomingStyleId.isNullOrBlank()) return null
            return if (incomingEpoch == LIQUID_GLASS_DEFAULT_EPOCH) {
                GlassStyle.fromId(incomingStyleId)
            } else {
                // Pre-1.7.0 cloud backups defaulted to Frosted; promote to Liquid Glass on 1.7.0+
                GlassStyle.LIQUID
            }
        }

        internal fun resolveSyncableUiBlurEnabled(
            incomingBlurEnabled: Boolean?,
            incomingEpoch: String?
        ): Boolean? {
            return if (incomingEpoch == LIQUID_GLASS_DEFAULT_EPOCH) {
                incomingBlurEnabled
            } else {
                // Pre-1.7.0 upgrades promote glass blur ON by default alongside Liquid Glass
                true
            }
        }

        @Volatile
        private var instance: PreferencesRepository? = null

        fun getInstance(context: Context): PreferencesRepository {
            return instance ?: synchronized(this) {
                instance ?: PreferencesRepository(context.applicationContext).also { instance = it }
            }
        }

        fun getMaxSupportedBufferSizeMb(context: Context): Int {
            val actMan = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            actMan?.getMemoryInfo(memInfo)
            val totalRamGb = memInfo.totalMem / (1024L * 1024L * 1024L)
            return when {
                totalRamGb <= 2 -> 25
                totalRamGb <= 4 -> 50
                else -> 100
            }
        }
    }
}

/**
 * Parses the stored Catalog Manager preferences JSON. Entries are objects
 * with "k" (catalog key), "home" (on Home), "order" (order index) and an
 * optional "title" (custom title). Malformed input yields no preferences
 * rather than failing the settings load.
 */
private fun parseCatalogPreferences(raw: String): Map<String, CatalogPreference> {
    if (raw.isBlank()) return emptyMap()
    return try {
        val result = mutableMapOf<String, CatalogPreference>()
        val array = JSONArray(raw)
        for (i in 0 until array.length()) {
            val entry = array.optJSONObject(i) ?: continue
            val key = entry.optString("k", "")
            if (key.isBlank()) continue
            result[key] = CatalogPreference(
                catalogKey = key,
                onHome = entry.optBoolean("home", true),
                orderIndex = entry.optInt("order", Int.MAX_VALUE),
                customTitle = entry.optString("title", "").takeIf { it.isNotBlank() }
            )
        }
        result
    } catch (_: Exception) {
        emptyMap()
    }
}

private fun encodeCatalogPreferences(preferences: Map<String, CatalogPreference>): String {
    val array = JSONArray()
    preferences.values
        .filter { it.catalogKey.isNotBlank() }
        .forEach { preference ->
            val entry = JSONObject()
            entry.put("k", preference.catalogKey)
            entry.put("home", preference.onHome)
            entry.put("order", preference.orderIndex)
            preference.customTitle?.takeIf { it.isNotBlank() }?.let { entry.put("title", it) }
            array.put(entry)
        }
    return array.toString()
}
