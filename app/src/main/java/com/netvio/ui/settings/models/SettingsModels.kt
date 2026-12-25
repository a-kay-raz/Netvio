package com.netvio.ui.settings.models

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.ui.graphics.vector.ImageVector
import com.netvio.data.profile.UserProfile

enum class SettingsCategory(
    val title: String,
    val icon: ImageVector,
    val description: String
) {
    Account(
        title = "Account & Profile",
        icon = androidx.compose.material.icons.Icons.Outlined.AccountCircle,
        description = "Switch active profile and manage account details"
    ),
    General(
        title = "General",
        icon = androidx.compose.material.icons.Icons.Outlined.Settings,
        description = "Playback controls, subtitles, and appearance"
    ),
    Ecosystem(
        title = "Ecosystem & Plugins",
        icon = androidx.compose.material.icons.Icons.Outlined.Extension,
        description = "External scrapers, stream addons, and sync integrations"
    ),
    Advanced(
        title = "Advanced",
        icon = androidx.compose.material.icons.Icons.Outlined.Storage,
        description = "Storage management, cache clearance, and backup"
    )
}

enum class SettingsPage(
    val route: String,
    val title: String,
    val subtitle: String,
    val category: SettingsCategory,
    val icon: ImageVector
) {
    Playback(
        route = "settings/playback",
        title = "Playback",
        subtitle = "Quality, auto-skip, buffer and captions",
        category = SettingsCategory.General,
        icon = androidx.compose.material.icons.Icons.Outlined.PlayArrow
    ),
    Appearance(
        route = "settings/appearance",
        title = "Appearance",
        subtitle = "Card scale, top 10 look, long-press sheets",
        category = SettingsCategory.General,
        icon = androidx.compose.material.icons.Icons.Outlined.Tune
    ),
    Catalogs(
        route = "settings/catalogs",
        title = "Reorder Catalogs",
        subtitle = "Home rows order, visibility and names",
        category = SettingsCategory.General,
        icon = androidx.compose.material.icons.Icons.Outlined.List
    ),
    Integrations(
        route = "settings/integrations",
        title = "Integrations",
        subtitle = "Trakt, Simkl, Real-Debrid, AllDebrid",
        category = SettingsCategory.Ecosystem,
        icon = androidx.compose.material.icons.Icons.Outlined.Cable
    ),
    Plugins(
        route = "settings/plugins",
        title = "Plugins & Scrapers",
        subtitle = "Repositories, sources, live tester",
        category = SettingsCategory.Ecosystem,
        icon = androidx.compose.material.icons.Icons.Outlined.Extension
    ),
    TvCompanion(
        route = "settings/tv_companion",
        title = "TV Companion",
        subtitle = "Pair TV, playback remote & setup push",
        category = SettingsCategory.Ecosystem,
        icon = androidx.compose.material.icons.Icons.Outlined.Tv
    ),
    Storage(
        route = "settings/storage",
        title = "Storage & cache",
        subtitle = "Caches, downloads and config backup",
        category = SettingsCategory.Advanced,
        icon = androidx.compose.material.icons.Icons.Outlined.Storage
    ),
    HelpFeedback(
        route = "settings/help_feedback",
        title = "Help & Feedback",
        subtitle = "Bug reports, feature requests and support tickets",
        category = SettingsCategory.Advanced,
        icon = androidx.compose.material.icons.Icons.Outlined.SupportAgent
    );

    companion object {
        fun fromRoute(route: String?): SettingsPage? = entries.firstOrNull { it.route == route }
    }
}

fun SettingsPage.isVisibleFor(profile: UserProfile): Boolean {
    if (profile.isKids) {
        return this != SettingsPage.Integrations &&
               this != SettingsPage.Plugins &&
               this != SettingsPage.TvCompanion
    }
    return true
}

data class SettingsSearchEntry(
    val id: String,
    val title: String,
    val description: String,
    val category: SettingsCategory,
    val page: SettingsPage,
    val keywords: List<String>,
    val icon: ImageVector
) {
    val searchableText: String = (listOf(title, description, category.title, page.title) + keywords)
        .joinToString(" ")
        .lowercase()
}
