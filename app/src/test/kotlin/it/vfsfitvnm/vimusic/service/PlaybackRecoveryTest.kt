package it.vfsfitvnm.vimusic.service

import androidx.media3.common.PlaybackException
import it.vfsfitvnm.innertube.requests.PlayerHttpException
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.*
import org.junit.Test

class PlaybackRecoveryTest {
    @Test fun failuresAreNotTiedToOneNestingDepth() {
        val timeout = SocketTimeoutException("private")
        val nested = IOException(IOException(IOException(timeout)))
        assertEquals(PlaybackProblem.TIMEOUT, playbackFailure(nested, 2000).problem)
        assertEquals(PlaybackProblem.CONNECTION, playbackFailure(UnknownHostException(), 2000).problem)
        assertEquals(PlaybackProblem.RESTRICTED, playbackFailure(IOException(LoginRequiredException()), 2000).problem)
        assertEquals(PlaybackProblem.MISMATCH, playbackFailure(VideoIdMismatchException(), 2000).problem)
        assertFalse(playbackFailure(nested, 2000).message(2000).contains("private"))
    }

    @Test fun resolverStatusComesThroughWithoutLeakingDetails() {
        val error = playbackFailure(IOException(PlayerHttpException(429)), 2000)
        assertEquals(PlaybackProblem.THROTTLED, error.problem)
        assertTrue(error.message(2000).contains("429"))
        assertEquals(PlaybackProblem.RESTRICTED, playbackFailure(PlayerHttpException(403), 2000).problem)
        assertEquals(PlaybackProblem.SERVER, playbackFailure(PlayerHttpException(503), 2000).problem)
        assertEquals(PlaybackProblem.UNAVAILABLE, playbackFailure(UnplayableException(), 2000).problem)
        assertFalse(playbackFailure(UnplayableException(), 2000).message(2000).contains("deleted"))
    }

    @Test fun decoderAndCacheFailuresHaveDistinctFallbacks() {
        val codec = playbackFailure(IOException(), PlaybackException.ERROR_CODE_DECODER_INIT_FAILED)
        val container = playbackFailure(IOException(), PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED)
        assertEquals(PlaybackProblem.FORMAT, codec.problem)
        assertEquals(codec, container)
        val plan = PlaybackRecovery().next(codec.problem)!!
        assertTrue(plan.direct && plan.changeFormat)
        val cache = PlaybackRecovery().next(PlaybackProblem.CACHE)!!
        assertTrue(cache.direct && !cache.changeFormat)
    }

    @Test fun onlyAudioLinkFailuresRefreshTheStream() {
        for (code in listOf(403, 404, 410)) {
            assertEquals(PlaybackProblem.LINK, httpFailure(code, stream = true).problem)
            assertNotEquals(PlaybackProblem.LINK, httpFailure(code, stream = false).problem)
        }
        assertEquals(PlaybackProblem.THROTTLED, httpFailure(429, true).problem)
        assertEquals(PlaybackProblem.CACHE, httpFailure(416, true).problem)
    }

    @Test fun permanentFailuresNeverLoop() {
        val r = PlaybackRecovery()
        listOf(PlaybackProblem.RESTRICTED, PlaybackProblem.THROTTLED, PlaybackProblem.MISMATCH,
            PlaybackProblem.UNAVAILABLE, PlaybackProblem.OUTPUT, PlaybackProblem.NO_FORMAT,
            PlaybackProblem.RESPONSE, PlaybackProblem.OTHER).forEach { assertNull(r.next(it)) }
    }

    @Test fun attemptsAreBoundedForEachQueueItem() {
        val r = PlaybackRecovery()
        assertNotNull(r.next(PlaybackProblem.LINK))
        assertNull(r.next(PlaybackProblem.LINK))
        assertEquals(1000L, r.next(PlaybackProblem.TIMEOUT)!!.delayMs)
        assertTrue(r.next(PlaybackProblem.CONNECTION)!!.awaitNetwork)
        assertNull(r.next(PlaybackProblem.SERVER))
        assertNotNull(r.next(PlaybackProblem.FORMAT))
        assertNull(r.next(PlaybackProblem.CACHE))
    }

    @Test fun retryCannotOverrideUserOrAnotherQueueItem() {
        fun valid(error: Boolean = true, item: Boolean = true, play: Boolean = true,
                  idle: Boolean = true, room: Boolean = false, stopped: Boolean = false) =
            canRetry(error, item, play, idle, room, stopped)
        assertTrue(valid())
        assertFalse(valid(error = false))
        assertFalse(valid(item = false))
        assertFalse(valid(play = false))
        assertFalse(valid(idle = false))
        assertFalse(valid(room = true))
        assertFalse(valid(stopped = true))
    }
}
