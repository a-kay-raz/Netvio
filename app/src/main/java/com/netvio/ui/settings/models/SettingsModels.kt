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
        title = "Look, playback & home",
        icon = androidx.compose.material.icons.Icons.Outlined.Settings,
        description = "Appearance, player, subtitles and Home rows"
    ),
    Ecosystem(
        title = "Addons, accounts & TV",
        icon = androidx.compose.material.icons.Icons.Outlined.Extension,
        description = "CS3 plugins, Stremio addons, Debrid, Trakt, Simkl and TV"
    ),
    Advanced(
        title = "Storage & backup",
        icon = androidx.compose.material.icons.Icons.Outlined.Storage,
        description = "Cache, downloads, configuration backup and logs"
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
        subtitle = "Player, stream quality, subtitles & auto-skip",
        category = SettingsCategory.General,
        icon = androidx.compose.material.icons.Icons.Outlined.PlayArrow
    ),
    Appearance(
        route = "settings/appearance",
        title = "Appearance",
        subtitle = "Poster size, fonts, glass effects & app icon",
        category = SettingsCategory.General,
        icon = androidx.compose.material.icons.Icons.Outlined.Tune
    ),
    Catalogs(
        route = "settings/catalogs",
        title = "Catalog Manager",
        subtitle = "Home rows: order, show/hide & names",
        category = SettingsCategory.General,
        icon = androidx.compose.material.icons.Icons.Outlined.List
    ),
    Integrations(
        route = "settings/integrations",
        title = "Integrations",
        subtitle = "Debrid, Trakt, Simkl & AI recommendations",
        category = SettingsCategory.Ecosystem,
        icon = androidx.compose.material.icons.Icons.Outlined.Cable
    ),
    Plugins(
        route = "settings/plugins",
        title = "CS3 & Addons",
        subtitle = "Install CS3 plugins & Stremio addons",
        category = SettingsCategory.Ecosystem,
        icon = androidx.compose.material.icons.Icons.Outlined.Extension
    ),
    TvCompanion(
        route = "settings/tv_companion",
        title = "TV Companion",
        subtitle = "Pair a TV & use phone as remote",
        category = SettingsCategory.Ecosystem,
        icon = androidx.compose.material.icons.Icons.Outlined.Tv
    ),
    Storage(
        route = "settings/storage",
        title = "Storage & cache",
        subtitle = "Cache, downloads & config backup",
        category = SettingsCategory.Advanced,
        icon = androidx.compose.material.icons.Icons.Outlined.Storage
    ),
    Logs(
        route = "settings/logs",
        title = "Diagnostics",
        subtitle = "Player logs, app logs & crash record",
        category = SettingsCategory.Advanced,
        icon = androidx.compose.material.icons.Icons.Outlined.Article
    );

    companion object {
        fun fromRoute(route: String?): SettingsPage? = entries.firstOrNull { it.route == route }
    }
}

fun SettingsPage.isVisibleFor(profile: UserProfile): Boolean {
    if (profile.isKidsProfile) {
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
