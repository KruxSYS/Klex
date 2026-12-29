package com.kruxsys.klex.playback

import android.view.View
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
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

    private val prompts: View = root.findViewById(R.id.playerPrompts)

    private val skipPrompt: View = root.findViewById(R.id.skipPrompt)
    private val skipLabel: TextView = root.findViewById(R.id.skipPromptLabel)
    private val skipHint: TextView = root.findViewById(R.id.skipPromptHint)
    private val skipCancel: View = root.findViewById(R.id.skipPromptCancel)
    private val skipCountdown: ProgressBar = root.findViewById(R.id.skipPromptCountdown)
    private val skipFader = Fader(skipPrompt)

    private val upNextCard: View = root.findViewById(R.id.upNextCard)
    private val upNextFader = Fader(upNextCard)
    private val upNextArt: ImageView = root.findViewById(R.id.upNextArt)
    private val upNextLabel: TextView = root.findViewById(R.id.upNextLabel)
    private val upNextTitle: TextView = root.findViewById(R.id.upNextTitle)
    private val upNextHint: TextView = root.findViewById(R.id.upNextHint)
    private val upNextCountdown: ProgressBar = root.findViewById(R.id.upNextCountdown)

    private var job: Job? = null
    private var itemKey: String? = null
    private var activeMarker: PlexMarker? = null
    private val skipped = HashSet<String>()
    private var dismissed = false
    private var advancing = false

    // ✅ Auto-skip waits AUTO_SKIP_DELAY_MS (while playing) with a countdown, so BACK can still stop it.
    private var countdownId: String? = null
    private var countdownLeftMs = 0L
    private var countdownTotalMs = 0L
    private var countdownFor = PromptText.Skip.INTRO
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

    /** The player's controls are up, so OK and BACK are theirs. */
    private var controlsUp = false

    /** A phone or tablet (the prompts are tapped, not reached with OK). */
    private val isTouch: Boolean = DeviceProfile.isTouch(root.context)
    private val isPhone: Boolean = DeviceProfile.isPhone(root.context)

    init {
        // ✅ Reachable from the controls (Up from the timeline): focusable, OK acts, Down goes back.
        // They used to be text only, so with the controls up they couldn't be selected at all.
        skipPrompt.setOnClickListener { skip() }
        upNextCard.setOnClickListener { playNextNow() }
        for (prompt in listOf(skipPrompt, upNextCard)) {
            prompt.clickOnDpadCenter()
            prompt.nextFocusDownId = androidx.media3.ui.R.id.exo_progress
        }
        // Touch has no BACK key to name: a cross does what BACK does on a TV.
        skipCancel.setOnClickListener { cancelAutoSkip() }
        root.findViewById<View>(R.id.upNextClose).apply {
            isVisible = isTouch
            setOnClickListener {
                cancelAutoSkip()
                dismissUpNext()
            }
        }
    }

    /** The prompts stand in the corner, or [raisedBy] px higher to clear the controls while those are up. */
    fun onControls(up: Boolean, raisedBy: Int) {
        controlsUp = up
        // ✅ With its picture the card reaches the skip button in the middle of a phone's screen.
        upNextArt.isVisible = !(up && isPhone)
        prompts.animate().translationY(-raisedBy.toFloat()).setDuration(Fader.IN_MS).start()
        updateHints()
    }

    private fun updateHints() {
        val counting = countdownId != null
        val hint = PromptText.skipHint(isTouch, controlsUp, counting)
        skipHint.isVisible = hint != null
        skipHint.text = hint
        skipCancel.isVisible = isTouch && counting
        skipCountdown.isVisible = counting
        // Its line stays, so the card keeps its size.
        upNextHint.text = PromptText.upNextHint(isTouch, controlsUp, counting).orEmpty()
    }

    /** A Skip or Up Next prompt has focus. */
    val isPromptFocused: Boolean get() = skipPrompt.hasFocus() || upNextCard.hasFocus()

    /** Focus the visible prompt (Up Next before Skip); false when none is showing. */
    fun requestPromptFocus(): Boolean = when {
        isUpNextVisible -> upNextCard.requestFocus()
        isSkipVisible -> skipPrompt.requestFocus()
        else -> false
    }

    val isSkipVisible: Boolean get() = skipFader.isShown
    val isUpNextVisible: Boolean get() = upNextFader.isShown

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
        updateHints()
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
                countdownTotalMs = countdownLeftMs
                skipCountdown.progress = 0
            } else if (player.playWhenReady) {
                countdownLeftMs -= TICK_MS
            }
            if (countdownLeftMs <= 0L) {
                countdownId = null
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
            countdownFor = when {
                rollsOnToNext -> PromptText.Skip.NEXT
                isCredits -> PromptText.Skip.CREDITS
                else -> PromptText.Skip.INTRO
            }
            // With the Up Next card up, the card carries the countdown (updateUpNext).
            if (rollsOnToNext && isUpNextVisible) {
                hideSkip()
            } else {
                skipLabel.text = countdownText()
                skipCountdown.setProgress(PromptText.elapsed(countdownLeftMs, countdownTotalMs), true)
                updateHints()
                show(skipFader)
            }
            return
        }

        // The Up Next card offers "play now" in place of skipping final credits.
        if (id in skipped || (rollsOnToNext && isUpNextVisible)) {
            hideSkip()
            return
        }
        skipLabel.text = (if (isCredits) PromptText.Skip.CREDITS else PromptText.Skip.INTRO).offer
        updateHints()
        show(skipFader)
    }

    private fun countdownText() = PromptText.counting(countdownFor, (countdownLeftMs + 999L) / 1000L)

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

        val counting = countdownId != null
        updateHints()
        if (!isUpNextVisible) {
            upNextTitle.text = listOf(ItemTitle.numbers(next.seasonIndex, next.episodeIndex), next.title).filter { it.isNotBlank() }.joinToString(" · ")
            upNextArt.loadPlexImage(ui.playbackServer, next.thumb ?: nowPlaying.meta?.grandparentThumb, 320, 180, crossfade = false)
            upNextCountdown.progress = 0
            show(upNextFader)
        }
        upNextLabel.text = if (counting) countdownText() else PromptText.upNext((dur - pos) / 1000L)
        val waited = if (counting) PromptText.elapsed(countdownLeftMs, countdownTotalMs) else PromptText.elapsed(dur - pos, dur - start)
        upNextCountdown.setProgress(waited, true)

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
        autoCancelled.clear()
        hideAll()
    }

    /** The credits that run to the end, as opposed to a mid-show tag. */
    private fun isFinalCredits(m: PlexMarker, dur: Long): Boolean =
        m.final || (dur > 0 && m.endMs >= dur - 120_000L)

    private fun markerId(m: PlexMarker) = "${m.type}:${m.startMs}"

    private fun show(prompt: Fader) {
        if (!promptsHidden) prompt.show()
    }

    private fun hideSkip() = hide(skipFader)

    private fun hideUpNext() = hide(upNextFader)

    /** Hide a prompt; if it had focus, focus returns to the controls instead of being lost. */
    private fun hide(prompt: Fader) {
        if (!prompt.isShown) return
        val hadFocus = prompt.view.hasFocus()
        // A small window or a closed player has no time for a fade.
        if (promptsHidden || !ui.isPlayerVisible) prompt.hideNow() else prompt.hide()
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
