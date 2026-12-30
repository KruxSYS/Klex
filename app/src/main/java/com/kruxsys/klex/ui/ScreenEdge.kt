package com.kruxsys.klex.ui

/** Where a screen ends for LEFT, which opens the menu there. */
object ScreenEdge {
    /**
     * Whether the view LEFT would reach really stands to the left: on the same line as the focused one, or clear of it.
     * ✅ Android also offers a row above or below whose box merely starts a little further left (people's cards start
     * further out than episodes), and LEFT from the first episode landed in the cast instead of opening the menu.
     */
    fun isBeside(focusLeft: Int, focusTop: Int, focusBottom: Int, nextRight: Int, nextTop: Int, nextBottom: Int): Boolean =
        nextRight <= focusLeft || (nextTop < focusBottom && nextBottom > focusTop)
}
