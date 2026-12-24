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
    fun draw(context: Context, item: MediaItem, art: Bitmap?): Bitmap {
        val out = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val p = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val tint = art?.getPixel(art.width / 2, art.height / 2) ?: Color.rgb(167, 137, 154)
        val ink = Color.rgb(34, 28, 32)
        p.shader = LinearGradient(0f, 0f, 360f, 1920f,
            ColorUtils.blendARGB(tint, Color.WHITE, .68f),
            ColorUtils.blendARGB(tint, Color.rgb(255, 243, 221), .88f), Shader.TileMode.CLAMP)
        canvas.drawPaint(p)
        p.shader = null
        val logo = context.getDrawable(R.drawable.west_logo_wordmark_light)
        logo?.setBounds(364, 284, 716, 368)
        logo?.draw(canvas)
        val box = RectF(144f, 454f, 936f, 1246f)
        p.color = Color.WHITE
        p.setShadowLayer(48f, 0f, 20f, 0x46000000)
        canvas.drawRoundRect(box, 42f, 42f, p)
        p.clearShadowLayer()
        canvas.save()
        canvas.clipPath(Path().apply { addRoundRect(box, 42f, 42f, Path.Direction.CW) })
        if (art != null) {
            val side = minOf(art.width, art.height)
            val x = (art.width - side) / 2
            val y = (art.height - side) / 2
            canvas.drawBitmap(art, Rect(x, y, x + side, y + side), box, p)
        } else {
            context.getDrawable(R.drawable.west_launcher_foreground)?.apply {
                setBounds(144, 454, 936, 1246)
                draw(canvas)
            }
        }
        canvas.restore()
        val random = kotlin.random.Random(item.mediaId.hashCode())
        p.strokeWidth = 6f
        p.strokeCap = Paint.Cap.ROUND
        repeat(72) { i ->
            val h = 7f + random.nextFloat() * 41f
            val x = 149f + 11f * i
            p.color = ColorUtils.setAlphaComponent(ink, 225 - i)
            canvas.drawLine(x, 1350f - h, x, 1350f + h, p)
        }
        p.textAlign = Paint.Align.CENTER
        fun line(value: CharSequence?, y: Float, size: Float, bold: Boolean) {
            p.textSize = size
            p.color = if (bold) ink else ColorUtils.setAlphaComponent(ink, 182)
            p.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            val text = TextUtils.ellipsize(value?.toString().orEmpty(), p, 870f, TextUtils.TruncateAt.END)
            canvas.drawText(text.toString(), 540f, y, p)
        }
        line(item.mediaMetadata.title, 1510f, 62f, true)
        line(item.mediaMetadata.artist, 1586f, 43f, false)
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
