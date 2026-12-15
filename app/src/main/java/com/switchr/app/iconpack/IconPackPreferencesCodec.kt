package com.switchr.app.iconpack

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first

object IconPackPreferencesCodec {
    val KEY_ACTIVE_ICON_PACK: Preferences.Key<String> = stringPreferencesKey("active_icon_pack_v1")
    val KEY_THEMED_MONOCHROME: Preferences.Key<Boolean> = booleanPreferencesKey("themed_monochrome_fallback_v1")
    val KEY_APP_OVERRIDES: Preferences.Key<String> = stringPreferencesKey("app_icon_overrides_v1")
    val KEY_ICON_SHAPE_PRESET: Preferences.Key<String> = stringPreferencesKey("icon_shape_preset_v1")
    val KEY_CUSTOM_CORNER_FAMILY: Preferences.Key<String> = stringPreferencesKey("icon_shape_custom_family_v1")
    val KEY_CUSTOM_CORNERS_LINKED: Preferences.Key<Boolean> = booleanPreferencesKey("icon_shape_custom_linked_v1")
    val KEY_CUSTOM_CORNER_GLOBAL: Preferences.Key<Float> = floatPreferencesKey("icon_shape_custom_global_v1")
    val KEY_CUSTOM_CORNER_TL: Preferences.Key<Float> = floatPreferencesKey("icon_shape_custom_tl_v1")
    val KEY_CUSTOM_CORNER_TR: Preferences.Key<Float> = floatPreferencesKey("icon_shape_custom_tr_v1")
    val KEY_CUSTOM_CORNER_BR: Preferences.Key<Float> = floatPreferencesKey("icon_shape_custom_br_v1")
    val KEY_CUSTOM_CORNER_BL: Preferences.Key<Float> = floatPreferencesKey("icon_shape_custom_bl_v1")
    val KEY_LEGACY_RESHAPE_MODE: Preferences.Key<String> = stringPreferencesKey("legacy_icon_reshape_mode_v1")

    private const val KIND_PACK = "PACK"
    private const val KIND_SYS = "SYS"

    private val urlEncoder: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
    private val urlDecoder: Base64.Decoder = Base64.getUrlDecoder()

    private fun encodeB64(value: String): String =
        urlEncoder.encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun decodeB64(encoded: String): String =
        String(urlDecoder.decode(encoded), StandardCharsets.UTF_8)

    internal fun encodeOverrides(overrides: Map<NormalizedComponent, AppIconOverride>): String =
        overrides.entries.joinToString(separator = "\n") { (component, override) ->
            val compB64 = encodeB64(component.flattened)
            when (override) {
                is AppIconOverride.CustomPackDrawable ->
                    "$compB64:$KIND_PACK:${encodeB64(override.packPackageName)}:${encodeB64(override.drawableName)}"
                AppIconOverride.ForceSystemDefault ->
                    "$compB64:$KIND_SYS::"
            }
        }

    internal fun decodeOverrides(raw: String?): Map<NormalizedComponent, AppIconOverride> {
        if (raw.isNullOrBlank()) return emptyMap()
        val decoded = LinkedHashMap<NormalizedComponent, AppIconOverride>()
        for (line in raw.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split(':', limit = 5)
            if (parts.size != 4) continue
            runCatching {
                val compRaw = decodeB64(parts[0])
                val parsed = ComponentInfoParser.parse(compRaw) as? ParsedComponentTarget.Exact
                    ?: return@runCatching null
                when (parts[1].trim()) {
                    KIND_PACK -> {
                        val packPkg = decodeB64(parts[2]).trim()
                        val drawableName = ComponentInfoParser.normalizeDrawableIdentifier(decodeB64(parts[3]))
                            ?: return@runCatching null
                        if (packPkg.isEmpty()) return@runCatching null
                        parsed.component to AppIconOverride.CustomPackDrawable(
                            packPackageName = packPkg,
                            drawableName = drawableName,
                        )
                    }
                    KIND_SYS -> {
                        parsed.component to AppIconOverride.ForceSystemDefault
                    }
                    else -> null
                }
            }.getOrNull()?.let { (component, override) ->
                decoded[component] = override
            }
        }
        return java.util.Map.copyOf(decoded)
    }

