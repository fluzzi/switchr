package com.switchr.app.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.switchr.app.model.AppProfileKey
import com.switchr.app.mru.AndroidHomePackageResolver
import com.switchr.app.mru.AndroidUserHandleBridge
import com.switchr.app.render.SwitchrSwitcherConfigStoreProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Opt-in local NotificationListenerService feeding metadata-only unread badge counts
 * (no network permissions, never accesses Notification.extras or SwitchrAccessibilityService internals).
 */
class SwitchrNotificationListenerService : NotificationListenerService() {

    private var serviceScope: CoroutineScope? = null

    @Volatile
    private var activeSessionId: Long = 0L

    override fun onListenerConnected() {
        super.onListenerConnected()
        serviceScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        serviceScope = scope

        val ownPkg = runCatching { packageName }.getOrDefault(NotificationBadgeStore.DEFAULT_OWN_PACKAGE_NAME)
        val initialHome = runCatching {
            AndroidHomePackageResolver(applicationContext, ownPkg).queryHomePackages()
        }.getOrDefault(emptySet())

        val sid = badgeStore.onListenerConnected(
            ownPackageName = ownPkg,
            initialHomePackages = initialHome,
        )
        activeSessionId = sid

        val configRepo = SwitchrSwitcherConfigStoreProvider.getOrCreateRepository(applicationContext)
        scope.launch {
            try {
                val hydrated = configRepo.hydrate()
                badgeStore.setFeatureEnabled(hydrated.notificationBadgesEnabled)
                if (hydrated.notificationBadgesEnabled) {
                    syncActiveNotificationsSnapshot(sid)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed hydrating config on notification listener connect", e)
            }

            launch {
                configRepo.state
                    .map { it.notificationBadgesEnabled }
                    .distinctUntilChanged()
                    .collect { enabled ->
                        badgeStore.setFeatureEnabled(enabled)
                    }
            }

            launch {
                badgeStore.refreshRequests.collect {
                    val refreshedHome = runCatching {
                        AndroidHomePackageResolver(applicationContext, ownPkg).queryHomePackages()
                    }.getOrNull()
                    if (refreshedHome != null) {
                        badgeStore.updateHomePackages(refreshedHome)
                    }
                    syncActiveNotificationsSnapshot(sid)
                }
            }
        }
    }

    override fun onListenerDisconnected() {
        val sid = activeSessionId
        activeSessionId = 0L
        serviceScope?.cancel()
        serviceScope = null
        if (sid > 0L) {
            badgeStore.onListenerDisconnected(sid)
        }
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        val sid = activeSessionId
        activeSessionId = 0L
        serviceScope?.cancel()
        serviceScope = null
        if (sid > 0L) {
            badgeStore.onListenerDisconnected(sid)
        }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val sid = activeSessionId
        if (sid <= 0L) return
        val record = sbn?.toObservedRecordOrNull() ?: return
        badgeStore.onNotificationPosted(sid, record)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val sid = activeSessionId
        if (sid <= 0L) return
        val notifKey = sbn?.key ?: return
        badgeStore.onNotificationRemoved(sid, notifKey)
    }

    private fun syncActiveNotificationsSnapshot(sessionId: Long) {
        val startSeq = badgeStore.beginActiveNotificationsSnapshot(sessionId) ?: return
        var completed = false
        try {
            val active = runCatching { activeNotifications }.getOrElse { emptyArray() }
            val mapped = ArrayList<ObservedNotificationRecord>(active.size)
            for (sbn in active) {
                sbn?.toObservedRecordOrNull()?.let(mapped::add)
            }
            badgeStore.replaceActiveNotifications(sessionId, startSeq, mapped)
            completed = true
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException reading active notifications snapshot", e)
        } catch (e: RuntimeException) {
            Log.w(TAG, "RuntimeException reading active notifications snapshot", e)
        } finally {
            if (!completed) {
                badgeStore.abortActiveNotificationsSnapshot(sessionId, startSeq)
            }
        }
    }

    private fun StatusBarNotification.toObservedRecordOrNull(): ObservedNotificationRecord? {
        val sbnKey = key ?: return null
        val pkg = packageName ?: return null
        val notif = notification ?: return null
        val uid = AndroidUserHandleBridge.extractUserId(user).coerceAtLeast(AppProfileKey.PERSONAL_USER_ID)
        val flags = notif.flags
        return ObservedNotificationRecord(
            key = sbnKey,
            packageName = pkg,
            userId = uid,
            number = notif.number,
            isOngoing = (flags and Notification.FLAG_ONGOING_EVENT) != 0,
            isForegroundService = (flags and Notification.FLAG_FOREGROUND_SERVICE) != 0,
            isGroupSummary = (flags and Notification.FLAG_GROUP_SUMMARY) != 0,
            isClearable = isClearable && (flags and Notification.FLAG_NO_CLEAR) == 0,
        )
    }

    companion object {
        private const val TAG = "SwitchrNotifListener"
        internal val badgeStore = NotificationBadgeStore()
        val unreadBadges: StateFlow<Map<AppProfileKey, Int>>
            get() = badgeStore.state
    }
}
