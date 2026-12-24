package it.vfsfitvnm.vimusic.ui.screens.localplaylist

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.media3.common.MediaItem
import it.vfsfitvnm.vimusic.LocalPlayerServiceBinder
import it.vfsfitvnm.vimusic.service.*
import it.vfsfitvnm.vimusic.ui.components.themed.SecondaryTextButton
import it.vfsfitvnm.vimusic.ui.screens.settings.SwitchSettingEntry
import it.vfsfitvnm.vimusic.ui.styling.LocalAppearance
import it.vfsfitvnm.vimusic.utils.semiBold

@Composable
internal fun DownloadPicker(tracks: List<MediaItem>, localId: Long?, dismiss: () -> Unit) {
    val (palette, type) = LocalAppearance.current
    val context = LocalContext.current
    val binder = LocalPlayerServiceBinder.current
    val saved by SongDownloads.saved.collectAsState()
    val states by SongDownloads.status.collectAsState()
    val auto by SongDownloads.autoPlaylists.collectAsState()
    val offline by SongDownloads.offlineOnly.collectAsState()
    val songs = remember(tracks) {
        tracks.distinctBy { it.mediaId }.filter {
            SongDownloadStore.supports(it.mediaId) && !it.mediaMetadata.title.isNullOrBlank()
        }
    }
    val available = songs.filter { it.mediaId !in saved &&
        (states[it.mediaId] == null || states[it.mediaId] is DownloadStatus.Failed) }
    var selected by remember { mutableStateOf(available.map { it.mediaId }.toSet()) }
    val chosen = available.filter { it.mediaId in selected }
    Dialog(onDismissRequest = dismiss) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.84f)
            .background(palette.background0, RoundedCornerShape(24.dp)).padding(16.dp)) {
            BasicText("Download playlist", style = type.l.semiBold)
            Spacer(Modifier.height(8.dp))
            if (localId != null) {
                SwitchSettingEntry("Keep downloaded", "Save this playlist and new additions automatically.",
                    localId in auto, { SongDownloads.watch(localId, it) })
            } else {
                BasicText("Import to Library to enable automatic downloads.", style = type.xs)
            }
            if (offline) BasicText("Queued until Offline only is turned off.", style = type.xs)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                BasicText("${chosen.size} selected", style = type.s)
                val all = chosen.size == available.size
                SecondaryTextButton(if (all) "Clear" else "Select all", onClick = {
                    selected = if (all) emptySet() else available.map { it.mediaId }.toSet()
                })
            }
            LazyColumn(Modifier.weight(1f)) {
                items(songs, key = { it.mediaId }) { song ->
                    val id = song.mediaId
                    val status = states[id]
                    val label = when {
                        id in saved -> "Saved"
                        status is DownloadStatus.Running -> "${status.percent}%"
                        status is DownloadStatus.Queued -> "Queued"
                        else -> null
                    }
                    Row(Modifier.fillMaxWidth().clickable(enabled = label == null) {
                        selected = if (id in selected) selected - id else selected + id
                    }.padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        BasicText(song.mediaMetadata.title.toString(), style = type.s,
                            modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        BasicText(label ?: if (id in selected) "✓" else "○",
                            style = type.s.semiBold.copy(color = if (id in selected) palette.accent else palette.text),
                            modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                SecondaryTextButton("Close", onClick = dismiss)
                SecondaryTextButton(if (chosen.size == available.size) "Download all" else "Download selected",
                    enabled = chosen.isNotEmpty(), onClick = {
                        val cache = binder?.cache
                        SongDownloads.enqueue(chosen, cache)
                        Toast.makeText(context, "Queued ${chosen.size} songs", Toast.LENGTH_SHORT).show()
                        dismiss()
                    })
            }
        }
    }
}
