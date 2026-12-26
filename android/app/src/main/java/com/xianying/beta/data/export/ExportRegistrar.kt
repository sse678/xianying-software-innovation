package com.xianying.beta.data.export

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * 已校验成片的原子相册登记：IS_PENDING=1 插入 -> 复制并回读校验字节 -> IS_PENDING=0。
 * 发布返回值必须为 1 且回读长度/SHA-256 与源文件一致；任何失败都删除未完成条目。
 * 同名非 pending 条目会被复用覆盖（幂等重试，避免重复相册记录）。
 */
object ExportRegistrar {

    private val relativePath: String = Environment.DIRECTORY_MOVIES + "/Xianying"

    fun registerVerified(context: Context, verifiedFile: File, displayName: String): Uri {
        require(verifiedFile.isFile && verifiedFile.length() > 0) { "EXPORT_SOURCE_INVALID" }
        val resolver = context.contentResolver
        val expectedSize = verifiedFile.length()
        val expectedSha = sha256(verifiedFile)

        val existingUri = findExistingPublished(resolver, displayName)
        if (existingUri != null) {
            try {
                writeVerifyAndPublish(resolver, existingUri, verifiedFile, expectedSize, expectedSha)
                return existingUri
            } catch (reuseError: Exception) {
                // Existing entry may be stale or unwritable; remove it before falling back to a fresh insert.
                deleteQuietly(resolver, existingUri, reuseError)
            }
        }

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("EXPORT_INSERT_FAILED")
        try {
            writeVerifyAndPublish(resolver, uri, verifiedFile, expectedSize, expectedSha)
            return uri
        } catch (error: Exception) {
            deleteQuietly(resolver, uri, error)
            throw error
        }
    }

    private fun writeVerifyAndPublish(
        resolver: ContentResolver,
        uri: Uri,
        source: File,
        expectedSize: Long,
        expectedSha: String,
    ) {
        resolver.openOutputStream(uri, "w").use { output ->
            requireNotNull(output) { "EXPORT_STREAM_FAILED" }
            source.inputStream().use { input -> input.copyTo(output) }
        }
        val readBack = resolver.openInputStream(uri)?.use { digestStream(it) }
            ?: throw IllegalStateException(ExportIntegrityPolicy.EXPORT_READBACK_MISMATCH)
        if (!ExportIntegrityPolicy.isReadBackMatching(expectedSize, expectedSha, readBack.first, readBack.second)) {
            throw IllegalStateException(ExportIntegrityPolicy.EXPORT_READBACK_MISMATCH)
        }
        val publish = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
        val updated = resolver.update(uri, publish, null, null)
        if (!ExportIntegrityPolicy.isPublishSuccessful(updated)) {
            throw IllegalStateException(ExportIntegrityPolicy.EXPORT_PUBLISH_FAILED)
        }
    }

    private fun findExistingPublished(resolver: ContentResolver, displayName: String): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val projection = arrayOf(MediaStore.Video.Media._ID)
            val selection = "${MediaStore.Video.Media.DISPLAY_NAME} = ? AND " +
                "${MediaStore.Video.Media.RELATIVE_PATH} = ? AND ${MediaStore.Video.Media.IS_PENDING} = 0"
            val args = arrayOf(displayName, relativePath)
            resolver.query(collection, projection, selection, args, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID))
                    android.content.ContentUris.withAppendedId(collection, id)
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            // Query permission/provider issues must never block a fresh export.
            null
        }
    }

    private fun deleteQuietly(resolver: ContentResolver, uri: Uri, primary: Throwable) {
        try {
            resolver.delete(uri, null, null)
        } catch (cleanupError: Exception) {
            primary.addSuppressed(cleanupError)
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { updateDigest(digest, it) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun digestStream(input: InputStream): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val count = updateDigest(digest, input)
        return count to digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun updateDigest(digest: MessageDigest, input: InputStream): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
            total += read
        }
        return total
    }
}
