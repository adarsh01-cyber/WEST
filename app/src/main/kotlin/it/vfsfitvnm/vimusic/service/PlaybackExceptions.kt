package it.vfsfitvnm.vimusic.service

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.Cache
import it.vfsfitvnm.innertube.requests.InvalidPlayerResponseException
import it.vfsfitvnm.innertube.requests.PlayerHttpException
import java.io.EOFException
import java.io.IOException
import java.net.MalformedURLException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import javax.net.ssl.SSLException

// Expected load failures are IOExceptions, not unexpected loader crashes.
internal class PlayableFormatNotFoundException : IOException()
internal class UnplayableException : IOException()
internal class OfflineOnlyException : IOException()
internal class LoginRequiredException : IOException()
internal class ProviderDecision(val decision: PlaybackProblem) : IOException()

/** Translate only known categories. Never print or store the raw server reason. */
internal fun classifyDecision(status: String?, reason: String?): PlaybackProblem? {
    if (status == "OK" || status == null) return null
    val clean = reason.orEmpty().take(512).lowercase()
    return when {
        status == "LIVE_STREAM_OFFLINE" -> PlaybackProblem.LIVE_OFFLINE
        "not a bot" in clean || "confirm you" in clean && "bot" in clean -> PlaybackProblem.VERIFICATION
        "age-restricted" in clean || "confirm your age" in clean -> PlaybackProblem.AGE
        "private video" in clean || "video is private" in clean -> PlaybackProblem.PRIVATE_TRACK
        "not available in your country" in clean || "not available in your region" in clean -> PlaybackProblem.REGION
        "premium" in clean || "members-only" in clean || "members only" in clean -> PlaybackProblem.SUBSCRIPTION
        status == "LOGIN_REQUIRED" -> PlaybackProblem.SIGN_IN
        else -> null
    }
}
internal class VideoIdMismatchException : IOException()
internal class ExpiredStreamException : IOException()
internal class IncompatibleCacheException : IOException()

internal enum class PlaybackProblem(val description: String) {
    OFFLINE_ONLY("Offline only. Choose a saved song or turn off Offline only in Storage."),
    CONNECTION("Can't reach the music service. Check your connection."),
    TIMEOUT("The connection timed out."),
    SERVER("The music service is temporarily unavailable."),
    LINK("The audio link is unavailable."),
    REPEATED_LINK("No new audio link was available. Try again later."),
    THROTTLED("Too many requests. Wait a little before retrying."),
    RESTRICTED("The music service refused the request."),
    SIGN_IN("The provider requires sign-in for this request."),
    VERIFICATION("The music service requires verification."),
    LIVE_OFFLINE("This live stream is offline."),
    AGE("The provider requires age verification."),
    REGION("This track is unavailable in your region."),
    PRIVATE_TRACK("This track is private."),
    SUBSCRIPTION("This track requires a paid membership."),
    SECURE_CONNECTION("Couldn't establish a secure connection."),
    UNAVAILABLE("This track is currently unavailable."),
    RESPONSE("The music service returned an invalid response."),
    MISMATCH("The music service returned a different track."),
    CACHE("The saved audio can't be used for this stream."),
    FORMAT("This audio format couldn't be played."),
    NO_FORMAT("No compatible audio stream was found."),
    OUTPUT("Audio output failed. Check your audio device."),
    OTHER("Couldn't start or continue playback.")
}

internal data class PlaybackFailure(val problem: PlaybackProblem, val httpStatus: Int? = null) {
    fun message(code: Int): String = problem.description + when {
        httpStatus != null -> " (HTTP $httpStatus)"
        problem == PlaybackProblem.OTHER -> " (code $code)"
        else -> ""
    }
}

internal fun httpFailure(status: Int, stream: Boolean) = PlaybackFailure(
    when {
        status == 429 -> PlaybackProblem.THROTTLED
        status == 408 || status == 504 -> PlaybackProblem.TIMEOUT
        status in 500..599 -> PlaybackProblem.SERVER
        stream && status in listOf(403, 404, 410) -> PlaybackProblem.LINK
        stream && status == 416 -> PlaybackProblem.CACHE
        status == 401 || status == 403 -> PlaybackProblem.RESTRICTED
        else -> PlaybackProblem.UNAVAILABLE
    }, status
)

