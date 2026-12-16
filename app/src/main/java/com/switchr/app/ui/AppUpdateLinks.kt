package com.switchr.app.ui

object AppUpdateLinks {
    const val GITHUB_REPO_URL: String = "https://github.com/fluzzi/switchr"
    const val GITHUB_RELEASES_LATEST_URL: String = "https://github.com/fluzzi/switchr/releases/latest"
    const val FALLBACK_VERSION_NAME: String = "1.0.0"
    const val FALLBACK_VERSION_CODE: Long = 1L
}

enum class UpdateActionFeedback {
    OPENED_RELEASES_IN_BROWSER,
    BROWSER_UNAVAILABLE,
    COPIED_OBTAINIUM_URL,
    CLIPBOARD_UNAVAILABLE,
    ;

    val isError: Boolean
        get() = this == BROWSER_UNAVAILABLE || this == CLIPBOARD_UNAVAILABLE
}

data class AppVersionDisplay(
    val versionName: String,
    val versionCode: Long,
) {
    init {
        require(versionName.isNotBlank()) { "versionName must not be blank" }
        require(versionName == versionName.trim()) { "versionName must not have leading or trailing whitespace" }
        require(!versionName.any { it.isISOControl() }) { "versionName must not contain control characters" }
        require(versionCode >= 1L) { "versionCode must be >= 1" }
    }

    fun formatVersionLabel(): String {
        val normalizedName = if (
            versionName.length > 1 &&
            (versionName[0] == 'v' || versionName[0] == 'V') &&
            versionName[1].isDigit()
        ) {
            versionName.substring(1)
        } else {
            versionName
        }
        return "v$normalizedName ($versionCode)"
    }

    companion object {
        val FALLBACK: AppVersionDisplay = AppVersionDisplay(
            versionName = AppUpdateLinks.FALLBACK_VERSION_NAME,
            versionCode = AppUpdateLinks.FALLBACK_VERSION_CODE,
        )

        fun resolveSafe(
            rawVersionName: String?,
            rawVersionCode: Long?,
        ): AppVersionDisplay {
            val cleanName = rawVersionName
                ?.trim()
                ?.takeIf { it.isNotEmpty() && !it.any(Char::isISOControl) }
                ?: AppUpdateLinks.FALLBACK_VERSION_NAME
            val cleanCode = rawVersionCode
                ?.takeIf { it >= 1L }
                ?: AppUpdateLinks.FALLBACK_VERSION_CODE
            return AppVersionDisplay(
                versionName = cleanName,
                versionCode = cleanCode,
            )
        }
    }
}
