package com.example.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters

class BoltTypeConverters {
    @TypeConverter fun fromStatus(value: DownloadStatus): String = value.name
    @TypeConverter fun toStatus(value: String): DownloadStatus =
        runCatching { DownloadStatus.valueOf(value) }.getOrDefault(DownloadStatus.QUEUED)

    @TypeConverter fun fromLane(value: NetworkLane): String = value.name
    @TypeConverter fun toLane(value: String): NetworkLane =
        runCatching { NetworkLane.valueOf(value) }.getOrDefault(NetworkLane.NONE)

    @TypeConverter fun fromMediaKind(value: MediaKind): String = value.name
    @TypeConverter fun toMediaKind(value: String): MediaKind =
        runCatching { MediaKind.valueOf(value) }.getOrDefault(MediaKind.OTHER)

    @TypeConverter fun fromSourceKind(value: SourceKind): String = value.name
    @TypeConverter fun toSourceKind(value: String): SourceKind =
        runCatching { SourceKind.valueOf(value) }.getOrDefault(SourceKind.DIRECT)
}

@Database(
    entities = [DownloadEntity::class, ChunkEntity::class],
    version = 1,
    exportSchema = false,
)
@TypeConverters(BoltTypeConverters::class)
abstract class BoltFetchDatabase : RoomDatabase() {
    abstract fun downloadDao(): DownloadDao

    companion object {
        @Volatile
        private var INSTANCE: BoltFetchDatabase? = null

        fun getInstance(context: Context): BoltFetchDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    BoltFetchDatabase::class.java,
                    "boltfetch.db",
                ).fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
