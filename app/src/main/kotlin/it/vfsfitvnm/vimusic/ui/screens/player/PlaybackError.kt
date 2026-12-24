package it.vfsfitvnm.vimusic.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import it.vfsfitvnm.vimusic.ui.components.themed.DialogTextButton
import it.vfsfitvnm.vimusic.ui.styling.LocalAppearance
import it.vfsfitvnm.vimusic.utils.center
import it.vfsfitvnm.vimusic.utils.color
import it.vfsfitvnm.vimusic.utils.medium

@Composable
internal fun PlaybackError(
    message: String,
    details: String = "",
    pending: Boolean,
    onRetry: () -> Unit,
    onCancel: () -> Unit
) {
    val (_, typography) = LocalAppearance.current
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val copied = androidx.compose.runtime.remember(message,details) { androidx.compose.runtime.mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.78f))
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)
    ) {
        BasicText(
            text = if (pending) "$message Retrying automatically…" else message,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = typography.xs.center.medium.color(Color.White)
        )
        DialogTextButton(text = "Retry", onClick = onRetry, primary = true)
        if (!pending && details.isNotEmpty()) {
            BasicText(
                text = if (copied.value) "Diagnostics copied" else "Copy diagnostics",
                style = typography.xs.medium.color(Color.White),
                modifier = Modifier.clickable {
                    clipboard.setText(androidx.compose.ui.text.AnnotatedString(details))
                    copied.value = true
                }.padding(10.dp)
            )
        }
        if (pending) {
            BasicText(
                text = "Cancel retry",
                style = typography.xs.medium.color(Color.White),
                modifier = Modifier.clickable(onClick = onCancel).padding(14.dp)
            )
        }
    }
}
