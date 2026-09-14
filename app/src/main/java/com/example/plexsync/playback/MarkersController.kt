package com.example.plexsync.playback

import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.media3.common.util.UnstableApi
import coil.load
import com.example.plexsync.AppPrefs
import com.example.plexsync.PlexApi
import com.example.plexsync.PlexMarker
import com.example.plexsync.PlexPlaybackMeta
import com.example.plexsync.PlexServer
import com.example.plexsync.PlexThumbs
import com.example.plexsync.R
import com.example.plexsync.clickOnDpadCenter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Skip Intro / Skip Credits prompts, auto-skip, and the Up Next card, driven by Plex markers
 * (mirrors webui/js/autoplay.js). Prompts only appear while relevant.
 *
 * Only the host, or someone watching alone, auto-skips or advances; a room viewer follows the host,
 * though they can still skip manually (their seek is sent to the room like any other).
 */
@UnstableApi
class MarkersController(
    private val scope: CoroutineScope,
    private val playback: PlaybackController,
    private val nowPlaying: NowPlaying,
    private val prefs: AppPrefs,
    private val nextEpisodes: NextEpisodeResolver,
    private val api: PlexApi,
    root: View,
    private val ui: Ui
) {
    interface Ui {
        val isPlayerVisible: Boolean
        /** False for a room viewer: the host decides when to skip or move on. */
        val canAdvance: Boolean
        /** The server the playing item is on. */
        val playbackServer: PlexServer?
        fun playNext()
        fun showMessage(text: String)
        /** A focused prompt went away: put focus back on the player controls. */
        fun focusControls()
    }

    private val player get() = playback.player

    private val skipPrompt: TextView = root.findViewById(R.id.skipPrompt)
    private val upNextCard: View = root.findViewById(R.id.upNextCard)
    private val upNextArt: ImageView = root.findViewById(R.id.upNextArt)
    private val upNextLabel: TextView = root.findViewById(R.id.upNextLabel)
    private val upNextTitle: TextView = root.findViewById(R.id.upNextTitle)

    private var job: Job? = null
    private var itemKey: String? = null
    private var activeMarker: PlexMarker? = null
    private val skipped = HashSet<String>()
    private var dismissed = false
    private var advancing = false

    // Next episode for the Up Next card: looked up once per item.
    private var nextLookupStarted = false
    private var nextMeta: PlexPlaybackMeta? = null

    init {
        // ✅ Reachable from the controls (Up from the timeline): focusable, OK acts, Down goes back.
        // They used to be text only, so with the controls up they couldn't be selected at all.
        skipPrompt.setOnClickListener { skip() }
        upNextCard.setOnClickListener { playNextNow() }
        for (prompt in listOf(skipPrompt, upNextCard)) {
            prompt.clickOnDpadCenter()
            prompt.nextFocusDownId = androidx.media3.ui.R.id.exo_progress
        }
    }

    /** A Skip or Up Next prompt has focus. */
    val isPromptFocused: Boolean get() = skipPrompt.hasFocus() || upNextCard.hasFocus()

    /** Focus the visible prompt (Up Next before Skip); false when none is showing. */
    fun requestPromptFocus(): Boolean = when {
        isUpNextVisible -> upNextCard.requestFocus()
        isSkipVisible -> skipPrompt.requestFocus()
        else -> false
    }

    val isSkipVisible: Boolean get() = skipPrompt.visibility == View.VISIBLE
    val isUpNextVisible: Boolean get() = upNextCard.visibility == View.VISIBLE

    /** The viewer dismissed Up Next for this item: don't roll on when it ends either. */
    val isUpNextDismissed: Boolean get() = dismissed

    fun start() {
        job?.cancel()
        job = scope.launch {
            while (isActive) {
                if (ui.isPlayerVisible) tick() else hideAll()
                delay(TICK_MS)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        itemKey = null
        hideAll()
    }

    /** OK on a visible Skip prompt. */
    fun skip() {
        val m = activeMarker ?: return
        skipped.add(markerId(m))
        player.seekTo(m.endMs)
        hideSkip()
    }

    /** OK on the Up Next card. */
    fun playNextNow() {
        if (!isUpNextVisible) return
        advance()
    }

    /** BACK on the Up Next card: don't offer or auto-play the next episode for this item. */
    fun dismissUpNext() {
        dismissed = true
        hideUpNext()
    }

    private fun tick() {
        val key = nowPlaying.ratingKey
        if (key != itemKey) resetFor(key)
        if (key == null || advancing) {
            hideAll()
            return
        }

        val meta = nowPlaying.meta
        val pos = player.currentPosition
        val dur = player.duration.takeIf { it > 0 } ?: meta?.durationMs ?: 0L
        val markers = meta?.markers.orEmpty()

        val marker = markers.firstOrNull { pos >= it.startMs && pos < it.endMs - 500 }
        activeMarker = marker
        handleMarker(marker, dur)

        updateUpNext(pos, dur, markers)
    }

    private fun handleMarker(marker: PlexMarker?, dur: Long) {
        if (marker == null) {
            hideSkip()
            return
        }
        val id = markerId(marker)
        val isCredits = marker.type == "credits"
        val rollsOnToNext = isCredits && isFinalCredits(marker, dur) && wantsUpNext()

        if (id !in skipped && ui.canAdvance) {
            if (marker.type == "intro" && prefs.autoSkipIntro) {
                skipped.add(id)
                player.seekTo(marker.endMs)
                ui.showMessage("Skipped intro")
                hideSkip()
                return
            }
            if (isCredits && prefs.autoSkipCredits) {
                skipped.add(id)
                if (rollsOnToNext) {
                    advance()
                } else {
                    player.seekTo(marker.endMs)
                    ui.showMessage("Skipped credits")
                }
                hideSkip()
                return
            }
        }

        // The Up Next card offers "play now" in place of skipping final credits.
        if (id in skipped || (rollsOnToNext && isUpNextVisible)) {
            hideSkip()
            return
        }
        skipPrompt.text = if (isCredits) "Skip Credits  ·  OK" else "Skip Intro  ·  OK"
        skipPrompt.visibility = View.VISIBLE
    }

    private fun updateUpNext(pos: Long, dur: Long, markers: List<PlexMarker>) {
        if (!wantsUpNext() || dur <= 0L) {
            hideUpNext()
            return
        }

        val finalCredits = markers.filter { it.type == "credits" }.firstOrNull { isFinalCredits(it, dur) }
        val start = finalCredits?.startMs ?: (dur - UP_NEXT_LEAD_MS).coerceAtLeast(0L)

        // Look the next episode up a little before it's needed, so the card is ready.
        if (pos >= start - PREFETCH_LEAD_MS) ensureNext()

        val next = nextMeta
        if (pos < start || next == null) {
            hideUpNext()
            return
        }

        if (upNextCard.visibility != View.VISIBLE) {
            upNextTitle.text = listOfNotNull(
                listOfNotNull(next.parentIndex?.let { "S$it" }, next.index?.let { "E$it" }).joinToString(" ").ifBlank { null },
                next.title
            ).joinToString(" · ")
            val server = ui.playbackServer
            val url = server?.let { PlexThumbs.buildImageUrl(it.baseUrl, it.accessToken, next.thumb ?: next.grandparentThumb, 320, 180) }
            if (url != null) upNextArt.load(url) else upNextArt.setImageDrawable(null)
            upNextCard.visibility = View.VISIBLE
        }
        val secondsLeft = ((dur - pos) / 1000L).coerceAtLeast(0L)
        upNextLabel.text = "Up next in ${secondsLeft}s"

        // A transcoded stream can stop a moment short of its duration without ending, so treat
        // the last second as the end.
        if (pos >= dur - 1000L && player.playWhenReady) advance()
    }

    private fun wantsUpNext(): Boolean =
        nowPlaying.isEpisode && prefs.autoPlayNext && ui.canAdvance && !dismissed

    private fun ensureNext() {
        if (nextLookupStarted) return
        nextLookupStarted = true
        val key = itemKey ?: return
        val server = ui.playbackServer ?: return
        scope.launch {
            try {
                val nextKey = nextEpisodes.nextFor(server, key) ?: return@launch
                val m = withContext(Dispatchers.IO) { api.fetchPlaybackMeta(server.baseUrl, server.accessToken, nextKey) }
                if (itemKey == key) nextMeta = m
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                // No card; the end-of-episode fallback still tries to advance.
            }
        }
    }

    private fun advance() {
        if (advancing) return
        advancing = true
        hideAll()
        ui.playNext()
    }

    private fun resetFor(key: String?) {
        itemKey = key
        skipped.clear()
        dismissed = false
        advancing = false
        nextLookupStarted = false
        nextMeta = null
        activeMarker = null
        hideAll()
    }

    /** The credits that run to the end, as opposed to a mid-show tag. */
    private fun isFinalCredits(m: PlexMarker, dur: Long): Boolean =
        m.final || (dur > 0 && m.endMs >= dur - 120_000L)

    private fun markerId(m: PlexMarker) = "${m.type}:${m.startMs}"

    private fun hideSkip() = hide(skipPrompt)

    private fun hideUpNext() = hide(upNextCard)

    /** Hide a prompt; if it had focus, focus returns to the controls instead of being lost. */
    private fun hide(prompt: View) {
        if (prompt.visibility == View.GONE) return
        val hadFocus = prompt.hasFocus()
        prompt.visibility = View.GONE
        if (hadFocus) ui.focusControls()
    }

    private fun hideAll() {
        hideSkip()
        hideUpNext()
    }

    private companion object {
        const val TICK_MS = 500L
        const val UP_NEXT_LEAD_MS = 30_000L  // without a credits marker, offer the next episode this close to the end
        const val PREFETCH_LEAD_MS = 90_000L
    }
}
