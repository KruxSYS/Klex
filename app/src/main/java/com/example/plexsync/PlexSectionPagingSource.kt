package com.example.plexsync


import androidx.paging.PagingSource
import androidx.paging.PagingState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Keys are absolute container offsets (X-Plex-Container-Start).
 * A page loaded with key K covers [K, K + items.size); a PREPEND with key K covers the items just
 * before K. Keeping that contract exact is what lets placeholders line up with real positions.
 */
class PlexSectionPagingSource(
    private val api: PlexApi,
    private val serverBaseUrl: String,
    private val serverToken: String,
    private val sectionKey: String,
    private val query: LibraryQuery = LibraryQuery()
) : PagingSource<Int, PlexItem>() {

    override val jumpingSupported: Boolean = true

    override fun getRefreshKey(state: PagingState<Int, PlexItem>): Int? {
        // ✅ Centre the reload on where the user is (an A–Z jump lands far from any loaded page).
        val anchor = state.anchorPosition ?: return null
        return (anchor - state.config.initialLoadSize / 2).coerceAtLeast(0)
    }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, PlexItem> {
        return try {
            val loadSize = params.loadSize.coerceIn(30, 120)
            val prepend = params is LoadParams.Prepend
            var (start, size) = PageWindow.request(prepend, params.key, loadSize)

            if (size <= 0) {
                return LoadResult.Page(emptyList(), prevKey = null, nextKey = null)
            }

            var page = fetch(start, size)
            // A refresh anchored past the end (the list shrank since): reload the last page instead.
            PageWindow.retryStart(prepend, start, page.items.size, page.totalSize, loadSize)?.let { retry ->
                start = retry
                page = fetch(start, loadSize)
            }

            val w = PageWindow.result(start, page.items.size, page.totalSize)
            LoadResult.Page(
                data = page.items,
                prevKey = w.prevKey,
                nextKey = w.nextKey,
                itemsBefore = w.itemsBefore,
                itemsAfter = w.itemsAfter
            )
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            LoadResult.Error(t)
        }
    }

    private suspend fun fetch(start: Int, size: Int) = withContext(Dispatchers.IO) {
        api.fetchSectionItemsPaged(
            serverBaseUrl = serverBaseUrl,
            serverToken = serverToken,
            sectionKey = sectionKey,
            start = start,
            size = size,
            query = query
        )
    }
}

/** Offset maths for [PlexSectionPagingSource]: keys are absolute container offsets. */
object PageWindow {
    data class Result(val prevKey: Int?, val nextKey: Int?, val itemsBefore: Int, val itemsAfter: Int)

    /**
     * The (start, size) to fetch. ✅ A prepend loads the items *before* its key. It used to load
     * starting at key - loadSize regardless of how many items that was, leaving gaps and shifted rows.
     */
    fun request(prepend: Boolean, key: Int?, loadSize: Int): Pair<Int, Int> =
        if (prepend) {
            val k = key ?: 0
            val s = (k - loadSize).coerceAtLeast(0)
            s to (k - s)
        } else {
            (key ?: 0).coerceAtLeast(0) to loadSize
        }

    /** Where to reload when a non-prepend page starting at [start] came back empty past the end. */
    fun retryStart(prepend: Boolean, start: Int, count: Int, total: Int, loadSize: Int): Int? =
        if (!prepend && count == 0 && total > 0 && start >= total) (total - loadSize).coerceAtLeast(0) else null

    /** Keys and placeholder counts for [count] items at [start]; advance by what the server actually returned. */
    fun result(start: Int, count: Int, total: Int): Result {
        val end = start + count
        val nextKey = if (total > 0 && count > 0 && end < total) end else null
        val prevKey = if (start > 0) start else null
        return Result(
            prevKey = prevKey,
            nextKey = nextKey,
            itemsBefore = if (total > 0) start.coerceAtMost(total) else start,
            itemsAfter = if (total > 0) (total - end).coerceAtLeast(0) else 0
        )
    }
}
