package com.jio.procamera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ComposeShader
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

/**
 * Post-capture grading. Memory plan: max 2 full-size bitmaps alive at once
 * (decode capped at 2560 px long side), blur runs on a 1/4 size copy,
 * every temporary Bitmap is recycled immediately.
 */
object FilterProcessor {

    enum class Filter(val label: String) {
        NATURAL("Natural"), PORTRA("Kodak Portra"), CINETEAL("CineTeal"),
        FUJI("Fuji Vivid"), LEICA("Leica Mono"), VINTAGE("Vintage Matte")
    }

    data class Options(
        val filter: Filter, val bokeh: Boolean, val fx: Float, val fy: Float,
        val grain: Boolean, val vignette: Boolean, val watermark: String?
    )

    private const val MAX_SIDE = 2560
    private const val JPEG_QUALITY = 92

    fun needsProcessing(o: Options) =
        o.filter != Filter.NATURAL || o.bokeh || o.grain || o.vignette || o.watermark != null

    private fun contrast(c: Float): ColorMatrix {
        val t = 128f * (1f - c)
        return ColorMatrix(floatArrayOf(
            c, 0f, 0f, 0f, t,
            0f, c, 0f, 0f, t,
            0f, 0f, c, 0f, t,
            0f, 0f, 0f, 1f, 0f))
    }

    fun matrixFor(f: Filter): ColorMatrix? = when (f) {
        Filter.NATURAL -> null
        Filter.PORTRA -> ColorMatrix(floatArrayOf(
            1.08f, 0f, 0f, 0f, 6f,
            0f, 1.02f, 0f, 0f, 4f,
            0f, 0f, 0.90f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f)).also { it.postConcat(contrast(1.04f)) }
        Filter.CINETEAL -> ColorMatrix(floatArrayOf(
            1.12f, -0.04f, -0.08f, 0f, -6f,
            -0.04f, 1.02f, 0.06f, 0f, 2f,
            -0.10f, 0.10f, 1.15f, 0f, 6f,
            0f, 0f, 0f, 1f, 0f)).also { it.postConcat(contrast(1.08f)) }
        Filter.FUJI -> ColorMatrix().also { it.setSaturation(1.35f); it.postConcat(contrast(1.10f)) }
        Filter.LEICA -> ColorMatrix().also { it.setSaturation(0f); it.postConcat(contrast(1.30f)) }
        Filter.VINTAGE -> ColorMatrix().also {
            it.setSaturation(0.70f)
            it.postConcat(ColorMatrix(floatArrayOf(
                1.05f, 0f, 0f, 0f, 14f,
                0f, 1.00f, 0f, 0f, 10f,
                0f, 0f, 0.90f, 0f, 12f,
                0f, 0f, 0f, 1f, 0f)))
            it.postConcat(contrast(0.88f))
        }
    }

    fun filterFor(f: Filter): ColorMatrixColorFilter? = matrixFor(f)?.let { ColorMatrixColorFilter(it) }

