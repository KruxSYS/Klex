package com.example.plexsync.ui.common

import android.content.res.Resources
import com.example.plexsync.R

/** Settings > Card size (and each library's own choice): how big posters and wide cards are. */
object CardSizes {
    /** Medium: the card sizes in dimens.xml. */
    const val DEFAULT = 3

    val LABELS = listOf("Extra small", "Small", "Compact", "Medium", "Large")
    private val SCALES = floatArrayOf(0.62f, 0.75f, 0.87f, 1f, 1.2f)

    fun scale(index: Int): Float = SCALES[index.coerceIn(0, SCALES.lastIndex)]

    fun label(index: Int): String = LABELS[index.coerceIn(0, LABELS.lastIndex)]

    /** Poster columns that fit in [widthPx] at size [index]. */
    fun columns(res: Resources, widthPx: Int, index: Int): Int {
        val card = res.getDimensionPixelSize(R.dimen.card_poster_width) * scale(index) +
                res.getDimensionPixelSize(R.dimen.item_gap)
        return (widthPx / card).toInt().coerceAtLeast(2)
    }
}
