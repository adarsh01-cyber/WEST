package it.vfsfitvnm.vimusic.service

import java.io.EOFException
import java.io.File
import java.io.IOException

internal class InsufficientStorage : IOException()

internal data class SavedAudio(val file: File, val size: Long) {
    fun intact() = file.isFile && file.length() == size
}

internal class SongDownloadStore(private val directory: File) {
    companion object {
        private val songId = Regex("[A-Za-z0-9_-]{11}")
        fun supports(id: String) = songId.matches(id)
    }

    private fun part(id: String, identity: AudioIdentity) =
        File(directory, "$id.${identity.itag}.${identity.length}.${identity.modified}.part")

    fun offset(id: String, identity: AudioIdentity): Long {
        val total = identity.length ?: return 0L
        if (!supports(id) || identity.modified == null || identity.itag <= 0) return 0L
        return part(id, identity).length().takeIf { it in 8L until total } ?: 0L
    }

    fun discardParts(id: String) {
        if (supports(id)) directory.listFiles()?.filter {
            it.extension == "part" && it.name.startsWith("$id.")
        }?.forEach { it.delete() }
    }

    // Only complete, atomically renamed files are visible after a process restart.
    fun restore(): Map<String, SavedAudio> {
        val saved = mutableMapOf<String, SavedAudio>()
        for (file in directory.listFiles().orEmpty()) {
            if (file.extension == "part") {
                val pieces = file.name.split('.')
                if (pieces.size != 5 || !supports(pieces[0]) || file.length() < 8 ||
                    System.currentTimeMillis() - file.lastModified() > 604800000L) file.delete()
                continue
            }
            if (file.extension != "audio") continue
            val id = file.name.substringBefore('.')
            val size = file.nameWithoutExtension.substringAfter('.').toLongOrNull() ?: continue
            val audio = SavedAudio(file, size)
            if (supports(id) && size > 0 && audio.intact()) saved[id] = audio else file.delete()
        }
        return saved
    }

    fun save(
        id: String,
        size: Long,
        read: (ByteArray) -> Int,
        progress: (Int) -> Unit,
        beforeCommit: () -> Unit,
        revision: AudioIdentity? = null,
        offset: Long = 0L
    ): SavedAudio {
        require(supports(id) && size >= 8)
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw IOException("Cannot create download folder")
        if (directory.usableSpace - 16L * 1024 * 1024 < size - offset) throw InsufficientStorage()
        val stable = revision?.takeIf { it.length == size && it.modified != null && it.itag > 0 }
        val partial = stable?.let { part(id, it) } ?: File(directory, "$id.part")
        require(offset == 0L || (stable != null && offset == partial.length() && offset < size))
        val target = File(directory, "$id.$size.audio")
        try {
            java.io.FileOutputStream(partial, offset > 0).use { file ->
                val output = file.buffered(128 * 1024)
                val buffer = ByteArray(64 * 1024)
                var written = offset
                var previous = -1
                while (true) {
                    val count = try { read(buffer) } catch (e: IOException) { output.flush(); throw e }
                    if (count < 0) break
                    if (count == 0 || count > size - written) throw IOException("Invalid audio length")
                    output.write(buffer, 0, count)
                    written += count
                    val percent = (written * 100 / size).toInt().coerceAtMost(99)
                    if (percent != previous) progress(percent)
                    previous = percent
                }
                if (written != size) throw EOFException()
                output.flush()
                file.fd.sync()
            }
            // An HTTP success can still contain an HTML error instead of WebM or MP4 audio.
            val header = ByteArray(8)
            partial.inputStream().use { java.io.DataInputStream(it).readFully(header) }
            val webm = header.copyOf(4).contentEquals(byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte()))
            val mp4 = String(header, 4, 4, Charsets.US_ASCII) == "ftyp"
            if (!webm && !mp4) throw IOException("Unexpected audio container")
            beforeCommit()
            if (!partial.renameTo(target)) throw IOException("Cannot save download")
            return SavedAudio(target, size)
        } finally {
            if (stable == null || partial.length() !in 8L until size) partial.delete()
        }
    }
}
