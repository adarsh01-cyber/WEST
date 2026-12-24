package it.vfsfitvnm.vimusic.service

import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.test.platform.app.InstrumentationRegistry
import it.vfsfitvnm.innertube.models.PlayerResponse
import it.vfsfitvnm.innertube.models.PlayerResponse.StreamingData.AdaptiveFormat
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.*

/** Exercise the real Media3 cache and the same resolver boundary as playback without a live provider. */
class AudioDataSourceTest {
    @Test fun compareLegacyAndV6RequestShapesForThirtyTracks() {
        val chunk = 2 * 1024 * 1024
        val bytes = ByteArray(chunk * 2 + 777) { (it * 31).toByte() }
        val buffer = ByteArray(65536)
        for (i in 0 until 30) {
            val size = when (i % 5) {
                0 -> 170001 + i
                1 -> chunk
                2 -> chunk + 1
                3 -> chunk + 100000 + i
                else -> bytes.size
            }
            val offset = if (i < 15) 0 else 3701
            val spec = DataSpec.Builder().setUri("https://audio.invalid/$i")
                .setPosition(offset.toLong()).setKey("track-$i").build()
            val http = ByteArrayDataSource(bytes)
            val requests = mutableListOf<DataSpec>()
            val source = PlaybackRanges(object : DataSource by http {
                override fun open(dataSpec: DataSpec): Long {
                    requests.add(dataSpec)
                    return http.open(dataSpec)
                }
            })
            try {
                assertEquals(-1L, spec.length)
                assertEquals((size - offset).toLong(), source.openTrack(spec, size.toLong()))
                var cursor = offset
                while (true) {
                    val n = source.read(buffer, 0, buffer.size)
                    if (n < 0) break
                    assertTrue(n > 0)
                    assertArrayEquals(bytes.copyOfRange(cursor, cursor + n), buffer.copyOf(n))
                    cursor += n
                }
                assertEquals(size, cursor)
                var start = offset.toLong()
                for (part in requests) {
                    assertEquals(start, part.position)
                    assertEquals(minOf(size - start, chunk.toLong()), part.length)
                    assertEquals(spec.key, part.key)
                    start += part.length
                }
                assertEquals(size.toLong(), start)
            } finally { source.close() }
        }
    }

    @Test fun shortResponseCannotBeCommittedAsACompleteTrack() {
        val source = PlaybackRanges(ByteArrayDataSource(ByteArray(20)))
        val spec = DataSpec.Builder().setUri("https://audio.invalid/test").build()
        try {
            source.openTrack(spec, 100)
            val bytes = ByteArray(64)
            assertEquals(20, source.read(bytes, 0, bytes.size))
            source.read(bytes, 0, bytes.size)
            fail("A short response cannot signal normal completion")
        } catch (_: java.io.EOFException) {
            // The caller can retry without publishing a truncated cache entry.
        } finally { source.close() }
    }

