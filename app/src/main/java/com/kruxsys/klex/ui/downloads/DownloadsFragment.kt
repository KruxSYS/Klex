package com.kruxsys.klex.ui.downloads

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.UnstableApi
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import com.kruxsys.klex.DeviceProfile
import com.kruxsys.klex.R
import com.kruxsys.klex.applyFocusScale
import com.kruxsys.klex.clickOnDpadCenter
import com.kruxsys.klex.downloads.DownloadEntry
import com.kruxsys.klex.downloads.DownloadFormat
import com.kruxsys.klex.downloads.DownloadRow
import com.kruxsys.klex.downloads.DownloadSelection
import com.kruxsys.klex.downloads.DownloadStats
import com.kruxsys.klex.downloads.DownloadStatus
import com.kruxsys.klex.downloads.DownloadGrouping
import com.kruxsys.klex.downloads.DownloadUrls
import com.kruxsys.klex.downloads.KlexDownloads
import com.kruxsys.klex.downloads.OfflineProgress
import com.kruxsys.klex.downloads.StorageLimit
import com.kruxsys.klex.ui.BackAwareScreen
import com.kruxsys.klex.ui.ConnectionAwareScreen
import com.kruxsys.klex.ui.PanelOption
import com.kruxsys.klex.ui.PlaybackAwareScreen
import com.kruxsys.klex.ui.browseHost
import com.kruxsys.klex.ui.common.LookAheadLayoutManager
import com.kruxsys.klex.ui.common.SelectedFocusRecyclerView
import com.kruxsys.klex.ui.common.StatusView
import com.kruxsys.klex.ui.details.SingleViewAdapter
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * Downloads: usage against the limit, statistics, the bulk actions, then every download (movies, then shows
 * with their seasons). OK on a download opens its actions (play, pause/resume, retry, delete); OK on a show
 * offers deleting it or one of its seasons. Every delete asks first and says what it frees.
 *
 * Focus (TV): entering lands on the first download; UP from it reaches the bulk actions (the list scrolls to
 * the top, so usage and statistics show). BACK from anywhere below the actions goes to the top and focuses
 * Delete watched; from there BACK passes on (the menu opens).
 */
@OptIn(UnstableApi::class)
class DownloadsFragment : Fragment(), BackAwareScreen, PlaybackAwareScreen, ConnectionAwareScreen {

    private lateinit var list: SelectedFocusRecyclerView
    private lateinit var layoutManager: LinearLayoutManager
    private lateinit var status: StatusView
    private lateinit var headerAdapter: SingleViewAdapter
    private lateinit var actionsAdapter: SingleViewAdapter
    private val rowsAdapter = RowsAdapter()

    private val engine: KlexDownloads get() = KlexDownloads.get(requireContext())
    private var entries: List<DownloadEntry> = emptyList()
    private var stats: DownloadStats? = null
    private var tickJob: Job? = null
    private var initialFocusDone = false
    /** The row (list position) that had the focus last; null for none, or the bulk actions. */
    private var lastRow: Int? = null
    private val isTouch get() = DeviceProfile.isTouch(requireContext())

