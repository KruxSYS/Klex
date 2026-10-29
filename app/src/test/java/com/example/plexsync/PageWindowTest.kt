package com.example.plexsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PageWindowTest {

    @Test
    fun refreshAndAppendStartAtTheirKey() {
        assertEquals(0 to 60, PageWindow.request(prepend = false, key = null, loadSize = 60))
        assertEquals(240 to 60, PageWindow.request(prepend = false, key = 240, loadSize = 60))
        assertEquals(0 to 60, PageWindow.request(prepend = false, key = -5, loadSize = 60))
    }

    @Test
    fun prependCoversExactlyTheItemsBeforeItsKey() {
        assertEquals(180 to 60, PageWindow.request(prepend = true, key = 240, loadSize = 60))
        // Near the top it only loads what's there, so the rows don't shift.
        assertEquals(0 to 25, PageWindow.request(prepend = true, key = 25, loadSize = 60))
        assertEquals(0 to 0, PageWindow.request(prepend = true, key = 0, loadSize = 60))
    }

    @Test
    fun resultKeysAndPlaceholders() {
        assertEquals(PageWindow.Result(prevKey = 120, nextKey = 180, itemsBefore = 120, itemsAfter = 820),
            PageWindow.result(start = 120, count = 60, total = 1000))
        // Last page: no next key.
        assertEquals(PageWindow.Result(prevKey = 960, nextKey = null, itemsBefore = 960, itemsAfter = 0),
            PageWindow.result(start = 960, count = 40, total = 1000))
        // First page: no prev key.
        assertNull(PageWindow.result(start = 0, count = 60, total = 1000).prevKey)
        // Server sent fewer than asked: advance by what came back.
        assertEquals(150, PageWindow.result(start = 120, count = 30, total = 1000).nextKey)
    }

    /** Regression: a refresh anchored past the end of a shrunk list claimed more placeholders than items. */
    @Test
    fun refreshPastTheEndReloadsTheLastPage() {
        assertEquals(940, PageWindow.retryStart(prepend = false, start = 2000, count = 0, total = 1000, loadSize = 60))
        assertEquals(0, PageWindow.retryStart(prepend = false, start = 50, count = 0, total = 20, loadSize = 60))
        assertNull(PageWindow.retryStart(prepend = false, start = 960, count = 40, total = 1000, loadSize = 60))
        assertNull(PageWindow.retryStart(prepend = false, start = 0, count = 0, total = 0, loadSize = 60))
        assertNull(PageWindow.retryStart(prepend = true, start = 2000, count = 0, total = 1000, loadSize = 60))
        assertEquals(1000, PageWindow.result(start = 2000, count = 0, total = 1000).itemsBefore)
    }
}
