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

object HostedAppIdentityResolver {
    const val GSA_PACKAGE: String = "com.google.android.googlequicksearchbox"
    const val GMS_PACKAGE: String = "com.google.android.gms"
    const val GEMINI_STUB_PACKAGE: String = "com.google.android.apps.bard"
    const val LENS_STUB_PACKAGE: String = "com.google.ar.lens"
    const val ASSISTANT_STUB_PACKAGE: String = "com.google.android.apps.googleassistant"
    const val WALLET_STUB_PACKAGE: String = "com.google.android.apps.walletnfcrel"
    const val GSA_PRIMARY_SEARCH_ACTIVITY: String = "com.google.android.googlequicksearchbox.SearchActivity"

    private data class StubHostRule(
        val stubPackage: String,
        val hostPackage: String,
        val affinityPrefixes: List<String>,
        val matchesClass: (fullClassName: String, simpleName: String) -> Boolean,
    )

    // Strict evaluation order: Gemini (.robin.) lives under .search.assistant., so Gemini MUST precede Assistant.
    private val STUB_HOST_RULES: List<StubHostRule> = listOf(
        StubHostRule(
            stubPackage = GEMINI_STUB_PACKAGE,
            hostPackage = GSA_PACKAGE,
            affinityPrefixes = listOf(
                GEMINI_STUB_PACKAGE,
                "com.google.android.apps.search.assistant.surfaces.voice.robin",
            ),
            matchesClass = { fullClassName, simpleName ->
                fullClassName.contains(".robin.") ||
                    fullClassName.endsWith(".robin") ||
                    simpleName.startsWith("Robin") ||
                    fullClassName.contains(".bard.") ||
                    fullClassName.endsWith(".bard") ||
                    simpleName.startsWith("Bard")
            },
        ),
        StubHostRule(
            stubPackage = LENS_STUB_PACKAGE,
            hostPackage = GSA_PACKAGE,
            affinityPrefixes = listOf(
                LENS_STUB_PACKAGE,
                "com.google.android.apps.search.lens",
            ),
            matchesClass = { fullClassName, simpleName ->
                fullClassName.contains(".search.lens.") ||
                    fullClassName.contains(".staticplugins.lens.") ||
                    fullClassName.contains(".libraries.lens.") ||
                    fullClassName.contains(".ornament.app.lens.") ||
                    fullClassName.contains(".ar.lens.") ||
                    simpleName.startsWith("Lens")
            },
        ),
        StubHostRule(
            stubPackage = ASSISTANT_STUB_PACKAGE,
            hostPackage = GSA_PACKAGE,
            affinityPrefixes = listOf(ASSISTANT_STUB_PACKAGE),
            matchesClass = { fullClassName, simpleName ->
                fullClassName.contains(".staticplugins.opa.") ||
                    fullClassName.contains(".opa.") ||
                    fullClassName.contains(".apps.assistant.") ||
                    fullClassName.contains(".apps.googleassistant.") ||
                    fullClassName.contains(".search.assistant.") ||
                    simpleName.startsWith("Opa") ||
                    simpleName == "AssistantActivity"
            },
        ),
        StubHostRule(
            stubPackage = WALLET_STUB_PACKAGE,
            hostPackage = GMS_PACKAGE,
            affinityPrefixes = listOf(WALLET_STUB_PACKAGE),
            matchesClass = { fullClassName, simpleName ->
                fullClassName.contains(".gms.pay.") ||
                    fullClassName.contains(".gms.tapandpay.") ||
                    fullClassName.contains(".commerce.tapandpay.") ||
                    simpleName.startsWith("PayActivity")
            },
        ),
    )

    private val EXPLICIT_GSA_OWN_PREFIXES: List<String> = listOf(
        "com.google.android.googlequicksearchbox.",
        "com.google.android.apps.search.googleapp.",
        "com.google.android.apps.search.podcasts.",
        "com.google.android.apps.gsa.queryentry.",
        "com.google.android.apps.gsa.searchnow.",
        "com.google.android.apps.search.web.",
        "com.google.android.apps.search.weather.",
    )

    private val EXPLICIT_GSA_OWN_SIMPLE_NAMES: Set<String> = setOf(
        "SearchActivity",
        "VoiceSearchActivity",
        "PodcastsActivity",
    )

    fun normalizeComponentClassName(
        packageName: String?,
        className: String?,
    ): String? {
        val pkg = packageName?.trim().orEmpty()
        val cls = className?.trim().orEmpty()
        if (cls.isEmpty()) return null
        return if (cls.startsWith(".") && pkg.isNotEmpty()) {
            "$pkg$cls"
        } else {
            cls
        }
    }

