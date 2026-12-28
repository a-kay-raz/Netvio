package com.netvio.ui.home

import com.netvio.core.model.CatalogRow
import com.netvio.core.model.MediaItem
import com.netvio.core.model.MediaType
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeRowDedupeTest {

    private fun item(id: String, title: String, type: MediaType = MediaType.MOVIE) =
        MediaItem(id = id, title = title, url = "tmdb://$id", posterUrl = null, type = type)

    @Test
    fun dropsExactTitleSubtitleDuplicatesWhileKeepingDistinctAndCustomAddonRows() {
        val rows = listOf(
            CatalogRow("Trending Movies", listOf(item("1", "Dune")), subtitle = "Most popular movies this week"),
            CatalogRow("Popular Movies", listOf(item("2", "Inception")), subtitle = "Global box office hits"),
            CatalogRow("Christmas Is Here (Movies)", listOf(item("3", "Home Alone")), subtitle = "Example Catalog"),
            CatalogRow("Christmas Is Here (Series)", listOf(item("4", "Holiday Show", MediaType.TV_SERIES)), subtitle = "Example Catalog"),
            CatalogRow("Trending Movies", listOf(item("5", "Dup Movie")), subtitle = "Most popular movies this week"),
            CatalogRow("Popular Movies", listOf(item("6", "Dup Popular")), subtitle = "Global box office hits"),
            CatalogRow("Trending Series", listOf(item("7", "Severance", MediaType.TV_SERIES)), subtitle = "Example Catalog"),
            CatalogRow("Popular Movies", listOf(item("8", "Custom Addon Movie")), subtitle = "My Custom Addon")
        )

        val result = deduplicateHomeRowHeaders(rows)

        assertEquals(6, result.size)
        assertEquals("Most popular movies this week", result[0].subtitle)
        assertEquals("Global box office hits", result[1].subtitle)
        assertEquals("Christmas Is Here (Movies)", result[2].title)
        assertEquals("Christmas Is Here (Series)", result[3].title)
        assertEquals("Trending Series", result[4].title)
        assertEquals("My Custom Addon", result[5].subtitle)
    }

    @Test
    fun keepsSameTitleRowsFromDifferentSources() {
        val rows = listOf(
            CatalogRow("Trending Movies", listOf(item("1", "Dune")), subtitle = "Example Catalog"),
            CatalogRow("Popular Movies", listOf(item("2", "Inception")), subtitle = "Example Catalog"),
            CatalogRow("Trending Movies", listOf(item("3", "Dune Part Two")), subtitle = "My Custom Addon")
        )

        val result = deduplicateHomeRowHeaders(rows)

        assertEquals(3, result.size)
    }
}
