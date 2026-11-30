package com.example.domain.safety

import com.example.domain.model.ActiveTransferState
import com.example.domain.model.ConflictPolicy
import com.example.domain.model.DisconnectSafetyReport
import com.example.domain.model.DisconnectSeverity
import com.example.domain.model.DriveVolume
import com.example.domain.model.MacGuideStep
import com.example.domain.model.PreFlightResult
import com.example.domain.model.StorageError
import com.example.domain.model.VolumeEngine

object SafetySentinel {

    const val HEADROOM_RESERVE_BYTES = 50L * 1024L * 1024L // 50 MB metadata headroom
    const val FAT32_MAX_FILE_BYTES = 4_294_967_295L // 4 GiB - 1 byte
    const val LOW_BATTERY_THRESHOLD_PERCENT = 15

    fun computeAdaptiveChunkSize(fileSizeBytes: Long): Int = when {
        fileSizeBytes < 1L * 1024 * 1024 -> 64 * 1024        // 64 KB for small files
        fileSizeBytes < 32L * 1024 * 1024 -> 256 * 1024      // 256 KB for standard media/docs
        else -> 512 * 1024                                    // 512 KB for large 4K video/RAW
    }

    /**
     * Strips path separators, traversal sequences, null bytes, and control characters
     * from externally supplied document or folder names before passing them to SAF.
     */
    fun sanitizeEntryName(raw: String, fallback: String = "Untitled"): String {
        val noTraversal = raw
            .replace('\u0000', '_')
            .replace('\\', '/')
            .split('/')
            .filter { segment -> segment.isNotBlank() && segment != "." && segment != ".." }
            .joinToString("_")
        val stripped = noTraversal
            .filter { ch -> ch >= ' ' && ch != '\u007F' }
            .trim()
            .trimStart('.')
            .trimEnd('.', ' ')
        if (stripped.isBlank() || stripped == "." || stripped == "..") {
            return fallback
        }
        return stripped.take(240)
    }

    /**
     * Allows only local Android Storage Access Framework `content://` URIs for external viewing
     * or thumbnail loading — blocks `http://`, `https://`, `file://`, `javascript:`, etc.
     */
    fun isSafeLocalContentUri(uriString: String): Boolean {
        val trimmed = uriString.trim()
        return trimmed.startsWith("content://", ignoreCase = true) &&
            !trimmed.contains('\u0000') &&
            !trimmed.contains('\n') &&
            !trimmed.contains('\r')
    }

    fun validateUploadPreFlight(
        volume: DriveVolume,
        globalWriteProtectEnabled: Boolean,
        fileName: String,
        fileSizeBytes: Long,
        batteryPercent: Int? = null,
        bypassBatteryWarning: Boolean = false,
        apfsCowWriteUnlocked: Boolean = false
    ): PreFlightResult {
        val isEligibleApfsCow = volume.engine == VolumeEngine.USB_RAW_READ_ONLY &&
            volume.filesystem == com.example.domain.model.FilesystemType.APFS &&
            apfsCowWriteUnlocked &&
            volume.apfsWriteEligibility is com.example.domain.model.ApfsWriteEligibility.Eligible

        if (!isEligibleApfsCow && (volume.engine == VolumeEngine.USB_RAW_READ_ONLY || !volume.filesystem.supportsSafeWriteOnAndroid)) {
            return PreFlightResult.Blocked(
                StorageError.ReadOnlyFilesystem(volume.filesystem.displayName)
            )
        }

        if (!isEligibleApfsCow && !volume.isWritable) {
            return PreFlightResult.Blocked(
                StorageError.WriteProtected("${volume.displayName} is mounted in read-only mode by Android.")
            )
        }

        if (globalWriteProtectEnabled) {
            return PreFlightResult.Blocked(
                StorageError.WriteProtected("Global Write-Protect Shield is switched ON to guard against accidental modifications.")
            )
        }

        val maxSingleFile = volume.filesystem.maxSingleFileBytes
        if (maxSingleFile != null && fileSizeBytes > maxSingleFile) {
            return PreFlightResult.Blocked(
                StorageError.FileTooLargeForFat32(fileName, fileSizeBytes)
            )
        }

        val freeBytes = if (isEligibleApfsCow) {
            (volume.apfsWriteEligibility as? com.example.domain.model.ApfsWriteEligibility.Eligible)?.freeBytes
        } else {
            volume.freeBytes
        }
        val reserveBytes = if (isEligibleApfsCow) {
            com.example.data.usb.ApfsCowWriteEngine.DEFAULT_MIN_HEADROOM_BYTES
        } else {
            HEADROOM_RESERVE_BYTES
        }
        if (freeBytes != null && fileSizeBytes > 0) {
            val requiredWithReserve = fileSizeBytes + reserveBytes
            if (freeBytes < requiredWithReserve) {
                return PreFlightResult.Blocked(
                    StorageError.InsufficientSpace(
                        requiredBytes = requiredWithReserve,
                        availableBytes = freeBytes
                    )
                )
            }
        }

        if (!bypassBatteryWarning && batteryPercent != null && batteryPercent in 1 until LOW_BATTERY_THRESHOLD_PERCENT) {
            return PreFlightResult.AdvisoryWarning(
                StorageError.LowBatteryWarning(batteryPercent)
            )
        }

        return PreFlightResult.Approved
    }

