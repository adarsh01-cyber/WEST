package it.vfsfitvnm.vimusic.service

/** A separate budget for each queue item. Preparing or briefly reaching READY cannot reset it. */
internal class PlaybackRecovery {
    private var linkRetried = false
    private var directRetried = false
    private var transientRetries = 0

    fun next(problem: PlaybackProblem): RetryPlan? = when (problem) {
        PlaybackProblem.LINK -> if (linkRetried) null else {
            linkRetried = true
            RetryPlan(350)
        }
        PlaybackProblem.CACHE, PlaybackProblem.FORMAT -> if (directRetried) null else {
            directRetried = true
            RetryPlan(350, direct = true, changeFormat = problem == PlaybackProblem.FORMAT)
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
