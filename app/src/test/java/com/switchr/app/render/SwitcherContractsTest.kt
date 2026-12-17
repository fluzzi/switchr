package com.switchr.app.render

import com.switchr.app.model.AppProfileKey
import com.switchr.app.model.EdgeSide
import com.switchr.app.model.HostedAppIdentityResolver
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.model.SwitcherMode
import com.switchr.app.model.SwitcherRenderState
import com.switchr.app.model.WebApkIdentityResolver
import com.switchr.app.mru.SystemGlobalAction
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SwitcherContractsTest {

    private fun sampleItem(pkg: String = "com.example.one") = SwitcherItemModel(
        packageName = pkg,
        activityName = "$pkg.MainActivity",
        label = "App",
        isPinned = true,
        accentColorArgb = 0xFF336699.toInt(),
        unreadBadgeCount = 2,
        isRunningInMemory = true,
        taskId = 42,
    )

    @Test
    fun happyPathModelsAndNoOpRendererWorkDeterministically() {
        val single = sampleItem()
        assertFalse(single.isAppPair)

        val pair = SwitcherItemModel(
            packageName = "com.example.one",
            label = "Pair",
            secondaryPackageName = "com.example.two",
        )
        assertTrue(pair.isAppPair)

        val defaultState = SwitcherRenderState()
        assertEquals(SwitcherMode.HIDDEN, defaultState.mode)
        assertEquals(-1, defaultState.selectedIndex)
        assertTrue(defaultState.items.isEmpty())

        val activeState = SwitcherRenderState(
            mode = SwitcherMode.SLIDEBAR,
            activeEdge = EdgeSide.LEFT,
            items = listOf(single, pair),
            selectedIndex = 1,
            anchorY = 480f,
            bottomUpOrder = true,
            morphProgress = 0.75f,
            closeGestureProgress = 0.25f,
        )
        val copied = activeState.copy(selectedIndex = 0)
        assertEquals(0, copied.selectedIndex)
        assertEquals(2, copied.items.size)

        val renderer = NoOpSwitcherRenderer()
        renderer.render(activeState)
        assertEquals(activeState, renderer.currentState)

        renderer.triggerQuickFlipFeedback(EdgeSide.RIGHT, single)
        assertEquals(QuickFlipEvent(EdgeSide.RIGHT, single), renderer.lastQuickFlip)

        renderer.dismiss()
        assertEquals(SwitcherRenderState(), renderer.currentState)
        assertNull(renderer.lastQuickFlip)

        // Idempotent second dismiss
        renderer.dismiss()
        assertEquals(SwitcherRenderState(), renderer.currentState)
        assertNull(renderer.lastQuickFlip)
    }

    @Test
    fun itemModelRejectsAllInvalidCounterexamples() {
        assertThrowsIllegalArgument("blank packageName") {
            SwitcherItemModel(packageName = "   ", label = "Bad")
        }
        assertThrowsIllegalArgument("negative unreadBadgeCount") {
            SwitcherItemModel(packageName = "com.ok", label = "Bad", unreadBadgeCount = -1)
        }
        assertThrowsIllegalArgument("blank secondaryPackageName") {
            SwitcherItemModel(packageName = "com.ok", label = "Bad", secondaryPackageName = "  ")
        }
        assertThrowsIllegalArgument("degenerate AppPair") {
            SwitcherItemModel(
                packageName = "com.same.app",
                label = "Bad Pair",
                secondaryPackageName = " com.same.app ",
            )
        }
        assertThrowsIllegalArgument("negative taskId") {
            SwitcherItemModel(packageName = "com.ok", label = "Bad", taskId = -1)
        }
    }

    @Test
    fun renderStateRejectsInvalidNumericsIndicesAndExternalListMutations() {
        val item = sampleItem()

        assertThrowsIllegalArgument("anchorY NaN") {
            SwitcherRenderState(anchorY = Float.NaN)
        }
        assertThrowsIllegalArgument("anchorY Infinity") {
            SwitcherRenderState(anchorY = Float.POSITIVE_INFINITY)
        }
        assertThrowsIllegalArgument("morphProgress < 0") {
            SwitcherRenderState(morphProgress = -0.01f)
        }
        assertThrowsIllegalArgument("morphProgress > 1") {
            SwitcherRenderState(morphProgress = 1.01f)
        }
        assertThrowsIllegalArgument("morphProgress NaN") {
            SwitcherRenderState(morphProgress = Float.NaN)
        }
        assertThrowsIllegalArgument("closeGestureProgress < 0") {
            SwitcherRenderState(closeGestureProgress = -0.01f)
        }
        assertThrowsIllegalArgument("closeGestureProgress > 1") {
            SwitcherRenderState(closeGestureProgress = 1.01f)
        }
        assertThrowsIllegalArgument("closeGestureProgress NaN") {
            SwitcherRenderState(closeGestureProgress = Float.NaN)
        }
        assertThrowsIllegalArgument("selectedIndex=0 on empty items") {
            SwitcherRenderState(items = emptyList(), selectedIndex = 0)
        }
        assertThrowsIllegalArgument("selectedIndex=-2 on empty items") {
            SwitcherRenderState(items = emptyList(), selectedIndex = -2)
        }
        assertThrowsIllegalArgument("selectedIndex out of upper bound") {
            SwitcherRenderState(items = listOf(item), selectedIndex = 1)
        }
        assertThrowsIllegalArgument("selectedIndex=-2 on non-empty items") {
            SwitcherRenderState(items = listOf(item), selectedIndex = -2)
        }

        // Defensive copy counterexample against external MutableList mutation
        val backingList = mutableListOf(item)
        val state = SwitcherRenderState(
            mode = SwitcherMode.SLIDE,
            items = backingList,
            selectedIndex = 0,
        )
        backingList.add(sampleItem("com.example.injected"))
        backingList.clear()

        assertEquals(1, state.items.size)
        assertEquals("com.example.one", state.items.single().packageName)

        // Defensive copy via copy(...) as well
        val copyBacking = mutableListOf(item)
        val copied = state.copy(items = copyBacking, selectedIndex = 0)
        copyBacking.clear()
        assertEquals(1, copied.items.size)
    }

    @Test
    fun appProfileKeyWebApkResolverAndCrossProfileItemContractsHold() {
        val personal = AppProfileKey("com.slack")
        val work = AppProfileKey("com.slack", 10)
        assertEquals("com.slack", personal.toStorageKey())
        assertEquals("com.slack", personal.toDiagnosticToken())
        assertEquals("com.slack@10", work.toStorageKey())
        assertEquals("com.slack@u10", work.toDiagnosticToken())
        assertEquals(personal, AppProfileKey.fromStorageKeyOrNull("com.slack"))
        assertEquals(work, AppProfileKey.fromStorageKeyOrNull("com.slack@10"))
        assertNull(AppProfileKey.fromStorageKeyOrNull("com.slack@-1"))
        assertNull(AppProfileKey.fromStorageKeyOrNull("com.slack@abc"))
        assertNull(AppProfileKey.fromStorageKeyOrNull("@10"))
        assertNull(AppProfileKey.fromStorageKeyOrNull("a@b@10"))
        assertNull(AppProfileKey.fromStorageKeyOrNull("   "))
        assertThrowsIllegalArgument("AppProfileKey userId=-1") { AppProfileKey("com.slack", -1) }
        assertThrowsIllegalArgument("AppProfileKey with @") { AppProfileKey("com.slack@10", 0) }

        assertTrue(WebApkIdentityResolver.isWebApkPackage("org.chromium.webapk.a1b2c3"))
        assertFalse(WebApkIdentityResolver.isWebApkPackage("org.chromium.webapk."))
        assertFalse(WebApkIdentityResolver.isWebApkPackage("com.android.chrome"))
        assertEquals(
            "org.chromium.webapk.a1b2c3",
            WebApkIdentityResolver.extractWebApkPackageFromAffinity("10294:org.chromium.webapk.a1b2c3"),
        )
        assertTrue(
            WebApkIdentityResolver.isWebApkHostActivityClass(
                "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity",
            ),
        )
        assertTrue(WebApkIdentityResolver.isWebApkHostActivityClass("WebappActivity0"))
        assertFalse(
            WebApkIdentityResolver.isWebApkHostActivityClass(
                "org.chromium.chrome.browser.ChromeTabbedActivity",
            ),
        )
        assertTrue(
            WebApkIdentityResolver.isBrowserOrCustomTabActivityClass(
                "org.chromium.chrome.browser.ChromeTabbedActivity",
            ),
        )
        assertFalse(WebApkIdentityResolver.isBrowserOrCustomTabActivityClass("android.app.Dialog"))
        assertFalse(
            WebApkIdentityResolver.isBrowserOrCustomTabActivityClass(
                "org.chromium.chrome.browser.webapps.SameTaskWebApkActivity",
            ),
        )

        val crossProfilePair = SwitcherItemModel(
            packageName = "com.slack",
            label = "Slack Dual",
            secondaryPackageName = "com.slack",
            userId = 0,
            secondaryUserId = 10,
            isWorkProfile = false,
            isSecondaryWorkProfile = true,
        )
        assertTrue(crossProfilePair.isAppPair)
        assertEquals(AppProfileKey("com.slack", 0), crossProfilePair.primaryProfileKey)
        assertEquals(AppProfileKey("com.slack", 10), crossProfilePair.secondaryProfileKey)

        assertThrowsIllegalArgument("degenerate same-user AppPair") {
            SwitcherItemModel(
                packageName = "com.slack",
                label = "Dup",
                secondaryPackageName = "com.slack",
                userId = 10,
                secondaryUserId = 10,
            )
        }
        assertThrowsIllegalArgument("secondaryUserId without secondaryPackageName") {
            SwitcherItemModel(
                packageName = "com.slack",
                label = "InvalidSecUid",
                secondaryUserId = 10,
            )
        }
        assertThrowsIllegalArgument("isSecondaryWorkProfile without secondaryPackageName") {
            SwitcherItemModel(
                packageName = "com.slack",
                label = "InvalidSecWork",
                isSecondaryWorkProfile = true,
            )
        }
    }

    private fun assertThrowsIllegalArgument(caseName: String, block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IllegalArgumentException for: $caseName")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun powerFeatureConfigDefaultsPopoverValidationAndDeclarativeFocusModeHoldAcrossExits() {
        val defaultCfg = SwitcherConfig()
        assertFalse(defaultCfg.notificationBadgesEnabled)
        assertFalse(defaultCfg.slidebarQuickSearchEnabled)
        val enabledCfg = defaultCfg.copy(
            notificationBadgesEnabled = true,
            slidebarQuickSearchEnabled = true,
        )
        assertTrue(enabledCfg.notificationBadgesEnabled)
        assertTrue(enabledCfg.slidebarQuickSearchEnabled)

        val item = sampleItem("com.slack")
        val popover = SlidebarPopoverState(
            edge = EdgeSide.LEFT,
            itemIndex = 0,
            targetItem = item,
            targetIdentity = item.identityKey(),
            anchorCenterYPx = 640f,
            capsuleLeftPx = 0f,
            capsuleRightPx = 560f,
        )
        assertThrowsIllegalArgument("negative popover itemIndex") {
            popover.copy(itemIndex = -1)
        }
        assertThrowsIllegalArgument("NaN popover anchorCenterYPx") {
            popover.copy(anchorCenterYPx = Float.NaN)
        }
        assertThrowsIllegalArgument("inverted popover capsule bounds") {
            popover.copy(capsuleLeftPx = 300f, capsuleRightPx = 200f)
        }

        val slidebarRender = SwitcherRenderState(
            mode = SwitcherMode.SLIDEBAR,
            activeEdge = EdgeSide.LEFT,
            items = listOf(item),
            selectedIndex = 0,
        )
        val baseLatched = SlidebarViewportSnapshot(isLatchedInteractive = true)

        // All active interactive modes
        assertEquals(
            OverlayWindowFocusMode.TOUCH_INTERACTIVE,
            deriveOverlayWindowFocusMode(slidebarRender, baseLatched),
        )
        assertEquals(
            OverlayWindowFocusMode.POPOVER_BACK_FOCUSABLE,
            deriveOverlayWindowFocusMode(slidebarRender, baseLatched.copy(popoverState = popover)),
        )
        assertEquals(
            OverlayWindowFocusMode.IME_SEARCH_FOCUSABLE,
            deriveOverlayWindowFocusMode(slidebarRender, baseLatched.copy(isQuickSearchOpen = true)),
        )
        assertEquals(
            OverlayWindowFocusMode.IME_SEARCH_FOCUSABLE,
            deriveOverlayWindowFocusMode(slidebarRender, baseLatched.copy(popoverState = popover, isQuickSearchOpen = true)),
        )

        // Counterexamples: ALL exits restore TOUCH_INTERACTIVE or PASSIVE declaratively (never orphaned focusable)
        // 1) TOGGLE_PIN / DismissPopoverOnly / onMruSnapshotUpdated removal / Back from popover -> popoverState = null
        assertEquals(
            OverlayWindowFocusMode.TOUCH_INTERACTIVE,
            deriveOverlayWindowFocusMode(slidebarRender, baseLatched.copy(popoverState = null)),
        )
        // 2) OPEN_SPLIT_SCREEN / APP_INFO / tap outside / cancelAllActive / dismiss / Back from search -> HIDDEN or !isLatchedInteractive
        assertEquals(
            OverlayWindowFocusMode.PASSIVE,
            deriveOverlayWindowFocusMode(SwitcherRenderState(), baseLatched.copy(popoverState = popover, isQuickSearchOpen = true)),
        )
        assertEquals(
            OverlayWindowFocusMode.PASSIVE,
            deriveOverlayWindowFocusMode(slidebarRender, baseLatched.copy(isLatchedInteractive = false, isQuickSearchOpen = true)),
        )
        assertEquals(
            OverlayWindowFocusMode.PASSIVE,
            deriveOverlayWindowFocusMode(
                slidebarRender.copy(mode = SwitcherMode.SLIDE),
                baseLatched.copy(popoverState = popover, isQuickSearchOpen = true),
            ),
        )
    }

    @Test
    fun formatUnreadBadgeLabelDisplaysExplicitCountStartingAtOne() {
        assertEquals("", formatUnreadBadgeLabel(-5))
        assertEquals("", formatUnreadBadgeLabel(0))
        assertEquals("1", formatUnreadBadgeLabel(1))
        assertEquals("2", formatUnreadBadgeLabel(2))
        assertEquals("99", formatUnreadBadgeLabel(99))
        assertEquals("99+", formatUnreadBadgeLabel(100))
        assertEquals("99+", formatUnreadBadgeLabel(250))
    }

    @Test
    fun edgeDiagonalActionAndTkt017SwitcherConfigContractsEnforceLocaleRootBoundsAndEquality() {
        val previousLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr"))
            assertEquals(EdgeDiagonalAction.NONE, EdgeDiagonalAction.fromStorageName(" none "))
            assertEquals(EdgeDiagonalAction.BACK, EdgeDiagonalAction.fromStorageName("back"))
            assertEquals(EdgeDiagonalAction.BACK, EdgeDiagonalAction.fromStorageName("BACK"))
            assertEquals(EdgeDiagonalAction.NONE, EdgeDiagonalAction.fromStorageName("NONE"))
        } finally {
            Locale.setDefault(previousLocale)
        }
        assertEquals(EdgeDiagonalAction.BACK, EdgeDiagonalAction.fromStorageName(null))
        assertEquals(EdgeDiagonalAction.NONE, EdgeDiagonalAction.fromStorageName(null, default = EdgeDiagonalAction.NONE))
        assertEquals(EdgeDiagonalAction.BACK, EdgeDiagonalAction.fromStorageName("   "))
        assertEquals(EdgeDiagonalAction.BACK, EdgeDiagonalAction.fromStorageName("OPEN_RECENTS_V2"))
        assertEquals(
            EdgeDiagonalAction.NONE,
            EdgeDiagonalAction.fromStorageName("OPEN_RECENTS_V2", default = EdgeDiagonalAction.NONE),
        )
        assertNull(EdgeDiagonalAction.NONE.toSystemGlobalActionOrNull())
        assertEquals(SystemGlobalAction.BACK, EdgeDiagonalAction.BACK.toSystemGlobalActionOrNull())

        val defaults = SwitcherConfig()
        assertEquals(EdgeDiagonalAction.BACK, defaults.diagonalDownAction)
        assertTrue(defaults.isDiagonalDownBackEnabled)
        assertEquals(36f, defaults.diagonalMinAngleDeg, 0.0001f)
        assertEquals(48f, defaults.diagonalBackCommitDistanceDp, 0.0001f)
        assertFalse(defaults.diagonalGestureApplyOnSlidebarEdge)
        assertFalse(defaults.slidebarOpenDirectlyExpanded)

        assertThrowsIllegalArgument("diagonalMinAngleDeg NaN") {
            SwitcherConfig(diagonalMinAngleDeg = Float.NaN)
        }
        assertThrowsIllegalArgument("diagonalMinAngleDeg +Inf") {
            SwitcherConfig(diagonalMinAngleDeg = Float.POSITIVE_INFINITY)
        }
        assertThrowsIllegalArgument("diagonalMinAngleDeg -Inf") {
            SwitcherConfig(diagonalMinAngleDeg = Float.NEGATIVE_INFINITY)
        }
        assertThrowsIllegalArgument("diagonalMinAngleDeg < 25") {
            SwitcherConfig(diagonalMinAngleDeg = 24.9f)
        }
        assertThrowsIllegalArgument("diagonalMinAngleDeg > 60") {
            SwitcherConfig(diagonalMinAngleDeg = 60.1f)
        }
        assertThrowsIllegalArgument("diagonalBackCommitDistanceDp NaN") {
            SwitcherConfig(diagonalBackCommitDistanceDp = Float.NaN)
        }
        assertThrowsIllegalArgument("diagonalBackCommitDistanceDp +Inf") {
            SwitcherConfig(diagonalBackCommitDistanceDp = Float.POSITIVE_INFINITY)
        }
        assertThrowsIllegalArgument("diagonalBackCommitDistanceDp -Inf") {
            SwitcherConfig(diagonalBackCommitDistanceDp = Float.NEGATIVE_INFINITY)
        }
        assertThrowsIllegalArgument("diagonalBackCommitDistanceDp < 32") {
            SwitcherConfig(diagonalBackCommitDistanceDp = 31.9f)
        }
        assertThrowsIllegalArgument("diagonalBackCommitDistanceDp > 76") {
            SwitcherConfig(diagonalBackCommitDistanceDp = 76.1f)
        }

        val custom = defaults.copy(
            diagonalDownAction = EdgeDiagonalAction.NONE,
            diagonalMinAngleDeg = 52f,
            diagonalBackCommitDistanceDp = 64f,
            diagonalGestureApplyOnSlidebarEdge = true,
            slidebarOpenDirectlyExpanded = true,
        )
        assertFalse(custom.isDiagonalDownBackEnabled)
        assertEquals(EdgeDiagonalAction.NONE, custom.diagonalDownAction)
        assertEquals(52f, custom.diagonalMinAngleDeg, 0.0001f)
        assertEquals(64f, custom.diagonalBackCommitDistanceDp, 0.0001f)
        assertTrue(custom.diagonalGestureApplyOnSlidebarEdge)
        assertTrue(custom.slidebarOpenDirectlyExpanded)

        assertNotEquals(defaults, defaults.copy(diagonalDownAction = EdgeDiagonalAction.NONE))
        assertNotEquals(defaults, defaults.copy(diagonalMinAngleDeg = 45f))
        assertNotEquals(defaults, defaults.copy(diagonalBackCommitDistanceDp = 60f))
        assertNotEquals(defaults, defaults.copy(diagonalGestureApplyOnSlidebarEdge = true))
        assertNotEquals(defaults, defaults.copy(slidebarOpenDirectlyExpanded = true))

        val rebuilt = SwitcherConfig(
            diagonalDownAction = EdgeDiagonalAction.NONE,
            diagonalMinAngleDeg = 52f,
            diagonalBackCommitDistanceDp = 64f,
            diagonalGestureApplyOnSlidebarEdge = true,
            slidebarOpenDirectlyExpanded = true,
        )
        assertEquals(custom, rebuilt)
        assertEquals(custom.hashCode(), rebuilt.hashCode())
        val repr = custom.toString()
        assertTrue(repr.contains("diagonalDownAction=NONE"))
        assertTrue(repr.contains("diagonalMinAngleDeg=52.0"))
        assertTrue(repr.contains("diagonalBackCommitDistanceDp=64.0"))
        assertTrue(repr.contains("diagonalGestureApplyOnSlidebarEdge=true"))
        assertTrue(repr.contains("slidebarOpenDirectlyExpanded=true"))
    }

    @Test
    fun hostedAppIdentityResolverClassifiesGoogleStubsAndEnforcesCounterexamples() {
        val gsa = HostedAppIdentityResolver.GSA_PACKAGE
        val gms = HostedAppIdentityResolver.GMS_PACKAGE
        val gemini = HostedAppIdentityResolver.GEMINI_STUB_PACKAGE
        val lens = HostedAppIdentityResolver.LENS_STUB_PACKAGE
        val assistant = HostedAppIdentityResolver.ASSISTANT_STUB_PACKAGE
        val wallet = HostedAppIdentityResolver.WALLET_STUB_PACKAGE

        // Precedence: .robin. lives under .search.assistant. and MUST resolve to Gemini, NEVER Assistant
        assertEquals(
            gemini,
            HostedAppIdentityResolver.resolveHostedStubFromComponent(
                gsa,
                "com.google.android.apps.search.assistant.surfaces.voice.robin.RobinActivity",
            ),
        )
        assertEquals(gemini, HostedAppIdentityResolver.resolveHostedStubFromComponent(gsa, ".bard.BardEntry"))
        assertEquals(gemini, HostedAppIdentityResolver.resolveHostedStubFromComponent(gsa, "RobinMainActivity"))
        assertEquals(gemini, HostedAppIdentityResolver.resolveHostedStubFromComponent(gsa, "BardMainActivity"))

        // Lens
        assertEquals(
            lens,
            HostedAppIdentityResolver.resolveHostedStubFromComponent(gsa, "com.google.android.apps.search.lens.Main"),
        )
        assertEquals(
            lens,
            HostedAppIdentityResolver.resolveHostedStubFromComponent(gsa, "com.google.android.apps.staticplugins.lens.Entry"),
        )
        assertEquals(
            lens,
            HostedAppIdentityResolver.resolveHostedStubFromComponent(gsa, "com.google.android.libraries.lens.Capture"),
        )
        assertEquals(
            lens,
            HostedAppIdentityResolver.resolveHostedStubFromComponent(gsa, "com.google.android.ornament.app.lens.Main"),
        )
        assertEquals(lens, HostedAppIdentityResolver.resolveHostedStubFromComponent(gsa, "com.google.ar.lens.Entry"))
        assertEquals(lens, HostedAppIdentityResolver.resolveHostedStubFromComponent(gsa, "LensShareActivity"))

        // Assistant
        assertEquals(
            assistant,
            HostedAppIdentityResolver.resolveHostedStubFromComponent(gsa, "com.google.android.apps.gsa.staticplugins.opa.Opa"),
        )
        assertEquals(
            assistant,
            HostedAppIdentityResolver.resolveHostedStubFromComponent(gsa, "com.google.android.apps.opa.Main"),
        )
        assertEquals(
            assistant,
            HostedAppIdentityResolver.resolveHostedStubFromComponent(gsa, "com.google.android.apps.assistant.Entry"),
        )
        assertEquals(
            assistant,
            HostedAppIdentityResolver.resolveHostedStubFromComponent(gsa, "com.google.android.apps.googleassistant.Main"),
        )
        assertEquals(
            assistant,
            HostedAppIdentityResolver.resolveHostedStubFromComponent(gsa, "com.google.android.apps.search.assistant.Home"),
        )
        assertEquals(assistant, HostedAppIdentityResolver.resolveHostedStubFromComponent(gsa, "OpaActivity"))
        assertEquals(assistant, HostedAppIdentityResolver.resolveHostedStubFromComponent(gsa, "AssistantActivity"))

        // Wallet under GMS vs merchant in-app payment sheet counterexamples
        assertEquals(
            wallet,
            HostedAppIdentityResolver.resolveHostedStubFromComponent(gms, "com.google.android.gms.pay.main.PayActivity"),
        )
        assertEquals(
            wallet,
            HostedAppIdentityResolver.resolveHostedStubFromComponent(gms, "com.google.android.gms.tapandpay.TapActivity"),
        )
        assertEquals(
            wallet,
            HostedAppIdentityResolver.resolveHostedStubFromComponent(gms, "com.google.commerce.tapandpay.Settings"),
        )
        assertEquals(wallet, HostedAppIdentityResolver.resolveHostedStubFromComponent(gms, "PayActivityV2"))
        assertNull(
            HostedAppIdentityResolver.resolveHostedStubFromComponent(
                gms,
                "com.google.android.gms.wallet.PaymentSheetActivity",
            ),
        )
        assertNull(HostedAppIdentityResolver.resolveHostedStubFromComponent(gms, "WalletFragment"))
        assertNull(HostedAppIdentityResolver.resolveHostedStubFromComponent("com.ubercab", ".robin.RobinActivity"))

        // Explicit GSA own activities & exclusions
        assertTrue(HostedAppIdentityResolver.isExplicitHostOwnActivityClass(gsa, "SearchActivity"))
        assertTrue(HostedAppIdentityResolver.isExplicitHostOwnActivityClass(gsa, ".SearchActivity"))
        assertTrue(
            HostedAppIdentityResolver.isExplicitHostOwnActivityClass(
                gsa,
                "com.google.android.apps.search.podcasts.PodcastsHomeActivity",
            ),
        )
        assertTrue(HostedAppIdentityResolver.isExplicitHostOwnActivityClass(gsa, "VoiceSearchActivity"))
        assertTrue(HostedAppIdentityResolver.isExplicitHostOwnActivityClass(gsa, "PodcastsActivity"))
        assertTrue(
            HostedAppIdentityResolver.isExplicitHostOwnActivityClass(
                gsa,
                "com.google.android.apps.search.googleapp.HomeActivity",
            ),
        )
        assertTrue(
            HostedAppIdentityResolver.isExplicitHostOwnActivityClass(
                gsa,
                "com.google.android.apps.gsa.queryentry.QueryEntryActivity",
            ),
        )
        assertTrue(
            HostedAppIdentityResolver.isExplicitHostOwnActivityClass(
                gsa,
                "com.google.android.apps.gsa.searchnow.SearchNowActivity",
            ),
        )
        assertTrue(
            HostedAppIdentityResolver.isExplicitHostOwnActivityClass(
                gsa,
                "com.google.android.apps.search.web.WebActivity",
            ),
        )
        assertTrue(
            HostedAppIdentityResolver.isExplicitHostOwnActivityClass(
                gsa,
                "com.google.android.apps.search.weather.WeatherActivity",
            ),
        )

        assertFalse(
            HostedAppIdentityResolver.isExplicitHostOwnActivityClass(
                gsa,
                "com.google.android.apps.gsa.customtabs.CustomTabsActivity",
            ),
        )
        assertFalse(HostedAppIdentityResolver.isExplicitHostOwnActivityClass(gsa, "android.app.Dialog"))
        assertFalse(
            HostedAppIdentityResolver.isExplicitHostOwnActivityClass(
                gsa,
                "com.google.android.material.bottomsheet.BottomSheetDialog",
            ),
        )
        assertFalse(HostedAppIdentityResolver.isExplicitHostOwnActivityClass(gsa, null))
        assertFalse(HostedAppIdentityResolver.isExplicitHostOwnActivityClass(gsa, "  "))
        assertFalse(HostedAppIdentityResolver.isExplicitHostOwnActivityClass(gsa, ".robin.RobinActivity"))
        assertFalse(HostedAppIdentityResolver.isExplicitHostOwnActivityClass(gms, "SearchActivity"))

        // Affinity extraction, task base eligibility & preferred launcher selection
        assertEquals(
            gemini,
            HostedAppIdentityResolver.extractStubPackageFromAffinity(
                "10294:com.google.android.apps.search.assistant.surfaces.voice.robin",
            ),
        )
        assertEquals(lens, HostedAppIdentityResolver.extractStubPackageFromAffinity("10295:com.google.ar.lens"))
        assertEquals(
            wallet,
            HostedAppIdentityResolver.extractStubPackageFromAffinity("com.google.android.apps.walletnfcrel"),
        )
        assertNull(HostedAppIdentityResolver.extractStubPackageFromAffinity("10294:com.ubercab"))

        assertTrue(HostedAppIdentityResolver.isHostOrStubTaskBaseEligible(null))
        assertTrue(HostedAppIdentityResolver.isHostOrStubTaskBaseEligible("  "))
        assertTrue(HostedAppIdentityResolver.isHostOrStubTaskBaseEligible(gsa))
        assertTrue(HostedAppIdentityResolver.isHostOrStubTaskBaseEligible(gms))
        assertTrue(HostedAppIdentityResolver.isHostOrStubTaskBaseEligible(gemini))
        assertFalse(HostedAppIdentityResolver.isHostOrStubTaskBaseEligible("com.ubercab"))
        assertFalse(HostedAppIdentityResolver.isHostOrStubTaskBaseEligible("com.whatsapp"))

        assertEquals(
            1,
            HostedAppIdentityResolver.selectPreferredLauncherIndex(
                gsa,
                listOf("VoiceSearchActivity", HostedAppIdentityResolver.GSA_PRIMARY_SEARCH_ACTIVITY),
            ),
        )
        assertEquals(
            1,
            HostedAppIdentityResolver.selectPreferredLauncherIndex(
                gsa,
                listOf(".VoiceSearchActivity", ".SearchActivity"),
            ),
        )
        assertEquals(
            0,
            HostedAppIdentityResolver.selectPreferredLauncherIndex(
                gsa,
                listOf(".VoiceSearchActivity", ".SearchActivity"),
                preferredActivityName = "com.google.android.googlequicksearchbox.VoiceSearchActivity",
            ),
        )
        assertEquals(-1, HostedAppIdentityResolver.selectPreferredLauncherIndex(gsa, emptyList()))
    }
}
