package com.kruxsys.klex.ui.details

import android.content.Context
import android.graphics.Rect
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.PlexPerson
import com.kruxsys.klex.PlexServer
import com.kruxsys.klex.R
import com.kruxsys.klex.applyFocusScale
import com.kruxsys.klex.clickOnDpadCenter
import com.kruxsys.klex.loadPlexImage
import com.kruxsys.klex.ui.common.CARD_FOCUS_SCALE
import com.kruxsys.klex.ui.common.SelectedFocusRecyclerView
import com.kruxsys.klex.ui.common.TvGridLayoutManager
import com.kruxsys.klex.ui.common.startOnPersonKeyline

/**
 * One page item made from [layout] (the header, the season chips row, the episode info line), shown
 * while [shown]. [onBind] renders it from the fragment's state; [current] is the attached holder, so
 * the fragment can update it in place (no notify: a notify while its button has focus would rebind
 * under the focus).
 */
class SingleViewAdapter(
    private val layout: Int,
    private val viewType: Int,
    private val onCreate: (View) -> Unit = {},
    private val onBind: (View) -> Unit
) : RecyclerView.Adapter<SingleViewAdapter.VH>() {

    class VH(view: View) : RecyclerView.ViewHolder(view)

    var shown = false
        private set

    var current: View? = null
        private set

    fun setShown(show: Boolean) {
        if (show == shown) return
        shown = show
        if (show) notifyItemInserted(0) else notifyItemRemoved(0)
    }

    /** Re-render the attached view in place; a detached one renders when it is bound again. */
    fun refresh() {
        current?.let(onBind)
    }

    override fun getItemCount() = if (shown) 1 else 0
    override fun getItemViewType(position: Int) = viewType

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(layout, parent, false).also(onCreate))

    override fun onBindViewHolder(holder: VH, position: Int) = onBind(holder.itemView)

    override fun onViewAttachedToWindow(holder: VH) {
        current = holder.itemView
    }

    override fun onViewDetachedFromWindow(holder: VH) {
        if (current === holder.itemView) current = null
    }
}

/** The Cast & Crew row: one page item with a horizontal list of [PersonAdapter] cards. */
class CastRowAdapter(
    private val server: () -> PlexServer?,
    private val title: String,
    private val onClick: (PlexPerson) -> Unit
) : RecyclerView.Adapter<CastRowAdapter.VH>() {

    private var people: List<PlexPerson> = emptyList()
    private var focusedPosition = RecyclerView.NO_POSITION

    inner class VH(parent: ViewGroup) : RecyclerView.ViewHolder(
        LayoutInflater.from(parent.context).inflate(R.layout.row_hub, parent, false)
    ) {
        val title: TextView = itemView.findViewById(R.id.hubTitle)
        val items: SelectedFocusRecyclerView = itemView.findViewById(R.id.hubItems)
        val cards = PersonAdapter(server, onClick)

        init {
            items.layoutManager = LinearLayoutManager(parent.context, LinearLayoutManager.HORIZONTAL, false)
            items.itemAnimator = null
            items.startOnPersonKeyline()
            items.adapter = cards
            items.selectedPosition = { focusedPosition }
            items.onChildFocused = { focusedPosition = it }
        }
    }

    fun submit(list: List<PlexPerson>) {
        val wasShown = people.isNotEmpty()
        people = list
        focusedPosition = RecyclerView.NO_POSITION
        when {
            wasShown && list.isEmpty() -> notifyItemRemoved(0)
            !wasShown && list.isNotEmpty() -> notifyItemInserted(0)
            list.isNotEmpty() -> notifyItemChanged(0)
        }
    }

    override fun getItemCount() = if (people.isEmpty()) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(parent)

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.title.text = title
        holder.cards.submit(people)
    }
}

/** Round headshot (or the initial), name and character. */
class PersonAdapter(
    private val server: () -> PlexServer?,
    private val onClick: (PlexPerson) -> Unit
) : RecyclerView.Adapter<PersonAdapter.VH>() {

    private var people: List<PlexPerson> = emptyList()

    class VH(parent: ViewGroup) : RecyclerView.ViewHolder(
        LayoutInflater.from(parent.context).inflate(R.layout.card_person, parent, false)
    ) {
        val photo: ImageView = itemView.findViewById(R.id.personPhoto)
        val initial: TextView = itemView.findViewById(R.id.personInitial)
        val name: TextView = itemView.findViewById(R.id.personName)
        val role: TextView = itemView.findViewById(R.id.personRole)
    }

    fun submit(list: List<PlexPerson>) {
        if (list == people) return
        people = list
        @Suppress("NotifyDataSetChanged") // a whole new cast
        notifyDataSetChanged()
    }

    override fun getItemCount() = people.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(parent).apply {
        photo.clipToOutline = true
        photo.outlineProvider = OVAL_OUTLINE
        itemView.setOnClickListener {
            val p = bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onClick(people[p])
        }
        itemView.clickOnDpadCenter()
        itemView.applyFocusScale(CARD_FOCUS_SCALE)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val p = people[position]
        holder.name.text = p.name
        holder.role.text = p.role.orEmpty()
        holder.initial.text = p.name.firstOrNull()?.uppercase().orEmpty()
        val size = holder.itemView.resources.getDimensionPixelSize(R.dimen.person_photo_size)
        holder.photo.loadPlexImage(server(), p.thumb, size, size)
    }

    private companion object {
        val OVAL_OUTLINE = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) =
                outline.setOval(0, 0, view.width, view.height)
        }
    }
}

