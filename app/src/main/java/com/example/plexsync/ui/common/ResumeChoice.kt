package com.example.plexsync.ui.common

import com.example.plexsync.ResumeMode
import com.example.plexsync.ui.BrowseHost
import com.example.plexsync.ui.PanelOption

/**
 * Start a title picked from a Continue Watching card or the episode grid, following Settings > Partly
 * watched titles. [resumeMs] is null when there's nothing worth resuming; [start] plays from a position.
 */
fun BrowseHost.playPartlyWatched(
    title: String,
    ratingKey: String,
    resumeMs: Long?,
    continueWatching: Boolean,
    start: (Long) -> Unit = { play(ratingKey, it) }
) {
    if (resumeMs == null) return start(0L)
    when (prefs.resumeMode) {
        ResumeMode.RESUME -> start(resumeMs)
        ResumeMode.START -> start(0L)
        ResumeMode.ASK -> askResume(title, resumeMs, start)
        // Default: Continue Watching resumes straight away, a partly watched episode asks.
        else -> if (continueWatching) start(resumeMs) else askResume(title, resumeMs, start)
    }
}

private fun BrowseHost.askResume(title: String, resumeMs: Long, start: (Long) -> Unit) =
    showOptions(title, listOf(PanelOption("Resume from ${formatClock(resumeMs)}"), PanelOption("Play from start"))) { i ->
        start(if (i == 0) resumeMs else 0L)
    }
