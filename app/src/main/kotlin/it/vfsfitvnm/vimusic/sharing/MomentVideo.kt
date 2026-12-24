package it.vfsfitvnm.vimusic.sharing

import android.content.*
import android.graphics.Bitmap
import android.media.*
import androidx.core.content.FileProvider
import java.io.File
import java.nio.ByteOrder
import kotlinx.coroutines.*
import kotlin.math.*

internal object MomentVideo {
    private const val EOS = MediaCodec.BUFFER_FLAG_END_OF_STREAM
    private class Packet(val bytes: ByteArray,val pts: Long,val flags: Int)
    private suspend fun encode(format: MediaFormat, feed: (MediaCodec,Int,Int)->Pair<Int,Long>,
        ready: (MediaFormat)->Unit, output: (Packet)->Unit) {
        val codec = MediaCodec.createEncoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
        try {
            codec.configure(format,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var end = false
            var index = 0
            var idle = 0
            while(true) {
                currentCoroutineContext().ensureActive()
                check(++idle<1500)
                val slot = if(end) -1 else codec.dequeueInputBuffer(5000)
                if(slot>=0) {
                    val (size,time) = feed(codec,slot,index++)
                    end = size==0
                    codec.queueInputBuffer(slot,0,size,time,if(end) EOS else 0)
                }
                val k = codec.dequeueOutputBuffer(info,5000)
                if(k==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) ready(codec.outputFormat)
                if(k<0) continue
                idle = 0
                if(info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val data = ByteArray(info.size)
                    checkNotNull(codec.getOutputBuffer(k)).get(data)
                    output(Packet(data,info.presentationTimeUs,info.flags and EOS.inv()))
                }
                codec.releaseOutputBuffer(k,false)
                if(info.flags and EOS != 0) break
            }
        } finally { codec.release() }
    }

    // Prepare the stationary artwork once. Only the luma under the meter changes per frame.
    private class Frame(art: Bitmap,val w: Int,val h: Int,val dark: Boolean) {
        val y = ByteArray(w*h)
        val u = ByteArray(w*h/4)
        val v = ByteArray(w*h/4)
        val stripe = h*1368/1920
        val radius = w/18
        val original: ByteArray
        init {
            val image = Bitmap.createScaledBitmap(art,w,h,true)
            val line = IntArray(w)
            for(row in 0 until h) {
                image.getPixels(line,0,w,0,row,w,1)
                for(x in line.indices) {
                    val c = line[x]
                    val r = c shr 16 and 255
                    val g = c shr 8 and 255
                    val b = c and 255
                    y[row*w+x] = (16+((66*r+129*g+25*b+128) shr 8)).toByte()
                    if(row%2==0 && x%2==0) {
                        val j = (row/2)*(w/2)+x/2
                        u[j] = (128+((-38*r-74*g+112*b+128) shr 8)).toByte()
                        v[j] = (128+((112*r-94*g-18*b+128) shr 8)).toByte()
                    }
                }
            }
            if(image!==art) image.recycle()
            original = y.copyOfRange((stripe-radius)*w,(stripe+radius+1)*w)
        }
        fun write(image: Image, levels: FloatArray, at: Int) {
            original.copyInto(y,(stripe-radius)*w)
            repeat(72) { i ->
                val level = levels[(at-71+i+levels.size)%levels.size]
                val extent = (w*(.003f+.044f*level)).toInt()
                val x = ((203+9.5*i)*w/1080).toInt()
                val width = max(1,w/380)
                for(row in -extent..extent) for(dx in -width..width) {
                    if(abs(row)==extent && abs(dx)==width) continue
                    val j = (stripe+row)*w+x+dx
                    val old = y[j].toInt() and 255
                    val opacity = 230-i
                    y[j] = ((old*(255-opacity)+(if(dark) 235 else 37)*opacity)/255).toByte()
                }
            }
            fun copy(plane: Image.Plane, data: ByteArray, cols: Int) {
                val dest = plane.buffer
                val base = dest.position()
                if(plane.pixelStride==1 && plane.rowStride==cols) dest.put(data)
                else for(row in 0 until data.size/cols) {
                    val p = base+row*plane.rowStride
                    if(plane.pixelStride==1) {
                        dest.position(p)
                        dest.put(data,row*cols,cols)
                    } else {
                        val stride = plane.pixelStride
                        for(col in 0 until cols) dest.put(p+col*stride,data[row*cols+col])
                    }
                }
            }
            val planes = image.planes
            copy(planes[0],y,w)
            copy(planes[1],u,w/2)
            copy(planes[2],v,w/2)
        }
    }

    fun meter(pcm: ShortArray, rate: Int): FloatArray {
        val step = rate/60
        val levels = FloatArray(max(1,pcm.size/step)) { i ->
            var power = 0.0
            for(j in i*step until (i+1)*step) power += pcm[j].toDouble()*pcm[j]
            sqrt(power/step).toFloat()
        }
        val peak = max(1f,levels.maxOrNull() ?: 1f)
        for(i in levels.indices) levels[i] = sqrt(levels[i]/peak)
        return levels
    }

    suspend fun render(context: Context, art: Bitmap, dark: Boolean, pcm: ShortArray, rate: Int,
        progress: (Int)->Unit): File {
        val dir = File(context.cacheDir,"shared").apply { mkdirs() }
        dir.listFiles()?.filter { it.name.startsWith("WEST-Moment-") && it.lastModified()<System.currentTimeMillis()-86400000 }?.forEach { it.delete() }
        val audio = java.util.ArrayDeque<Packet>()
        val aac = MediaFormat.createAudioFormat("audio/mp4a-latm",rate,1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE,MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE,128000)
        }
        var encoded: MediaFormat? = null
        var pos = 0
        encode(aac,{ codec,slot,_ ->
            val buf = checkNotNull(codec.getInputBuffer(slot)).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val n = minOf(buf.remaining(),1024,pcm.size-pos)
            val time = pos*1000000L/rate
            buf.put(pcm,pos,n)
            pos += n
            n*2 to time
        },{ encoded=it },{ if(it.pts>=0 && it.pts<pcm.size*1000000L/rate) audio.add(it) })
        check(audio.isNotEmpty())
        val levels = meter(pcm,rate)
        val frames = pcm.size*30/rate
        for(w in listOf(1080,720)) {
            val h = w*16/9
            val file = File.createTempFile("WEST-Moment-", ".mp4",dir)
            try {
                val frame = Frame(art,w,h,dark)
                val avc = MediaFormat.createVideoFormat("video/avc",w,h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT,MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                    setInteger(MediaFormat.KEY_BIT_RATE,if(w==1080) 6000000 else 3000000)
                    setInteger(MediaFormat.KEY_FRAME_RATE,30)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL,1)
                }
                val mux = MediaMuxer(file.path,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                try {
                    val queue = java.util.ArrayDeque(audio)
                    val a = mux.addTrack(checkNotNull(encoded))
                    var v = -1
                    fun write(track: Int,p: Packet) {
                        mux.writeSampleData(track,java.nio.ByteBuffer.wrap(p.bytes),MediaCodec.BufferInfo().apply {
                            set(0,p.bytes.size,p.pts,p.flags)
                        })
                    }
                    var written = 0
                    encode(avc,{ codec,slot,i ->
                        val pts = i*1000000L/30
                        if(i>=frames) 0 to pts else {
                            frame.write(checkNotNull(codec.getInputImage(slot)),levels,i*2)
                            if(i%5==0) progress(i*100/frames)
                            w*h*3/2 to pts
                        }
                    },{ v=mux.addTrack(it); mux.start() },{ packet ->
                        while(queue.isNotEmpty() && queue.peekFirst()!!.pts<=packet.pts) write(a,queue.removeFirst())
                        write(v,packet)
                        written++
                    })
                    check(written==frames)
                    while(queue.isNotEmpty()) write(a,queue.removeFirst())
                    mux.stop()
                } finally { mux.release() }
                return file
            } catch(e: Exception) {
                file.delete()
                if(e is CancellationException || w==720) throw e
            }
        }
        error("Video encoding unavailable")
    }

    fun share(context: Context,file: File,instagram: Boolean) {
        val uri = FileProvider.getUriForFile(context,context.packageName+".fileprovider",file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM,uri)
            clipData = ClipData.newRawUri("WEST Moment",uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if(instagram) {
            val story = Intent("com.instagram.share.ADD_TO_STORY").apply {
                setPackage("com.instagram.android")
                setDataAndType(uri,"video/mp4")
                clipData = send.clipData
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            try { context.startActivity(story); return } catch(_: ActivityNotFoundException) {
            } catch(_: SecurityException) { }
        }
        context.startActivity(Intent.createChooser(send,"Share WEST Moment"))
    }
}
