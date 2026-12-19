package it.vfsfitvnm.vimusic.service

import it.vfsfitvnm.innertube.models.PlayerResponse.StreamingData.AdaptiveFormat
import it.vfsfitvnm.vimusic.audio.PlannedAudioQuality
import it.vfsfitvnm.vimusic.audio.plannedAudioFormat
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class AudioIdentity(val itag: Int, val length: Long?, val modified: Long?) {
    fun matches(format: AdaptiveFormat): Boolean =
        itag == format.itag && (length == null || length == format.contentLength) &&
            (modified == null || modified == format.lastModified)
}

/** Network reads must not change byte representation partway through an item. */
internal fun selectStream(
    formats: List<AdaptiveFormat>,
    pinned: AudioIdentity?,
    excludeItag: Int?,
    nowSeconds: Long
): AdaptiveFormat {
    val compatible = formats.filter {
        it.itag != excludeItag && it.itag > 0 &&
            (it.mimeType.startsWith("audio/webm", true) || it.mimeType.startsWith("audio/mp4", true)) &&
            (pinned == null || pinned.matches(it))
    }
    if (pinned != null && compatible.isEmpty()) throw IncompatibleCacheException()
    var expired = false
    val fresh = compatible.filter { format ->
        val url = format.url?.toHttpUrlOrNull() ?: return@filter false
        if (!url.isHttps) return@filter false
        val expiry = url.queryParameter("expire")?.toLongOrNull()
        val valid = expiry == null || expiry > nowSeconds + 5
        if (!valid) expired = true
        valid
    }
    // Prefer a different container on decoder failure, then another bitrate.
    val failedFamily = formats.firstOrNull { it.itag == excludeItag }?.mimeType?.substringBefore(';')
    val other = fresh.filter { it.mimeType.substringBefore(';') != failedFamily }
    val choices = other.ifEmpty { fresh }
    return choices.lastOrNull { it.itag == 251 || it.itag == 140 }
        ?: plannedAudioFormat(choices, PlannedAudioQuality.High)
        ?: if (expired) throw ExpiredStreamException() else throw PlayableFormatNotFoundException()
}

// Legacy cache entries may have a Room length but no Media3 end marker.
// Only bound a request when the entire remaining span is present locally.
internal fun offlineLength(position: Long, requested: Long, cached: Long, total: Long?): Long? {
    if (total == null || total <= position) return null
    val remaining = total - position
    if (cached < remaining) return null
    return if (requested > 0L) minOf(requested, remaining) else remaining
}
