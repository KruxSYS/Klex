package com.kruxsys.klex.ui.common

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ReplacementSpan
import androidx.annotation.DrawableRes
import com.kruxsys.klex.R
import com.kruxsys.klex.sync.PeerRow

/** What another device in the room is doing: a picture in its line, a word for a screen reader. */
enum class PeerState(val label: String, @DrawableRes val icon: Int) {
    LOADING("Loading", R.drawable.ic_hourglass),
    PLAYING("Playing", R.drawable.ic_play),
    PAUSED("Paused", R.drawable.ic_pause);

    companion object {
        fun of(p: PeerRow): PeerState = when {
            p.playbackState == "buffering" -> LOADING
            p.playing -> PLAYING
            else -> PAUSED
        }
    }
}

/** Adds [state] as an icon the size of the text. */
fun SpannableStringBuilder.append(context: Context, state: PeerState): SpannableStringBuilder {
    val icon = context.getDrawable(state.icon)?.mutate() ?: return append(state.label)
    return append(state.label, IconSpan(icon), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
}

/** A square icon in place of its text, in the text's colour and centred on its capitals. */
private class IconSpan(private val icon: Drawable) : ReplacementSpan() {
    private fun size(paint: Paint) = (paint.textSize * 1.2f).toInt()

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        fm?.let { paint.getFontMetricsInt(it) }
        return size(paint)
    }

    override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        val size = size(paint)
        icon.setTint(paint.color)
        icon.setBounds(0, 0, size, size)
        canvas.save()
        canvas.translate(x, y - paint.textSize * CAPITALS / 2 - size / 2f)
        icon.draw(canvas)
        canvas.restore()
    }

    private companion object {
        /** Height of a capital letter in Roboto, as a part of the text size */
        const val CAPITALS = 0.71f
    }
}
