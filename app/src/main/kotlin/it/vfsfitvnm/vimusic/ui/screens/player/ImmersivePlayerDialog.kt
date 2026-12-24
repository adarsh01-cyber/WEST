@file:OptIn(ExperimentalComposeUiApi::class)

package it.vfsfitvnm.vimusic.ui.screens.player

import androidx.compose.animation.Crossfade
import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import it.vfsfitvnm.vimusic.Database
import it.vfsfitvnm.vimusic.sharing.ImmersivePoster
import it.vfsfitvnm.vimusic.together.WestTogether
import it.vfsfitvnm.vimusic.utils.forceSeekToNext
import kotlinx.coroutines.launch
import android.widget.Toast
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import it.vfsfitvnm.vimusic.LocalPlayerServiceBinder
import it.vfsfitvnm.vimusic.R
import it.vfsfitvnm.vimusic.ui.components.themed.LocalReducedMotion
import it.vfsfitvnm.vimusic.ui.styling.LocalAppearance
import it.vfsfitvnm.vimusic.utils.semiBold
import it.vfsfitvnm.vimusic.utils.thumbnail

/** An additional presentation of the *existing* Media3 player, not a second player. */
@OptIn(ExperimentalAnimationApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun ImmersivePlayerDialog(
    player: Player,
    mediaItem: MediaItem,
    onDismiss: () -> Unit
) {
    val type = LocalAppearance.current.typography
    val reducedMotion = LocalReducedMotion.current
    val metrics = LocalContext.current.resources.displayMetrics
    val artworkSize = maxOf(metrics.widthPixels, metrics.heightPixels).coerceIn(800, 1440)
    val ink = Color(0xFF211C20)
    val metadata = mediaItem.mediaMetadata
    val context = LocalContext.current
    val binder = LocalPlayerServiceBinder.current
    var lyrics by remember(mediaItem.mediaId) { mutableStateOf(false) }
    var clean by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<MediaItem?>(null) }
    val scope = rememberCoroutineScope()
    fun export(item: MediaItem, story: Boolean, uri: android.net.Uri? = null) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                ImmersivePoster.export(context, item, story, uri)
                if (!story) Toast.makeText(context, "Poster saved", Toast.LENGTH_SHORT).show()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                Toast.makeText(context, "Could not export the poster", Toast.LENGTH_SHORT).show()
            } finally { busy = false }
        }
    }
    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/jpeg")) { uri ->
        if (uri != null) pending?.let { export(it, false, uri) }
        pending = null
    }
    Dialog(
        onDismissRequest = { if (lyrics) lyrics = false else onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        val view = LocalView.current
        DisposableEffect(view, clean) {
            val window = (view.parent as? DialogWindowProvider)?.window
            val bars = window?.let { WindowCompat.getInsetsController(it, view) }
            if (clean) {
                bars?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                bars?.hide(WindowInsetsCompat.Type.systemBars())
            }
            onDispose { if (clean) bars?.show(WindowInsetsCompat.Type.systemBars()) }
        }
        Box(Modifier.fillMaxSize().background(Color(0xFFE8DECE))
            .pointerInput(mediaItem.mediaId, lyrics, binder) {
                if (!lyrics) {
                    var distance = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { distance = 0f },
                        onDragEnd = {
                            if (distance < -64.dp.toPx()) {
                                binder?.skipToNextOrDiscover() ?: player.forceSeekToNext()
                            } else if (distance > 64.dp.toPx()) {
                                if (WestTogether.active) WestTogether.control("previous")
                                else if (player.hasPreviousMediaItem()) player.seekToPreviousMediaItem()
                                else player.seekTo(0L)
                            }
                        }
                    ) { change, dx -> change.consume(); distance += dx }
                }
            }
            .combinedClickable(onClickLabel = "Return to player", role = Role.Button,
                onLongClickLabel = "Synced lyrics", onLongClick = { lyrics = true },
                onClick = { if (lyrics) lyrics = false else onDismiss() })) {
            // Both decodes share a source URL. Let Coil downsample the backdrop off the UI thread.
            val drift = if (reducedMotion) null else rememberInfiniteTransition().animateFloat(
                initialValue = -1f, targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(16000, easing = FastOutSlowInEasing), RepeatMode.Reverse)
            )
            Crossfade(targetState = mediaItem, modifier = Modifier.graphicsLayer {
                if (drift != null) {
                    scaleX = 1.10f
                    scaleY = 1.10f
                    translationX = metrics.widthPixels * .04f * drift.value
                    translationY = metrics.heightPixels * .022f * drift.value
                }
            }, animationSpec = tween(if (reducedMotion) 0 else 480)) {
                AsyncImage(
                    model = immersiveArtworkRequest(it, artworkSize, 10),
                    contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
                Color(0x9CEEE8EA), Color(0x66FFF8EC), Color(0xC2FFF6E8)
            ))))
            val grain = remember {
                val random = kotlin.random.Random(73)
                val pixels = IntArray(320 * 640) {
                    if (random.nextBoolean()) 0x0AFFFFFF else 0x07000000
                }
                android.graphics.Bitmap.createBitmap(pixels, 320, 640,
                    android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
            }
            Image(grain, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            BoxWithConstraints(
                Modifier.fillMaxSize().systemBarsPadding().padding(bottom = if (clean) 0.dp else 48.dp),
                contentAlignment = Alignment.Center
            ) {
                val tall = maxHeight > maxWidth && maxHeight >= 460.dp
                val side = minOf(maxWidth * 0.70f, maxHeight * (if (tall) 0.50f else 0.64f), 480.dp)
                val shape = RoundedCornerShape(side * 0.055f)
                Column(Modifier.width(side), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.height(side * 0.28f), contentAlignment = Alignment.Center) {
                        Image(painterResource(R.drawable.west_logo_wordmark_light), "WEST logo",
                            Modifier.width(side * .46f).aspectRatio(917f / 220f))
                    }
                    Crossfade(
                        targetState = mediaItem,
                        modifier = Modifier.size(side).shadow(20.dp, shape).clip(shape)
                            .background(Color(0xFFF6EAD6))
                            .border(1.dp, Color.White.copy(alpha = 0.28f), shape),
                        animationSpec = tween(durationMillis = if (reducedMotion) 0 else 320)
                    ) { item ->
                        AsyncImage(
                            model = immersiveArtworkRequest(item, artworkSize),
                            contentDescription = listOfNotNull(item.mediaMetadata.title,
                                item.mediaMetadata.artist).joinToString(", "),
                            fallback = painterResource(R.drawable.west_launcher_foreground),
                            error = painterResource(R.drawable.west_launcher_foreground),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                    Box(Modifier.fillMaxWidth().height(side * 0.245f),
                        contentAlignment = Alignment.Center) {
                        key(mediaItem.mediaId) {
                            ImmersiveWave(player, reducedMotion, ink,
                                Modifier.fillMaxWidth().height(side * 0.135f))
                        }
                    }
                    if (tall) {
                        BasicText(metadata.title?.toString().orEmpty(),
                            style = type.l.semiBold.copy(color = ink), maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                        metadata.artist?.toString()?.takeIf { it.isNotBlank() }?.let { artist ->
                            Spacer(Modifier.height(3.dp))
                            BasicText(artist, style = type.s.copy(color = ink.copy(alpha = 0.74f)),
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            if (!clean && !lyrics) {
                Row(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    @Composable fun action(label: String, click: () -> Unit) {
                        BasicText(label, style = type.xs.semiBold.copy(color = ink),
                            modifier = Modifier.clip(RoundedCornerShape(22.dp))
                                .clickable(enabled = !busy, onClick = click).padding(13.dp))
                    }
                    action(if (busy) "Exporting…" else "Save poster") {
                        if (android.os.Build.VERSION.SDK_INT >= 29) export(mediaItem, false)
                        else { pending = mediaItem; saveFile.launch("WEST.jpg") }
                    }
                    action("Share story") { export(mediaItem, true) }
                    action("Clean") { clean = true }
                }
            }
            if (lyrics) {
                Lyrics(mediaId = mediaItem.mediaId, isDisplayed = true,
                    onDismiss = { lyrics = false }, size = 320.dp,
                    mediaMetadataProvider = { metadata }, durationProvider = { player.duration },
                    ensureSongInserted = { Database.insert(mediaItem) },
                    modifier = Modifier.fillMaxSize().systemBarsPadding(), preferSynced = true)
            }
        }
    }
}

@Composable
private fun immersiveArtworkRequest(item: MediaItem, targetSize: Int, decodeSize: Int = targetSize): ImageRequest {
    val context = LocalContext.current
    val source = item.mediaMetadata.artworkUri?.toString()
    return remember<ImageRequest>(context, source, targetSize, decodeSize) {
        ImageRequest.Builder(context)
            .data(source.thumbnail(targetSize))
            .size(decodeSize, decodeSize)
            .precision(Precision.EXACT)
            .build()
    }
}

/** Poll only while audio is playing. The meter is shared with Studio. */
@Composable
private fun ImmersiveWave(player: Player, reducedMotion: Boolean, ink: Color, modifier: Modifier) {
    val binder = LocalPlayerServiceBinder.current
    var active by remember(player) { mutableStateOf(player.isPlaying) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) { active = isPlaying }
        }
        player.addListener(listener)
        active = player.isPlaying
        onDispose { player.removeListener(listener) }
    }
    // Each incoming meter frame contributes three chronological groups of peaks.
    val bars = remember { FloatArray(72) }
    var frame by remember { mutableStateOf(0) }
    LaunchedEffect(active, binder, reducedMotion) {
        if (!active || reducedMotion || binder == null) return@LaunchedEffect
        binder.subscribeStudioMeter()
        try {
            var last: FloatArray? = null
            while (true) {
                val samples = binder.studioMeterSnapshot()
                if (samples != null && samples.size >= 3 && samples !== last) {
                    last = samples
                    bars.copyInto(bars, 0, 3)
                    for (group in 0 until 3) {
                        val start = group * samples.size / 3
                        val end = (group + 1) * samples.size / 3
                        var sum = 0f
                        for (i in start until end) sum += samples[i]
                        val level = (sum / (end - start)).coerceIn(0f, 1f)
                        if (frame == 0 && group == 0) bars.fill(level)
                        bars[bars.size - 3 + group] = level
                    }
                    frame++
                }
                delay(50L)
            }
        } finally {
            binder.unsubscribeStudioMeter()
        }
    }
    val resting = remember {
        val random = kotlin.random.Random(42)
        FloatArray(bars.size) { i ->
            (0.22f + random.nextFloat() * 0.52f) *
                (0.68f + 0.32f * kotlin.math.sin(i * 0.32f))
        }
    }
    Canvas(modifier) {
        val pitch = size.width / bars.size
        val middle = size.height / 2f
        for (i in bars.indices) {
            val x = (i + 0.5f) * pitch
            val level = if (frame == 0 || reducedMotion) {
                resting[i]
            } else bars[i]
            val half = middle * (0.07f + kotlin.math.sqrt(level) * 0.90f)
            drawLine(ink.copy(alpha = 0.86f - 0.32f * i / bars.size),
                Offset(x, middle - half), Offset(x, middle + half),
                strokeWidth = pitch * 0.57f, cap = StrokeCap.Round)
        }
    }
}
