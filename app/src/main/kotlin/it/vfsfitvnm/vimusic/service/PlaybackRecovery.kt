package it.vfsfitvnm.vimusic.service

/** A separate budget for each queue item. Preparing or briefly reaching READY cannot reset it. */
internal class PlaybackRecovery {
    private var linkRetried = false
    private var cacheBypassed = false
    private var formatChanged = false
    private var stallRetried = false

    fun claimStallRetry(): Boolean {
        if (stallRetried) return false
        stallRetried = true
        return true
    }
    private var transientRetries = 0

    fun next(problem: PlaybackProblem): RetryPlan? = when (problem) {
        PlaybackProblem.LINK -> if (linkRetried) null else {
            linkRetried = true
            RetryPlan(350)
        }
        PlaybackProblem.CACHE -> if (cacheBypassed || formatChanged) null else {
            cacheBypassed = true
            RetryPlan(350, direct = true)
        }
        PlaybackProblem.FORMAT -> if (formatChanged) null else {
            formatChanged = true
            RetryPlan(350, direct = true, changeFormat = true)
        }
        PlaybackProblem.TIMEOUT, PlaybackProblem.CONNECTION, PlaybackProblem.SERVER ->
            if (transientRetries >= 2) null else {
                RetryPlan(if (transientRetries++ == 0) 1000 else 3000, awaitNetwork = true)
            }
        else -> null
    }
}

internal data class RetryPlan(
    val delayMs: Long,
    val direct: Boolean = false,
    val changeFormat: Boolean = false,
    val awaitNetwork: Boolean = false
)

internal fun canRetry(
    sameError: Boolean, sameItem: Boolean, playWhenReady: Boolean, idle: Boolean,
    inRoom: Boolean, destroyed: Boolean
) = sameError && sameItem && playWhenReady && idle && !inRoom && !destroyed

/** One continuous buffering interval. A seek starts a new interval in the service. */
internal class BufferProgress(
    private var since: Long,
    private var position: Long,
    private var buffered: Long,
    private var reads: Long
) {
    fun stalled(now: Long, current: Long, end: Long, readCount: Long): Boolean {
        if (current != position || end > buffered || reads != readCount) {
            since = now
            position = current
            buffered = end
            reads = readCount
        }
        return now - since >= 20_000L
    }
}
