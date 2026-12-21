package it.vfsfitvnm.vimusic.service

import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SongDownloadStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val id = "abcdef123_-"
    private val bytes = "0000ftyp1234".toByteArray() + ByteArray(150000) { it.toByte() }

    private fun save(data: ByteArray, expected: Long = data.size.toLong(), key: String = id,
                     progress: (Int) -> Unit = {}, beforeCommit: () -> Unit = {}): SavedAudio {
        val input = data.inputStream()
        return SongDownloadStore(temp.root).save(key, expected, { input.read(it) }, progress, beforeCommit)
    }

    @Test fun fullDownloadSurvivesRestartUntilRemoved() {
        val progress = mutableListOf<Int>()
        val saved = save(bytes, progress = { progress.add(it) }, beforeCommit = {
            assertTrue(temp.root.listFiles()!!.all { it.extension == "part" })
        })
        assertEquals(progress.sorted().distinct(), progress)
        assertEquals(99, progress.last())
        assertArrayEquals(bytes, saved.file.readBytes())
        assertEquals(saved, SongDownloadStore(temp.root).restore()[id])
        assertTrue(saved.file.delete())
        assertTrue(SongDownloadStore(temp.root).restore().isEmpty())
    }

    @Test fun webmSurvivesButInterruptedAndDamagedCopiesAreRemoved() {
        val saved = save(byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte()) + ByteArray(100))
        assertTrue(saved.intact())
        saved.file.writeBytes(ByteArray(6))
        File(temp.root, "interrupted.part").writeText("unfinished")
        assertTrue(SongDownloadStore(temp.root).restore().isEmpty())
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun invalidResponsesAndCancellationNeverPublishAndAllowRetry() {
        assertThrows(IOException::class.java) { save(bytes, bytes.size + 1L) }
        assertThrows(IOException::class.java) { save(bytes, bytes.size - 1L) }
        assertThrows(IOException::class.java) { save("<html>error</html>".toByteArray()) }
        assertThrows(CancellationException::class.java) { save(bytes, progress = { throw CancellationException() }) }
        assertThrows(IOException::class.java) { save(bytes, beforeCommit = { throw IOException() }) }
        assertTrue(temp.root.listFiles()!!.isEmpty())
        assertTrue(save(bytes).intact())
    }

    @Test fun rejectsUnsafeIdsBeforeWriting() {
        for (key in listOf("../outside1", "a/bcdefghij", "", "a.b.c.d.e.f")) {
            assertThrows(IllegalArgumentException::class.java) { save(bytes, key = key) }
        }
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }
}
