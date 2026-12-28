package com.netvio.core.util

import java.util.concurrent.ConcurrentHashMap

/**
 * Per-image HTTP headers (Referer / User-Agent / cookies) that some CS3
 * providers require before their poster CDN will serve the image.
 * CloudStream carries these as SearchResponse.posterHeaders; Netvio's
 * image pipeline loads plain URLs, so the headers are registered here
 * keyed by the exact image URL and the Coil OkHttp interceptor in the
 * app module attaches them. Without this those posters 403 and the
 * card shows only the fallback initial.
 */
object ImageHeaderRegistry {
    private const val MAX_ENTRIES = 2000
    private val headersByUrl = ConcurrentHashMap<String, Map<String, String>>()

    fun register(url: String?, headers: Map<String, String>?) {
        val clean = url?.trim().orEmpty()
        if (clean.isEmpty() || headers.isNullOrEmpty()) return
        if (headersByUrl.size >= MAX_ENTRIES) headersByUrl.clear()
        headersByUrl[clean] = headers.filterKeys { it.isNotBlank() }
    }

    fun headersFor(url: String?): Map<String, String> =
        url?.let { headersByUrl[it] } ?: emptyMap()
}