    private fun decodeCornerFraction(raw: Float?): Float =
        if (raw != null && raw.isFinite() && raw in 0f..1f) raw else CustomIconShapeSpec.DEFAULT.globalCornerSize

    fun decodeConfig(prefs: Preferences): IconPackPersistedConfig {
        val activePack = prefs[KEY_ACTIVE_ICON_PACK]
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val monochrome = prefs[KEY_THEMED_MONOCHROME] ?: false
        val overrides = decodeOverrides(prefs[KEY_APP_OVERRIDES])
        val preset = prefs[KEY_ICON_SHAPE_PRESET]
            ?.trim()
            ?.uppercase()
            ?.let { name -> runCatching { IconShapePreset.valueOf(name) }.getOrNull() }
            ?: IconShapePreset.ROUND
        val cornerFamily = prefs[KEY_CUSTOM_CORNER_FAMILY]
            ?.trim()
            ?.uppercase()
            ?.let { name -> runCatching { CustomCornerFamily.valueOf(name) }.getOrNull() }
            ?: CustomCornerFamily.ROUNDED
        val customSpec = CustomIconShapeSpec(
            cornerFamily = cornerFamily,
            cornersLinked = prefs[KEY_CUSTOM_CORNERS_LINKED] ?: true,
            globalCornerSize = decodeCornerFraction(prefs[KEY_CUSTOM_CORNER_GLOBAL]),
            topLeft = decodeCornerFraction(prefs[KEY_CUSTOM_CORNER_TL]),
            topRight = decodeCornerFraction(prefs[KEY_CUSTOM_CORNER_TR]),
            bottomRight = decodeCornerFraction(prefs[KEY_CUSTOM_CORNER_BR]),
            bottomLeft = decodeCornerFraction(prefs[KEY_CUSTOM_CORNER_BL]),
        )
        val legacyMode = prefs[KEY_LEGACY_RESHAPE_MODE]
            ?.trim()
            ?.uppercase()
            ?.let { name -> runCatching { LegacyIconReshapeMode.valueOf(name) }.getOrNull() }
            ?: LegacyIconReshapeMode.OFF
        return IconPackPersistedConfig(
            activePackPackageName = activePack,
            themedMonochromeFallback = monochrome,
            overrides = overrides,
            iconShape = IconShapeSpec(preset = preset, custom = customSpec),
            legacyReshapeMode = legacyMode,
        )
    }

    fun writeConfig(prefs: MutablePreferences, config: IconPackPersistedConfig) {
        val activePack = config.activePackPackageName
        if (activePack == null) {
            prefs.remove(KEY_ACTIVE_ICON_PACK)
        } else {
            prefs[KEY_ACTIVE_ICON_PACK] = activePack
        }
        prefs[KEY_THEMED_MONOCHROME] = config.themedMonochromeFallback
        prefs[KEY_APP_OVERRIDES] = encodeOverrides(config.overrides)
        prefs[KEY_ICON_SHAPE_PRESET] = config.iconShape.preset.name
        prefs[KEY_CUSTOM_CORNER_FAMILY] = config.iconShape.custom.cornerFamily.name
        prefs[KEY_CUSTOM_CORNERS_LINKED] = config.iconShape.custom.cornersLinked
        prefs[KEY_CUSTOM_CORNER_GLOBAL] = config.iconShape.custom.globalCornerSize
        prefs[KEY_CUSTOM_CORNER_TL] = config.iconShape.custom.topLeft
        prefs[KEY_CUSTOM_CORNER_TR] = config.iconShape.custom.topRight
        prefs[KEY_CUSTOM_CORNER_BR] = config.iconShape.custom.bottomRight
        prefs[KEY_CUSTOM_CORNER_BL] = config.iconShape.custom.bottomLeft
        prefs[KEY_LEGACY_RESHAPE_MODE] = config.legacyReshapeMode.name
    }
}

class DataStoreIconPackPersistence(
    private val dataStore: DataStore<Preferences>,
) : IconPackPersistenceStore {
    override suspend fun readConfig(): IconPackPersistedConfig {
        val prefs = dataStore.data.first()
        return IconPackPreferencesCodec.decodeConfig(prefs)
    }

    override suspend fun writeConfig(config: IconPackPersistedConfig) {
        dataStore.edit { prefs ->
            IconPackPreferencesCodec.writeConfig(prefs, config)
        }
    }
}

fun createFileBackedIconPackDataStore(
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
