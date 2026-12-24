package it.vfsfitvnm.vimusic.ui.components.themed

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import it.vfsfitvnm.vimusic.LocalPlayerServiceBinder
import it.vfsfitvnm.vimusic.R
import it.vfsfitvnm.vimusic.service.DownloadStatus
import it.vfsfitvnm.vimusic.service.SongDownloadStore
import it.vfsfitvnm.vimusic.service.SongDownloads
import it.vfsfitvnm.vimusic.ui.styling.LocalAppearance

@Composable
internal fun SongDownload(item: MediaItem, dismissMenu: (() -> Unit)? = null) {
    val id = item.mediaId
    if (!SongDownloadStore.supports(id) || item.mediaMetadata.title.isNullOrBlank()) return
    val binder = LocalPlayerServiceBinder.current
    val downloads by SongDownloads.saved.collectAsState()
    val pending by SongDownloads.status.collectAsState()
    val saved = id in downloads
    val state = pending[id]
    var removing by remember(id) { mutableStateOf(false) }
    if (removing && saved) {
        ConfirmationDialog(
            text = "Remove the download of “${item.mediaMetadata.title}”? Your playlists and playback cache will stay unchanged.",
            confirmText = "Remove",
            onDismiss = { removing = false },
            onConfirm = {
                removing = false
                SongDownloads.remove(id)
                dismissMenu?.invoke()
            }
        )
    }
    val active = !saved && (state is DownloadStatus.Running || state == DownloadStatus.Queued)
    val label = when {
        saved -> "Remove download"
        active -> "Cancel download"
        state is DownloadStatus.Failed -> "Retry download"
        else -> "Download"
    }
    val detail = when {
        saved -> "Downloaded on this device"
        state is DownloadStatus.Running -> "${state.percent}%"
        state == DownloadStatus.Queued -> "Queued"
        state is DownloadStatus.Failed -> state.message
        else -> "Save offline in WEST"
    }
    val click: () -> Unit = {
        if (saved) removing = true
        else {
            if (active) SongDownloads.cancel(id) else SongDownloads.start(item, binder?.cache)
            dismissMenu?.invoke()
        }
    }
    val icon = when {
        saved -> R.drawable.checkmark
        active -> R.drawable.close
        else -> R.drawable.download
    }
    if (dismissMenu != null) {
        MenuEntry(icon, label, onClick = click, secondaryText = detail)
    } else {
        val (palette, type) = LocalAppearance.current
        if (active || state is DownloadStatus.Failed) {
            BasicText(if (active) detail else "Retry", style = type.xxs.copy(color = palette.text))
        }
        IconButton(icon = icon, color = if (saved || active) palette.accent else palette.text,
            description = "$label. $detail", onClick = click,
            modifier = Modifier.size(40.dp).padding(9.dp))
    }
}
