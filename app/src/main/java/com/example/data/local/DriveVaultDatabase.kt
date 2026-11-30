package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        TransferRecordEntity::class,
        SafetyIncidentEntity::class,
        StagedTransferEntity::class,
        PinnedVolumeEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class DriveVaultDatabase : RoomDatabase() {
    abstract fun transferRecordDao(): TransferRecordDao
    abstract fun safetyIncidentDao(): SafetyIncidentDao
    abstract fun stagedTransferDao(): StagedTransferDao
    abstract fun pinnedVolumeDao(): PinnedVolumeDao

    companion object {
        @Volatile
        private var instance: DriveVaultDatabase? = null

        fun getInstance(context: Context): DriveVaultDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    DriveVaultDatabase::class.java,
                    "drivevault_local.db"
                ).fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
