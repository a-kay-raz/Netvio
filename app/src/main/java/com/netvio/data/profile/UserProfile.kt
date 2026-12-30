package com.netvio.data.profile

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.ui.graphics.Color
import com.netvio.R
import com.netvio.ui.theme.PureWhite
import com.netvio.ui.theme.StarGold
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * Profile role types available in Netvio.
 */
@Serializable
enum class ProfileType(val displayName: String, val description: String) {
    ADMIN("Master", "Full administrative access & settings"),
    STANDARD("Standard", "Personal watchlists & recommendations"),
    KIDS("Kids", "Curated family & age-filtered catalog"),
    GUEST("Guest", "Temporary session without history"),
}

/**
 * Avatar preset definition for 4-column 2-row avatar selector.
 */
data class ProfileAvatarPreset(
    val id: String,
    val label: String,
    val assetPath: String = "profiles/$id.webp",
    val drawableRes: Int = R.drawable.avatar_retro_cinephile,
)

const val DEFAULT_AVATAR_ID = "default1"

val defaultAvatarPresets = listOf(
    ProfileAvatarPreset("default1", "Default 1"),
    ProfileAvatarPreset("default2", "Default 2"),
    ProfileAvatarPreset("default3", "Default 3"),
    ProfileAvatarPreset("default4", "Default 4"),
    ProfileAvatarPreset("default5", "Default 5"),
    ProfileAvatarPreset("default6", "Default 6"),
    ProfileAvatarPreset("default7", "Default 7"),
    ProfileAvatarPreset("default8", "Default 8"),
)

private val VALID_DEFAULT_AVATAR_IDS = defaultAvatarPresets.map { it.id }.toSet()

/**
 * Normalizes a profile avatar ID onto the current `default1..default8` asset set.
 * Preserves custom user photos (`custom:`, `file://`, `content://`, `/`).
 * Switches removed previous default presets (`avatar_1..avatar_8`, legacy names, blank/unknown) cleanly to `default1`.
 */
fun normalizeProfileAvatarId(rawId: String?): String {
    val trimmed = rawId?.trim().orEmpty()
    if (trimmed.isEmpty()) return DEFAULT_AVATAR_ID
    if (trimmed.startsWith("custom:") ||
        trimmed.startsWith("file://") ||
        trimmed.startsWith("content://") ||
        trimmed.startsWith("/")
    ) {
        return trimmed
    }
    val lower = trimmed.removeSuffix(".png").removeSuffix(".webp").lowercase()
    return if (lower in VALID_DEFAULT_AVATAR_IDS) lower else DEFAULT_AVATAR_ID
}

/**
 * Legacy avatar presets for backwards compatibility.
 */
enum class AvatarPreset(val id: String, val title: String, val drawableRes: Int) {
    NOIR("noir", "Noir Detective", R.drawable.avatar_noir),
    CYBER_PILOT("pilot", "Cyber Pilot", R.drawable.avatar_cyber_pilot),
    ANIME_HERO("anime", "Anime Hero", R.drawable.avatar_anime_hero),
    DIRECTOR("director", "Film Director", R.drawable.avatar_classic_director),
    PHANTOM("phantom", "Masked Phantom", R.drawable.avatar_phantom_warrior),
    CINEPHILE("cinephile", "3D Cinephile", R.drawable.avatar_retro_cinephile);

    companion object {
        fun fromId(id: String?): AvatarPreset {
            return entries.firstOrNull { it.id == id } ?: NOIR
        }
    }
}

/**
 * Avatar glow color helper mapping avatar preset IDs to vibrant ambient colors.
 */
fun getAvatarGlowColor(avatarId: String): Color {
    return when (normalizeProfileAvatarId(avatarId)) {
        "default1" -> Color(0xFFE50914) // Crimson
        "default2" -> Color(0xFF00E5FF) // Cyan
        "default3" -> Color(0xFFFF9100) // Amber
        "default4" -> Color(0xFFE040FB) // Neon Purple
        "default5" -> Color(0xFF00E676) // Emerald Green
        "default6" -> Color(0xFFFFD700) // Gold
        "default7" -> Color(0xFF3D5AFE) // Electric Blue
        "default8" -> Color(0xFFFF4081) // Hot Pink
        else -> Color(0xFFD4AF37) // Custom avatar ambient gold
    }
}

