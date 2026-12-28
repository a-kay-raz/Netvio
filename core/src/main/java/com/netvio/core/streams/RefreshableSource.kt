package com.netvio.core.streams

import com.netvio.core.cs3.Cs3Manager
import com.netvio.core.util.parseCs3AddonId
import com.netvio.core.util.parseCs3EpisodeData
import com.netvio.core.util.parseCs3MediaId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI

/**
 * Single-flight token auto-refresh for media stream sources.
 *
 * Wraps token renewal in a Mutex so concurrent worker 403s only trigger
 * a single CS3 re-resolve matching on (addonId, quality, host, name).
 * [scraperId] carries the stream's addonId; only `cs3:` groups can be
 * re-resolved — addon streams return null and the caller fails over.
 */
class RefreshableSource(
    val scraperId: String,
    val mediaType: String,
    val videoId: String,
    val season: Int? = null,
    val episode: Int? = null,
    val quality: String? = null,
    val host: String? = null,
    val name: String? = null,
    initialUrl: String,
    initialHeaders: Map<String, String> = emptyMap(),
    val imdbId: String? = null,
    val title: String? = null
) {
    private val mutex = Mutex()

    @Volatile
    var currentUrl: String = initialUrl
        private set

    @Volatile
    var currentHeaders: Map<String, String> = initialHeaders
        private set

    /**
     * Called when a download or playback worker receives HTTP 403 / 401.
     * Guarantees that only the first failing worker triggers a CS3
     * re-resolve; other concurrent workers await the mutex and
     * immediately receive the renewed URL.
     */
    suspend fun refreshOnExpiredToken(staleUrl: String): String? = mutex.withLock {
        // If another worker already renewed the URL, return it immediately without re-resolving
        if (currentUrl != staleUrl && currentUrl.isNotBlank()) {
            return currentUrl
        }

        withContext(Dispatchers.IO) {
            try {
                // Downloads persist the provider name, not the group id;
                // a CS3 media/episode id still identifies the provider.
                val addonRef = parseCs3AddonId(scraperId)
                    ?: parseCs3EpisodeData(videoId)?.let {
                        com.netvio.core.util.Cs3AddonRef(it.pluginId, it.providerName)
                    }
                    ?: parseCs3MediaId(videoId)?.let {
                        com.netvio.core.util.Cs3AddonRef(it.pluginId, it.providerName)
                    }
                    ?: return@withContext null

                // Recover the loadLinks payload: directly from a CS3
                // episode/media id, else by title cross-search in the
                // same provider that produced the stale stream.
                val data: String? = when {
                    parseCs3EpisodeData(videoId) != null ->
                        parseCs3EpisodeData(videoId)?.data
                    parseCs3MediaId(videoId) != null -> {
                        val ref = parseCs3MediaId(videoId)!!
                        val detail = Cs3Manager.load(ref.pluginId, ref.providerName, ref.url)
                        when {
                            detail == null -> ref.url
                            season != null && episode != null ->
                                detail.episodes.firstOrNull {
                                    (it.season ?: 1) == season && it.episode == episode
                                }?.data
                                    ?: detail.episodes.firstOrNull { it.episode == episode }?.data
                                    ?: detail.dataUrl
                            else -> detail.dataUrl ?: detail.episodes.firstOrNull()?.data
                        }
                    }
                    !title.isNullOrBlank() -> {
                        val results = Cs3Manager.search(
                            addonRef.pluginId, addonRef.providerName, title, 1
                        )
                        val match = results.firstOrNull {
                            it.name.equals(title, ignoreCase = true)
                        } ?: results.firstOrNull()
                        match?.let {
                            val detail = Cs3Manager.load(it.pluginId, it.providerName, it.url)
                            when {
                                detail == null -> null
                                season != null && episode != null ->
                                    detail.episodes.firstOrNull { ep ->
                                        (ep.season ?: 1) == season && ep.episode == episode
                                    }?.data
                                        ?: detail.episodes.firstOrNull { ep -> ep.episode == episode }?.data
                                        ?: detail.dataUrl
                                else -> detail.dataUrl ?: detail.episodes.firstOrNull()?.data
                            }
                        }
                    }
                    else -> null
                }
                if (data.isNullOrBlank()) return@withContext null

                val links = withTimeoutOrNull(45_000L) {
                    Cs3Manager.loadLinks(addonRef.pluginId, addonRef.providerName, data) { }
                } ?: emptyList()
                if (links.isEmpty()) return@withContext null

                val targetHost = host ?: try { URI(staleUrl).host } catch (_: Exception) { null }

                // Match candidate stream by (quality, host, name)
                val matching = links.firstOrNull { link ->
                    val linkHost = try { URI(link.url).host } catch (_: Exception) { null }
                    val hostMatches = targetHost == null || linkHost.equals(targetHost, ignoreCase = true)
                    val qualityMatches = quality == null ||
                        (link.quality > 0 && quality.contains(link.quality.toString()))
                    val nameMatches = name == null || link.name.equals(name, ignoreCase = true)
                    hostMatches && qualityMatches && nameMatches
                } ?: links.firstOrNull { link ->
                    val linkHost = try { URI(link.url).host } catch (_: Exception) { null }
                    targetHost != null && linkHost.equals(targetHost, ignoreCase = true)
                } ?: links.firstOrNull()

                if (matching != null && matching.url.isNotBlank()) {
                    currentUrl = matching.url
                    currentHeaders = matching.headers + listOfNotNull(
                        matching.referer?.takeIf { it.isNotBlank() }?.let { "Referer" to it }
                    ).toMap()
                    currentUrl
                } else {
                    null
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                android.util.Log.w("RefreshableSource", "Token auto-refresh failed: ${e.message}")
                null
            }
        }
    }
}
