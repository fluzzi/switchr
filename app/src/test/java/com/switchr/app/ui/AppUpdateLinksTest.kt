package com.switchr.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AppUpdateLinksTest {

    @Test
    fun officialUrlsUseStrictHttpsAndMatchRepository() {
        assertEquals("https://github.com/fluzzi/switchr", AppUpdateLinks.GITHUB_REPO_URL)
        assertEquals(
            "https://github.com/fluzzi/switchr/releases/latest",
            AppUpdateLinks.GITHUB_RELEASES_LATEST_URL,
        )
        assertTrue(AppUpdateLinks.GITHUB_REPO_URL.startsWith("https://"))
        assertTrue(AppUpdateLinks.GITHUB_RELEASES_LATEST_URL.startsWith(AppUpdateLinks.GITHUB_REPO_URL))
        assertEquals("1.0.0", AppUpdateLinks.FALLBACK_VERSION_NAME)
        assertEquals(1L, AppUpdateLinks.FALLBACK_VERSION_CODE)
    }

    @Test
    fun versionLabelFormattingNormalizesOptionalLeadingVAndFeedbackErrors() {
        assertEquals("v1.0.0 (1)", AppVersionDisplay("1.0.0", 1L).formatVersionLabel())
        assertEquals("v1.2.3 (10203)", AppVersionDisplay("v1.2.3", 10203L).formatVersionLabel())
        assertEquals("v2.0.0 (20000)", AppVersionDisplay("V2.0.0", 20000L).formatVersionLabel())
        assertEquals("vv (5)", AppVersionDisplay("v", 5L).formatVersionLabel())
        assertEquals("v1.0.0 (1)", AppVersionDisplay.FALLBACK.formatVersionLabel())

        assertFalse(UpdateActionFeedback.OPENED_RELEASES_IN_BROWSER.isError)
        assertFalse(UpdateActionFeedback.COPIED_OBTAINIUM_URL.isError)
        assertTrue(UpdateActionFeedback.BROWSER_UNAVAILABLE.isError)
        assertTrue(UpdateActionFeedback.CLIPBOARD_UNAVAILABLE.isError)
    }

    @Test
    fun constructorRejectsBlankUntrimmedControlCharactersAndNonPositiveVersionCodes() {
        val invalidNames = listOf(
            "",
            "   ",
            " 1.0.0 ",
            "1.0.0\n",
            "1.0\n0",
            "1.0\u0000",
        )
        for (badName in invalidNames) {
            try {
                AppVersionDisplay(badName, 1L)
                fail("Expected IllegalArgumentException for versionName='$badName'")
            } catch (_: IllegalArgumentException) {
                // Expected rejection
            }
        }

        for (badCode in listOf(0L, -1L, Long.MIN_VALUE)) {
            try {
                AppVersionDisplay("1.0.0", badCode)
                fail("Expected IllegalArgumentException for versionCode=$badCode")
            } catch (_: IllegalArgumentException) {
                // Expected rejection
            }
        }
    }

    @Test
    fun resolveSafeHandlesInvalidInputsWithoutThrowingAndTrimsValidNames() {
        assertEquals(
            AppVersionDisplay("1.2.0", 10200L),
            AppVersionDisplay.resolveSafe("  1.2.0  ", 10200L),
        )
        assertEquals(
            AppVersionDisplay("1.0.0", 42L),
            AppVersionDisplay.resolveSafe(null, 42L),
        )
        assertEquals(
            AppVersionDisplay("2.1.0", 1L),
            AppVersionDisplay.resolveSafe("2.1.0", null),
        )

        val invalidRawNames = listOf(null, "", "   ", "1.0\u0000", "1.0\n0")
        val invalidRawCodes = listOf(null, 0L, -5L, Long.MIN_VALUE)
        for (rawName in invalidRawNames) {
            for (rawCode in invalidRawCodes) {
                assertEquals(
                    AppVersionDisplay.FALLBACK,
                    AppVersionDisplay.resolveSafe(rawName, rawCode),
                )
            }
        }
    }
}
