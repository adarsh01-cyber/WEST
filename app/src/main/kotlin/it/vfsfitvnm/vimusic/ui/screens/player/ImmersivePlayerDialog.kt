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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.delay
import kotlin.math.sqrt
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import it.vfsfitvnm.vimusic.Database
import it.vfsfitvnm.vimusic.LocalPlayerServiceBinder
import it.vfsfitvnm.vimusic.R
import it.vfsfitvnm.vimusic.ui.components.SeekBar
import it.vfsfitvnm.vimusic.ui.components.themed.IconButton
import it.vfsfitvnm.vimusic.ui.components.themed.LocalReducedMotion
import it.vfsfitvnm.vimusic.ui.components.themed.SecondaryTextButton
import it.vfsfitvnm.vimusic.ui.styling.LocalAppearance
import it.vfsfitvnm.vimusic.utils.formatAsDuration
import it.vfsfitvnm.vimusic.utils.forceSeekToNext
import it.vfsfitvnm.vimusic.utils.forceSeekToPrevious
import it.vfsfitvnm.vimusic.utils.secondary
import it.vfsfitvnm.vimusic.utils.semiBold
import it.vfsfitvnm.vimusic.utils.thumbnail

/** An additional presentation of the *existing* Media3 player, not a second player. */
@OptIn(ExperimentalAnimationApi::class)
@Composable
internal fun ImmersivePlayerDialog(
    player: Player,
    mediaItem: MediaItem,
    playing: Boolean,
    position: Long,
    duration: Long,
    onDismiss: () -> Unit
) {
    val (palette, typography) = LocalAppearance.current
    val reducedMotion = LocalReducedMotion.current
    val context = LocalContext.current
    val binder = LocalPlayerServiceBinder.current
    var showControls by rememberSaveable { mutableStateOf(false) }
    var showLyrics by rememberSaveable { mutableStateOf(false) }
    var scrubbingPosition by remember(mediaItem.mediaId) { mutableStateOf<Long?>(null) }
    val metrics = context.resources.displayMetrics
    val artworkSize = maxOf(metrics.widthPixels, metrics.heightPixels).coerceIn(800, 1440)
    var wash by remember(mediaItem.mediaId, mediaItem.mediaMetadata.artworkUri) {
        mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null)
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Box(Modifier.fillMaxSize().background(Color(0xFFE8DECE))) {
            wash?.let {
                Image(it, contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize())
            }
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
                Color(0x99E9EEF1), Color(0xB3FFF3DB), Color(0x99FFE2BA)
            ))))
            if (!showControls) {
                val grain = remember {
                    val random = kotlin.random.Random(73)
                    val pixels = IntArray(384 * 768) {
                        if (random.nextBoolean()) 0x09FFFFFF else 0x08000000
                    }
                    android.graphics.Bitmap.createBitmap(pixels, 384, 768,
                        android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
                }
                Image(grain, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                BoxWithConstraints(
                    Modifier.fillMaxSize().systemBarsPadding()
                        .clickable(onClickLabel = "Show player controls", role = Role.Button) {
                            showControls = true
                        },
                    contentAlignment = Alignment.Center
                ) {
                    val side = minOf(maxWidth * 0.64f, maxHeight * 0.63f, 480.dp)
                    val ink = Color(0xFF211B18)
                    Column(
                        Modifier.width(side),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(Modifier.height(side * 0.28f), contentAlignment = Alignment.Center) {
                            BasicText("WEST", style = typography.l.copy(
                                color = ink, fontWeight = FontWeight.Black,
                                fontSize = (side.value * 0.12f).sp, letterSpacing = 1.sp
                            ))
                        }
                        val shape = RoundedCornerShape(side * 0.035f)
                        val current = rememberUpdatedState(mediaItem)
                        Crossfade(
                            targetState = mediaItem,
                            modifier = Modifier.size(side).shadow(18.dp, shape).clip(shape)
                                .background(Color(0xFFF6EAD6)),
                            animationSpec = tween(durationMillis = if (reducedMotion) 0 else 300)
                        ) { item ->
                            key(item.mediaId, item.mediaMetadata.artworkUri) {
                                AsyncImage(
                                    model = immersiveArtworkRequest(item, artworkSize),
                                    contentDescription = listOfNotNull(item.mediaMetadata.title,
                                        item.mediaMetadata.artist).joinToString(", "),
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                    onSuccess = { state ->
                                        if (current.value == item && wash == null) {
                                            wash = state.result.drawable.toBitmap(12, 12).asImageBitmap()
                                        }
                                    }
                                )
                            }
                        }
                        Box(Modifier.fillMaxWidth().height(side * 0.28f),
                            contentAlignment = Alignment.Center) {
                            key(mediaItem.mediaId) {
                                ImmersiveWave(player, reducedMotion, ink,
                                    Modifier.fillMaxWidth().height(side * 0.15f))
                            }
                        }
                    }
                }
            } else {
                Box(Modifier.fillMaxSize().background(palette.background0.copy(alpha = 0.94f)))
                Column(
                    modifier = Modifier.fillMaxSize().systemBarsPadding().padding(16.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        SecondaryTextButton("Close", onClick = onDismiss)
                        BasicText("WEST", style = typography.s.semiBold)
                        SecondaryTextButton("Hide", onClick = {
                            showLyrics = false
                            showControls = false
                        })
                    }
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        Crossfade(targetState = mediaItem,
                            animationSpec = tween(durationMillis = if (reducedMotion) 0 else 300)) { displayedItem ->
                            val displayedArtwork = immersiveArtworkRequest(displayedItem, artworkSize)
                            Box(
                                Modifier.aspectRatio(1f)
                                    .clip(RoundedCornerShape(20.dp))
                                    .clickable { if (showLyrics) showLyrics = false else showControls = !showControls }
                            ) {
                                AsyncImage(
                                    model = displayedArtwork, contentDescription = "Current album artwork",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                                Lyrics(
                                    mediaId = displayedItem.mediaId,
                                    isDisplayed = showLyrics,
                                    onDismiss = { showLyrics = false },
                                    size = 300.dp,
                                    mediaMetadataProvider = { displayedItem.mediaMetadata },
                                    durationProvider = {
                                        if (player.currentMediaItem?.mediaId == displayedItem.mediaId)
                                            player.duration else C.TIME_UNSET
                                    },
                                    ensureSongInserted = { Database.insert(displayedItem) }
                                )
                            }
                        }
                    }
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        BasicText(
                            mediaItem.mediaMetadata.title?.toString().orEmpty(),
                            style = typography.l.semiBold, maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        BasicText(
                            mediaItem.mediaMetadata.artist?.toString().orEmpty(),
                            style = typography.s.secondary, maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (duration > 0L && duration != C.TIME_UNSET) {
                            SeekBar(
                                value = scrubbingPosition ?: position,
                                minimumValue = 0L,
                                maximumValue = duration,
                                onDragStart = { scrubbingPosition = it.coerceIn(0L, duration) },
                                onDrag = { delta -> scrubbingPosition = ((scrubbingPosition ?: position) + delta).coerceIn(0L, duration) },
                                onDragEnd = {
                                    scrubbingPosition?.let(player::seekTo)
                                    scrubbingPosition = null
                                },
                                color = palette.accent,
                                backgroundColor = palette.background2,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(8.dp)
                            )
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                BasicText(formatAsDuration(scrubbingPosition ?: position), style = typography.xs.secondary)
                                BasicText(formatAsDuration(duration), style = typography.xs.secondary)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(36.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = player::forceSeekToPrevious,
                                icon = R.drawable.play_skip_back, color = palette.text,
                                modifier = Modifier.size(30.dp), description = "Previous track")
                            IconButton(onClick = {
                                if (playing) player.pause() else {
                                    if (player.playbackState == Player.STATE_IDLE) player.prepare()
                                    player.play()
                                }
                            }, icon = if (playing) R.drawable.pause else R.drawable.play,
                                color = palette.text, modifier = Modifier.size(42.dp),
                                description = if (playing) "Pause" else "Play")
                            IconButton(onClick = { binder?.skipToNextOrDiscover() ?: player.forceSeekToNext() },
                                icon = R.drawable.play_skip_forward, color = palette.text,
                                modifier = Modifier.size(30.dp), description = "Next track")
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            SecondaryTextButton(if (showLyrics) "Hide lyrics" else "Lyrics", onClick = {
                                showLyrics = !showLyrics
                            })
                        }
                    }
                }
            }
        }
    }
}

