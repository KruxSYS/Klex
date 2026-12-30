package com.kruxsys.klex.ui.common

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import com.kruxsys.klex.R
import kotlin.math.max

/**
 * Buttons side by side, going on to another line where they don't fit. On an upright phone a plain row cut the
 * last button short ("B…") or pushed it off the screen. `android:gravity` places each line (start, centre, end);
 * the gap is the same between buttons and lines, and buttons that are gone leave none.
 */
class WrapRow @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ViewGroup(context, attrs) {

    private val gap = resources.getDimensionPixelSize(R.dimen.button_gap)
    private val gravity: Int

    init {
        val a = context.obtainStyledAttributes(attrs, intArrayOf(android.R.attr.gravity))
        gravity = a.getInt(0, Gravity.START)
        a.recycle()
    }

    private fun shown(): List<View> = (0 until childCount).map(::getChildAt).filter { it.visibility != View.GONE }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val room = if (MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE
        else MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight
        val views = shown()
        for (v in views) {
            val lp = v.layoutParams
            v.measure(
                if (lp.width >= 0) MeasureSpec.makeMeasureSpec(lp.width, MeasureSpec.EXACTLY)
                else if (room == Int.MAX_VALUE) MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                else MeasureSpec.makeMeasureSpec(room, MeasureSpec.AT_MOST),
                if (lp.height >= 0) MeasureSpec.makeMeasureSpec(lp.height, MeasureSpec.EXACTLY)
                else MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            )
        }
        val lines = WrapLines.of(views.map { it.measuredWidth }, room, gap)
        val width = lines.maxOfOrNull { WrapLines.width(it.map { i -> views[i].measuredWidth }, gap) } ?: 0
        val height = lines.sumOf { line -> line.maxOf { views[it].measuredHeight } } + gap * max(0, lines.size - 1)
        setMeasuredDimension(
            resolveSize(width + paddingLeft + paddingRight, widthSpec),
            resolveSize(height + paddingTop + paddingBottom, heightSpec)
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val views = shown()
        val room = width - paddingLeft - paddingRight
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        var top = paddingTop
        for (line in WrapLines.of(views.map { it.measuredWidth }, room, gap)) {
            val used = WrapLines.width(line.map { views[it].measuredWidth }, gap)
            var x = when (Gravity.getAbsoluteGravity(gravity, layoutDirection) and Gravity.HORIZONTAL_GRAVITY_MASK) {
                Gravity.CENTER_HORIZONTAL -> paddingLeft + (room - used) / 2
                Gravity.RIGHT -> paddingLeft + room - used
                else -> paddingLeft
            }
            val lineHeight = line.maxOf { views[it].measuredHeight }
            for (i in if (rtl) line.reversed() else line) {
                val v = views[i]
                val y = top + (lineHeight - v.measuredHeight) / 2
                v.layout(x, y, x + v.measuredWidth, y + v.measuredHeight)
                x += v.measuredWidth + gap
            }
            top += lineHeight + gap
        }
    }
}

/** Which buttons stand on which line of a [WrapRow]. */
object WrapLines {
    /** Indexes of [widths] per line; a button wider than [room] gets a line to itself. */
    fun of(widths: List<Int>, room: Int, gap: Int): List<List<Int>> {
        val lines = ArrayList<MutableList<Int>>()
        var used = 0L
        widths.forEachIndexed { i, w ->
            if (lines.isNotEmpty() && used + gap + w <= room) {
                lines.last() += i
                used += gap + w
            } else {
                lines += mutableListOf(i)
                used = w.toLong()
            }
        }
        return lines
    }

    fun width(widths: List<Int>, gap: Int): Int = widths.sum() + gap * max(0, widths.size - 1)
}
