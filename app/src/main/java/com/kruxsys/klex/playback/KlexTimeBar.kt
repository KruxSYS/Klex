package com.kruxsys.klex.playback

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.KeyEvent
import androidx.annotation.ColorRes
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.TimeBar
import com.kruxsys.klex.R

/**
 * The player's time bar: a thin line that grows while it has the focus or a finger on it. Chapters are gaps in the
 * line and people in a room are dots above it, so both show at once and a viewer in sync isn't hidden by the handle.
 *
 * It may sit at `exo_progress`, unlike other custom views: Media3 casts that id to `TimeBar`, which this is. Scrubbing,
 * keys and accessibility are Media3's; only the drawing and the key steps are ours. ✅ The line starts and ends where
 * Media3 maps a touch to a time: half of `scrubber_dragged_size` (`Widget.Klex.TimeBar`) in from each side.
 */
@UnstableApi
class KlexTimeBar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : DefaultTimeBar(context, attrs) {

    /** Someone else in the room. */
    data class Person(val positionMs: Long, val isHost: Boolean)

    /** Grown without focus or a finger: the bars that only show where a skip or a swipe goes. */
    var emphasised = false
        set(value) {
            field = value
            updateGrowth(animate = false)
        }

    var chapterStartsMs: List<Long> = emptyList()
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var people: List<Person> = emptyList()
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private var durationMs = 0L
    private var positionMs = 0L
    private var bufferedMs = 0L
    private var scrubMs: Long? = null
    private var lastKeyAt = 0L

    /** 0 at rest, 1 grown. */
    private var growth = 0f
    private var target = 0f
    private var animator: ValueAnimator? = null

    private val inset: Float
    private val restHeight = dp(4f)
    private val grownHeight = dp(8f)
    private val gap = dp(2f)
    private val minPiece = dp(6f)
    private val dot = dp(4f)
    private val corner = dp(2f)

    private val played = paint(R.color.accent)
    private val buffered = paint(R.color.timebar_buffered)
    private val unplayed = paint(R.color.timebar_unplayed)
    private val handle = paint(R.color.accent)
    private val grownHandle = paint(R.color.text_primary)
    private val host = paint(R.color.text_primary)
    private val viewer = paint(R.color.room_peer)

    /** ✅ Android reports state changes from the superclass's constructor, before anything here exists. */
    private val ready: Boolean

    init {
        val a = context.obtainStyledAttributes(attrs, androidx.media3.ui.R.styleable.DefaultTimeBar)
        val size = a.getDimensionPixelSize(androidx.media3.ui.R.styleable.DefaultTimeBar_scrubber_dragged_size, dp(16f).toInt())
        a.recycle()
        inset = ((size + 1) / 2).toFloat()
        addListener(object : TimeBar.OnScrubListener {
            override fun onScrubStart(timeBar: TimeBar, position: Long) = scrubTo(position)
            override fun onScrubMove(timeBar: TimeBar, position: Long) = scrubTo(position)
            override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) = scrubTo(null)
        })
        ready = true
    }

    private fun scrubTo(position: Long?) {
        scrubMs = position
        invalidate()
    }

    /**
     * The title's length as the server gives it. ✅ It stands in until the player has opened the stream and knows
     * better: the bar used to go blank for a moment at every change of quality or track.
     */
    var titleDurationMs = 0L
        set(value) {
            if (field == value) return
            val standsIn = durationMs == field
            field = value
            if (standsIn) setDuration(0L)
        }

    override fun setDuration(duration: Long) {
        val length = if (duration > 0L) duration else titleDurationMs
        super.setDuration(length)
        durationMs = length
        invalidate()
    }

    override fun setPosition(position: Long) {
        super.setPosition(position)
        positionMs = position
        invalidate()
    }

    override fun setBufferedPosition(bufferedPosition: Long) {
        super.setBufferedPosition(bufferedPosition)
        bufferedMs = bufferedPosition
        invalidate()
    }

    /** ✅ LEFT and RIGHT never leave the bar: at 0:00 the focus used to jump to the button below it. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val sideways = keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        if (!sideways || !isEnabled) return super.onKeyDown(keyCode, event)
        val step = if (event.repeatCount == 0) ScrubSpeed.pressMs(durationMs)
        else ScrubSpeed.holdMs(event.eventTime - event.downTime, event.eventTime - lastKeyAt, durationMs)
        lastKeyAt = event.eventTime
        setKeyTimeIncrement(step)
        super.onKeyDown(keyCode, event)
        return true
    }

    // ------------------------------------------------------------------ drawing

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        updateGrowth(animate = true)
    }

    private fun updateGrowth(animate: Boolean) {
        if (!ready) return
        val to = if (emphasised || isFocused || isPressed) 1f else 0f
        if (to == target) return
        target = to
        animator?.cancel()
        if (!animate || !isLaidOut) {
            growth = to
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(growth, to).apply {
            duration = GROW_MS
            addUpdateListener {
                growth = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    public override fun onDraw(canvas: Canvas) {
        val left = paddingLeft + inset
        val length = width - paddingRight - inset - left
        if (length <= 0f) return
        val middle = height / 2f
        val half = (restHeight + (grownHeight - restHeight) * growth) / 2

        fun x(timeMs: Long): Float =
            if (durationMs <= 0L) 0f else (length.toDouble() * timeMs.coerceIn(0L, durationMs) / durationMs).toFloat()

        val at = x(scrubMs ?: positionMs)
        val loaded = maxOf(at, x(bufferedMs))
        for (piece in TimeBarMarks.pieces(length, durationMs, chapterStartsMs, gap, minPiece)) {
            fun part(from: Float, to: Float, paint: Paint) {
                val p = TimeBarMarks.part(piece, from, to) ?: return
                canvas.drawRect(left + p.left, middle - half, left + p.right, middle + half, paint)
            }
            part(0f, at, played)
            part(at, loaded, buffered)
            part(loaded, length, unplayed)
        }
        if (durationMs <= 0L) return

        val handleWidth = dp(4f) + dp(2f) * growth
        val handleHeight = dp(14f) + dp(8f) * growth
        val handleX = left + at
        canvas.drawRoundRect(
            handleX - handleWidth / 2, middle - handleHeight / 2, handleX + handleWidth / 2, middle + handleHeight / 2,
            corner, corner, if (growth > 0.5f) grownHandle else handle
        )
        // In a row of their own over the handle; the host last, so it's never covered.
        for (person in people.sortedBy { it.isHost }) {
            if (person.positionMs !in 0L..durationMs) continue
            canvas.drawCircle(left + x(person.positionMs), (middle - dp(11f) - dp(2f) - dot).coerceAtLeast(dot), dot, if (person.isHost) host else viewer)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        animator?.cancel()
        growth = target
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private fun paint(@ColorRes color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = ContextCompat.getColor(context, color) }

    private companion object {
        const val GROW_MS = 150L
    }
}