/**
 * SHA-256 PIN hashing helper for secure PIN storage.
 */
fun hashPin(pin: String): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(pin.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}

/**
 * Unified User Profile model for Netvio.
 */
@Serializable
data class UserProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val type: ProfileType = ProfileType.STANDARD,
    val isLocked: Boolean = false,
    val pin: String? = null,
    val pinHash: String? = null,
    val avatarId: String = DEFAULT_AVATAR_ID,
    val avatarPresetId: String = DEFAULT_AVATAR_ID,
    val avatarColorIndex: Int = 0,
    val isKids: Boolean = false,
    val equippedCosmetics: Map<String, String> = emptyMap(),
) {
    val isKidsProfile: Boolean get() = isKids || type == ProfileType.KIDS
    val isPinLocked: Boolean get() = isLocked && (!pin.isNullOrBlank() || !pinHash.isNullOrBlank())

    val avatarPreset: ProfileAvatarPreset
        get() = defaultAvatarPresets.find { it.id == avatarId } ?: defaultAvatarPresets.first()

    val legacyAvatarPreset: AvatarPreset
        get() = AvatarPreset.fromId(avatarPresetId)

    fun getAvatarColor(): Color = getAvatarGlowColor(avatarId)

    val initials: String
        get() = name.trim().split(" ")
            .filter { it.isNotEmpty() }
            .take(2)
            .map { it.first().uppercase() }
            .joinToString("")
            .ifEmpty { "U" }
}

/**
 * Core ProfileManager managing profile state and persistence.
 */
