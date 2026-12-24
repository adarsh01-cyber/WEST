package it.vfsfitvnm.vimusic.service

import android.os.SystemClock
import it.vfsfitvnm.innertube.models.PlayerResponse
import it.vfsfitvnm.innertube.models.PlayerResponse.StreamingData.AdaptiveFormat
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The in-memory entries are deliberately short-lived and never written to Room.
 * Only a response that delivered media can become a cache hit. */
internal class StreamSession(
    private val now: () -> Long = { SystemClock.elapsedRealtime() },
    private val lookup: suspend (String, Boolean) -> PlayerResponse
) {
    private class Ready(val response: PlayerResponse, val until: Long)
    private val blocked = LinkedHashMap<String,Pair<Long,PlaybackProblem>>()
    private var epoch = 0L
    private var throttledUntil = 0L

    @Synchronized fun manualRetry(id: String) {
        blocked.remove(id)
        ready.remove(id)
    }

    @Synchronized private fun rememberFailure(id: String, problem: PlaybackProblem, generation: Long) {
        if (generation!=epoch) return
        val cooldown = when(problem) {
            PlaybackProblem.SIGN_IN, PlaybackProblem.VERIFICATION -> 30_000L
            PlaybackProblem.AGE, PlaybackProblem.REGION, PlaybackProblem.PRIVATE_TRACK,
            PlaybackProblem.SUBSCRIPTION -> 600_000L
            PlaybackProblem.LIVE_OFFLINE -> 15_000L
            PlaybackProblem.THROTTLED -> { throttledUntil=now()+30_000L; return }
            else -> return
        }
        blocked[id]=(now()+cooldown) to problem
        if(blocked.size>64) blocked.remove(blocked.keys.first())
    }

    private val ready = LinkedHashMap<String,Ready>()
    private val pending = mutableMapOf<Pair<String,Boolean>,Deferred<PlayerResponse>>()
    private val refused = LinkedHashMap<String,Pair<Long,Set<Int>>>()
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)

    @Synchronized private fun rejected(id: String): Set<Int> =
        refused[id]?.takeIf { it.first>now() }?.second.orEmpty()

    @Synchronized fun reject(id: String, fingerprint: Int) {
        PlaybackHealth.refused()
        ready.remove(id)
        refused[id] = (now()+30000L) to (rejected(id)+fingerprint).toList().takeLast(8).toSet()
        if(refused.size>32) refused.remove(refused.keys.first())
    }

    @Synchronized fun clear() {
        epoch++
        blocked.clear()
        ready.clear()
        refused.clear()
        pending.clear()
    }

    @Synchronized fun verified(id: String, response: PlayerResponse, format: AdaptiveFormat) {
        val url = format.url ?: return
        if(url.hashCode() in rejected(id)) return
        val parsed=url.toHttpUrlOrNull() ?: return
        if(!parsed.isHttps) return
        val expiry=parsed.queryParameter("expire")?.toLongOrNull()
        val seconds=if(expiry==null) 30L else minOf(90L,expiry-System.currentTimeMillis()/1000L-30)
        if(seconds<=0) return
        val streams=response.streamingData ?: return
        val formats=streams.adaptiveFormats.orEmpty()
        if(format !in formats || response.playabilityStatus?.status!="OK") return
        // Keep alternatives available if a later period needs a different pinned identity.
        val ordered=formats.filter { it!=format }+format
        ready[id]=Ready(response.copy(streamingData=streams.copy(adaptiveFormats=ordered)),now()+seconds*1000)
        if(ready.size>12) ready.remove(ready.keys.first())
    }

    suspend fun resolve(id: String): PlayerResponse {
        val task = synchronized(this) {
            ready[id]?.let {
                if(it.until>now()) {
                    PlaybackHealth.hit()
                    return it.response.withoutRejected(rejected(id))
                }
            }
            if(now()<throttledUntil) throw it.vfsfitvnm.innertube.requests.PlayerHttpException(429)
            blocked[id]?.let { if(it.first>now()) throw ProviderDecision(it.second) }
            blocked.remove(id)
            ready.remove(id)
            val alternate=rejected(id).isNotEmpty()
            val key=id to alternate
            val generation=epoch
            pending[key]?.also { PlaybackHealth.joined() } ?: scope.async(start=CoroutineStart.LAZY) {
                val started=now()
                try {
                    val response=lookup(id,alternate)
                    response.checkPlayable(id)
                    response.copy(responseContext=null)
                } catch (e: java.io.IOException) {
                    rememberFailure(id,playbackFailure(e,0).problem,generation)
                    throw e
                } finally { PlaybackHealth.resolved((now()-started).coerceAtLeast(0)) }
            }.also { job ->
                pending[key]=job
                job.invokeOnCompletion {
                    synchronized(this@StreamSession) {
                        if(pending[key]===job) pending.remove(key)
                    }
                }
            }
        }
        val response = task.await()
        return response.withoutRejected(rejected(id))
    }
}