/** A small software copy supplies the colour wash without a second download. */
@Composable
private fun immersiveArtworkRequest(item: MediaItem, targetSize: Int): ImageRequest {
    val context = LocalContext.current
    val source = item.mediaMetadata.artworkUri?.toString()
    return remember<ImageRequest>(context, source, targetSize) {
        ImageRequest.Builder(context)
            .data(source.thumbnail(targetSize))
            .size(targetSize, targetSize)
            .allowHardware(false)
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
    val bars = remember { FloatArray(72) }
    var frame by remember { mutableStateOf(0) }
    LaunchedEffect(active, binder, reducedMotion) {
        if (!active || reducedMotion || binder == null) return@LaunchedEffect
        binder.subscribeStudioMeter()
        try {
            while (true) {
                val samples = binder.studioMeterSnapshot()
                for (i in bars.indices) {
                    val target = if (samples == null || samples.isEmpty()) 0f else {
                        val index = i * samples.size / bars.size
                        sqrt(samples[index]) * (1f - 0.12f * (i % 3))
                    }
                    bars[i] += (target - bars[i]) * 0.42f
                }
                if (samples == null) frame = 0 else frame++
                delay(50L)
            }
        } finally {
            binder.unsubscribeStudioMeter()
        }
    }
    Canvas(modifier) {
        val pitch = size.width / bars.size
        val middle = size.height / 2f
        for (i in bars.indices) {
            val x = (i + 0.5f) * pitch
            val level = if (frame == 0 || reducedMotion) {
                0.12f + (i * 13 % 17) / 45f
            } else bars[i]
            val half = middle * (0.07f + level * 0.85f)
            drawLine(ink.copy(alpha = if (i < bars.size / 2) 0.85f else 0.55f),
                Offset(x, middle - half), Offset(x, middle + half),
                strokeWidth = pitch * 0.62f, cap = StrokeCap.Round)
        }
    }
}