    fun hostPackageForStub(stubPackageName: String?): String? {
        val pkg = stubPackageName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        for (i in STUB_HOST_RULES.indices) {
            val rule = STUB_HOST_RULES[i]
            if (rule.stubPackage == pkg) return rule.hostPackage
        }
        return null
    }

    fun isKnownStubPackage(packageName: String?): Boolean =
        hostPackageForStub(packageName) != null

    fun isKnownHostPackage(packageName: String?): Boolean {
        val pkg = packageName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return pkg == GSA_PACKAGE || pkg == GMS_PACKAGE
    }

    fun isStubHostedBy(
        stubPackageName: String?,
        hostPackageName: String?,
    ): Boolean {
        val host = hostPackageName?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        return hostPackageForStub(stubPackageName) == host
    }

    fun isHostOrStubTaskBaseEligible(taskBasePackageName: String?): Boolean {
        val pkg = taskBasePackageName?.trim().orEmpty()
        if (pkg.isEmpty()) return true
        return isKnownHostPackage(pkg) || isKnownStubPackage(pkg)
    }

    fun resolveHostedStubFromComponent(
        hostPackageName: String?,
        className: String?,
    ): String? {
        val host = hostPackageName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val fullClassName = normalizeComponentClassName(host, className) ?: return null
        val simpleName = fullClassName.substringAfterLast('.')
        for (i in STUB_HOST_RULES.indices) {
            val rule = STUB_HOST_RULES[i]
            if (rule.hostPackage == host && rule.matchesClass(fullClassName, simpleName)) {
                return rule.stubPackage
            }
        }
        return null
    }

    fun isExplicitHostOwnActivityClass(
        hostPackageName: String?,
        className: String?,
    ): Boolean {
        val host = hostPackageName?.trim() ?: return false
        if (host != GSA_PACKAGE) return false
        val fullClassName = normalizeComponentClassName(host, className) ?: return false
        if (resolveHostedStubFromComponent(host, fullClassName) != null) return false
        for (i in EXPLICIT_GSA_OWN_PREFIXES.indices) {
            if (fullClassName.startsWith(EXPLICIT_GSA_OWN_PREFIXES[i])) return true
        }
        val simpleName = fullClassName.substringAfterLast('.')
        return simpleName in EXPLICIT_GSA_OWN_SIMPLE_NAMES
    }

    fun extractStubPackageFromAffinity(rawAffinity: String?): String? {
        val trimmed = rawAffinity?.trim() ?: return null
        if (trimmed.isEmpty()) return null
        val colonIndex = trimmed.indexOf(':')
        val candidate = if (colonIndex > 0 && trimmed.substring(0, colonIndex).all { it in '0'..'9' }) {
            trimmed.substring(colonIndex + 1).trim()
        } else {
            trimmed
        }
        if (candidate.isEmpty()) return null
        for (i in STUB_HOST_RULES.indices) {
            val rule = STUB_HOST_RULES[i]
            if (candidate == rule.stubPackage || candidate.startsWith("${rule.stubPackage}.")) {
                return rule.stubPackage
            }
            for (j in rule.affinityPrefixes.indices) {
                val prefix = rule.affinityPrefixes[j]
                if (candidate == prefix || candidate.startsWith("$prefix.")) {
                    return rule.stubPackage
                }
            }
        }
        return null
    }

    fun isPreferredPrimaryLauncherActivity(
        packageName: String?,
        activityClassName: String?,
    ): Boolean {
        val pkg = packageName?.trim() ?: return false
        if (pkg != GSA_PACKAGE) return false
        return normalizeComponentClassName(GSA_PACKAGE, activityClassName) == GSA_PRIMARY_SEARCH_ACTIVITY
    }

    fun selectPreferredLauncherIndex(
        packageName: String?,
        candidateClassNames: List<String?>,
        preferredActivityName: String? = null,
    ): Int {
        if (candidateClassNames.isEmpty()) return -1
        val pkg = packageName?.trim()
        val normalizedPreferred = normalizeComponentClassName(pkg, preferredActivityName)
        if (normalizedPreferred != null) {
            for (i in candidateClassNames.indices) {
                if (normalizeComponentClassName(pkg, candidateClassNames[i]) == normalizedPreferred) {
                    return i
                }
            }
        }
        for (i in candidateClassNames.indices) {
            if (isPreferredPrimaryLauncherActivity(pkg, candidateClassNames[i])) {
                return i
            }
        }
        return 0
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
