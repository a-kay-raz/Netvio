package com.netvio.core.cs3

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.content.res.Resources
import com.lagradost.api.setContext
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SettingsJson
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.initClient
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.plugins.PluginData
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.utils.extractorApis
import com.netvio.core.logs.NetvioLog
import com.netvio.core.network.DohDns
import com.netvio.core.util.ImageHeaderRegistry
import dalvik.system.DexClassLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.zip.ZipFile

/**
 * Typed CS3 (CloudStream) plugin host, ported from the StremBox
 * Cs3Host. Users add repos/providers themselves; nothing is
 * bundled. Plugin .cs3 files live in filesDir/cs3 and load via
 * DexClassLoader. Every entry point is failure-contained by the
 * caller (Cs3Manager); this object may throw.
 */
internal object Cs3PluginHost {

    internal data class RawProvider(
        val name: String,
        val lang: String?,
        val hasMainPage: Boolean,
        val supportedTypes: List<String>,
    )

    private class Loaded(
        val file: File,
        val instance: BasePlugin,
        val providers: List<MainAPI>,
        val loader: ClassLoader,
    )

    // Strong reference is essential: CloudStreamApp and setContext
    // both keep a WeakReference, so a GC'd identity context makes
    // plugin catalog/link calls fail with a null context.
    private class IdentityContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = "com.lagradost.cloudstream3"
        override fun getApplicationContext(): Context = this
    }

    private val loaded = linkedMapOf<String, Loaded>()
    // One global load lock, not per-plugin: loadPluginLocked diffs the
    // process-global APIHolder.allProviders and sets the global
    // PluginManager.currentlyLoading, so two different plugins loading
    // in parallel misattribute each other's providers.
    private val globalLoadLock = Any()
    // Serializes install/remove of the same plugin (shared tmp/bak paths).
    private val installLocks = ConcurrentHashMap<String, Mutex>()
    private val prepareLock = Any()
    private val linkScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var appContext: Context? = null
    @Volatile private var activityRef: WeakReference<Activity>? = null
    @Volatile private var identityContext: Context? = null
    @Volatile private var hostReady = false
    @Volatile private var extractorInitDone = false
    @Volatile var adultEnabled: Boolean = false

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun attachActivity(activity: Activity?) {
        activityRef = activity?.let { WeakReference(it) }
        if (activity != null) {
            runCatching { CommonActivity.setActivityInstance(activity) }
        }
    }

    private fun ctx(): Context =
        appContext ?: error("Cs3Manager.initialize(context) not called")

    private fun identity(): Context {
        identityContext?.let { return it }
        return synchronized(prepareLock) {
            identityContext ?: IdentityContext(ctx()).also { identityContext = it }
        }
    }

    fun pluginDir(): File = File(ctx().filesDir, "cs3").apply { mkdirs() }

    fun pluginFile(id: String): File =
        File(pluginDir(), id.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".cs3")

    /** Per-op host preparation: adult gate, identity context, NiceHttp client. */
    fun prepare() {
        val context = ctx()
        // Every op, not just first init: a Settings toggle must
        // take effect on the very next plugin call, no restart.
        // Some plugins check settingsForProvider.enableAdult and
        // throw "Content blocked by the NSFW filter" when off.
        runCatching {
            MainAPI.settingsForProvider = SettingsJson(enableAdult = adultEnabled)
        }
        val identity = identity()
        CloudStreamApp.context = identity
        setContext(WeakReference(identity))
        if (!hostReady) synchronized(prepareLock) {
            if (!hostReady) {
                // If init fails, do not mark ready; otherwise the
                // NiceHttp client is never created and every
                // catalog/link fetch keeps failing.
                val ok = runCatching { app.initClient(context) }.isSuccess
                // 30s, not 60: a dead/blocked host otherwise burns
                // a full minute per section connect. Plugins that
                // pass their own timeout keep it.
                runCatching { app.defaultTimeOut = 30L }
                hostReady = ok
            }
        }
    }

    // ---- install / remove -------------------------------------------

    private class PluginDownloadException(
        message: String,
        val retryable: Boolean,
    ) : Exception(message)

    private fun copyWithWatchdog(
        input: java.io.InputStream,
        outFile: File,
        expectedBytes: Long,
        minBytesPerSec: Long,
    ): Long {
        var total = 0L
        val startedAt = System.currentTimeMillis()
        val buf = ByteArray(32768)
        input.use { ins ->
            outFile.outputStream().use { outs ->
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    outs.write(buf, 0, n)
                    total += n
                    val elapsed = System.currentTimeMillis() - startedAt
                    // A connection crawling under the floor after
                    // 6s is aborted and retried fresh instead of
                    // trickling for minutes (per-connection repo
                    // host throttling).
                    if (elapsed > 6000 &&
                        total * 1000 / elapsed < minBytesPerSec &&
                        (expectedBytes < 0 || expectedBytes - total > 16384)
                    ) {
                        throw PluginDownloadException(
                            "Download slow " + (total * 1000 / elapsed) + " B/s",
                            true,
                        )
                    }
                }
            }
        }
        return total
    }

    private fun downloadPlugin(url: String, tmp: File, attempt: Int) {
        // Plugin download rides the app DoH client too: a blocked
        // repo host must resolve like catalogs do.
        val client = DohDns.sharedBaseClient.newBuilder()
            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(75, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        fun makeRequest(range: String?): okhttp3.Request {
            val builder = okhttp3.Request.Builder()
                .url(url)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36",
                )
                .header("Accept", "*/*")
                .apply { if (attempt > 1) header("Cache-Control", "no-cache") }
            if (range != null) builder.header("Range", range)
            return builder.build()
        }
        var expected = -1L
        var done = false
        tmp.delete()
        // Probe range support with one byte: a 206 reply carries
        // the total size for segmenting; a 200 reply is the whole
        // file and streams as-is.
        client.newCall(makeRequest("bytes=0-0")).execute().use { response ->
            if (!response.isSuccessful) {
                val retryable = response.code == 408 || response.code == 429 ||
                    response.code in 500..504
                throw PluginDownloadException(
                    "Download failed HTTP ${response.code}", retryable,
                )
            }
            if (response.code == 206) {
                expected = response.header("Content-Range")
                    ?.substringAfter('/')?.toLongOrNull() ?: -1L
            } else {
                val body = response.body ?: error("Download failed: empty body")
                expected = body.contentLength()
                copyWithWatchdog(body.byteStream(), tmp, expected, 4096)
                done = true
            }
        }
        if (!done && expected >= 131072) {
            // Parallel segments beat per-connection throttling.
            val segments = if (expected >= 262144) 8 else 4
            val partSize = (expected + segments - 1) / segments
            val pool = Executors.newFixedThreadPool(segments) { r ->
                Thread(r, "cs3-dl").apply { isDaemon = true }
            }
            try {
                val futures = (0 until segments).map { i ->
                    pool.submit(java.util.concurrent.Callable<Long> {
                        val start = i * partSize
                        val end = minOf(expected - 1, start + partSize - 1)
                        val part = File(tmp.parentFile, tmp.name + ".part" + i)
                        var lastErr: Throwable? = null
                        for (segAttempt in 1..2) {
                            try {
                                client.newCall(
                                    makeRequest("bytes=$start-$end"),
                                ).execute().use { resp ->
                                    if (resp.code != 206) {
                                        throw PluginDownloadException(
                                            "Range not honoured HTTP " + resp.code,
                                            true,
                                        )
                                    }
                                    val body = resp.body
                                        ?: error("Download failed: empty body")
                                    val got = copyWithWatchdog(
                                        body.byteStream(), part,
                                        end - start + 1, 1024,
                                    )
                                    if (got != end - start + 1) {
                                        throw PluginDownloadException(
                                            "Segment incomplete " + got +
                                                "/" + (end - start + 1),
                                            true,
                                        )
                                    }
                                }
                                lastErr = null
                                break
                            } catch (t: Throwable) {
                                lastErr = t
                                if (segAttempt < 2) Thread.sleep(500)
                            }
                        }
                        lastErr?.let { throw it }
                        end - start + 1
                    })
                }
                futures.forEach { it.get() }
                tmp.outputStream().use { outs ->
                    for (i in 0 until segments) {
                        val part = File(tmp.parentFile, tmp.name + ".part" + i)
                        part.inputStream().use { it.copyTo(outs) }
                    }
                }
                done = true
            } catch (e: java.util.concurrent.ExecutionException) {
                throw e.cause ?: e
            } finally {
                pool.shutdownNow()
                for (i in 0 until segments) {
                    File(tmp.parentFile, tmp.name + ".part" + i).delete()
                }
            }
        }
        if (!done) {
            client.newCall(makeRequest(null)).execute().use { response ->
                if (!response.isSuccessful) {
                    val retryable = response.code == 408 ||
                        response.code == 429 || response.code in 500..504
                    throw PluginDownloadException(
                        "Download failed HTTP ${response.code}", retryable,
                    )
                }
                val body = response.body ?: error("Download failed: empty body")
                if (expected < 0) expected = body.contentLength()
                copyWithWatchdog(body.byteStream(), tmp, expected, 4096)
            }
        }
        if (expected > 0 && tmp.length() != expected) {
            throw PluginDownloadException(
                "Download incomplete " + tmp.length() + "/" + expected, true,
            )
        }
        if (tmp.length() == 0L) {
            throw PluginDownloadException("Download failed: empty file", true)
        }
    }

    /** Download, validate, atomically swap (with .bak rollback), load to prove. */
    suspend fun install(id: String, name: String, url: String): List<RawProvider> =
        installLocks.computeIfAbsent(id) { Mutex() }.withLock {
            withContext(Dispatchers.IO) {
                prepare()
                require(url.startsWith("http://") || url.startsWith("https://")) {
                    "Invalid plugin URL"
                }
                val dest = pluginFile(id)
                val tmp = File(dest.parentFile, dest.name + ".tmp")
                val bak = File(dest.parentFile, dest.name + ".bak")
                // Auto-retry transient download failures; a genuine
                // invalid plugin (manifest/dex/class missing) is not
                // retried.
                var attempt = 0
                while (true) {
                    attempt++
                    try {
                        downloadPlugin(url, tmp, attempt)
                        // .cs3 = zip: manifest.json + classes.dex are
                        // both required, pluginClassName non-empty. A
                        // bad file must not kill the running plugin,
                        // so validate before swapping.
                        ZipFile(tmp).use { zip ->
                            val manifestEntry = zip.getEntry("manifest.json")
                                ?: error("Invalid plugin file: no manifest.json")
                            require(zip.getEntry("classes.dex") != null) {
                                "Invalid plugin file: no classes.dex"
                            }
                            val manifest = JSONObject(
                                zip.getInputStream(manifestEntry).bufferedReader().readText(),
                            )
                            require(manifest.optString("pluginClassName").isNotBlank()) {
                                "Invalid plugin file: no pluginClassName"
                            }
                        }
                        break
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        val retryable = when (t) {
                            is PluginDownloadException -> t.retryable
                            is java.util.zip.ZipException -> true
                            is java.io.IOException -> true
                            else -> false
                        }
                        if (!retryable || attempt >= 3) throw t
                        tmp.delete()
                        Thread.sleep(500)
                    }
                }
                // Swap + load under the global load lock so a parallel
                // providers() call cannot load the old/new file mid-swap
                // or observe the dest-missing window. Every rename is
                // checked: an unchecked dest->bak failure used to fall
                // into the rollback path, which deleted the still-good
                // old plugin and had no .bak to restore.
                synchronized(globalLoadLock) {
                    unload(id)
                    if (bak.exists()) {
                        bak.setWritable(true)
                        require(bak.delete()) { "Save failed: stale backup" }
                    }
                    val hadOld = dest.exists()
                    if (hadOld) {
                        dest.setWritable(true)
                        require(dest.renameTo(bak)) {
                            "Save failed: could not back up current plugin"
                        }
                    }
                    var swapped = false
                    try {
                        require(tmp.renameTo(dest)) { "Save failed" }
                        swapped = true
                        // Android 14+: a dynamically loaded dex must be
                        // read-only, otherwise loading fails.
                        dest.setReadOnly()
                        val loadedPlugin = loadPlugin(id, name, url)
                        bak.setWritable(true)
                        bak.delete()
                        rawProviders(loadedPlugin)
                    } catch (t: Throwable) {
                        // New plugin did not load: restore the old one.
                        // Only delete dest when it is the new file; when
                        // the tmp rename itself failed, dest is absent
                        // and the old plugin is the .bak.
                        unload(id)
                        if (swapped) {
                            dest.setWritable(true)
                            dest.delete()
                        } else {
                            tmp.delete()
                        }
                        if (hadOld && bak.exists()) {
                            if (bak.renameTo(dest)) {
                                dest.setReadOnly()
                            }
                            // Restore failed: keep the .bak on disk
                            // rather than deleting the only copy.
                        }
                        throw t
                    }
                }
            }
        }

    suspend fun remove(id: String) {
        installLocks.computeIfAbsent(id) { Mutex() }.withLock {
            withContext(Dispatchers.IO) {
                synchronized(globalLoadLock) {
                    unload(id)
                    val f = pluginFile(id)
                    f.setWritable(true)
                    f.delete()
                    File(f.parentFile, f.name + ".tmp").delete()
                    File(f.parentFile, f.name + ".bak").delete()
                    File(
                        pluginDir(),
                        "native/" + id.replace(Regex("[^A-Za-z0-9._-]"), "_"),
                    ).deleteRecursively()
                }
            }
        }
    }

    /** Shed loaded plugin classloaders for playback; providers() reloads on demand. */
    fun unloadAll() {
        val ids = synchronized(loaded) { loaded.keys.toList() }
        ids.forEach { runCatching { unload(it) } }
    }

    private fun unload(id: String) {
        // Same global lock as loading: unloading while another thread
        // is mid-load of this plugin would unregister providers the
        // load then re-registers into `loaded` after the remove.
        synchronized(globalLoadLock) {
            synchronized(loaded) { loaded.remove(id) }?.let { lp ->
                runCatching { lp.instance.beforeUnload() }
                lp.providers.forEach { api ->
                    runCatching { APIHolder.allProviders.remove(api) }
                    runCatching { APIHolder.removePluginMapping(api) }
                }
                PluginManager.unregister(lp.file.absolutePath)
            }
        }
    }

    // ---- plugin loading ----------------------------------------------

    private fun loadPlugin(id: String, name: String, url: String?): Loaded {
        // Load a plugin only once, and only one plugin at a time:
        // provider ownership is derived from the global APIHolder
        // diff, which is only sound when loads never overlap.
        synchronized(globalLoadLock) {
            synchronized(loaded) { loaded[id]?.let { return it } }
            return loadPluginLocked(id, name, url)
        }
    }

    // DEPRECATION: plugin Resources binding below needs the deprecated
    // Resources constructor (see comment at the call site).
    @Suppress("DEPRECATION")
    private fun loadPluginLocked(id: String, name: String, url: String?): Loaded {
        val context = ctx()
        val file = pluginFile(id)
        require(file.isFile) { "Plugin not installed" }
        if (file.canWrite()) file.setReadOnly()
        var hasResources = false
        val manifest = ZipFile(file).use { zip ->
            val entry = zip.getEntry("manifest.json") ?: error("No manifest.json")
            hasResources = zip.getEntry("resources.arsc") != null
            JSONObject(zip.getInputStream(entry).bufferedReader().readText())
        }
        val className = manifest.optString("pluginClassName")
            .ifBlank { error("No pluginClassName") }
        val nativeDir = extractNativeLibs(id, file)
        val optimizedDir = File(context.codeCacheDir, "cs3").apply { mkdirs() }
        val loader = DexClassLoader(
            file.absolutePath,
            optimizedDir.absolutePath,
            nativeDir?.absolutePath ?: context.applicationInfo.nativeLibraryDir,
            context.classLoader,
        )
        val cls = loader.loadClass(className)
        require(BasePlugin::class.java.isAssignableFrom(cls)) { "Not a CS3 plugin" }
        @Suppress("UNCHECKED_CAST")
        val instance = (cls as Class<out BasePlugin>)
            .getDeclaredConstructor().newInstance()
        instance.filename = file.absolutePath
        val identity = identity()
        CloudStreamApp.context = identity
        setContext(WeakReference(identity))
        if ((hasResources || manifest.optBoolean("requiresResources")) &&
            instance is Plugin
        ) {
            runCatching {
                val assets = AssetManager::class.java
                    .getDeclaredConstructor().newInstance()
                AssetManager::class.java
                    .getMethod("addAssetPath", String::class.java)
                    .invoke(assets, file.absolutePath)
                // Deprecated constructor is the only way to bind a
                // plugin-private AssetManager; createConfigurationContext
                // would share the app AssetManager and leak plugin assets.
                instance.resources = Resources(
                    assets,
                    context.resources.displayMetrics,
                    context.resources.configuration,
                )
            }
        }
        // Provider diffing: whatever appears in APIHolder during
        // load() (or is mapped to this file) belongs to this plugin.
        val before = APIHolder.allProviders.toSet()
        PluginManager.currentlyLoading = name
        PluginManager.register(
            PluginData(name, url, true, file.absolutePath, manifest.optInt("version", 0)),
            instance,
        )
        try {
            if (instance is Plugin) instance.load(identity) else instance.load()
        } catch (t: Throwable) {
            // A half-loaded plugin must not stay registered;
            // otherwise retries get duplicate/broken providers.
            PluginManager.unregister(file.absolutePath)
            APIHolder.allProviders.filter { it !in before }.forEach { api ->
                runCatching { APIHolder.allProviders.remove(api) }
                runCatching { APIHolder.removePluginMapping(api) }
            }
            runCatching { instance.beforeUnload() }
            throw t
        } finally {
            PluginManager.currentlyLoading = null
        }
        val providers = APIHolder.allProviders
            .filter { it !in before || it.sourcePlugin == file.absolutePath }
            .distinct()
        if (providers.isEmpty()) {
            PluginManager.unregister(file.absolutePath)
            runCatching { instance.beforeUnload() }
            error("Plugin loaded but no provider found")
        }
        providers.forEach { runCatching { it.init() } }
        // Keep the host extractor/provider map ready, otherwise
        // some plugins' loadExtractor calls return empty. Once
        // only: initAll re-inits every provider on every load.
        if (!extractorInitDone) {
            runCatching { extractorApis.size }
            runCatching { APIHolder.initAll() }
            extractorInitDone = true
        }
        val lp = Loaded(file, instance, providers, loader)
        synchronized(loaded) { loaded[id] = lp }
        return lp
    }

    private fun sha256Hex(input: java.io.InputStream): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(32768)
        input.use { ins ->
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                if (n > 0) digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun extractNativeLibs(id: String, file: File): File? {
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: return null
        val outDir = File(
            pluginDir(),
            "native/" + id.replace(Regex("[^A-Za-z0-9._-]"), "_"),
        )
        var found = false
        runCatching {
            ZipFile(file).use { zip ->
                val entries = zip.entries()
                val wanted = mutableSetOf<String>()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    if (e.isDirectory) continue
                    val parts = e.name.split('/')
                    // jni/<abi>/lib*.so or lib/<abi>/lib*.so
                    if (parts.size == 3 &&
                        (parts[0] == "jni" || parts[0] == "lib") &&
                        parts[1] == abi && parts[2].endsWith(".so")
                    ) {
                        outDir.mkdirs()
                        wanted.add(parts[2])
                        val out = File(outDir, parts[2])
                        // Replace on content hash, not size: an updated
                        // plugin shipping a same-size .so used to keep
                        // running the old native library forever.
                        val upToDate = out.isFile && e.size > 0 &&
                            out.length() == e.size &&
                            runCatching {
                                sha256Hex(out.inputStream()) ==
                                    sha256Hex(zip.getInputStream(e))
                            }.getOrDefault(false)
                        if (!upToDate) {
                            val tmpOut = File(outDir, parts[2] + ".tmp")
                            tmpOut.setWritable(true)
                            tmpOut.delete()
                            zip.getInputStream(e).use { input ->
                                tmpOut.outputStream().use { input.copyTo(it) }
                            }
                            out.setWritable(true)
                            out.delete()
                            if (!tmpOut.renameTo(out)) {
                                tmpOut.copyTo(out, overwrite = true)
                                tmpOut.delete()
                            }
                        }
                        out.setExecutable(true, false)
                        // Android 17: System.load of a writable
                        // .so fails; plugin libs stay read-only.
                        out.setReadOnly()
                        found = true
                    }
                }
                // Prune libs the updated plugin no longer ships, so a
                // renamed/removed .so cannot be loaded by name.
                if (found) {
                    outDir.listFiles()?.forEach { existing ->
                        if (existing.isFile && existing.name.endsWith(".so") &&
                            existing.name !in wanted
                        ) {
                            existing.setWritable(true)
                            existing.delete()
                        }
                    }
                }
            }
        }
        return if (found) outDir else null
    }

    private fun rawProviders(lp: Loaded): List<RawProvider> =
        lp.providers.map { api ->
            RawProvider(
                name = api.name,
                lang = api.lang,
                hasMainPage = api.hasMainPage,
                supportedTypes = api.supportedTypes.map { it.name },
            )
        }

    suspend fun providers(id: String, name: String): List<RawProvider> =
        withContext(Dispatchers.IO) {
            prepare()
            rawProviders(loadPlugin(id, name, null))
        }

    private suspend fun api(id: String, name: String, providerName: String): MainAPI {
        val lp = withContext(Dispatchers.IO) {
            prepare()
            loadPlugin(id, name, null)
        }
        lp.providers.firstOrNull { it.name == providerName }?.let { return it }
        // Named provider must match exactly: a single-provider
        // fallback would bypass the provider on/off switch.
        if (providerName.isBlank()) return lp.providers.first()
        error("Provider not found: $providerName")
    }

    private fun typeName(t: TvType?): String = when (t) {
        TvType.TvSeries, TvType.Anime, TvType.AsianDrama, TvType.Cartoon -> "series"
        else -> "movie"
    }

    /** Resolves protocol-relative and site-relative URLs some providers return. */
    private fun fixUrl(base: String?, url: String?): String? {
        val clean = url?.trim().orEmpty()
        if (clean.isEmpty()) return null
        if (clean.startsWith("http://") || clean.startsWith("https://") ||
            clean.startsWith("data:")
        ) return clean
        if (clean.startsWith("//")) return "https:$clean"
        val root = base?.trim().orEmpty()
        if (root.isEmpty()) return clean
        return try {
            java.net.URI(root).resolve(clean).toString()
        } catch (_: Exception) {
            clean
        }
    }

    private fun toItem(
        m: SearchResponse,
        pluginId: String,
        providerName: String,
        mainUrl: String? = null,
    ): Cs3Item {
        val poster = fixUrl(mainUrl, m.posterUrl)
        val headers = runCatching { m.posterHeaders }.getOrNull().orEmpty()
        ImageHeaderRegistry.register(poster, headers)
        return Cs3Item(
            pluginId = pluginId,
            providerName = providerName,
            name = m.name,
            url = fixUrl(mainUrl, m.url) ?: m.url,
            posterUrl = poster,
            type = typeName(m.type),
            year = when (m) {
                is MovieSearchResponse -> m.year
                is TvSeriesSearchResponse -> m.year
                is AnimeSearchResponse -> m.year
                else -> null
            },
            posterHeaders = headers,
        )
    }

    // ---- catalog / search / detail / links ---------------------------

    suspend fun mainPage(
        pluginId: String,
        pluginName: String,
        providerName: String,
        page: Int,
    ): List<Cs3Section> {
        val api = api(pluginId, pluginName, providerName)
        if (!api.hasMainPage) return emptyList()
        val pages = api.mainPage
        val targets = if (pages.isEmpty()) listOf(null) else pages
        // Cap one section at 45s: a provider asking 90s holds a
        // sequential catalog blank for that long. Overall deadline
        // is hard at 100s whatever the section timeouts add up to.
        val sectionTimeout = (api.getMainPageTimeoutMs ?: 45000L)
            .coerceIn(10000L, 45000L)
        val deadline = System.currentTimeMillis() + 100000L
        fun remainingMs(): Long =
            (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
        // Final rows in the provider's section order, not landing
        // order: parallel sections otherwise shuffle the catalog.
        val landedRows = arrayOfNulls<MutableList<Cs3Section>>(targets.size)
        fun landed(
            index: Int,
            data: com.lagradost.cloudstream3.MainPageData?,
            resp: com.lagradost.cloudstream3.HomePageResponse?,
        ) {
            resp ?: return
            val sections = resp.items.mapNotNull { list ->
                val items = list.list.map { toItem(it, pluginId, api.name, api.mainUrl) }
                if (items.isEmpty()) null
                else Cs3Section(
                    name = list.name.ifBlank { data?.name ?: api.name },
                    items = items,
                )
            }
            if (sections.isEmpty()) return
            synchronized(landedRows) {
                val slot = landedRows[index]
                    ?: mutableListOf<Cs3Section>().also { landedRows[index] = it }
                slot.addAll(sections)
            }
        }
        if (api.sequentialMainPage) {
            // Sequential providers come back blocked/empty from the
            // site when sections run in parallel (upstream rule).
            for ((index, data) in targets.withIndex()) {
                if (System.currentTimeMillis() > deadline) break
                val request = if (data == null) MainPageRequest("", "", false)
                else MainPageRequest(data.name, data.data, data.horizontalImages)
                // withTimeoutOrNull, not runCatching(withTimeout):
                // the section timeout yields null, but caller
                // cancellation must propagate instead of being
                // swallowed section after section.
                val resp = try {
                    withTimeoutOrNull(minOf(sectionTimeout, remainingMs())) {
                        api.getMainPage(page, request)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                landed(index, data, resp)
                val delayMs = if (page > 1) api.sequentialMainPageScrollDelay
                else api.sequentialMainPageDelay
                if (delayMs > 0 && index < targets.lastIndex) {
                    delay(minOf(delayMs, remainingMs()))
                }
            }
        } else {
            withTimeoutOrNull(remainingMs()) {
                coroutineScope {
                    val gate = Semaphore(4)
                    targets.mapIndexed { index, data ->
                        async {
                            gate.acquire()
                            try {
                                val request = if (data == null) {
                                    MainPageRequest("", "", false)
                                } else {
                                    MainPageRequest(
                                        data.name, data.data, data.horizontalImages,
                                    )
                                }
                                val resp = try {
                                    withTimeoutOrNull(
                                        minOf(sectionTimeout, remainingMs()),
                                    ) {
                                        api.getMainPage(page, request)
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Throwable) {
                                    null
                                }
                                landed(index, data, resp)
                            } finally {
                                gate.release()
                            }
                        }
                    }.awaitAll()
                }
            }
        }
        return landedRows.flatMap { it ?: emptyList() }
    }

    // Which search entry points the provider actually overrides.
    // Newer providers implement only the paged search(query, page)
    // (or only quickSearch); the base search(query) then returns
    // null and the plugin looks like it found nothing. Suspend
    // functions compile to a trailing Continuation parameter, so
    // arity tells them apart.
    private fun overridesSearch(api: MainAPI, name: String, params: Int): Boolean {
        var cls: Class<*>? = api.javaClass
        while (cls != null && cls != MainAPI::class.java) {
            if (cls.declaredMethods.any {
                    it.name == name && it.parameterTypes.size == params
                }
            ) {
                return true
            }
            cls = cls.superclass
        }
        return false
    }

    suspend fun search(
        pluginId: String,
        pluginName: String,
        providerName: String,
        query: String,
        page: Int,
    ): List<Cs3Item> {
        val api = api(pluginId, pluginName, providerName)
        val budget = (api.searchTimeoutMs ?: 45000L).coerceIn(10000L, 90000L)
        val paged = overridesSearch(api, "search", 3)
        val plain = overridesSearch(api, "search", 2)
        val quick = overridesSearch(api, "quickSearch", 2)
        // Page 2+ only makes sense through the paged entry point:
        // falling back to the unpaged search/quickSearch there
        // returns page 1 again as fake new results.
        if (page > 1 && !paged) return emptyList()
        val results = withTimeout(budget) {
            // Paged first when implemented (the current entry
            // point); plain next; quick-search-only last. Fall
            // through only to entry points the provider really
            // overrides, so a genuine no-result answer does not
            // scrape the site twice through base delegation.
            var found: List<SearchResponse>? = null
            if (paged) found = api.search(query, page)?.items
            if (page <= 1 && found.isNullOrEmpty() && plain) {
                found = api.search(query) ?: found
            }
            if (page <= 1 && found.isNullOrEmpty() && quick) {
                found = api.quickSearch(query) ?: found
            }
            if (page <= 1 && found == null && !paged && !plain && !quick) {
                found = api.search(query)
            }
            found
        } ?: emptyList()
        return results.map { toItem(it, pluginId, api.name, api.mainUrl) }
    }

    suspend fun load(
        pluginId: String,
        pluginName: String,
        providerName: String,
        url: String,
    ): Cs3Detail {
        val api = api(pluginId, pluginName, providerName)
        // 15s cap: detail loads running 40-48s under a 60-110s
        // budget starve the link picker; a load that slow serves
        // nobody.
        val baseTimeout = (api.loadTimeoutMs ?: 60000L).coerceIn(10000L, 110000L)
        val loadTimeout = minOf(baseTimeout, 15000L)
        val resp: LoadResponse = withTimeout(loadTimeout) { api.load(url) }
            ?: error("Nothing found")
        fun episode(e: com.lagradost.cloudstream3.Episode) = Cs3Episode(
            data = e.data,
            name = e.name,
            season = e.season,
            episode = e.episode,
            posterUrl = fixUrl(api.mainUrl, e.posterUrl),
            description = e.description,
        )
        val episodes: List<Cs3Episode>
        val dataUrl: String?
        when (resp) {
            is MovieLoadResponse -> {
                episodes = emptyList()
                dataUrl = resp.dataUrl
            }
            is LiveStreamLoadResponse -> {
                episodes = emptyList()
                dataUrl = resp.dataUrl
            }
            is TvSeriesLoadResponse -> {
                episodes = resp.episodes.map { episode(it) }
                dataUrl = null
            }
            is AnimeLoadResponse -> {
                episodes = resp.episodes.values.flatten().map { episode(it) }
                dataUrl = null
            }
            else -> {
                episodes = emptyList()
                dataUrl = resp.url
            }
        }
        if (resp.name.isBlank() && dataUrl.isNullOrBlank() && episodes.isEmpty()) {
            error("Empty details from " + api.name)
        }
        val detailPoster = fixUrl(api.mainUrl, resp.posterUrl)
        val detailBackground = fixUrl(
            api.mainUrl,
            runCatching { resp.backgroundPosterUrl }.getOrNull(),
        )
        val detailLogo = fixUrl(
            api.mainUrl,
            runCatching { resp.logoUrl }.getOrNull(),
        )
        val detailHeaders = runCatching { resp.posterHeaders }.getOrNull().orEmpty()
        ImageHeaderRegistry.register(detailPoster, detailHeaders)
        ImageHeaderRegistry.register(detailBackground, detailHeaders)
        ImageHeaderRegistry.register(detailLogo, detailHeaders)
        return Cs3Detail(
            name = resp.name,
            posterUrl = detailPoster,
            backgroundUrl = detailBackground,
            logoUrl = detailLogo,
            year = resp.year,
            plot = resp.plot,
            score = runCatching { resp.score?.toDouble() }.getOrNull(),
            durationMinutes = runCatching { resp.duration }.getOrNull(),
            tags = resp.tags ?: emptyList(),
            cast = runCatching {
                (resp.actors ?: emptyList()).mapNotNull { it.actor.name }
            }.getOrDefault(emptyList()),
            type = typeName(resp.type),
            dataUrl = dataUrl,
            episodes = episodes,
            recommendations = (resp.recommendations ?: emptyList())
                .map { toItem(it, pluginId, api.name, api.mainUrl) },
            posterHeaders = detailHeaders,
        )
    }

    suspend fun loadLinks(
        pluginId: String,
        pluginName: String,
        providerName: String,
        data: String,
        onLink: (Cs3Link) -> Unit,
    ): List<Cs3Link> {
        val api = api(pluginId, pluginName, providerName)
        val found = mutableListOf<Cs3Link>()
        val subs = mutableListOf<Cs3Subtitle>()
        // Stream links live as each extractor returns them, and run
        // loadLinks on a detached IO scope so a blocking extractor
        // call can never trap the caller past the deadline.
        val deadlineMs = (api.loadLinksTimeoutMs ?: 30000L)
            .coerceIn(15000L, 45000L)
        val returned = java.util.concurrent.atomic.AtomicBoolean(false)
        val job = linkScope.launch {
            try {
                api.loadLinks(
                    data,
                    false,
                    { sub ->
                        if (!returned.get()) {
                            synchronized(subs) {
                                val s = Cs3Subtitle(lang = sub.lang, url = sub.url)
                                if (s !in subs) subs.add(s)
                            }
                        }
                    },
                    { link ->
                        if (!returned.get()) {
                            val u = link.url.trim()
                            if (u.startsWith("http://") || u.startsWith("https://")) {
                                var emitRow: Cs3Link? = null
                                synchronized(found) {
                                    val headers = runCatching { link.getAllHeaders() }
                                        .getOrDefault(link.headers ?: emptyMap())
                                    val existingIdx = found.indexOfFirst { it.url == u }
                                    // Dedup by URL, keeping the copy
                                    // with the richest headers.
                                    if (existingIdx < 0 ||
                                        headers.size > found[existingIdx].headers.size
                                    ) {
                                        val row = Cs3Link(
                                            url = u,
                                            name = link.name,
                                            source = link.source,
                                            quality = link.quality,
                                            referer = link.referer,
                                            headers = headers,
                                            isM3u8 = link.isM3u8,
                                            isDash = link.isDash,
                                            subtitles = synchronized(subs) { subs.toList() },
                                        )
                                        if (existingIdx < 0) found.add(row)
                                        else found[existingIdx] = row
                                        emitRow = row
                                    }
                                }
                                emitRow?.let { row ->
                                    if (!returned.get()) runCatching { onLink(row) }
                                }
                            }
                        }
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Links already collected still return; a failure
                // with none reads as empty to the caller.
            }
        }
        try {
            val finished = withTimeoutOrNull(deadlineMs) {
                job.join()
                true
            } ?: false
            if (!finished) job.cancel()
        } catch (e: CancellationException) {
            // Caller cancelled: the detached extractor job must not
            // keep running (and emitting) behind its back.
            job.cancel()
            throw e
        } finally {
            returned.set(true)
        }
        val allSubs = synchronized(subs) { subs.toList() }
        return synchronized(found) { found.toList() }
            .map { it.copy(subtitles = allSubs) }
    }

    /** User-visible reason when plugin settings cannot open. */
    fun settingsToast(message: String) {
        val context = activityRef?.get() ?: appContext ?: return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching {
                android.widget.Toast.makeText(
                    context,
                    message,
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun failureReason(t: Throwable): String =
        generateSequence(t) { e -> e.cause }.take(3)
            .map { e -> e.message ?: e.javaClass.simpleName }
            .distinct().joinToString(" <- ")

    /** Full stack into App logs so a settings failure is diagnosable. */
    private fun logSettingsFailure(pluginName: String, t: Throwable) {
        runCatching {
            NetvioLog.app(
                "E", "Cs3Settings",
                "settings fail " + pluginName + ": " +
                    t.javaClass.name + ": " + t.message,
            )
            t.stackTraceToString().lineSequence().take(40)
                .forEach { NetvioLog.app("E", "Cs3Settings", it) }
        }
    }

    // ---- plugin settings safety ------------------------------------
    // No nested Looper.loop() guard: it hijacked the main message
    // queue for up to 15 minutes, so a settings press could freeze
    // the app until the system killed it (stuck, then close).
    // Safety is plain try/catch around open() +
    // executePendingTransactions() (synchronous dialog build
    // failures land there) plus fragment lifecycle callbacks that
    // log plugin fragment start/destroy to App logs. Nothing here
    // blocks or re-enters the main looper.
    private val mainHandler =
        android.os.Handler(android.os.Looper.getMainLooper())

    private fun hasPluginFragment(activity: Activity): Boolean {
        val fm = (activity as?
            androidx.fragment.app.FragmentActivity)
            ?.supportFragmentManager ?: return false
        val hostLoader = Cs3PluginHost::class.java.classLoader
        return runCatching {
            fm.fragments.any {
                it.javaClass.classLoader !== hostLoader
            }
        }.getOrDefault(false)
    }

    private fun dismissPluginFragments(activity: Activity) {
        val fm = (activity as?
            androidx.fragment.app.FragmentActivity)
            ?.supportFragmentManager ?: return
        val hostLoader = Cs3PluginHost::class.java.classLoader
        val pluginFragments = runCatching {
            fm.fragments.filter {
                it.javaClass.classLoader !== hostLoader
            }
        }.getOrDefault(emptyList())
        pluginFragments.forEach { frag ->
            runCatching {
                if (frag is androidx.fragment.app.DialogFragment) {
                    frag.dismissAllowingStateLoss()
                } else {
                    fm.beginTransaction().remove(frag)
                        .commitAllowingStateLoss()
                }
            }
        }
        runCatching { fm.executePendingTransactions() }
    }

    @Volatile private var settingsCallbacksFm:
        java.lang.ref.WeakReference<
            androidx.fragment.app.FragmentManager>? = null

    /** Log plugin settings fragment lifecycle; never throws. */
    private fun registerSettingsCallbacks(activity: Activity) {
        val fm = (activity as?
            androidx.fragment.app.FragmentActivity)
            ?.supportFragmentManager ?: return
        if (settingsCallbacksFm?.get() === fm) return
        settingsCallbacksFm = java.lang.ref.WeakReference(fm)
        val hostLoader = Cs3PluginHost::class.java.classLoader
        runCatching {
            fm.registerFragmentLifecycleCallbacks(
                object : androidx.fragment.app.FragmentManager
                    .FragmentLifecycleCallbacks() {
                    override fun onFragmentStarted(
                        fm: androidx.fragment.app.FragmentManager,
                        f: androidx.fragment.app.Fragment,
                    ) {
                        if (f.javaClass.classLoader === hostLoader) {
                            return
                        }
                        runCatching {
                            NetvioLog.app(
                                "I", "Cs3Settings",
                                "settings fragment started " +
                                    f.javaClass.name,
                            )
                        }
                    }

                    override fun onFragmentDestroyed(
                        fm: androidx.fragment.app.FragmentManager,
                        f: androidx.fragment.app.Fragment,
                    ) {
                        if (f.javaClass.classLoader === hostLoader) {
                            return
                        }
                        runCatching {
                            NetvioLog.app(
                                "I", "Cs3Settings",
                                "settings fragment destroyed " +
                                    f.javaClass.name,
                            )
                        }
                    }
                },
                true,
            )
        }
    }

    private fun installPluginFragmentFactory(activity: Activity) {
        val fm = (activity as?
            androidx.fragment.app.FragmentActivity)
            ?.supportFragmentManager ?: return
        if (fm.fragmentFactory is PluginFragmentFactory) return
        runCatching { fm.fragmentFactory = PluginFragmentFactory() }
    }

    private class PluginFragmentFactory :
        androidx.fragment.app.FragmentFactory() {
        override fun instantiate(
            classLoader: ClassLoader,
            className: String,
        ): androidx.fragment.app.Fragment {
            try {
                return super.instantiate(classLoader, className)
            } catch (t: Throwable) {
                val loaders = synchronized(loaded) {
                    loaded.values.map { it.loader }
                }
                for (loader in loaders) {
                    try {
                        return super.instantiate(loader, className)
                    } catch (_: Throwable) {
                        // Try the next plugin loader.
                    }
                }
                throw t
            }
        }
    }

    /** Open the plugin's own settings UI on the UI thread. */
    fun openSettings(pluginId: String, pluginName: String): Boolean {
        // prepare()/loadPlugin() can download and class-load;
        // never let that block the main thread (stuck -> ANR ->
        // app close). Callers already use IO; this keeps the
        // guarantee regardless of caller.
        if (android.os.Looper.myLooper() ==
            android.os.Looper.getMainLooper()
        ) {
            Thread { openSettings(pluginId, pluginName) }.start()
            return true
        }
        runCatching {
            NetvioLog.app("I", "Cs3Settings", "open " + pluginName)
        }
        val activity = activityRef?.get()
        if (activity == null) {
            settingsToast("Plugin settings unavailable: no active screen")
            return false
        }
        val lp = try {
            prepare()
            loadPlugin(pluginId, pluginName, null)
        } catch (t: Throwable) {
            logSettingsFailure(pluginName, t)
            settingsToast("Plugin settings unavailable: " + failureReason(t))
            return false
        }
        val open = (lp.instance as? Plugin)?.openSettings
        if (open == null) {
            settingsToast("This plugin has no settings")
            return false
        }
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) {
                return@runOnUiThread
            }
            // Plugins read CommonActivity.activity for their
            // dialog host; it can still point at a stale activity.
            CommonActivity.setActivityInstance(activity)
            installPluginFragmentFactory(activity)
            registerSettingsCallbacks(activity)
            runCatching {
                open(activity)
                // Plugin settings are usually a dialog fragment
                // shown with an async commit: force it now so the
                // dialog actually appears and a view-build failure
                // is caught here instead of crashing later on the
                // main thread.
                val fm = (activity as?
                    androidx.fragment.app.FragmentActivity)
                    ?.supportFragmentManager
                fm?.executePendingTransactions()
                runCatching {
                    NetvioLog.app(
                        "I", "Cs3Settings",
                        "open done " + pluginName +
                            " fragments=" +
                            (fm?.fragments?.size ?: -1),
                    )
                }
            }.onFailure {
                logSettingsFailure(pluginName, it)
                mainHandler.post { dismissPluginFragments(activity) }
                settingsToast(
                    "Plugin settings unavailable: " + failureReason(it),
                )
            }
            // Non-blocking check: did a plugin fragment actually
            // appear? Log only -- some plugins use a Compose
            // dialog instead of a fragment, so absence is not
            // treated as failure.
            mainHandler.postDelayed({
                runCatching {
                    NetvioLog.app(
                        "I", "Cs3Settings",
                        "settings check " + pluginName +
                            " pluginFragment=" +
                            hasPluginFragment(activity),
                    )
                }
            }, 1_200L)
        }
        return true
    }
}
