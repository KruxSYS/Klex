package com.kruxsys.klex.playback

import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.media3.common.util.UnstableApi
import coil.load
import com.kruxsys.klex.AppPrefs
import com.kruxsys.klex.DeviceProfile
import com.kruxsys.klex.PlexEpisode
import com.kruxsys.klex.PlexMarker
import com.kruxsys.klex.PlexServer
import com.kruxsys.klex.PlexThumbs
import com.kruxsys.klex.R
import com.kruxsys.klex.clickOnDpadCenter
import com.kruxsys.klex.loadPlexImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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

    // ✅ Auto-skip waits AUTO_SKIP_DELAY_MS (while playing) with a countdown, so BACK can still stop it.
    private var countdownId: String? = null
    private var countdownLeftMs = 0L
    private var countdownText: String? = null
    private val autoCancelled = HashSet<String>()

    // Next episode for the Up Next card: looked up once per item.
    private var nextLookupStarted = false
    private var next: PlexEpisode? = null

    /** ✅ A picture-in-picture window shows nothing but the video; skipping and moving on go on by themselves. */
    var promptsHidden = false
        set(value) {
            field = value
            if (value) hideAll()
        }

    /** A phone or tablet (the prompts are tapped, not reached with OK). */
    private val isTouch: Boolean = DeviceProfile.isTouch(root.context)

    init {
        // ✅ Reachable from the controls (Up from the timeline): focusable, OK acts, Down goes back.
        // They used to be text only, so with the controls up they couldn't be selected at all.
        skipPrompt.setOnClickListener { skip() }
        upNextCard.setOnClickListener { playNextNow() }
        for (prompt in listOf(skipPrompt, upNextCard)) {
            prompt.clickOnDpadCenter()
            prompt.nextFocusDownId = androidx.media3.ui.R.id.exo_progress
        }
        // Touch: there is no OK or BACK to name; the card is tapped.
        if (isTouch) root.findViewById<TextView?>(R.id.upNextHint)?.text = "Tap to play now"
    }

    /** A Skip or Up Next prompt has focus. */
    val isPromptFocused: Boolean get() = skipPrompt.hasFocus() || upNextCard.hasFocus()

    /** Focus the visible prompt (Up Next before Skip); false when none is showing. */
    fun requestPromptFocus(): Boolean = when {
        isUpNextVisible -> upNextCard.requestFocus()
        isSkipVisible -> skipPrompt.requestFocus()
        else -> false
    }

    val isSkipVisible: Boolean get() = skipPrompt.isVisible
    val isUpNextVisible: Boolean get() = upNextCard.isVisible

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

    /** An auto-skip is counting down. */
    val isAutoSkipPending: Boolean get() = countdownId != null

    /** BACK during an auto-skip countdown: don't auto-skip this marker (Skip stays offered). */
    fun cancelAutoSkip(): Boolean {
        val id = countdownId ?: return false
        autoCancelled.add(id)
        countdownId = null
        countdownText = null
        ui.showMessage("Auto-skip cancelled")
        return true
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
        val pos = playback.positionMs
        val dur = player.duration.takeIf { it > 0 } ?: meta?.durationMs ?: 0L
        val markers = meta?.markers.orEmpty()

        val marker = markers.firstOrNull { pos >= it.startMs && pos < it.endMs - 500 }
        activeMarker = marker
        handleMarker(marker, pos, dur)

        updateUpNext(pos, dur, markers)
    }

    private fun handleMarker(marker: PlexMarker?, pos: Long, dur: Long) {
        val id = marker?.let(::markerId)
        if (id != countdownId) {
            // Left the marker (or it's a new one): any countdown for another marker is over.
            countdownId = null
            countdownText = null
        }
        if (marker == null || id == null) {
            hideSkip()
            return
        }
        val isCredits = marker.type == "credits"
        // ✅ Only roll on when there is a next episode. On a series finale this used to call advance()
        // anyway: "No next episode", credits not skipped, and `advancing` stuck on, which hid every
        // prompt for the rest of the item. Without one, the credits are skipped like any others.
        val rollsOnToNext = isCredits && isFinalCredits(marker, dur) && wantsUpNext() && next != null
        val auto = (marker.type == "intro" && prefs.autoSkipIntro) || (isCredits && prefs.autoSkipCredits)

        if (auto && id !in skipped && id !in autoCancelled && ui.canAdvance) {
            if (countdownId != id) {
                countdownId = id
                // ✅ The marker stops being active 500 ms before its end, so a countdown longer than what's
                // left would never finish and the skip would silently not happen: fit it (0 = skip now).
                val window = marker.endMs - 500L - pos - TICK_MS
                countdownLeftMs = AUTO_SKIP_DELAY_MS.coerceAtMost(window).coerceAtLeast(0L)
            } else if (player.playWhenReady) {
                countdownLeftMs -= TICK_MS
            }
            if (countdownLeftMs <= 0L) {
                countdownId = null
                countdownText = null
                skipped.add(id)
                when {
                    rollsOnToNext -> advance()
                    isCredits -> {
                        player.seekTo(marker.endMs)
                        ui.showMessage("Skipped credits")
                    }
                    else -> {
                        player.seekTo(marker.endMs)
                        ui.showMessage("Skipped intro")
                    }
                }
                hideSkip()
                return
            }
            val seconds = (countdownLeftMs + 999L) / 1000L
            val what = when {
                rollsOnToNext -> "Next episode"
                isCredits -> "Skipping credits"
                else -> "Skipping intro"
            }
            countdownText = "$what in ${seconds}s  ·  BACK to cancel"
            // With the Up Next card up, the card carries the countdown (updateUpNext).
            if (rollsOnToNext && isUpNextVisible) {
                hideSkip()
            } else {
                skipPrompt.text = countdownText
                show(skipPrompt)
            }
            return
        }

        // The Up Next card offers "play now" in place of skipping final credits.
        if (id in skipped || (rollsOnToNext && isUpNextVisible)) {
            hideSkip()
            return
        }
        val label = if (isCredits) "Skip Credits" else "Skip Intro"
        // The remote's "· OK" hint means nothing on touch.
        skipPrompt.text = if (isTouch) label else "$label  ·  OK"
        show(skipPrompt)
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

        val next = next
        if (pos < start || next == null) {
            hideUpNext()
            return
        }

        if (upNextCard.visibility != View.VISIBLE) {
            upNextTitle.text = listOf(ItemTitle.numbers(next.seasonIndex, next.episodeIndex), next.title).filter { it.isNotBlank() }.joinToString(" · ")
            upNextArt.loadPlexImage(ui.playbackServer, next.thumb ?: nowPlaying.meta?.grandparentThumb, 320, 180, crossfade = false)
            show(upNextCard)
        }
        val secondsLeft = ((dur - pos) / 1000L).coerceAtLeast(0L)
        upNextLabel.text = countdownText?.takeIf { countdownId != null } ?: "Up next in ${secondsLeft}s"

        // A transcoded stream can stop a moment short of its duration without ending, so treat
        // the last second as the end.
        if (pos >= dur - 1000L && player.playWhenReady) advance()
    }

    private fun wantsUpNext(): Boolean =
        nowPlaying.isEpisode && prefs.autoPlayNext && ui.canAdvance && !dismissed

    private fun ensureNext() {
        if (nextLookupStarted) return
        // Only once it can actually start, or a moment without a server meant no lookup at all.
        val key = itemKey ?: return
        val server = ui.playbackServer ?: return
        nextLookupStarted = true
        scope.launch {
            try {
                val episode = nextEpisodes.nextFor(server, key)
                if (itemKey == key) next = episode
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

    /** There was no next episode after all: this item keeps its prompts. */
    fun onNoNextEpisode() {
        advancing = false
        next = null
    }

    private fun resetFor(key: String?) {
        itemKey = key
        skipped.clear()
        dismissed = false
        advancing = false
        nextLookupStarted = false
        next = null
        activeMarker = null
        countdownId = null
        countdownText = null
        autoCancelled.clear()
        hideAll()
    }

    /** The credits that run to the end, as opposed to a mid-show tag. */
    private fun isFinalCredits(m: PlexMarker, dur: Long): Boolean =
        m.final || (dur > 0 && m.endMs >= dur - 120_000L)

    private fun markerId(m: PlexMarker) = "${m.type}:${m.startMs}"

    private fun show(prompt: View) {
        if (!promptsHidden) prompt.visibility = View.VISIBLE
    }

    private fun hideSkip() = hide(skipPrompt)

    private fun hideUpNext() = hide(upNextCard)

    /** Hide a prompt; if it had focus, focus returns to the controls instead of being lost. */
    private fun hide(prompt: View) {
        if (prompt.isGone) return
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
        const val AUTO_SKIP_DELAY_MS = 5_000L
        const val UP_NEXT_LEAD_MS = 30_000L  // without a credits marker, offer the next episode this close to the end
        const val PREFETCH_LEAD_MS = 90_000L
    }
}
