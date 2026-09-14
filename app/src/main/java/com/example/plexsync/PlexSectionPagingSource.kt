package com.example.plexsync


import androidx.paging.PagingSource
import androidx.paging.PagingState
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

            // ✅ A prepend loads the items *before* its key. It used to load starting at
            // key - loadSize regardless of how many items that was, leaving gaps and shifted rows.
            val (start, size) = when (params) {
                is LoadParams.Prepend -> {
                    val s = (params.key - loadSize).coerceAtLeast(0)
                    s to (params.key - s)
                }
                else -> (params.key ?: 0).coerceAtLeast(0) to loadSize
            }

            if (size <= 0) {
                return LoadResult.Page(emptyList(), prevKey = null, nextKey = null)
            }

            val page = withContext(Dispatchers.IO) {
                api.fetchSectionItemsPaged(
                    serverBaseUrl = serverBaseUrl,
                    serverToken = serverToken,
                    sectionKey = sectionKey,
                    start = start,
                    size = size,
                    query = query
                )
            }

            val items = page.items
            val total = page.totalSize

            // Advance by what the server actually returned; it may send fewer than asked.
            val end = start + items.size
            val nextKey = if (total > 0 && items.isNotEmpty() && end < total) end else null
            val prevKey = if (start > 0) start else null

            LoadResult.Page(
                data = items,
                prevKey = prevKey,
                nextKey = nextKey,
                itemsBefore = start,
                itemsAfter = if (total > 0) (total - end).coerceAtLeast(0) else 0
            )
        } catch (t: Throwable) {
            LoadResult.Error(t)
        }
    }
}
