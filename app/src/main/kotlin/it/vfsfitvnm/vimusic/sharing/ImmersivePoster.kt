package it.vfsfitvnm.vimusic.sharing

import android.content.*
import android.graphics.*
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import androidx.media3.common.MediaItem
import it.vfsfitvnm.vimusic.R
import kotlinx.coroutines.*
import java.io.File

internal object ImmersivePoster {
    fun draw(context: Context, item: MediaItem, art: Bitmap?, style: Int = 0, wave: Boolean = true): Bitmap {
        val out = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val random = kotlin.random.Random(item.mediaId.hashCode())
        val palette = art?.let { Bitmap.createScaledBitmap(it, 6, 9, true) }
        val pixels = IntArray(540 * 960)
        val wash = when (style) { 1 -> 0xff08081d.toInt(); 2 -> 0xffefbc7c.toInt(); else -> 0xffffefda.toInt() }
        val colors = IntArray(54) { i ->
            val c = palette?.getPixel(i % 6, i / 6) ?: 0xff988897.toInt()
            ColorUtils.blendARGB(c, wash, when(style) { 1 -> .78f; 2 -> .64f; else -> .59f })
        }
        fun smooth(t: Float) = t*t*(3f-2f*t)
        for (y in 0 until 960) {
            val v = y / 120f
            val row = v.toInt() * 6
            val strip = IntArray(6) { i -> ColorUtils.blendARGB(colors[row+i],colors[row+i+6],smooth(v%1f)) }
            for (x in 0 until 540) {
                val u = x/108f
                val a = u.toInt()
                val c = ColorUtils.blendARGB(strip[a],strip[a+1],smooth(u%1f))
                val dx = x/270f-1f
                val dy = y/480f-1f
                val d = (random.nextFloat() * 2 - 1) * (if(style==2) 16 else 9) + 9 - 16*(dx*dx+dy*dy)
                pixels[y*540+x] = Color.rgb((Color.red(c)+d).toInt().coerceIn(0,255),
                    (Color.green(c)+d).toInt().coerceIn(0,255),(Color.blue(c)+d).toInt().coerceIn(0,255))
            }
        }
        val bg = Bitmap.createBitmap(pixels,540,960,Bitmap.Config.ARGB_8888)
        canvas.drawBitmap(bg,null,Rect(0,0,1080,1920),p)
        bg.recycle()
        val ink = if(style==1) Color.WHITE else 0xff251e1a.toInt()
        val logo = context.getDrawable(R.drawable.west_logo_wordmark_light)?.mutate()
        if(style==1) logo?.setTint(Color.WHITE)
        logo?.setBounds(340, 389, 740, 485)
        logo?.draw(canvas)
        val box = RectF(198f, 577f, 882f, 1261f)
        p.color = 0xfff7ead6.toInt()
        p.setShadowLayer(62f, 0f, 26f, 0x63000000)
        canvas.drawRoundRect(box, 22f, 22f, p)
        p.clearShadowLayer()
        canvas.save()
        canvas.clipPath(Path().apply { addRoundRect(box, 22f, 22f, Path.Direction.CW) })
        if (art != null) {
            val side = minOf(art.width, art.height)
            val x = (art.width - side) / 2
            val y = (art.height - side) / 2
            canvas.drawBitmap(art, Rect(x, y, x + side, y + side), box, p)
        } else {
            context.getDrawable(R.drawable.west_launcher_foreground)?.apply {
                setBounds(198, 577, 882, 1261)
                draw(canvas)
            }
        }
        canvas.restore()
        if (wave) {
            p.strokeWidth = 5.6f
            p.strokeCap = Paint.Cap.ROUND
            repeat(72) { i ->
                val h = 4f + (16f + 32f * kotlin.math.sin(i * .191f).let { it * it }) * (.3f + .7f*random.nextFloat())
                val x = 203f + 9.5f*i
                p.color = ColorUtils.setAlphaComponent(ink,232-i)
                canvas.drawLine(x,1368f-h,x,1368f+h,p)
            }
        }
        return out
    }

    suspend fun export(context: Context, item: MediaItem, story: Boolean, destination: Uri?) {
        val uri = withContext(Dispatchers.IO) {
            val art = SongShareCard.loadArtwork(context, item.mediaMetadata.artworkUri?.toString())
            val bitmap = draw(context, item, art)
            val resolver = context.contentResolver
            val name = "WEST-${System.currentTimeMillis()}.jpg"
            try {
                val file = if (story) File(context.cacheDir, "shared").let { dir ->
                    dir.mkdirs()
                    File(dir, name)
                } else null
                val target = when {
                    file != null -> FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                    destination != null -> destination
                    Build.VERSION.SDK_INT >= 29 -> checkNotNull(resolver.insert(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, name)
                            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/WEST")
                            put(MediaStore.Images.Media.IS_PENDING, 1)
                        }))
                    else -> error("Choose a destination")
                }
                try {
                    (file?.outputStream() ?: checkNotNull(resolver.openOutputStream(target))).use {
                        check(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it))
                    }
                    if (!story && destination == null && Build.VERSION.SDK_INT >= 29) {
                        check(resolver.update(target, ContentValues().apply {
                            put(MediaStore.Images.Media.IS_PENDING, 0)
                        }, null, null) > 0)
                    }
                    target
                } catch (e: Exception) {
                    if (file != null) file.delete() else if (destination == null) resolver.delete(target, null, null)
                    throw e
                }
            } finally { bitmap.recycle() }
        }
        if (story) {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("WEST poster", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val instagram = Intent("com.instagram.share.ADD_TO_STORY").apply {
                setPackage("com.instagram.android")
                setDataAndType(uri, "image/jpeg")
                clipData = send.clipData
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(send, "Share WEST poster").apply {
                putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(instagram))
            })
        }
    }
}
