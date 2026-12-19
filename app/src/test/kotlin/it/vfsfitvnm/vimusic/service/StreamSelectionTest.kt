package it.vfsfitvnm.vimusic.service

import it.vfsfitvnm.innertube.models.PlayerResponse.StreamingData.AdaptiveFormat
import org.junit.Assert.*
import org.junit.Test

class StreamSelectionTest {
    private val webm = AdaptiveFormat(itag = 251, mimeType = "audio/webm; codecs=opus",
        url = "https://audio.invalid/stream?expire=1200", contentLength = 1000, lastModified = 27)
    private val mp4 = webm.copy(itag = 140, mimeType = "audio/mp4", url = "https://audio.invalid/a")
    private val pin = AudioIdentity(251, 1000, 27)

    @Test fun aPartialPrefixMustReachTheResolverAtTheNextHole() {
        val chunk = 2L * 1024 * 1024
        assertNull(offlineLength(0, -1, chunk, 3 * chunk))
        assertNull(offlineLength(0, -1, chunk, null))
        assertNull(offlineLength(chunk, -1, -1, 3 * chunk))
        assertNull(offlineLength(0, -1, 0, 0))
    }

    @Test fun offlineTailAndShortReadsStayBounded() {
        assertEquals(100L, offlineLength(900, -1, 100, 1000))
        assertEquals(32L, offlineLength(900, 32, 100, 1000))
        assertEquals(100L, offlineLength(900, 200, 100, 1000))
        assertEquals(1000L, offlineLength(0, -1, 1000, 1000))
    }

    @Test fun expiredOrMalformedLinksAreNotReused() {
        assertThrows(ExpiredStreamException::class.java) { selectStream(listOf(webm), null, null, 1200) }
        assertEquals(mp4, selectStream(listOf(mp4, webm), null, null, 1198))
        assertThrows(PlayableFormatNotFoundException::class.java) {
            selectStream(listOf(webm.copy(url = "justAnId"), mp4.copy(url = ""),
                webm.copy(mimeType = "video/webm"), mp4.copy(url = "http://example.invalid")), null, null, 100)
        }
    }

    @Test fun failedContainerPrefersASeparateRepresentation() {
        val low = webm.copy(itag = 249, bitrate = 64000)
        assertEquals(mp4, selectStream(listOf(low, mp4, webm), null, 251, 100))
        assertEquals(low, selectStream(listOf(low, webm), null, 251, 100))
        assertThrows(PlayableFormatNotFoundException::class.java) {
            selectStream(listOf(webm), null, 251, 100)
        }
    }

    @Test fun cacheIdentityCannotChangeEvenAtTheSameBitrate() {
        val fresh = webm.copy(url = "https://audio.invalid/new")
        assertEquals(fresh, selectStream(listOf(fresh, mp4), pin, null, 100))
        for (changed in listOf(mp4, webm.copy(lastModified = 28),
                webm.copy(contentLength = 999), webm.copy(contentLength = null))) {
            assertThrows(IncompatibleCacheException::class.java) {
                selectStream(listOf(changed), pin, null, 100)
            }
        }
    }
}