    fun resolveConflictName(
        desiredName: String,
        existingNames: Set<String>,
        policy: ConflictPolicy
    ): String? {
        val normalizedExisting = existingNames.map { it.lowercase() }.toSet()
        if (desiredName.lowercase() !in normalizedExisting) return desiredName

        return when (policy) {
            ConflictPolicy.SKIP_EXISTING -> null
            ConflictPolicy.VERIFY_REPLACE -> desiredName
            ConflictPolicy.AUTO_RENAME -> {
                val dotIndex = desiredName.lastIndexOf('.')
                val base = if (dotIndex > 0) desiredName.substring(0, dotIndex) else desiredName
                val ext = if (dotIndex > 0) desiredName.substring(dotIndex) else ""
                var counter = 1
                while (counter < 10_000) {
                    val candidate = "$base ($counter)$ext"
                    if (candidate.lowercase() !in normalizedExisting) return candidate
                    counter++
                }
                "${base}_${System.currentTimeMillis()}$ext"
            }
        }
    }

    /**
     * Classifies a real-time USB/Volume detach into an unmistakable 3-tier S+ Safety Verdict.
     */
    fun evaluateDisconnect(
        driveName: String,
        wasSafelyEjected: Boolean,
        wasWritableSession: Boolean,
        activeTransfer: ActiveTransferState?,
        hadRecentUnflushedWrites: Boolean = false
    ): DisconnectSafetyReport {
        // Tier 3 (CRITICAL): Unplugged during an active transfer
        if (activeTransfer != null) {
            val verifiedSafe = activeTransfer.verifiedFilesInBatch
            val interrupted = activeTransfer.fileName
            val orphanTmp = activeTransfer.tempFileName
            val autoRequeued = activeTransfer.remainingQueuedFiles.size + 1 // interrupted + remaining

            return DisconnectSafetyReport(
                severity = DisconnectSeverity.CRITICAL_MID_TRANSFER,
                driveName = driveName,
                headline = "Drive Unplugged Mid-Transfer",
                explanation = "$driveName lost connection while transferring \"$interrupted\" (${activeTransfer.phase.label}). DriveVault halted all I/O immediately.",
                dataSafetySummary = if (orphanTmp != null) {
                    "Your existing SSD files remain SAFE and untouched because uploads stream to an isolated temporary file ($orphanTmp) before atomic commit."
                } else {
                    "All previously verified files are intact. The interrupted file did not complete verification and was NOT marked safe."
                },
                verifiedSafeFiles = verifiedSafe,
                interruptedFile = interrupted,
                orphanTempArtifact = orphanTmp,
                autoRequeuedCount = autoRequeued,
                recommendedActions = listOf(
                    "Reconnect the SSD gently using a firm USB-C cable.",
                    "DriveVault will automatically detect and clean up any leftover .ssdvault.tmp orphan.",
                    "Open the Transfers tab to resume your $autoRequeued auto-saved file(s) from the Local Outbox."
                )
            )
        }

        // Tier 1 (SAFE): Properly ejected via Safe Eject Guard OR strictly Read-Only with zero writes
        if (wasSafelyEjected || (!wasWritableSession && !hadRecentUnflushedWrites)) {
            val reason = if (wasSafelyEjected) {
                "Safe Eject completed before unplugging — all buffers were flushed and USB interfaces released cleanly."
            } else {
                "Read-Only Shield was active with zero open write streams. No bytes were written to your SSD."
            }
            return DisconnectSafetyReport(
                severity = DisconnectSeverity.SAFE_CLEAN,
                driveName = driveName,
                headline = "Safe Disconnect Confirmed",
                explanation = "$driveName was disconnected cleanly.",
                dataSafetySummary = "$reason Your Mac and Android data are 100% intact.",
                recommendedActions = listOf(
                    "You can safely connect this SSD directly to your Mac."
                )
            )
        }

        // Tier 2 (CAUTION): Unplugged without tapping Safe Eject while writable & idle
        return DisconnectSafetyReport(
            severity = DisconnectSeverity.IMPROPER_CAUTION,
            driveName = driveName,
            headline = "Improper Unplug (Safe Eject Skipped)",
            explanation = "$driveName was removed while mounted in writable mode without running Safe Eject first.",
            dataSafetySummary = "No transfer was actively running at the moment of removal, so verified files are likely safe. However, skipping Safe Eject can leave OS hardware cache flags un-cleared.",
            recommendedActions = listOf(
                "Always tap Safe Eject in DriveVault (or Android Storage Settings) before unplugging a writable SSD.",
                "If you recently modified files, reconnect briefly to confirm folder health or run macOS Disk Utility First Aid."
            )
        )
    }