    /** Returns the processed bitmap (caller must recycle) or throws OutOfMemoryError. */
    fun process(src: File, o: Options): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(src.absolutePath, bounds)
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE) sample *= 2
        var bm = BitmapFactory.decodeFile(
            src.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        ) ?: throw IllegalStateException("decode failed")

        val deg = when (ExifInterface(src.absolutePath)
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (deg != 0f) {
            val rotated = Bitmap.createBitmap(bm, 0, 0, bm.width, bm.height, Matrix().apply { postRotate(deg) }, true)
            bm.recycle()
            bm = rotated
        }

        val w = bm.width
        val h = bm.height
        val wf = w.toFloat()
        val hf = h.toFloat()
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        // 1) colour grade (draw source through ColorMatrix, then free source immediately)
        p.colorFilter = filterFor(o.filter)
        cv.drawBitmap(bm, 0f, 0f, p)
        bm.recycle()
        p.reset(); p.isAntiAlias = true

        // 2) radial bokeh: blur 1/4-size copy, composite through radial alpha mask (no extra full-size layer)
        if (o.bokeh) {
            val sw = max(16, w / 4)
            val sh = max(16, h / 4)
            val small = Bitmap.createScaledBitmap(out, sw, sh, true)
            val px = IntArray(sw * sh)
            small.getPixels(px, 0, sw, 0, 0, sw, sh)
            boxBlur(px, sw, sh, 6)
            boxBlur(px, sw, sh, 6)
            small.setPixels(px, 0, sw, 0, 0, sw, sh)
            val bs = BitmapShader(small, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            bs.setLocalMatrix(Matrix().apply { setScale(wf / sw, hf / sh) })
            val rg = RadialGradient(
                o.fx * wf, o.fy * hf, min(wf, hf) * 0.75f,
                intArrayOf(0x00000000, 0x00000000, 0xFF000000.toInt()),
                floatArrayOf(0f, 0.30f, 0.85f), Shader.TileMode.CLAMP)
            p.shader = ComposeShader(bs, rg, PorterDuff.Mode.DST_IN)
            p.isFilterBitmap = true
            cv.drawRect(0f, 0f, wf, hf, p)
            small.recycle()
            p.reset(); p.isAntiAlias = true
        }

        // 3) vignette
        if (o.vignette) {
            p.shader = RadialGradient(
                wf / 2, hf / 2, hypot(wf, hf) / 2f,
                intArrayOf(0x00000000, 0x00000000, 0xB0000000.toInt()),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            cv.drawRect(0f, 0f, wf, hf, p)
            p.reset(); p.isAntiAlias = true
        }

        // 4) film grain: 256x256 noise tile, repeated
        if (o.grain) {
            val tile = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
            val px = IntArray(256 * 256) {
                val v = Random.nextInt(256)
                (0x1E shl 24) or (v shl 16) or (v shl 8) or v
            }
            tile.setPixels(px, 0, 256, 0, 0, 256, 256)
            p.shader = BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            cv.drawRect(0f, 0f, wf, hf, p)
            tile.recycle()
            p.reset(); p.isAntiAlias = true
        }

        // 5) watermark stamp
        o.watermark?.let { text ->
            val ts = wf * 0.022f
            p.color = 0x66000000
            cv.drawRect(0f, hf - ts * 3.2f, wf, hf, p)
            p.color = 0xE6FFFFFF.toInt()
            p.textSize = ts
            p.textAlign = Paint.Align.CENTER
            p.letterSpacing = 0.1f
            p.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            cv.drawText(text, wf / 2f, hf - ts * 1.2f, p)
        }
        return out
    }

    // ---------- fast separable box blur on an IntArray (ARGB) ----------
    private fun boxBlur(px: IntArray, w: Int, h: Int, r: Int) {
        val tmp = IntArray(px.size)
        pass(px, tmp, w, h, r, true)
        pass(tmp, px, w, h, r, false)
    }

    private fun at(horiz: Boolean, line: Int, i: Int, w: Int) = if (horiz) line * w + i else i * w + line

    private fun pass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horiz: Boolean) {
        val len = if (horiz) w else h
        val lines = if (horiz) h else w
        val div = 2 * r + 1
        for (l in 0 until lines) {
            var sr = 0; var sg = 0; var sb = 0
            for (i in -r..r) {
                val c = src[at(horiz, l, i.coerceIn(0, len - 1), w)]
                sr += (c shr 16) and 255; sg += (c shr 8) and 255; sb += c and 255
            }
            for (i in 0 until len) {
                dst[at(horiz, l, i, w)] = (0xFF shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                val a = src[at(horiz, l, min(i + r + 1, len - 1), w)]
                val s = src[at(horiz, l, max(i - r, 0), w)]
                sr += ((a shr 16) and 255) - ((s shr 16) and 255)
                sg += ((a shr 8) and 255) - ((s shr 8) and 255)
                sb += (a and 255) - (s and 255)
            }
        }
    }

    // ---------- MediaStore saving (no storage permission needed on API 29+) ----------
    private fun newUri(ctx: Context): Uri? {
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "JPC_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/JioProCamera")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        return ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
    }

    private fun publish(ctx: Context, uri: Uri) {
        val cv = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
        ctx.contentResolver.update(uri, cv, null, null)
    }

    fun saveJpeg(ctx: Context, bmp: Bitmap): Uri? {
        val uri = newUri(ctx) ?: return null
        ctx.contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
        publish(ctx, uri)
        return uri
    }

    fun saveFile(ctx: Context, f: File): Uri? {
        val uri = newUri(ctx) ?: return null
        ctx.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
        publish(ctx, uri)
        return uri
    }
}
