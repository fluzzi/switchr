package com.switchr.app.trigger

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first

interface EdgeTriggerConfigPersistenceStore {
    suspend fun readState(): EdgeTriggerPersistedState
    suspend fun writeState(state: EdgeTriggerPersistedState)
}

object EdgeTriggerPreferencesCodec {
    val KEY_LEFT_EDGE_ROLE: Preferences.Key<String> = stringPreferencesKey("left_edge_role_v1")
    val KEY_RIGHT_EDGE_ROLE: Preferences.Key<String> = stringPreferencesKey("right_edge_role_v1")

    val KEY_PORTRAIT_ENABLED: Preferences.Key<Boolean> = booleanPreferencesKey("portrait_enabled_v1")
    val KEY_PORTRAIT_TOP_OFFSET: Preferences.Key<Float> = floatPreferencesKey("portrait_top_offset_v1")
    val KEY_PORTRAIT_STD_HEIGHT_DP: Preferences.Key<Int> = intPreferencesKey("portrait_std_height_dp_v1")
    val KEY_PORTRAIT_EXT_HEIGHT_FRAC: Preferences.Key<Float> = floatPreferencesKey("portrait_ext_height_frac_v1")
    val KEY_PORTRAIT_THICKNESS_DP: Preferences.Key<Int> = intPreferencesKey("portrait_thickness_dp_v1")

    val KEY_LANDSCAPE_ENABLED: Preferences.Key<Boolean> = booleanPreferencesKey("landscape_enabled_v1")
    val KEY_LANDSCAPE_TOP_OFFSET: Preferences.Key<Float> = floatPreferencesKey("landscape_top_offset_v1")
    val KEY_LANDSCAPE_STD_HEIGHT_DP: Preferences.Key<Int> = intPreferencesKey("landscape_std_height_dp_v1")
    val KEY_LANDSCAPE_EXT_HEIGHT_FRAC: Preferences.Key<Float> = floatPreferencesKey("landscape_ext_height_frac_v1")
    val KEY_LANDSCAPE_THICKNESS_DP: Preferences.Key<Int> = intPreferencesKey("landscape_thickness_dp_v1")

    val KEY_IME_BEHAVIOR: Preferences.Key<String> = stringPreferencesKey("ime_behavior_v1")
    val KEY_IME_BACK_GAP_DP: Preferences.Key<Int> = intPreferencesKey("ime_back_gap_dp_v1")
    val KEY_AUTO_HIDE_FULLSCREEN: Preferences.Key<Boolean> = booleanPreferencesKey("auto_hide_fullscreen_v1")
    val KEY_AUTO_PAUSE_LANDSCAPE: Preferences.Key<Boolean> = booleanPreferencesKey("auto_pause_landscape_v1")
    val KEY_COEXISTENCE_MODE: Preferences.Key<String> = stringPreferencesKey("coexistence_mode_v1")
    val KEY_EXTENDED_BACK_DELEGATION: Preferences.Key<String> = stringPreferencesKey("extended_back_delegation_v1")
    val KEY_REQUEST_GESTURE_EXCLUSION: Preferences.Key<Boolean> = booleanPreferencesKey("request_gesture_exclusion_v1")
    val KEY_DIAGNOSTIC_OVERLAY_VISIBLE: Preferences.Key<Boolean> = booleanPreferencesKey("diagnostic_overlay_visible_v1")
    val KEY_ONBOARDING_COMPLETED: Preferences.Key<Boolean> = booleanPreferencesKey("onboarding_completed_v1")

