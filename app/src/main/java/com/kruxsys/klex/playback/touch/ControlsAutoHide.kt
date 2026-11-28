package com.kruxsys.klex.playback.touch

/** The player's state as far as hiding the controls is concerned (mapped from Media3 by the caller). */
enum class PlayState { IDLE, BUFFERING, READY, ENDED }

/** When the player's controls hide by themselves. */
object ControlsAutoHide {

    const val TOUCH_DEFAULT_SEC = 3
    const val TV_DEFAULT_SEC = 5

    /**
     * The hide delay. [storedSec] is Settings › Controls hide after, or null when the user never picked one.
     * ✅ Touch defaults to 3 s (a tap brings the controls back, and they sit over the picture); TV keeps 5 s.
     * An explicit choice always wins, including a deliberate 5 on a phone - so "unset" must mean the key
     * is absent, never "the value equals the old default".
     */
    fun timeoutMs(isTouch: Boolean, storedSec: Int?): Long {
        val sec = storedSec ?: if (isTouch) TOUCH_DEFAULT_SEC else TV_DEFAULT_SEC
        return sec * 1000L
    }

    /**
     * Whether the controls should stay up regardless of the timer: paused (or nothing playing), buffering
     * before the item has ever been ready, a playback error, a panel open over the player, or a finger on
     * the time bar / scrubbing the video.
     */
    fun shouldHold(
        playWhenReady: Boolean,
        state: PlayState,
        readyOnce: Boolean,
        errorHold: Boolean,
        panelOpen: Boolean,
        scrubbing: Boolean
    ): Boolean = errorHold || panelOpen || scrubbing || !playWhenReady ||
        state == PlayState.IDLE || state == PlayState.ENDED ||
        (state == PlayState.BUFFERING && !readyOnce)
}
