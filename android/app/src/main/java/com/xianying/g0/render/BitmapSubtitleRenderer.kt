package com.xianying.g0.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.media.ExifInterface
import android.net.Uri
import kotlin.math.max

/** Composes a 720x1280 frame from a photo with the caption burned in via Canvas. */
object BitmapSubtitleRenderer {

    fun decodePhoto(context: Context, uri: Uri): Bitmap {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, bounds) }
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "PHOTO_DECODE_FAILED" }
        var sampleSize = 1
        while (bounds.outWidth / (sampleSize * 2) >= SegmentSpec.WIDTH &&
            bounds.outHeight / (sampleSize * 2) >= SegmentSpec.HEIGHT
        ) {
            sampleSize *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = resolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IllegalStateException("PHOTO_DECODE_FAILED")
        val orientation = resolver.openInputStream(uri).use { stream ->
            if (stream == null) {
                ExifInterface.ORIENTATION_NORMAL
            } else {
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }
        }
        return rotate(decoded, orientation)
    }

    private fun rotate(bitmap: Bitmap, orientation: Int): Bitmap {
        val degrees = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> return bitmap
        }
        val matrix = Matrix().apply { postRotate(degrees) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        if (rotated != bitmap) bitmap.recycle()
        return rotated
    }

    fun composeFrame(source: Bitmap, caption: String?): Bitmap {
        val frame = Bitmap.createBitmap(SegmentSpec.WIDTH, SegmentSpec.HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(frame)
        canvas.drawColor(Color.BLACK)
        val scale = max(
            SegmentSpec.WIDTH.toFloat() / source.width,
            SegmentSpec.HEIGHT.toFloat() / source.height,
        )
        val matrix = Matrix().apply {
            postScale(scale, scale)
            postTranslate(
                (SegmentSpec.WIDTH - source.width * scale) / 2f,
                (SegmentSpec.HEIGHT - source.height * scale) / 2f,
            )
        }
        canvas.drawBitmap(source, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
        val text = caption?.trim().orEmpty()
        if (text.isNotEmpty()) drawCaption(canvas, text)
        return frame
    }

    private fun drawCaption(canvas: Canvas, text: String) {
        val layout = SubtitleGeometry.layout(text.length)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = layout.textSizePx
            textAlign = Paint.Align.CENTER
            setShadowLayer(6f, 0f, 2f, Color.BLACK)
        }
        val available = (SegmentSpec.WIDTH - 2 * SubtitleGeometry.SIDE_MARGIN_PX).toFloat()
        val measured = textPaint.measureText(text)
        if (measured > available) textPaint.textScaleX = available / measured
        val scrim = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 0, 0, 0) }
        val pad = 12f
        canvas.drawRoundRect(
            RectF(layout.leftPx - pad, layout.topPx - pad, layout.rightPx + pad, layout.bottomPx + pad),
            16f,
            16f,
            scrim,
        )
        val baseline = layout.bottomPx - textPaint.fontMetrics.descent
        canvas.drawText(text, SegmentSpec.WIDTH / 2f, baseline, textPaint)
    }
}

