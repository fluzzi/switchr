package com.switchr.app.mru

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.switchr.app.trigger.EdgeExclusionMode
import com.switchr.app.trigger.PinnedSetBinding
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first

object MruPreferencesCodec {
    val KEY_MRU_ENTRIES: Preferences.Key<String> = stringPreferencesKey("mru_entries_v1")
    val KEY_PINNED_SHARED: Preferences.Key<String> = stringPreferencesKey("pinned_shared_v1")
    val KEY_PINNED_LEFT: Preferences.Key<String> = stringPreferencesKey("pinned_left_v1")
    val KEY_PINNED_RIGHT: Preferences.Key<String> = stringPreferencesKey("pinned_right_v1")
    val KEY_PINNED_SET_BINDING: Preferences.Key<String> = stringPreferencesKey("pinned_set_binding_v1")
    val KEY_BLACKLIST: Preferences.Key<Set<String>> = stringSetPreferencesKey("blacklist_v1")
    val KEY_EDGE_EXCLUSIONS: Preferences.Key<String> = stringPreferencesKey("edge_exclusions_v1")

    private val urlEncoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val urlDecoder: Base64.Decoder = Base64.getUrlDecoder()

    private fun encodeB64(value: String): String =
        urlEncoder.encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun decodeB64(encoded: String): String =
        String(urlDecoder.decode(encoded), StandardCharsets.UTF_8)

    internal fun encodeMruEntries(entries: List<MruEntry>): String =
        MruPersistedState.normalizeMruEntries(entries).joinToString(separator = "\n") { entry ->
            "${encodeB64(entry.packageName)}:${encodeB64(entry.activityName.orEmpty())}:${entry.lastActiveEpochMs}"
        }

