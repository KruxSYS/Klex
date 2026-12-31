package com.kruxsys.klex

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class WithinTest {

    /** Like a request to a server that is gone: blocks its thread and can't be cancelled. */
    private fun deadServer(): String {
        Thread.sleep(3_000)
        return "too late"
    }

    private fun msFor(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return (System.nanoTime() - start) / 1_000_000
    }

    @Test
    fun aBlockingRequestIsNotWaitedFor() {
        val ms = msFor { runBlocking { assertNull(withinOrNull(100) { deadServer() }) } }
        assertTrue("took $ms ms", ms < 1_500)
    }

    @Test
    fun leavingTheScreenDoesNotWaitEither() {
        val ms = msFor {
            runBlocking {
                val started = CompletableDeferred<Unit>()
                val screen = launch(Dispatchers.Default) {
                    withinOrNull(30_000) { started.complete(Unit); deadServer() }
                    fail("the screen was left")
                }
                started.await()
                screen.cancelAndJoin()
            }
        }
        assertTrue("took $ms ms", ms < 1_500)
    }

    @Test
    fun resultsAndFailuresComeThrough() = runBlocking {
        assertEquals("rows", withinOrNull(5_000) { "rows" })
        assertNull(withinOrNull<String?>(5_000) { null })
        val thrown = runCatching { withinOrNull(5_000) { throw IOException("HTTP 502") } }.exceptionOrNull()
        assertTrue("$thrown", thrown is IOException && thrown.message == "HTTP 502")
    }
}
