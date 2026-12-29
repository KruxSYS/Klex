package com.kruxsys.klex.playback

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo

/**
 * Retries for streams. A lost connection is retried until [StallWatch] gives up (the player's own limit of three
 * could end a film over a dropout the buffer would have covered, and took 47 s to say so). Anything else keeps
 * Media3's rules: three retries, none for a file that can't be read.
 */
@UnstableApi
class StreamRetryPolicy : DefaultLoadErrorHandlingPolicy() {

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorInfo): Long = when {
        ErrorRecovery.isConnectionLoss(loadErrorInfo.exception) -> ErrorRecovery.retryDelayMs(loadErrorInfo.errorCount)
        loadErrorInfo.errorCount > DEFAULT_MIN_LOADABLE_RETRY_COUNT -> C.TIME_UNSET
        else -> super.getRetryDelayMsFor(loadErrorInfo)
    }

    /** ✅ Otherwise the player throws after three failures while the loader is still retrying. */
    override fun getMinimumLoadableRetryCount(dataType: Int): Int = Int.MAX_VALUE
}
