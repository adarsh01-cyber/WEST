package it.vfsfitvnm.vimusic.ui.screens.player

import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.RectangleShape
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import it.vfsfitvnm.vimusic.MainActivity
import it.vfsfitvnm.vimusic.ui.screens.localplaylist.DownloadPicker
import it.vfsfitvnm.vimusic.ui.styling.*
import it.vfsfitvnm.vimusic.utils.preferences
import java.io.File
import org.junit.Test

class ImmersiveLaunchTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation

    private fun find(label: String, artwork: Boolean = false): AccessibilityNodeInfo {
        val limit = SystemClock.elapsedRealtime() + 15000
        while (SystemClock.elapsedRealtime() < limit) {
            val pending = java.util.ArrayDeque<AccessibilityNodeInfo>()
            automation.rootInActiveWindow?.let { pending.add(it) }
            while (pending.isNotEmpty()) {
                val node = pending.removeFirst()
                if (node.contentDescription?.toString() == label ||
                    (!artwork && node.text?.toString() == label)) return node
                for (i in 0 until node.childCount) node.getChild(i)?.let { pending.add(it) }
            }
            SystemClock.sleep(100)
        }
        error("Missing $label")
    }

    private fun tap(label: String, artwork: Boolean = false) {
        var node: AccessibilityNodeInfo? = find(label, artwork)
        while (node != null) {
            if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            node = node.parent
        }
        error("No action for $label")
    }

    @Test fun brandedPosterIsStorySizedEvenWithoutArtwork() {
        val item = MediaItem.Builder().setMediaId("fixture").build()
        val bitmap = it.vfsfitvnm.vimusic.sharing.ImmersivePoster.draw(instrumentation.targetContext, item, null)
        try {
            check(bitmap.width == 1080 && bitmap.height == 1920)
            check((284 until 368).any { y -> (364 until 716).any { x ->
                val color = bitmap.getPixel(x, y)
                android.graphics.Color.red(color) > 200 && android.graphics.Color.green(color) < 90
            } })
        } finally { bitmap.recycle() }
    }

    @Test fun playlistPickerDeduplicatesAndAllowsPartialSelection() {
        val tracks = listOf("abcdef123_-", "abcdef123_-", "abcdef124_-").map { id ->
            MediaItem.Builder().setMediaId(id)
                .setMediaMetadata(MediaMetadata.Builder().setTitle(id).build()).build()
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    val palette = DefaultDarkColorPalette
                    CompositionLocalProvider(LocalAppearance provides Appearance(
                        palette, typographyOf(palette.text, false, false), RectangleShape
                    )) {
                        DownloadPicker(tracks, null) { activity.finish() }
                    }
                }
            }
            find("2 selected")
            tap("abcdef123_-")
            find("1 selected")
            tap("Select all")
            find("2 selected")
            tap("Close")
        }
    }

    @Test fun nextSkipsAuthentication() {
        instrumentation.targetContext.preferences.edit()
            .putBoolean("westTasteOnboardingCompletedV1", false).commit()
        ActivityScenario.launch(MainActivity::class.java).use {
            tap("Next")
            find("Pick your languages")
        }
    }

    @Test fun openDismissAndReopenPosterWithAndWithoutArtwork() {
        val context = instrumentation.targetContext
        val file = File(context.cacheDir, "immersive-test.png")
        file.outputStream().use {
            Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
                .compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        try {
            for (uri in listOf(Uri.fromFile(file), null)) {
                val track = MediaItem.Builder().setMediaId("fixture")
                    .setMediaMetadata(MediaMetadata.Builder().setTitle("Fixture").setArtworkUri(uri).build()).build()
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    scenario.onActivity { activity ->
                        activity.setContent {
                            val player = remember { ExoPlayer.Builder(activity).build() }
                            DisposableEffect(player) { onDispose { player.release() } }
                            val palette = DefaultDarkColorPalette
                            CompositionLocalProvider(LocalAppearance provides Appearance(
                                palette, typographyOf(palette.text, false, false), RectangleShape
                            )) {
                                val open = remember { mutableStateOf(true) }
                                if (open.value) {
                                    ImmersivePlayerDialog(player, track) { open.value = false }
                                } else {
                                    BasicText("Reopen", Modifier.padding(64.dp).clickable { open.value = true })
                                }
                            }
                        }
                    }
                    find("Fixture", artwork = true)
                    find("WEST logo", artwork = true)
                    find("Save poster")
                    find("Share story")
                    tap("Clean")
                    SystemClock.sleep(600)
                    tap("Fixture", artwork = true)
                    tap("Reopen")
                    find("Fixture", artwork = true)
                    instrumentation.waitForIdleSync()
                    instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                    find("Reopen")
                }
            }
        } finally {
            file.delete()
        }
    }
}
