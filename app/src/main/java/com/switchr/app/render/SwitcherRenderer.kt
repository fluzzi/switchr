package com.switchr.app.render

import com.switchr.app.model.EdgeSide
import com.switchr.app.model.SwitcherItemModel
import com.switchr.app.model.SwitcherRenderState

data class QuickFlipEvent(
    val edge: EdgeSide,
    val targetItem: SwitcherItemModel,
)

/**
 * Hardware-accelerated 120 Hz overlay rendering contract.
 * Implementations in TKT-005+ must use native View/Canvas primitives rather than Jetpack Compose overlay views.
 */
interface SwitcherRenderer {
    val currentState: SwitcherRenderState

    fun render(state: SwitcherRenderState)

    fun triggerQuickFlipFeedback(edge: EdgeSide, targetItem: SwitcherItemModel)

    fun dismiss()
}

class NoOpSwitcherRenderer : SwitcherRenderer {
    @Volatile
    override var currentState: SwitcherRenderState = SwitcherRenderState()
        private set

    @Volatile
    var lastQuickFlip: QuickFlipEvent? = null
        private set

    override fun render(state: SwitcherRenderState) {
        currentState = state
    }

    override fun triggerQuickFlipFeedback(edge: EdgeSide, targetItem: SwitcherItemModel) {
        lastQuickFlip = QuickFlipEvent(edge = edge, targetItem = targetItem)
    }

    override fun dismiss() {
        currentState = SwitcherRenderState()
        lastQuickFlip = null
    }
}
