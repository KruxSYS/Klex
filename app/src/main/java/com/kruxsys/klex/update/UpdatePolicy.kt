package com.kruxsys.klex.update

/** When to check and when to offer. Pure. */
object UpdatePolicy {

    /** The automatic check runs at most this often (after a successful check). */
    const val CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000

    /** After a failed automatic check (offline, feed down), the next try waits this long. */
    const val RETRY_AFTER_FAILURE_MS = 60L * 60 * 1000

    /**
     * Whether the automatic check should run now. [lastCheckMs] is the last successful check (saved;
     * 0 = never), [lastAttemptMs] the last try in this process (0 = none). A clock that went backwards
     * past the saved time counts as due, so a wrong date can't silence the check for good.
     */
    fun shouldAutoCheck(enabled: Boolean, nowMs: Long, lastCheckMs: Long, lastAttemptMs: Long): Boolean {
        if (!enabled) return false
        if (lastAttemptMs > 0 && nowMs >= lastAttemptMs && nowMs - lastAttemptMs < RETRY_AFTER_FAILURE_MS) return false
        if (lastCheckMs <= 0 || nowMs < lastCheckMs) return true
        return nowMs - lastCheckMs >= CHECK_INTERVAL_MS
    }

    /**
     * Whether a found update is offered. "Skip this version" ([skippedCode]) only silences the automatic
     * check; a check the user asks for always offers it.
     */
    fun shouldOffer(versionCode: Long, skippedCode: Long, manual: Boolean): Boolean =
        manual || versionCode != skippedCode

    /**
     * An automatic offer (and the automatic check) waits while something plays or the device is in a watch
     * party; [away] = the activity is in the background or closing.
     */
    fun canOfferNow(playerVisible: Boolean, inRoom: Boolean, away: Boolean): Boolean =
        !playerVisible && !inRoom && !away
}
