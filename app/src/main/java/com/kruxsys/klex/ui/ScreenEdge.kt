package com.kruxsys.klex.ui

/** Where a line of the screen ends for LEFT, which opens the menu there, and for RIGHT. */
object ScreenEdge {
    /**
     * Whether the view LEFT would reach really stands to the left: on the same line as the focused one, or clear of it.
     * ✅ Android also offers a row above or below whose box merely starts a little further left (people's cards start
     * further out than episodes), and LEFT from the first episode landed in the cast instead of opening the menu.
     */
    fun isBeside(focusLeft: Int, focusTop: Int, focusBottom: Int, nextRight: Int, nextTop: Int, nextBottom: Int): Boolean =
        nextRight <= focusLeft || onSameLine(focusTop, focusBottom, nextTop, nextBottom)

    /** Whether two views share a line of the screen, however little of it. */
    fun onSameLine(top: Int, bottom: Int, otherTop: Int, otherBottom: Int): Boolean = otherTop < bottom && otherBottom > top
}
