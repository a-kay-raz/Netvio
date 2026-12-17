package com.netvio.data.preferences

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import androidx.compose.runtime.Immutable
import java.util.Locale

/**
 * Netvio is English-only: the upstream language-switching feature is not
 * carried over. This type is kept (with its upstream entries) only so the
 * existing call sites in PreferencesRepository, HomeViewModel, MainActivity
 * and AppearanceSettingsViewModel compile unchanged; every lookup resolves
 * to [ENGLISH] regardless of the stored/requested tag.
 */
@Immutable
enum class AppLanguage(
    val tag: String,
    val nativeName: String,
    val englishName: String,
    val isRtl: Boolean = false,
) {
    SYSTEM("", "System default", "System default", false),
    ENGLISH("en", "English", "English", false),
    HINDI("hi", "हिन्दी", "Hindi", false),
    SPANISH("es", "Español", "Spanish", false),
    PORTUGUESE("pt-BR", "Português (Brasil)", "Portuguese (Brazil)", false),
    ARABIC("ar", "العربية", "Arabic", true),
    FRENCH("fr", "Français", "French", false),
    INDONESIAN("id", "Bahasa Indonesia", "Indonesian", false),
    TURKISH("tr", "Türkçe", "Turkish", false);

    companion object {
        /** English-only stub: any tag (including null/blank) resolves to English. */
        fun fromTag(raw: String?): AppLanguage = ENGLISH
    }
}

/**
 * English-only stub of the upstream locale manager. No tag is ever read from
 * or written to storage, no per-app locale is applied, and every context is
 * wrapped with a fixed English configuration so the UI language can never
 * switch away from English.
 */
object AppLocaleManager {
    const val PREFS_NAME = "netvio_locale"
    const val KEY_APP_LANGUAGE_TAG = "app_language_tag"

    private val englishLocale: Locale = Locale.forLanguageTag(AppLanguage.ENGLISH.tag)

    /** Always "en"; the previously saved tag (if any) is ignored. */
    fun readSavedTagSync(context: Context): String = AppLanguage.ENGLISH.tag

    /** No-op: language switching is disabled, nothing is persisted or applied. */
    fun saveTagSync(context: Context, tag: String) = Unit

    /** Always English, whatever tag was requested. */
    fun resolveLocale(baseContext: Context, tag: String): Locale = englishLocale

    /** English is LTR; always false. */
    fun isRtlLocale(locale: Locale): Boolean = false

    /** Wraps [base] with a fixed English configuration. */
    fun wrapAttachBaseContext(base: Context): Context {
        val config = Configuration(base.resources.configuration).apply {
            setLocale(englishLocale)
            setLayoutDirection(englishLocale)
        }
        return base.createConfigurationContext(config)
    }

    /** Returns a wrapper whose resources use a fixed English configuration. */
    fun createLocalizedContextWrapper(
        activityContext: Context,
        tag: String,
        baseConfig: Configuration = activityContext.resources.configuration,
    ): Pair<Context, Configuration> {
        val config = Configuration(baseConfig).apply {
            setLocale(englishLocale)
            setLayoutDirection(englishLocale)
        }
        val localizedResContext = activityContext.createConfigurationContext(config)
        return LocalizedActivityContextWrapper(activityContext, localizedResContext) to config
    }

    private class LocalizedActivityContextWrapper(
        activityBase: Context,
        private val localizedResourcesContext: Context,
    ) : ContextWrapper(activityBase) {
        override fun getResources(): Resources = localizedResourcesContext.resources
    }
}
