package com.netvio.core.cs3

import android.app.Activity
import android.content.Context
import com.netvio.core.logs.NetvioLog
import com.netvio.core.network.DohDns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/**
 * CS3 repo/plugin state and the public typed API over
 * [Cs3PluginHost]. Repo semantics ported from StremBox cs3.js:
 * canonical repo URLs, three repo.json shapes, plugin metadata
 * normalization, multi-repo plugins surviving a repo removal.
 *
 * State persists as one JSON document in the "cs3_state"
 * SharedPreferences; plugin files live in filesDir/cs3/<id>.cs3.
 * Errors return empty/null/Result.failure; nothing here crashes
 * the host app.
 */
object Cs3Manager {

    private data class ProviderRecord(
        val name: String,
        val lang: String?,
        val hasMainPage: Boolean,
        val supportedTypes: List<String>,
    )

    private data class PluginRecord(
        var id: String,
        var name: String,
        var version: Int,
        var installedVersion: Int?,
        var url: String,
        var iconUrl: String?,
        var description: String?,
        var language: String?,
        var repoUrls: List<String>,
        var installed: Boolean,
        var enabled: Boolean,
        var providers: List<ProviderRecord>,
        var disabledProviders: Set<String>,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()

    // Home rows re-fetch every enabled section on each load; a provider
    // main page can take tens of seconds, so page-1 sections are cached
    // briefly. Without this the home fetch timeout silently dropped
    // slow plugins' rows on every load.
    private data class MainPageCacheEntry(
        val atMs: Long,
        val sections: List<Cs3Section>,
    )

    private val mainPageCache =
        java.util.concurrent.ConcurrentHashMap<String, MainPageCacheEntry>()
    private val discovering = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    // In-flight main-page fetches run on the manager scope, detached
    // from the caller: home/catalog callers cap CS3 at 10-12s while a
    // slow provider legitimately needs the host's 45s section budget.
    // Cancelling the fetch at the caller cap meant it never finished,
    // never cached, and its rows never appeared on any load. Now the
    // caller still times out, but the fetch completes, fills the
    // cache + knownSections, and the next load paints from cache.
    private val mainPageInFlight =
        java.util.concurrent.ConcurrentHashMap<String, Deferred<List<Cs3Section>>>()
    // Bumped on every cache clear so a fetch started before a
    // provider/adult/install change cannot repopulate the cache
    // (or knownSections) with pre-change sections when it lands.
    private val mainPageGeneration =
        java.util.concurrent.atomic.AtomicInteger(0)

    private fun clearMainPageCache(pluginId: String? = null) {
        mainPageGeneration.incrementAndGet()
        if (pluginId == null) {
            mainPageCache.clear()
            mainPageInFlight.clear()
        } else {
            mainPageCache.keys.removeAll { it.startsWith("$pluginId|") }
            mainPageInFlight.keys.removeAll { it.startsWith("$pluginId|") }
        }
    }

    @Volatile private var appContext: Context? = null
    @Volatile private var initialized = false

    private var repoRecords: List<Cs3Repo> = emptyList()
    private var pluginRecords: List<PluginRecord> = emptyList()
    private var sectionRecords: List<Cs3CatalogSection> = emptyList()
    private var adult: Boolean = false

    private val _repos = MutableStateFlow<List<Cs3Repo>>(emptyList())
    val repos: StateFlow<List<Cs3Repo>> = _repos.asStateFlow()

    private val _plugins = MutableStateFlow<List<Cs3PluginState>>(emptyList())
    val plugins: StateFlow<List<Cs3PluginState>> = _plugins.asStateFlow()

    private val _knownSections =
        MutableStateFlow<List<Cs3CatalogSection>>(emptyList())
    val knownSections: StateFlow<List<Cs3CatalogSection>> =
        _knownSections.asStateFlow()

    // Bumped when a detached main-page fetch lands after outliving
    // the home/catalog caller caps (10-12s): those callers already
    // returned empty, so Home/Catalog need a signal to re-read the
    // now-filled cache instead of waiting for a manual refresh.
    private val _slowMainPageRevision = MutableStateFlow(0)
    val slowMainPageRevision: StateFlow<Int> =
        _slowMainPageRevision.asStateFlow()

    private val _adultContentEnabled = MutableStateFlow(false)
    val adultContentEnabled: StateFlow<Boolean> =
        _adultContentEnabled.asStateFlow()

    /** Light playback footprint: drop plugin loaders + page cache. */
    fun shedForPlayback() {
        runCatching {
            // Cancel detached fetches too, or one landing after the
            // unload reloads its plugin classloader for playback.
            val inFlight = mainPageInFlight.values.toList()
            clearMainPageCache()
            inFlight.forEach { it.cancel() }
        }
        runCatching { Cs3PluginHost.unloadAll() }
    }

    fun initialize(context: Context) {
        appContext = context.applicationContext
        Cs3PluginHost.init(context)
        synchronized(stateLock) {
            if (!initialized) {
                initialized = true
                loadStateLocked()
            }
            Cs3PluginHost.adultEnabled = adult
            publishLocked()
        }
        // Discovery used to run only once, at install. If it failed then
        // (site down, slow main page), the plugin's sections were never
        // known, so no home row and nothing to enable in Catalog
        // Manager. Retry for any installed plugin still missing them.
        scope.launch { runCatching { discoverMissingSections() } }
    }

    /** Fire-and-forget [discoverMissingSections] for non-suspend callers. */
    fun discoverMissingSectionsInBackground() {
        scope.launch { runCatching { discoverMissingSections() } }
    }

    /**
     * Runs section discovery for every installed, enabled plugin whose
     * main-page providers have no known sections yet. Safe to call
     * often; plugins already discovered are skipped.
     */
    suspend fun discoverMissingSections() {
        val targets = synchronized(stateLock) {
            pluginRecords.filter { record ->
                record.installed && record.enabled && (
                    record.providers.isEmpty() ||
                        record.providers.any { provider ->
                            provider.hasMainPage &&
                                providerEnabled(record, provider.name) &&
                                sectionRecords.none { section ->
                                    section.pluginId == record.id &&
                                        section.providerName.equals(
                                            provider.name, ignoreCase = true,
                                        )
                                }
                        }
                    )
            }.map { it.id }
        }
        for (pluginId in targets) {
            if (!discovering.add(pluginId)) continue
            try {
                discoverSections(pluginId)
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
            } catch (e: Exception) {
                android.util.Log.w(
                    "Cs3Manager", "section discovery failed for $pluginId", e,
                )
            } finally {
                discovering.remove(pluginId)
            }
        }
    }

    fun attachActivity(activity: Activity?) {
        Cs3PluginHost.attachActivity(activity)
    }

    fun setAdultContentEnabled(enabled: Boolean) {
        val changed = synchronized(stateLock) {
            val was = adult
            adult = enabled
            Cs3PluginHost.adultEnabled = enabled
            persistLocked()
            publishLocked()
            was != enabled
        }
        if (changed) {
            // Sections cached under the old adult gate (adult rows
            // present while now off, or missing while now on) must
            // not serve for the next 10 minutes.
            clearMainPageCache()
            scope.launch { runCatching { discoverMissingSections() } }
        }
    }

    // ---- state persistence -------------------------------------------

    private fun prefs() = appContext?.getSharedPreferences(
        "cs3_state", Context.MODE_PRIVATE,
    )

    private fun loadStateLocked() {
        val raw = runCatching { prefs()?.getString("state_v1", null) }
            .getOrNull() ?: return
        runCatching {
            val root = JSONObject(raw)
            adult = root.optBoolean("adult", false)
            repoRecords = root.optJSONArray("repos").toObjectList().mapNotNull {
                val url = canonicalRepoUrl(it.optString("url"))
                if (url.isEmpty()) null
                else Cs3Repo(url, it.optString("name").ifBlank { url })
            }.distinctBy { it.url }
            pluginRecords = root.optJSONArray("plugins").toObjectList()
                .mapNotNull { p ->
                    val id = p.optString("id").ifBlank { return@mapNotNull null }
                    PluginRecord(
                        id = id,
                        name = p.optString("name").ifBlank { id },
                        version = p.optInt("version", 0),
                        installedVersion = if (p.has("installedVersion") &&
                            !p.isNull("installedVersion")
                        ) p.optInt("installedVersion") else null,
                        url = p.optString("url"),
                        iconUrl = p.optString("iconUrl").ifBlank { null },
                        description = p.optString("description").ifBlank { null },
                        language = p.optString("language").ifBlank { null },
                        repoUrls = p.optJSONArray("repoUrls").toStringList()
                            .map { canonicalRepoUrl(it) }.filter { it.isNotEmpty() }
                            .ifEmpty {
                                listOfNotNull(
                                    canonicalRepoUrl(p.optString("repoUrl"))
                                        .ifBlank { null },
                                )
                            },
                        installed = p.optBoolean("installed", false),
                        enabled = p.optBoolean("enabled", true),
                        providers = p.optJSONArray("providers").toObjectList()
                            .mapNotNull { pr ->
                                val name = pr.optString("name")
                                if (name.isBlank()) null else ProviderRecord(
                                    name = name,
                                    lang = pr.optString("lang").ifBlank { null },
                                    hasMainPage = pr.optBoolean("hasMainPage", false),
                                    supportedTypes = pr.optJSONArray("types")
                                        .toStringList(),
                                )
                            },
                        disabledProviders = p.optJSONArray("disabledProviders")
                            .toStringList().toSet(),
                    )
                }.distinctBy { normId(it.id) }
            sectionRecords = root.optJSONArray("sections").toObjectList()
                .mapNotNull { s ->
                    val pluginId = s.optString("pluginId")
                    val providerName = s.optString("providerName")
                    val sectionName = s.optString("sectionName")
                    if (pluginId.isBlank() || providerName.isBlank() ||
                        sectionName.isBlank()
                    ) null else Cs3CatalogSection(
                        pluginId = pluginId,
                        pluginName = s.optString("pluginName"),
                        providerName = providerName,
                        sectionName = sectionName,
                    )
                }
        }
    }

    private fun persistLocked() {
        val root = JSONObject()
            .put("adult", adult)
            .put("repos", JSONArray().apply {
                repoRecords.forEach {
                    put(JSONObject().put("url", it.url).put("name", it.name))
                }
            })
            .put("plugins", JSONArray().apply {
                pluginRecords.forEach { p ->
                    put(JSONObject()
                        .put("id", p.id)
                        .put("name", p.name)
                        .put("version", p.version)
                        .put("installedVersion", p.installedVersion ?: JSONObject.NULL)
                        .put("url", p.url)
                        .put("iconUrl", p.iconUrl ?: "")
                        .put("description", p.description ?: "")
                        .put("language", p.language ?: "")
                        .put("repoUrls", JSONArray(p.repoUrls))
                        .put("installed", p.installed)
                        .put("enabled", p.enabled)
                        .put("providers", JSONArray().apply {
                            p.providers.forEach { pr ->
                                put(JSONObject()
                                    .put("name", pr.name)
                                    .put("lang", pr.lang ?: "")
                                    .put("hasMainPage", pr.hasMainPage)
                                    .put("types", JSONArray(pr.supportedTypes)))
                            }
                        })
                        .put("disabledProviders", JSONArray(p.disabledProviders.toList())))
                }
            })
            .put("sections", JSONArray().apply {
                sectionRecords.forEach { s ->
                    put(JSONObject()
                        .put("pluginId", s.pluginId)
                        .put("pluginName", s.pluginName)
                        .put("providerName", s.providerName)
                        .put("sectionName", s.sectionName))
                }
            })
        runCatching {
            prefs()?.edit()?.putString("state_v1", root.toString())?.apply()
        }
    }

    /**
     * Drops known sections whose owner can no longer serve them:
     * plugin removed/uninstalled/disabled, provider disabled, or the
     * provider vanished from an updated plugin. Without this the
     * Catalog Manager keeps listing (and Home keeps trying to fetch)
     * dead sections forever. Re-enabling re-discovers sections via
     * discoverMissingSections. Providers not yet discovered (empty
     * list) keep their sections.
     */
    private fun pruneSectionsLocked() {
        val byId = pluginRecords.associateBy { it.id }
        sectionRecords = sectionRecords.filter { section ->
            val record = byId[section.pluginId] ?: return@filter false
            if (!record.installed || !record.enabled) return@filter false
            if (record.providers.isEmpty()) return@filter true
            val provider = record.providers.firstOrNull {
                it.name.equals(section.providerName, ignoreCase = true)
            } ?: return@filter false
            providerEnabled(record, provider.name)
        }.distinctBy {
            "${it.pluginId}|${it.providerName.lowercase()}|" +
                it.sectionName.lowercase()
        }
    }

    private fun publishLocked() {
        pruneSectionsLocked()
        _repos.value = repoRecords
        _plugins.value = pluginRecords.map { it.toState() }
        _knownSections.value = sectionRecords
        _adultContentEnabled.value = adult
    }

    private fun PluginRecord.toState(): Cs3PluginState = Cs3PluginState(
        id = id,
        name = name,
        version = version,
        installedVersion = installedVersion,
        iconUrl = iconUrl,
        description = description,
        language = language,
        repoUrl = repoUrls.firstOrNull() ?: "",
        installed = installed,
        enabled = enabled,
        providers = providers.map { pr ->
            Cs3ProviderState(
                name = pr.name,
                lang = pr.lang,
                hasMainPage = pr.hasMainPage,
                supportedTypes = pr.supportedTypes,
                enabled = disabledProviders.none {
                    it.trim().equals(pr.name.trim(), ignoreCase = true)
                },
            )
        },
    )

    private fun JSONArray?.toObjectList(): List<JSONObject> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull { optJSONObject(it) }
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).mapNotNull {
            optString(it).ifBlank { null }
        }
    }

    private fun normId(id: String): String =
        id.trim().lowercase().replace(Regex("[^A-Za-z0-9._-]"), "_")

    // ---- repo URL / fetch ---------------------------------------------

    // Canonicalize repo URLs consistently: cloudstreamrepo://,
    // refs/heads/, trailing slashes, #fragments, and scheme/host
    // case collapse to one entry.
    private fun canonicalRepoUrl(rawUrl: String): String {
        var url = rawUrl.trim()
            .replace(
                Regex("^cloudstreamrepo://(?=https?://)", RegexOption.IGNORE_CASE),
                "",
            )
            .replace(Regex("^cloudstreamrepo://", RegexOption.IGNORE_CASE), "https://")
            .replace(Regex("#.*$"), "")
        if (url.isNotEmpty() && !Regex("^https?://", RegexOption.IGNORE_CASE)
                .containsMatchIn(url)
        ) {
            url = "https://" + url
        }
        if (url.isEmpty()) return ""
        url = url.replace(
            Regex(
                "^(https://raw\\.githubusercontent\\.com/[^/]+/[^/]+)/refs/heads/",
                RegexOption.IGNORE_CASE,
            ),
            "$1/",
        )
        return runCatching {
            val uri = URI(url)
            val path = (uri.rawPath ?: "").replace(Regex("/+$"), "")
            val query = uri.rawQuery?.let { "?$it" } ?: ""
            uri.scheme.lowercase() + "://" + uri.host.lowercase() +
                (if (uri.port > 0) ":${uri.port}" else "") + path + query
        }.getOrElse { url.replace(Regex("/+$"), "") }
    }

    private suspend fun fetchRepoJson(url: String, force: Boolean): Any =
        withContext(Dispatchers.IO) {
            // One 15s deadline for both attempts: without it a dead
            // repo host holds the fetch for its full timeout, then
            // the retry holds it again.
            val deadlineAt = System.currentTimeMillis() + 15000
            var lastErr: Throwable? = null
            for (attempt in 0 until 2) {
                val remaining = deadlineAt - System.currentTimeMillis()
                if (attempt > 0 && remaining < 3000) break
                try {
                    val client = DohDns.sharedBaseClient.newBuilder()
                        .callTimeout(
                            remaining.coerceAtLeast(1),
                            java.util.concurrent.TimeUnit.MILLISECONDS,
                        )
                        .build()
                    val request = okhttp3.Request.Builder()
                        .url(url)
                        .header("Accept", "application/json")
                        .apply {
                            if (force) header("Cache-Control", "no-cache")
                        }
                        .build()
                    val body = client.newCall(request).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            throw RepoHttpException(resp.code)
                        }
                        resp.body?.string() ?: error("Empty repo response")
                    }
                    val trimmed = body.trim()
                    return@withContext when {
                        trimmed.startsWith("[") -> JSONArray(trimmed)
                        trimmed.startsWith("{") -> JSONObject(trimmed)
                        else -> error("Invalid repo")
                    }
                } catch (e: Throwable) {
                    lastErr = e
                    // A definitive client error will not fix itself
                    // on retry.
                    if (e is RepoHttpException && e.code in 400 until 500) break
                }
            }
            throw lastErr ?: error("Fetch failed")
        }

    private class RepoHttpException(val code: Int) :
        Exception("HTTP $code")

    private data class FetchedRepo(val name: String, val plugins: List<JSONObject>)

    private suspend fun fetchRepo(rawUrl: String, force: Boolean): FetchedRepo {
        val url = canonicalRepoUrl(rawUrl)
        if (url.isEmpty()) error("Empty URL")
        return when (val data = fetchRepoJson(url, force)) {
            is JSONArray -> FetchedRepo(url, data.toObjectList())
            is JSONObject -> when {
                data.optJSONArray("plugins") != null -> FetchedRepo(
                    data.optString("name").ifBlank { url },
                    data.optJSONArray("plugins").toObjectList(),
                )
                data.optJSONArray("pluginLists") != null -> {
                    // Lists in parallel, relative URLs resolved
                    // against the repo URL.
                    val listUrls = data.optJSONArray("pluginLists")
                        .toStringList()
                        .map { URI(url).resolve(it).toString() }
                    val settled = coroutineScope {
                        listUrls.map { listUrl ->
                            async {
                                runCatching { fetchRepoJson(listUrl, force) }
                            }
                        }.awaitAll()
                    }
                    val all = mutableListOf<JSONObject>()
                    var lastErr: Throwable? = null
                    for (s in settled) {
                        s.onSuccess { value ->
                            if (value is JSONArray) {
                                all.addAll(value.toObjectList())
                            }
                        }.onFailure { lastErr = it }
                    }
                    // A failed plugin list must not save an empty
                    // repo that looks added but shows no plugins.
                    if (all.isEmpty()) {
                        throw lastErr ?: error("Repo has no plugins")
                    }
                    FetchedRepo(
                        data.optString("name").ifBlank { url },
                        all,
                    )
                }
                else -> error("Invalid repo")
            }
            else -> error("Invalid repo")
        }
    }

    private fun normalizePlugin(raw: JSONObject, repoUrl: String): PluginRecord {
        val name = raw.optString("name")
            .ifBlank { raw.optString("internalName") }
            .ifBlank { "Plugin" }
        return PluginRecord(
            id = raw.optString("internalName").ifBlank { name }
                .replace(Regex("[^A-Za-z0-9._-]"), "_"),
            name = name,
            version = raw.optInt("version", 0),
            installedVersion = null,
            url = raw.optString("url"),
            iconUrl = raw.optString("iconUrl").ifBlank { null },
            description = raw.optString("description").ifBlank { null },
            language = raw.optString("language").ifBlank { null },
            repoUrls = listOf(repoUrl),
            installed = false,
            enabled = true,
            providers = emptyList(),
            disabledProviders = emptySet(),
        )
    }

    suspend fun addRepo(url: String): Result<Unit> = addRepoInternal(url, false)

    private suspend fun addRepoInternal(
        rawUrl: String,
        force: Boolean,
    ): Result<Unit> {
        val url = canonicalRepoUrl(rawUrl)
        if (url.isEmpty()) return Result.failure(IllegalArgumentException("Empty URL"))
        val repo = try {
            fetchRepo(url, force)
        } catch (t: Throwable) {
            if (t is CancellationException &&
                !currentCoroutineContext().isActive
            ) {
                throw t
            }
            return Result.failure(t)
        }
        synchronized(stateLock) {
            val existingRepo = repoRecords.firstOrNull { it.url == url }
            repoRecords = if (existingRepo == null) {
                repoRecords + Cs3Repo(url, repo.name)
            } else if ((existingRepo.name.isBlank() || existingRepo.name == url) &&
                repo.name.isNotBlank() && repo.name != url
            ) {
                repoRecords.map {
                    if (it.url == url) it.copy(name = repo.name) else it
                }
            } else {
                repoRecords
            }
            val merged = pluginRecords.toMutableList()
            val seenKeys = mutableSetOf<String>()
            for (raw in repo.plugins) {
                val p = normalizePlugin(raw, url)
                // Exact duplicate listing in one repo: skip. Same
                // internalName with a different download URL is a
                // different plugin, not a duplicate.
                if (!seenKeys.add(normId(p.id) + "|" + p.url)) continue
                // Match the existing record for this plugin: same id
                // from this repo (normal refresh, URL may have moved
                // with a version bump), same download URL from
                // another repo (same plugin, second source), or a
                // previously hash-suffixed collision record from
                // this repo. A same-id record from a different repo
                // with a different URL is a collision: it must not
                // be overwritten or share the installed .cs3 file.
                var oldIndex = merged.indexOfFirst {
                    normId(it.id) == normId(p.id) &&
                        (url in it.repoUrls || it.url == p.url)
                }
                if (oldIndex < 0) {
                    oldIndex = merged.indexOfFirst {
                        it.id.startsWith(p.id + "-") &&
                            url in it.repoUrls && it.name == p.name
                    }
                }
                if (oldIndex < 0 &&
                    merged.any { normId(it.id) == normId(p.id) }
                ) {
                    val hash = java.security.MessageDigest
                        .getInstance("SHA-256")
                        .digest("$url|${p.url}|${p.id}".toByteArray())
                        .joinToString("") { "%02x".format(it) }
                        .take(8)
                    var candidate = p.id + "-" + hash
                    var suffix = 2
                    while (merged.any { normId(it.id) == normId(candidate) }) {
                        candidate = p.id + "-" + hash + "-" + suffix++
                    }
                    p.id = candidate
                }
                if (oldIndex >= 0) {
                    val old = merged[oldIndex]
                    // Refresh metadata; installed/enabled/providers
                    // and the disabled set survive a repo refresh.
                    old.version = p.version
                    old.url = p.url
                    old.name = p.name
                    old.iconUrl = p.iconUrl
                    old.description = p.description
                    old.language = p.language
                    old.repoUrls = (old.repoUrls + url).distinct()
                } else {
                    merged.add(p)
                }
            }
            pluginRecords = merged
            persistLocked()
            publishLocked()
        }
        return Result.success(Unit)
    }

    suspend fun removeRepo(url: String) {
        val canonical = canonicalRepoUrl(url)
        if (canonical.isEmpty()) return
        // Plugins that live only in this repo go with it (native
        // files, list entry, catalogs). A plugin also present in
        // another repo stays, pointed at the remaining repo.
        val doomed = synchronized(stateLock) {
            val remaining = repoRecords.map { it.url }
                .filter { it != canonical }.toSet()
            pluginRecords.filter { p ->
                canonical in p.repoUrls &&
                    p.repoUrls.none { it in remaining }
            }
        }
        doomed.forEach { p -> clearMainPageCache(p.id) }
        doomed.filter { it.installed }.forEach { p ->
            runCatching { Cs3PluginHost.remove(p.id) }
        }
        synchronized(stateLock) {
            repoRecords = repoRecords.filter { it.url != canonical }
            val remaining = repoRecords.map { it.url }.toSet()
            val gone = doomed.map { normId(it.id) }.toSet()
            pluginRecords = pluginRecords.mapNotNull { p ->
                when {
                    normId(p.id) in gone -> null
                    canonical in p.repoUrls -> {
                        p.repoUrls = p.repoUrls.filter { it in remaining }
                        p
                    }
                    else -> p
                }
            }
            sectionRecords = sectionRecords.filter {
                normId(it.pluginId) !in gone
            }
            persistLocked()
            publishLocked()
        }
    }

    suspend fun refreshRepos() {
        val current = synchronized(stateLock) { repoRecords }
        // All repos at once: checking updates otherwise pays every
        // repo's fetch latency in sequence. Failures keep the old
        // plugin metadata.
        coroutineScope {
            current.map { repo ->
                async { addRepoInternal(repo.url, true) }
            }.awaitAll()
        }
    }

    // ---- plugin install / toggles --------------------------------------

    suspend fun installPlugin(pluginId: String): Result<Unit> {
        val record = synchronized(stateLock) {
            pluginRecords.firstOrNull { it.id == pluginId }
        } ?: return Result.failure(IllegalArgumentException("Plugin not found"))
        val providers = try {
            Cs3PluginHost.install(record.id, record.name, record.url)
        } catch (t: Throwable) {
            if (t is CancellationException &&
                !currentCoroutineContext().isActive
            ) {
                throw t
            }
            return Result.failure(t)
        }
        // Updated plugin: sections cached from the old build (and
        // knownSections for providers it no longer ships, pruned on
        // publish) must not outlive the install.
        clearMainPageCache(pluginId)
        synchronized(stateLock) {
            val wasInstalled = record.installed
            record.installed = true
            if (!wasInstalled) record.enabled = true
            record.installedVersion = record.version
            record.providers = dedupeProviders(providers)
            persistLocked()
            publishLocked()
        }
        // Section discovery in the background so home catalogs can
        // list this plugin's sections without waiting on the user.
        scope.launch { runCatching { discoverSections(pluginId) } }
        return Result.success(Unit)
    }

    suspend fun removePlugin(pluginId: String) {
        clearMainPageCache(pluginId)
        runCatching { Cs3PluginHost.remove(pluginId) }
        synchronized(stateLock) {
            pluginRecords.firstOrNull { it.id == pluginId }?.let { p ->
                p.installed = false
                p.installedVersion = null
                p.providers = emptyList()
            }
            sectionRecords = sectionRecords.filter { it.pluginId != pluginId }
            persistLocked()
            publishLocked()
        }
    }

    fun setPluginEnabled(pluginId: String, enabled: Boolean) {
        synchronized(stateLock) {
            pluginRecords.firstOrNull { it.id == pluginId }?.enabled = enabled
            persistLocked()
            publishLocked()
        }
        clearMainPageCache(pluginId)
        if (enabled) {
            scope.launch { runCatching { discoverMissingSections() } }
        }
    }

    fun setProviderEnabled(pluginId: String, providerName: String, enabled: Boolean) {
        synchronized(stateLock) {
            pluginRecords.firstOrNull { it.id == pluginId }?.let { p ->
                p.disabledProviders = if (enabled) {
                    p.disabledProviders.filter {
                        !it.trim().equals(providerName.trim(), ignoreCase = true)
                    }.toSet()
                } else {
                    p.disabledProviders + providerName
                }
            }
            persistLocked()
            publishLocked()
        }
        clearMainPageCache(pluginId)
        if (enabled) {
            scope.launch { runCatching { discoverMissingSections() } }
        }
    }

    fun installedEnabledPlugins(): List<Cs3PluginState> =
        synchronized(stateLock) {
            pluginRecords.filter { it.installed && it.enabled }
                .map { it.toState() }
        }

    private fun dedupeProviders(
        providers: List<Cs3PluginHost.RawProvider>,
    ): List<ProviderRecord> {
        // Native can hand back the same provider twice; keep one
        // entry per name, preferring the main-page copy.
        val byName = linkedMapOf<String, ProviderRecord>()
        for (raw in providers) {
            if (raw.name.isBlank()) continue
            val key = raw.name.trim().lowercase()
            val record = ProviderRecord(
                raw.name, raw.lang, raw.hasMainPage, raw.supportedTypes,
            )
            val old = byName[key]
            if (old == null || (record.hasMainPage && !old.hasMainPage)) {
                byName[key] = record
            }
        }
        return byName.values.toList()
    }

    private fun findRecord(pluginId: String): PluginRecord? =
        synchronized(stateLock) {
            pluginRecords.firstOrNull { it.id == pluginId }
        }

    private fun providerEnabled(record: PluginRecord, providerName: String): Boolean =
        record.disabledProviders.none {
            it.trim().equals(providerName.trim(), ignoreCase = true)
        }

    private fun usableRecord(pluginId: String, providerName: String): PluginRecord? {
        val record = findRecord(pluginId) ?: return null
        if (!record.installed || !record.enabled) return null
        if (providerName.isNotBlank() && !providerEnabled(record, providerName)) {
            return null
        }
        return record
    }

    // ---- catalog / search / detail / links ------------------------------

    suspend fun discoverSections(pluginId: String) {
        val record = findRecord(pluginId) ?: return
        if (!record.installed || !record.enabled) return
        if (record.providers.isEmpty()) {
            val providers = try {
                Cs3PluginHost.providers(record.id, record.name)
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                return
            } catch (_: Throwable) {
                return
            }
            synchronized(stateLock) {
                record.providers = dedupeProviders(providers)
                persistLocked()
                publishLocked()
            }
        }
        val targets = synchronized(stateLock) {
            record.providers.filter {
                it.hasMainPage && providerEnabled(record, it.name)
            }.map { it.name }
        }
        for (providerName in targets) {
            // mainPage updates knownSections for that provider.
            try {
                mainPage(pluginId, providerName, 1)
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
            } catch (_: Throwable) {
                // One provider's discovery failure must not stop the rest.
            }
        }
    }

    suspend fun mainPage(
        pluginId: String,
        providerName: String,
        page: Int,
    ): List<Cs3Section> {
        val record = usableRecord(pluginId, providerName) ?: return emptyList()
        val cacheKey = "$pluginId|${providerName.lowercase()}|$page"
        mainPageCache[cacheKey]?.let { entry ->
            if (System.currentTimeMillis() - entry.atMs < 10 * 60_000L) {
                return entry.sections
            }
        }
        // Share one detached fetch per provider page (see
        // mainPageInFlight): concurrent home/catalog/discovery
        // callers join it instead of scraping the site in parallel,
        // and a caller-side timeout no longer kills the fetch.
        val generation = mainPageGeneration.get()
        val deferred = synchronized(mainPageInFlight) {
            mainPageInFlight[cacheKey] ?: scope.async {
                fetchMainPage(record, pluginId, providerName, page, cacheKey, generation)
            }.also { created ->
                mainPageInFlight[cacheKey] = created
                created.invokeOnCompletion {
                    mainPageInFlight.remove(cacheKey, created)
                }
            }
        }
        return deferred.await()
    }

    private suspend fun fetchMainPage(
        record: PluginRecord,
        pluginId: String,
        providerName: String,
        page: Int,
        cacheKey: String,
        generation: Int,
    ): List<Cs3Section> {
        val startedAt = System.currentTimeMillis()
        val sections = try {
            Cs3PluginHost.mainPage(pluginId, record.name, providerName, page)
        } catch (e: CancellationException) {
            // Detached scope: only an internal host timeout lands
            // here; there is no caller left to cancel into.
            android.util.Log.w(
                "Cs3Manager",
                "mainPage timed out for $providerName ($pluginId)",
                e,
            )
            return emptyList()
        } catch (t: Throwable) {
            android.util.Log.w(
                "Cs3Manager",
                "mainPage failed for $providerName ($pluginId)",
                t,
            )
            return emptyList()
        }
        // A provider/adult/install change landed while fetching:
        // these sections describe the old state, so they are
        // returned to the original awaiters but never cached or
        // recorded as known sections.
        if (sections.isNotEmpty() &&
            generation == mainPageGeneration.get()
        ) {
            mainPageCache[cacheKey] =
                MainPageCacheEntry(System.currentTimeMillis(), sections)
            if (System.currentTimeMillis() - startedAt > 10_000L) {
                _slowMainPageRevision.update { it + 1 }
            }
            synchronized(stateLock) {
                // Re-check under the lock: the toggle may have
                // published between the generation check and here.
                if (generation == mainPageGeneration.get() &&
                    usableRecord(pluginId, providerName) != null
                ) {
                    val fresh = sections.map { it.name }.distinct().map { name ->
                        Cs3CatalogSection(
                            pluginId = pluginId,
                            pluginName = record.name,
                            providerName = providerName,
                            sectionName = name,
                        )
                    }
                    sectionRecords = sectionRecords.filter {
                        !(it.pluginId == pluginId &&
                            it.providerName.equals(providerName, ignoreCase = true))
                    } + fresh
                    persistLocked()
                    publishLocked()
                }
            }
        }
        return sections
    }

    suspend fun search(
        pluginId: String,
        providerName: String,
        query: String,
        page: Int = 1,
    ): List<Cs3Item> {
        val record = usableRecord(pluginId, providerName) ?: return emptyList()
        return try {
            Cs3PluginHost.search(pluginId, record.name, providerName, query, page)
        } catch (e: CancellationException) {
            // Internal search-budget timeout reads as no results;
            // caller cancellation must propagate.
            if (!currentCoroutineContext().isActive) throw e
            emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    suspend fun searchAll(query: String): List<Cs3Item> {
        val targets = synchronized(stateLock) {
            pluginRecords.filter { it.installed && it.enabled }
                .flatMap { record ->
                    record.providers
                        .filter { providerEnabled(record, it.name) }
                        .map { record.id to it.name }
                }
        }
        if (targets.isEmpty()) return emptyList()
        val results = coroutineScope {
            targets.map { (pluginId, providerName) ->
                async { search(pluginId, providerName, query, 1) }
            }.awaitAll()
        }
        return results.flatten()
            .distinctBy { Triple(it.pluginId, it.providerName, it.url) }
    }

    suspend fun load(
        pluginId: String,
        providerName: String,
        url: String,
    ): Cs3Detail? {
        val record = usableRecord(pluginId, providerName) ?: return null
        return try {
            Cs3PluginHost.load(pluginId, record.name, providerName, url)
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            null
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun loadLinks(
        pluginId: String,
        providerName: String,
        data: String,
        onLink: (Cs3Link) -> Unit = {},
    ): List<Cs3Link> {
        val record = usableRecord(pluginId, providerName) ?: return emptyList()
        return try {
            Cs3PluginHost.loadLinks(pluginId, record.name, providerName, data, onLink)
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun openPluginSettings(pluginId: String) {
        // Nothing on this path may crash the app: host catches
        // sync + async dialog failures, this catches the rest.
        runCatching {
            val record = findRecord(pluginId)
            if (record == null) {
                Cs3PluginHost.settingsToast(
                    "Plugin settings unavailable: plugin not found",
                )
                return
            }
            scope.launch {
                runCatching {
                    Cs3PluginHost.openSettings(pluginId, record.name)
                }.onFailure { t ->
                    runCatching {
                        NetvioLog.app(
                            "E", "Cs3Settings",
                            "settings fail " + record.name + ": " +
                                t.javaClass.name + ": " + t.message,
                        )
                        t.stackTraceToString().lineSequence().take(40)
                            .forEach {
                                NetvioLog.app("E", "Cs3Settings", it)
                            }
                    }
                    Cs3PluginHost.settingsToast(
                        "Plugin settings unavailable",
                    )
                }
            }
        }
    }
}
