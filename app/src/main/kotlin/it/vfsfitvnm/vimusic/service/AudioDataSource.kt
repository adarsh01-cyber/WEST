package it.vfsfitvnm.vimusic.service

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadataMutations
import it.vfsfitvnm.innertube.Innertube
import it.vfsfitvnm.innertube.models.PlayerResponse
import it.vfsfitvnm.innertube.models.PlayerResponse.StreamingData.AdaptiveFormat
import it.vfsfitvnm.innertube.models.bodies.PlayerBody
import it.vfsfitvnm.innertube.requests.InvalidPlayerResponseException
import it.vfsfitvnm.innertube.requests.player
import it.vfsfitvnm.vimusic.Database
import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.runBlocking

internal data class DirectPlayback(val mediaId: String, val changeFormat: Boolean)

/**
 * One instance per Media3 period. CacheDataSource opens the network source only for holes.
 * No signed URLs are kept across requests, including retries, seeks and Together preloads.
 */
internal class AudioDataSource(
    private val cache: Cache,
    private val http: DataSource.Factory,
    private val directPlayback: () -> DirectPlayback?,
    private val onStreamOpened: (String, AdaptiveFormat, Float?) -> Unit,
    private val resolve: (String) -> PlayerResponse = { id ->
        runBlocking { Innertube.player(PlayerBody(videoId = id)) }
            ?.getOrThrow() ?: throw InterruptedIOException()
    }
) : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    private var source: DataSource? = null
    private var selected: AudioIdentity? = null
    private var selectedId: String? = null

    override fun addTransferListener(transferListener: TransferListener) {
        listeners.add(transferListener)
        source?.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val id = dataSpec.key ?: throw IOException("Missing stream key")
        if (selectedId != id) {
            selectedId = id
            selected = null
        }
        val direct = directPlayback()?.takeIf { it.mediaId == id }
        val next = if (direct != null) {
            // The alternate representation must never read or overwrite the original spans.
            Stream(id, direct)
        } else {
            CacheDataSource.Factory()
                .setCache(cache)
                .setFlags(CacheDataSource.FLAG_BLOCK_ON_CACHE)
                .setUpstreamDataSourceFactory { Stream(id, null) }
                .createDataSource()
        }
        source = next
        listeners.forEach(next::addTransferListener)
        val cached = if (direct == null) {
            cache.getCachedLength(id, dataSpec.position, Long.MAX_VALUE - dataSpec.position)
        } else 0L
        val length = if (cached > 0) {
            offlineLength(dataSpec.position, dataSpec.length, cached,
                savedIdentity(id)?.length ?: Database.knownContentLength(id))
        } else null
        return next.open(if (length == null) dataSpec else dataSpec.subrange(0, length))
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        checkNotNull(source).read(buffer, offset, length)

    override fun getUri(): Uri? = source?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = source?.responseHeaders.orEmpty()

    override fun close() {
        val current = source
        source = null
        current?.close()
    }

    private fun savedIdentity(id: String): AudioIdentity? {
        val info = cache.getContentMetadata(id)
        val itag = info.get(ITAG, 0L).toInt()
        if (itag > 0) return AudioIdentity(itag,
            info.get(LENGTH, -1L).takeIf { it > 0 }, info.get(MODIFIED, -1L).takeIf { it >= 0 })
        val row = Database.cachedFormat(id) ?: return null
        return row.itag?.let { AudioIdentity(it, row.contentLength, row.lastModified) }
    }

    private inner class Stream(
        private val id: String,
        private val direct: DirectPlayback?,
        private val network: DataSource = http.createDataSource()
    ) : DataSource by network {
        private var original: Uri? = null

        // CacheDataSource persists reported redirects. Do not persist the signed network URL.
        override fun getUri(): Uri? = original

        override fun open(dataSpec: DataSpec): Long {
            original = dataSpec.uri
            val response = resolve(id)
            if (response.videoDetails?.videoId?.let { it != id } == true) throw VideoIdMismatchException()
            when (response.playabilityStatus?.status) {
                "OK" -> Unit
                "LOGIN_REQUIRED" -> throw LoginRequiredException()
                "UNPLAYABLE", "ERROR", "LIVE_STREAM_OFFLINE" -> throw UnplayableException()
                else -> throw InvalidPlayerResponseException()
            }
            val stored = if (direct == null && cache.getCachedSpans(id).isNotEmpty()) {
                savedIdentity(id) ?: throw IncompatibleCacheException()
            } else null
            val exclude = if (direct?.changeFormat == true) savedIdentity(id)?.itag else null
            val format = selectStream(response.streamingData?.adaptiveFormats.orEmpty(),
                selected ?: stored, exclude, System.currentTimeMillis() / 1000)
            if (stored != null && !stored.matches(format)) throw IncompatibleCacheException()
            val identity = AudioIdentity(format.itag, format.contentLength, format.lastModified)
            // Preserve the exact requested position and length. The cache owns the byte range.
            val result = network.open(dataSpec.withUri(Uri.parse(checkNotNull(format.url))))
            if (direct == null) {
                cache.applyContentMetadataMutations(id, ContentMetadataMutations()
                    .set(ITAG, identity.itag.toLong())
                    .set(LENGTH, identity.length ?: -1L)
                    .set(MODIFIED, identity.modified ?: -1L))
                if (selected == null) {
                    onStreamOpened(id, format, response.playerConfig?.audioConfig?.normalizedLoudnessDb)
                }
            }
            selected = identity
            return result
        }

        override fun close() {
            original = null
            network.close()
        }
    }

    private companion object {
        const val ITAG = "custom_west_itag"
        const val LENGTH = "custom_west_length"
        const val MODIFIED = "custom_west_modified"
    }
}
