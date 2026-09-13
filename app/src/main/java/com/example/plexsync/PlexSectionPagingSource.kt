package com.example.plexsync


import androidx.paging.PagingSource
import androidx.paging.PagingState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max

class PlexSectionPagingSource(
    private val api: PlexApi,
    private val serverBaseUrl: String,
    private val serverToken: String,
    private val sectionKey: String
) : PagingSource<Int, PlexMediaItem>() {

    override fun getRefreshKey(state: PagingState<Int, PlexMediaItem>): Int? {
        // Keep it simple: refresh from the closest loaded page to the anchor
        val anchor = state.anchorPosition ?: return null
        val page = state.closestPageToPosition(anchor) ?: return null
        return page.prevKey?.let { it + state.config.pageSize }
            ?: page.nextKey?.let { max(it - state.config.pageSize, 0) }
    }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, PlexMediaItem> {
        return try {
            val start = params.key ?: 0
            val size = params.loadSize.coerceIn(30, 120)

            val page = withContext(Dispatchers.IO) {
                api.fetchSectionItemsPaged(
                    serverBaseUrl = serverBaseUrl,
                    serverToken = serverToken,
                    sectionKey = sectionKey,
                    start = start,
                    size = size,
                    sort = "titleSort:asc"
                )
            }

            val items = page.items
            val total = page.totalSize

            val nextKey = if (total > 0 && (start + items.size) < total) start + items.size else null
            val prevKey = if (start > 0) max(start - size, 0) else null

            val itemsBefore = start.coerceAtLeast(0)
            val itemsAfter =
                if (total > 0) (total - (start + items.size)).coerceAtLeast(0)
                else 0

            LoadResult.Page(
                data = items,
                prevKey = prevKey,
                nextKey = nextKey,
                itemsBefore = itemsBefore,
                itemsAfter = itemsAfter
            )
        } catch (t: Throwable) {
            LoadResult.Error(t)
        }
    }
}