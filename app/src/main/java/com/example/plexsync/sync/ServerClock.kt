package com.example.plexsync.sync

import java.util.ArrayDeque

/**
 * Server clock estimate (webui/js/sync.js).
 *
 * The server stamps each sync with hostClock, and posMs is correct as of that instant, so a viewer
 * that plays it verbatim runs late by the delivery delay. Offset and RTT come from ping/pong, as a
 * rolling median of the low-RTT half of recent samples (medians, so one queued packet can't drag
 * the estimate around).
 */
class ServerClock(private val now: () -> Long = System::currentTimeMillis) {
    private val samples = ArrayDeque<LongArray>() // [offsetMs, rttMs]

    var offsetMs = 0L
        private set
    var rttMs = 0L
        private set

    /** hostClock of the sync the current host state came from; 0 when unknown (e.g. a raw "state"). */
    var lastHostClock = 0L

    fun addSample(sentTs: Long, serverTime: Long) {
        val rtt = (now() - sentTs).coerceAtLeast(0L)
        // Assume a symmetric path: the server's clock read serverTime at sentTs + rtt/2.
        val offset = serverTime - (sentTs + rtt / 2)
        samples.addLast(longArrayOf(offset, rtt))
        while (samples.size > SAMPLES_MAX) samples.removeFirst()

        val best = samples.sortedBy { it[1] }.take(maxOf(1, (samples.size + 1) / 2))
        offsetMs = median(best.map { it[0] })
        rttMs = median(best.map { it[1] })
    }

    fun reset() {
        samples.clear()
        offsetMs = 0L
        rttMs = 0L
        lastHostClock = 0L
    }

    /** Where the host is right now, as opposed to when the server built the sync (webui projectedHostPos). */
    fun projectHostPos(posMs: Long, playing: Boolean): Long {
        if (!playing) return posMs
        // ✅ hostClock is on the server's clock, so it needs the offset from at least one pong.
        // Before that, offset 0 turned any device/server clock skew into a bogus age (up to the
        // 5 s clamp), and the first syncs after joining seeked to the wrong place.
        val age = if (lastHostClock > 0L && samples.isNotEmpty()) {
            now() - (lastHostClock - offsetMs)
        } else {
            rttMs / 2
        }
        // Guard against a bad clock estimate producing an absurd projection.
        return posMs + age.coerceIn(0L, 5000L)
    }

    private fun median(xs: List<Long>): Long {
        if (xs.isEmpty()) return 0L
        val s = xs.sorted()
        val mid = s.size / 2
        return if (s.size % 2 == 1) s[mid] else (s[mid - 1] + s[mid]) / 2
    }

    private companion object {
        const val SAMPLES_MAX = 9
    }
}
