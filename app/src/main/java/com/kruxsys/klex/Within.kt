package com.kruxsys.klex

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What [block] (requests, on IO) gives, or null when that takes longer than [ms]; its failure is thrown.
 * ✅ withTimeoutOrNull around a blocking request doesn't end it: it waited until the request gave up by itself, after
 * 10 or 20 seconds. A downloaded film waited that long for a server that was gone, and one dead source held up Home
 * and Search for all of them. Here the request is left to end on its own and nobody waits for it.
 */
suspend fun <T> withinOrNull(ms: Long, block: suspend CoroutineScope.() -> T): T? {
    val work = CoroutineScope(Dispatchers.IO).async(block = block)
    return try {
        withTimeoutOrNull(ms) { work.await() }
    } finally {
        work.cancel()
    }
}
