package com.switchr.app.model

/**
 * Immutable display model for an entry rendered inside Slide or Slidebar.
 */
data class SwitcherItemModel(
    val packageName: String,
    val activityName: String? = null,
    val label: String,
    val isPinned: Boolean = false,
    val secondaryPackageName: String? = null,
    val accentColorArgb: Int? = null,
    val unreadBadgeCount: Int = 0,
    val isRunningInMemory: Boolean = false,
    val taskId: Int? = null,
) {
    init {
        require(packageName.isNotBlank()) { "packageName must not be blank" }
        require(unreadBadgeCount >= 0) { "unreadBadgeCount must be >= 0" }
        if (secondaryPackageName != null) {
            require(secondaryPackageName.isNotBlank()) { "secondaryPackageName must not be blank" }
            require(secondaryPackageName.trim() != packageName.trim()) {
                "AppPair secondaryPackageName must differ from primary packageName"
            }
        }
        require(taskId == null || taskId >= 0) { "taskId must be >= 0 when present" }
    }

    val isAppPair: Boolean
        get() = secondaryPackageName != null
}
