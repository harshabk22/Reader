package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface TransferRecordDao {
    @Query("SELECT * FROM transfer_records ORDER BY timestampMillis DESC LIMIT 100")
    fun observeRecentTransfers(): Flow<List<TransferRecordEntity>>

    @Query("SELECT * FROM transfer_records WHERE status = 'IN_PROGRESS' ORDER BY timestampMillis DESC")
    suspend fun getIncompleteJournalEntries(): List<TransferRecordEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRecord(record: TransferRecordEntity): Long

    @Query(
        """
        UPDATE transfer_records 
        SET status = :status,
            transferredBytes = :transferredBytes,
            averageSpeedBytesPerSec = :speedBytesPerSec,
            sourceSha256 = :sourceSha256,
            destinationSha256 = :destinationSha256,
            detailMessage = :detailMessage
        WHERE id = :id
        """
    )
    suspend fun updateRecordOutcome(
        id: Long,
        status: String,
        transferredBytes: Long,
        speedBytesPerSec: Long,
        sourceSha256: String?,
        destinationSha256: String?,
        detailMessage: String
    )

    @Query("DELETE FROM transfer_records WHERE status != 'IN_PROGRESS'")
    suspend fun clearCompletedHistory()
}

@Dao
interface SafetyIncidentDao {
    @Query("SELECT * FROM safety_incidents ORDER BY timestampMillis DESC LIMIT 60")
    fun observeIncidents(): Flow<List<SafetyIncidentEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertIncident(incident: SafetyIncidentEntity): Long

    @Query("UPDATE safety_incidents SET resolved = 1 WHERE id = :id")
    suspend fun markResolved(id: Long)

    @Query("DELETE FROM safety_incidents")
    suspend fun clearAllIncidents()
}

@Dao
interface StagedTransferDao {
    @Query("SELECT * FROM staged_transfers ORDER BY addedTimestampMillis ASC")
    fun observeStagedTransfers(): Flow<List<StagedTransferEntity>>

    @Query("SELECT * FROM staged_transfers ORDER BY addedTimestampMillis ASC")
    suspend fun getAllStagedNow(): List<StagedTransferEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertStaged(item: StagedTransferEntity): Long

    @Query("DELETE FROM staged_transfers WHERE id = :id")
    suspend fun deleteStagedById(id: Long)

    @Query("DELETE FROM staged_transfers")
    suspend fun clearAllStaged()
}

@Dao
interface PinnedVolumeDao {
    @Query("SELECT * FROM pinned_volumes ORDER BY lastMountedMillis DESC")
    fun observePinnedVolumes(): Flow<List<PinnedVolumeEntity>>

    @Query("SELECT * FROM pinned_volumes")
    suspend fun getAllPinnedNow(): List<PinnedVolumeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertVolume(volume: PinnedVolumeEntity)

    @Query("UPDATE pinned_volumes SET lastSafeEjectMillis = :timestampMillis WHERE treeUriString = :treeUri")
    suspend fun recordSafeEject(treeUri: String, timestampMillis: Long)

    @Query("UPDATE pinned_volumes SET pendingOrphanName = :orphanName WHERE treeUriString = :treeUri")
    suspend fun setPendingOrphan(treeUri: String, orphanName: String?)

    @Query("DELETE FROM pinned_volumes WHERE treeUriString = :treeUri")
    suspend fun removePinnedVolume(treeUri: String)
}
