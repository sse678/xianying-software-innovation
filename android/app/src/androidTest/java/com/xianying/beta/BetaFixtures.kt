package com.xianying.beta

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.provider.MediaStore
import com.xianying.beta.data.db.AssetEntity
import com.xianying.beta.data.scan.ScanReconciler
import java.io.File
import java.io.FileOutputStream

/** androidTest 共用夹具：真实照片文件与真实 MediaStore 行，禁止内存假数据替代。 */
object BetaFixtures {

    fun createPhotoFile(dir: File, index: Int): File {
        dir.mkdirs()
        val bitmap = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(30 + index * 15 % 200, 70, 130))
        val paint = Paint().apply { color = Color.WHITE; textSize = 96f }
        canvas.drawText("fixture-" + index, 120f, 600f, paint)
        val file = File(dir, "photo-" + index + ".jpg")
        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bitmap.recycle()
        return file
    }

    fun insertPhoto(context: Context, file: File, dateTakenMs: Long? = null): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/xianying-test")
            put(MediaStore.Images.Media.IS_PENDING, 1)
            if (dateTakenMs != null) put(MediaStore.Images.Media.DATE_TAKEN, dateTakenMs)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = context.contentResolver.insert(collection, values)
            ?: throw IllegalStateException("fixture insert failed")
        context.contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        context.contentResolver.update(uri, values, null, null)
        return uri
    }

    fun mediaStoreId(uri: Uri): Long = ContentUris.parseId(uri)

    /** 返回该行是否删除成功；失败由调用方计数并断言，不再静默吞异常。 */
    fun deleteQuietly(context: Context, uri: Uri): Boolean {
        return try { context.contentResolver.delete(uri, null, null) > 0 } catch (_: Exception) { false }
    }

    fun assetEntity(
        id: String,
        sourceUri: String,
        dateMs: Long,
        sizeBytes: Long,
        indexState: String = "INDEXED",
    ): AssetEntity = AssetEntity(
        id = id,
        sourceUri = sourceUri,
        dateModified = dateMs,
        sizeBytes = sizeBytes,
        type = "PHOTO",
        dateMs = dateMs,
        latitude = null,
        longitude = null,
        qualityScore = 1f,
        durationMs = 0,
        width = 1600,
        height = 1200,
        fingerprint = ScanReconciler.fingerprint(sourceUri, dateMs, sizeBytes),
        eventId = null,
        indexState = indexState,
        accessScope = "FULL",
    )
}
