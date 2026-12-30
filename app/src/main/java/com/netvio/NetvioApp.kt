package com.netvio

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.allowHardware
import coil3.request.bitmapConfig
import coil3.request.crossfade
import com.netvio.core.addons.CatalogPreferenceProvider
import com.netvio.core.network.DohDns
import com.netvio.core.repository.ProviderRepository
import com.netvio.core.util.AppSessionManager
import com.netvio.data.preferences.PreferencesRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okio.Path.Companion.toOkioPath
import java.util.concurrent.TimeUnit

class NetvioApp : Application(), SingletonImageLoader.Factory {
    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    override fun onCreate() {
        super.onCreate()
        com.netvio.core.logs.NetvioLog.install(this)
        // Disable Compose Foundation 1.10.0 experimental ToolbarRequester context-menu path
        // to prevent IllegalStateException("ToolbarRequester is not initialized.") during
        // BasicTextField gesture cancellation / disposal (uses stable legacy TextToolbar).
        try {
            androidx.compose.foundation.ComposeFoundationFlags.isNewContextMenuEnabled = false
        } catch (_: Throwable) {}
        com.netvio.data.preferences.AppFontManager.restoreSync(this)
        // Lightweight non-blocking reference wiring on main thread
        com.netvio.core.util.TmdbBridge.initDiskCache(cacheDir)
        com.netvio.core.util.TmdbMediaExtrasClient.initDiskCache(cacheDir)
        com.netvio.core.util.TmdbBridge.configureStaticCatalog(com.netvio.core.BuildConfig.STATIC_CATALOG_BASE_URL)
        com.netvio.core.util.CatalogV2Client.configure(com.netvio.core.BuildConfig.STATIC_CATALOG_BASE_URL, cacheDir)
        com.netvio.core.cs3.Cs3Manager.initialize(this)
        com.netvio.core.addons.AddonRepository.getInstance(this)
        com.netvio.core.p2p.P2pStreamingEngine.initialize(this)
        // HeadlessWebResolver is created lazily on first use
        // (PlayerViewModel); instantiating it here only loaded its
        // class graph on the cold-start main thread.

        // Feed the saved Catalog Manager preferences into the home catalog
        // pipeline so Home reflects the user's row order, visibility and names.
        ProviderRepository.Default.catalogPreferenceProvider =
            CatalogPreferenceProvider {
                PreferencesRepository.getInstance(this@NetvioApp).getCatalogPreferences()
            }

        val appScope = CoroutineScope(Dispatchers.IO)

        // Offload blocking SharedPreferences, 50MB OkHttp disk cache creation, DNS prefetch,
        // and companion network callback registration off the cold-start UI thread
        appScope.launch {
            try {
                val prefs = getSharedPreferences("netvio_session", Context.MODE_PRIVATE)
                val nextIndex = prefs.getInt("launch_session_index", 0) + 1
                prefs.edit().putInt("launch_session_index", nextIndex).apply()
                AppSessionManager.initialize(nextIndex)
            } catch (_: Exception) {}

            try {
                DohDns.initHttpCache(cacheDir)
                DohDns.DEFAULT.prefetch(
                    "v3.sg.media-imdb.com",
                    "thearcreactorguy.github.io",
                    "image.tmdb.org",
                    "api.themoviedb.org",
                    "graphql.anilist.co"
                )
            } catch (_: Exception) {}

            try {
                com.netvio.core.p2p.P2pSettingsRepository.initialize(this@NetvioApp)
            } catch (_: Exception) {}

            try {
                com.netvio.data.tv.TvCompanionManager.getInstance(this@NetvioApp)
            } catch (_: Exception) {}

            try {
                com.netvio.data.badges.StreamBadgeManager.getInstance(this@NetvioApp).warmUp()
            } catch (_: Exception) {}

        }

        // Critical startup path: initialize addons immediately
        appScope.launch {
            // Disk scan, so it runs off the main thread instead of in onCreate.
            // Legacy sequential-stream cache dirs from the old
            // player stack: sweep them once, engines use their
            // own cache dirs now.
            try {
                cacheDir.listFiles()?.forEach { child ->
                    if (child.isDirectory &&
                        child.name.startsWith("seq_stream_")
                    ) {
                        child.deleteRecursively()
                    }
                }
            } catch (_: Throwable) {}
            try {
                com.netvio.core.addons.AddonRepository.getInstance(this@NetvioApp).initialize()
            } catch (_: Exception) {}

            launch(Dispatchers.IO) {
                // Non-critical: poster repair (database work) also waits for
                // the first frame.
                this@NetvioApp.awaitFirstFrame()
                try {
                    com.netvio.data.sync.MediaSyncManager.getInstance(this@NetvioApp)
                        .repairMissingLocalPosters()
                } catch (_: Exception) {}
            }
        }

        // Independent preference observers (P2P policy & Debrid)
        appScope.launch {
            try {
                val prefsRepo = PreferencesRepository.getInstance(this@NetvioApp)
                launch {
                    prefsRepo.p2pStreamsEnabled.collect { enabled ->
                        com.netvio.core.p2p.P2pSettingsRepository.setP2pEnabled(enabled)
                    }
                }
                launch {
                    kotlinx.coroutines.flow.combine(
                        prefsRepo.debridEnabled,
                        prefsRepo.activeDebridProvider,
                        prefsRepo.realDebridApiKey,
                        prefsRepo.allDebridApiKey,
                        prefsRepo.torBoxApiKey
                    ) { enabled, provider, rdKey, adKey, tbKey ->
                        if (!enabled) {
                            com.netvio.core.debrid.DebridManager.getInstance().setActiveProviders(emptyList())
                            return@combine
                        }
                        val pType = com.netvio.core.debrid.DebridProviderType.fromId(provider)
                        val key = when (pType) {
                            com.netvio.core.debrid.DebridProviderType.REAL_DEBRID -> rdKey
                            com.netvio.core.debrid.DebridProviderType.ALL_DEBRID -> adKey
                            com.netvio.core.debrid.DebridProviderType.TORBOX -> tbKey
                            com.netvio.core.debrid.DebridProviderType.NONE -> ""
                        }
                        if (pType != com.netvio.core.debrid.DebridProviderType.NONE && key.isNotBlank()) {
                            com.netvio.core.debrid.DebridManager.getInstance().setActiveProviders(
                                listOf(com.netvio.core.debrid.DebridManager.ActiveDebridProvider(pType, true))
                            )
                        } else {
                            com.netvio.core.debrid.DebridManager.getInstance().setActiveProviders(emptyList())
                        }
                    }.collect { }
                }
            } catch (_: Exception) {}
        }

        // Deferred pre-warm for Discover Sakura/Winter botanical atlas after startup completes
        CoroutineScope(Dispatchers.Default).launch {
            delay(2_500L)
            try {
                com.netvio.ui.recommender.SeasonalBotanicalAtlas.preloadAsync()
            } catch (_: Exception) {}
        }

        // Deferred smart cache maintenance: runs well after Home catalog & posters finish hydrating
        // so it NEVER competes with startup disk I/O or network fetches.
        appScope.launch {
            delay(20_000L)
            try {
                com.netvio.data.cache.AppCacheManager.runAutomaticMaintenance(this@NetvioApp)
            } catch (_: Exception) {}
        }
    }