    @Test fun retrySkipsBothRejectedUrlsAndStopsIfProviderRepeatsThem() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "retry-" + System.nanoTime())
        val db = StandaloneDatabaseProvider(context)
        val cache = SimpleCache(root, NoOpCacheEvictor(), db)
        val id = "abcdef123_-"
        val attempted = mutableListOf<String>()
        val http = DataSource.Factory {
            val data = ByteArrayDataSource(byteArrayOf(17, 19))
            object : DataSource by data {
                override fun open(dataSpec: DataSpec): Long {
                    val url = dataSpec.uri.toString()
                    attempted.add(url)
                    if (!url.endsWith("fresh")) throw HttpDataSource.InvalidResponseCodeException(
                        403, "Forbidden", null, emptyMap(), dataSpec, ByteArray(0))
                    return data.open(dataSpec)
                }
            }
        }
        val first = AdaptiveFormat(itag = 251, mimeType = "audio/webm", url = "https://audio.invalid/one")
        val second = first.copy(itag = 140, mimeType = "audio/mp4", url = "https://audio.invalid/two")
        val fresh = first.copy(url = "https://audio.invalid/fresh")
        var next: DirectPlayback? = null
        var formats = listOf(first, second)
        fun open() {
            val source = AudioDataSource(cache, http, { next }, { _, _, _ -> }, { null }) {
                PlayerResponse(PlayerResponse.PlayabilityStatus("OK"), null,
                    PlayerResponse.StreamingData(formats), PlayerResponse.VideoDetails(id))
            }
            try {
                source.open(DataSpec.Builder().setKey(id).setUri(id).build())
                val bytes = ByteArray(2)
                assertEquals(2, source.read(bytes, 0, 2))
                assertArrayEquals(byteArrayOf(17, 19), bytes)
            } finally { source.close() }
        }
        try {
            val error = runCatching { open() }.exceptionOrNull() ?: error("Expected rejection")
            val failure = checkNotNull(error.rejectedAudio())
            assertEquals(2, failure.links.size)
            assertEquals(PlaybackProblem.LINK, playbackFailure(error, 0).problem)
            next = DirectPlayback(id, false, failure.links)
            val repeated = runCatching { open() }.exceptionOrNull() ?: error("Expected unchanged links")
            assertEquals(PlaybackProblem.REPEATED_LINK, playbackFailure(repeated, 0).problem)
            assertEquals(2, attempted.size)
            formats = listOf(fresh, first, second)
            open()
            assertEquals(3, attempted.size)
            assertEquals(fresh.url, attempted.last())
            assertTrue(cache.getCachedSpans(id).isEmpty())
        } finally {
            cache.release()
            db.close()
            root.deleteRecursively()
        }
    }

    @Test fun resumeDownloadsOnlyTheRemainingRange() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "resume-" + System.nanoTime())
        try {
            val bytes = "0000ftyp".toByteArray() + ByteArray(262144) { it.toByte() }
            val id = "abcdef123_-"
            val track = AdaptiveFormat(itag = 140, mimeType = "audio/mp4",
                contentLength = bytes.size.toLong(), lastModified = 91L, url = "https://audio.invalid/test")
            val response = PlayerResponse(PlayerResponse.PlayabilityStatus("OK"), null,
                PlayerResponse.StreamingData(listOf(track)), PlayerResponse.VideoDetails(id))
            val offsets = mutableListOf<Long>()
            val http = DataSource.Factory {
                val delegate = ByteArrayDataSource(bytes)
                object : DataSource by delegate {
                    var reads = 0
                    override fun open(dataSpec: DataSpec): Long {
                        offsets.add(dataSpec.position)
                        return delegate.open(dataSpec)
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        if (offsets.size == 1 && reads++ == 1) throw java.io.IOException("Interrupted")
                        return delegate.read(buffer, offset, length)
                    }
                }
            }
            fun runSave() = kotlinx.coroutines.runBlocking {
                saveDownload(id, null, SongDownloadStore(root), http, { response }, {}, {})
            }
            try {
                runSave()
                fail("First read must fail")
            } catch (_: java.io.IOException) { }
            val saved = runSave()
            assertEquals(listOf(0L, 65536L), offsets)
            assertArrayEquals(bytes, saved.file.readBytes())
        } finally { root.deleteRecursively() }
    }

    @Test fun offlineModeStopsBeforeNetworkResolution() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "offline-mode-" + System.nanoTime())
        val database = StandaloneDatabaseProvider(context)
        val cache = SimpleCache(root, NoOpCacheEvictor(), database)
        val old = SongDownloads.offlineOnly.value
        val source = AudioDataSource(cache, DataSource.Factory { ByteArrayDataSource(byteArrayOf(1)) },
            { null }, { _, _, _ -> }, { null }) { error("Resolver used while offline") }
        try {
            SongDownloads.setOffline(true)
            source.open(DataSpec.Builder().setUri("fixture").setKey("fixture").build())
            fail("Uncached audio started while offline")
        } catch (_: OfflineOnlyException) {
            // Expected before resolution.
        } finally {
            SongDownloads.setOffline(old)
            source.close()
            cache.release()
            database.close()
            root.deleteRecursively()
        }
    }

    @Test fun offlineSaveReusesVerifiedBytesAndRejectsStaleRevisions() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "save-test-" + System.nanoTime())
        val database = StandaloneDatabaseProvider(context)
        val cache = SimpleCache(root.resolve("cache"), NoOpCacheEvictor(), database)
        try {
            val id = "abcdef123_-"
            val bytes = "0000ftyp".toByteArray() + ByteArray(1024 * 1024 - 8) { it.toByte() }
            val prefix = 768 * 1024
            var revision = 7L
            var networkBytes = 0
            var lookups = 0
            fun lookup(key: String): PlayerResponse {
                lookups++
                val format = AdaptiveFormat(itag = 140, mimeType = "audio/mp4",
                    contentLength = bytes.size.toLong(), lastModified = revision,
                    url = "https://audio.invalid/file")
                return PlayerResponse(PlayerResponse.PlayabilityStatus("OK"), null,
                    PlayerResponse.StreamingData(listOf(format)), PlayerResponse.VideoDetails(key))
            }
            val http = DataSource.Factory {
                val delegate = ByteArrayDataSource(bytes)
                object : DataSource by delegate {
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        val count = delegate.read(buffer, offset, length)
                        if (count > 0) networkBytes += count
                        return count
                    }
                }
            }
            fun fill(length: Int) {
                val source = AudioDataSource(cache, http, { null }, { _, _, _ -> }, { null }, ::lookup)
                val buffer = ByteArray(32768)
                try {
                    source.open(DataSpec.Builder().setKey(id).setUri(id).setLength(length.toLong()).build())
                    while (source.read(buffer, 0, buffer.size) > 0) Unit
                } finally {
                    source.close()
                }
            }
            fun verify(expectedBytes: Int, expectedLookups: Int) {
                networkBytes = 0
                lookups = 0
                val saved = kotlinx.coroutines.runBlocking {
                    saveDownload(id, cache, SongDownloadStore(root.resolve("offline")), http,
                        { lookup(it) }, {}, {})
                }
                assertArrayEquals(bytes, saved.file.readBytes())
                assertEquals(expectedBytes, networkBytes)
                assertEquals(expectedLookups, lookups)
                assertTrue(saved.file.delete())
            }
            fill(prefix)
            verify(bytes.size - prefix, 1)
            revision++
            verify(bytes.size, 1)
            revision--
            fill(bytes.size)
            verify(0, 0)
        } finally {
            cache.release()
            database.close()
            root.deleteRecursively()
        }
    }

    @Test fun rejectedInitialStreamUsesOneOfferedAlternativeAndPreservesContext() {
        val first = AdaptiveFormat(itag = 251, mimeType = "audio/webm", url = "https://audio.invalid/a")
        val second = AdaptiveFormat(itag = 140, mimeType = "audio/mp4", url = "https://audio.invalid/b")
        val response = PlayerResponse(PlayerResponse.PlayabilityStatus("OK"), null,
            PlayerResponse.StreamingData(listOf(first, second)), PlayerResponse.VideoDetails("id"),
            streamUserAgent = "WEST-Test")
        val attempts = mutableListOf<DataSpec>()
        val bytes = ByteArrayDataSource(byteArrayOf(42, 43))
        var rejectAll = false
        val network = object : DataSource by bytes {
            override fun open(dataSpec: DataSpec): Long {
                attempts.add(dataSpec)
                if (rejectAll || dataSpec.uri.toString() == first.url) {
                    throw HttpDataSource.InvalidResponseCodeException(
                        403, "Forbidden", null, emptyMap(), dataSpec, ByteArray(0))
                }
                return bytes.open(dataSpec)
            }
        }
        val spec = DataSpec.Builder().setKey("id").setUri("id")
            .setHttpRequestHeaders(mapOf("Accept" to "audio/*")).build()
        try {
            val (used, length) = network.openAudio(spec, response, first, true)
            assertEquals(second, used)
            assertEquals(2L, length)
            val result = ByteArray(2)
            assertEquals(2, network.read(result, 0, 2))
            assertArrayEquals(byteArrayOf(42, 43), result)
            assertEquals(listOf(first.url, second.url), attempts.map { it.uri.toString() })
            assertTrue(attempts.all { it.httpRequestHeaders["User-Agent"] == "WEST-Test" &&
                it.httpRequestHeaders["Accept"] == "audio/*" && it.key == "id" })
        } finally {
            network.close()
        }
        rejectAll = true
        fun rejected(request: DataSpec, allow: Boolean, expected: Int) {
            attempts.clear()
            try {
                network.openAudio(request, response, first, allow)
                fail("Expected HTTP 403")
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                assertEquals(403, e.responseCode)
                assertEquals(expected, attempts.size)
            } finally {
                network.close()
            }
        }
        rejected(spec, true, 2)
        rejected(spec, false, 1)
        rejected(spec.subrange(1), true, 1)
        rejected(spec.subrange(0, 1), true, 1)
    }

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
            assertEquals(listOf(chunk.toLong(), bytes.size.toLong() - chunk), requests.map { it.length })
            assertEquals(listOf("https://audio.invalid/1", "https://audio.invalid/2"),
                requests.map { it.uri.toString() })
            assertNull(ContentMetadata.getRedirectedUri(cache.getContentMetadata("test-song")))
        } finally {
            cache.release()
            database.close()
            folder.deleteRecursively()
        }
    }

    @Test fun resolverSharesWorkAndEvictsRefusedMedia() = runBlocking {
        val calls=java.util.concurrent.atomic.AtomicInteger()
        val gate=CompletableDeferred<Unit>()
        var time=0L
        val id="session-1"
        val normal=AdaptiveFormat(itag=251,mimeType="audio/webm",url="https://audio.invalid/normal")
        val fresh=normal.copy(url="https://audio.invalid/fresh")
        val session=StreamSession({time}) { key, refresh ->
            calls.incrementAndGet()
            gate.await()
            PlayerResponse(PlayerResponse.PlayabilityStatus("OK"),null,
                PlayerResponse.StreamingData(if(refresh) listOf(normal,fresh) else listOf(normal)),
                PlayerResponse.VideoDetails(key))
        }
        val requests=List(10) { async(start=CoroutineStart.UNDISPATCHED) { session.resolve(id) } }
        requests.first().cancel()
        gate.complete(Unit)
        val response=requests.drop(1).awaitAll().first()
        assertEquals(1,calls.get())
        session.resolve(id)
        assertEquals(2,calls.get()) // unverified responses are not retained
        session.verified(id,response,normal)
        session.resolve(id)
        assertEquals(2,calls.get())
        session.reject(id,checkNotNull(normal.url).hashCode())
        val alternative=session.resolve(id)
        assertEquals(listOf(fresh),alternative.streamingData?.adaptiveFormats)
        assertEquals(3,calls.get())
        session.verified(id,alternative,fresh)
        time=31000L
        session.resolve(id)
        assertEquals(4,calls.get())
    }

    @Test fun clientRangeValidationReplaysEveryByte() {
        val total=1048576+901
        val bytes=ByteArray(total) { (it%219).toByte() }
        val id="session-2"
        val url="https://sample.googlevideo.com/audio?c=ANDROID_VR"
        assertEquals(1048576L,mediaRangeBytes(url.replace("ANDROID_VR","VISIONOS")))
        assertEquals(2097152L,mediaRangeBytes("https://notgooglevideo.com/audio?c=ANDROID_VR"))
        val fmt=AdaptiveFormat(itag=251,mimeType="audio/webm",url=url,contentLength=total.toLong())
        val response=PlayerResponse(PlayerResponse.PlayabilityStatus("OK"),null,
            PlayerResponse.StreamingData(listOf(fmt)),PlayerResponse.VideoDetails(id))
        val base=ByteArrayDataSource(bytes)
        val ranges=mutableListOf<Long>()
        val network=PlaybackRanges(object:DataSource by base {
            override fun open(dataSpec: DataSpec): Long {
                ranges.add(dataSpec.length)
                return base.open(dataSpec)
            }
        })
        try {
            val spec=DataSpec.Builder().setKey(id).setUri(id).build()
            assertEquals(total.toLong(),network.openAudio(spec,response,fmt,true).second)
            val out=java.io.ByteArrayOutputStream()
            val block=ByteArray(4100)
            while(true) {
                val n=network.read(block,3,4093)
                if(n<0) break
                out.write(block,3,n)
            }
            assertArrayEquals(bytes,out.toByteArray())
            assertEquals(listOf(524288L,524288L,901L),ranges)
        } finally { network.close() }
    }

    @Test fun mediaValidationRejectsHtmlBeforeSelectingAnAlternative() {
        val id="session-3"
        val bad=AdaptiveFormat(itag=251,mimeType="audio/webm",url="https://audio.invalid/bad")
        val good=bad.copy(itag=140,mimeType="audio/mp4",url="https://audio.invalid/good")
        val response=PlayerResponse(PlayerResponse.PlayabilityStatus("OK"),null,
            PlayerResponse.StreamingData(listOf(bad,good)),PlayerResponse.VideoDetails(id))
        val base=ByteArrayDataSource(byteArrayOf(51,52))
        var wrong=true
        val network=PlaybackRanges(object:DataSource by base {
            override fun open(dataSpec: DataSpec): Long {
                wrong=dataSpec.uri.toString()==bad.url
                return base.open(dataSpec)
            }
            override fun getResponseHeaders()=mapOf("Content-Type" to listOf(if(wrong) "text/html" else "audio/mp4"))
        })
        try {
            val spec=DataSpec.Builder().setKey(id).setUri(id).build()
            assertEquals(good,network.openAudio(spec,response,bad,true).first)
            val out=ByteArray(2)
            assertEquals(2,network.read(out,0,2))
            assertArrayEquals(byteArrayOf(51,52),out)
        } finally { network.close() }
    }

    @Test fun guestSessionStartsEmptyAndExpiresWithoutReusingPreviousIdentity() {
        var time = 0L
        val session = it.vfsfitvnm.innertube.GuestSession { time }
        assertNull(session.current())
        session.accept(null,"invalid\nheader")
        assertNull(session.current())
        session.accept(null,"alpha")
        session.accept(null,"late")
        assertEquals("alpha",session.current())
        session.accept("alpha","beta")
        session.discard("alpha")
        assertEquals("beta",session.current())
        time = 30*60_000L
        assertNull(session.current())
        session.accept(null,"new")
        session.discard("new")
        assertNull(session.current())
    }

    @Test fun accessDecisionsAndTransportFailuresRemainDistinct() {
        val reasons = mapOf(
            "Sign in to confirm your age" to PlaybackProblem.AGE,
            "This is a private video" to PlaybackProblem.PRIVATE_TRACK,
            "Not available in your country" to PlaybackProblem.REGION,
            "Sign in to confirm you're not a bot" to PlaybackProblem.VERIFICATION,
            "Requires Premium" to PlaybackProblem.SUBSCRIPTION,
            "opaque-user-secret" to PlaybackProblem.SIGN_IN
        )
        for ((reason,expected) in reasons) {
            val response = PlayerResponse(PlayerResponse.PlayabilityStatus("LOGIN_REQUIRED",reason), null,null,null)
            val failure = playbackFailure(checkNotNull(runCatching { response.checkPlayable("hidden-id") }.exceptionOrNull()),0)
            assertEquals(expected,failure.problem)
            assertNull(PlaybackRecovery().next(expected))
            assertFalse(failure.report(0).contains("opaque-user-secret"))
            assertFalse(failure.report(0).contains("hidden-id"))
        }
        assertEquals(PlaybackProblem.LINK,httpFailure(403,true).problem)
        assertEquals(PlaybackProblem.RESTRICTED,httpFailure(403,false).problem)
        assertNull(classifyDecision("OK","private video"))
    }

    @Test fun refusalCooldownIsPerTrackAndManualRetryRechecks() = runBlocking {
        var time=0L
        var calls=0
        val session=StreamSession({time}) { _,_ ->
            calls++
            PlayerResponse(PlayerResponse.PlayabilityStatus("LOGIN_REQUIRED"),null,null,null)
        }
        suspend fun reject(id: String) {
            val error=checkNotNull(runCatching { session.resolve(id) }.exceptionOrNull())
            assertEquals(PlaybackProblem.SIGN_IN,playbackFailure(error,0).problem)
        }
        reject("a")
        reject("a")
        assertEquals(1,calls)
        reject("b")
        assertEquals(2,calls)
        session.manualRetry("a")
        reject("a")
        assertEquals(3,calls)
        time=31000
        reject("a")
        assertEquals(4,calls)
        session.clear()
        reject("a")
        assertEquals(5,calls)
    }

    @Test fun serviceThrottleHasABoundedCooldownAndTimeoutIsNotCached() = runBlocking {
        var time=0L
        var calls=0
        val session=StreamSession({time}) { _,_ ->
            calls++
            if(calls==1) throw it.vfsfitvnm.innertube.requests.PlayerHttpException(429)
            throw java.net.SocketTimeoutException()
        }
        suspend fun problem(id:String)=playbackFailure(
            checkNotNull(runCatching { session.resolve(id) }.exceptionOrNull()),0).problem
        assertEquals(PlaybackProblem.THROTTLED,problem("a"))
        session.manualRetry("b")
        assertEquals(PlaybackProblem.THROTTLED,problem("b"))
        assertEquals(1,calls)
        time=31000
        assertEquals(PlaybackProblem.TIMEOUT,problem("b"))
        assertEquals(PlaybackProblem.TIMEOUT,problem("b"))
        assertEquals(3,calls)
    }

    @Test fun queueMetadataSurvivesMedia3UpgradeWithoutPersistingStreamUrls() {
        val converter = it.vfsfitvnm.vimusic.Converters
        val item = androidx.media3.common.MediaItem.Builder()
            .setMediaId("fixture-song")
            .setUri("https://audio.invalid/private-stream")
            .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder().setTitle("Queue fixture").build())
            .build()
        val encoded = checkNotNull(converter.mediaItemToByteArray(item))
        val restored = checkNotNull(converter.mediaItemFromByteArray(encoded))
        assertEquals(item.mediaId,restored.mediaId)
        assertEquals("Queue fixture",restored.mediaMetadata.title.toString())
        assertNull(restored.localConfiguration)
        assertNull(converter.mediaItemFromByteArray(null))
    }
}
