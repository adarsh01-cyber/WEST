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
    var sound by remember { mutableStateOf<MomentAudio?>(null) }
    var start by remember { mutableStateOf(0L) }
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
    LaunchedEffect(item,attempt,binder) {
        error = null
        var prepared: MomentAudio? = null
        try {
            val cache = checkNotNull(binder).cache
            withContext(Dispatchers.IO) { prepared=MomentAudio.load(context,item,cache) }
            val audio = checkNotNull(prepared)
            start = minOf(position,audio.last)
            sound = audio
            awaitCancellation()
        } catch(e: CancellationException) { throw e }
        catch(_: Exception) { error="Audio unavailable. Try downloading the song first." }
        finally { prepared?.file?.delete() }
    }
    val audio = sound
    var levels by remember { mutableStateOf(floatArrayOf(0f)) }
    val playing = play && focused && progress<0 && result==null
    LaunchedEffect(audio,start,playing) {
        if(audio==null) return@LaunchedEffect
        tick = 0
        delay(125)
        try {
            val pcm = withContext(Dispatchers.IO) { audio.clip(start) }
            levels = MomentVideo.meter(pcm,audio.rate)
            if(!playing) return@LaunchedEffect
            val track = AudioTrack(AudioManager.STREAM_MUSIC,audio.rate,AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,pcm.size*2,AudioTrack.MODE_STATIC)
            try {
                check(track.write(pcm,0,pcm.size)==pcm.size)
                check(track.setLoopPoints(0,pcm.size,-1)==AudioTrack.SUCCESS)
                track.play()
                while(true) {
                    tick = (track.playbackHeadPosition.toLong()*60/audio.rate).toInt().coerceAtLeast(0)%levels.size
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
            if(audio!=null && file==null && progress<0) MomentButton(if(play) "Pause" else "Play") { play=!play }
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
                error!=null -> {
                    BasicText(error.orEmpty(),style=TextStyle(color=Color.White))
                    MomentButton("Retry") { attempt++ }
                }
                audio==null -> BasicText("Preparing full song waveform…",style=TextStyle(color=Color.White))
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
                    BasicText(stamp(start)+"  –  "+stamp(start+audio.length)+"    /    "+stamp(audio.duration),
                        style=TextStyle(color=Color.White,fontSize=14.sp))
                    fun seek(f: Float) { start=(audio.duration*f-audio.length/2).toLong().coerceIn(0,audio.last) }
                    Canvas(Modifier.fillMaxWidth().height(52.dp)
                        .pointerInput(audio) { detectTapGestures { seek(it.x/size.width) } }
                        .pointerInput(audio) { detectDragGestures { change,_ -> change.consume(); seek(change.position.x/size.width) } }) {
                        val left = start*size.width/audio.duration
                        val width = audio.length*size.width/audio.duration
                        drawRoundRect(Color(0xffad2448),Offset(left,0f),Size(width,size.height),CornerRadius(7f))
                        for(i in 0 until 120) {
                            val x = size.width*(i+.5f)/120
                            val h = size.height*(.04f+.39f*audio.levels[i*audio.levels.size/120])
                            drawLine(if(x in left..left+width) Color.White else Color.Gray,
                                Offset(x,center.y-h),Offset(x,center.y+h),size.width/190,StrokeCap.Round)
                        }
                        val cursor = left+width*tick/levels.size
                        drawLine(Color.White,Offset(cursor,0f),Offset(cursor,size.height),3f)
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                        MomentButton("−0.5s") { start=maxOf(0L,start-500) }
                        MomentButton("Last 15s") { start=(position-audio.length).coerceIn(0,audio.last) }
                        MomentButton("Highlight") { start=audio.suggestion() }
                        MomentButton("+0.5s") { start=minOf(audio.last,start+500) }
                    }
                    MomentButton("Create video",true) {
                        val bitmap = picture
                        if(bitmap!=null && progress<0) {
                            progress=0
                            scope.launch {
                                try {
                                    result=withContext(Dispatchers.Default) {
                                        MomentVideo.render(context,bitmap,style==1,audio.clip(start),audio.rate) { progress=it }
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