    fun decodeState(prefs: Preferences): EdgeTriggerPersistedState {
        val leftRole = decodeEnum(prefs[KEY_LEFT_EDGE_ROLE], EdgeRole.SLIDE)
        val rightRole = decodeEnum(prefs[KEY_RIGHT_EDGE_ROLE], EdgeRole.SLIDE)

        val portraitProfile = OrientationTriggerProfile(
            enabled = prefs[KEY_PORTRAIT_ENABLED] ?: true,
            topOffsetFraction = decodeFiniteClampedFloat(
                raw = prefs[KEY_PORTRAIT_TOP_OFFSET],
                default = OrientationTriggerProfile.DEFAULT_PORTRAIT_TOP_OFFSET_FRACTION,
                min = 0f,
                max = OrientationTriggerProfile.MAX_TOP_OFFSET_FRACTION,
            ),
            standardHeightDp = (prefs[KEY_PORTRAIT_STD_HEIGHT_DP]
                ?: OrientationTriggerProfile.DEFAULT_STANDARD_HEIGHT_DP).coerceIn(
                OrientationTriggerProfile.MIN_STANDARD_HEIGHT_DP,
                OrientationTriggerProfile.MAX_STANDARD_HEIGHT_DP,
            ),
            extendedHeightFraction = decodeFiniteClampedFloat(
                raw = prefs[KEY_PORTRAIT_EXT_HEIGHT_FRAC],
                default = OrientationTriggerProfile.TWO_THIRDS_FRACTION,
                min = OrientationTriggerProfile.MIN_EXTENDED_HEIGHT_FRACTION,
                max = 1f,
            ),
            thicknessDp = (prefs[KEY_PORTRAIT_THICKNESS_DP]
                ?: OrientationTriggerProfile.DEFAULT_THICKNESS_DP).coerceIn(
                OrientationTriggerProfile.MIN_THICKNESS_DP,
                OrientationTriggerProfile.MAX_THICKNESS_DP,
            ),
        )

        val landscapeProfile = OrientationTriggerProfile(
            enabled = prefs[KEY_LANDSCAPE_ENABLED] ?: true,
            topOffsetFraction = decodeFiniteClampedFloat(
                raw = prefs[KEY_LANDSCAPE_TOP_OFFSET],
                default = OrientationTriggerProfile.DEFAULT_LANDSCAPE_TOP_OFFSET_FRACTION,
                min = 0f,
                max = OrientationTriggerProfile.MAX_TOP_OFFSET_FRACTION,
            ),
            standardHeightDp = (prefs[KEY_LANDSCAPE_STD_HEIGHT_DP]
                ?: OrientationTriggerProfile.DEFAULT_STANDARD_HEIGHT_DP).coerceIn(
                OrientationTriggerProfile.MIN_STANDARD_HEIGHT_DP,
                OrientationTriggerProfile.MAX_STANDARD_HEIGHT_DP,
            ),
            extendedHeightFraction = decodeFiniteClampedFloat(
                raw = prefs[KEY_LANDSCAPE_EXT_HEIGHT_FRAC],
                default = OrientationTriggerProfile.TWO_THIRDS_FRACTION,
                min = OrientationTriggerProfile.MIN_EXTENDED_HEIGHT_FRACTION,
                max = 1f,
            ),
            thicknessDp = (prefs[KEY_LANDSCAPE_THICKNESS_DP]
                ?: OrientationTriggerProfile.DEFAULT_THICKNESS_DP).coerceIn(
                OrientationTriggerProfile.MIN_THICKNESS_DP,
                OrientationTriggerProfile.MAX_THICKNESS_DP,
            ),
        )

        val imeBehavior = decodeEnum(prefs[KEY_IME_BEHAVIOR], ImeBehavior.TRIM_ABOVE_IME)
        val imeBackGapDp = (prefs[KEY_IME_BACK_GAP_DP] ?: EdgeTriggerConfig.DEFAULT_IME_BACK_GAP_DP)
            .coerceIn(0, EdgeTriggerConfig.MAX_IME_BACK_GAP_DP)
        val coexistenceMode = decodeEnum(
            prefs[KEY_COEXISTENCE_MODE],
            BackCoexistenceMode.STANDARD_200DP_CAP,
        )
        val extendedDelegation = decodeEnum(
            prefs[KEY_EXTENDED_BACK_DELEGATION],
            ExtendedBackDelegationMode.BOTH_EDGES,
        )

        return EdgeTriggerPersistedState(
            leftEdgeRole = leftRole,
            rightEdgeRole = rightRole,
            portraitProfile = portraitProfile,
            landscapeProfile = landscapeProfile,
            imeBehavior = imeBehavior,
            imeBackGapDp = imeBackGapDp,
            autoHideInFullscreen = prefs[KEY_AUTO_HIDE_FULLSCREEN] ?: true,
            autoPauseInLandscape = prefs[KEY_AUTO_PAUSE_LANDSCAPE] ?: false,
            coexistenceMode = coexistenceMode,
            extendedBackDelegationMode = extendedDelegation,
            requestSystemGestureExclusion = prefs[KEY_REQUEST_GESTURE_EXCLUSION] ?: true,
            diagnosticOverlayVisible = prefs[KEY_DIAGNOSTIC_OVERLAY_VISIBLE] ?: false,
            onboardingCompleted = prefs[KEY_ONBOARDING_COMPLETED] ?: false,
        )
    }

