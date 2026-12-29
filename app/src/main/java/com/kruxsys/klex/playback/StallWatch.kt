package com.kruxsys.klex.playback

/**
 * Decides when a stream that keeps failing to load has lost its connection. Requests are repeated quietly while
 * the buffer still plays, so a short dropout goes unnoticed; the viewer hears about it only once the picture has
 * stood still for a while: after [LONGEST_WAIT_MS] at most, sooner when requests were failing long before that.
 *
 * A slow server isn't a lost connection: without a failed request the wait goes on. Pure; times are any steady
 * clock in ms.
 */
class StallWatch {
    private var waitingSince: Long? = null
    private var failingSince: Long? = null

    /** Nothing plays: a load started, or the buffer ran dry. Repeated calls keep the first time. */
    fun onWaiting(nowMs: Long) {
        if (waitingSince == null) waitingSince = nowMs
    }

    /** It plays (again). Requests may still be failing behind it. */
    fun onPlaying() {
        waitingSince = null
    }

    /** A request couldn't reach the server ([ErrorRecovery.isConnectionLoss]). */
    fun onFailure(nowMs: Long) {
        if (failingSince == null) failingSince = nowMs
    }

    /** Data arrived: the connection is back. */
    fun onProgress() {
        failingSince = null
    }

    fun reset() {
        waitingSince = null
        failingSince = null
    }

    fun isLost(nowMs: Long): Boolean {
        val waited = nowMs - (waitingSince ?: return false)
        val failed = nowMs - (failingSince ?: return false)
        return waited >= LONGEST_WAIT_MS || (waited >= SHORTEST_WAIT_MS && failed >= FAILING_LONG_MS)
    }

    companion object {
        const val LONGEST_WAIT_MS = 12_000L
        const val SHORTEST_WAIT_MS = 4_000L
        const val FAILING_LONG_MS = 10_000L
    }
}