class ProfileManager private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences = appContext.getSharedPreferences("netvio_profiles", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private fun notifyProfileSync() {
        runCatching {
            com.netvio.data.sync.supabase.SupabaseSyncManager.getInstance(appContext).scheduleSync()
        }
    }

    fun getPendingDeletedProfileIds(): Set<String> {
        return prefs.getStringSet(KEY_DELETED_PROFILE_IDS, emptySet())?.toSet() ?: emptySet()
    }

    fun getPendingDirtyProfileIds(): Set<String> {
        return prefs.getStringSet(KEY_DIRTY_PROFILE_IDS, emptySet())?.toSet() ?: emptySet()
    }

    fun markProfilesDirty(ids: Set<String>) {
        val clean = ids.filter { it.isNotBlank() }.toSet()
        if (clean.isEmpty()) return
        val updated = getPendingDirtyProfileIds() + clean
        prefs.edit().putStringSet(KEY_DIRTY_PROFILE_IDS, updated).apply()
    }

    fun clearPendingDirtyProfileIds(ids: Set<String>) {
        if (ids.isEmpty()) return
        val current = getPendingDirtyProfileIds()
        if (current.none { it in ids }) return
        prefs.edit().putStringSet(KEY_DIRTY_PROFILE_IDS, current - ids).apply()
    }

    fun clearPendingDeletedProfileIds(ids: Set<String>) {
        if (ids.isEmpty()) return
        val updated = getPendingDeletedProfileIds() - ids
        prefs.edit().putStringSet(KEY_DELETED_PROFILE_IDS, updated).apply()
    }

    private fun addPendingDeletedProfileId(id: String) {
        if (id.isBlank() || id == "default_user") return
        val updatedDeleted = getPendingDeletedProfileIds() + id
        val updatedSynced = getSyncedProfileIds() - id
        prefs.edit()
            .putStringSet(KEY_DELETED_PROFILE_IDS, updatedDeleted)
            .putStringSet(KEY_SYNCED_PROFILE_IDS, updatedSynced)
            .apply()
    }

    private fun removePendingDeletedProfileId(id: String) {
        if (id.isBlank()) return
        val current = getPendingDeletedProfileIds()
        if (id in current) {
            prefs.edit().putStringSet(KEY_DELETED_PROFILE_IDS, current - id).apply()
        }
    }

    fun getSyncedProfileIds(): Set<String> {
        return prefs.getStringSet(KEY_SYNCED_PROFILE_IDS, emptySet())?.toSet() ?: emptySet()
    }

    fun markProfilesSynced(activeIds: Set<String>) {
        prefs.edit().putStringSet(KEY_SYNCED_PROFILE_IDS, activeIds.toSet()).apply()
    }

    private val _profiles = MutableStateFlow<List<UserProfile>>(emptyList())
    val profiles: StateFlow<List<UserProfile>> = _profiles.asStateFlow()

    private val _activeProfile = MutableStateFlow(
        UserProfile(id = "default_user", name = "Primary", avatarId = DEFAULT_AVATAR_ID, avatarPresetId = DEFAULT_AVATAR_ID, type = ProfileType.ADMIN)
    )
    val activeProfile: StateFlow<UserProfile> = _activeProfile.asStateFlow()

    private val _activeProfileId = MutableStateFlow("default_user")
    val activeProfileId: StateFlow<String> = _activeProfileId.asStateFlow()

    private val _unlockedProfileIds = MutableStateFlow<Set<String>>(emptySet())
    val unlockedProfileIds: StateFlow<Set<String>> = _unlockedProfileIds.asStateFlow()

    fun isProfileUnlocked(profileId: String): Boolean {
        val profile = _profiles.value.firstOrNull { it.id == profileId } ?: return true
        if (!profile.isPinLocked) return true
        return _unlockedProfileIds.value.contains(profileId)
    }

    fun unlockProfile(profileId: String) {
        _unlockedProfileIds.value = _unlockedProfileIds.value + profileId
    }

    fun lockProfile(profileId: String) {
        _unlockedProfileIds.value = _unlockedProfileIds.value - profileId
    }

    init {
        loadProfiles()
    }

    private fun loadProfiles() {
        val storedJson = prefs.getString(KEY_PROFILES, null)
        val rawList = if (!storedJson.isNullOrBlank()) {
            try {
                json.decodeFromString<List<UserProfile>>(storedJson)
            } catch (_: Exception) {
                defaultProfiles()
            }
        } else {
            defaultProfiles()
        }
        val normalizedList = rawList.map { prof ->
            val normProfileId = if (prof.id == "primary_profile") "default_user" else prof.id
            val normAvatar = normalizeProfileAvatarId(prof.avatarId.ifBlank { prof.avatarPresetId })
            prof.copy(
                id = normProfileId,
                avatarId = normAvatar,
                avatarPresetId = normAvatar,
            )
        }
        if (normalizedList != rawList) {
            saveProfiles(normalizedList)
        } else {
            _profiles.value = normalizedList
        }

        val activeId = (prefs.getString(KEY_ACTIVE_ID, normalizedList.firstOrNull()?.id ?: "default_user") ?: "default_user").let { if (it == "primary_profile") "default_user" else it }
        _activeProfileId.value = activeId
        _activeProfile.value = normalizedList.firstOrNull { it.id == activeId } ?: normalizedList.firstOrNull() ?: defaultProfiles().first()
    }

    private fun defaultProfiles(): List<UserProfile> {
        val defaults = listOf(
            UserProfile(id = "default_user", name = "Primary", avatarId = DEFAULT_AVATAR_ID, avatarPresetId = DEFAULT_AVATAR_ID, type = ProfileType.ADMIN)
        )
        saveProfiles(defaults)
        return defaults
    }

    private fun saveProfiles(list: List<UserProfile>) {
        prefs.edit().putString(KEY_PROFILES, json.encodeToString(list)).apply()
        val normalizedList = list.map { if (it.id == "primary_profile") it.copy(id = "default_user") else it }
        _profiles.value = normalizedList
    }

    fun switchProfile(profileId: String): Boolean {
        val target = _profiles.value.firstOrNull { it.id == profileId } ?: return false
        val previousId = _activeProfileId.value
        if (previousId != profileId) {
            _unlockedProfileIds.value = _unlockedProfileIds.value - previousId
        }
        _activeProfileId.value = profileId
        _activeProfile.value = target
        prefs.edit().putString(KEY_ACTIVE_ID, profileId).apply()
        return true
    }

    fun selectProfile(profileId: String): Boolean = switchProfile(profileId)

    fun updateProfile(updated: UserProfile): Boolean {
        val currentList = _profiles.value
        val index = currentList.indexOfFirst { it.id == updated.id }
        if (index == -1) return false
        val finalProfile = if (!updated.pin.isNullOrBlank()) {
            updated.copy(
                pin = null,
                pinHash = hashPin(updated.pin),
                isLocked = true
            )
        } else if (!updated.isLocked) {
            updated.copy(
                pin = null,
                pinHash = null,
                isLocked = false
            )
        } else {
            updated
        }
        val newList = currentList.toMutableList()
        newList[index] = finalProfile
        saveProfiles(newList)
        if (currentList[index] != finalProfile) {
            markProfilesDirty(setOf(finalProfile.id))
        }
        removePendingDeletedProfileId(finalProfile.id)
        if (_activeProfile.value.id == finalProfile.id) {
            _activeProfile.value = finalProfile
            if (finalProfile.isPinLocked) {
                unlockProfile(finalProfile.id)
            }
        }
        notifyProfileSync()
        return true
    }

    fun addProfile(
        name: String,
        avatarPresetId: String,
        avatarColorIndex: Int = 0,
        pin: String? = null,
        pinHash: String? = null,
        isKids: Boolean = false,
        type: ProfileType = if (isKids) ProfileType.KIDS else ProfileType.STANDARD
    ): UserProfile {
        val finalPinHash = if (!pin.isNullOrBlank()) hashPin(pin) else pinHash
        val newProfile = UserProfile(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifEmpty { "Profile" },
            avatarId = avatarPresetId,
            avatarPresetId = avatarPresetId,
            avatarColorIndex = avatarColorIndex,
            pin = null,
            pinHash = finalPinHash,
            isLocked = !finalPinHash.isNullOrBlank(),
            type = type,
            isKids = isKids || type == ProfileType.KIDS
        )
        val updated = _profiles.value + newProfile
        val dirtyIds = setOf(newProfile.id)
        saveProfiles(updated)
        markProfilesDirty(dirtyIds)
        updated.firstOrNull { it.id == _activeProfileId.value }?.let { activeUpdated ->
            _activeProfile.value = activeUpdated
        }
        removePendingDeletedProfileId(newProfile.id)
        notifyProfileSync()
        return newProfile
    }

    fun addProfile(profile: UserProfile): UserProfile {
        val finalProfile = if (!profile.pin.isNullOrBlank()) {
            profile.copy(
                pin = null,
                pinHash = hashPin(profile.pin),
                isLocked = true
            )
        } else {
            profile
        }
        val previousId = _activeProfileId.value
        if (previousId != finalProfile.id) {
            _unlockedProfileIds.value = _unlockedProfileIds.value - previousId
        }
        val updated = _profiles.value + finalProfile
        val dirtyIds = setOf(finalProfile.id)
        saveProfiles(updated)
        markProfilesDirty(dirtyIds)
        removePendingDeletedProfileId(finalProfile.id)
        _activeProfileId.value = finalProfile.id
        _activeProfile.value = finalProfile
        if (finalProfile.isPinLocked) {
            unlockProfile(finalProfile.id)
        }
        prefs.edit().putString(KEY_ACTIVE_ID, finalProfile.id).apply()
        notifyProfileSync()
        return finalProfile
    }

    /**
     * Sets the user-created profile as the initial main profile,
     * preserving any additional sub-profiles restored from cloud sync.
     */
    fun setInitialPrimaryProfile(
        name: String,
        avatarId: String,
        type: ProfileType,
        isLocked: Boolean,
        pin: String?,
        pinHash: String? = null
    ): UserProfile {
        val existingPrimary = _profiles.value.firstOrNull { it.id == "default_user" }
        val finalPinHash = when {
            !pin.isNullOrBlank() -> hashPin(pin)
            !pinHash.isNullOrBlank() -> pinHash
            isLocked -> existingPrimary?.pinHash
            else -> null
        }
        val cleanAvatarId = normalizeProfileAvatarId(avatarId)
        val mainProfile = UserProfile(
            id = "default_user",
            name = name.trim().ifEmpty { existingPrimary?.name ?: "Cinephile" },
            type = type,
            isLocked = isLocked && !finalPinHash.isNullOrBlank(),
            pin = null,
            pinHash = finalPinHash,
            avatarId = cleanAvatarId,
            avatarPresetId = cleanAvatarId,
            isKids = (type == ProfileType.KIDS)
        )
        // Preserve any cloud-restored non-default sub-profiles (excluding the default placeholder "cinema_user" if unedited)
        val additionalProfiles = _profiles.value
            .filter { it.id != "default_user" && it.id != "cinema_user" }
        val prevById = _profiles.value.associateBy { it.id }
        val newList = listOf(mainProfile) + additionalProfiles
        val dirtyIds = newList
            .filter { prevById[it.id] != it }
            .map { it.id }
            .toSet() + mainProfile.id
        saveProfiles(newList)
        markProfilesDirty(dirtyIds)
        _activeProfileId.value = mainProfile.id
        _activeProfile.value = mainProfile
        prefs.edit().putString(KEY_ACTIVE_ID, mainProfile.id).apply()
        return mainProfile
    }

    /**
     * Merges remote profiles pulled from Supabase Cloud Sync with local profiles.
     */
    fun mergeRemoteProfiles(
        remoteProfiles: List<com.netvio.core.sync.supabase.CloudUserProfile>,
        allowRemotePinClear: Boolean = false,
        skipRemoteOverwriteIds: Set<String> = emptySet()
    ) {
        if (remoteProfiles.isEmpty()) return
        val currentMap = _profiles.value.associateBy { it.id }.toMutableMap()
        val pendingDeleted = getPendingDeletedProfileIds()
        val protectedIds = pendingDeleted + skipRemoteOverwriteIds
        val previouslySynced = getSyncedProfileIds()
        val remoteIds = mutableSetOf<String>()
        val remoteActiveIds = mutableSetOf<String>()

        for (remote in remoteProfiles) {
            val normId = if (remote.profileId == "primary_profile") "default_user" else remote.profileId
            remoteIds.add(normId)
            // Preserve unsynced local profile edits & deletions instead of clobbering with stale server rows.
            if (normId in skipRemoteOverwriteIds) {
                continue
            }
            if (remote.isDeleted) {
                if (normId != "default_user") {
                    currentMap.remove(normId)
                }
                continue
            }
            if (normId != "default_user" && normId in pendingDeleted) {
                continue
            }
            remoteActiveIds.add(normId)
            val existing = currentMap[normId]
            val role = try {
                ProfileType.valueOf(remote.profileType.uppercase())
            } catch (_: Exception) {
                existing?.type ?: if (normId == "default_user") ProfileType.ADMIN else ProfileType.STANDARD
            }
            val resolvedAvatarId = normalizeProfileAvatarId(remote.avatarId.ifBlank { existing?.avatarId })
            val resolvedPinHash = if (allowRemotePinClear) {
                remote.pinHash?.takeIf { it.isNotBlank() }
            } else {
                remote.pinHash?.takeIf { it.isNotBlank() } ?: existing?.pinHash
            }
            currentMap[normId] = UserProfile(
                id = normId,
                name = remote.name.ifBlank { existing?.name ?: "Primary" },
                type = role,
                isLocked = !resolvedPinHash.isNullOrBlank(),
                pin = null,
                pinHash = resolvedPinHash,
                avatarId = resolvedAvatarId,
                avatarPresetId = resolvedAvatarId,
                avatarColorIndex = existing?.avatarColorIndex ?: 0,
                isKids = (role == ProfileType.KIDS)
            )
        }
        // Fallback reconciliation if server filtered out deleted profiles instead of returning tombstones
        for (syncedId in previouslySynced) {
            if (syncedId != "default_user" && syncedId !in remoteIds && syncedId !in protectedIds) {
                currentMap.remove(syncedId)
            }
        }
        markProfilesSynced(remoteActiveIds - skipRemoteOverwriteIds)

        val finalList = currentMap.values.toList().ifEmpty { defaultProfiles() }
        saveProfiles(finalList)
        val currentActiveId = _activeProfileId.value
        val resolvedActive = finalList.firstOrNull { it.id == currentActiveId } ?: finalList.first()
        _activeProfile.value = resolvedActive
        if (currentActiveId != resolvedActive.id) {
            _activeProfileId.value = resolvedActive.id
            prefs.edit().putString(KEY_ACTIVE_ID, resolvedActive.id).apply()
        }
    }

    /**
     * Atomically restores user profiles from a validated configuration backup.
     */
    fun restoreProfiles(list: List<UserProfile>, activeId: String? = null) {
        if (list.isEmpty()) return
        val normalized = list.map { prof ->
            val normAvatar = normalizeProfileAvatarId(prof.avatarId.ifBlank { prof.avatarPresetId })
            prof.copy(avatarId = normAvatar, avatarPresetId = normAvatar)
        }
        saveProfiles(normalized)
        markProfilesDirty(normalized.map { it.id }.toSet())
        val targetActive = if (activeId != null && normalized.any { it.id == activeId }) {
            activeId
        } else {
            normalized.first().id
        }
        switchProfile(targetActive)
    }

    fun deleteProfile(profileId: String): Boolean {
        if (_profiles.value.size <= 1) return false
        val normId = if (profileId == "primary_profile") "default_user" else profileId
        if (_profiles.value.none { it.id == normId }) return false
        val updated = _profiles.value.filter { it.id != normId }
        saveProfiles(updated)
        if (normId != "default_user") {
            addPendingDeletedProfileId(normId)
        }
        if (_activeProfile.value.id == normId) {
            switchProfile(updated.first().id)
        }
        notifyProfileSync()
        return true
    }

    fun verifyPin(profile: UserProfile, enteredPin: String): Boolean {
        if (!profile.isPinLocked) return true
        if (!profile.pinHash.isNullOrBlank()) {
            return hashPin(enteredPin) == profile.pinHash
        }
        if (!profile.pin.isNullOrBlank()) {
            return profile.pin == enteredPin
        }
        return false
    }

    companion object {
        private const val KEY_PROFILES = "profiles_list"
        private const val KEY_ACTIVE_ID = "active_profile_id"
        private const val KEY_DELETED_PROFILE_IDS = "deleted_profile_ids"
        private const val KEY_DIRTY_PROFILE_IDS = "dirty_profile_ids"
        private const val KEY_SYNCED_PROFILE_IDS = "synced_profile_ids"

        @Volatile
        private var instance: ProfileManager? = null

        fun getInstance(context: Context): ProfileManager {
            return instance ?: synchronized(this) {
                instance ?: ProfileManager(context.applicationContext).also {
                    instance = it
                    ProfileRepository.bindManager(it)
                }
            }
        }
    }
}

