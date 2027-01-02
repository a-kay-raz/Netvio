package com.netvio.core.streams

/**
 * Metadata-only wrong-link filter applied to every fetched stream
 * (addon, CS3, torrent) before it reaches the link box or player.
 * No network probing here: fetch speed stays unchanged. Title /
 * season / episode / year matching lives in MatchScorer; this
 * rejects links that are not real media at all.
 */
object StreamLinkValidator {

    // Embed/host pages, not direct media. An extractor result or
    // addon stream pointing at one of these without a media
    // extension is an HTML page the player cannot play.
    private val EMBED_HOSTS = listOf(
        "vidmoly", "streamtape", "filemoon", "doodstream", "dood.",
        "mixdrop", "voe.sx", "streamwish", "luluvdo", "vidsrc",
        "filelions", "streamruby", "uqload", "upstream.to",
        "fembed", "gounlimited", "netu.", "hqq.", "waaw.",
        "playtube", "vidoza", "clipwatching", "aparat.", "streamvid"
    )

    private val MEDIA_EXTENSIONS = listOf(
        ".m3u8", ".mpd", ".mp4", ".mkv", ".avi", ".mov", ".webm",
        ".ts", ".m4v", ".wmv", ".flv", ".mpg", ".mpeg", ".3gp"
    )

    private val PLACEHOLDER_HOSTS = listOf(
        "example.com", "example.org", "example.net", "placeholder",
        "your-server", "yourdomain", "domain.com", "test.com"
    )

    private val NON_MEDIA_WORDS = Regex(
        """\b(?:trailer|teaser|sample|promo|preview\s+clip|sneak\s+peek|behind\s+the\s+scenes|making\s+of|featurette)\b""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Returns a rejection reason, or null when the stream looks like
     * a real playable link. [requestedTitles] guards titles that
     * legitimately contain words like "Trailer" or "Sample".
     */
    fun rejectionReason(item: StreamItem, requestedTitles: Set<String> = emptySet()): String? {
        val url = item.url?.trim().orEmpty()
        val labelText = listOfNotNull(item.filename, item.title, item.name)
            .joinToString(" ")

        // Trailer / sample / promo clips are not the title.
        val titleHasWord = requestedTitles.any { NON_MEDIA_WORDS.containsMatchIn(it) }
        if (!titleHasWord && NON_MEDIA_WORDS.containsMatchIn(labelText)) {
            return "trailer/sample clip"
        }

        // Tiny files are samples or placeholders, not a movie/episode.
        parseSizeBytes(item.size)?.let { bytes ->
            if (bytes in 1 until 15L * 1024 * 1024) return "file too small (${item.size})"
        }

        if (item.isTorrentStream) {
            val hash = item.effectiveInfoHash
            if (hash.isNullOrBlank() || hash.all { it == '0' }) return "invalid torrent hash"
            return null
        }

        if (url.isBlank()) return "empty url"
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return "unsupported scheme"
        }
        val host = try {
            java.net.URI(url).host?.lowercase()
        } catch (_: Exception) {
            null
        } ?: return "unparseable url"
        if (host.isBlank() || !host.contains('.')) return "invalid host"
        if (PLACEHOLDER_HOSTS.any { hostMatches(host, it) }) return "placeholder host"
        if (lower.contains("about:blank") || lower.endsWith("/null") || lower.endsWith("/undefined")) {
            return "placeholder url"
        }

        val path = lower.substringBefore('?').substringBefore('#')
        val hasMediaExt = MEDIA_EXTENSIONS.any { path.endsWith(it) } ||
            lower.contains(".m3u8") || lower.contains(".mpd")
        if (!hasMediaExt && EMBED_HOSTS.any { hostMatches(host, it) }) {
            return "embed host page, not direct media"
        }
        return null
    }

    fun filterRealLinks(
        items: List<StreamItem>,
        requestedTitles: Set<String> = emptySet()
    ): List<StreamItem> = items.filter { rejectionReason(it, requestedTitles) == null }

    /**
     * Collapses duplicate links (same URL under different labels or
     * addons, same torrent swarm) keeping the best-scored copy.
     */
    fun dedupe(items: List<StreamItem>): List<StreamItem> {
        val best = LinkedHashMap<String, StreamItem>()
        for (item in items) {
            val key = dedupeKey(item) ?: continue
            val existing = best[key]
            if (existing == null ||
                item.matchScore > existing.matchScore ||
                (item.matchScore == existing.matchScore &&
                    (item.seeders ?: 0) > (existing.seeders ?: 0))
            ) {
                best[key] = item
            }
        }
        return best.values.toList()
    }

    fun dedupeKey(item: StreamItem): String? {
        item.effectiveInfoHash?.takeIf { it.isNotBlank() }?.let { hash ->
            return "torrent:${hash.lowercase()}:${item.fileIdx ?: -1}"
        }
        val url = item.playableDirectUrl ?: return null
        val normalized = try {
            val uri = java.net.URI(url)
            val scheme = uri.scheme?.lowercase() ?: "https"
            val host = uri.host?.lowercase() ?: return url.substringBefore('#')
            val port = if (uri.port == -1 || uri.port == 80 || uri.port == 443) "" else ":${uri.port}"
            val path = (uri.rawPath ?: "").trimEnd('/')
            val query = uri.rawQuery?.let { "?$it" } ?: ""
            "$scheme://$host$port$path$query"
        } catch (_: Exception) {
            url.substringBefore('#')
        }
        return "url:$normalized"
    }

    /**
     * Host match without substring false positives ("test.com" must
     * not reject latest.com/contest.com, "dood." must not reject
     * adood.example): a dotted entry matches the domain or a
     * subdomain of it; a bare/trailing-dot entry matches one whole
     * DNS label.
     */
    private fun hostMatches(host: String, entry: String): Boolean {
        val labels = host.split('.')
        return when {
            entry.endsWith(".") -> entry.dropLast(1) in labels
            entry.contains('.') -> host == entry || host.endsWith(".$entry")
            else -> entry in labels ||
                labels.any { it.contains(entry) && entry in PLACEHOLDER_WORDS }
        }
    }

    private val PLACEHOLDER_WORDS = setOf("placeholder", "your-server", "yourdomain")

    private fun parseSizeBytes(size: String?): Long? {
        if (size.isNullOrBlank()) return null
        val match = Regex("""([\d.,]+)\s*(TB|GB|MB|TiB|GiB|MiB|KB)""", RegexOption.IGNORE_CASE)
            .find(size) ?: return null
        val value = parseSizeNumber(match.groupValues[1]) ?: return null
        val multiplier = when (match.groupValues[2].lowercase()) {
            "tb", "tib" -> 1024.0 * 1024 * 1024 * 1024
            "gb", "gib" -> 1024.0 * 1024 * 1024
            "mb", "mib" -> 1024.0 * 1024
            else -> 1024.0
        }
        return (value * multiplier).toLong()
    }

    /** "1,024" = thousands grouping; "1,5" = decimal comma. */
    private fun parseSizeNumber(raw: String): Double? {
        val token = raw.trim().trim('.', ',')
        if (token.isEmpty()) return null
        val normalized = when {
            Regex("""^\d{1,3}(,\d{3})+(\.\d+)?$""").matches(token) ->
                token.replace(",", "")
            token.contains(',') && !token.contains('.') ->
                token.replace(',', '.')
            else -> token.replace(",", "")
        }
        return normalized.toDoubleOrNull()
    }
}
