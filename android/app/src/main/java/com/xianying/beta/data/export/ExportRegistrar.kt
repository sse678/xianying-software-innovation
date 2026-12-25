package com.xianying.beta.data.export

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * 已校验成片的原子相册登记：IS_PENDING=1 插入 -> 复制校验字节 -> IS_PENDING=0。
 * 登记失败时删除未完成条目，不留半成品（BFD 输出规则）。
 */
object ExportRegistrar {

    fun registerVerified(context: Context, verifiedFile: File, displayName: String): Uri {
        require(verifiedFile.isFile && verifiedFile.length() > 0) { "EXPORT_SOURCE_INVALID" }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Xianying")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("EXPORT_INSERT_FAILED")
        try {
            resolver.openOutputStream(uri).use { output ->
                requireNotNull(output) { "EXPORT_STREAM_FAILED" }
                verifiedFile.inputStream().use { input -> input.copyTo(output) }
            }
            val publish = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            resolver.update(uri, publish, null, null)
            return uri
        } catch (error: Exception) {
            resolver.delete(uri, null, null)
            throw error
        }
    }
}
