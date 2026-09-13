package com.example.plexsync

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import kotlinx.coroutines.flow.Flow

class PlexRepository(private val api: PlexApi) {

    fun pagedSection(
        serverBaseUrl: String,
        serverToken: String,
        sectionKey: String
    ) = androidx.paging.Pager(
        config = androidx.paging.PagingConfig(
            pageSize = 60,
            initialLoadSize = 120,
            prefetchDistance = 30,
            enablePlaceholders = true,  // ✅ critical
            // ✅ Scrolling this far past loaded data (an A–Z jump) reloads around the target
            // instead of paging through everything in between.
            jumpThreshold = 240
        ),
        pagingSourceFactory = {
            PlexSectionPagingSource(api, serverBaseUrl, serverToken, sectionKey)
        }
    ).flow
}