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
    private val ready = LinkedHashMap<String,Ready>()
    private val pending = mutableMapOf<Pair<String,Boolean>,Deferred<PlayerResponse>>()
    private val refused = LinkedHashMap<String,Pair<Long,Set<Int>>>()
    private val scope = CoroutineScope(SupervisorJob()+Dispatchers.IO)

    @Synchronized private fun rejected(id: String): Set<Int> =
        refused[id]?.takeIf { it.first>now() }?.second.orEmpty()

    @Synchronized fun reject(id: String, fingerprint: Int) {
        ready.remove(id)
        refused[id] = (now()+30000L) to (rejected(id)+fingerprint).toList().takeLast(8).toSet()
        if(refused.size>32) refused.remove(refused.keys.first())
    }

    @Synchronized fun clear() {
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
            ready[id]?.let { if(it.until>now()) return it.response.withoutRejected(rejected(id)) }
            ready.remove(id)
            val alternate=rejected(id).isNotEmpty()
            val key=id to alternate
            pending[key] ?: scope.async(start=CoroutineStart.LAZY) {
                lookup(id,alternate).also { it.checkPlayable(id) }
            }.also { job ->
                pending[key]=job
                job.invokeOnCompletion {
                    synchronized(this@StreamSession) {
                        if(pending[key]===job) pending.remove(key)
                    }
                }
            }
        }
        return task.await().withoutRejected(rejected(id))
    }
}
