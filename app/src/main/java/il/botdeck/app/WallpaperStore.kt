package il.botdeck.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.util.AtomicFile
import android.util.LruCache
import java.io.File
import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt

internal class WallpaperStore(context: Context) {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("chat_wallpapers", Context.MODE_PRIVATE)
    private val directory = File(app.filesDir, "chat_wallpapers")
    private val photos = object : LruCache<WallpaperChoice.Photo, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: WallpaperChoice.Photo, value: Bitmap) = value.allocationByteCount
    }

    fun globalChoice() = WallpaperChoice.resolve(null, preferences.getString(GLOBAL, null))
    fun chatChoice(chat: WallpaperChat) = WallpaperChoice.decode(preferences.getString(chat.preferenceKey, null))
    fun choiceFor(chat: WallpaperChat) = chatChoice(chat) ?: globalChoice()
    fun cachedPhoto(photo: WallpaperChoice.Photo): Bitmap? = photos.get(photo)
    fun loadPhoto(photo: WallpaperChoice.Photo): Bitmap? = cachedPhoto(photo) ?: synchronized(this) {
        cachedPhoto(photo) ?: BitmapFactory.decodeFile(File(directory, photo.name).path)?.also { photos.put(photo, it) }
    }

    @Synchronized fun setGlobal(choice: WallpaperChoice, bitmap: Bitmap?) = save(GLOBAL, choice, bitmap)
    @Synchronized fun setChat(chat: WallpaperChat, choice: WallpaperChoice?, bitmap: Bitmap?) =
        save(chat.preferenceKey, choice, bitmap)

    @Synchronized fun clearBot(botId: Long) {
        preferences.all.keys.filter { it.startsWith("chat_${botId}_") }.forEach { save(it, null, null) }
    }

    private fun save(key: String, choice: WallpaperChoice?, bitmap: Bitmap?) {
        val previous = WallpaperChoice.decode(preferences.getString(key, null))
        if (previous == choice) return
        val added = (choice as? WallpaperChoice.Photo)?.takeIf { bitmap != null }
        if (added != null && bitmap != null) {
            directory.mkdirs()
            val image = AtomicFile(File(directory, added.name))
            val stream = image.startWrite()
            try {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 90, stream)) throw IOException("Cannot encode wallpaper")
                image.finishWrite(stream)
            } catch (e: Exception) {
                image.failWrite(stream)
                throw e
            }
        }
        val edit = preferences.edit()
        if (choice == null) edit.remove(key) else edit.putString(key, choice.encode())
        if (!edit.commit()) {
            // SharedPreferences may already have updated its in-memory state. Keep both image
            // files so whichever preference version survives can still be resolved on restart.
            throw IOException("Cannot save wallpaper preference")
        }
        if (added != null && bitmap != null) photos.put(added, bitmap)
        if (previous is WallpaperChoice.Photo && preferences.all.values.none { it == previous.encode() }) {
            AtomicFile(File(directory, previous.name)).delete()
            photos.remove(previous)
        }
    }

    fun readGalleryPhoto(uri: Uri): Bitmap {
        // Only use the image explicitly picked by the user; never follow a file:// path.
        if (uri.scheme != "content") throw IOException("Expected a gallery image")
        val resolver = app.contentResolver
        if (Build.VERSION.SDK_INT >= 28) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                val size = scaled(info.size.width, info.size.height)
                decoder.setTargetSize(size.first, size.second)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        }
        fun input() = resolver.openInputStream(uri) ?: throw IOException("Cannot read image")
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        input().use { BitmapFactory.decodeStream(it, null, options) }
        val (width, height) = scaled(options.outWidth, options.outHeight)
        options.inJustDecodeBounds = false
        options.inPreferredConfig = Bitmap.Config.ARGB_8888
        options.inSampleSize = Integer.highestOneBit(
            max(options.outWidth / width, options.outHeight / height).coerceAtLeast(1)
        )
        val raw = input().use { BitmapFactory.decodeStream(it, null, options) } ?: throw IOException("Invalid image")
        val normalized = Bitmap.createScaledBitmap(raw, width, height, true)
        if (normalized !== raw) raw.recycle()
        val orientation = try {
            input().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
        } catch (_: IOException) { ExifInterface.ORIENTATION_NORMAL }
        val matrix = Matrix().apply {
            when (orientation) {
                2 -> setScale(-1f, 1f)
                3 -> setRotate(180f)
                4 -> setScale(1f, -1f)
                5 -> { setRotate(90f); postScale(-1f, 1f) }
                6 -> setRotate(90f)
                7 -> { setRotate(-90f); postScale(-1f, 1f) }
                8 -> setRotate(-90f)
            }
        }
        if (matrix.isIdentity) return normalized
        return Bitmap.createBitmap(normalized, 0, 0, width, height, matrix, true).also {
            if (it !== normalized) normalized.recycle()
        }
    }

    private fun scaled(width: Int, height: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) throw IOException("Invalid image dimensions")
        val factor = (MAX_EDGE.toDouble() / max(width, height)).coerceAtMost(1.0)
        return (width * factor).roundToInt().coerceAtLeast(1) to (height * factor).roundToInt().coerceAtLeast(1)
    }

    companion object {
        private const val GLOBAL = "global"
        private const val MAX_EDGE = 1600
    }
}

internal fun paletteWallpaper(index: Int, dark: Boolean): Drawable {
    val colors = BundledWallpaperPalettes.colors(index, dark)
    if (colors.size == 1) return ColorDrawable(colors[0] or 0xff000000.toInt())
    val edge = 40
    val pixels = IntArray(edge * edge)
    for (y in 0 until edge) for (x in 0 until edge) {
        val t = x.toFloat() / (edge - 1)
        val u = y.toFloat() / (edge - 1)
        var argb = 0xff000000.toInt()
        for (shift in intArrayOf(16, 8, 0)) {
            fun channel(corner: Int) = (colors[corner] shr shift) and 255
            val top = channel(0) * (1f - t) + channel(1) * t
            val bottom = channel(2) * (1f - t) + channel(3) * t
            argb = argb or ((top * (1f - u) + bottom * u).roundToInt() shl shift)
        }
        pixels[y * edge + x] = argb
    }
    return WallpaperBitmapDrawable(Bitmap.createBitmap(pixels, edge, edge, Bitmap.Config.ARGB_8888), crop = false)
}

internal class WallpaperBitmapDrawable(private val bitmap: Bitmap, private val crop: Boolean) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return
        dst.set(bounds)
        if (crop) {
            val scale = max(bounds.width().toFloat() / bitmap.width, bounds.height().toFloat() / bitmap.height)
            val w = bitmap.width * scale / 2f
            val h = bitmap.height * scale / 2f
            dst.set(bounds.exactCenterX() - w, bounds.exactCenterY() - h,
                bounds.exactCenterX() + w, bounds.exactCenterY() + h)
        }
        val save = canvas.save()
        canvas.clipRect(bounds)
        canvas.drawBitmap(bitmap, null, dst, paint)
        canvas.restoreToCount(save)
    }

    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
    @Suppress("DEPRECATION") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
