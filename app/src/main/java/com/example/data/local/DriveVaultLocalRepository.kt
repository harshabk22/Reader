package com.example.data.local

import kotlinx.coroutines.flow.Flow

class DriveVaultLocalRepository(private val database: DriveVaultDatabase) {

    val recentTransfers: Flow<List<TransferRecordEntity>> =
        database.transferRecordDao().observeRecentTransfers()

    val safetyIncidents: Flow<List<SafetyIncidentEntity>> =
        database.safetyIncidentDao().observeIncidents()

    val stagedTransfers: Flow<List<StagedTransferEntity>> =
        database.stagedTransferDao().observeStagedTransfers()

    val pinnedVolumes: Flow<List<PinnedVolumeEntity>> =
        database.pinnedVolumeDao().observePinnedVolumes()

    suspend fun beginTransferJournal(record: TransferRecordEntity): Long =
        database.transferRecordDao().insertRecord(record)

    suspend fun completeTransferJournal(
        id: Long,
        status: String,
        transferredBytes: Long,
        speedBytesPerSec: Long,
        sourceSha256: String?,
        destinationSha256: String?,
        detailMessage: String
    ) = database.transferRecordDao().updateRecordOutcome(
        id = id,
        status = status,
        transferredBytes = transferredBytes,
        speedBytesPerSec = speedBytesPerSec,
        sourceSha256 = sourceSha256,
        destinationSha256 = destinationSha256,
        detailMessage = detailMessage
    )

    suspend fun findCrashedTransferJournals(): List<TransferRecordEntity> =
        database.transferRecordDao().getIncompleteJournalEntries()

    suspend fun clearCompletedTransfers() =
        database.transferRecordDao().clearCompletedHistory()

    suspend fun logSafetyIncident(incident: SafetyIncidentEntity): Long =
        database.safetyIncidentDao().insertIncident(incident)

    suspend fun markIncidentResolved(id: Long) =
        database.safetyIncidentDao().markResolved(id)

    suspend fun clearAllIncidents() =
        database.safetyIncidentDao().clearAllIncidents()

    suspend fun addStagedTransfer(item: StagedTransferEntity): Long =
        database.stagedTransferDao().insertStaged(item)

    suspend fun getAllStagedTransfersNow(): List<StagedTransferEntity> =
        database.stagedTransferDao().getAllStagedNow()

    suspend fun removeStagedTransfer(id: Long) =
        database.stagedTransferDao().deleteStagedById(id)

    suspend fun clearStagedTransfers() =
        database.stagedTransferDao().clearAllStaged()

    suspend fun upsertPinnedVolume(volume: PinnedVolumeEntity) =
        database.pinnedVolumeDao().upsertVolume(volume)

    suspend fun getPinnedVolumesNow(): List<PinnedVolumeEntity> =
        database.pinnedVolumeDao().getAllPinnedNow()

    suspend fun recordSafeEject(treeUri: String, timestampMillis: Long = System.currentTimeMillis()) =
        database.pinnedVolumeDao().recordSafeEject(treeUri, timestampMillis)

    suspend fun setPendingOrphan(treeUri: String, orphanName: String?) =
        database.pinnedVolumeDao().setPendingOrphan(treeUri, orphanName)

    suspend fun removePinnedVolume(treeUri: String) =
        database.pinnedVolumeDao().removePinnedVolume(treeUri)
}
