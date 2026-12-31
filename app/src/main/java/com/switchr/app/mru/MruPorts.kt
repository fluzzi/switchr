package com.switchr.app.mru

fun interface MruClock {
    fun nowEpochMs(): Long
}

interface LaunchableAppCatalog {
    fun queryLaunchableApps(): CatalogSnapshot
}

interface ImePackageResolver {
    fun queryImePackages(): Set<String>
}

fun interface HomePackageResolver {
    fun queryHomePackages(): Set<String>
}

object ImePackageExtractor {
    fun extractPackageFromComponent(flattenedComponent: String?): String? {
        val raw = flattenedComponent?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val slashIndex = raw.indexOf('/')
        if (slashIndex == 0) return null
        val pkg = if (slashIndex > 0) raw.substring(0, slashIndex) else raw
        if (pkg.isBlank() || pkg != pkg.trim() || pkg.any { it.isWhitespace() }) {
            return null
        }
        return pkg
    }
}

interface UsageStatsGateway {
    fun checkPermission(): UsageStatsPermissionState

    fun queryResumeEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageResumeEvent>

    fun queryLifecycleEvents(beginEpochMs: Long, endEpochMs: Long): List<UsageLifecycleEvent> =
        queryResumeEvents(beginEpochMs, endEpochMs).map { event ->
            UsageLifecycleEvent(
                packageName = event.packageName,
                activityName = event.activityName,
                kind = UsageLifecycleEventKind.ACTIVITY_RESUMED,
                timestampEpochMs = event.timestampEpochMs,
            )
        }
}

interface MruPersistenceStore {
    suspend fun readState(): MruPersistedState

    suspend fun writeState(state: MruPersistedState)

    suspend fun writeMruEntries(entries: List<MruEntry>)
}
