package com.netvio.core.util

import com.netvio.core.model.MediaType
import com.netvio.core.model.StreamingProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingProviderAndDiscoveryTest {

    @Test
    fun indiaProvidersReturnIndianServicesAndPrime119() {
        // Netvio is Indian-only: no region presets, watch region is fixed to IN.
        assertEquals("IN", StreamingProvider.WATCH_REGION)
        val list = StreamingProvider.availableProviders()
        assertTrue(StreamingProvider.ALL in list)
        assertTrue(StreamingProvider.NETFLIX in list)
        assertTrue(StreamingProvider.PRIME_VIDEO in list)
        assertTrue(StreamingProvider.JIOHOTSTAR in list)
        assertTrue(StreamingProvider.SONYLIV in list)
        assertTrue(StreamingProvider.ZEE5 in list)
        assertFalse(StreamingProvider.DISNEY_PLUS in list)
        assertFalse(StreamingProvider.HBO_MAX in list)
        assertFalse(StreamingProvider.HULU in list)
        assertFalse(StreamingProvider.PARAMOUNT_PLUS in list)
        assertFalse(StreamingProvider.PEACOCK in list)
        assertEquals("119", StreamingProvider.PRIME_VIDEO.tmdbProviderIdsFor(StreamingProvider.WATCH_REGION))
        assertEquals("2336", StreamingProvider.JIOHOTSTAR.tmdbProviderIdsFor(StreamingProvider.WATCH_REGION))
        assertEquals(StreamingProvider.NETFLIX, StreamingProvider.fromId("netflix"))
        assertEquals(StreamingProvider.ALL, StreamingProvider.fromId("unknown"))
    }

    @Test
    fun providerSpecsEncodePipesAndExcludeSoapsOnTv() {
        val specs = TmdbHomeDiscoveryClient.buildProviderRowSpecs(
            provider = StreamingProvider.SONYLIV,
            watchRegion = StreamingProvider.WATCH_REGION
        )
        assertEquals(6, specs.size)
        assertTrue(specs.all { it.url.contains("with_watch_providers=237%7C2792") })
        assertTrue(specs.all { it.url.contains("watch_region=IN") })
        assertTrue(specs.all { it.url.contains("with_watch_monetization_types=flatrate") })
        assertTrue(specs.filter { it.forcedType == MediaType.TV_SERIES }.all { it.url.contains("without_genres=10766") })
        val actionSpec = specs.first { it.title.startsWith("Action & Thrillers") }
        assertTrue(actionSpec.url.contains("with_genres=28%7C53"))
        val scifiSpec = specs.first { it.title.startsWith("Sci-Fi & Fantasy") }
        assertTrue(scifiSpec.url.contains("with_genres=878%7C14"))
        val crimeTvSpec = specs.first { it.title.startsWith("Crime & Mystery TV") }
        assertTrue(crimeTvSpec.url.contains("with_genres=80%7C9648"))
    }

    @Test
    fun resolveDiscoverUrlCoversCoreIndianAnimeAndProviderRows() {
        assertNotNull(TmdbHomeDiscoveryClient.resolveDiscoverUrlForRow("Trending Today", StreamingProvider.ALL))
        assertNotNull(TmdbHomeDiscoveryClient.resolveDiscoverUrlForRow("Popular Movies", StreamingProvider.ALL))
        assertNotNull(TmdbHomeDiscoveryClient.resolveDiscoverUrlForRow("Popular TV Shows", StreamingProvider.ALL))
        assertNotNull(TmdbHomeDiscoveryClient.resolveDiscoverUrlForRow("Action & Adventure", StreamingProvider.ALL))
        val animeHit = TmdbHomeDiscoveryClient.resolveDiscoverUrlForRow("Trending Anime Series", StreamingProvider.ALL)
        assertNotNull(animeHit)
        assertEquals(MediaType.ANIME, animeHit!!.second)
        val crimeSeriesHit = TmdbHomeDiscoveryClient.resolveDiscoverUrlForRow("Top Rated Crime Series", StreamingProvider.ALL)
        assertNotNull(crimeSeriesHit)
        assertEquals(MediaType.TV_SERIES, crimeSeriesHit!!.second)
        assertTrue(crimeSeriesHit.first.contains("/discover/tv"))
        assertEquals(null, TmdbHomeDiscoveryClient.resolveDiscoverUrlForRow("Custom Stremio Community Picks", StreamingProvider.ALL))
        assertNotNull(
            TmdbHomeDiscoveryClient.resolveDiscoverUrlForRow(
                "Telugu Blockbusters",
                StreamingProvider.ALL
            )
        )
        val netflixHit = TmdbHomeDiscoveryClient.resolveDiscoverUrlForRow(
            "Trending Movies on Netflix",
            StreamingProvider.NETFLIX
        )
        assertNotNull(netflixHit)
        assertTrue(netflixHit!!.first.contains("with_watch_providers=8"))
        assertTrue(netflixHit.first.contains("watch_region=IN"))
        assertEquals(MediaType.MOVIE, netflixHit.second)
    }
}
