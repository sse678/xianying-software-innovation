package com.xianying.beta.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        AssetEntity::class,
        EmbeddingEntity::class,
        EventEntity::class,
        EventAssetRef::class,
        ProjectEntity::class,
        EdlEntity::class,
        ShotEntity::class,
        CaptionEvidenceEntity::class,
        SegmentEntity::class,
        RevisionSegmentRef::class,
        OutputEntity::class,
        SyncStateEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class XianyingDatabase : RoomDatabase() {
    abstract fun assetDao(): AssetDao
    abstract fun embeddingDao(): EmbeddingDao
    abstract fun eventDao(): EventDao
    abstract fun projectDao(): ProjectDao
    abstract fun edlDao(): EdlDao
    abstract fun segmentDao(): SegmentDao
    abstract fun outputDao(): OutputDao
    abstract fun syncStateDao(): SyncStateDao

    companion object {
        @Volatile
        private var instance: XianyingDatabase? = null

        fun create(context: Context): XianyingDatabase =
            Room.databaseBuilder(context, XianyingDatabase::class.java, "xianying.db").build()

        fun getInstance(context: Context): XianyingDatabase =
            instance ?: synchronized(this) {
                instance ?: create(context.applicationContext).also { instance = it }
            }
    }
}