/**
 * The Details page's layout: the episodes are a grid (one column on TV) between full-width items.
 * Focus scrolling, Netflix-style:
 *  - the header (position 0) brings the page back to the top;
 *  - an episode scrolls only as far as needed, but never under the compact title ([keylinePx]);
 *  - anything else (season chips, rows) lines its top up with the keyline, so the focused row is
 *    fully on screen and the header scrolls away.
 */
class DetailsPageLayoutManager(
    context: Context,
    spanCount: Int,
    private val gridStart: () -> Int,
    private val gridEnd: () -> Int,
    private val keylinePx: Int,
    /** UP from the grid's first row lands here (the selected season chip), not on a header button. */
    private val upFromGrid: () -> View? = { null }
) : TvGridLayoutManager(context, spanCount, gridStart, gridEnd) {

    override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
        super.onInterceptFocusSearch(focused, direction)?.let { return it }
        if (direction != View.FOCUS_UP) return null
        val item = findContainingItemView(focused) ?: return null
        val gridPos = getPosition(item) - gridStart()
        if (gridPos < 0 || gridPos >= spanCount || getPosition(item) >= gridEnd()) return null
        return upFromGrid()
    }

    init {
        spanSizeLookup = object : SpanSizeLookup() {
            override fun getSpanSize(position: Int) =
                if (position >= gridStart() && position < gridEnd()) 1 else this@DetailsPageLayoutManager.spanCount
        }
    }

    override fun requestChildRectangleOnScreen(
        parent: RecyclerView,
        child: View,
        rect: Rect,
        immediate: Boolean,
        focusedChildVisible: Boolean
    ): Boolean {
        val pos = getPosition(child)
        val top = getDecoratedTop(child)
        val bottom = getDecoratedBottom(child)
        val viewBottom = height - paddingBottom
        // Taller than the screen (a phone's header): the default keeps the focused view visible.
        // ✅ The header is measured against the whole page, not the space under the keyline: a TV
        // header is taller than that, and BACK to Play then left it half scrolled away.
        val tall = if (pos == 0) bottom - top > height - paddingTop else bottom - top > viewBottom - keylinePx
        val dy = when {
            tall -> return super.requestChildRectangleOnScreen(parent, child, rect, immediate, focusedChildVisible)
            pos == 0 -> top - paddingTop
            pos >= gridStart() && pos < gridEnd() -> {
                val minimal = when {
                    top < keylinePx -> top - keylinePx
                    bottom > viewBottom -> bottom - viewBottom
                    else -> 0
                }
                // While the episodes have focus the header stays scrolled away (only the compact
                // title shows), as the old screen shrank it to the title.
                val header = findViewByPosition(0)
                val hideHeader = if (header != null && gridStart() > 0) getDecoratedBottom(header) - keylinePx else 0
                if (minimal < 0) minimal else maxOf(minimal, hideHeader)
            }
            else -> top - keylinePx
        }
        if (dy == 0) return false
        if (immediate) parent.scrollBy(0, dy) else parent.smoothScrollBy(0, dy)
        return true
    }
}

/**
 * Puts the episode grid's pictures, [stillPx] into their cells, on the page's left edge line and keeps the grid
 * [endPx] clear of the right edge, with cells of one width.
 */
class EpisodeGridInset(
    private val stillPx: Int,
    private val endPx: Int,
    private val isEpisode: (Int) -> Boolean
) : RecyclerView.ItemDecoration() {
    override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        val pos = parent.getChildAdapterPosition(view)
        if (pos == RecyclerView.NO_POSITION || !isEpisode(pos)) return
        val lp = view.layoutParams as? GridLayoutManager.LayoutParams ?: return
        val spans = (parent.layoutManager as? GridLayoutManager)?.spanCount ?: 1
        // Of a list W wide, the cells share W-lost, starting stillPx to the left of it: cell i from
        // i*(W-lost)/S - stillPx to (i+1)*(W-lost)/S - stillPx.
        val lost = endPx - stillPx
        outRect.left = -stillPx - lost * lp.spanIndex / spans
        outRect.right = stillPx + lost * (lp.spanIndex + 1) / spans
    }
}
