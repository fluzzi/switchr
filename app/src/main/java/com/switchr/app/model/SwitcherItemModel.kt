package com.switchr.app.model

/**
 * Immutable display model for an entry rendered inside Slide or Slidebar.
 */
data class AppProfileKey(
    val packageName: String,
    val userId: Int = PERSONAL_USER_ID,
) {
    init {
        require(packageName.isNotBlank()) { "packageName must not be blank" }
        require(packageName == packageName.trim()) { "packageName must not have leading/trailing whitespace" }
        require(!packageName.contains('@')) { "packageName must not contain '@'" }
        require(packageName.none { it.isWhitespace() }) { "packageName must not contain whitespace" }
        require(userId >= 0) { "userId must be >= 0" }
    }

    fun toStorageKey(): String =
        if (userId == PERSONAL_USER_ID) packageName else "$packageName@$userId"

    fun toDiagnosticToken(): String =
        if (userId == PERSONAL_USER_ID) packageName else "$packageName@u$userId"

    companion object {
        const val PERSONAL_USER_ID: Int = 0

        fun fromStorageKeyOrNull(raw: String?): AppProfileKey? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
            val atIndex = trimmed.indexOf('@')
            if (atIndex < 0) {
                return runCatching { AppProfileKey(trimmed, PERSONAL_USER_ID) }.getOrNull()
            }
            if (atIndex == 0 || trimmed.indexOf('@', atIndex + 1) >= 0) return null
            val pkg = trimmed.substring(0, atIndex)
            val uidRaw = trimmed.substring(atIndex + 1)
            if (uidRaw.isEmpty() || !uidRaw.all { it in '0'..'9' }) return null
            val uid = uidRaw.toIntOrNull() ?: return null
            if (uid < 0) return null
            return runCatching { AppProfileKey(pkg, uid) }.getOrNull()
        }
    }
}

object WebApkIdentityResolver {
    const val WEBAPK_PACKAGE_PREFIX: String = "org.chromium.webapk."
    const val CHROME_PACKAGE: String = "com.android.chrome"

    fun isWebApkPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim() ?: return false
        if (!pkg.startsWith(WEBAPK_PACKAGE_PREFIX)) return false
        if (pkg.length <= WEBAPK_PACKAGE_PREFIX.length) return false
        return pkg.all {
            it in 'A'..'Z' ||
                it in 'a'..'z' ||
                it in '0'..'9' ||
                it == '_' ||
                it == '.'
        }
    }

    fun extractWebApkPackageFromAffinity(rawAffinity: String?): String? {
        val trimmed = rawAffinity?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        val colonIndex = trimmed.indexOf(':')
        val candidate = if (colonIndex > 0 && trimmed.substring(0, colonIndex).all { it in '0'..'9' }) {
            trimmed.substring(colonIndex + 1)
        } else {
            trimmed
        }
        return candidate.takeIf(::isWebApkPackage)
    }

    fun isWebApkHostActivityClass(className: String?): Boolean {
        val trimmed = className?.trim() ?: return false
        if (trimmed.isEmpty()) return false
        val simpleName = trimmed.substringAfterLast('.')
        return simpleName.startsWith("WebappActivity") ||
            simpleName.startsWith("SameTaskWebApkActivity") ||
            simpleName.startsWith("WebApkActivity") ||
            simpleName == "H2OOpaqueMainActivity" ||
            simpleName == "H2OMainActivity"
    }

    fun isBrowserOrCustomTabActivityClass(className: String?): Boolean {
        val trimmed = className?.trim() ?: return false
        if (trimmed.isEmpty()) return false
        if (isWebApkHostActivityClass(trimmed)) return false
        val simpleName = trimmed.substringAfterLast('.')
        return simpleName.startsWith("ChromeTabbedActivity") ||
            trimmed == "com.google.android.apps.chrome.Main" ||
            simpleName.startsWith("CustomTabActivity") ||
            simpleName.startsWith("SeparateTaskCustomTabActivity") ||
            simpleName.startsWith("TranslucentCustomTabActivity") ||
            simpleName.startsWith("IncognitoTabLauncher") ||
            simpleName.startsWith("SettingsActivity")
    }
}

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
    val userId: Int = AppProfileKey.PERSONAL_USER_ID,
    val secondaryUserId: Int = AppProfileKey.PERSONAL_USER_ID,
    val isWorkProfile: Boolean = false,
    val isSecondaryWorkProfile: Boolean = false,
) {
    init {
        require(packageName.isNotBlank()) { "packageName must not be blank" }
        require(!packageName.contains('@')) { "packageName must not contain '@'" }
        require(userId >= 0) { "userId must be >= 0" }
        require(secondaryUserId >= 0) { "secondaryUserId must be >= 0" }
        require(unreadBadgeCount >= 0) { "unreadBadgeCount must be >= 0" }
        if (secondaryPackageName != null) {
            require(secondaryPackageName.isNotBlank()) { "secondaryPackageName must not be blank" }
            require(!secondaryPackageName.contains('@')) { "secondaryPackageName must not contain '@'" }
            require(secondaryPackageName.trim() != packageName.trim() || secondaryUserId != userId) {
                "AppPair secondary app must differ from primary (packageName, userId)"
            }
        } else {
            require(secondaryUserId == AppProfileKey.PERSONAL_USER_ID && !isSecondaryWorkProfile) {
                "secondaryUserId and isSecondaryWorkProfile require secondaryPackageName"
            }
        }
        require(taskId == null || taskId >= 0) { "taskId must be >= 0 when present" }
    }

    val primaryProfileKey: AppProfileKey = AppProfileKey(packageName, userId)

    val secondaryProfileKey: AppProfileKey? =
        secondaryPackageName?.let { AppProfileKey(it, secondaryUserId) }

    val isAppPair: Boolean
        get() = secondaryPackageName != null

    fun identityKey(): SwitcherItemIdentityKey = SwitcherItemIdentityKey(
        primary = primaryProfileKey,
        secondary = secondaryProfileKey,
        isPinned = isPinned,
    )
}

/**
 * Full identity key differentiating pinned vs unpinned entries and single apps vs cross-profile [AppPair]s
 * sharing the same primary package.
 */
data class SwitcherItemIdentityKey(
    val primary: AppProfileKey,
    val secondary: AppProfileKey? = null,
    val isPinned: Boolean,
)
