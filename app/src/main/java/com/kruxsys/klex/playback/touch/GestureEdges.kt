package com.kruxsys.klex.playback.touch

import kotlin.math.max

/** System-gesture insets in px (left, top, right, bottom), copied out of WindowInsets by the caller. */
data class EdgeInsets(val left: Int = 0, val top: Int = 0, val right: Int = 0, val bottom: Int = 0)

object GestureEdges {

    /** The guaranteed edge on every side, in dp (3-button navigation and API 29 report no gesture insets). */
    const val MIN_EDGE_DP = 24f

    /**
     * Whether a drag starting at ([x], [y]) on a [width] × [height] view belongs to the system: Back swipes,
     * the transient bars, the notification shade. ✅ Each side is at least [minEdgePx] wide so a swipe from
     * the very edge never scrubs, whatever the device reports.
     */
    fun excluded(x: Float, y: Float, width: Float, height: Float, insets: EdgeInsets, minEdgePx: Float): Boolean {
        val left = max(insets.left.toFloat(), minEdgePx)
        val top = max(insets.top.toFloat(), minEdgePx)
        val right = max(insets.right.toFloat(), minEdgePx)
        val bottom = max(insets.bottom.toFloat(), minEdgePx)
        return x < left || x > width - right || y < top || y > height - bottom
    }
}
