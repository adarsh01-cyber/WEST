package it.vfsfitvnm.vimusic.ui.screens.player

import android.media.AudioTrack
import android.media.AudioManager
import android.media.AudioFormat
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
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
    var attempt by remember { mutableStateOf(0) }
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
        val resume = player.isPlaying
        if(resume) player.pause()
        val listener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused=it }
        view.viewTreeObserver.addOnWindowFocusChangeListener(listener)
        onDispose {
            if(view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
            if(resume && focused && player.currentMediaItem?.mediaId==item.mediaId) player.play()
        }
    }
    LaunchedEffect(item,style) {
        picture = null
        picture = withContext(Dispatchers.IO) {
            val art = SongShareCard.loadArtwork(context,item.mediaMetadata.artworkUri?.toString())
            ImmersivePoster.draw(context,item,art,style,false)
        }
    }
    val sound = remember(item,start,attempt,binder) { mutableStateOf<Pair<ShortArray,Int>?>(null) }
    var levels by remember(start,attempt) { mutableStateOf(floatArrayOf(0f)) }
    LaunchedEffect(item,start,attempt,binder) {
        error = null
        tick = 0
        delay(120)
        try {
            val cache = checkNotNull(binder).cache
            val prepared = withContext(Dispatchers.IO) {
                val audio = MomentAudio.window(context,item,cache,start)
                try {
                    val offset = if(android.os.Build.VERSION.SDK_INT<23 && audio.duration>15000) start else 0L
                    val pcm = audio.clip(offset)
                    Triple(pcm,audio.rate,MomentVideo.meter(pcm,audio.rate))
                } finally { audio.file.delete() }
            }
            levels=prepared.third
            sound.value=prepared.first to prepared.second
        } catch(e: CancellationException) { throw e }
        catch(_: Exception) { error="Clip unavailable" }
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
            if(progress<0 && result==null) start=minOf(analysis.first,last)
        } catch(e: CancellationException) { throw e }
        catch(_: Exception) { notice("Highlight unavailable") }
        finally { scanning=false }
    }
    val clip = sound.value
    val playing = play && focused && progress<0 && result==null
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
            if(file==null && progress<0) MomentButton(if(play) "Pause" else "Play") { play=!play }
        }
        Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.Center) {
            picture?.let { bitmap ->
                Box(Modifier.aspectRatio(9f/16f).clip(RoundedCornerShape(12.dp))) {
                    Image(bitmap.asImageBitmap(),"Story preview",Modifier.fillMaxSize())
                    Canvas(Modifier.fillMaxSize()) {
                        val mid = size.height*1368/1920
                        for(i in 0..71) {
                            val x = size.width*(203f+9.5f*i)/1080
                            val h = size.width*(.003f+.044f*levels[(tick+i-71+levels.size*4)%levels.size])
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
                    fun seek(f: Float) { start=(duration*f-length/2).toLong().coerceIn(0,last) }
                    Canvas(Modifier.fillMaxWidth().height(52.dp)
                        .pointerInput(duration) { detectTapGestures { seek(it.x/size.width) } }
                        .pointerInput(duration) { detectDragGestures { change,_ -> change.consume(); seek(change.position.x/size.width) } }) {
                        val left = start*size.width/duration
                        val width = length*size.width/duration
                        drawRoundRect(Color(0xffad2448),Offset(left,0f),Size(width,size.height),CornerRadius(7f))
                        for(i in 0 until 120) {
                            val x = size.width*(i+.5f)/120
                            val all = overview
                            val level = when {
                                all!=null -> all[i*all.size/120]
                                x in left..left+width && clip!=null ->
                                    levels[((x-left)/width*levels.size).toInt().coerceIn(0,levels.lastIndex)]
                                else -> if(i%5==0) .34f else .12f
                            }
                            val h = size.height*(.04f+.39f*level)
                            drawLine(if(x in left..left+width) Color.White else Color.Gray,
                                Offset(x,center.y-h),Offset(x,center.y+h),size.width/190,StrokeCap.Round)
                        }
                        val cursor = left+width*tick/levels.size
                        drawLine(Color.White,Offset(cursor,0f),Offset(cursor,size.height),3f)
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
                    MomentButton(when {
                        error!=null -> "Clip unavailable · Retry"
                        clip==null -> "Loading clip…"
                        picture==null -> "Loading artwork…"
                        else -> "Create video"
                    },clip!=null && picture!=null) {
                        if(error!=null) attempt++
                        val bitmap = picture
                        if(bitmap!=null && progress<0 && clip!=null) {
                            progress=0
                            scope.launch {
                                try {
                                    result=withContext(Dispatchers.Default) {
                                        MomentVideo.render(context,bitmap,style==1,clip.first,clip.second) { progress=it }
                                    }
                                } catch(e: CancellationException) { throw e }
                                catch(_: Exception) { notice("Could not render video on this device") }
                                finally { progress=-1 }
                            }
                        }
                    }
                }
            }
        }
    }
}
