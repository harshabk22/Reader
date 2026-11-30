package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "transfer_records")
data class TransferRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val fileName: String,
    val tempArtifactName: String?,
    val volumeId: String,
    val volumeName: String,
    val direction: String,
    val totalBytes: Long,
    val transferredBytes: Long,
    val averageSpeedBytesPerSec: Long,
    val sourceSha256: String?,
    val destinationSha256: String?,
    val status: String,
    val detailMessage: String,
    val timestampMillis: Long = System.currentTimeMillis()
)

@Entity(tableName = "safety_incidents")
data class SafetyIncidentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val severity: String,
    val driveName: String,
    val headline: String,
    val summary: String,
    val interruptedFile: String?,
    val orphanTempFile: String?,
    val autoRequeuedCount: Int = 0,
    val resolved: Boolean = false,
    val timestampMillis: Long = System.currentTimeMillis()
)

@Entity(tableName = "staged_transfers")
data class StagedTransferEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sourceUriString: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val precomputedSha256: String?,
    val targetSubfolder: String,
    val reason: String,
    val addedTimestampMillis: Long = System.currentTimeMillis()
)

@Entity(tableName = "pinned_volumes")
data class PinnedVolumeEntity(
    @PrimaryKey val treeUriString: String,
    val displayName: String,
    val detectedFilesystem: String,
    val isWritable: Boolean,
    val lastMountedMillis: Long = System.currentTimeMillis(),
    val lastSafeEjectMillis: Long? = null,
    val pendingOrphanName: String? = null
)