// Media3 can wrap a resolver, transport or extractor exception at different depths.
internal fun playbackFailure(error: Throwable, code: Int): PlaybackFailure {
    for (cause in generateSequence(error) { it.cause }.take(16)) {
        val problem = when (cause) {
            is RejectedAudio -> return PlaybackFailure(
                if (cause.repeated) PlaybackProblem.REPEATED_LINK else PlaybackProblem.LINK, 403)
            is HttpDataSource.InvalidResponseCodeException -> return httpFailure(cause.responseCode, true)
            is OfflineOnlyException -> PlaybackProblem.OFFLINE_ONLY
            is PlayerHttpException -> return httpFailure(cause.status, false)
            is InvalidPlayerResponseException -> PlaybackProblem.RESPONSE
            is UnplayableException -> PlaybackProblem.UNAVAILABLE
            is LoginRequiredException -> PlaybackProblem.SIGN_IN
            is ProviderDecision -> cause.decision
            is VideoIdMismatchException -> PlaybackProblem.MISMATCH
            is PlayableFormatNotFoundException -> PlaybackProblem.NO_FORMAT
            is InvalidAudioPayload, is ExpiredStreamException, is MalformedURLException -> PlaybackProblem.LINK
            is IncompatibleCacheException, is Cache.CacheException -> PlaybackProblem.CACHE
            is SocketTimeoutException -> PlaybackProblem.TIMEOUT
            is SSLException -> PlaybackProblem.SECURE_CONNECTION
            is UnknownHostException, is UnresolvedAddressException, is SocketException, is EOFException ->
                PlaybackProblem.CONNECTION
            else -> continue
        }
        return PlaybackFailure(problem)
    }
    return PlaybackFailure(when (code) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_TIMEOUT -> PlaybackProblem.TIMEOUT
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> PlaybackProblem.CONNECTION
        PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> PlaybackProblem.CACHE
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> PlaybackProblem.FORMAT
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED -> PlaybackProblem.OUTPUT
        else -> PlaybackProblem.OTHER
    })
}

internal fun PlaybackException.failure() = playbackFailure(this, errorCode)

/** Local process totals only. No identifiers, URLs, tokens or exception messages. */
internal object PlaybackHealth {
    private var lookups = 0
    private var cacheHits = 0
    private var shared = 0
    private var refused = 0
    private var resolvedMs = 0L
    private var failures = 0
    private var recoveries = 0
    private var waiting = false

    @Synchronized fun resolved(ms: Long) { lookups++; resolvedMs = ms }
    @Synchronized fun hit() { cacheHits++ }
    @Synchronized fun joined() { shared++ }
    @Synchronized fun refused() { refused++ }
    @Synchronized fun failed() { failures++; waiting=true }
    @Synchronized fun transition() { waiting=false }
    @Synchronized fun playing() { if(waiting) recoveries++; waiting=false }
    @Synchronized fun summary() =
        "Lookups $lookups · Reused $cacheHits · Joined $shared\nLast lookup ${resolvedMs}ms · Refusals $refused\nErrors $failures · Recovered $recoveries"
}

internal fun PlaybackFailure.report(code: Int): String {
    val stage = when(problem) {
        PlaybackProblem.LINK, PlaybackProblem.REPEATED_LINK -> "media"
        PlaybackProblem.SIGN_IN, PlaybackProblem.VERIFICATION, PlaybackProblem.LIVE_OFFLINE,
        PlaybackProblem.AGE, PlaybackProblem.REGION, PlaybackProblem.PRIVATE_TRACK,
        PlaybackProblem.SUBSCRIPTION, PlaybackProblem.NO_FORMAT, PlaybackProblem.RESPONSE -> "provider"
        PlaybackProblem.CACHE, PlaybackProblem.OFFLINE_ONLY -> "local"
        PlaybackProblem.CONNECTION, PlaybackProblem.TIMEOUT, PlaybackProblem.SECURE_CONNECTION -> "network"
        else -> "playback"
    }
    return "WEST " + it.vfsfitvnm.vimusic.BuildConfig.VERSION_NAME +
        " · SDK " + android.os.Build.VERSION.SDK_INT +
        "\n$stage / ${problem.name} / $code" + (httpStatus?.let { " / HTTP $it" } ?: "") +
        "\n" + PlaybackHealth.summary()
}
