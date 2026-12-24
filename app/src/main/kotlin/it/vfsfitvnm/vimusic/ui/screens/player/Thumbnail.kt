package it.vfsfitvnm.vimusic.ui.screens.player
import it.vfsfitvnm.vimusic.ui.components.themed.LocalReducedMotion


import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import it.vfsfitvnm.vimusic.service.report
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import it.vfsfitvnm.vimusic.Frost
import it.vfsfitvnm.vimusic.Season
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import coil.compose.AsyncImage
import it.vfsfitvnm.vimusic.Database
import it.vfsfitvnm.vimusic.service.failure
import it.vfsfitvnm.vimusic.LocalPlayerServiceBinder
import it.vfsfitvnm.vimusic.ui.styling.Dimensions
import it.vfsfitvnm.vimusic.ui.styling.LocalAppearance
import it.vfsfitvnm.vimusic.ui.styling.px
import it.vfsfitvnm.vimusic.utils.currentWindow
import it.vfsfitvnm.vimusic.utils.DisposableListener
import it.vfsfitvnm.vimusic.utils.thumbnail

@ExperimentalAnimationApi
@Composable
fun Thumbnail(
    isShowingLyrics: Boolean,
    onShowLyrics: (Boolean) -> Unit,
    isShowingStatsForNerds: Boolean,
    onShowStatsForNerds: (Boolean) -> Unit,
    shouldBePlaying: Boolean = false,
    modifier: Modifier = Modifier,
    artworkModifier: Modifier = Modifier
) {
    val binder = LocalPlayerServiceBinder.current
    val player = binder?.player ?: return

    val (thumbnailSizeDp, thumbnailSizePx) = Dimensions.thumbnails.player.song.let {
        it to (it - 64.dp).px
    }

    var nullableWindow by remember {
        mutableStateOf(player.currentWindow)
    }

    var error by remember(player) {
        mutableStateOf<PlaybackException?>(player.playerError)
    }

    player.DisposableListener {
        object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                nullableWindow = player.currentWindow
                error = player.playerError
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                error = player.playerError
            }

            override fun onPlayerErrorChanged(playbackException: PlaybackException?) {
                error = playbackException
            }
        }
    }

    val window = nullableWindow ?: return
    val reduce = LocalReducedMotion.current
    val artworkScale by animateFloatAsState(
        targetValue = if (shouldBePlaying && !reduce) 1.025f else 1f,
        animationSpec = spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessVeryLow)
    )

    AnimatedContent(
        targetState = window,
        transitionSpec = {
            val duration = if (reduce) 0 else 200
            val slideDirection =
                if (targetState.firstPeriodIndex > initialState.firstPeriodIndex) AnimatedContentScope.SlideDirection.Left else AnimatedContentScope.SlideDirection.Right

            ContentTransform(
                targetContentEnter = slideIntoContainer(
                    towards = slideDirection,
                    animationSpec = tween(duration)
                ) + fadeIn(animationSpec = tween(duration)),
                initialContentExit = slideOutOfContainer(
                    towards = slideDirection,
                    animationSpec = tween(duration)
                ) + fadeOut(animationSpec = tween(duration)),
                sizeTransform = SizeTransform(clip = true)
            )
        },
        contentAlignment = Alignment.Center
    ) {currentWindow ->
        Box(
            modifier = modifier
                .aspectRatio(1f)
                .then(artworkModifier)
                .clip(if(Frost.globe && Season.day in 0..14 && !isShowingLyrics && !isShowingStatsForNerds) CircleShape else LocalAppearance.current.thumbnailShape)
                .size(thumbnailSizeDp)
        ) {
            AsyncImage(
                model = currentWindow.mediaItem.mediaMetadata.artworkUri.thumbnail(thumbnailSizePx),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .graphicsLayer { scaleX = artworkScale; scaleY = artworkScale
                        if(Season.day in 0..14 && Season.motion) {
                            rotationY=Frost.wind*.047f+kotlin.math.sin(Season.phase)
                            rotationX=kotlin.math.sin(Season.phase*.8f)
                        } else { rotationX=0f;rotationY=0f } }
                    .pointerInput(error) {
                        if (error != null) return@pointerInput
                        detectTapGestures(
                            onTap = { onShowLyrics(true) },
                            onLongPress = { onShowStatsForNerds(true) }
                        )
                    }
                    .fillMaxSize()
            )

            if(!isShowingLyrics && !isShowingStatsForNerds)
                it.vfsfitvnm.vimusic.FrostCorners(LocalAppearance.current.colorPalette.accent)
            Lyrics(
                mediaId = currentWindow.mediaItem.mediaId,
                isDisplayed = isShowingLyrics && error == null,
                onDismiss = { onShowLyrics(false) },
                ensureSongInserted = { Database.insert(currentWindow.mediaItem) },
                size = thumbnailSizeDp,
                mediaMetadataProvider = currentWindow.mediaItem::mediaMetadata,
                durationProvider = player::getDuration,
            )

            StatsForNerds(
                mediaId = currentWindow.mediaItem.mediaId,
                isDisplayed = isShowingStatsForNerds && error == null,
                onDismiss = { onShowStatsForNerds(false) }
            )

            error?.let { failure ->
                PlaybackError(
                    message = failure.failure().message(failure.errorCode),
                    details = failure.failure().report(failure.errorCode),
                    pending = binder.isRetryPending,
                    onRetry = { binder.retryTrack(currentWindow.mediaItem.mediaId, failure) },
                    onCancel = binder::cancelTrackRetry
                )
            }
        }
    }
}
