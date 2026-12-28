package com.netvio.core.addons

import com.netvio.core.cs3.Cs3CatalogSection
import com.netvio.core.model.MediaType
import com.netvio.core.util.cs3CatalogKey
import com.netvio.core.util.TmdbBridge

data class HomeCatalogDefinition(
    val key: String,
    val defaultTitle: String,
    val catalogName: String,
    val addonName: String,
    val manifestUrl: String,
    val type: String,
    val catalogId: String,
    val supportsPagination: Boolean,
    val descriptorSignature: String = ""
) {
    val cacheKey: String
        get() = "$key|$descriptorSignature"

    fun buildCatalogUrl(
        skip: Int? = null,
        genre: String? = null,
        search: String? = null
    ): String {
        val extraParts = buildList {
            if (!search.isNullOrBlank()) add("search=${search.encodeCatalogExtra()}")
            if (!genre.isNullOrBlank()) add("genre=${genre.encodeCatalogExtra()}")
            if (skip != null && skip > 0) add("skip=$skip")
        }

        return buildAddonResourceUrl(
            manifestUrl = manifestUrl,
            resource = "catalog",
            type = type,
            id = catalogId,
            extraPathSegment = extraParts.joinToString("&").ifBlank { null }
        )
    }
}

fun AddonCatalog.supportsPagination(): Boolean =
    extra.any { property -> property.name.equals("skip", ignoreCase = true) }

fun buildHomeCatalogDefinitions(addons: List<ManagedAddon>): List<HomeCatalogDefinition> =
    addons.enabledAddons().mapNotNull { addon ->
        val manifest = addon.manifest ?: return@mapNotNull null
        addon to manifest
    }.flatMap { (addon, manifest) ->
        manifest.catalogs
            .filter { catalog -> catalog.extra.none { it.isRequired } }
            .map { catalog ->
                HomeCatalogDefinition(
                    key = "${manifest.id}:${catalog.type}:${catalog.id}",
                    defaultTitle = formatHomeCatalogTitle(catalog.name, catalog.type),
                    catalogName = catalog.name,
                    addonName = addon.displayTitle,
                    manifestUrl = addon.manifestUrl,
                    type = catalog.type,
                    catalogId = catalog.id,
                    supportsPagination = catalog.supportsPagination(),
                    descriptorSignature = buildCatalogSignature(addon, manifest, catalog)
                )
            }
    }.distinctBy { it.key }

/**
 * Builds one [HomeCatalogDefinition] per built-in TMDB row: the 17
 * Pan-India core feeds plus the 7 anime feeds. Derived from the same feed
 * lists the rows themselves are built from
 * ([TmdbBridge.buildIndianCoreFeeds] and
 * [TmdbBridge.buildAnimeCatalogFeeds]), so a title or key can never drift
 * from its row. These definitions exist only so the Catalog Manager can
 * list, reorder, hide and rename TMDB rows with the same saved
 * [CatalogPreference] system as Stremio catalogs; they are never passed to
 * [HomeCatalogDefinition.buildCatalogUrl] because TMDB rows are fetched by
 * [TmdbBridge], not from an addon catalog URL. Listing the anime feeds
 * here also keeps their saved preferences safe from the Catalog Manager's
 * stale-TMDB-key prune.
 */
fun buildTmdbCatalogDefinitions(): List<HomeCatalogDefinition> {
    val coreFeeds = TmdbBridge.buildIndianCoreFeeds(TmdbBridge.DEFAULT_API_KEY)
        .map { feed -> Triple(feed.title, feed.url, false) }
    val animeFeeds = TmdbBridge.buildAnimeCatalogFeeds(TmdbBridge.DEFAULT_API_KEY)
        .map { (feed, _) -> Triple(feed.title, feed.url, true) }
    return (coreFeeds + animeFeeds).map { (title, url, isAnime) ->
        val key = TmdbBridge.tmdbCatalogKey(title)
        HomeCatalogDefinition(
            key = key,
            defaultTitle = title,
            catalogName = title,
            addonName = "TMDB",
            manifestUrl = "",
            type = when {
                isAnime -> "anime"
                url.contains("/discover/tv") || url.contains("/trending/tv") -> "series"
                else -> "movie"
            },
            catalogId = key.removePrefix("tmdb:"),
            supportsPagination = false
        )
    }.distinctBy { it.key }
}

