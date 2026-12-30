package com.netvio.ui.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.netvio.core.addons.AddonRepository
import com.netvio.core.addons.AddonsUiState
import com.netvio.core.cs3.Cs3Manager
import com.netvio.core.cs3.Cs3PluginState
import com.netvio.core.cs3.Cs3Repo
import com.netvio.data.preferences.PreferencesRepository
import com.netvio.data.sync.supabase.SupabaseSyncManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Backs the "CS3 & Addons" settings page.
 *
 * CS3 state and actions delegate to [Cs3Manager]; Stremio addon management
 * (install by URL, enable/disable, remove, refresh) and the P2P stream
 * preference are kept from the previous plugins page unchanged.
 */
class Cs3AddonsViewModel(application: Application) : AndroidViewModel(application) {

    private val preferencesRepository = PreferencesRepository.getInstance(application)
    private val addonRepository = AddonRepository.getInstance(application)

    // CS3 state, straight from the manager.
    val cs3Repos: StateFlow<List<Cs3Repo>> = Cs3Manager.repos
    val cs3Plugins: StateFlow<List<Cs3PluginState>> = Cs3Manager.plugins
    val adultContentEnabled: StateFlow<Boolean> = Cs3Manager.adultContentEnabled

    val addonsUiState: StateFlow<AddonsUiState> = addonRepository.uiState

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _addingRepo = MutableStateFlow(false)
    val addingRepo: StateFlow<Boolean> = _addingRepo.asStateFlow()

    private val _installingPluginIds = MutableStateFlow<Set<String>>(emptySet())
    val installingPluginIds: StateFlow<Set<String>> = _installingPluginIds.asStateFlow()

    private val _refreshingAddonUrls = MutableStateFlow<Set<String>>(emptySet())
    val refreshingAddonUrls: StateFlow<Set<String>> = _refreshingAddonUrls.asStateFlow()