    /**
     * Suspends until the splash ignition has finished (first frame shown),
     * or 15s at most so this work still runs if ignition never reports
     * finished. On a warm start ignition is already finished and this
     * returns immediately.
     */
    private suspend fun awaitFirstFrame() {
        try {
            withTimeoutOrNull(15_000L) {
                com.netvio.ui.splash.AppLaunchCoordinator.isIgnitionActive.first { !it }
            }
        } catch (_: Exception) {}
    }

    private val imageHttpClient by lazy {
        DohDns.sharedBaseClient.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .dispatcher(
                okhttp3.Dispatcher().apply {
                    maxRequests = 64
                    maxRequestsPerHost = 20
                }
            )
            .addInterceptor { chain ->
                val orig = chain.request()
                // CS3 posters whose CDN needs the provider's
                // Referer/User-Agent (posterHeaders) get them here.
                val posterHeaders = com.netvio.core.util.ImageHeaderRegistry
                    .headersFor(orig.url.toString())
                val withPosterHeaders = if (posterHeaders.isEmpty()) {
                    orig
                } else {
                    orig.newBuilder().apply {
                        posterHeaders.forEach { (name, value) ->
                            if (orig.header(name) == null) header(name, value)
                        }
                    }.build()
                }
                val req = if (withPosterHeaders.header("User-Agent") == null) {
                    withPosterHeaders.newBuilder()
                        .header(
                            "User-Agent",
                            "Mozilla/5.0 (Linux; Android 14; Pixel 8 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                        )
                        .build()
                } else {
                    withPosterHeaders
                }
                try {
                    val response = chain.proceed(req)
                    if (!response.isSuccessful && (response.code == 429 || response.code in 500..599)) {
                        response.close()
                        chain.proceed(req)
                    } else {
                        response
                    }
                } catch (e: java.io.IOException) {
                    if (chain.call().isCanceled()) throw e
                    chain.proceed(req)
                }
            }
            .build()
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader {
        return ImageLoader.Builder(context)
            .components {
                add(
                    OkHttpNetworkFetcherFactory(
                        callFactory = { imageHttpClient }
                    )
                )
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, 0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache").toOkioPath())
                    .maxSizeBytes(com.netvio.data.cache.AppCacheManager.getCoilDiskCacheCapBytes(this))
                    .build()
            }
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    allowHardware(true)
                } else {
                    bitmapConfig(Bitmap.Config.ARGB_8888)
                    allowHardware(false)
                }
            }
            .crossfade(220)
            .build()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Coil 3 trims memory proportionally on routine trim events.
        // Only clear the entire bitmap cache under extreme background eviction pressure
        // so browsing between Home, Details, Search, and Library never forces poster reloads.
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            runCatching {
                coil3.SingletonImageLoader.get(this).memoryCache?.clear()
            }
        }
    }
}