fun buildSearchCatalogDefinitions(addons: List<ManagedAddon>): List<HomeCatalogDefinition> =
    addons.enabledAddons().mapNotNull { addon ->
        val manifest = addon.manifest ?: return@mapNotNull null
        addon to manifest
    }.flatMap { (addon, manifest) ->
        manifest.catalogs
            .filter { catalog -> catalog.extra.any { it.name.equals("search", ignoreCase = true) } }
            .map { catalog ->
                HomeCatalogDefinition(
                    key = "${manifest.id}:${catalog.type}:${catalog.id}",
                    defaultTitle = formatHomeCatalogTitle(catalog.name, catalog.type),
                    catalogName = catalog.name,
                    addonName = addon.displayTitle,
                    manifestUrl = addon.manifestUrl,
                    type = catalog.type,
                    catalogId = catalog.id,
                    supportsPagination = catalog.supportsPagination(),
                    descriptorSignature = buildCatalogSignature(addon, manifest, catalog)
                )
            }
    }.distinctBy { it.key }

fun formatHomeCatalogTitle(catalogName: String, type: String): String {
    val typeLabel = when (type.lowercase()) {
        "movie", "movies" -> "Movies"
        "series", "tv" -> "Series"
        "anime" -> "Anime"
        else -> type.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    }
    return if (catalogName.contains(typeLabel, ignoreCase = true) ||
        (type.equals("movie", ignoreCase = true) && catalogName.contains("movie", ignoreCase = true)) ||
        (type.equals("series", ignoreCase = true) && (catalogName.contains("series", ignoreCase = true) || catalogName.contains("show", ignoreCase = true)))
    ) {
        catalogName
    } else {
        "$catalogName ($typeLabel)"
    }
}

private fun buildCatalogSignature(
    addon: ManagedAddon,
    manifest: AddonManifest,
    catalog: AddonCatalog
): String {
    var hash = 1125899906842597L
    fun mix(value: String?) {
        val s = value.orEmpty()
        for (c in s) {
            hash = 31L * hash + c.code
        }
    }
    mix(addon.manifestUrl)
    mix(manifest.id)
    mix(manifest.version)
    mix(catalog.type)
    mix(catalog.id)
    mix(catalog.name)
    return hash.toString(16)
}

private fun String.encodeCatalogExtra(): String =
    buildString {
        encodeToByteArray().forEach { byte ->
            val value = byte.toInt() and 0xFF
            val char = value.toChar()
            if (
                char in 'a'..'z' ||
                char in 'A'..'Z' ||
                char in '0'..'9' ||
                char == '-' ||
                char == '_' ||
                char == '.' ||
                char == '~'
            ) {
                append(char)
            } else {
                append('%')
                append(HEX[value shr 4])
                append(HEX[value and 0x0F])
            }
        }
    }

private const val HEX = "0123456789ABCDEF"

/**
 * Builds one [HomeCatalogDefinition] per known CS3 main-page section
 * (discovered after a plugin install), keyed
 * "cs3:<pluginId>:<urlenc provider>:<urlenc section>". CS3 rows are off
 * Home by default — [defaultOnHome] only lists TMDB keys — so they appear
 * only when the user turns them on in the Catalog Manager. These
 * definitions are never passed to [HomeCatalogDefinition.buildCatalogUrl];
 * CS3 rows are fetched through Cs3Manager.mainPage.
 */
fun buildCs3CatalogDefinitions(sections: List<Cs3CatalogSection>): List<HomeCatalogDefinition> =
    sections.map { section ->
        HomeCatalogDefinition(
            key = cs3CatalogKey(section),
            defaultTitle = section.sectionName,
            catalogName = section.sectionName,
            addonName = section.providerName,
            manifestUrl = "",
            type = "cs3",
            catalogId = section.sectionName,
            supportsPagination = true
        )
    }.distinctBy { it.key }