/**
 * Singleton repository matching Detroit's ProfileRepository API.
 */
object ProfileRepository {
    private var manager: ProfileManager? = null

    private val fallbackProfiles = listOf(
        UserProfile(id = "default_user", name = "Primary", avatarId = DEFAULT_AVATAR_ID, avatarPresetId = DEFAULT_AVATAR_ID)
    )
    private val _profiles = MutableStateFlow(fallbackProfiles)
    val profiles: StateFlow<List<UserProfile>>
        get() = manager?.profiles ?: _profiles.asStateFlow()

    private val _activeProfileId = MutableStateFlow("default_user")
    val activeProfileId: StateFlow<String>
        get() = manager?.activeProfileId ?: _activeProfileId.asStateFlow()

    fun bindManager(profileManager: ProfileManager) {
        manager = profileManager
    }

    fun initialize(context: Context) {
        ProfileManager.getInstance(context)
    }

    fun selectProfile(id: String) {
        manager?.switchProfile(id)
    }

    fun addProfile(profile: UserProfile) {
        manager?.addProfile(profile)
    }

    fun updateProfile(updated: UserProfile) {
        manager?.updateProfile(updated)
    }

    fun deleteProfile(id: String) {
        manager?.deleteProfile(id)
    }

    fun getActiveProfile(): UserProfile {
        return manager?.activeProfile?.value ?: fallbackProfiles.first()
    }

    fun getProfile(id: String): UserProfile? {
        return profiles.value.find { it.id == id }
    }

    val unlockedProfileIds: StateFlow<Set<String>>
        get() = manager?.unlockedProfileIds ?: MutableStateFlow(emptySet<String>()).asStateFlow()

    fun isProfileUnlocked(id: String): Boolean {
        return manager?.isProfileUnlocked(id) ?: true
    }

    fun unlockProfile(id: String) {
        manager?.unlockProfile(id)
    }

    fun lockProfile(id: String) {
        manager?.lockProfile(id)
    }

    fun verifyPin(profileId: String, pin: String): Boolean {
        val p = getProfile(profileId) ?: return false
        return manager?.verifyPin(p, pin) ?: (!p.isPinLocked || (!p.pinHash.isNullOrBlank() && hashPin(pin) == p.pinHash) || (!p.pin.isNullOrBlank() && p.pin == pin))
    }
}
