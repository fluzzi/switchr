package com.switchr.app.service

import com.switchr.app.model.AppProfileKey
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationBadgeStoreTest {

    @Test
    fun aggregatesPerProfileRespectingNumberCapAndExclusions() {
        val store = NotificationBadgeStore()
        val s1 = store.onListenerConnected(
            ownPackageName = "com.switchr.app",
            initialHomePackages = setOf("com.google.android.apps.nexuslauncher"),
        )
        store.setFeatureEnabled(true)

        store.onNotificationPosted(
            s1,
            ObservedNotificationRecord(key = "k1", packageName = "com.slack", userId = 0, number = 3),
        )
        store.onNotificationPosted(
            s1,
            ObservedNotificationRecord(key = "k2", packageName = "com.slack", userId = 0, number = 2),
        )
        store.onNotificationPosted(
            s1,
            ObservedNotificationRecord(key = "k3", packageName = "com.slack", userId = 10, number = 4),
        )
        store.onNotificationPosted(
            s1,
            ObservedNotificationRecord(key = "k4", packageName = "com.whatsapp", userId = 0, number = 1500),
        )

        // Exclusions
        store.onNotificationPosted(
            s1,
            ObservedNotificationRecord(key = "ex1", packageName = "com.spotify.music", isOngoing = true),
        )
        store.onNotificationPosted(
            s1,
            ObservedNotificationRecord(key = "ex2", packageName = "com.spotify.music", isForegroundService = true),
        )
        store.onNotificationPosted(
            s1,
            ObservedNotificationRecord(key = "ex3", packageName = "com.spotify.music", isClearable = false),
        )
        store.onNotificationPosted(
            s1,
            ObservedNotificationRecord(key = "ex4", packageName = "com.slack", isGroupSummary = true, number = 99),
        )
        store.onNotificationPosted(
            s1,
            ObservedNotificationRecord(key = "ex5", packageName = "com.switchr.app"),
        )
        store.onNotificationPosted(
            s1,
            ObservedNotificationRecord(key = "ex6", packageName = "com.android.systemui"),
        )
        store.onNotificationPosted(
            s1,
            ObservedNotificationRecord(key = "ex7", packageName = "com.google.android.apps.nexuslauncher"),
        )

        val expected = mapOf(
            AppProfileKey("com.slack", 0) to 5,
            AppProfileKey("com.slack", 10) to 4,
            AppProfileKey("com.whatsapp", 0) to NotificationBadgeStore.MAX_BADGE_COUNT,
        )
        assertEquals(expected, store.state.value)
    }

    @Test
    fun concurrentSnapshotReconciliationPreservesDeltasWithoutResurrectionOrLoss() {
        val store = NotificationBadgeStore()
        val s1 = store.onListenerConnected("com.switchr.app")
        store.setFeatureEnabled(true)

        val n1 = ObservedNotificationRecord(key = "n1", packageName = "com.whatsapp", userId = 0, number = 2)
        val n2 = ObservedNotificationRecord(key = "n2", packageName = "com.slack", userId = 0, number = 1)
        val n3 = ObservedNotificationRecord(key = "n3", packageName = "org.telegram.messenger", userId = 0, number = 7)
        val n4Old = ObservedNotificationRecord(key = "n4", packageName = "com.discord", userId = 0, number = 1)
        val n4Updated = ObservedNotificationRecord(key = "n4", packageName = "com.discord", userId = 0, number = 6)

        // IPC snapshot reads [n1, n2, n4Old] while concurrent events mutate n1, n2, n3, n4.
        val startSeq = store.beginActiveNotificationsSnapshot(s1)!!

        // Concurrent mutations arriving BEFORE replaceActiveNotifications finishes:
        // 1) n1 is removed by user
        store.onNotificationRemoved(s1, "n1")
        // 2) n2 transitions into an ongoing notification
        store.onNotificationPosted(s1, n2.copy(isOngoing = true))
        // 3) n3 arrives after snapshot started
        store.onNotificationPosted(s1, n3)
        // 4) n4 is updated from count=1 to count=6 after snapshot started
        store.onNotificationPosted(s1, n4Updated)

        // Slow getActiveNotifications() returns pre-mutation list
        store.replaceActiveNotifications(s1, startSeq, listOf(n1, n2, n4Old))

        val counts = store.state.value
        assertNull(counts[AppProfileKey("com.whatsapp", 0)]) // n1 did not resurrect
        assertNull(counts[AppProfileKey("com.slack", 0)]) // n2 ongoing did not resurrect
        assertEquals(7, counts[AppProfileKey("org.telegram.messenger", 0)]) // n3 not lost
        assertEquals(6, counts[AppProfileKey("com.discord", 0)]) // n4 took latest post
    }

    @Test
    fun staleSessionDisconnectDoesNotClearNewSessionAndFeatureToggleLivenessWorks() = runBlocking {
        val store = NotificationBadgeStore()
        val s1 = store.onListenerConnected("com.switchr.app")
        store.setFeatureEnabled(true)
        store.onNotificationPosted(s1, ObservedNotificationRecord("k1", "com.slack"))
        assertEquals(1, store.state.value[AppProfileKey("com.slack", 0)])

        // Reconnect creates session 2
        val s2 = store.onListenerConnected("com.switchr.app")
        store.onNotificationPosted(s2, ObservedNotificationRecord("k2", "org.signal.messenger", number = 2))

        // Late disconnect callback for stale session 1 must be ignored
        store.onListenerDisconnected(s1)
        assertEquals(2, store.state.value[AppProfileKey("org.signal.messenger", 0)])

        // Disabling feature clears immediately; re-enabling emits refresh request
        store.setFeatureEnabled(false)
        assertTrue(store.state.value.isEmpty())
        assertNull(store.beginActiveNotificationsSnapshot(s2))

        val refreshAwait = async { store.refreshRequests.first() }
        kotlinx.coroutines.yield()
        store.setFeatureEnabled(true)
        refreshAwait.await()

        assertTrue(store.beginActiveNotificationsSnapshot(s2) != null)
    }
}
