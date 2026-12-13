package com.switchr.app.render

import com.switchr.app.model.EdgeSide
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.model.SwitcherMode
import com.switchr.app.model.SwitcherRenderState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun assertThrowsIllegalArgument(caseName: String, block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IllegalArgumentException for: $caseName")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }
}
