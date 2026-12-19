package it.vfsfitvnm.innertube.requests

import org.junit.Assert.*
import org.junit.Test

class PlayerResponseTest {
    @Test fun serviceErrorsAreNotDecodedAsDeletedSongs() {
        val failure = assertThrows(PlayerHttpException::class.java) {
            decodePlayerResponse(503, """{"error":{"message":"private body"}}""")
        }
        assertEquals(503, failure.status)
        assertFalse(failure.message.orEmpty().contains("private"))
    }

    @Test fun malformedSuccessDoesNotExposePayload() {
        for (text in listOf("{}", "private payload", """{"playabilityStatus":{}}""")) {
            val failure = assertThrows(InvalidPlayerResponseException::class.java) {
                decodePlayerResponse(200, text)
            }
            assertFalse(failure.message.orEmpty().contains("private"))
        }
    }

    @Test fun validAvailabilityResponsesRemainDistinct() {
        for (state in listOf("OK", "UNPLAYABLE", "LOGIN_REQUIRED")) {
            val parsed = decodePlayerResponse(200, """{"playabilityStatus":{"status":"$state"}}""")
            assertEquals(state, parsed.playabilityStatus?.status)
        }
    }
}
