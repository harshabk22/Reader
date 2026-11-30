package com.example.viewmodel

import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.example.data.local.SafetyIncidentEntity
import com.example.data.local.StagedTransferEntity
import com.example.data.local.TransferRecordEntity
import com.example.data.usb.UsbSafetySnapshot
import com.example.domain.model.ActiveTransferState
import com.example.domain.model.ApfsWriteEligibility
import com.example.domain.model.BreadcrumbNode
import com.example.domain.model.DisconnectSafetyReport
import com.example.domain.model.DriveVolume
import com.example.domain.model.ExplorerTreeRow
import com.example.domain.model.ExplorerViewMode
import com.example.domain.model.FileCategory
import com.example.domain.model.FilesystemType
import com.example.domain.model.PartitionInfo
import com.example.domain.model.PreviewPayload
import com.example.domain.model.SafetySettings
import com.example.domain.model.SortOption
import com.example.domain.model.StorageError
import com.example.domain.model.StorageItem
import com.example.domain.model.SystemStorageVolumeInfo
import com.example.domain.model.UsbHardwareDevice
import com.example.domain.model.VolumeEngine

enum class DriveVaultTab(val title: String) {
    DRIVES("Drives"),
    EXPLORE("Explore"),
    TRANSFERS("Transfers"),
    SAFETY("Safety")
}

data class DriveVaultUiState(
    val activeTab: DriveVaultTab = DriveVaultTab.DRIVES,
    val usbSafetySnapshot: UsbSafetySnapshot = UsbSafetySnapshot(),
    val usbDevices: List<UsbHardwareDevice> = emptyList(),
    val systemRemovableVolumes: List<SystemStorageVolumeInfo> = emptyList(),
    val isScanningUsb: Boolean = false,
    val mountedVolumes: List<DriveVolume> = emptyList(),
    val activeVolume: DriveVolume? = null,
    val globalWriteProtectEnabled: Boolean = true,
    val apfsWriteUnlockedVolumeIds: Set<String> = emptySet(),
    val pendingFileVaultTarget: Pair<UsbHardwareDevice, PartitionInfo>? = null,
    val isUnlockingFileVault: Boolean = false,
    val fileVaultError: String? = null,
    val pendingApfsWriteConfirmVolume: DriveVolume? = null,
    val breadcrumbs: List<BreadcrumbNode> = emptyList(),
    val rawItems: List<StorageItem> = emptyList(),
    val filteredItems: List<StorageItem> = emptyList(),
    val treeRows: List<ExplorerTreeRow> = emptyList(),
    val expandedFolderIds: Set<String> = emptySet(),
    val loadingTreeFolderIds: Set<String> = emptySet(),
    val directoryStatsSummary: String = "",
    val isLoadingDirectory: Boolean = false,
    val searchQuery: String = "",
    val selectedCategory: FileCategory = FileCategory.ALL,
    val sortOption: SortOption = SortOption.NAME_ASC,
    val viewMode: ExplorerViewMode = ExplorerViewMode.TREE,
    val selectedItemIds: Set<String> = emptySet(),
    val previewPayload: PreviewPayload? = null,
    val previewPdfBitmap: Bitmap? = null,
    val previewImageBitmap: Bitmap? = null,
    val previewStreamPfd: ParcelFileDescriptor? = null,
    val previewPdfPageIndex: Int = 0,
    val isPreviewLoading: Boolean = false,
    val activeTransfer: ActiveTransferState? = null,
    val transferHistory: List<TransferRecordEntity> = emptyList(),
    val stagedOutbox: List<StagedTransferEntity> = emptyList(),
    val safetyIncidents: List<SafetyIncidentEntity> = emptyList(),
    val crashRecoveryRecords: List<TransferRecordEntity> = emptyList(),
    val disconnectReport: DisconnectSafetyReport? = null,
    val activeError: StorageError? = null,
    val pendingBatteryWarningUris: List<Uri>? = null,
    val pendingReadOnlyRedirectUris: List<Uri>? = null,
    val completedMacGuideSteps: Set<Int> = emptySet(),
    val safetySettings: SafetySettings = SafetySettings(),
    val snackbarMessage: String? = null,
    val showActiveTransferExitGuard: Boolean = false
) {
    val isActiveApfsCowWritable: Boolean
        get() {
            val vol = activeVolume ?: return false
            return vol.engine == VolumeEngine.USB_RAW_READ_ONLY &&
                vol.filesystem == FilesystemType.APFS &&
                vol.id in apfsWriteUnlockedVolumeIds &&
                vol.apfsWriteEligibility is ApfsWriteEligibility.Eligible &&
                !globalWriteProtectEnabled
        }

    val isEffectiveReadOnly: Boolean
        get() {
            val vol = activeVolume ?: return true
            if (isActiveApfsCowWritable) return false
            return globalWriteProtectEnabled || !vol.isWritable || !vol.filesystem.supportsSafeWriteOnAndroid
        }

    val hasMacBridgeVolumes: Boolean
        get() = usbDevices.any { dev ->
            dev.partitions.any { part ->
                part.canBrowseReadOnly && (
                    part.filesystem == FilesystemType.APFS ||
                        part.filesystem == FilesystemType.HFS_PLUS ||
                        part.filesystem == FilesystemType.HFSX
                    )
            }
        }

    val shouldKeepScreenOn: Boolean
        get() = activeTransfer != null && safetySettings.keepScreenAwakeDuringTransfer

    val isSelectionMode: Boolean
        get() = selectedItemIds.isNotEmpty()
}