    fun macDualPartitionGuideSteps(): List<MacGuideStep> = listOf(
        MacGuideStep(
            stepNumber = 1,
            title = "Keep Your Existing Mac Data 100% Untouched",
            summary = "You do NOT need to erase or format your Mac SSD. macOS Disk Utility lets you shrink free space on an APFS/HFS+ drive and add a separate cross-platform exFAT partition alongside it.",
            safetyTip = "Ensure your SSD has enough free space for the new shared partition (e.g., 50 GB–200 GB)."
        ),
        MacGuideStep(
            stepNumber = 2,
            title = "Open Disk Utility on Your Mac",
            summary = "Connect your SSD to your Mac, open Applications -> Utilities -> Disk Utility, then click View -> Show All Devices (Cmd+2) in the top-left toolbar.",
            safetyTip = "Select the physical SSD device (top-level entry), not just the nested volume."
        ),
        MacGuideStep(
            stepNumber = 3,
            title = "Click Partition (Do NOT Click Erase)",
            summary = "Select the Partition button in the top bar. If prompted on an APFS drive, click 'Partition' rather than 'Add Volume' so you can create a separate exFAT partition.",
            safetyTip = "Click the '+' button under the pie chart to carve out a new partition from unused space."
        ),
        MacGuideStep(
            stepNumber = 4,
            title = "Format ONLY the New Partition as ExFAT",
            summary = "Name the new partition 'AndroidShare', choose Format: ExFAT, set your desired size, and verify your original Mac partition stays completely intact before clicking Apply.",
            safetyTip = "Double-check the confirmation sheet says your original Mac partition is 'Resized'—never 'Erased'."
        ),
        MacGuideStep(
            stepNumber = 5,
            title = "Enjoy Native Two-Way Speed on Android & Mac",
            summary = "Plug the SSD into your Android phone. DriveVault keeps your Mac APFS partition safely Read-Only while unlocking full SHA-256 verified Read & Upload on your new 'AndroidShare' exFAT partition!",
            safetyTip = "Always use DriveVault's Safe Eject before moving the SSD back to your Mac."
        )
    )
}