    private val onEngineChanged: () -> Unit = { if (view != null) refresh() }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_downloads, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        list = view.findViewById(R.id.downloadsList)
        status = view.findViewById(R.id.downloadsStatus)
        headerAdapter = SingleViewAdapter(R.layout.item_downloads_header, VT_HEADER, onBind = ::bindHeader)
        actionsAdapter = SingleViewAdapter(R.layout.item_downloads_actions, VT_ACTIONS, onCreate = ::createActions, onBind = {})
        layoutManager = object : LookAheadLayoutManager(requireContext()) {
            // UP into the actions row brings the header and statistics back into view.
            override fun onRequestChildFocus(parent: RecyclerView, state: RecyclerView.State, child: View, focused: View?): Boolean {
                if (parent.getChildAdapterPosition(child) == 1) {
                    scrollToPositionWithOffset(0, 0)
                    return true
                }
                return super.onRequestChildFocus(parent, state, child, focused)
            }
        }
        list.layoutManager = layoutManager
        // ✅ Whatever puts focus into the list, it starts on a download: Android's own pick was the first button,
        // Delete watched. After that it returns to the row it left.
        list.selectedPosition = {
            lastRow?.takeIf(::isFocusableRow) ?: (FIRST_ROW_POS until (list.adapter?.itemCount ?: 0)).firstOrNull(::isFocusableRow) ?: RecyclerView.NO_POSITION
        }
        list.onChildFocused = { p -> lastRow = p.takeIf { it >= FIRST_ROW_POS } }
        list.itemAnimator = null
        list.adapter = ConcatAdapter(headerAdapter, actionsAdapter, rowsAdapter)
        headerAdapter.setShown(true)
        refresh()
    }

    override fun onStart() {
        super.onStart()
        engine.addListener(onEngineChanged)
        refresh()
    }

    override fun onStop() {
        engine.removeListener(onEngineChanged)
        tickJob?.cancel()
        tickJob = null
        super.onStop()
    }

    override fun onPlaybackStopped(lastRatingKey: String?) = refresh()

    override fun onConnectionChanged() = headerAdapter.refresh()

    // =====================================================================================
    // Data
    // =====================================================================================

    private fun refresh() {
        if (view == null) return
        entries = engine.entries()
        stats = DownloadStats.of(entries, browseHost.prefs.downloadedBytesTotal)
        val empty = entries.isEmpty()
        actionsAdapter.setShown(!empty)
        // ✅ With nothing in it to focus, a list takes the focus itself, where nobody can see it.
        list.isFocusable = !empty
        headerAdapter.refresh()
        if (empty) {
            status.showAction(
                "Nothing downloaded yet. Open a movie or an episode and choose Download to watch it without a network.",
                getString(R.string.downloads_settings)
            ) { browseHost.openSettings() }
        } else {
            status.text = null
        }
        val focusedPos = focusedListPosition()
        rowsAdapter.submitList(DownloadGrouping.rows(entries)) { afterSubmit(focusedPos) }
        scheduleTick()
    }

    /** While anything is downloading or queued, refresh each second (percent and speed). */
    private fun scheduleTick() {
        val active = entries.any { it.status.isActive }
        if (!active) {
            tickJob?.cancel()
            tickJob = null
            return
        }
        if (tickJob?.isActive == true) return
        tickJob = viewLifecycleOwner.lifecycleScope.launch {
            while (true) {
                delay(1000)
                refresh()
            }
        }
    }

    // =====================================================================================
    // Focus and BACK
    // =====================================================================================

    /** Position (in the whole list) of the focused row, or NO_POSITION. */
    private fun focusedListPosition(): Int {
        val focus = view?.findFocus() ?: return RecyclerView.NO_POSITION
        val item = list.findContainingItemView(focus) ?: return RecyclerView.NO_POSITION
        return list.getChildAdapterPosition(item)
    }

    private fun afterSubmit(previousFocus: Int) {
        if (view == null || isTouch) return
        val activityFocus = requireActivity().currentFocus
        if (!initialFocusDone) {
            // Into the list on arrival, unless the menu (or anything outside this screen) holds focus.
            if (activityFocus != null && !isInThisScreen(activityFocus)) return
            initialFocusDone = true
            list.post { focusRowNear(FIRST_ROW_POS) }
            return
        }
        // A deleted row took focus with it: the row now in its place, else the one before, else the actions.
        if (previousFocus != RecyclerView.NO_POSITION && (activityFocus == null || !activityFocus.isAttachedToWindow)) {
            list.post { focusRowNear(previousFocus) }
        }
    }

    private fun isInThisScreen(v: View): Boolean {
        var p: View? = v
        while (p != null) {
            if (p === view) return true
            p = p.parent as? View
        }
        return false
    }

    /** Focuses the first focusable row at or after [pos] (else before it), else the actions, else the empty state. */
    private fun focusRowNear(pos: Int) {
        if (view == null) return
        val total = list.adapter?.itemCount ?: 0
        val candidates = (pos until total) + (pos - 1 downTo FIRST_ROW_POS)
        for (p in candidates) {
            if (isFocusableRow(p)) {
                layoutManager.scrollToPosition(p)
                list.post { list.findViewHolderForAdapterPosition(p)?.itemView?.requestFocus() }
                return
            }
        }
        if (actionsAdapter.shown) focusActions() else status.requestFocus()
    }

    private fun isFocusableRow(position: Int): Boolean =
        rowsAdapter.currentList.getOrNull(position - FIRST_ROW_POS).let { it is DownloadRow.Item || it is DownloadRow.Show }

    private fun focusActions() {
        layoutManager.scrollToPositionWithOffset(0, 0)
        list.post { actionsAdapter.current?.findViewById<View>(R.id.btnDeleteWatched)?.requestFocus() }
    }

    override fun onBackPressed(): Boolean {
        if (view == null || entries.isEmpty()) return false
        val touch = isTouch
        val focusPos = if (touch) RecyclerView.NO_POSITION else focusedListPosition()
        val scrolled = layoutManager.findFirstVisibleItemPosition() > 0
        val belowActions = focusPos >= FIRST_ROW_POS
        if (!scrolled && !belowActions) return false
        list.stopScroll()
        layoutManager.scrollToPositionWithOffset(0, 0)
        if (!touch) focusActions()
        return true
    }

    // =====================================================================================
    // Header: usage + statistics
    // =====================================================================================

    private fun addFigures(grid: GridLayout, count: Int) {
        val inflater = LayoutInflater.from(grid.context)
        grid.removeAllViews()
        repeat(count) {
            val tile = inflater.inflate(R.layout.item_download_stat, grid, false)
            grid.addView(tile, GridLayout.LayoutParams(tile.layoutParams as ViewGroup.MarginLayoutParams).apply {
                width = 0
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                // The last column's gap falls outside the grid, so its figures end on the page's right edge
                (grid.layoutParams as ViewGroup.MarginLayoutParams).marginEnd = -marginEnd
            })
        }
    }

    private fun bindHeader(v: View) {
        val s = stats ?: return
        val prefs = browseHost.prefs
        val e = engine
        val used = s.onDiskBytes
        val free = e.freeBytes()
        val limitGb = prefs.downloadLimitGb
        v.findViewById<TextView>(R.id.downloadsUsage).text = listOf(
            "Downloads use ${DownloadFormat.size(used)}",
            "${DownloadFormat.size(free)} free on this device",
            if (limitGb > 0) "limit ${StorageLimit.label(limitGb)}" else "no limit"
        ).joinToString(" · ")
        val bar = v.findViewById<ProgressBar>(R.id.downloadsUsageBar)
        val whole = if (limitGb > 0) limitGb * StorageLimit.GB else used + free
        bar.progress = if (whole > 0) ((used.toDouble() / whole) * 1000).toInt().coerceIn(0, 1000) else 0
        v.findViewById<TextView>(R.id.downloadsLocation).text =
            "Saved in Klex's own folder: Clear cache keeps them, uninstalling Klex deletes them"
        val note = listOfNotNull(
            "Offline – only downloads are available. Plex hears about what you watch once you're back online.".takeIf { browseHost.isOffline },
            "Your usual download folder isn't available right now; new downloads go to app storage.".takeIf { e.rootIsFallback }
        ).joinToString("\n")
        v.findViewById<TextView>(R.id.downloadsNote).apply {
            text = note
            isVisible = note.isNotEmpty()
        }
        val figures = DownloadFormat.figures(s)
        val grid = v.findViewById<GridLayout>(R.id.downloadsStats)
        // Nothing downloaded: eight zeros say less than the message below.
        grid.isVisible = entries.isNotEmpty()
        v.findViewById<View>(R.id.downloadsLocation).isVisible = entries.isNotEmpty()
        if (grid.childCount != figures.size) addFigures(grid, figures.size)
        figures.forEachIndexed { i, (label, value) ->
            val tile = grid.getChildAt(i)
            tile.findViewById<TextView>(R.id.statLabel).text = label
            tile.findViewById<TextView>(R.id.statValue).text = value
        }
    }

    private fun createActions(v: View) {
        val deleteWatched = v.findViewById<View>(R.id.btnDeleteWatched)
        val clearAll = v.findViewById<View>(R.id.btnClearAll)
        val settings = v.findViewById<View>(R.id.btnDownloadSettings)
        for (b in listOf(deleteWatched, clearAll, settings)) {
            b.clickOnDpadCenter()
            b.applyFocusScale(1.04f)
        }
        deleteWatched.setOnClickListener {
            val watched = DownloadSelection.watched(entries)
            if (watched.isEmpty()) browseHost.showMessage("No watched downloads")
            else browseHost.downloads.confirmDelete(watched, DownloadFormat.count(watched.size, "watched download"))
        }
        clearAll.setOnClickListener { browseHost.downloads.confirmDeleteAll() }
        settings.setOnClickListener { browseHost.openSettings() }
    }

    // =====================================================================================
    // Rows
    // =====================================================================================

    private fun onShowClicked(row: DownloadRow.Show) {
        val all = DownloadSelection.show(entries, row.showKey)
        val options = ArrayList<Pair<PanelOption, () -> Unit>>()
        options += PanelOption("Delete all of ${row.title}", "${DownloadFormat.count(all.size, "episode")} · frees ${DownloadFormat.size(DownloadSelection.bytesFreed(all))}") to {
            browseHost.downloads.confirmDelete(all, "all of ${row.title}")
        }
        for (season in row.seasons) {
            val eps = DownloadSelection.season(entries, row.showKey, season)
            val label = DownloadRow.Season(row.showKey, season).label
            options += PanelOption("Delete $label", "${DownloadFormat.count(eps.size, "episode")} · frees ${DownloadFormat.size(DownloadSelection.bytesFreed(eps))}") to {
                browseHost.downloads.confirmDelete(eps, "${row.title} · $label")
            }
        }
        browseHost.showOptions(row.title, options.map { it.first }) { i -> options.getOrNull(i)?.second?.invoke() }
    }

    private inner class RowsAdapter : ListAdapter<DownloadRow, RecyclerView.ViewHolder>(DIFF) {
        override fun getItemViewType(position: Int): Int = when (getItem(position)) {
            is DownloadRow.Heading -> VT_HEADING
            is DownloadRow.Season -> VT_SEASON
            is DownloadRow.Show -> VT_SHOW
            is DownloadRow.Item -> VT_ITEM
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            val v = when (viewType) {
                VT_HEADING, VT_SEASON -> inflater.inflate(R.layout.row_section_header, parent, false).also {
                    if (viewType == VT_SEASON) (it as TextView).apply {
                        setTextAppearance(R.style.TextAppearance_Plex_Subtitle)
                        isAllCaps = false
                        letterSpacing = 0f
                        updatePadding(top = paddingBottom)
                    }
                }
                VT_SHOW -> inflater.inflate(R.layout.row_option, parent, false).also { it.clickOnDpadCenter() }
                else -> inflater.inflate(R.layout.row_download, parent, false).also { it.clickOnDpadCenter() }
            }
            return object : RecyclerView.ViewHolder(v) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = bind(holder, position, full = true)

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) =
            bind(holder, position, full = payloads.isEmpty())

        private fun bind(holder: RecyclerView.ViewHolder, position: Int, full: Boolean) {
            val v = holder.itemView
            when (val row = getItem(position)) {
                is DownloadRow.Heading -> (v as TextView).text = row.text
                is DownloadRow.Season -> (v as TextView).text = row.label
                is DownloadRow.Show -> {
                    v.findViewById<TextView>(R.id.optionLabel).text = row.title
                    v.findViewById<TextView>(R.id.optionSub).apply {
                        text = "${DownloadFormat.count(row.episodes, "episode")} · ${DownloadFormat.size(row.bytes)}"
                        isVisible = true
                    }
                    v.setOnClickListener { onShowClicked(row) }
                }
                is DownloadRow.Item -> bindItem(v, row.entry, full)
            }
        }

        private fun bindItem(v: View, e: DownloadEntry, full: Boolean) {
            val r = e.record
            if (full) {
                val poster = v.findViewById<ImageView>(R.id.downloadPoster)
                val file = r.poster?.let { File(DownloadUrls.itemDir(engine.root, r.id), it) }
                if (file != null && file.isFile) poster.load(file) { crossfade(false) } else {
                    poster.dispose()
                    poster.setImageDrawable(null)
                }
            }
            v.findViewById<TextView>(R.id.downloadTitle).text = DownloadFormat.displayTitle(r)
            v.findViewById<TextView>(R.id.downloadMeta).text =
                listOfNotNull(DownloadFormat.size(r.sizeBytes).takeIf { r.sizeBytes > 0 }, r.quality, r.serverName).joinToString(" · ")
            v.findViewById<TextView>(R.id.downloadState).text = DownloadFormat.statusLine(e.status) +
                (r.pendingReport?.let { " · Plex is told when back online" } ?: "")
            val bar = v.findViewById<ProgressBar>(R.id.downloadProgress)
            val fraction = when (val s = e.status) {
                is DownloadStatus.Downloading -> s.percent?.div(100f)
                is DownloadStatus.Paused -> s.percent?.div(100f)
                DownloadStatus.Done -> OfflineProgress.progress(r).takeIf { !r.watched }
                else -> null
            }
            bar.isVisible = fraction != null
            if (fraction != null) bar.progress = (fraction * 1000).toInt()
            v.findViewById<View>(R.id.downloadWatched).isVisible = r.watched
            v.contentDescription = DownloadFormat.displayTitle(r) + ", " + DownloadFormat.statusLine(e.status)
            v.setOnClickListener { browseHost.downloads.showActions(r.id) }
        }
    }

    private companion object {
        const val VT_HEADER = 900
        const val VT_ACTIONS = 901
        const val VT_HEADING = 902
        const val VT_SHOW = 903
        const val VT_ITEM = 904
        const val VT_SEASON = 905

        /** Header and actions come first in the list. */
        const val FIRST_ROW_POS = 2

        val DIFF = object : DiffUtil.ItemCallback<DownloadRow>() {
            override fun areItemsTheSame(oldItem: DownloadRow, newItem: DownloadRow) = oldItem.key == newItem.key
            override fun areContentsTheSame(oldItem: DownloadRow, newItem: DownloadRow) = oldItem == newItem

            // Same row, new numbers: update the texts in place (no poster reload, focus stays).
            override fun getChangePayload(oldItem: DownloadRow, newItem: DownloadRow): Any? =
                if (oldItem is DownloadRow.Item && newItem is DownloadRow.Item && oldItem.entry.record.poster == newItem.entry.record.poster) Unit else null
        }
    }
}
