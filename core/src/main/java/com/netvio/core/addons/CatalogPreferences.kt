package com.netvio.core.addons

import kotlinx.serialization.Serializable

/**
 * Catalog keys shown on Home by default when the user has no saved
 * preference for them: two TMDB Indian rows and the first three TMDB anime
 * rows. Every other catalog (the remaining TMDB rows and every addon/Nuvio
 * catalog) defaults to off Home and can be turned on in the Catalog
 * Manager. A saved [CatalogPreference] always wins over this default.
 */
val DEFAULT_ON_CATALOG_KEYS: Set<String> = setOf(
    "tmdb:popular-indian-web-series",
    "tmdb:top-rated-indian-cinema",
    "tmdb:trending-anime-series",
    "tmdb:top-rated-anime-series",
    "tmdb:popular-anime-movies"
)

/** Whether a catalog with no saved preference is on Home by default. */
fun defaultOnHome(key: String): Boolean = key in DEFAULT_ON_CATALOG_KEYS

/**
 * Saved user preference for one catalog row (Stremio addon or built-in
 * TMDB), keyed by [HomeCatalogDefinition.key]
 * ("${manifest.id}:${catalog.type}:${catalog.id}" for addons,
 * "tmdb:<slug>" for TMDB rows).
 *
 * Hiding a catalog only removes its row from Home. It never disables or
 * uninstalls the addon that provides it, and the catalog stays searchable.
 */
@Serializable
data class CatalogPreference(
    val catalogKey: String,
    val onHome: Boolean = true,
    val orderIndex: Int = Int.MAX_VALUE,
    val customTitle: String? = null
)

/**
 * Source of saved catalog preferences for [ProviderRepository].
 *
 * The preferences live in the app module (DataStore), which the core module
 * cannot depend on, so the app supplies them through this interface. When no
 * provider is set (or a catalog has no saved preference), visibility falls
 * back to [defaultOnHome]: only [DEFAULT_ON_CATALOG_KEYS] are on Home, in
 * manifest order, under their default titles.
 */
fun interface CatalogPreferenceProvider {
    suspend fun snapshot(): Map<String, CatalogPreference>
}

/**
 * Orders catalog definitions by the user's saved order. Definitions with a
 * stored [CatalogPreference.orderIndex] come first, ascending; definitions
 * without one keep their original manifest order after them. The sort is
 * stable, so equal order values never shuffle the manifest order.
 */
fun orderCatalogDefinitions(
    definitions: List<HomeCatalogDefinition>,
    preferences: Map<String, CatalogPreference>
): List<HomeCatalogDefinition> =
    definitions.sortedWith(
        compareBy { preferences[it.key]?.orderIndex ?: Int.MAX_VALUE }
    )

/** Returns the user's custom title for a catalog, or its default title. */
fun resolveCatalogTitle(
    definition: HomeCatalogDefinition,
    preferences: Map<String, CatalogPreference>
): String =
    preferences[definition.key]?.customTitle?.takeIf { it.isNotBlank() }
        ?: definition.defaultTitle
