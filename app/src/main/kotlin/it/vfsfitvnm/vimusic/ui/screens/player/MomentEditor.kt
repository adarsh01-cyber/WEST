package it.vfsfitvnm.vimusic.ui.screens.player

import android.media.AudioTrack
import android.media.AudioManager
import android.media.AudioFormat
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import it.vfsfitvnm.vimusic.together.WestTogether
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import it.vfsfitvnm.vimusic.LocalPlayerServiceBinder
import it.vfsfitvnm.vimusic.sharing.*
import kotlinx.coroutines.*
import java.io.File

@Composable
private fun MomentButton(label: String, selected: Boolean = false, action: () -> Unit) {
    BasicText(label,style=TextStyle(color=Color.White,fontSize=13.sp,fontWeight=FontWeight.SemiBold),
        modifier=Modifier.clip(RoundedCornerShape(22.dp))
            .background(if(selected) Color(0xffc32952) else Color(0xff2a272e))
            .clickable(onClick=action).padding(horizontal=12.dp,vertical=13.dp))
}

private fun stamp(ms: Long) = java.lang.String.format(java.util.Locale.ROOT,"%d:%02d.%d",
    ms/60000,ms/1000%60,ms%1000/100)

@Composable
internal fun MomentEditor(item: MediaItem, player: Player, close: ()->Unit) {
    val context = LocalContext.current
    val binder = LocalPlayerServiceBinder.current
    val scope = rememberCoroutineScope()
    val position = remember { player.currentPosition.coerceAtLeast(0) }
    val view = LocalView.current
    var focused by remember { mutableStateOf(view.hasWindowFocus()) }
    var duration by remember { mutableStateOf(player.duration.takeIf { it>0 } ?: (position+15000L)) }
    val length = minOf(15000L,duration)
    val last = duration-length
    var start by remember { mutableStateOf(minOf(position,last)) }
    LaunchedEffect(player) {
        while(player.duration<=0) delay(300)
        duration=player.duration
        start=minOf(start,duration-minOf(15000L,duration))
    }
    var scanning by remember { mutableStateOf(false) }
    var overview by remember { mutableStateOf<FloatArray?>(null) }
    var highlight by remember { mutableStateOf<Long?>(null) }
    var style by remember { mutableStateOf(0) }
    var picture by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    var progress by remember { mutableStateOf(-1) }
    var result by remember { mutableStateOf<File?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var play by remember { mutableStateOf(true) }
    var tick by remember { mutableStateOf(0) }
    val direct = remember(player,item) { player.currentMediaItem?.mediaId==item.mediaId && !WestTogether.active }
    var widthPx by remember { mutableStateOf(1) }
    val scroll = rememberScrollableState { dx ->
        val old = start
        start = momentScroll(old,dx,widthPx,length,duration)
        if(start==old) 0f else dx
    }
    val dragging = scroll.isScrollInProgress
    var preparing by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf(0) }
    var previewFailed by remember(start) { mutableStateOf(false) }
    val live = remember(start) { FloatArray(72) }
    var pulse by remember(start) { mutableStateOf(0) }
    var fraction by remember(start) { mutableStateOf(0f) }
    val history = remember(duration) { FloatArray((duration/200).coerceIn(1,108000).toInt()+1) }
    var requested by remember { mutableStateOf<Long?>(null) }
    fun notice(s: String) = Toast.makeText(context,s,Toast.LENGTH_SHORT).show()
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { uri ->
        val file = result
        if(uri!=null && file!=null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openOutputStream(uri)).use { dest ->
                        file.inputStream().use { it.copyTo(dest) }
                    }
                }
                notice("Video saved")
            } catch(_: java.io.IOException) { notice("Could not save video") }
            catch(_: SecurityException) { notice("Choose another destination") }
        }
    }
    DisposableEffect(player,view) {
        val resume = player.playWhenReady
        if(!direct && resume && !WestTogether.active) player.pause()
        val listener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused=it }
        view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
        onDispose {
            if(view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
            if(!WestTogether.active && player.currentMediaItem?.mediaId==item.mediaId) {
                if(direct) {
                    player.pause()
                    player.seekTo(position)
                }
                if(resume && focused) player.play()
            }
        }
    }
    LaunchedEffect(item,style) {
        picture = null
        picture = withContext(Dispatchers.IO) {
            val art = SongShareCard.loadArtwork(context,item.mediaMetadata.artworkUri?.toString())
            ImmersivePoster.draw(context,item,art,style,false)
        }
    }
    val sound = remember(item,start,binder) { mutableStateOf<Pair<ShortArray,Int>?>(null) }
    var levels by remember(start) { mutableStateOf(floatArrayOf(0f)) }
    val clip = sound.value
    val playing = play && focused && progress<0 && result==null && !dragging && !preparing
    val usePlayer = direct && !WestTogether.active && clip==null
    // Stream directly from the already prepared player. Scrubbing only seeks on release.
    DisposableEffect(player,usePlayer) {
        if(usePlayer) binder?.subscribeStudioMeter()
        onDispose {
            if(usePlayer) {
                binder?.unsubscribeStudioMeter()
                if(!WestTogether.active && player.currentMediaItem?.mediaId==item.mediaId) player.pause()
            }
        }
    }
    LaunchedEffect(usePlayer,playing,start,length,retry) {
        if(!usePlayer || player.currentMediaItem?.mediaId!=item.mediaId) return@LaunchedEffect
        if(!playing) {
            player.pause()
            return@LaunchedEffect
        }
        if(requested!=start || player.currentPosition !in start until start+length) {
            if(kotlin.math.abs(player.currentPosition-start)>120) player.seekTo(start)
            requested=start
        }
        if(player.playerError!=null || player.playbackState==Player.STATE_IDLE) player.prepare()
        player.play()
        var previous: FloatArray? = null
        while(player.currentMediaItem?.mediaId==item.mediaId && !WestTogether.active) {
            if(player.playerError!=null) {
                previewFailed=true
                break
            }
            val pos=player.currentPosition
            if(pos>=start+length-(if(start+length>=duration) 100L else 15L) || player.playbackState==Player.STATE_ENDED) {
                player.seekTo(start)
                player.play()
            }
            fraction=((pos-start).toFloat()/length).coerceIn(0f,1f)
            val samples=binder?.studioMeterSnapshot()
            if(player.isPlaying && samples!=null && samples.isNotEmpty() && previous!==samples) {
                previous=samples
                live.copyInto(live,0,3)
                for(i in 0..2) {
                    var sum=0f
                    val a=i*samples.size/3
                    val b=(i+1)*samples.size/3
                    for(j in a until b) sum+=samples[j]
                    live[69+i]=kotlin.math.sqrt((sum/maxOf(1,b-a)).coerceIn(0f,1f))
                }
                val bucket=(pos/200).toInt().coerceIn(0,history.lastIndex)
                history[bucket]=maxOf(history[bucket],live[71])
                pulse++
            }
            delay(25)
        }
    }
    suspend fun readSelection(at: Long, full: Boolean): Pair<ShortArray,Int> {
        val cache=checkNotNull(binder).cache
        return withContext(Dispatchers.IO) {
            val audio=if(full) MomentAudio.load(context,item,cache) else MomentAudio.window(context,item,cache,at)
            try {
                val from=if(full || audio.duration>15000) at else 0L
                check(audio.duration-from>=length-250L)
                audio.clip(from) to audio.rate
            } finally { audio.file.delete() }
        }
    }
    // Keep a separate preview for sessions where seeking the shared queue would affect others.
    LaunchedEffect(item,start,dragging,binder,retry,usePlayer) {
        if(usePlayer || dragging || sound.value!=null || binder==null || preparing) return@LaunchedEffect
        delay(150)
        try {
            val selected=readSelection(start,false)
            levels=MomentVideo.meter(selected.first,selected.second)
            sound.value=selected
        } catch(e: CancellationException) { throw e }
        catch(_: Exception) { previewFailed=true }
    }
    LaunchedEffect(scanning) {
        if(!scanning) return@LaunchedEffect
        try {
            val cache = checkNotNull(binder).cache
            val analysis = withContext(Dispatchers.IO) {
                val full = MomentAudio.load(context,item,cache)
                try { full.suggestion() to full.levels } finally { full.file.delete() }
            }
            highlight=analysis.first
            overview=analysis.second
            if(!preparing && progress<0 && result==null) start=minOf(analysis.first,last)
        } catch(e: CancellationException) { throw e }
        catch(_: Exception) { notice("Highlight unavailable") }
        finally { scanning=false }
    }
    LaunchedEffect(clip,playing) {
        if(clip==null) return@LaunchedEffect
        tick = 0
        try {
            val (pcm,rate) = clip
            if(!playing) return@LaunchedEffect
            val track = AudioTrack(AudioManager.STREAM_MUSIC,rate,AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,pcm.size*2,AudioTrack.MODE_STATIC)
            try {
                check(track.write(pcm,0,pcm.size)==pcm.size)
                check(track.setLoopPoints(0,pcm.size,-1)==AudioTrack.SUCCESS)
                track.play()
                while(true) {
                    tick = (track.playbackHeadPosition.toLong()*60/rate).toInt().coerceAtLeast(0)%levels.size
                    fraction=tick.toFloat()/levels.size
                    delay(33)
                }
            } finally { track.release() }
        } catch(e: CancellationException) { throw e }
        catch(_: Exception) { notice("Preview unavailable") }
    }
    val file = result
    Column(Modifier.fillMaxSize().background(Color(0xff121115)).systemBarsPadding().padding(12.dp),
        horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically) {
            MomentButton(if(file==null) "Close" else "Edit") { if(file==null) close() else result=null }
            BasicText("WEST Moments",style=TextStyle(color=Color.White,fontSize=17.sp,fontWeight=FontWeight.Bold))
            if(file==null && progress<0 && !preparing) MomentButton(if(previewFailed) "Retry" else if(play) "Pause" else "Play") {
                if(previewFailed) { previewFailed=false; retry++; play=true } else play=!play
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.Center) {
            picture?.let { bitmap ->
                Box(Modifier.aspectRatio(9f/16f).clip(RoundedCornerShape(12.dp))) {
                    Image(bitmap.asImageBitmap(),"Story preview",Modifier.fillMaxSize())
                    Canvas(Modifier.fillMaxSize()) {
                        val mid = size.height*1368/1920
                        for(i in 0..71) {
                            val x = size.width*(203f+9.5f*i)/1080
                            val level=if(clip==null) { if(pulse==0) 0f else live[i] }
                                else levels[(tick+i-71+levels.size*4)%levels.size]
                            val h = size.width*(.003f+.044f*level)
                            drawLine((if(style==1) Color.White else Color(0xff251e1a)).copy(alpha=(230-i)/255f),
                                Offset(x,mid-h),Offset(x,mid+h),size.width*.005f,StrokeCap.Round)
                        }
                    }
                }
            }
        }
        Column(Modifier.heightIn(max=280.dp).verticalScroll(rememberScrollState()),
            horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
            when {
                preparing -> BasicText(error ?: "Preparing selected audio…",style=TextStyle(color=Color.White))
                progress>=0 -> BasicText("Rendering video  $progress%",style=TextStyle(color=Color.White))
                file!=null -> {
                    MomentButton("Instagram Story",true) {
                        try { MomentVideo.share(context,file,true) } catch(_: Exception) { notice("Save and share from Gallery") }
                    }
                    Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        MomentButton("Save video") { save.launch("WEST-Moment.mp4") }
                        MomentButton("Other apps") {
                            try { MomentVideo.share(context,file,false) } catch(_: Exception) { notice("Sharing unavailable") }
                        }
                    }
                }
                else -> {
                    Row(horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                        listOf("Classic","Midnight","Vintage").forEachIndexed { i,label ->
                            MomentButton(label,i==style) { style=i }
                        }
                    }
                    BasicText(stamp(start)+"  –  "+stamp(start+length)+"    /    "+stamp(duration),
                        style=TextStyle(color=Color.White,fontSize=14.sp))
                    Canvas(Modifier.fillMaxWidth().height(58.dp)
                        .semantics { contentDescription="Scroll clip waveform" }
                        .onSizeChanged { widthPx=maxOf(1,it.width) }
                        .scrollable(scroll,Orientation.Horizontal)
                        .pointerInput(duration) { detectTapGestures {
                            start=momentScroll(start,size.width/2f-it.x,size.width,length,duration)
                        } }) {
                        val width=size.width*.40f
                        val left=(size.width-width)/2f
                        val inset=2.dp.toPx()
                        val box=Size(width,size.height-2*inset)
                        drawRoundRect(Color(0x553f1427),Offset(left,inset),box,CornerRadius(9.dp.toPx()))
                        val step=length/75f
                        val first=kotlin.math.floor(start/step).toInt()-58
                        val all=overview
                        val rememberedPeaks=history
                        for(i in first..first+192) {
                            val time=i*step
                            if(time<0 || time>duration) continue
                            val x=left+(time-start)*width/length
                            if(x<0 || x>size.width) continue
                            val selected=x in left..left+width
                            val known=if(pulse>0 || !selected) rememberedPeaks[(time/200).toInt().coerceIn(0,history.lastIndex)] else 0f
                            val level=when {
                                all!=null -> all[(time/duration*all.size).toInt().coerceIn(0,all.lastIndex)]
                                selected && clip!=null -> levels[((x-left)/width*levels.size).toInt().coerceIn(0,levels.lastIndex)]
                                known>0f -> known
                                else -> if(i%5==0) .28f else .10f
                            }
                            val h=size.height*(.045f+.34f*level)
                            drawLine(if(selected) Color.White else Color(0xff88858d),
                                Offset(x,center.y-h),Offset(x,center.y+h),size.width/285,StrokeCap.Round)
                        }
                        drawRoundRect(Color(0xffff3863),Offset(left,inset),box,CornerRadius(9.dp.toPx()),
                            style=Stroke(2.dp.toPx()))
                        val cursor=left+width*fraction
                        drawLine(Color(0xffff3863),Offset(cursor,0f),Offset(cursor,size.height),2.dp.toPx())
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                        MomentButton("−0.5s") { start=maxOf(0L,start-500) }
                        MomentButton("Last 15s") { start=(position-length).coerceIn(0,last) }
                        MomentButton(if(scanning) "Cancel scan" else "Highlight") {
                            val best=highlight
                            if(best==null) scanning=!scanning else start=minOf(last,best)
                        }
                        MomentButton("+0.5s") { start=minOf(last,start+500) }
                    }
                    MomentButton(if(picture==null) "Loading artwork…" else "Create video",picture!=null) {
                        val bitmap=picture
                        if(bitmap!=null && progress<0 && !preparing && !dragging) {
                            val at=start
                            val selectedStyle=style
                            scanning=false
                            preparing=true
                            error=null
                            scope.launch {
                                try {
                                    val selected=clip ?: try {
                                        readSelection(at,false)
                                    } catch(e: CancellationException) { throw e }
                                    catch(_: Exception) {
                                        error="Trying saved or full audio…"
                                        readSelection(at,true)
                                    }
                                    ensureActive()
                                    if(start!=at) return@launch
                                    levels=MomentVideo.meter(selected.first,selected.second)
                                    sound.value=selected
                                    progress=0
                                    preparing=false
                                    result=withContext(Dispatchers.Default) {
                                        MomentVideo.render(context,bitmap,selectedStyle==1,selected.first,selected.second) { progress=it }
                                    }
                                } catch(e: CancellationException) { throw e }
                                catch(_: Exception) {
                                    notice(if(preparing) "Audio unavailable for export. Try downloading this track." else "Could not render video")
                                }
                                finally { preparing=false; progress=-1 }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun momentScroll(start: Long, dx: Float, pixels: Int, length: Long, duration: Long): Long {
    val movement=dx.toDouble()*length/(pixels.coerceAtLeast(1)*.40)
    return (start-movement).toLong().coerceIn(0L,maxOf(0L,duration-length))
}
