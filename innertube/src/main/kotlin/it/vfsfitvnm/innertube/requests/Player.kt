package it.vfsfitvnm.innertube.requests

import it.vfsfitvnm.innertube.Innertube
import it.vfsfitvnm.innertube.models.PlayerResponse
import it.vfsfitvnm.innertube.models.bodies.PlayerBody
import it.vfsfitvnm.innertube.utils.runCatchingNonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

private val json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    isLenient = true
}

class PlayerHttpException(val status: Int) : IOException("Player service returned HTTP $status")
class InvalidPlayerResponseException : IOException("Invalid player response")

internal fun decodePlayerResponse(code: Int, payload: String): PlayerResponse {
    if (code !in 200..299) throw PlayerHttpException(code)
    // Serialization errors may include signed stream URLs. Keep only the error category.
    val response = try {
        json.decodeFromString<PlayerResponse>(payload)
    } catch (_: IllegalArgumentException) {
        throw InvalidPlayerResponseException()
    }
    if (response.playabilityStatus?.status.isNullOrBlank()) throw InvalidPlayerResponseException()
    return response
}

private fun requestPlayer(
    payload: String,
    configure: HttpURLConnection.() -> Unit
): PlayerResponse {
    val conn = URL("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
        .openConnection() as HttpURLConnection
    try {
        conn.apply {
            useCaches = false
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("X-Goog-FieldMask", "playabilityStatus.status,playerConfig.audioConfig,streamingData.adaptiveFormats,videoDetails.videoId")
            configure()
        }
        val userAgent = conn.getRequestProperty("User-Agent")
        conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        if (code !in 200..299) throw PlayerHttpException(code)
        return decodePlayerResponse(code, conn.inputStream.bufferedReader().use { it.readText() })
            .copy(streamUserAgent = userAgent)
    } finally {
        conn.disconnect()
    }
}

private fun executePlayerRequest(videoId: String, visitorData: String?): PlayerResponse {
    val payload = """
    {
        "videoId": "$videoId",
        "playbackContext": {
            "contentPlaybackContext": {
                "html5Preference": "HTML5_PREF_WANTS"
            }
        },
        "contentCheckOk": true,
        "racyCheckOk": true,
        "context": {
            "client": {
                "clientName": "VISIONOS",
                "clientVersion": "1.02",
                "deviceMake": "Apple",
                "deviceModel": "RealityDevice17,1",
                "userAgent": "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
                "osName": "visionOS",
                "osVersion": "26.5.23O471",
                "visitorData": "${visitorData ?: ""}",
                "hl": "en",
                "gl": "US"
            }
        }
    }
    """.trimIndent()
    return requestPlayer(payload) {
        setRequestProperty("X-YouTube-Client-Name", "101")
        setRequestProperty("X-YouTube-Client-Version", "1.02")
        setRequestProperty("Origin", "https://www.youtube.com")
        setRequestProperty("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15")
        if (!visitorData.isNullOrBlank()) {
            setRequestProperty("X-Goog-Visitor-Id", visitorData)
        }
    }
}

private fun executeAndroidVrRequest(videoId: String): PlayerResponse {
    val payload = """
    {
        "videoId": "$videoId",
        "context": {
            "client": {
                "clientName": "ANDROID_VR",
                "clientVersion": "1.60.19",
                "hl": "en",
                "gl": "US"
            }
        }
    }
    """.trimIndent()
    return requestPlayer(payload) {
        setRequestProperty("User-Agent", "Mozilla/5.0")
    }
}

private fun PlayerResponse.hasAudio() =
    playabilityStatus?.status == "OK" && streamingData?.highestQualityFormat != null

suspend fun Innertube.player(body: PlayerBody, preferAlternative: Boolean = false) = runCatchingNonCancellable {
    withContext(Dispatchers.IO) {
        // Transport failures must reach the player. Only valid service responses
        // belong in the existing client fallback path.
        // A playable catalog response may still point to an expired media resource.
        // Try the existing secondary lookup once on link refresh, preserving access restrictions.
        if (preferAlternative) {
            val refreshed = executeAndroidVrRequest(body.videoId)
            if (refreshed.playabilityStatus?.status != "OK" || refreshed.hasAudio()) return@withContext refreshed
        }
        var response = executePlayerRequest(body.videoId, getOrFetchVisitorData())
        if (response.playabilityStatus?.status == "LOGIN_REQUIRED") {
            response = executePlayerRequest(body.videoId, getOrFetchVisitorData(forceRefresh = true))
        }
        if (response.hasAudio() || preferAlternative || response.playabilityStatus?.status != "OK") return@withContext response
        val alternative = executeAndroidVrRequest(body.videoId)
        if (alternative.hasAudio()) alternative else response
    }
}
