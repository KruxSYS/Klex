package com.kruxsys.klex.ui.common

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.PlexServer
import com.kruxsys.klex.loadPlexImage
import com.kruxsys.klex.loadUrlImage
import com.kruxsys.klex.R
import com.kruxsys.klex.sources.ServerDirectory
import com.kruxsys.klex.applyFocusScale
import com.kruxsys.klex.clickOrHoldOnDpadCenter
import com.kruxsys.klex.findActivity
import com.kruxsys.klex.ui.BrowseHost
import com.kruxsys.klex.ui.ItemActionTarget
import kotlin.math.roundToInt

/** A poster (portrait) or wide (16:9) card for a [PlexItem]; shared by every grid and row. */
class ItemCardViewHolder(parent: ViewGroup, val wide: Boolean) : RecyclerView.ViewHolder(
    LayoutInflater.from(parent.context).inflate(if (wide) R.layout.card_wide else R.layout.card_poster, parent, false)
) {
    private val image: ImageView = itemView.findViewById(R.id.image)
    private val fallbackTitle: TextView = itemView.findViewById(R.id.fallbackTitle)
    private val badgeWatched: View = itemView.findViewById(R.id.badgeWatched)
    private val badgeCount: TextView = itemView.findViewById(R.id.badgeCount)
    private val progress: ProgressBar = itemView.findViewById(R.id.progress)
    private val title: TextView = itemView.findViewById(R.id.title)
    private val subtitle: TextView = itemView.findViewById(R.id.subtitle)
    private val cornerRadiusPx: Float = itemView.resources.getDimension(R.dimen.card_radius)
    private val artFrame: View = itemView.findViewById(R.id.artFrame)
    private val baseWidth = itemView.resources.getDimensionPixelSize(if (wide) R.dimen.card_wide_width else R.dimen.card_poster_width)
    private val baseArtHeight = itemView.resources.getDimensionPixelSize(if (wide) R.dimen.card_wide_height else R.dimen.card_poster_height)
    private var appliedScale = 1f

    /** The item shown, for the hold-OK options; null for a paging placeholder. */
    private var boundItem: PlexItem? = null

    /** Card size (CardSizes.scale): the card's width and its art's height; call before bind. */
    fun setScale(scale: Float) {
        if (scale == appliedScale) return
        appliedScale = scale
        itemView.layoutParams = itemView.layoutParams.apply { width = (baseWidth * scale).roundToInt() }
        artFrame.layoutParams = artFrame.layoutParams.apply { height = (baseArtHeight * scale).roundToInt() }
    }

    init {
        itemView.clickOrHoldOnDpadCenter {
            val item = boundItem ?: return@clickOrHoldOnDpadCenter
            if (item.imageUrl != null) return@clickOrHoldOnDpadCenter // not on Plex: nothing to mark
            (itemView.context.findActivity() as? BrowseHost)?.showItemActions(
                ItemActionTarget(
                    ratingKey = item.ratingKey,
                    title = if (item.type == "episode") listOfNotNull(item.grandparentTitle, item.title).joinToString(" · ") else item.title,
                    type = item.type,
                    watched = item.isWatched,
                    partlyWatched = item.progress != null || (item.viewedLeafCount ?: 0) > 0,
                    serverId = item.serverId,
                    copies = item.copies
                )
            )
        }
    }

    /** Wire click and focus callbacks by adapter position (resolved when they fire, never at bind time). */
    fun setCallbacks(onClick: (Int) -> Unit, onFocused: ((Int) -> Unit)? = null) {
        itemView.setOnClickListener {
            val p = bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onClick(p)
        }
        itemView.setOnFocusChangeListener { _, hasFocus ->
            val p = bindingAdapterPosition
            if (hasFocus && p != RecyclerView.NO_POSITION) onFocused?.invoke(p)
        }
        // Netflix-style: the focused card grows about 10% with its white ring (card_focus).
        itemView.applyFocusScale(CARD_FOCUS_SCALE)
    }

    fun bind(item: PlexItem, fallbackServer: PlexServer?) {
        boundItem = item
        // Several sources: the art comes from the item's own server.
        val server = ServerDirectory.forItem(item, fallbackServer)
        val isEpisode = item.type == "episode"

        // Episodes outside their season read as "Show" / "S1 · E2 · Title".
        title.text = if (isEpisode) item.grandparentTitle ?: item.title else item.title
        subtitle.text = item.caption ?: subtitleFor(item)
        fallbackTitle.text = title.text

        val path = when {
            wide && isEpisode -> item.thumb ?: item.art
            wide -> item.art ?: item.thumb
            isEpisode -> item.grandparentThumb ?: item.thumb
            else -> item.thumb
        }
        val up = maxOf(1f, appliedScale)
        // ✅ The image is rounded itself: clipToOutline on the art frame didn't clip it on a SHIELD, and the
        // square corners showed outside the focus ring.
        if (item.imageUrl != null) {
            image.loadUrlImage(item.imageUrl, cornerRadiusPx = cornerRadiusPx)
        } else {
            image.loadPlexImage(
                server, path,
                ((if (wide) 560 else 300) * up).roundToInt(), ((if (wide) 316 else 450) * up).roundToInt(),
                cornerRadiusPx = cornerRadiusPx
            )
        }

        val pct = item.progress
        progress.visibility = if (pct != null) View.VISIBLE else View.GONE
        if (pct != null) progress.progress = (pct * 1000).toInt()

        val unwatched = item.unwatchedCount
        bindBadge(item.badge ?: unwatched?.toString(), item.badgeColor.takeIf { item.badge != null })
        badgeWatched.visibility = if (item.isWatched && unwatched == null && pct == null) View.VISIBLE else View.GONE
    }

    /** A paging placeholder: nothing stale from a recycled item may show. */
    fun bindPlaceholder() {
        boundItem = null
        title.text = ""
        subtitle.text = ""
        fallbackTitle.text = ""
        image.dispose() // a late-arriving image from the previous item must not land here
        image.setImageDrawable(null)
        progress.visibility = View.GONE
        bindBadge(null, null)
        badgeWatched.visibility = View.GONE
    }

    /** The corner badge: an unwatched count on the accent, or a status label on its own colour. */
    private fun bindBadge(text: String?, colorRes: Int?) {
        val color = colorRes?.let { ContextCompat.getColor(itemView.context, it) }
        badgeCount.visibility = if (text != null) View.VISIBLE else View.GONE
        badgeCount.text = text.orEmpty()
        badgeCount.backgroundTintList = color?.let { ColorStateList.valueOf(it) }
        // Whichever text reads better on the fill (the light KruxSYS status colours all take dark text).
        val ctx = itemView.context
        val fill = color ?: ContextCompat.getColor(ctx, R.color.accent)
        val darkText = ContextCompat.getColor(ctx, R.color.text_on_badge)
        val lightText = ContextCompat.getColor(ctx, R.color.text_primary)
        val dark = ColorUtils.calculateContrast(darkText, fill) >= ColorUtils.calculateContrast(lightText, fill)
        badgeCount.setTextColor(if (dark) darkText else lightText)
    }

    private fun subtitleFor(item: PlexItem): String = when (item.type) {
        "episode" -> listOfNotNull(
            item.parentIndex?.let { "S$it" },
            item.index?.let { "E$it" },
            item.title
        ).joinToString(" · ")
        "show" -> listOfNotNull(
            item.year?.toString(),
            item.leafCount?.let { "$it episode${if (it == 1) "" else "s"}" }
        ).joinToString(" · ")
        "season" -> item.leafCount?.let { "$it episode${if (it == 1) "" else "s"}" } ?: ""
        else -> listOfNotNull(item.year?.toString(), item.durationMs?.let { formatRuntime(it) }).joinToString(" · ")
    }
}

/** How much a focused card grows. */
const val CARD_FOCUS_SCALE = 1.1f

/** "1h 42m" / "48m". */
fun formatRuntime(ms: Long): String {
    val totalMin = (ms / 60_000L).toInt()
    val h = totalMin / 60
    val m = totalMin % 60
    return if (h > 0) "${h}h ${m}m" else "${m}m"
}

/** "1:02:03" / "4:05". */
fun formatClock(ms: Long): String {
    var s = (ms / 1000L).coerceAtLeast(0L)
    val h = s / 3600
    s %= 3600
    val m = s / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}
