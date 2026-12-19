package it.vfsfitvnm.vimusic

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import it.vfsfitvnm.vimusic.models.Song
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Exercise the real Room save path using an isolated database, not the user's library. */
class QueuePlaylistTest {
    private lateinit var room: DatabaseInitializer
    private val db get() = room.database

    @Before fun openDatabase() {
        room = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            DatabaseInitializer::class.java
        ).build()
    }

    @After fun closeDatabase() {
        room.close()
    }

    private fun item(id: String, title: String? = id): MediaItem =
        MediaItem.Builder().setMediaId(id).setMediaMetadata(
            MediaMetadata.Builder().setTitle(title).setArtist("Artist").build()
        ).build()

    @Test fun all17SongsSaveInQueueOrderWithoutChangingExistingSongs() = runBlocking {
        val ids = (17 downTo 1).map { "track-$it" }
        val existing = Song(ids.first(), "Original title", "Original artist", "3:00", null,
            likedAt = 42L, totalPlayTimeMs = 90_000L)
        db.insert(existing)
        val queue = ids.map { item(it) }

        val playlistId = db.saveQueueAsPlaylist("  Evening music  ", queue)
        val saved = db.playlistWithSongs(playlistId).first()!!
        assertEquals("Evening music", saved.playlist.name)
        assertEquals(ids, saved.songs.map { it.id })
        assertEquals(existing, db.song(existing.id).first())
        assertEquals(17, db.playlistPreviewsByDateAddedAsc().first().single().songCount)
        assertEquals(ids, queue.map { it.mediaId })
    }

    @Test fun repeatedSongsKeepFirstPositionAndMissingTitleIsSafe() = runBlocking {
        val playlistId = db.saveQueueAsPlaylist("Queue", listOf(item("b"), item("a", null), item("b"), item("c")))
        val saved = db.playlistWithSongs(playlistId).first()!!
        assertEquals(listOf("b", "a", "c"), saved.songs.map { it.id })
        assertEquals("a", db.song("a").first()!!.title)

        val second = db.saveQueueAsPlaylist("Queue", listOf(item("c")))
        assertNotEquals(playlistId, second)
        assertEquals(listOf("b", "a", "c"), db.playlistWithSongs(playlistId).first()!!.songs.map { it.id })
        assertEquals(listOf("c"), db.playlistWithSongs(second).first()!!.songs.map { it.id })
    }

    @Test fun invalidNameOrEmptyQueueCannotCreatePlaylist() = runBlocking {
        for ((name, queue) in listOf(
            "  " to listOf(item("a")),
            "Queue" to emptyList(),
            "Queue" to listOf(item(""))
        )) {
            try {
                db.saveQueueAsPlaylist(name, queue)
                fail("Invalid queue should be rejected")
            } catch (_: IllegalArgumentException) {
                // Expected.
            }
        }
        assertTrue(db.playlistPreviewsByDateAddedAsc().first().isEmpty())
        assertNull(db.song("a").first())
    }

    @Test fun failedMembershipRollsBackEntirePlaylistAndNewSongs() = runBlocking {
        room.openHelper.writableDatabase.execSQL(
            """CREATE TRIGGER fail_queue_save BEFORE INSERT ON SongPlaylistMap
                WHEN NEW.position = 1 BEGIN SELECT RAISE(ABORT, 'test failure'); END"""
        )
        try {
            db.saveQueueAsPlaylist("Queue", listOf(item("a"), item("b")))
            fail("The second membership must fail")
        } catch (_: android.database.SQLException) {
            // Expected.
        }
        assertTrue(db.playlistPreviewsByDateAddedAsc().first().isEmpty())
        assertNull(db.song("a").first())
        assertNull(db.song("b").first())
    }
}
