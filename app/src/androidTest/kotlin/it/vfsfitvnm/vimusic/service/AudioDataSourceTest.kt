package it.vfsfitvnm.vimusic.service

import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.test.platform.app.InstrumentationRegistry
import it.vfsfitvnm.innertube.models.PlayerResponse
import it.vfsfitvnm.innertube.models.PlayerResponse.StreamingData.AdaptiveFormat
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Exercise the real Media3 cache and the same resolver boundary as playback without a live provider. */
class AudioDataSourceTest {
    @Test fun downloadedSongSeeksWithoutCacheOrNetwork() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(context.cacheDir, "download-test-" + System.nanoTime())
        val database = StandaloneDatabaseProvider(context)
        val cache = SimpleCache(folder.resolve("cache"), NoOpCacheEvictor(), database)
        try {
            val id = "abcdef123_-"
            val bytes = "0000ftyp123456789".toByteArray()
            val input = bytes.inputStream()
            val store = SongDownloadStore(folder.resolve("offline"))
            store.save(id, bytes.size.toLong(), { input.read(it) }, {}, {})
            val restored = store.restore()
            val source = AudioDataSource(cache, DataSource.Factory { error("Network used") },
                { null }, { _, _, _ -> error("Stream opened") }, { restored[it]?.file }) {
                error("Resolver used")
            }
            for (position in listOf(0, 8, 1)) {
                val spec = DataSpec.Builder().setKey(id).setUri(id)
                    .setPosition(position.toLong()).setLength(5L).build()
                try {
                    assertEquals(5L, source.open(spec))
                    val buffer = ByteArray(5)
                    assertEquals(5, source.read(buffer, 0, buffer.size))
                    assertArrayEquals(bytes.copyOfRange(position, position + 5), buffer)
                    assertEquals(-1, source.read(buffer, 0, buffer.size))
                } finally {
                    source.close()
                }
            }
            assertTrue(cache.keys.isEmpty())
        } finally {
            cache.release()
            database.close()
            folder.deleteRecursively()
        }
    }

    @Test fun cachedPrefixContinuesAtCorrectByteAndCompletedTrackStaysOffline() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(context.cacheDir, "stream-test-" + System.nanoTime())
        val database = StandaloneDatabaseProvider(context)
        val cache = SimpleCache(folder, NoOpCacheEvictor(), database)
        try {
            val chunk = 2 * 1024 * 1024
            val bytes = ByteArray(chunk + 13777) { (it % 223).toByte() }
            val requests = mutableListOf<DataSpec>()
            var lookups = 0
            val fakeHttp = DataSource.Factory {
                val delegate = ByteArrayDataSource(bytes)
                object : DataSource by delegate {
                    override fun open(dataSpec: DataSpec): Long {
                        requests.add(dataSpec)
                        return delegate.open(dataSpec)
                    }
                }
            }
            fun read(position: Int, length: Int) {
                val source = AudioDataSource(cache, fakeHttp, { null }, { _, _, _ -> }) { id ->
                    lookups++
                    val format = AdaptiveFormat(itag = 251, mimeType = "audio/webm",
                        contentLength = bytes.size.toLong(), url = "https://audio.invalid/$lookups")
                    PlayerResponse(PlayerResponse.PlayabilityStatus("OK"), null,
                        PlayerResponse.StreamingData(listOf(format)), PlayerResponse.VideoDetails(id))
                }
                val spec = DataSpec.Builder().setKey("test-song").setUri("test-song")
                    .setPosition(position.toLong()).setLength(length.toLong()).build()
                val buffer = ByteArray(32768)
                var cursor = position
                try {
                    source.open(spec)
                    while (true) {
                        val count = source.read(buffer, 0, buffer.size)
                        if (count < 0) break
                        assertArrayEquals(bytes.copyOfRange(cursor, cursor + count), buffer.copyOf(count))
                        cursor += count
                    }
                } finally {
                    source.close()
                }
                assertEquals(if (length < 0) bytes.size else position + length, cursor)
            }
            read(0, chunk)
            read(0, -1)
            read(0, -1)
            read(chunk + 17, 41)
            assertEquals(2, lookups)
            assertEquals(listOf(0L, chunk.toLong()), requests.map { it.position })
            assertEquals(listOf(chunk.toLong(), -1L), requests.map { it.length })
            assertEquals(listOf("https://audio.invalid/1", "https://audio.invalid/2"),
                requests.map { it.uri.toString() })
            assertNull(ContentMetadata.getRedirectedUri(cache.getContentMetadata("test-song")))
        } finally {
            cache.release()
            database.close()
            folder.deleteRecursively()
        }
    }
}
