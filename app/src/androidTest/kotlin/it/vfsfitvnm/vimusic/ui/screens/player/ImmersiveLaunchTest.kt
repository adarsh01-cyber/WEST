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
            check((389 until 485).any { y -> (340 until 740).any { x ->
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
                    tap("Fixture", artwork = true)
                    find("Save poster")
                    tap("Create story")
                    find("Classic")
                    find("Last 15s")
                    find("Scroll clip waveform", artwork=true)
                    find("Create video")
                    tap("Midnight")
                    tap("Close")
                    find("Save poster")
                    tap("Close")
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

    @Test fun momentExportHasMovingBarsAndAudio() = kotlinx.coroutines.runBlocking {
        val context = instrumentation.targetContext
        val rate = 44100
        val samples = ShortArray(rate*2) { i ->
            (kotlin.math.sin(2*Math.PI*440*i/rate)*(if(i<rate) 1800 else 20000)).toInt().toShort()
        }
        val bitmap = it.vfsfitvnm.vimusic.sharing.ImmersivePoster.draw(context,
            MediaItem.Builder().setMediaId("fixture").build(),null,0,false)
        val movie = try {
            it.vfsfitvnm.vimusic.sharing.MomentVideo.render(context,bitmap,false,samples,rate) {}
        } finally { bitmap.recycle() }
        val extractor = android.media.MediaExtractor()
        val pcm = File(context.cacheDir,"fixture.pcm")
        try {
            extractor.setDataSource(movie.path)
            val formats = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
            val video = formats.first { it.getString("mime")=="video/avc" }
            check(video.getInteger("width")*16==video.getInteger("height")*9)
            check(formats.any { it.getString("mime")=="audio/mp4a-latm" })
            extractor.selectTrack(formats.indexOf(video))
            var frames=0
            while(extractor.sampleTime>=0) {
                frames++
                if(!extractor.advance()) break
            }
            check(frames==60)
            val sound = it.vfsfitvnm.vimusic.sharing.MomentAudio.decode(movie,pcm)
            check(sound.duration in 1900L..2100L)
            check(sound.levels.take(60).average()<sound.levels.takeLast(60).average())
            check(sound.clip(0).size>rate)
            val longSong = it.vfsfitvnm.vimusic.sharing.MomentAudio(pcm,rate,
                FloatArray(3000) { if(it>=1500) 1f else 0f },rate*30)
            check(longSong.suggestion()==15000L)
        } finally { extractor.release(); movie.delete(); pcm.delete() }
    }

    @Test fun seekPreviewReadsOnlyPartOfLongTrack() = kotlinx.coroutines.runBlocking {
        if(android.os.Build.VERSION.SDK_INT<23) return@runBlocking
        val rate=16000
        val size=rate*120*2
        val wav=java.nio.ByteBuffer.allocate(size+44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(size+36).put("WAVEfmt ".toByteArray()).putInt(16)
        wav.putShort(1).putShort(1).putInt(rate).putInt(rate*2).putShort(2).putShort(16)
        wav.put("data".toByteArray()).putInt(size)
        wav.position(44+rate*2*70)
        repeat(rate*15) { wav.putShort((10000*kotlin.math.sin(it*0.2)).toInt().toShort()) }
        var total=0
        val memory=androidx.media3.datasource.ByteArrayDataSource(wav.array())
        val counting=object: androidx.media3.datasource.DataSource by memory {
            override fun read(buffer: ByteArray,offset: Int,length: Int): Int =
                memory.read(buffer,offset,length).also { if(it>0) total+=it }
        }
        val file=File(instrumentation.targetContext.cacheDir,"window.pcm")
        try {
            it.vfsfitvnm.vimusic.sharing.MomentBytes(counting,"fixture",wav.capacity().toLong(),
                checkNotNull(coroutineContext[kotlinx.coroutines.Job])).use { source ->
                val audio=it.vfsfitvnm.vimusic.sharing.MomentAudio.extract(file,70000L) { it.setDataSource(source) }
                check(audio.duration in 14990L..15000L) { "Duration "+audio.duration }
                check(audio.levels.average()>.85)
                check(total<size/2) { "Read "+total }
            }
        } finally { file.delete() }
    }

    @Test fun fixedStoryWindowFollowsHorizontalMovement() {
        check(momentScroll(327600,-400f,1000,15000,436700)==342600L)
        check(momentScroll(327600,400f,1000,15000,436700)==312600L)
        check(momentScroll(100,400f,1000,15000,436700)==0L)
        check(momentScroll(421600,-400f,1000,15000,436700)==421700L)
        check(momentScroll(0,-400f,1000,4000,4000)==0L)
    }

    @Test fun previewPlaysWithoutExportCacheAndRestoresPosition() {
        val file=File(instrumentation.targetContext.cacheDir,"preview.wav")
        val size=16000*30*2
        val data=java.nio.ByteBuffer.allocate(size+44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(size+36).put("WAVEfmt ".toByteArray()).putInt(16)
        data.putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
        data.put("data".toByteArray()).putInt(size)
        file.writeBytes(data.array())
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var player: ExoPlayer
                val item=MediaItem.Builder().setUri(Uri.fromFile(file)).setMediaId("moments-fixture").build()
                scenario.onActivity { a ->
                    player=ExoPlayer.Builder(a).build()
                    player.volume=0f
                    player.setMediaItem(item,4000L)
                    player.prepare()
                    a.setContent {
                        DisposableEffect(player) { onDispose { player.release() } }
                        val open=remember { mutableStateOf(true) }
                        if(open.value) MomentEditor(item,player) { open.value=false }
                        else BasicText("Preview closed")
                    }
                }
                find("Create video")
                fun waitForPosition(ms: Long) {
                    val until=SystemClock.elapsedRealtime()+8000
                    while(SystemClock.elapsedRealtime()<until) {
                        var playing=false
                        scenario.onActivity { playing=player.isPlaying && player.currentPosition>=ms }
                        if(playing) return
                        SystemClock.sleep(80)
                    }
                    error("No streaming preview")
                }
                waitForPosition(4100)
                tap("+0.5s")
                waitForPosition(4520)
                tap("Close")
                find("Preview closed")
                scenario.onActivity { check(!player.playWhenReady && player.currentPosition in 3900L..4100L) }
            }
        } finally { file.delete() }
    }
}
