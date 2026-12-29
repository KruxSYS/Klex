package com.kruxsys.klex.playback

/** What happens when something has played to its end. Pure. */
enum class EndOfItem {
    /** Leave the last picture: a room's viewer waits for the host, and a small window (or the background) has nowhere to go back to. */
    STAY,
    NEXT_EPISODE,

    /** Back to the screen it was started from. ✅ It used to sit on the last frame until BACK. */
    CLOSE;

    companion object {
        fun decide(followsHost: Boolean, inFront: Boolean, mayPlayNext: Boolean): EndOfItem = when {
            followsHost -> STAY
            mayPlayNext -> NEXT_EPISODE
            inFront -> CLOSE
            else -> STAY
        }
    }
}
