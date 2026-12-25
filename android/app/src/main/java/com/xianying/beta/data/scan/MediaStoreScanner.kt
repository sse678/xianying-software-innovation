package com.xianying.beta.data.scan

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import com.xianying.beta.data.db.AccessScope
import com.xianying.beta.data.db.AssetEntity

/**
 * MediaStore 分页扫描：_ID 断点 + DATE_MODIFIED 窗口。
 * API 30+ 用 QueryArgs Bundle，API 29 用 sortOrder LIMIT。
 * 断点由调用方（MediaSyncWorker）按页持久化到 sync_state。
 */
class MediaStoreScanner(private val context: Context) {

    data class Page(val assets: List<AssetEntity>, val lastMediaStoreId: Long, val maxModifiedMs: Long)

    // LATITUDE/LONGITUDE 在 API 29 弃用但仍可查；需 ACCESS_MEDIA_LOCATION 授权，否则系统返回脱敏空值。
    @Suppress("DEPRECATION")
    fun scanPage(query: ScanQuery, accessScope: AccessScope): Page {
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.Files.FileColumns.DATE_MODIFIED,
            MediaStore.Files.FileColumns.SIZE,
            MediaStore.Files.FileColumns.DATE_TAKEN,
            MediaStore.Files.FileColumns.WIDTH,
            MediaStore.Files.FileColumns.HEIGHT,
            MediaStore.Files.FileColumns.DURATION,
            MediaStore.Images.ImageColumns.LATITUDE,
            MediaStore.Images.ImageColumns.LONGITUDE,
        )
        val collection = MediaStore.Files.getContentUri("external")
        val cursor = if (Build.VERSION.SDK_INT >= 30) {
            val args = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, query.selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, query.args.toTypedArray())
                putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, query.sortOrder)
                putInt(ContentResolver.QUERY_ARG_LIMIT, query.pageSize)
            }
            context.contentResolver.query(collection, projection, args, null)
        } else {
            @Suppress("DEPRECATION")
            context.contentResolver.query(
                collection,
                projection,
                query.selection,
                query.args.toTypedArray(),
                query.sortOrder + " LIMIT " + query.pageSize,
            )
        } ?: throw IllegalStateException("SCAN_QUERY_FAILED")
        return cursor.use { readPage(it, accessScope) }
    }

    @Suppress("DEPRECATION")
    private fun readPage(cursor: Cursor, accessScope: AccessScope): Page {
        val assets = mutableListOf<AssetEntity>()
        var lastId = -1L
        var maxModifiedMs = 0L
        val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
        val typeColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE)
        val modifiedColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_MODIFIED)
        val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
        val takenColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DATE_TAKEN)
        val widthColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.WIDTH)
        val heightColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.HEIGHT)
        val durationColumn = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.DURATION)
        val latColumn = cursor.getColumnIndex(MediaStore.Images.ImageColumns.LATITUDE)
        val lonColumn = cursor.getColumnIndex(MediaStore.Images.ImageColumns.LONGITUDE)
        while (cursor.moveToNext()) {
            val id = cursor.getLong(idColumn)
            val modifiedSec = cursor.getLong(modifiedColumn)
            val asset = ScanRowMapper.map(
                mediaStoreId = id,
                mediaType = cursor.getInt(typeColumn),
                dateModifiedSec = modifiedSec,
                sizeBytes = cursor.getLong(sizeColumn),
                dateTakenMs = cursor.getLong(takenColumn),
                width = cursor.getInt(widthColumn),
                height = cursor.getInt(heightColumn),
                durationMs = cursor.getLong(durationColumn),
                latitude = if (latColumn >= 0 && !cursor.isNull(latColumn)) cursor.getDouble(latColumn) else null,
                longitude = if (lonColumn >= 0 && !cursor.isNull(lonColumn)) cursor.getDouble(lonColumn) else null,
                accessScope = accessScope,
            )
            assets.add(asset)
            lastId = id
            maxModifiedMs = maxOf(maxModifiedMs, modifiedSec * 1000)
        }
        return Page(assets, lastId, maxModifiedMs)
    }
}
