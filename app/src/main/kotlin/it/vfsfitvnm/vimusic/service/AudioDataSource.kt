package it.vfsfitvnm.vimusic.service

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource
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
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.runBlocking

internal data class DirectPlayback(
    val mediaId: String,
    val changeFormat: Boolean,
    val rejected: Set<Int> = emptySet()
)

// Keep only short-lived fingerprints, never raw playback links in recovery state.
internal class RejectedAudio(val links: Set<Int>, val repeated: Boolean = false) :
    IOException("Audio request rejected")

internal fun Throwable.rejectedAudio(): RejectedAudio? =
    generateSequence(this) { it.cause }.take(16).filterIsInstance<RejectedAudio>().firstOrNull()

internal fun PlayerResponse.withoutRejected(links: Set<Int>): PlayerResponse {
    if (links.isEmpty()) return this
    val streams = streamingData ?: return this
    val formats = streams.adaptiveFormats ?: return this
    val remaining = formats.filterNot { it.url?.hashCode()?.let(links::contains) == true }
    if (remaining.none { it.mimeType.startsWith("audio/") && it.url != null }) {
        throw RejectedAudio(links, repeated = true)
    }
    return copy(streamingData = streams.copy(adaptiveFormats = remaining))
}

internal fun audioHttpFactory() = DefaultHttpDataSource.Factory()
        .setConnectTimeoutMs(12000)
        .setReadTimeoutMs(16000)

/** Bound a fresh playback read as in 0.5.29, without telling Media3 that the
 * first range is the entire track. The cache still sees one continuous input.
 * Explicit ranges, downloads and unknown-length streams are left alone.
 */
internal class PlaybackRanges(private val upstream: DataSource) : DataSource by upstream {
    private var request: DataSpec? = null
    private var consumed = 0L
    private var remaining = 0L
    private var rangeLeft = 0L

    fun openTrack(spec: DataSpec, size: Long?): Long {
        if (spec.length >= 0 || size == null || size <= spec.position) return upstream.open(spec)
        request = spec
        consumed = 0
        remaining = size - spec.position
        openNext(spec)
        return remaining
    }

    private fun openNext(spec: DataSpec) {
        rangeLeft = minOf(remaining, 2L * 1024 * 1024)
        upstream.open(spec.subrange(consumed, rangeLeft))
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val spec = request ?: return upstream.read(buffer, offset, length)
        if (remaining == 0L) return -1
        if (rangeLeft == 0L) {
            upstream.close()
            if (SongDownloads.offlineOnly.value) throw OfflineOnlyException()
            openNext(spec)
        }
        val count = upstream.read(buffer, offset, minOf(length.toLong(), rangeLeft).toInt())
        if (count < 0) throw java.io.EOFException("Incomplete audio range")
        consumed += count
        remaining -= count
        rangeLeft -= count
        return count
    }

    override fun close() {
        request = null
        upstream.close()
    }
}

/** Keep the resolver's request context per track, including concurrent preloads.
 * Only switch between formats offered in this playable response before reading
 * any bytes. A seek or a partial cache must keep its original byte layout.
 */
internal fun DataSource.openAudio(
    spec: DataSpec,
    response: PlayerResponse,
    initial: AdaptiveFormat,
    allowAlternative: Boolean,
    onRejected: (Int) -> Unit = {}
): Pair<AdaptiveFormat, Long> {
    val request = response.streamUserAgent?.let {
        spec.withAdditionalHeaders(mapOf("User-Agent" to it))
    } ?: spec
    fun start(format: AdaptiveFormat): Pair<AdaptiveFormat, Long> {
        val url = checkNotNull(format.url)
        try {
            val target = request.withUri(Uri.parse(url))
            val length = if (this is PlaybackRanges) openTrack(target, format.contentLength)
                else open(target)
            return format to length
        } catch (failure: HttpDataSource.InvalidResponseCodeException) {
            if (failure.responseCode == 403) onRejected(url.hashCode())
            throw failure
        }
    }
    try {
        return start(initial)
    } catch (failure: HttpDataSource.InvalidResponseCodeException) {
        if (failure.responseCode != 403 || !allowAlternative || spec.position != 0L ||
            spec.length != androidx.media3.common.C.LENGTH_UNSET.toLong() ||
            response.playabilityStatus?.status != "OK") throw failure
        val choices = response.streamingData?.adaptiveFormats.orEmpty()
            .filter { it.url != initial.url && it.itag != initial.itag }
        val other = try {
            selectStream(choices, null, null, System.currentTimeMillis() / 1000)
        } catch (_: PlayableFormatNotFoundException) {
            throw failure
        } catch (_: ExpiredStreamException) {
            throw failure
        }
        close()
        return start(other)
    }
}

internal suspend fun resolveAudio(id: String): PlayerResponse =
    Innertube.player(PlayerBody(videoId = id))?.getOrThrow() ?: throw InterruptedIOException()

