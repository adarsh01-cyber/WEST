package it.vfsfitvnm.vimusic.service

import android.content.Context
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DataSpec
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
    private val transfers = Semaphore(1)
    private val jobs = mutableMapOf<String, Job>()
    private val files = MutableStateFlow<Map<String, SavedAudio>>(emptyMap())
    private val pending = MutableStateFlow<Map<String, DownloadStatus>>(emptyMap())
    val saved: StateFlow<Map<String, SavedAudio>> = files
    val status: StateFlow<Map<String, DownloadStatus>> = pending
    private lateinit var store: SongDownloadStore
    private lateinit var indexed: Job
    private lateinit var app: Context

    fun initialize(context: Context, directory: File) {
        app = context.applicationContext
        store = SongDownloadStore(directory)
        indexed = scope.launch { files.value = store.restore() }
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

    @Synchronized
    fun start(item: MediaItem) {
        val id = item.mediaId
        if (id in jobs || id in files.value || !SongDownloadStore.supports(id)) return
        update(id, DownloadStatus.Queued)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            indexed.join()
            if (id in files.value) return@launch
            try {
                transfers.withPermit { download(item) }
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
                if (pending.value[id] !is DownloadStatus.Failed) update(id, null)
            }
        }
        job.start()
    }

    @Synchronized
    fun cancel(id: String) {
        if (id !in files.value) jobs[id]?.cancel()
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

    private suspend fun download(item: MediaItem) {
        val id = item.mediaId
        val context = currentCoroutineContext()
        update(id, DownloadStatus.Running(0))
        val response = resolveAudio(id)
        response.checkPlayable(id)
        val initial = selectStream(response.streamingData?.adaptiveFormats.orEmpty(), null, null,
            System.currentTimeMillis() / 1000)
        context.ensureActive()
        val source = audioHttpFactory().createDataSource()
        try {
            val (format, length) = source.openAudio(
                DataSpec.Builder().setUri(id).setKey(id).build(), response, initial,
                allowAlternative = true
            )
            val expected = format.contentLength ?: length
            if (expected <= 0 || length >= 0 && length != expected) throw IOException("Invalid audio length")
            val audio = store.save(id, expected, read = { buffer ->
                context.ensureActive()
                source.read(buffer, 0, buffer.size)
            }, progress = { update(id, DownloadStatus.Running(it)) }, beforeCommit = {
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
            notify("Downloaded · ${item.mediaMetadata.title}")
        } finally {
            runCatching { source.close() }
        }
    }
}
