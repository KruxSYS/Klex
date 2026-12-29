package com.kruxsys.klex.ui.common

import com.kruxsys.klex.ResumeMode
import com.kruxsys.klex.playback.ItemTitle
import com.kruxsys.klex.ui.BrowseHost
import com.kruxsys.klex.ui.PanelOption

/**
 * Start a title picked from a Continue Watching card or the episode grid, following Settings > Partly
 * watched titles. [resumeMs] is null when there's nothing worth resuming; [start] plays from a position
 * (by default on [serverId], the item's own server, named [about] while it loads).
 */
fun BrowseHost.playPartlyWatched(
    title: String,
    ratingKey: String,
    resumeMs: Long?,
    continueWatching: Boolean,
    serverId: String? = null,
    about: ItemTitle? = null,
    start: (Long) -> Unit = { play(ratingKey, it, serverId, about) }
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
