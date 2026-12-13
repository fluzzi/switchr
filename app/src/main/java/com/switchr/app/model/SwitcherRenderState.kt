package com.switchr.app.model

/**
 * Immutable render snapshot consumed by [com.switchr.app.render.SwitcherRenderer].
 * Uses defensive unmodifiable copying on [items] so external list mutations cannot corrupt state.
 */
class SwitcherRenderState private constructor(
    val mode: SwitcherMode,
    val activeEdge: EdgeSide,
    val items: List<SwitcherItemModel>,
    val selectedIndex: Int,
    val anchorY: Float,
    val bottomUpOrder: Boolean,
    val morphProgress: Float,
    val closeGestureProgress: Float,
) {
    init {
        require(anchorY.isFinite()) { "anchorY must be finite" }
        require(morphProgress.isFinite() && morphProgress in 0f..1f) {
            "morphProgress must be in 0f..1f"
        }
        require(closeGestureProgress.isFinite() && closeGestureProgress in 0f..1f) {
            "closeGestureProgress must be in 0f..1f"
        }
        require(
            (items.isEmpty() && selectedIndex == -1) ||
                selectedIndex == -1 ||
                selectedIndex in items.indices,
        ) {
            "selectedIndex ($selectedIndex) invalid for items size (${items.size})"
        }
    }

    fun copy(
        mode: SwitcherMode = this.mode,
        activeEdge: EdgeSide = this.activeEdge,
        items: List<SwitcherItemModel> = this.items,
        selectedIndex: Int = this.selectedIndex,
        anchorY: Float = this.anchorY,
        bottomUpOrder: Boolean = this.bottomUpOrder,
        morphProgress: Float = this.morphProgress,
        closeGestureProgress: Float = this.closeGestureProgress,
    ): SwitcherRenderState = invoke(
        mode = mode,
        activeEdge = activeEdge,
        items = items,
        selectedIndex = selectedIndex,
        anchorY = anchorY,
        bottomUpOrder = bottomUpOrder,
        morphProgress = morphProgress,
        closeGestureProgress = closeGestureProgress,
    )

    operator fun component1(): SwitcherMode = mode
    operator fun component2(): EdgeSide = activeEdge
    operator fun component3(): List<SwitcherItemModel> = items
    operator fun component4(): Int = selectedIndex
    operator fun component5(): Float = anchorY
    operator fun component6(): Boolean = bottomUpOrder
    operator fun component7(): Float = morphProgress
    operator fun component8(): Float = closeGestureProgress

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SwitcherRenderState) return false
        return mode == other.mode &&
            activeEdge == other.activeEdge &&
            items == other.items &&
            selectedIndex == other.selectedIndex &&
            anchorY == other.anchorY &&
            bottomUpOrder == other.bottomUpOrder &&
            morphProgress == other.morphProgress &&
            closeGestureProgress == other.closeGestureProgress
    }

    override fun hashCode(): Int {
        var result = mode.hashCode()
        result = 31 * result + activeEdge.hashCode()
        result = 31 * result + items.hashCode()
        result = 31 * result + selectedIndex
        result = 31 * result + anchorY.hashCode()
        result = 31 * result + bottomUpOrder.hashCode()
        result = 31 * result + morphProgress.hashCode()
        result = 31 * result + closeGestureProgress.hashCode()
        return result
    }

    override fun toString(): String =
        "SwitcherRenderState(mode=$mode, activeEdge=$activeEdge, items=$items, " +
            "selectedIndex=$selectedIndex, anchorY=$anchorY, bottomUpOrder=$bottomUpOrder, " +
            "morphProgress=$morphProgress, closeGestureProgress=$closeGestureProgress)"

    companion object {
        operator fun invoke(
            mode: SwitcherMode = SwitcherMode.HIDDEN,
            activeEdge: EdgeSide = EdgeSide.RIGHT,
            items: List<SwitcherItemModel> = emptyList(),
            selectedIndex: Int = -1,
            anchorY: Float = 0f,
            bottomUpOrder: Boolean = false,
            morphProgress: Float = 0f,
            closeGestureProgress: Float = 0f,
        ): SwitcherRenderState = SwitcherRenderState(
            mode = mode,
            activeEdge = activeEdge,
            items = java.util.List.copyOf(items),
            selectedIndex = selectedIndex,
            anchorY = anchorY,
            bottomUpOrder = bottomUpOrder,
            morphProgress = morphProgress,
            closeGestureProgress = closeGestureProgress,
        )
    }
}