    val p2pStreamsEnabled: StateFlow<Boolean> = preferencesRepository.p2pStreamsEnabled
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            com.netvio.core.p2p.P2pSettingsRepository.isP2pEnabled()
        )

    val debridStreamsFirst: StateFlow<Boolean> = preferencesRepository.debridStreamsFirst
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), true)

    val hasActiveDebrid: StateFlow<Boolean> = combine(
        preferencesRepository.debridEnabled,
        preferencesRepository.activeDebridProvider,
        preferencesRepository.realDebridApiKey,
        preferencesRepository.allDebridApiKey,
        preferencesRepository.torBoxApiKey
    ) { enabled, provider, rdKey, adKey, tbKey ->
        enabled && provider != "NONE" && (rdKey.isNotBlank() || adKey.isNotBlank() || tbKey.isNotBlank())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    init {
        Cs3Manager.initialize(application)
        viewModelScope.launch {
            addonRepository.initialize()
        }
    }

    fun setP2pStreamsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setP2pStreamsEnabled(enabled)
            com.netvio.core.p2p.P2pSettingsRepository.setP2pEnabled(enabled)
            com.netvio.core.streams.StreamsRepository.clear()
            if (!enabled) {
                com.netvio.core.p2p.P2pStreamingEngine.shutdownForDisable()
            }
        }
    }

    // --- CS3 actions ---

    fun addRepo(url: String, onResult: (Boolean, String?) -> Unit) {
        viewModelScope.launch {
            val trimmed = url.trim()
            if (!trimmed.startsWith("http://", ignoreCase = true) &&
                !trimmed.startsWith("https://", ignoreCase = true) &&
                !trimmed.startsWith("cloudstreamrepo://", ignoreCase = true)
            ) {
                withContext(Dispatchers.Main) {
                    onResult(false, "Invalid URL: Must start with https:// or cloudstreamrepo://")
                }
                return@launch
            }
            _addingRepo.value = true
            val result = Cs3Manager.addRepo(trimmed)
            _addingRepo.value = false
            withContext(Dispatchers.Main) {
                if (result.isSuccess) {
                    onResult(true, trimmed)
                } else {
                    onResult(false, result.exceptionOrNull()?.message ?: "Failed to add repository")
                }
            }
        }
    }

    fun removeRepo(url: String) {
        viewModelScope.launch {
            Cs3Manager.removeRepo(url)
        }
    }

    fun refreshRepos() {
        viewModelScope.launch {
            Cs3Manager.refreshRepos()
        }
    }

    fun installPlugin(plugin: Cs3PluginState, onResult: (Boolean, String?) -> Unit) {
        viewModelScope.launch {
            _installingPluginIds.value = _installingPluginIds.value + plugin.id
            val result = Cs3Manager.installPlugin(plugin.id)
            _installingPluginIds.value = _installingPluginIds.value - plugin.id
            withContext(Dispatchers.Main) {
                if (result.isSuccess) {
                    onResult(true, plugin.name)
                } else {
                    onResult(false, result.exceptionOrNull()?.message ?: "Failed to install ${plugin.name}")
                }
            }
        }
    }

    fun removePlugin(pluginId: String) {
        viewModelScope.launch {
            Cs3Manager.removePlugin(pluginId)
        }
    }

    fun setPluginEnabled(pluginId: String, enabled: Boolean) {
        Cs3Manager.setPluginEnabled(pluginId, enabled)
    }

    fun setProviderEnabled(pluginId: String, providerName: String, enabled: Boolean) {
        Cs3Manager.setProviderEnabled(pluginId, providerName, enabled)
    }

    fun setAdultContentEnabled(enabled: Boolean) {
        Cs3Manager.setAdultContentEnabled(enabled)
    }

    fun openPluginSettings(pluginId: String) {
        Cs3Manager.openPluginSettings(pluginId)
    }

    /**
     * Refreshes CS3 repositories and all Stremio addons.
     */
    fun refreshAll(onResult: ((Boolean, String) -> Unit)? = null) {
        viewModelScope.launch {
            _isRefreshing.value = true
            try {
                Cs3Manager.refreshRepos()
                val currentAddons = addonRepository.uiState.value.addons
                val addonsRefreshed = coroutineScope {
                    currentAddons.map { addon ->
                        async(Dispatchers.IO) {
                            try {
                                addonRepository.refreshAddon(addon.manifestUrl)
                                1
                            } catch (e: Exception) {
                                android.util.Log.w("Cs3AddonsViewModel", "Failed to refresh addon: ${addon.manifestUrl}", e)
                                0
                            }
                        }
                    }.awaitAll().sum()
                }
                val summary = buildString {
                    append("CS3 repositories refreshed")
                    if (addonsRefreshed > 0) {
                        val addonWord = if (addonsRefreshed == 1) "addon" else "addons"
                        append(" and $addonsRefreshed $addonWord refreshed")
                    }
                }
                withContext(Dispatchers.Main) {
                    onResult?.invoke(true, summary)
                }
            } catch (e: Exception) {
                android.util.Log.e("Cs3AddonsViewModel", "Failed to refresh CS3 repositories and addons", e)
                withContext(Dispatchers.Main) {
                    onResult?.invoke(false, "Failed to refresh repositories and addons")
                }
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    // --- Stremio addon actions (unchanged behaviour) ---

    fun installAddon(url: String, onResult: (Boolean, String?) -> Unit) {
        viewModelScope.launch {
            val cleanUrl = url.trim()
            if (com.netvio.core.streams.StreamBadgeEngine.looksLikeBadgePackUrl(cleanUrl)) {
                val badgeRes = com.netvio.data.badges.StreamBadgeManager.getInstance(getApplication()).addOrUpdatePack(cleanUrl)
                withContext(Dispatchers.Main) {
                    if (badgeRes.isSuccess) {
                        onResult(true, badgeRes.getOrNull())
                    } else {
                        onResult(false, badgeRes.exceptionOrNull()?.message ?: "Could not install stream badge pack.")
                    }
                }
                return@launch
            }
            val res = addonRepository.installAddon(cleanUrl)
            if (res.isSuccess) {
                preferencesRepository.removePendingDeletedAddonUrl(cleanUrl)
                SupabaseSyncManager.getInstance(getApplication()).scheduleSync()
            } else if (!cleanUrl.contains("manifest.json", ignoreCase = true) &&
                (cleanUrl.endsWith(".json", ignoreCase = true) || cleanUrl.contains("github.com/", ignoreCase = true))
            ) {
                val badgeRes = com.netvio.data.badges.StreamBadgeManager.getInstance(getApplication()).addOrUpdatePack(cleanUrl)
                if (badgeRes.isSuccess) {
                    withContext(Dispatchers.Main) { onResult(true, badgeRes.getOrNull()) }
                    return@launch
                }
            }
            withContext(Dispatchers.Main) {
                if (res.isSuccess) {
                    onResult(true, res.getOrNull()?.manifest?.name)
                } else {
                    onResult(false, "Could not install addon. Check the URL and try again.")
                }
            }
        }
    }

    fun removeAddon(manifestUrl: String) {
        viewModelScope.launch {
            // Capture the addon's manifest id BEFORE removing it: Stremio
            // catalog keys are "<manifestId>:<type>:<catalogId>", so the id
            // is what maps the addon's catalogs to their saved preferences.
            // The installed list is the authority here — a failed manifest
            // refresh never removes the addon from it, so this cleanup can
            // only fire on a real removal, never on a transient failure.
            val manifestId = addonRepository.uiState.value.addons.firstOrNull {
                it.manifestUrl == manifestUrl ||
                    it.manifestUrl == AddonRepository.normalizeAddonUrl(manifestUrl)
            }?.manifest?.id
            addonRepository.removeAddon(manifestUrl)
            if (!manifestId.isNullOrBlank()) {
                preferencesRepository.removeCatalogPreferencesForManifestId(manifestId)
            }
            preferencesRepository.addPendingDeletedAddonUrl(manifestUrl, "stremio")
            SupabaseSyncManager.getInstance(getApplication()).scheduleSync()
        }
    }

    fun setDebridStreamsFirst(enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.setDebridStreamsFirst(enabled)
            com.netvio.core.streams.StreamsRepository.clear()
        }
    }

    fun moveAddonUp(manifestUrl: String) {
        viewModelScope.launch {
            addonRepository.moveAddon(manifestUrl, -1)
        }
    }

    fun moveAddonDown(manifestUrl: String) {
        viewModelScope.launch {
            addonRepository.moveAddon(manifestUrl, 1)
        }
    }

    fun toggleAddon(manifestUrl: String, enabled: Boolean) {
        viewModelScope.launch {
            addonRepository.toggleAddon(manifestUrl, enabled)
        }
    }

    fun refreshAddon(manifestUrl: String, onResult: ((Boolean, String) -> Unit)? = null) {
        viewModelScope.launch {
            _refreshingAddonUrls.value = _refreshingAddonUrls.value + manifestUrl
            try {
                addonRepository.refreshAddon(manifestUrl)
                withContext(Dispatchers.Main) {
                    onResult?.invoke(true, "Addon refreshed")
                }
            } catch (e: Exception) {
                android.util.Log.w("Cs3AddonsViewModel", "Failed to refresh addon: $manifestUrl", e)
                withContext(Dispatchers.Main) {
                    onResult?.invoke(false, "Could not refresh addon")
                }
            } finally {
                _refreshingAddonUrls.value = _refreshingAddonUrls.value - manifestUrl
            }
        }
    }

    /**
     * Refreshes all installed Stremio Addons.
     */
    fun updateAllAddons(onResult: ((Boolean, String) -> Unit)? = null) {
        viewModelScope.launch {
            _isRefreshing.value = true
            try {
                val currentAddons = addonRepository.uiState.value.addons
                var count = 0
                for (addon in currentAddons) {
                    try {
                        addonRepository.refreshAddon(addon.manifestUrl)
                        count++
                    } catch (e: Exception) {
                        android.util.Log.w("Cs3AddonsViewModel", "Failed to refresh addon ${addon.manifestUrl}", e)
                    }
                }
                withContext(Dispatchers.Main) {
                    val addonWord = if (count == 1) "addon" else "addons"
                    onResult?.invoke(true, "Refreshed $count $addonWord")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onResult?.invoke(false, "Failed to refresh addons")
                }
            } finally {
                _isRefreshing.value = false
            }
        }
    }
}
