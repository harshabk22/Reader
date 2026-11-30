package com.example.domain.model

enum class TransferDirection(val label: String) {
    UPLOAD_TO_SSD("Upload to SSD"),
    EXPORT_TO_PHONE("Save to Phone")
}

enum class TransferPhase(val label: String) {
    PRE_FLIGHT("Checking drive"),
    STREAMING("Copying safely"),
    FLUSHING("Saving to SSD"),
    VERIFYING_SHA256("Verifying match"),
    COMMITTING("Finalizing"),
    VERIFIED("Verified safe"),
    INTERRUPTED("Interrupted"),
    FAILED("Failed"),
    CANCELLED("Cancelled")
}

enum class TransferStatus(val label: String) {
    IN_PROGRESS("In Progress"),
    VERIFIED("Verified"),
    INTERRUPTED("Interrupted"),
    FAILED("Failed"),
    CANCELLED("Cancelled")
}

data class ActiveTransferState(
    val jobId: Long,
    val fileName: String,
    val tempFileName: String?,
    val volumeId: String,
    val volumeName: String,
    val direction: TransferDirection,
    val phase: TransferPhase,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val currentFileIndex: Int,
    val totalFilesInBatch: Int,
    val verifiedFilesInBatch: List<String> = emptyList(),
    val remainingQueuedFiles: List<String> = emptyList(),
    val chunkSizeBytes: Int = 262_144,
    val isPaused: Boolean = false
) {
    val progressFraction: Float
        get() = if (totalBytes > 0) (bytesTransferred.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f

    val speedMbPerSec: Double
        get() = speedBytesPerSec / (1024.0 * 1024.0)

    val etaSeconds: Long?
        get() = if (speedBytesPerSec > 0 && totalBytes > bytesTransferred) {
            (totalBytes - bytesTransferred) / speedBytesPerSec
        } else null
}

enum class DisconnectSeverity(val badgeLabel: String) {
    SAFE_CLEAN("DATA IS SAFE"),
    IMPROPER_CAUTION("EJECT SKIPPED"),
    CRITICAL_MID_TRANSFER("UNPLUGGED MID-COPY")
}

data class DisconnectSafetyReport(
    val severity: DisconnectSeverity,
    val driveName: String,
    val headline: String,
    val explanation: String,
    val dataSafetySummary: String,
    val verifiedSafeFiles: List<String> = emptyList(),
    val interruptedFile: String? = null,
    val orphanTempArtifact: String? = null,
    val autoRequeuedCount: Int = 0,
    val recommendedActions: List<String> = emptyList(),
    val timestampMillis: Long = System.currentTimeMillis()
)

sealed class StorageError(
    val title: String,
    val message: String,
    val recoveryHint: String
) {
    class WriteProtected(reason: String) : StorageError(
        title = "Write-Protect Shield Active",
        message = reason,
        recoveryHint = "Unlock the Write-Protect Shield on writable exFAT/FAT32 drives, or stage files to your Local Outbox."
    )

    class ReadOnlyFilesystem(fsName: String) : StorageError(
        title = "$fsName Is Strictly Read-Only",
        message = "To guarantee zero corruption on your Mac drive, DriveVault blocks all writes to $fsName volumes.",
        recoveryHint = "Stage files to the Local Outbox or follow the Non-Destructive Mac Dual-Partition Guide in the Safety tab."
    )

    class FileTooLargeForFat32(fileName: String, sizeBytes: Long) : StorageError(
        title = "Exceeds FAT32 4 GB File Limit",
        message = "$fileName (${formatByteSize(sizeBytes)}) cannot be stored on a FAT32 partition.",
        recoveryHint = "Use an exFAT volume for files larger than 4 GB—no file was modified."
    )

    class InsufficientSpace(requiredBytes: Long, availableBytes: Long) : StorageError(
        title = "Insufficient Headroom on SSD",
        message = "Needs ${formatByteSize(requiredBytes)} (including 50 MB safety margin), but only ${formatByteSize(availableBytes)} is free.",
        recoveryHint = "Free up space on the SSD first so filesystem metadata stays healthy."
    )

    class LowBatteryWarning(levelPercent: Int) : StorageError(
        title = "Low Phone Battery ($levelPercent%)",
        message = "Running an external USB-C SSD on low battery increases sudden bus-power drop risk.",
        recoveryHint = "Charge above 15% or connect via a powered USB-C hub before large uploads."
    )

    class DeviceDetached(driveName: String) : StorageError(
        title = "USB Drive Disconnected",
        message = "$driveName was removed before the operation completed.",
        recoveryHint = "Reconnect the SSD gently; any partial .ssdvault.tmp file will be detected and cleaned automatically."
    )

    class HashMismatch(fileName: String, expected: String, actual: String) : StorageError(
        title = "SHA-256 Integrity Check Failed",
        message = "Read-back verification for $fileName did not match source hash (${expected.take(10)} vs ${actual.take(10)}).",
        recoveryHint = "The unverified temporary file was discarded so no corrupted data was committed. Check your USB-C cable and retry."
    )

    class IoTimeout(fileName: String) : StorageError(
        title = "SSD Not Responding (I/O Timeout)",
        message = "Transfer stalled while accessing $fileName. This can indicate a loose USB-C cable, high power draw, or SSD thermal throttling.",
        recoveryHint = "Use a shorter certified USB-C data cable or a powered hub, then retry."
    )

    class PermissionRevoked(volumeName: String) : StorageError(
        title = "Storage Permission Expired",
        message = "Android revoked access to $volumeName or the drive was re-enumerated.",
        recoveryHint = "Tap Mount Storage Volume to re-authorize access safely."
    )

    class UnexpectedFault(detail: String) : StorageError(
        title = "Protected I/O Fault",
        message = detail,
        recoveryHint = "DriveVault isolated the failure safely. Existing SSD data remains intact."
    )
}

sealed class PreFlightResult {
    data object Approved : PreFlightResult()
    data class Blocked(val error: StorageError) : PreFlightResult()
    data class AdvisoryWarning(val error: StorageError) : PreFlightResult()
}

data class MacGuideStep(
    val stepNumber: Int,
    val title: String,
    val summary: String,
    val safetyTip: String
)

data class PreviewPayload(
    val item: StorageItem,
    val textContent: String? = null,
    val textTruncated: Boolean = false,
    val computedSha256: String? = null,
    val pdfPageCount: Int = 0,
    val errorMessage: String? = null
)
