package it.vfsfitvnm.vimusic.sharing

import android.content.Context
import android.media.*
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.Cache
import it.vfsfitvnm.vimusic.service.*
import java.io.File
import java.nio.ByteOrder
import kotlinx.coroutines.*
import kotlin.math.*

internal class MomentAudio(val file: File, val rate: Int, val levels: FloatArray, val count: Int) {
    val duration = count * 1000L / rate
    val length = minOf(duration, 15000L)
    val last = duration - length
    fun suggestion(): Long {
        val n = minOf(levels.size, 1500)
        var sum = 0.0
        var best = -1.0
        var start = 0
        for(i in levels.indices) {
            sum += levels[i]
            if(i >= n) sum -= levels[i-n]
            if(i >= n-1 && sum > best) {
                best = sum
                start = i-n+1
            }
        }
        return minOf(last,start*10L)
    }
    fun clip(ms: Long): ShortArray {
        val data = ByteArray((rate*length/1000).toInt()*2)
        java.io.RandomAccessFile(file,"r").use {
            it.seek(ms.coerceIn(0,last)*rate/1000*2)
            it.readFully(data)
        }
        val pcm = ShortArray(data.size/2)
        java.nio.ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
        val fade = minOf(rate/12,pcm.size/2)
        for(i in 0 until fade) {
            pcm[i] = (pcm[i]*i/fade).toShort()
            val j = pcm.lastIndex-i
            pcm[j] = (pcm[j]*i/fade).toShort()
        }
        return pcm
    }
    companion object {
        suspend fun load(context: Context, item: MediaItem, cache: Cache): MomentAudio {
            val src = File.createTempFile("moment", ".audio", context.cacheDir)
            val pcm = File.createTempFile("moment", ".pcm", context.cacheDir)
            try {
                val uri = item.localConfiguration?.uri
                if(uri?.scheme in listOf("content","file")) {
                    checkNotNull(context.contentResolver.openInputStream(checkNotNull(uri))).use { input ->
                        src.outputStream().use { output ->
                            val buf = ByteArray(65536)
                            while(true) {
                                currentCoroutineContext().ensureActive()
                                val n = input.read(buf)
                                if(n < 0) break
                                check(src.length()+n <= 100_000_000)
                                output.write(buf,0,n)
                            }
                        }
                    }
                } else {
                    val ds = AudioDataSource(cache,audioHttpFactory(),{ null },{ _,_,_ -> })
                    try {
                        ds.open(DataSpec.Builder().setUri(item.mediaId).setKey(item.mediaId).build())
                        src.outputStream().use { out ->
                            val buf = ByteArray(65536)
                            while(true) {
                                currentCoroutineContext().ensureActive()
                                val n = ds.read(buf,0,buf.size)
                                if(n < 0) break
                                check(src.length()+n <= 100_000_000)
                                out.write(buf,0,n)
                            }
                        }
                    } finally { ds.close() }
                }
                return decode(src,pcm)
            } catch(e: Throwable) {
                pcm.delete()
                throw e
            } finally { src.delete() }
        }

        suspend fun decode(src: File, pcm: File): MomentAudio {
            val reader = MediaExtractor()
            try {
                reader.setDataSource(src.path)
                val index = (0 until reader.trackCount).first {
                    reader.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true
                }
                reader.selectTrack(index)
                val format = reader.getTrackFormat(index)
                val codec = MediaCodec.createDecoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
                try {
                    codec.configure(format,null,null,0)
                    codec.start()
                    var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    var end = false
                    var count = 0
                    val levels = ArrayList<Float>()
                    val info = MediaCodec.BufferInfo()
                    var energy = 0.0
                    var idle = 0
                    pcm.outputStream().buffered().use { out ->
                        while(true) {
                            currentCoroutineContext().ensureActive()
                            check(++idle < 1000)
                            val slot = if(end) -1 else codec.dequeueInputBuffer(5000)
                            if(slot>=0) {
                                val n = reader.readSampleData(checkNotNull(codec.getInputBuffer(slot)),0)
                                end = n<0
                                codec.queueInputBuffer(slot,0,max(0,n),max(0L,reader.sampleTime),
                                    if(end) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                                if(!end) reader.advance()
                            }
                            val k = codec.dequeueOutputBuffer(info,5000)
                            if(k == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                val f = codec.outputFormat
                                rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                                check(channels in 1..8 && rate in 8000..96000)
                                check(!f.containsKey("pcm-encoding") || f.getInteger("pcm-encoding")==2)
                            }
                            if(k<0) continue
                            idle = 0
                            if(info.size>0) {
                                val samples = checkNotNull(codec.getOutputBuffer(k)).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                val bytes = ByteArray(samples.remaining()/channels*2)
                                var offset = 0
                                while(samples.remaining()>=channels) {
                                    var sample = 0
                                    repeat(channels) { sample += samples.get().toInt() }
                                    sample /= channels
                                    bytes[offset++] = sample.toByte()
                                    bytes[offset++] = (sample shr 8).toByte()
                                    energy += sample.toDouble()*sample
                                    count++
                                    if(count%(rate/100)==0) {
                                        levels.add(sqrt(energy/(rate/100)).toFloat())
                                        energy = 0.0
                                    }
                                }
                                check(count <= rate*1200)
                                out.write(bytes)
                            }
                            codec.releaseOutputBuffer(k,false)
                            if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                        }
                    }
                    check(count>=rate/2)
                    val peak = max(1f,levels.maxOrNull() ?: 1f)
                    return MomentAudio(pcm,rate,FloatArray(levels.size) { sqrt(levels[it]/peak) },count)
                } finally { codec.release() }
            } finally { reader.release() }
        }
    }
}