internal fun PlayerResponse.checkPlayable(id: String) {
    if (videoDetails?.videoId?.let { it != id } == true) throw VideoIdMismatchException()
    when (playabilityStatus?.status) {
        "OK" -> Unit
        "LOGIN_REQUIRED" -> throw LoginRequiredException()
        "UNPLAYABLE", "ERROR", "LIVE_STREAM_OFFLINE" -> throw UnplayableException()
        else -> throw InvalidPlayerResponseException()
    }
}

/**
 * One instance per Media3 period. CacheDataSource opens the network source only for holes.
 * No signed URLs are kept across requests, including retries, seeks and Together preloads.
 */
internal class AudioDataSource(
    private val cache: Cache,
    private val http: DataSource.Factory,
    private val directPlayback: () -> DirectPlayback?,
    private val onStreamOpened: (String, AdaptiveFormat, Float?) -> Unit,
    private val downloadedFile: (String) -> File? = SongDownloads::fileFor,
    private val resolve: (String) -> PlayerResponse = { id -> runBlocking { resolveAudio(id) } }
) : DataSource {
    // A paused player may own an unwritten cache span while Moments is open.
    var waitForCache = true
    var onAudioRead: (() -> Unit)? = null
    private val listeners = mutableListOf<TransferListener>()
    private var source: DataSource? = null
    private var selected: AudioIdentity? = null
    private var local: File? = null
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
            // Pin the source for this period. A download finishing mid-stream may be a different itag.
            local = downloadedFile(id)
        }
        val direct = directPlayback()?.takeIf { it.mediaId == id && !SongDownloads.offlineOnly.value }
        if (direct == null) {
            local?.takeIf { it.isFile }?.let { file ->
                val reader = FileDataSource()
                source = reader
                listeners.forEach(reader::addTransferListener)
                return reader.open(dataSpec.withUri(Uri.fromFile(file)))
            }
        }
        val next = if (direct != null) {
            // The alternate representation must never read or overwrite the original spans.
            Stream(id, direct)
        } else {
            CacheDataSource.Factory()
                .setCache(cache)
                .setFlags(if (waitForCache) CacheDataSource.FLAG_BLOCK_ON_CACHE else 0)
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
        checkNotNull(source).read(buffer, offset, length).also { if (it > 0) onAudioRead?.invoke() }

    override fun getUri(): Uri? = source?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = source?.responseHeaders.orEmpty()

    override fun close() {
        val current = source
        source = null
        current?.close()
    }

    private fun savedIdentity(id: String): AudioIdentity? {
        cachedIdentity(cache, id)?.let { return it }
        val row = Database.cachedFormat(id) ?: return null
        return row.itag?.let { AudioIdentity(it, row.contentLength, row.lastModified) }
    }

    private inner class Stream(
        private val id: String,
        private val direct: DirectPlayback?,
        private val network: DataSource = PlaybackRanges(http.createDataSource())
    ) : DataSource by network {
        private var original: Uri? = null

        // CacheDataSource persists reported redirects. Do not persist the signed network URL.
        override fun getUri(): Uri? = original

        override fun open(dataSpec: DataSpec): Long {
            if (SongDownloads.offlineOnly.value) throw OfflineOnlyException()
            original = dataSpec.uri
            val resolved = resolve(id)
            resolved.checkPlayable(id)
            val denied = direct?.rejected.orEmpty()
            val response = resolved.withoutRejected(denied)
            val stored = if (direct == null && cache.getCachedSpans(id).isNotEmpty()) {
                savedIdentity(id) ?: throw IncompatibleCacheException()
            } else null
            val exclude = if (direct?.changeFormat == true) savedIdentity(id)?.itag else null
            val initial = selectStream(response.streamingData?.adaptiveFormats.orEmpty(),
                selected ?: stored, exclude, System.currentTimeMillis() / 1000)
            if (stored != null && !stored.matches(initial)) throw IncompatibleCacheException()
            if (SongDownloads.offlineOnly.value) throw OfflineOnlyException()
            val failures = mutableSetOf<Int>()
            val (format, result) = try {
                network.openAudio(dataSpec, response, initial,
                    allowAlternative = selected == null && stored == null && direct == null,
                    onRejected = { failures.add(it) })
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                if (e.responseCode != 403 || failures.isEmpty()) throw e
                throw RejectedAudio((denied + failures).toList().takeLast(8).toSet())
            }
            val identity = AudioIdentity(format.itag, format.contentLength, format.lastModified)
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

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (SongDownloads.offlineOnly.value) throw OfflineOnlyException()
            return network.read(buffer, offset, length)
        }

        override fun close() {
            original = null
            network.close()
        }
    }

    companion object {
        fun cachedIdentity(cache: Cache, id: String): AudioIdentity? {
            val info = cache.getContentMetadata(id)
            val itag = info.get(ITAG, 0L).toInt()
            if (itag <= 0) return null
            return AudioIdentity(itag, info.get(LENGTH, -1L).takeIf { it > 0 },
                info.get(MODIFIED, -1L).takeIf { it >= 0 })
        }

        private const val ITAG = "custom_west_itag"
        private const val LENGTH = "custom_west_length"
        private const val MODIFIED = "custom_west_modified"
    }
}
