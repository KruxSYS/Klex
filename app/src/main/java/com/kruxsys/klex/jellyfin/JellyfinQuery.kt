package com.kruxsys.klex.jellyfin

import com.kruxsys.klex.LibraryQuery
import com.kruxsys.klex.PlexSection
import java.net.URLEncoder

/**
 * Query strings for `/Items`, built from the screens' Plex-shaped requests. Paging keys stay absolute
 * offsets (`StartIndex` / `Limit`), so the grid's paging contract and placeholders hold unchanged.
 */
object JellyfinQuery {

    /** `IncludeItemTypes` for a library section's grid. */
    fun itemTypesFor(sectionType: String): String = when (sectionType) {
        "show" -> "Series"
        "movie" -> "Movie"
        else -> "Movie,Series"
    }

    /** `SortBy` + `SortOrder` for the Sort chip's Plex sort ids. Ties fall back to the sort name. */
    fun sort(plexSort: String): Pair<String, String> = when (plexSort) {
        LibraryQuery.SORT_ADDED -> "DateCreated,SortName" to "Descending"
        LibraryQuery.SORT_YEAR -> "ProductionYear,PremiereDate,SortName" to "Descending"
        LibraryQuery.SORT_RATING -> "CommunityRating,SortName" to "Descending"
        else -> "SortName" to "Ascending"
    }

    /** `/Items` for one page of a library: [start] is an absolute offset into the sorted, filtered list. */
    fun libraryPage(
        userId: String,
        sectionKey: String,
        sectionType: String,
        start: Int,
        limit: Int,
        query: LibraryQuery,
        dialect: MbDialect = MbDialect.JELLYFIN
    ): String =
        buildString {
            append(base(userId, sectionKey, sectionType, query, dialect))
            append("&StartIndex=").append(start.coerceAtLeast(0))
            append("&Limit=").append(limit.coerceAtLeast(0))
            append("&EnableTotalRecordCount=true&Fields=").append(JellyfinParser.ITEM_FIELDS)
            append("&EnableImageTypes=Primary,Backdrop,Thumb&ImageTypeLimit=1")
        }

    /**
     * The count of titles before [letter] in a title-sorted library: `NameLessThan` counts by sort name,
     * so it is the absolute index of the letter's first title ("#" and anything before "A" is 0).
     * Null when no count is needed (a "#" jump starts at the top).
     */
    fun letterCount(
        userId: String,
        sectionKey: String,
        sectionType: String,
        letter: String,
        query: LibraryQuery,
        dialect: MbDialect = MbDialect.JELLYFIN
    ): String? {
        val l = letter.trim().uppercase()
        if (l == "#" || l.isEmpty() || l[0] !in 'A'..'Z') return null
        return base(userId, sectionKey, sectionType, query, dialect) + "&NameLessThan=${enc(l.substring(0, 1))}&Limit=0&EnableTotalRecordCount=true"
    }

    private fun base(userId: String, sectionKey: String, sectionType: String, query: LibraryQuery, dialect: MbDialect): String = buildString {
        val (sortBy, order) = sort(query.sort)
        append(dialect.items(enc(userId)))
        append("&ParentId=").append(enc(sectionKey))
        append("&Recursive=true&IncludeItemTypes=").append(itemTypesFor(sectionType))
        append("&SortBy=").append(sortBy).append("&SortOrder=").append(order)
        val filters = listOfNotNull("IsUnplayed".takeIf { query.unwatched }, "IsResumable".takeIf { query.inProgress })
        if (filters.isNotEmpty()) append("&Filters=").append(filters.joinToString(","))
        query.genreId?.let { append("&GenreIds=").append(enc(it)) }
    }

    // ------------------------------------------------------------------ hubs

    /** Hub keys Klex invents for Jellyfin's rows, understood by [JellyfinApi.fetchHubItems]. */
    const val HUB_RESUME = "jf:resume"
    const val HUB_NEXT_UP = "jf:nextup"
    private const val HUB_LATEST = "jf:latest:"
    private const val HUB_RESUME_IN = "jf:resume:"

    fun latestHub(section: PlexSection): String = HUB_LATEST + section.type + ":" + section.key
    fun resumeHub(section: PlexSection): String = HUB_RESUME_IN + section.key

    /** The request behind a hub key, or null when the key isn't one of these. */
    fun hubRequest(userId: String, hubKey: String, start: Int, limit: Int, dialect: MbDialect = MbDialect.JELLYFIN): String? = when {
        hubKey == HUB_RESUME ->
            dialect.resume(enc(userId)) + "&MediaTypes=Video&StartIndex=$start&Limit=$limit&EnableTotalRecordCount=true&Fields=${JellyfinParser.ITEM_FIELDS}"
        hubKey.startsWith(HUB_RESUME_IN) ->
            dialect.resume(enc(userId)) + "&ParentId=${enc(hubKey.removePrefix(HUB_RESUME_IN))}&MediaTypes=Video" +
                    "&StartIndex=$start&Limit=$limit&EnableTotalRecordCount=true&Fields=${JellyfinParser.ITEM_FIELDS}"
        hubKey == HUB_NEXT_UP ->
            dialect.nextUp(enc(userId)) + "&StartIndex=$start&Limit=$limit&EnableTotalRecordCount=true&Fields=${JellyfinParser.ITEM_FIELDS}"
        hubKey.startsWith(HUB_LATEST) -> {
            // /Items/Latest isn't paged (a bare array, newest first): "See all" is the library by date added,
            // shows by when they last got an episode (as /Items/Latest groups new episodes under their show).
            val (type, parent) = hubKey.removePrefix(HUB_LATEST).split(':', limit = 2).let { if (it.size == 2) it[0] to it[1] else "" to it[0] }
            val (types, sortBy) = if (type == "show") "Series" to "DateLastContentAdded,SortName" else "Movie" to "DateCreated,SortName"
            dialect.items(enc(userId)) + "&ParentId=${enc(parent)}&Recursive=true&IncludeItemTypes=$types" +
                    "&SortBy=$sortBy&SortOrder=Descending&StartIndex=$start&Limit=$limit&EnableTotalRecordCount=true" +
                    "&Fields=${JellyfinParser.ITEM_FIELDS}"
        }
        else -> null
    }

    fun enc(v: String): String = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
}