    internal fun decodeMruEntries(raw: String?): List<MruEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        val decoded = ArrayList<MruEntry>()
        for (line in raw.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split(':', limit = 4)
            if (parts.size != 3) continue
            runCatching {
                val pkg = decodeB64(parts[0])
                val act = decodeB64(parts[1]).ifEmpty { null }
                val ts = parts[2].trim().toLong()
                MruEntry(
                    packageName = pkg,
                    activityName = act,
                    lastActiveEpochMs = ts,
                )
            }.getOrNull()?.let(decoded::add)
        }
        return MruPersistedState.normalizeMruEntries(decoded)
    }

    internal fun encodePinnedList(items: List<PinnedItemSpec>): String =
        items.joinToString(separator = "\n") { item ->
            "${encodeB64(item.packageName)}:${encodeB64(item.secondaryPackageName.orEmpty())}:${encodeB64(item.activityName.orEmpty())}"
        }

    internal fun decodePinnedList(raw: String?): List<PinnedItemSpec> {
        if (raw.isNullOrBlank()) return emptyList()
        val decoded = ArrayList<PinnedItemSpec>()
        for (line in raw.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split(':', limit = 4)
            if (parts.size != 3) continue
            runCatching {
                val pkg = decodeB64(parts[0])
                val secondary = decodeB64(parts[1]).ifEmpty { null }
                val act = decodeB64(parts[2]).ifEmpty { null }
                PinnedItemSpec(
                    packageName = pkg,
                    secondaryPackageName = secondary,
                    activityName = act,
                )
            }.getOrNull()?.let(decoded::add)
        }
        return decoded
    }

    internal fun encodePinnedSetBinding(binding: PinnedSetBinding): String = binding.name

    internal fun decodePinnedSetBinding(raw: String?): PinnedSetBinding {
        val token = raw?.trim().orEmpty()
        return PinnedSetBinding.entries.firstOrNull { it.name == token } ?: PinnedSetBinding.SHARED
    }

    internal fun encodeBlacklist(packages: Set<String>): Set<String> {
        if (packages.isEmpty()) return emptySet()
        val normalized = LinkedHashSet<String>(packages.size)
        for (pkg in packages) {
            if (pkg.isNotBlank() && pkg == pkg.trim()) {
                normalized.add(pkg)
            }
        }
        return java.util.Set.copyOf(normalized)
    }

    internal fun decodeBlacklist(raw: Set<String>?): Set<String> {
        if (raw.isNullOrEmpty()) return emptySet()
        val decoded = LinkedHashSet<String>(raw.size)
        for (pkg in raw) {
            if (pkg.isNotBlank() && pkg == pkg.trim()) {
                decoded.add(pkg)
            }
        }
        return java.util.Set.copyOf(decoded)
    }

    internal fun encodeEdgeExclusions(exclusions: Map<String, EdgeExclusionMode>): String =
        exclusions.entries
            .asSequence()
            .filter { (pkg, mode) ->
                pkg.isNotBlank() && pkg == pkg.trim() && mode != EdgeExclusionMode.NONE
            }
            .joinToString(separator = "\n") { (pkg, mode) ->
                "${encodeB64(pkg)}:${mode.name}"
            }

    internal fun decodeEdgeExclusions(raw: String?): Map<String, EdgeExclusionMode> {
        if (raw.isNullOrBlank()) return emptyMap()
        val decoded = LinkedHashMap<String, EdgeExclusionMode>()
        for (line in raw.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split(':', limit = 3)
            if (parts.size != 2) continue
            runCatching {
                val pkg = decodeB64(parts[0])
                require(pkg.isNotBlank() && pkg == pkg.trim())
                val modeName = parts[1].trim()
                val mode = EdgeExclusionMode.entries.first { it.name == modeName }
                if (mode != EdgeExclusionMode.NONE) {
                    pkg to mode
                } else {
                    null
                }
            }.getOrNull()?.let { (pkg, mode) ->
                decoded[pkg] = mode
            }
        }
        return java.util.Map.copyOf(decoded)
    }

    fun decodeState(prefs: Preferences): MruPersistedState = MruPersistedState(
        mruEntries = decodeMruEntries(prefs[KEY_MRU_ENTRIES]),
        pinnedApps = PinnedAppsConfig(
            sharedPinned = decodePinnedList(prefs[KEY_PINNED_SHARED]),
            leftPinned = decodePinnedList(prefs[KEY_PINNED_LEFT]),
            rightPinned = decodePinnedList(prefs[KEY_PINNED_RIGHT]),
        ),
        pinnedSetBinding = decodePinnedSetBinding(prefs[KEY_PINNED_SET_BINDING]),
        blacklistedPackages = decodeBlacklist(prefs[KEY_BLACKLIST]),
        edgeExclusions = decodeEdgeExclusions(prefs[KEY_EDGE_EXCLUSIONS]),
    )

    fun writeState(prefs: MutablePreferences, state: MruPersistedState) {
        prefs[KEY_MRU_ENTRIES] = encodeMruEntries(state.mruEntries)
        prefs[KEY_PINNED_SHARED] = encodePinnedList(state.pinnedApps.sharedPinned)
        prefs[KEY_PINNED_LEFT] = encodePinnedList(state.pinnedApps.leftPinned)
        prefs[KEY_PINNED_RIGHT] = encodePinnedList(state.pinnedApps.rightPinned)
        prefs[KEY_PINNED_SET_BINDING] = encodePinnedSetBinding(state.pinnedSetBinding)
        prefs[KEY_BLACKLIST] = encodeBlacklist(state.blacklistedPackages)
        prefs[KEY_EDGE_EXCLUSIONS] = encodeEdgeExclusions(state.edgeExclusions)
    }

    fun writeMruEntries(prefs: MutablePreferences, entries: List<MruEntry>) {
        prefs[KEY_MRU_ENTRIES] = encodeMruEntries(entries)
    }
}

class DataStoreMruPersistence(
    private val dataStore: DataStore<Preferences>,
) : MruPersistenceStore {
    override suspend fun readState(): MruPersistedState {
        val prefs = dataStore.data.first()
        return MruPreferencesCodec.decodeState(prefs)
    }

    override suspend fun writeState(state: MruPersistedState) {
        dataStore.edit { prefs ->
            MruPreferencesCodec.writeState(prefs, state)
        }
    }

    override suspend fun writeMruEntries(entries: List<MruEntry>) {
        dataStore.edit { prefs ->
            MruPreferencesCodec.writeMruEntries(prefs, entries)
        }
    }
}

fun createFileBackedMruDataStore(
    file: File,
    scope: CoroutineScope,
): DataStore<Preferences> = PreferenceDataStoreFactory.create(
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
    scope = scope,
    produceFile = {
        file.parentFile?.mkdirs()
        file
    },
)
