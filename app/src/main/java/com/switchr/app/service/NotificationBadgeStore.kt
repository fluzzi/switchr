package com.switchr.app.service

import com.switchr.app.model.AppProfileKey
import com.switchr.app.privileged.PackageTokenValidator
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure metadata projection of an active system notification. Never stores text, titles, or extras.
 */
data class ObservedNotificationRecord(
    val key: String,
    val packageName: String,
    val userId: Int = AppProfileKey.PERSONAL_USER_ID,
    val number: Int = 1,
    val isOngoing: Boolean = false,
    val isForegroundService: Boolean = false,
    val isGroupSummary: Boolean = false,
    val isClearable: Boolean = true,
)

/**
 * Thread-safe, pure-JVM badge counter store supporting multi-profile isolation and
 * monotonic sequence reconciliation against asynchronous `getActiveNotifications()` snapshots.
 */
class NotificationBadgeStore {
    private val lock = Any()

    private val mutableState = MutableStateFlow<Map<AppProfileKey, Int>>(emptyMap())
    val state: StateFlow<Map<AppProfileKey, Int>> = mutableState.asStateFlow()

    private val mutableRefreshRequests = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val refreshRequests: SharedFlow<Unit> = mutableRefreshRequests.asSharedFlow()

    private var currentSessionId: Long = 0L
    private var isListenerConnected: Boolean = false
    private var isFeatureEnabled: Boolean = false
    private var ownPackageName: String = DEFAULT_OWN_PACKAGE_NAME
    private var homePackages: Set<String> = emptySet()

    private var mutationSeq: Long = 0L
    private var lastCompletedSnapshotStartSeq: Long = -1L
    private val activeRecordsByKey = LinkedHashMap<String, ObservedNotificationRecord>()
    private val inFlightSnapshotStartSeqs = LinkedHashSet<Long>()
    private val postedSinceSnapshot = LinkedHashMap<String, Pair<Long, ObservedNotificationRecord>>()
    private val removedSinceSnapshot = LinkedHashMap<String, Long>()

    fun onListenerConnected(
        ownPackageName: String,
        initialHomePackages: Set<String> = emptySet(),
    ): Long {
        val sanitizedOwn = ownPackageName.trim().ifEmpty { DEFAULT_OWN_PACKAGE_NAME }
        val sanitizedHomes = initialHomePackages.mapNotNull { it.trim().takeIf(PackageTokenValidator::isValidPackageName) }.toSet()
        synchronized(lock) {
            currentSessionId += 1L
            isListenerConnected = true
            this.ownPackageName = sanitizedOwn
            this.homePackages = sanitizedHomes
            mutationSeq = 0L
            lastCompletedSnapshotStartSeq = -1L
            activeRecordsByKey.clear()
            inFlightSnapshotStartSeqs.clear()
            postedSinceSnapshot.clear()
            removedSinceSnapshot.clear()
            mutableState.value = emptyMap()
            return currentSessionId
        }
    }

    fun onListenerDisconnected(sessionId: Long) {
        synchronized(lock) {
            if (sessionId != currentSessionId) return
            isListenerConnected = false
            lastCompletedSnapshotStartSeq = -1L
            activeRecordsByKey.clear()
            inFlightSnapshotStartSeqs.clear()
            postedSinceSnapshot.clear()
            removedSinceSnapshot.clear()
            mutableState.value = emptyMap()
        }
    }

