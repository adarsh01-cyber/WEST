package it.vfsfitvnm.vimusic.service

import android.content.Context
import it.vfsfitvnm.vimusic.utils.preferences
import it.vfsfitvnm.vimusic.utils.asMediaItem
import org.json.JSONObject
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSource
import it.vfsfitvnm.innertube.models.PlayerResponse
import androidx.media3.datasource.cache.Cache
import it.vfsfitvnm.vimusic.Database
import it.vfsfitvnm.vimusic.models.Song
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal sealed class DownloadStatus {
    object Queued : DownloadStatus()
    data class Running(val percent: Int) : DownloadStatus()
    data class Failed(val message: String) : DownloadStatus()
}

internal object SongDownloads {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val transfers = Semaphore(2)
    private val jobs = mutableMapOf<String, Job>()
    private val files = MutableStateFlow<Map<String, SavedAudio>>(emptyMap())
    private val pending = MutableStateFlow<Map<String, DownloadStatus>>(emptyMap())
    val saved: StateFlow<Map<String, SavedAudio>> = files
    val status: StateFlow<Map<String, DownloadStatus>> = pending
    private lateinit var store: SongDownloadStore
    private lateinit var indexed: Job
    private lateinit var app: Context

    private val offline = MutableStateFlow(false)
    val offlineOnly: StateFlow<Boolean> = offline
    private val watched = MutableStateFlow<Set<Long>>(emptySet())
    val autoPlaylists: StateFlow<Set<Long>> = watched
    private val observers = mutableMapOf<Long, Job>()
    private val prefs get() = app.preferences

    fun initialize(context: Context, directory: File) {
        app = context.applicationContext
        store = SongDownloadStore(directory)
        offline.value = prefs.getBoolean("offlinePlaybackOnly", false)
        indexed = scope.launch { files.value = store.restore() }
        scope.launch {
            indexed.join()
            val ids = prefs.getStringSet("autoPlaylists", emptySet()).orEmpty()
            ids.mapNotNull { it.toLongOrNull() }.forEach { watch(it, true) }
            prefs.all.filterKeys { it.startsWith("transfer:") }.forEach { (key, value) ->
                val id = key.removePrefix("transfer:")
                val item = runCatching {
                    val data = JSONObject(value as String)
                    val metadata = androidx.media3.common.MediaMetadata.Builder()
                        .setTitle(data.getString("name")).setArtist(data.optString("artist"))
                        .setArtworkUri(data.optString("art").takeIf { it.isNotEmpty() }?.let { android.net.Uri.parse(it) })
                        .setExtras(android.os.Bundle().apply { putString("durationText", data.optString("duration")) })
                    MediaItem.Builder().setMediaId(id).setMediaMetadata(metadata.build()).build()
                }.getOrNull()
                if (item != null && id !in files.value) start(item)
                else prefs.edit().remove(key).apply()
            }
        }
    }

    fun setOffline(enabled: Boolean) {
        offline.value = enabled
        prefs.edit().putBoolean("offlinePlaybackOnly", enabled).apply()
    }

    @Synchronized
    fun watch(id: Long, enabled: Boolean) {
        observers.remove(id)?.cancel()
        watched.value = if (enabled) watched.value + id else watched.value - id
        prefs.edit().putStringSet("autoPlaylists", watched.value.map { it.toString() }.toSet()).apply()
        val key = "playlistMembers:$id"
        if (!enabled) {
            prefs.edit().remove(key).apply()
            return
        }
        observers[id] = scope.launch {
            indexed.join()
            Database.playlistWithSongs(id).collect { list ->
                if (list == null) {
                    watch(id, false)
                } else {
                    val previous = prefs.getStringSet(key, emptySet()).orEmpty()
                    val current = list.songs.map { it.id }.toSet()
                    list.songs.filter { it.id !in previous }.forEach {
                        ensureActive()
                        start(it.asMediaItem)
                    }
                    ensureActive()
                    prefs.edit().putStringSet(key, current).apply()
                }
            }
        }
    }

    fun cleanup(cache: Cache?, playing: String?) {
        scope.launch {
            indexed.join()
            var reclaimed = 0L
            val active = synchronized(this@SongDownloads) { jobs.keys.toSet() }
            if (cache != null) for ((id, file) in files.value) {
                if (id == playing || id in active || !file.intact()) continue
                runCatching {
                    val size = cache.getCachedSpans(id).sumOf { it.length }
                    if (size > 0) {
                        cache.removeResource(id)
                        reclaimed += size
                    }
                }
            }
            val cutoff = System.currentTimeMillis() - 86400000L
            File(app.cacheDir, "shared").listFiles()?.filter {
                it.name.startsWith("WEST-") && it.extension == "jpg" && it.lastModified() < cutoff
            }?.forEach { val bytes = it.length(); if (it.delete()) reclaimed += bytes }
            notify("Freed " + android.text.format.Formatter.formatShortFileSize(app, reclaimed))
        }
    }