    fun writeState(prefs: MutablePreferences, state: EdgeTriggerPersistedState) {
        prefs[KEY_LEFT_EDGE_ROLE] = state.leftEdgeRole.name
        prefs[KEY_RIGHT_EDGE_ROLE] = state.rightEdgeRole.name

        prefs[KEY_PORTRAIT_ENABLED] = state.portraitProfile.enabled
        prefs[KEY_PORTRAIT_TOP_OFFSET] = state.portraitProfile.topOffsetFraction
        prefs[KEY_PORTRAIT_STD_HEIGHT_DP] = state.portraitProfile.standardHeightDp
        prefs[KEY_PORTRAIT_EXT_HEIGHT_FRAC] = state.portraitProfile.extendedHeightFraction
        prefs[KEY_PORTRAIT_THICKNESS_DP] = state.portraitProfile.thicknessDp

        prefs[KEY_LANDSCAPE_ENABLED] = state.landscapeProfile.enabled
        prefs[KEY_LANDSCAPE_TOP_OFFSET] = state.landscapeProfile.topOffsetFraction
        prefs[KEY_LANDSCAPE_STD_HEIGHT_DP] = state.landscapeProfile.standardHeightDp
        prefs[KEY_LANDSCAPE_EXT_HEIGHT_FRAC] = state.landscapeProfile.extendedHeightFraction
        prefs[KEY_LANDSCAPE_THICKNESS_DP] = state.landscapeProfile.thicknessDp

        prefs[KEY_IME_BEHAVIOR] = state.imeBehavior.name
        prefs[KEY_IME_BACK_GAP_DP] = state.imeBackGapDp
        prefs[KEY_AUTO_HIDE_FULLSCREEN] = state.autoHideInFullscreen
        prefs[KEY_AUTO_PAUSE_LANDSCAPE] = state.autoPauseInLandscape
        prefs[KEY_COEXISTENCE_MODE] = state.coexistenceMode.name
        prefs[KEY_EXTENDED_BACK_DELEGATION] = state.extendedBackDelegationMode.name
        prefs[KEY_REQUEST_GESTURE_EXCLUSION] = state.requestSystemGestureExclusion
        prefs[KEY_DIAGNOSTIC_OVERLAY_VISIBLE] = state.diagnosticOverlayVisible
        prefs[KEY_ONBOARDING_COMPLETED] = state.onboardingCompleted
    }

    private inline fun <reified E : Enum<E>> decodeEnum(raw: String?, default: E): E {
        val token = raw?.trim().orEmpty()
        return enumValues<E>().firstOrNull { it.name == token } ?: default
    }

    private fun decodeFiniteClampedFloat(
        raw: Float?,
        default: Float,
        min: Float,
        max: Float,
    ): Float {
        if (raw == null || !raw.isFinite()) return default
        return raw.coerceIn(min, max)
    }
}

class DataStoreEdgeTriggerPersistence(
    private val dataStore: DataStore<Preferences>,
) : EdgeTriggerConfigPersistenceStore {
    override suspend fun readState(): EdgeTriggerPersistedState {
        val prefs = dataStore.data.first()
        return EdgeTriggerPreferencesCodec.decodeState(prefs)
    }

    override suspend fun writeState(state: EdgeTriggerPersistedState) {
        dataStore.edit { prefs ->
            EdgeTriggerPreferencesCodec.writeState(prefs, state)
        }
    }
}

fun createFileBackedEdgeTriggerDataStore(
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