    fun updateHomePackages(newHomePackages: Set<String>) {
        val sanitizedHomes = newHomePackages.mapNotNull { it.trim().takeIf(PackageTokenValidator::isValidPackageName) }.toSet()
        synchronized(lock) {
            homePackages = sanitizedHomes
            if (activeRecordsByKey.isEmpty()) return
            val iterator = activeRecordsByKey.entries.iterator()
            var removedAny = false
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (!isCountableLocked(entry.value)) {
                    iterator.remove()
                    removedAny = true
                }
            }
            if (removedAny) {
                publishAggregatedCountsLocked()
            }
        }
    }

    fun setFeatureEnabled(enabled: Boolean) {
        var shouldRequestRefresh = false
        synchronized(lock) {
            val previous = isFeatureEnabled
            isFeatureEnabled = enabled
            if (!enabled) {
                activeRecordsByKey.clear()
                inFlightSnapshotStartSeqs.clear()
                postedSinceSnapshot.clear()
                removedSinceSnapshot.clear()
                lastCompletedSnapshotStartSeq = -1L
                mutableState.value = emptyMap()
            } else if (!previous && isListenerConnected) {
                shouldRequestRefresh = true
            }
        }
        if (shouldRequestRefresh) {
            mutableRefreshRequests.tryEmit(Unit)
        }
    }

    fun beginActiveNotificationsSnapshot(sessionId: Long): Long? {
        synchronized(lock) {
            if (sessionId != currentSessionId || !isListenerConnected || !isFeatureEnabled) {
                return null
            }
            val startSeq = mutationSeq
            inFlightSnapshotStartSeqs.add(startSeq)
            return startSeq
        }
    }

    fun abortActiveNotificationsSnapshot(sessionId: Long, snapshotStartSeq: Long) {
        synchronized(lock) {
            if (sessionId != currentSessionId) return
            inFlightSnapshotStartSeqs.remove(snapshotStartSeq)
            cleanupDeltaBuffersLocked()
        }
    }

    fun onNotificationPosted(sessionId: Long, record: ObservedNotificationRecord) {
        if (record.key.isBlank()) return
        synchronized(lock) {
            if (sessionId != currentSessionId || !isListenerConnected || !isFeatureEnabled) return
            val seq = ++mutationSeq
            if (isCountableLocked(record)) {
                activeRecordsByKey[record.key] = record
                if (inFlightSnapshotStartSeqs.isNotEmpty()) {
                    postedSinceSnapshot[record.key] = seq to record
                }
            } else {
                activeRecordsByKey.remove(record.key)
                if (inFlightSnapshotStartSeqs.isNotEmpty()) {
                    postedSinceSnapshot.remove(record.key)
                    removedSinceSnapshot[record.key] = seq
                }
            }
            publishAggregatedCountsLocked()
        }
    }

    fun onNotificationRemoved(sessionId: Long, notificationKey: String) {
        if (notificationKey.isBlank()) return
        synchronized(lock) {
            if (sessionId != currentSessionId || !isListenerConnected || !isFeatureEnabled) return
            val seq = ++mutationSeq
            activeRecordsByKey.remove(notificationKey)
            if (inFlightSnapshotStartSeqs.isNotEmpty()) {
                postedSinceSnapshot.remove(notificationKey)
                removedSinceSnapshot[notificationKey] = seq
            }
            publishAggregatedCountsLocked()
        }
    }

    fun replaceActiveNotifications(
        sessionId: Long,
        snapshotStartSeq: Long,
        records: List<ObservedNotificationRecord>,
    ) {
        synchronized(lock) {
            if (sessionId != currentSessionId || !isListenerConnected || !isFeatureEnabled) {
                inFlightSnapshotStartSeqs.remove(snapshotStartSeq)
                cleanupDeltaBuffersLocked()
                return
            }
            val wasTracked = inFlightSnapshotStartSeqs.remove(snapshotStartSeq)
            if (!wasTracked) {
                return
            }
            if (snapshotStartSeq < lastCompletedSnapshotStartSeq) {
                cleanupDeltaBuffersLocked()
                return
            }
            lastCompletedSnapshotStartSeq = snapshotStartSeq

            val merged = LinkedHashMap<String, ObservedNotificationRecord>()
            for (record in records) {
                if (record.key.isBlank() || !isCountableLocked(record)) continue
                val removedSeq = removedSinceSnapshot[record.key] ?: -1L
                val postedSeq = postedSinceSnapshot[record.key]?.first ?: -1L
                if (removedSeq > snapshotStartSeq || postedSeq > snapshotStartSeq) {
                    continue
                }
                merged[record.key] = record
            }

            for ((key, seqToRecord) in postedSinceSnapshot) {
                val (postedSeq, postedRecord) = seqToRecord
                if (postedSeq <= snapshotStartSeq) continue
                val removedSeq = removedSinceSnapshot[key] ?: -1L
                if (removedSeq < postedSeq && isCountableLocked(postedRecord)) {
                    merged[key] = postedRecord
                }
            }

            activeRecordsByKey.clear()
            activeRecordsByKey.putAll(merged)
            cleanupDeltaBuffersLocked()
            publishAggregatedCountsLocked()
        }
    }

    private fun cleanupDeltaBuffersLocked() {
        if (inFlightSnapshotStartSeqs.isEmpty()) {
            postedSinceSnapshot.clear()
            removedSinceSnapshot.clear()
            return
        }
        val minStartSeq = inFlightSnapshotStartSeqs.min()
        postedSinceSnapshot.entries.removeIf { it.value.first <= minStartSeq }
        removedSinceSnapshot.entries.removeIf { it.value <= minStartSeq }
    }

    private fun isCountableLocked(record: ObservedNotificationRecord): Boolean {
        if (record.userId < 0) return false
        if (record.isOngoing || record.isForegroundService || record.isGroupSummary || !record.isClearable) {
            return false
        }
        val pkg = record.packageName.trim()
        if (!PackageTokenValidator.isValidPackageName(pkg)) return false
        if (pkg == ownPackageName || pkg == SYSTEM_UI_PACKAGE || pkg == ANDROID_OS_PACKAGE) {
            return false
        }
        if (pkg in homePackages) return false
        return true
    }

    private fun publishAggregatedCountsLocked() {
        if (!isFeatureEnabled || activeRecordsByKey.isEmpty()) {
            mutableState.value = emptyMap()
            return
        }
        val aggregated = LinkedHashMap<AppProfileKey, Int>()
        for (record in activeRecordsByKey.values) {
            if (!isCountableLocked(record)) continue
            val profileKey = AppProfileKey(record.packageName.trim(), record.userId)
            val contribution = record.number.coerceIn(1, MAX_BADGE_COUNT)
            val existing = aggregated[profileKey] ?: 0
            aggregated[profileKey] = (existing + contribution).coerceAtMost(MAX_BADGE_COUNT)
        }
        mutableState.value = aggregated
    }

    companion object {
        const val DEFAULT_OWN_PACKAGE_NAME = "com.switchr.app"
        const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        const val ANDROID_OS_PACKAGE = "android"
        const val MAX_BADGE_COUNT = 999
    }
}