    // Called only on the Media3 loader, including immediately after a cold start.
    fun fileFor(id: String): File? {
        if (!indexed.isCompleted) runBlocking { indexed.join() }
        val audio = files.value[id] ?: return null
        if (audio.intact()) return audio.file
        synchronized(this) {
            if (files.value[id] === audio) files.value = files.value - id
        }
        return null
    }

    fun offlineSongs(cache: Cache?): Flow<List<Song>> = flow {
        indexed.join()
        emitAll(Database.songsWithContentLength().combine(saved) { cached, downloads ->
            // A song downloaded directly from search has neither play time nor a cache format.
            val explicit = downloads.keys.chunked(500).flatMap { Database.downloadedSongs(it) }
            val automatic = cached.filter { row ->
                row.song.id !in downloads && row.contentLength?.let {
                    it > 0 && cache?.isCached(row.song.id, 0, it) == true
                } == true
            }.map { it.song }
            explicit + automatic
        })
    }.flowOn(Dispatchers.IO)

    fun enqueue(items: List<MediaItem>, cache: Cache?) {
        scope.launch {
            indexed.join()
            items.distinctBy { it.mediaId }.forEach { start(it, cache) }
        }
    }

    @Synchronized
    fun start(item: MediaItem, cache: Cache? = null) {
        val id = item.mediaId
        if (id in jobs || id in files.value || !SongDownloadStore.supports(id)) return
        val meta = item.mediaMetadata
        if (meta.title.isNullOrBlank()) return
        prefs.edit().putString("transfer:$id", JSONObject().apply {
            put("name", meta.title.toString())
            put("artist", meta.artist?.toString())
            put("art", meta.artworkUri?.toString())
            put("duration", meta.extras?.getString("durationText"))
        }.toString()).apply()
        update(id, DownloadStatus.Queued)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            indexed.join()
            if (id in files.value) return@launch
            try {
                offline.first { !it }
                transfers.withPermit {
                    var retries = 0
                    while (true) {
                        offline.first { !it }
                        try {
                            download(item, cache)
                            break
                        } catch (e: IOException) {
                            ensureActive()
                            if (offline.value) {
                                update(id, DownloadStatus.Queued)
                                continue
                            }
                            if (e is InsufficientStorage || e is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException ||
                                retries++ >= 2) throw e
                            delay(1000L * retries)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                val problem = playbackFailure(error, 0).problem
                val message = when {
                    error is InsufficientStorage -> "Free up storage and try again."
                    problem == PlaybackProblem.OTHER -> "Check your connection and storage, then retry."
                    else -> problem.description
                }
                update(id, DownloadStatus.Failed(message))
                notify("Download failed. $message")
            }
        }
        jobs[id] = job
        job.invokeOnCompletion {
            synchronized(this) {
                jobs.remove(id)
                prefs.edit().remove("transfer:$id").apply()
                if (pending.value[id] !is DownloadStatus.Failed) update(id, null)
            }
        }
        job.start()
    }

    @Synchronized
    fun cancel(id: String) {
        if (id !in files.value) {
            jobs[id]?.cancel()
            prefs.edit().remove("transfer:$id").apply()
        }
    }

    fun remove(id: String) {
        val audio = files.value[id] ?: return
        scope.launch {
            synchronized(this@SongDownloads) {
                if (files.value[id] !== audio) return@launch
                if (audio.file.delete() || !audio.file.exists()) files.value = files.value - id
                else notify("Could not remove download.")
            }
        }
    }

    @Synchronized
    private fun update(id: String, state: DownloadStatus?) {
        pending.value = if (state == null) pending.value - id else pending.value + (id to state)
    }

    private fun notify(message: String) {
        scope.launch(Dispatchers.Main) { Toast.makeText(app, message, Toast.LENGTH_SHORT).show() }
    }

    private suspend fun download(item: MediaItem, cache: Cache?) {
        val id = item.mediaId
        val context = currentCoroutineContext()
        update(id, DownloadStatus.Running(0))
        val http = audioHttpFactory()
        val checked = DataSource.Factory { PlaybackRanges(http.createDataSource()) }
        val audio = saveDownload(id, cache, store, checked, ::resolveAudio,
            progress = { update(id, DownloadStatus.Running(it)) },
            beforeCommit = {
                context.ensureActive()
                Database.insert(item)
                context.ensureActive()
            })
        synchronized(this) {
            if (!context.isActive) {
                audio.file.delete()
                return
            }
            files.value = files.value + (id to audio)
        }
        store.discardParts(id)
        notify("Downloaded · ${item.mediaMetadata.title}")
    }
}

// The playback cache can be released by the service or evicted while a job is queued.
private class InvalidResumeRange : IOException()
private data class CachedPrefix(val identity: AudioIdentity, val count: Long)

private fun cachedPrefix(cache: Cache, id: String): CachedPrefix? {
    val identity = AudioDataSource.cachedIdentity(cache, id) ?: return null
    val size = identity.length ?: return null
    if (size < 8) return null
    val count = cache.getCachedLength(id, 0, size)
    return if (count >= 8) CachedPrefix(identity, count) else null
}

internal suspend fun saveDownload(
    id: String, cache: Cache?, store: SongDownloadStore, http: DataSource.Factory,
    resolve: suspend (String) -> PlayerResponse, progress: (Int) -> Unit, beforeCommit: () -> Unit
): SavedAudio {
    val context = currentCoroutineContext()
    val spec = DataSpec.Builder().setUri(id).setKey(id).build()
    val prefix = try {
        cache?.let { cachedPrefix(it, id) }
    } catch (_: IllegalStateException) {
        context.ensureActive()
        null
    }
    var resolved: PlayerResponse? = null
    suspend fun response(): PlayerResponse = resolved ?: resolve(id).also {
        it.checkPlayable(id)
        resolved = it
    }

    if (cache != null && prefix != null) {
        val total = checkNotNull(prefix.identity.length)
        // Partial files need a matching revision, exact size and format before splicing.
        val complete = prefix.count == total
        val match = if (complete || prefix.identity.modified == null) null else {
            val formats = response().streamingData?.adaptiveFormats.orEmpty()
            try {
                selectStream(formats, prefix.identity, null, System.currentTimeMillis() / 1000)
            } catch (_: IncompatibleCacheException) {
                null
            } catch (_: ExpiredStreamException) {
                null
            } catch (_: PlayableFormatNotFoundException) {
                null
            }
        }
        if (complete || (match != null && store.offset(id, prefix.identity) <= prefix.count)) {
            val reader = CacheDataSource.Factory().setCache(cache)
                .setCacheWriteDataSinkFactory(null).createDataSource()
            var tail: DataSource? = null
            var committing = false
            try {
                reader.open(spec.subrange(0, prefix.count))
                var remaining = prefix.count
                if (match != null) {
                    val source = http.createDataSource()
                    tail = source
                    val (_, length) = source.openAudio(spec.subrange(prefix.count),
                        response(), match, allowAlternative = false)
                    if (length >= 0 && length != total - prefix.count) throw IOException("Invalid range")
                }
                return store.save(id, total, read = { buffer ->
                    context.ensureActive()
                    if (remaining > 0) {
                        val count = reader.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                        if (count <= 0) throw IOException("Incomplete cached prefix")
                        remaining -= count
                        count
                    } else if (SongDownloads.offlineOnly.value) throw IOException("Paused offline")
                    else tail?.read(buffer, 0, buffer.size) ?: -1
                }, progress = progress, beforeCommit = {
                    if (AudioDataSource.cachedIdentity(cache, id) != prefix.identity) throw IOException("Cache changed")
                    committing = true
                    beforeCommit()
                }, revision = if (complete) null else prefix.identity)
            } catch (e: Exception) {
                context.ensureActive()
                if (SongDownloads.offlineOnly.value) throw IOException("Paused offline")
                if (committing || e is InsufficientStorage || e is CancellationException ||
                    (e !is IOException && e !is IllegalStateException)) throw e
                // A stale cache entry or unsupported range must not leave a partial download.
            } finally {
                runCatching { reader.close() }
                runCatching { tail?.close() }
            }
        }
    }
    context.ensureActive()
    if (SongDownloads.offlineOnly.value) throw IOException("Paused offline")
    val info = response()
    val initial = selectStream(info.streamingData?.adaptiveFormats.orEmpty(), null, null,
        System.currentTimeMillis() / 1000)
    val identity = AudioIdentity(initial.itag, initial.contentLength, initial.lastModified)
    val offset = store.offset(id, identity)
    if (offset > 0) {
        val resume = http.createDataSource()
        try {
            context.ensureActive()
            val total = checkNotNull(identity.length)
            val (_, length) = resume.openAudio(spec.subrange(offset), info, initial, false)
            if (length >= 0 && length != total - offset) throw InvalidResumeRange()
            return store.save(id, total, read = { buffer ->
                context.ensureActive()
                if (SongDownloads.offlineOnly.value) throw IOException("Paused offline")
                resume.read(buffer, 0, buffer.size)
            }, progress = progress, beforeCommit = beforeCommit, revision = identity, offset = offset)
        } catch (_: InvalidResumeRange) {
            // Retry from byte zero if the server no longer honors the requested range.
        } catch (e: androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
            if (e.responseCode != 416 && e.responseCode != 403) throw e
        } finally {
            runCatching { resume.close() }
        }
    }
    val source = http.createDataSource()
    try {
        context.ensureActive()
        val (format, length) = source.openAudio(spec, info, initial, allowAlternative = true)
        val expected = format.contentLength ?: length
        if (expected <= 0 || length >= 0 && length != expected) throw IOException("Invalid audio length")
        return store.save(id, expected, read = { buffer ->
            context.ensureActive()
            if (SongDownloads.offlineOnly.value) throw IOException("Paused offline")
            source.read(buffer, 0, buffer.size)
        }, progress = progress, beforeCommit = beforeCommit,
            revision = AudioIdentity(format.itag, format.contentLength, format.lastModified))
    } finally {
        runCatching { source.close() }
    }
}
