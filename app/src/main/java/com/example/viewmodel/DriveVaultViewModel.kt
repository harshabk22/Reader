package com.example.viewmodel

import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.net.Uri
import android.os.BatteryManager
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.local.DriveVaultDatabase
import com.example.data.local.DriveVaultLocalRepository
import com.example.data.local.PinnedVolumeEntity
import com.example.data.local.SafetyIncidentEntity
import com.example.data.local.StagedTransferEntity
import com.example.data.local.TransferRecordEntity
import com.example.data.storage.SafStorageRepository
import com.example.data.storage.TransferExecutionResult
import com.example.data.usb.ApfsReadOnlyReader
import com.example.data.usb.IoSafetySignal
import com.example.data.usb.UsbHardwareEvent
import com.example.data.usb.UsbMassStorageEngine
import com.example.data.usb.UsbProxyHandle
import com.example.data.usb.UsbSafetyManager
import com.example.data.usb.UsbStorageRegistry
import com.example.domain.model.ActiveTransferState
import com.example.domain.model.ApfsWriteEligibility
import com.example.domain.model.BreadcrumbNode
import com.example.domain.model.ConflictPolicy
import com.example.domain.model.DisconnectSafetyReport
import com.example.domain.model.DriveVolume
import com.example.domain.model.ExplorerTreeRow
import com.example.domain.model.ExplorerViewMode
import com.example.domain.model.FileCategory
import com.example.domain.model.FilesystemType
import com.example.domain.model.PartitionInfo
import com.example.domain.model.PreFlightResult
import com.example.domain.model.PreviewPayload
import com.example.domain.model.SortOption
import com.example.domain.model.StorageError
import com.example.domain.model.StorageItem
import com.example.domain.model.ThemeMode
import com.example.domain.model.TransferDirection
import com.example.domain.model.TransferPhase
import com.example.domain.model.TransferStatus
import com.example.domain.model.UsbHardwareDevice
import com.example.domain.model.VolumeEngine
import com.example.domain.model.formatByteSize
import com.example.domain.safety.SafetySentinel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class DriveVaultViewModel(application: Application) : AndroidViewModel(application) {

    private val localRepo = DriveVaultLocalRepository(DriveVaultDatabase.getInstance(application))
    private val prefsRepo = com.example.data.local.SafetyPreferencesRepository(application)
    private val safRepo = SafStorageRepository(application)
    private val usbEngine: UsbMassStorageEngine = UsbStorageRegistry.getUsbEngine(application)
    val usbSafetyManager = UsbSafetyManager(application)

    private val _uiState = MutableStateFlow(DriveVaultUiState())
    val uiState: StateFlow<DriveVaultUiState> = _uiState.asStateFlow()

    private var activeTransferJob: Job? = null
    private var directoryLoadJob: Job? = null
    private var previewJob: Job? = null
    private var activeUsbProxy: UsbProxyHandle? = null
    private var pendingExportItem: StorageItem? = null
    private var pendingBatchExportItems: List<StorageItem> = emptyList()
    private val safelyEjectedVolumeIds = mutableSetOf<String>()
    private val volumesWithRecentWrites = mutableSetOf<String>()
    private var activeBatchUris: List<Uri> = emptyList()
    private var activeBatchStagedIds: List<Long?> = emptyList()
    private var pendingBatteryStagedIds: List<Long?> = emptyList()
    private var activeBatchIndex: Int = 0
    private var hasAppliedInitialWriteLock = false
    private val directoryCache = HashMap<String, List<StorageItem>>()

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        _uiState.update {
            it.copy(
                activeError = StorageError.UnexpectedFault(
                    throwable.localizedMessage ?: "An unexpected storage fault was safely isolated."
                )
            )
        }
    }

    init {
        UsbStorageRegistry.isIoAbortedProvider = { usbSafetyManager.isIoPausedOrAborted() }
        usbSafetyManager.startMonitoring()
        observeUsbSafetyManager()
        observePersistenceStreams()
        checkCrashRecoveryOnStartup()
        restorePinnedSafVolumes()
        refreshSystemRemovableVolumes()
        refreshUsbHardware()
    }

    override fun onCleared() {
        closeActiveUsbProxy()
        UsbStorageRegistry.wipeAllVolatileState(getApplication())
        usbSafetyManager.stopMonitoring()
        super.onCleared()
    }

    private fun closeActiveUsbProxy() {
        activeUsbProxy?.close()
        activeUsbProxy = null
        if (_uiState.value.previewStreamPfd != null) {
            _uiState.update { it.copy(previewStreamPfd = null) }
        }
    }

    private fun observeUsbSafetyManager() {
        viewModelScope.launch(exceptionHandler) {
            usbSafetyManager.snapshot.collectLatest { snap ->
                _uiState.update { it.copy(usbSafetySnapshot = snap) }
            }
        }

        viewModelScope.launch(exceptionHandler) {
            usbSafetyManager.ioSafetySignal.collect { signal ->
                if (signal is IoSafetySignal.PauseAndUnmount && !signal.wasCleanEject) {
                    // Immediate emergency Pause/Unmount of all running I/O operations
                    closeActiveUsbProxy()
                    if (activeTransferJob?.isActive == true) {
                        activeTransferJob?.cancel(CancellationException("USB_SAFETY_PAUSE_UNMOUNT"))
                        activeTransferJob = null
                    }
                }
            }
        }

        viewModelScope.launch(exceptionHandler) {
            usbSafetyManager.hardwareEvents.collect { event ->
                when (event) {
                    is UsbHardwareEvent.Attached -> onUsbDeviceAttached(event.device)
                    is UsbHardwareEvent.PermissionResult -> onUsbPermissionResult(event.device, event.granted)
                    is UsbHardwareEvent.Detached -> onUsbDeviceDetached(
                        device = event.device,
                        driveNameOverride = event.driveName,
                        wasCleanEjectFromManager = event.wasSafelyEjected
                    )
                }
            }
        }
    }

    fun handleUsbLaunchIntent(intent: Intent?) {
        if (intent?.action != android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        usbSafetyManager.extractUsbDevice(intent)?.let { device ->
            if (usbSafetyManager.isDevicePresentOnBus(device)) {
                usbSafetyManager.handleDeviceAttached(device)
            }
        }
    }

    fun requestUsbPermission(deviceId: Int) {
        if (!usbSafetyManager.requestUsbPermission(deviceId)) {
            _uiState.update { it.copy(snackbarMessage = "USB device not found on bus — tap Scan USB-C to refresh.") }
        }
    }

    fun acknowledgeUsbPauseGate() {
        usbSafetyManager.clearPauseUnmountGate()
    }

    private fun observePersistenceStreams() {
        viewModelScope.launch(exceptionHandler) {
            prefsRepo.settingsFlow.collectLatest { settings ->
                _uiState.update { current ->
                    val lockState = if (!hasAppliedInitialWriteLock) {
                        hasAppliedInitialWriteLock = true
                        settings.writeProtectOnMount
                    } else {
                        current.globalWriteProtectEnabled
                    }
                    current.copy(
                        safetySettings = settings,
                        globalWriteProtectEnabled = lockState
                    )
                }
            }
        }

        viewModelScope.launch(exceptionHandler) {
            localRepo.recentTransfers.collectLatest { records ->
                _uiState.update { it.copy(transferHistory = records) }
            }
        }

        viewModelScope.launch(exceptionHandler) {
            localRepo.stagedTransfers.collectLatest { staged ->
                _uiState.update { it.copy(stagedOutbox = staged) }
            }
        }

        viewModelScope.launch(exceptionHandler) {
            prefsRepo.completedMacGuideStepsFlow.collectLatest { steps ->
                _uiState.update { it.copy(completedMacGuideSteps = steps) }
            }
        }

        viewModelScope.launch(exceptionHandler) {
            localRepo.safetyIncidents.collectLatest { incidents ->
                _uiState.update { it.copy(safetyIncidents = incidents) }
            }
        }
    }

    private fun checkCrashRecoveryOnStartup() {
        viewModelScope.launch(exceptionHandler) {
            val incomplete = localRepo.findCrashedTransferJournals()
            if (incomplete.isNotEmpty()) {
                incomplete.forEach { rec ->
                    localRepo.completeTransferJournal(
                        id = rec.id,
                        status = TransferStatus.INTERRUPTED.name,
                        transferredBytes = rec.transferredBytes,
                        speedBytesPerSec = rec.averageSpeedBytesPerSec,
                        sourceSha256 = rec.sourceSha256,
                        destinationSha256 = null,
                        detailMessage = "Interrupted by unexpected app termination before atomic commit. Existing SSD data remained protected."
                    )
                    if (rec.tempArtifactName != null) {
                        localRepo.setPendingOrphan(rec.volumeId, rec.tempArtifactName)
                    }
                }
                _uiState.update { it.copy(crashRecoveryRecords = incomplete) }
            }
        }
    }

    private fun restorePinnedSafVolumes() {
        viewModelScope.launch(exceptionHandler) {
            val pinned = localRepo.getPinnedVolumesNow()
            val restored = mutableListOf<DriveVolume>()
            for (entity in pinned) {
                val probed = safRepo.probeVolume(Uri.parse(entity.treeUriString))
                if (probed != null) {
                    restored.add(
                        probed.copy(
                            lastSafeEjectTimestamp = entity.lastSafeEjectMillis,
                            pendingOrphanCount = probed.pendingOrphanCount + if (entity.pendingOrphanName != null && probed.pendingOrphanCount == 0) 1 else 0
                        )
                    )
                }
            }
            _uiState.update { state ->
                val merged = mergeSafVolumes(state.mountedVolumes, restored)
                state.copy(
                    mountedVolumes = merged,
                    activeVolume = state.activeVolume ?: merged.firstOrNull()
                )
            }
            _uiState.value.activeVolume?.let { openVolumeRoot(it, switchTab = false) }
        }
    }

    fun selectTab(tab: DriveVaultTab) {
        _uiState.update { it.copy(activeTab = tab) }
    }

    fun toggleGlobalWriteProtect(enabled: Boolean) {
        if (!enabled) {
            val active = _uiState.value.activeVolume
            if (active != null &&
                active.engine == VolumeEngine.USB_RAW_READ_ONLY &&
                active.filesystem == FilesystemType.APFS &&
                active.apfsWriteEligibility is ApfsWriteEligibility.Eligible &&
                active.id !in _uiState.value.apfsWriteUnlockedVolumeIds
            ) {
                _uiState.update { it.copy(pendingApfsWriteConfirmVolume = active) }
                return
            }
        }
        _uiState.update {
            it.copy(
                globalWriteProtectEnabled = enabled,
                apfsWriteUnlockedVolumeIds = if (enabled) emptySet() else it.apfsWriteUnlockedVolumeIds,
                snackbarMessage = if (enabled) {
                    "Write-Protect Shield ON — browsing strictly Read-Only."
                } else {
                    "Write-Protect unlocked for compatible exFAT/FAT32 volumes."
                }
            )
        }
    }

    fun requestApfsWriteUnlock(volume: DriveVolume) {
        if (volume.apfsWriteEligibility is ApfsWriteEligibility.Eligible) {
            _uiState.update { it.copy(pendingApfsWriteConfirmVolume = volume) }
        }
    }

    fun confirmApfsWriteUnlock() {
        val vol = _uiState.value.pendingApfsWriteConfirmVolume ?: return
        _uiState.update {
            it.copy(
                pendingApfsWriteConfirmVolume = null,
                globalWriteProtectEnabled = false,
                apfsWriteUnlockedVolumeIds = it.apfsWriteUnlockedVolumeIds + vol.id,
                snackbarMessage = "APFS Copy-on-Write Upload Mode active for ${vol.displayName} (new files & folders only)."
            )
        }
    }

    fun dismissApfsWriteUnlock() {
        _uiState.update { it.copy(pendingApfsWriteConfirmVolume = null) }
    }

    fun openFileVaultUnlock(device: UsbHardwareDevice, partition: PartitionInfo) {
        _uiState.update {
            it.copy(
                pendingFileVaultTarget = device to partition,
                isUnlockingFileVault = false,
                fileVaultError = null
            )
        }
    }

    fun dismissFileVaultUnlock() {
        _uiState.update {
            it.copy(
                pendingFileVaultTarget = null,
                isUnlockingFileVault = false,
                fileVaultError = null
            )
        }
    }

    fun submitFileVaultPassword(password: CharArray) {
        val target = _uiState.value.pendingFileVaultTarget
        if (target == null) {
            java.util.Arrays.fill(password, '\u0000')
            return
        }
        val (hwDev, part) = target
        val usbDev = usbEngine.findAndroidUsbDevice(hwDev.deviceId)
        if (usbDev == null) {
            java.util.Arrays.fill(password, '\u0000')
            _uiState.update { it.copy(fileVaultError = "USB SSD is no longer connected.") }
            return
        }
        viewModelScope.launch(exceptionHandler) {
            _uiState.update { it.copy(isUnlockingFileVault = true, fileVaultError = null) }
            val result = usbEngine.unlockFileVaultVolumeReadOnly(
                device = usbDev,
                partition = part,
                logicalBlockSize = hwDev.logicalBlockSize,
                password = password
            )
            result.fold(
                onSuccess = {
                    val reInspected = usbEngine.inspectDeviceReadOnly(usbDev)
                    var unlockedVol: DriveVolume? = null
                    _uiState.update { state ->
                        val updatedDevices = (state.usbDevices.filterNot { it.deviceId == reInspected.deviceId } + reInspected)
                            .sortedByDescending { it.isMassStorage }
                        UsbStorageRegistry.updateConnectedDevices(getApplication(), updatedDevices)
                        val updatedVolumes = syncReadOnlyUsbVolumes(state.mountedVolumes, updatedDevices)
                        unlockedVol = updatedVolumes.firstOrNull { it.id == "usb_${reInspected.deviceId}_p${part.index}" }
                        state.copy(
                            usbDevices = updatedDevices,
                            mountedVolumes = updatedVolumes,
                            pendingFileVaultTarget = null,
                            isUnlockingFileVault = false,
                            fileVaultError = null,
                            snackbarMessage = "${part.name} unlocked in RAM (Read-Only). Keys wipe automatically on eject."
                        )
                    }
                    unlockedVol?.let { openVolumeRoot(it, switchTab = true) }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isUnlockingFileVault = false,
                            fileVaultError = err.localizedMessage ?: "Incorrect FileVault password."
                        )
                    }
                }
            )
        }
    }

    fun lockFileVaultVolume(device: UsbHardwareDevice, partition: PartitionInfo) {
        viewModelScope.launch(exceptionHandler) {
            closeActiveUsbProxy()
            val keyId = UsbStorageRegistry.ramKeyVault.volumeKeyId(device.deviceId, partition.index)
            UsbStorageRegistry.ramKeyVault.lockVolume(keyId)
            directoryCache.clear()
            usbEngine.clearCache()
            val usbDev = usbEngine.findAndroidUsbDevice(device.deviceId)
            val reInspected = if (usbDev != null) usbEngine.inspectDeviceReadOnly(usbDev) else device
            _uiState.update { state ->
                val updatedDevices = (state.usbDevices.filterNot { it.deviceId == reInspected.deviceId } + reInspected)
                    .sortedByDescending { it.isMassStorage }
                UsbStorageRegistry.updateConnectedDevices(getApplication(), updatedDevices)
                val updatedVolumes = syncReadOnlyUsbVolumes(state.mountedVolumes, updatedDevices)
                val lockedVolId = "usb_${device.deviceId}_p${partition.index}"
                val nextActive = if (state.activeVolume?.id == lockedVolId) updatedVolumes.firstOrNull() else state.activeVolume
                state.copy(
                    usbDevices = updatedDevices,
                    mountedVolumes = updatedVolumes,
                    activeVolume = nextActive,
                    snackbarMessage = "${partition.name} locked — RAM encryption keys zeroed."
                )
            }
        }
    }

    fun refreshSystemRemovableVolumes() {
        val sysVols = safRepo.discoverRemovableSystemVolumes()
        _uiState.update { it.copy(systemRemovableVolumes = sysVols) }
    }

    fun createOpenTreeIntentForSystemVolume(volumeId: String): Intent? {
        return safRepo.createOpenTreeIntentForVolume(volumeId)
    }

    /**
     * Reconciles USB hardware and Android permission state when the user returns from a system
     * USB permission dialog or OEM storage prompt (recovers cleanly if OEM dropped the broadcast).
     */
    fun onAppResumed() {
        refreshSystemRemovableVolumes()
        usbSafetyManager.refreshConnectedDevices()
        val liveDevices = usbEngine.scanConnectedDevices()
        val currentById = _uiState.value.usbDevices.associateBy { it.deviceId }
        val needsInspection = liveDevices.any { live ->
            val prev = currentById[live.deviceId]
            live.isMassStorage && (
                prev == null ||
                    (live.hasPermission && !prev.hasPermission) ||
                    (live.hasPermission && prev.partitions.isEmpty())
                )
        }
        val activeMissing = _uiState.value.activeVolume == null && liveDevices.any { it.isMassStorage && it.hasPermission }
        if (needsInspection || activeMissing) {
            refreshUsbHardware(autoOpenIfNone = true)
        }
    }

    fun refreshUsbHardware(autoOpenIfNone: Boolean = true) {
        viewModelScope.launch(exceptionHandler) {
            closeActiveUsbProxy()
            _uiState.update { it.copy(isScanningUsb = true) }
            refreshSystemRemovableVolumes()
            usbSafetyManager.refreshConnectedDevices()
            val devices = usbEngine.scanConnectedDevices()
            val inspected = devices.map { dev ->
                if (dev.hasPermission && dev.isMassStorage) {
                    val androidDev = usbEngine.findAndroidUsbDevice(dev.deviceId)
                    if (androidDev != null) usbEngine.inspectDeviceReadOnly(androidDev) else dev
                } else {
                    dev
                }
            }
            UsbStorageRegistry.updateConnectedDevices(getApplication(), inspected)
            var autoOpenVolume: DriveVolume? = null
            _uiState.update { state ->
                val updatedSafAndUsb = syncReadOnlyUsbVolumes(state.mountedVolumes, inspected)
                val refreshedActive = state.activeVolume?.let { cur ->
                    updatedSafAndUsb.firstOrNull { it.id == cur.id } ?: cur
                }
                if (refreshedActive == null && autoOpenIfNone && updatedSafAndUsb.isNotEmpty()) {
                    autoOpenVolume = pickPrimaryBrowsableVolume(updatedSafAndUsb, inspected)
                }
                state.copy(
                    usbDevices = inspected,
                    mountedVolumes = updatedSafAndUsb,
                    activeVolume = refreshedActive,
                    isScanningUsb = false
                )
            }
            autoOpenVolume?.let { openVolumeRoot(it, switchTab = false) }
        }
    }

    fun onUsbDeviceAttached(device: UsbDevice) {
        refreshUsbHardware(autoOpenIfNone = true)
        val label = device.productName?.takeIf { it.isNotBlank() } ?: "USB-C SSD"
        _uiState.update { it.copy(snackbarMessage = "$label connected — ready to inspect safely.") }
    }

    fun onUsbPermissionResult(device: UsbDevice, granted: Boolean) {
        if (!granted) {
            _uiState.update { it.copy(snackbarMessage = "USB inspection permission declined.") }
            return
        }
        viewModelScope.launch(exceptionHandler) {
            _uiState.update { it.copy(isScanningUsb = true) }
            val inspected = usbEngine.inspectDeviceReadOnly(device)
            var autoOpenVolume: DriveVolume? = null
            _uiState.update { state ->
                val updatedDevices = (state.usbDevices.filterNot { it.deviceId == inspected.deviceId } + inspected)
                    .sortedByDescending { it.isMassStorage }
                UsbStorageRegistry.updateConnectedDevices(getApplication(), updatedDevices)
                val updatedVolumes = syncReadOnlyUsbVolumes(state.mountedVolumes, updatedDevices)
                val deviceVolumes = updatedVolumes.filter { it.usbDeviceId == inspected.deviceId }
                autoOpenVolume = pickPrimaryBrowsableVolume(deviceVolumes, updatedDevices)
                state.copy(
                    usbDevices = updatedDevices,
                    mountedVolumes = updatedVolumes,
                    isScanningUsb = false,
                    snackbarMessage = if (inspected.partitions.isNotEmpty()) {
                        "Read-Only scan found ${inspected.partitions.size} partition(s) on ${inspected.productName}."
                    } else {
                        inspected.inspectionError ?: "USB device inspected safely."
                    }
                )
            }
            // Automatically open the SSD's primary folder tree so the user immediately sees their files
            autoOpenVolume?.let { openVolumeRoot(it, switchTab = true) }
        }
    }

    /**
     * Real-Time USB Hot-Unplug Safety Sentinel backed by UsbSafetyManager Pause/Unmount signal.
     */
    fun onUsbDeviceDetached(
        device: UsbDevice,
        driveNameOverride: String? = null,
        wasCleanEjectFromManager: Boolean? = null
    ) {
        viewModelScope.launch(exceptionHandler) {
            val existingDevice = _uiState.value.usbDevices.firstOrNull { it.deviceId == device.deviceId }
            val driveName = driveNameOverride
                ?: existingDevice?.productName
                ?: device.productName?.takeIf { it.isNotBlank() }
                ?: "USB-C SSD"

            val currentTransfer = _uiState.value.activeTransfer
            val activeVol = _uiState.value.activeVolume
            val wasCleanlyEjected = wasCleanEjectFromManager
                ?: (usbSafetyManager.isDeviceMarkedSafelyEjected(device.deviceId) ||
                    (activeVol != null && activeVol.id in safelyEjectedVolumeIds))
            val wasWritableSession = activeVol != null && !_uiState.value.isEffectiveReadOnly
            val hadRecentWrites = activeVol != null && activeVol.id in volumesWithRecentWrites

            if (currentTransfer != null) {
                activeTransferJob?.cancel(CancellationException("USB_HOT_UNPLUG"))
                activeTransferJob = null
                preserveInterruptedBatchToOutbox(currentTransfer)
            }

            val report = SafetySentinel.evaluateDisconnect(
                driveName = driveName,
                wasSafelyEjected = wasCleanlyEjected,
                wasWritableSession = wasWritableSession,
                activeTransfer = currentTransfer,
                hadRecentUnflushedWrites = hadRecentWrites
            )

            recordDisconnectReport(report)
            closeActiveUsbProxy()
            directoryCache.clear()
            usbEngine.clearCache()
            UsbStorageRegistry.wipeVolatileStateForDevice(getApplication(), device.deviceId)

            _uiState.update { state ->
                val remainingUsb = state.usbDevices.filterNot { it.deviceId == device.deviceId }
                val remainingVolumes = state.mountedVolumes.filterNot { it.usbDeviceId == device.deviceId }
                val removedVolIds = state.mountedVolumes.filter { it.usbDeviceId == device.deviceId }.map { it.id }.toSet()
                val nextActive = if (state.activeVolume?.usbDeviceId == device.deviceId) {
                    remainingVolumes.firstOrNull()
                } else {
                    state.activeVolume
                }
                state.copy(
                    usbDevices = remainingUsb,
                    mountedVolumes = remainingVolumes,
                    activeVolume = nextActive,
                    apfsWriteUnlockedVolumeIds = state.apfsWriteUnlockedVolumeIds - removedVolIds,
                    pendingFileVaultTarget = state.pendingFileVaultTarget?.takeIf { it.first.deviceId != device.deviceId },
                    pendingApfsWriteConfirmVolume = state.pendingApfsWriteConfirmVolume?.takeIf { it.usbDeviceId != device.deviceId },
                    activeTransfer = null,
                    expandedFolderIds = emptySet(),
                    loadingTreeFolderIds = emptySet(),
                    treeRows = emptyList(),
                    selectedItemIds = emptySet(),
                    disconnectReport = report
                )
            }

            refreshSystemRemovableVolumes()
            // Re-probe SAF volumes to detect if an OS-mounted exFAT partition also vanished
            reverifySafVolumesAfterUsbChange(driveName, alreadyReported = true)
        }
    }

    private suspend fun preserveInterruptedBatchToOutbox(transfer: ActiveTransferState) {
        localRepo.completeTransferJournal(
            id = transfer.jobId,
            status = TransferStatus.INTERRUPTED.name,
            transferredBytes = transfer.bytesTransferred,
            speedBytesPerSec = transfer.speedBytesPerSec,
            sourceSha256 = null,
            destinationSha256 = null,
            detailMessage = "USB unplugged during ${transfer.phase.label}. Isolated temp artifact protected existing SSD files."
        )
        if (transfer.tempFileName != null) {
            localRepo.setPendingOrphan(transfer.volumeId, transfer.tempFileName)
        }
        for (idx in activeBatchIndex until activeBatchUris.size) {
            val uri = activeBatchUris[idx]
            val stagedId = activeBatchStagedIds.getOrNull(idx)
            // If this file was not already in the Outbox, add it now so zero work is lost
            if (stagedId == null) {
                val meta = safRepo.resolveSourceFileMeta(uri)
                safRepo.takePersistentReadPermission(uri)
                localRepo.addStagedTransfer(
                    StagedTransferEntity(
                        sourceUriString = uri.toString(),
                        displayName = meta.displayName,
                        mimeType = meta.mimeType,
                        sizeBytes = meta.sizeBytes,
                        precomputedSha256 = null,
                        targetSubfolder = _uiState.value.breadcrumbs.lastOrNull()?.label ?: "Root",
                        reason = "Auto-saved after USB disconnect"
                    )
                )
            }
        }
        activeBatchUris = emptyList()
        activeBatchStagedIds = emptyList()
        activeBatchIndex = 0
    }

    private suspend fun reverifySafVolumesAfterUsbChange(fallbackDriveName: String, alreadyReported: Boolean) {
        val currentSaf = _uiState.value.mountedVolumes.filter { it.engine == VolumeEngine.SAF }
        val vanished = mutableListOf<DriveVolume>()
        val alive = mutableListOf<DriveVolume>()
        for (vol in currentSaf) {
            val probed = safRepo.probeVolume(Uri.parse(vol.treeUriString))
            if (probed != null) alive.add(probed) else vanished.add(vol)
        }
        if (vanished.isNotEmpty()) {
            _uiState.update { state ->
                val usbOnly = state.mountedVolumes.filter { it.engine == VolumeEngine.USB_RAW_READ_ONLY }
                val newAll = alive + usbOnly
                val nextActive = if (state.activeVolume?.id in vanished.map { it.id }) newAll.firstOrNull() else state.activeVolume
                state.copy(mountedVolumes = newAll, activeVolume = nextActive)
            }
            if (!alreadyReported) {
                val first = vanished.first()
                val report = SafetySentinel.evaluateDisconnect(
                    driveName = first.displayName.ifBlank { fallbackDriveName },
                    wasSafelyEjected = first.id in safelyEjectedVolumeIds,
                    wasWritableSession = first.isWritable && !_uiState.value.globalWriteProtectEnabled,
                    activeTransfer = _uiState.value.activeTransfer,
                    hadRecentUnflushedWrites = first.id in volumesWithRecentWrites
                )
                recordDisconnectReport(report)
                _uiState.update { it.copy(disconnectReport = report) }
            }
        }
    }

    private suspend fun recordDisconnectReport(report: DisconnectSafetyReport) {
        localRepo.logSafetyIncident(
            SafetyIncidentEntity(
                severity = report.severity.name,
                driveName = report.driveName,
                headline = report.headline,
                summary = "${report.explanation} ${report.dataSafetySummary}",
                interruptedFile = report.interruptedFile,
                orphanTempFile = report.orphanTempArtifact,
                autoRequeuedCount = report.autoRequeuedCount,
                resolved = report.severity == com.example.domain.model.DisconnectSeverity.SAFE_CLEAN,
                timestampMillis = report.timestampMillis
            )
        )
    }

    fun mountSafVolume(treeUri: Uri) {
        viewModelScope.launch(exceptionHandler) {
            safRepo.takePersistentTreePermission(treeUri)
            val rawProbed = safRepo.probeVolume(treeUri)
            if (rawProbed == null) {
                _uiState.update {
                    it.copy(
                        activeError = StorageError.PermissionRevoked("selected drive")
                    )
                }
                return@launch
            }

            // Refine FAT32 vs exFAT if USB hardware scan already inspected this drive's partition table
            val inspectedPartitions = _uiState.value.usbDevices.flatMap { it.partitions }
            val hasOnlyFat32Writable = inspectedPartitions.any { it.filesystem == com.example.domain.model.FilesystemType.FAT32 } &&
                inspectedPartitions.none { it.filesystem == com.example.domain.model.FilesystemType.EXFAT }
            val probed = if (rawProbed.filesystem == com.example.domain.model.FilesystemType.EXFAT && hasOnlyFat32Writable) {
                rawProbed.copy(filesystem = com.example.domain.model.FilesystemType.FAT32)
            } else {
                rawProbed
            }

            safelyEjectedVolumeIds.remove(probed.id)
            localRepo.upsertPinnedVolume(
                PinnedVolumeEntity(
                    treeUriString = probed.treeUriString,
                    displayName = probed.displayName,
                    detectedFilesystem = probed.filesystem.name,
                    isWritable = probed.isWritable
                )
            )

            val shouldLock = _uiState.value.safetySettings.writeProtectOnMount
            _uiState.update { state ->
                val updated = mergeSafVolumes(state.mountedVolumes, listOf(probed))
                state.copy(
                    mountedVolumes = updated,
                    activeVolume = probed,
                    globalWriteProtectEnabled = shouldLock || state.globalWriteProtectEnabled,
                    snackbarMessage = "${probed.displayName} mounted safely${if (probed.pendingOrphanCount > 0) " (${probed.pendingOrphanCount} leftover temp file detected)" else ""}."
                )
            }
            openVolumeRoot(probed, switchTab = true)
        }
    }

    fun openVolumeRoot(volume: DriveVolume, switchTab: Boolean = true) {
        val rootId = when {
            volume.engine == VolumeEngine.SAF ->
                runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(volume.treeUriString)) }.getOrDefault("")
            volume.filesystem == FilesystemType.APFS -> "apfs_root"
            volume.filesystem == FilesystemType.EXFAT -> "exfat_root"
            else -> "hfs_root"
        }
        val rootNode = BreadcrumbNode(
            id = rootId,
            label = volume.displayName,
            uriString = volume.treeUriString,
            hfsCnid = if (volume.engine == VolumeEngine.USB_RAW_READ_ONLY &&
                (volume.filesystem == FilesystemType.HFS_PLUS || volume.filesystem == FilesystemType.HFSX)
            ) 2 else null,
            apfsInodeId = if (volume.engine == VolumeEngine.USB_RAW_READ_ONLY && volume.filesystem == FilesystemType.APFS) {
                ApfsReadOnlyReader.ROOT_DIR_INODE
            } else null,
            exFatFirstCluster = null,
            exFatNoFatChain = false
        )
        _uiState.update {
            it.copy(
                activeVolume = volume,
                breadcrumbs = listOf(rootNode),
                searchQuery = "",
                selectedCategory = FileCategory.ALL,
                expandedFolderIds = emptySet(),
                loadingTreeFolderIds = emptySet(),
                treeRows = emptyList(),
                rawItems = emptyList(),
                filteredItems = emptyList(),
                directoryStatsSummary = "",
                activeTab = if (switchTab) DriveVaultTab.EXPLORE else it.activeTab
            )
        }
        loadCurrentDirectory(forceRefresh = false)
    }

    fun openReadOnlyPartition(device: UsbHardwareDevice, partition: PartitionInfo) {
        val uriPrefix = when (partition.filesystem) {
            FilesystemType.APFS -> "usb-apfs"
            FilesystemType.EXFAT -> "usb-exfat"
            else -> "usb-hfs"
        }
        val apfsFree = (partition.apfsWriteEligibility as? ApfsWriteEligibility.Eligible)?.freeBytes
        val vol = DriveVolume(
            id = "usb_${device.deviceId}_p${partition.index}",
            displayName = partition.name,
            treeUriString = "$uriPrefix://${device.deviceId}/${partition.index}",
            engine = VolumeEngine.USB_RAW_READ_ONLY,
            filesystem = partition.filesystem,
            isWritable = false,
            totalBytes = partition.sizeBytes,
            freeBytes = apfsFree,
            usbDeviceId = device.deviceId,
            partitionIndex = partition.index,
            apfsCheckpointXid = partition.apfsCheckpointXid,
            apfsFletcher64Verified = partition.apfsFletcher64Verified,
            apfsWriteEligibility = partition.apfsWriteEligibility,
            isFileVaultUnlocked = partition.isFileVaultUnlocked
        )
        openVolumeRoot(vol, switchTab = true)
    }

    fun navigateIntoFolder(item: StorageItem) {
        if (!item.isDirectory) return
        val nextNode = BreadcrumbNode(
            id = item.id,
            label = item.name,
            uriString = item.uriString,
            hfsCnid = item.hfsCnid,
            apfsInodeId = item.apfsInodeId,
            exFatFirstCluster = item.exFatFirstCluster,
            exFatNoFatChain = item.exFatNoFatChain
        )
        _uiState.update {
            it.copy(
                breadcrumbs = it.breadcrumbs + nextNode,
                expandedFolderIds = emptySet(),
                loadingTreeFolderIds = emptySet()
            )
        }
        loadCurrentDirectory(forceRefresh = false)
    }

    fun navigateUpDirectory(): Boolean {
        val crumbs = _uiState.value.breadcrumbs
        if (crumbs.size <= 1) return false
        _uiState.update {
            it.copy(
                breadcrumbs = crumbs.dropLast(1),
                expandedFolderIds = emptySet(),
                loadingTreeFolderIds = emptySet()
            )
        }
        loadCurrentDirectory(forceRefresh = false)
        return true
    }

    fun navigateToBreadcrumb(index: Int) {
        val crumbs = _uiState.value.breadcrumbs
        if (index !in crumbs.indices) return
        _uiState.update {
            it.copy(
                breadcrumbs = crumbs.take(index + 1),
                expandedFolderIds = emptySet(),
                loadingTreeFolderIds = emptySet()
            )
        }
        loadCurrentDirectory(forceRefresh = false)
    }

    private fun dirCacheKey(volumeId: String, folderId: String): String = "$volumeId::$folderId"

    private suspend fun fetchDirectoryItems(
        volume: DriveVolume,
        folderId: String,
        hfsCnid: Int?,
        apfsInodeId: Long?,
        exFatFirstCluster: Long? = null,
        exFatNoFatChain: Boolean = false,
        forceRefresh: Boolean
    ): Result<List<StorageItem>> {
        val key = dirCacheKey(volume.id, folderId)
        if (!forceRefresh) {
            directoryCache[key]?.let { return Result.success(it) }
        }
        val result = when (volume.engine) {
            VolumeEngine.SAF -> safRepo.listChildren(Uri.parse(volume.treeUriString), folderId)
            VolumeEngine.USB_RAW_READ_ONLY -> {
                val usbDev = volume.usbDeviceId?.let { usbEngine.findAndroidUsbDevice(it) }
                val hwDev = _uiState.value.usbDevices.firstOrNull { it.deviceId == volume.usbDeviceId }
                val part = hwDev?.partitions?.firstOrNull { it.index == volume.partitionIndex }
                if (usbDev != null && hwDev != null && part != null) {
                    when (part.filesystem) {
                        FilesystemType.APFS -> usbEngine.listApfsDirectoryReadOnly(
                            device = usbDev,
                            partition = part,
                            parentInodeId = apfsInodeId ?: ApfsReadOnlyReader.ROOT_DIR_INODE,
                            logicalBlockSize = hwDev.logicalBlockSize,
                            shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() }
                        )
                        FilesystemType.EXFAT -> usbEngine.listExFatDirectoryReadOnly(
                            device = usbDev,
                            partition = part,
                            dirFirstCluster = exFatFirstCluster,
                            noFatChain = exFatNoFatChain,
                            logicalBlockSize = hwDev.logicalBlockSize,
                            shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() }
                        )
                        else -> usbEngine.listHfsPlusDirectoryReadOnly(
                            device = usbDev,
                            partition = part,
                            parentCnid = hfsCnid ?: 2,
                            logicalBlockSize = hwDev.logicalBlockSize,
                            shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() }
                        )
                    }
                } else {
                    Result.failure(IllegalStateException("USB device is no longer connected."))
                }
            }
        }
        result.onSuccess { items ->
            directoryCache[key] = items
        }
        return result
    }

    fun loadCurrentDirectory(forceRefresh: Boolean = true) {
        val volume = _uiState.value.activeVolume ?: return
        val currentNode = _uiState.value.breadcrumbs.lastOrNull() ?: return

        if (forceRefresh) {
            val prefix = "${volume.id}::"
            directoryCache.keys.removeAll { it.startsWith(prefix) }
            if (volume.engine == VolumeEngine.USB_RAW_READ_ONLY) {
                usbEngine.clearCache()
            }
        }

        directoryLoadJob?.cancel()
        directoryLoadJob = viewModelScope.launch(exceptionHandler) {
            _uiState.update { it.copy(isLoadingDirectory = true, selectedItemIds = emptySet()) }
            val result = fetchDirectoryItems(
                volume = volume,
                folderId = currentNode.id,
                hfsCnid = currentNode.hfsCnid,
                apfsInodeId = currentNode.apfsInodeId,
                exFatFirstCluster = currentNode.exFatFirstCluster,
                exFatNoFatChain = currentNode.exFatNoFatChain,
                forceRefresh = forceRefresh
            )

            // Guard against stale responses if user navigated away before I/O finished
            val latest = _uiState.value
            if (latest.activeVolume?.id != volume.id || latest.breadcrumbs.lastOrNull()?.id != currentNode.id) {
                return@launch
            }

            result.fold(
                onSuccess = { items ->
                    _uiState.update { state ->
                        val nonOrphans = items.filterNot { it.isTempOrphan }
                        val visible = applyFiltersAndSort(
                            items = nonOrphans,
                            query = state.searchQuery,
                            category = state.selectedCategory,
                            sort = state.sortOption
                        )
                        val rows = buildTreeRows(
                            volumeId = volume.id,
                            rootItems = nonOrphans,
                            expandedIds = state.expandedFolderIds,
                            loadingIds = state.loadingTreeFolderIds,
                            query = state.searchQuery,
                            category = state.selectedCategory,
                            sort = state.sortOption
                        )
                        val orphanCount = items.count { it.isTempOrphan }
                        val updatedVol = state.activeVolume?.copy(pendingOrphanCount = orphanCount)
                        state.copy(
                            rawItems = items,
                            filteredItems = visible,
                            treeRows = rows,
                            directoryStatsSummary = buildDirectoryStatsSummary(nonOrphans),
                            activeVolume = updatedVol,
                            isLoadingDirectory = false
                        )
                    }
                },
                onFailure = { err ->
                    _uiState.update {
                        it.copy(
                            isLoadingDirectory = false,
                            activeError = if (err is SecurityException) {
                                StorageError.PermissionRevoked(volume.displayName)
                            } else {
                                StorageError.UnexpectedFault(err.localizedMessage ?: "Failed to read folder.")
                            }
                        )
                    }
                }
            )
        }
    }

    fun toggleFolderExpanded(item: StorageItem) {
        if (!item.isDirectory) return
        val volume = _uiState.value.activeVolume ?: return
        val currentExpanded = _uiState.value.expandedFolderIds
        if (item.id in currentExpanded) {
            _uiState.update { state ->
                val nextExpanded = state.expandedFolderIds - item.id
                state.copy(
                    expandedFolderIds = nextExpanded,
                    treeRows = buildTreeRows(
                        volumeId = volume.id,
                        rootItems = state.rawItems.filterNot { it.isTempOrphan },
                        expandedIds = nextExpanded,
                        loadingIds = state.loadingTreeFolderIds,
                        query = state.searchQuery,
                        category = state.selectedCategory,
                        sort = state.sortOption
                    )
                )
            }
            return
        }

        val cached = directoryCache[dirCacheKey(volume.id, item.id)]
        if (cached != null) {
            _uiState.update { state ->
                val nextExpanded = state.expandedFolderIds + item.id
                state.copy(
                    expandedFolderIds = nextExpanded,
                    treeRows = buildTreeRows(
                        volumeId = volume.id,
                        rootItems = state.rawItems.filterNot { it.isTempOrphan },
                        expandedIds = nextExpanded,
                        loadingIds = state.loadingTreeFolderIds,
                        query = state.searchQuery,
                        category = state.selectedCategory,
                        sort = state.sortOption
                    )
                )
            }
            return
        }

        _uiState.update { state ->
            val nextExpanded = state.expandedFolderIds + item.id
            val nextLoading = state.loadingTreeFolderIds + item.id
            state.copy(
                expandedFolderIds = nextExpanded,
                loadingTreeFolderIds = nextLoading,
                treeRows = buildTreeRows(
                    volumeId = volume.id,
                    rootItems = state.rawItems.filterNot { it.isTempOrphan },
                    expandedIds = nextExpanded,
                    loadingIds = nextLoading,
                    query = state.searchQuery,
                    category = state.selectedCategory,
                    sort = state.sortOption
                )
            )
        }

        viewModelScope.launch(exceptionHandler) {
            val res = fetchDirectoryItems(
                volume = volume,
                folderId = item.id,
                hfsCnid = item.hfsCnid,
                apfsInodeId = item.apfsInodeId,
                exFatFirstCluster = item.exFatFirstCluster,
                exFatNoFatChain = item.exFatNoFatChain,
                forceRefresh = false
            )
            _uiState.update { state ->
                if (state.activeVolume?.id != volume.id) return@update state
                val nextLoading = state.loadingTreeFolderIds - item.id
                val nextExpanded = if (res.isSuccess) state.expandedFolderIds else state.expandedFolderIds - item.id
                state.copy(
                    expandedFolderIds = nextExpanded,
                    loadingTreeFolderIds = nextLoading,
                    treeRows = buildTreeRows(
                        volumeId = volume.id,
                        rootItems = state.rawItems.filterNot { it.isTempOrphan },
                        expandedIds = nextExpanded,
                        loadingIds = nextLoading,
                        query = state.searchQuery,
                        category = state.selectedCategory,
                        sort = state.sortOption
                    ),
                    snackbarMessage = res.exceptionOrNull()?.localizedMessage ?: state.snackbarMessage
                )
            }
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { state ->
            val nonOrphans = state.rawItems.filterNot { it.isTempOrphan }
            val volId = state.activeVolume?.id.orEmpty()
            state.copy(
                searchQuery = query,
                filteredItems = applyFiltersAndSort(nonOrphans, query, state.selectedCategory, state.sortOption),
                treeRows = buildTreeRows(volId, nonOrphans, state.expandedFolderIds, state.loadingTreeFolderIds, query, state.selectedCategory, state.sortOption)
            )
        }
    }

    fun selectCategory(category: FileCategory) {
        _uiState.update { state ->
            val nonOrphans = state.rawItems.filterNot { it.isTempOrphan }
            val volId = state.activeVolume?.id.orEmpty()
            state.copy(
                selectedCategory = category,
                filteredItems = applyFiltersAndSort(nonOrphans, state.searchQuery, category, state.sortOption),
                treeRows = buildTreeRows(volId, nonOrphans, state.expandedFolderIds, state.loadingTreeFolderIds, state.searchQuery, category, state.sortOption)
            )
        }
    }

    fun selectSortOption(sort: SortOption) {
        _uiState.update { state ->
            val nonOrphans = state.rawItems.filterNot { it.isTempOrphan }
            val volId = state.activeVolume?.id.orEmpty()
            state.copy(
                sortOption = sort,
                filteredItems = applyFiltersAndSort(nonOrphans, state.searchQuery, state.selectedCategory, sort),
                treeRows = buildTreeRows(volId, nonOrphans, state.expandedFolderIds, state.loadingTreeFolderIds, state.searchQuery, state.selectedCategory, sort)
            )
        }
    }

    fun setExplorerViewMode(mode: ExplorerViewMode) {
        _uiState.update { it.copy(viewMode = mode) }
    }

    fun createNewFolder(folderName: String) {
        val volume = _uiState.value.activeVolume ?: return
        val parent = _uiState.value.breadcrumbs.lastOrNull() ?: return
        if (_uiState.value.isEffectiveReadOnly) {
            _uiState.update {
                it.copy(
                    activeError = StorageError.WriteProtected("Cannot create folder while Read-Only Shield is active.")
                )
            }
            return
        }
        viewModelScope.launch(exceptionHandler) {
            if (volume.engine == VolumeEngine.USB_RAW_READ_ONLY && volume.filesystem == FilesystemType.APFS && _uiState.value.isActiveApfsCowWritable) {
                val usbDev = volume.usbDeviceId?.let { usbEngine.findAndroidUsbDevice(it) }
                val hwDev = _uiState.value.usbDevices.firstOrNull { it.deviceId == volume.usbDeviceId }
                val part = hwDev?.partitions?.firstOrNull { it.index == volume.partitionIndex }
                if (usbDev == null || hwDev == null || part == null) {
                    _uiState.update { it.copy(activeError = StorageError.UnexpectedFault("USB SSD is no longer attached.")) }
                    return@launch
                }
                closeActiveUsbProxy()
                usbEngine.createFolderOnApfsCow(
                    device = usbDev,
                    partition = part,
                    parentInodeId = parent.apfsInodeId ?: ApfsReadOnlyReader.ROOT_DIR_INODE,
                    logicalBlockSize = hwDev.logicalBlockSize,
                    folderName = folderName,
                    shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() }
                ).fold(
                    onSuccess = { res ->
                        volumesWithRecentWrites.add(volume.id)
                        _uiState.update {
                            it.copy(snackbarMessage = "Folder \"${res.finalName}\" committed safely (APFS xid ${res.committedXid}).")
                        }
                        refreshUsbHardware()
                        loadCurrentDirectory(forceRefresh = true)
                    },
                    onFailure = { e ->
                        _uiState.update {
                            it.copy(activeError = StorageError.UnexpectedFault(e.localizedMessage ?: "APFS folder creation aborted safely."))
                        }
                    }
                )
            } else {
                safRepo.createFolder(Uri.parse(volume.treeUriString), parent.id, folderName).fold(
                    onSuccess = {
                        volumesWithRecentWrites.add(volume.id)
                        _uiState.update { it.copy(snackbarMessage = "Folder \"$folderName\" created safely.") }
                        loadCurrentDirectory(forceRefresh = true)
                    },
                    onFailure = { e ->
                        _uiState.update {
                            it.copy(activeError = StorageError.UnexpectedFault(e.localizedMessage ?: "Folder creation failed."))
                        }
                    }
                )
            }
        }
    }

    fun openFilePreview(item: StorageItem) {
        if (item.isDirectory) {
            navigateIntoFolder(item)
            return
        }
        previewJob?.cancel()
        closeActiveUsbProxy()
        previewJob = viewModelScope.launch(exceptionHandler) {
            _uiState.update {
                it.copy(
                    isPreviewLoading = true,
                    previewPdfBitmap = null,
                    previewImageBitmap = null,
                    previewStreamPfd = null,
                    previewPdfPageIndex = 0,
                    previewPayload = PreviewPayload(item = item)
                )
            }
            if (item.engine == VolumeEngine.SAF) {
                val uri = Uri.parse(item.uriString)
                when {
                    item.category == FileCategory.CODE -> {
                        val (text, truncated) = runCatching { safRepo.readTextPreview(uri) }.getOrDefault("" to false)
                        _uiState.update {
                            it.copy(
                                isPreviewLoading = false,
                                previewPayload = PreviewPayload(item = item, textContent = text, textTruncated = truncated)
                            )
                        }
                    }
                    item.extension == "pdf" || item.mimeType == "application/pdf" -> {
                        val (bmp, count) = safRepo.renderPdfPage(uri, 0)
                        _uiState.update {
                            it.copy(
                                isPreviewLoading = false,
                                previewPdfBitmap = bmp,
                                previewPdfPageIndex = 0,
                                previewPayload = PreviewPayload(item = item, pdfPageCount = count)
                            )
                        }
                    }
                    else -> {
                        _uiState.update {
                            it.copy(
                                isPreviewLoading = false,
                                previewPayload = PreviewPayload(item = item)
                            )
                        }
                    }
                }
            } else {
                // Zero-disk-leakage read-only preview & seekable FUSE streaming directly from Mac APFS/HFS+ USB SSD
                val volume = _uiState.value.activeVolume
                val usbDev = volume?.usbDeviceId?.let { usbEngine.findAndroidUsbDevice(it) }
                val hwDev = _uiState.value.usbDevices.firstOrNull { it.deviceId == volume?.usbDeviceId }
                val part = hwDev?.partitions?.firstOrNull { it.index == volume?.partitionIndex }

                if (usbDev == null || hwDev == null || part == null) {
                    _uiState.update {
                        it.copy(isPreviewLoading = false, previewPayload = PreviewPayload(item = item))
                    }
                    return@launch
                }

                when {
                    item.category == FileCategory.CODE -> {
                        val maxPreview = 64 * 1024
                        val bytes = usbEngine.readUsbFilePreviewBytesReadOnly(
                            device = usbDev,
                            partition = part,
                            item = item,
                            logicalBlockSize = hwDev.logicalBlockSize,
                            maxBytes = maxPreview,
                            shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() }
                        ).getOrNull()
                        val text = bytes?.toString(Charsets.UTF_8)
                        _uiState.update {
                            it.copy(
                                isPreviewLoading = false,
                                previewPayload = PreviewPayload(
                                    item = item,
                                    textContent = text,
                                    textTruncated = item.sizeBytes > maxPreview
                                )
                            )
                        }
                    }

                    item.extension == "pdf" || item.mimeType == "application/pdf" -> {
                        val handle = usbEngine.openReadOnlySeekableProxyFd(
                            device = usbDev,
                            partition = part,
                            item = item,
                            logicalBlockSize = hwDev.logicalBlockSize,
                            shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() }
                        )
                        if (handle != null) {
                            activeUsbProxy = handle
                            val (bmp, count) = safRepo.renderPdfPageFromPfd(handle.pfd, 0)
                            if (count <= 0) closeActiveUsbProxy()
                            _uiState.update {
                                it.copy(
                                    isPreviewLoading = false,
                                    previewPdfBitmap = bmp,
                                    previewPdfPageIndex = 0,
                                    previewPayload = PreviewPayload(item = item, pdfPageCount = count)
                                )
                            }
                        } else {
                            _uiState.update {
                                it.copy(isPreviewLoading = false, previewPayload = PreviewPayload(item = item))
                            }
                        }
                    }

                    item.category == FileCategory.PHOTOS -> {
                        val bmp = if (item.sizeBytes in 1L..(12L * 1024 * 1024)) {
                            val bytes = usbEngine.readUsbFilePreviewBytesReadOnly(
                                device = usbDev,
                                partition = part,
                                item = item,
                                logicalBlockSize = hwDev.logicalBlockSize,
                                maxBytes = 12 * 1024 * 1024,
                                shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() }
                            ).getOrNull()
                            bytes?.let { decodeDownsampledBitmap(it, maxDimension = 1440) }
                        } else {
                            // Large >12 MB photo (DSLR/HEIC/PNG): stream & downsample via seekable proxy FD, then release immediately
                            val handle = usbEngine.openReadOnlySeekableProxyFd(
                                device = usbDev,
                                partition = part,
                                item = item,
                                logicalBlockSize = hwDev.logicalBlockSize,
                                shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() }
                            )
                            handle?.use { decodeDownsampledBitmapFromFd(it.pfd.fileDescriptor, maxDimension = 1440) }
                        }
                        _uiState.update {
                            it.copy(
                                isPreviewLoading = false,
                                previewImageBitmap = bmp,
                                previewPayload = PreviewPayload(item = item)
                            )
                        }
                    }

                    item.category == FileCategory.VIDEOS || item.category == FileCategory.AUDIO -> {
                        val handle = usbEngine.openReadOnlySeekableProxyFd(
                            device = usbDev,
                            partition = part,
                            item = item,
                            logicalBlockSize = hwDev.logicalBlockSize,
                            shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() }
                        )
                        activeUsbProxy = handle
                        _uiState.update {
                            it.copy(
                                isPreviewLoading = false,
                                previewStreamPfd = handle?.pfd,
                                previewPayload = PreviewPayload(item = item)
                            )
                        }
                    }

                    else -> {
                        _uiState.update {
                            it.copy(
                                isPreviewLoading = false,
                                previewPayload = PreviewPayload(item = item)
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun decodeDownsampledBitmap(bytes: ByteArray, maxDimension: Int): Bitmap? =
        withContext(Dispatchers.Default) {
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
                var sampleSize = 1
                while (bounds.outWidth / sampleSize > maxDimension || bounds.outHeight / sampleSize > maxDimension) {
                    sampleSize *= 2
                }
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            }.getOrNull()
        }

    private suspend fun decodeDownsampledBitmapFromFd(fd: java.io.FileDescriptor, maxDimension: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            runCatching {
                android.system.Os.lseek(fd, 0L, android.system.OsConstants.SEEK_SET)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFileDescriptor(fd, null, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
                var sampleSize = 1
                while (bounds.outWidth / sampleSize > maxDimension || bounds.outHeight / sampleSize > maxDimension) {
                    sampleSize *= 2
                }
                android.system.Os.lseek(fd, 0L, android.system.OsConstants.SEEK_SET)
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                BitmapFactory.decodeFileDescriptor(fd, null, opts)
            }.getOrNull()
        }

    fun loadPdfPage(pageIndex: Int) {
        val item = _uiState.value.previewPayload?.item ?: return
        previewJob?.cancel()
        previewJob = viewModelScope.launch(exceptionHandler) {
            val (bmp, count) = if (item.engine == VolumeEngine.SAF) {
                safRepo.renderPdfPage(Uri.parse(item.uriString), pageIndex)
            } else {
                var handle = activeUsbProxy
                if (handle == null) {
                    val volume = _uiState.value.activeVolume
                    val usbDev = volume?.usbDeviceId?.let { usbEngine.findAndroidUsbDevice(it) }
                    val hwDev = _uiState.value.usbDevices.firstOrNull { it.deviceId == volume?.usbDeviceId }
                    val part = hwDev?.partitions?.firstOrNull { it.index == volume?.partitionIndex }
                    if (usbDev != null && hwDev != null && part != null) {
                        handle = usbEngine.openReadOnlySeekableProxyFd(
                            device = usbDev,
                            partition = part,
                            item = item,
                            logicalBlockSize = hwDev.logicalBlockSize,
                            shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() }
                        )
                        activeUsbProxy = handle
                    }
                }
                handle?.let { safRepo.renderPdfPageFromPfd(it.pfd, pageIndex) } ?: (null to 0)
            }
            _uiState.update {
                it.copy(
                    previewPdfBitmap = bmp,
                    previewPdfPageIndex = pageIndex.coerceIn(0, (count - 1).coerceAtLeast(0))
                )
            }
        }
    }

    fun computePreviewSha256() {
        val payload = _uiState.value.previewPayload ?: return
        previewJob?.cancel()
        previewJob = viewModelScope.launch(exceptionHandler) {
            _uiState.update { it.copy(isPreviewLoading = true) }
            val hash: String? = if (payload.item.engine == VolumeEngine.SAF) {
                safRepo.computeSha256ForUri(Uri.parse(payload.item.uriString)) {
                    usbSafetyManager.isIoPausedOrAborted()
                }
            } else {
                // Release any active proxy FD before claiming the USB bus for full-speed 128 KB sequential hashing
                closeActiveUsbProxy()
                val volume = _uiState.value.activeVolume
                val usbDev = volume?.usbDeviceId?.let { usbEngine.findAndroidUsbDevice(it) }
                val hwDev = _uiState.value.usbDevices.firstOrNull { it.deviceId == volume?.usbDeviceId }
                val part = hwDev?.partitions?.firstOrNull { it.index == volume?.partitionIndex }
                if (usbDev != null && hwDev != null && part != null) {
                    val nullOut = object : java.io.OutputStream() {
                        override fun write(b: Int) {}
                        override fun write(b: ByteArray, off: Int, len: Int) {}
                    }
                    val res = when (part.filesystem) {
                        FilesystemType.APFS -> usbEngine.exportApfsFileReadOnly(
                            device = usbDev,
                            partition = part,
                            item = payload.item,
                            logicalBlockSize = hwDev.logicalBlockSize,
                            outputStream = nullOut,
                            shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() }
                        )
                        FilesystemType.EXFAT -> usbEngine.exportExFatFileReadOnly(
                            device = usbDev,
                            partition = part,
                            item = payload.item,
                            logicalBlockSize = hwDev.logicalBlockSize,
                            outputStream = nullOut,
                            shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() }
                        )
                        else -> usbEngine.exportHfsPlusFileReadOnly(
                            device = usbDev,
                            partition = part,
                            item = payload.item,
                            logicalBlockSize = hwDev.logicalBlockSize,
                            outputStream = nullOut,
                            shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() },
                            onProgress = {}
                        )
                    }
                    res.getOrNull()
                } else {
                    null
                }
            }
            _uiState.update { state ->
                val currentPayload = state.previewPayload ?: return@update state.copy(isPreviewLoading = false)
                if (currentPayload.item.id != payload.item.id) return@update state
                state.copy(
                    isPreviewLoading = false,
                    previewPayload = currentPayload.copy(computedSha256 = hash ?: "Unable to read file")
                )
            }
        }
    }

    fun dismissPreview() {
        previewJob?.cancel()
        previewJob = null
        closeActiveUsbProxy()
        _uiState.update {
            it.copy(
                isPreviewLoading = false,
                previewPayload = null,
                previewPdfBitmap = null,
                previewImageBitmap = null,
                previewStreamPfd = null,
                previewPdfPageIndex = 0
            )
        }
    }

    fun setPendingExportItem(item: StorageItem) {
        pendingExportItem = item
    }

    fun completePendingExport(destinationUri: Uri?) {
        val item = pendingExportItem
        pendingExportItem = null
        if (item != null && destinationUri != null) {
            exportItemToPhone(item, destinationUri)
        }
    }

    fun uploadFilesToActiveVolume(
        uris: List<Uri>,
        bypassBatteryWarning: Boolean = false,
        stagedIds: List<Long?> = emptyList()
    ) {
        if (uris.isEmpty()) return
        val volume = _uiState.value.activeVolume
        if (volume == null) {
            stageFilesToOutbox(uris, "No writable SSD mounted yet")
            return
        }

        // If volume is strictly Read-Only or Write-Protect Shield is ON, offer safe Outbox redirect
        if (_uiState.value.isEffectiveReadOnly) {
            _uiState.update { it.copy(pendingReadOnlyRedirectUris = uris) }
            return
        }

        val batteryPercent = readBatteryPercent()
        viewModelScope.launch(exceptionHandler) {
            val metas = uris.map { safRepo.resolveSourceFileMeta(it) }
            val totalBatchSize = metas.sumOf { it.sizeBytes }
            val firstMeta = metas.first()

            val isApfsCowUnlocked = _uiState.value.isActiveApfsCowWritable
            val preFlight = SafetySentinel.validateUploadPreFlight(
                volume = volume,
                globalWriteProtectEnabled = _uiState.value.globalWriteProtectEnabled,
                fileName = firstMeta.displayName,
                fileSizeBytes = totalBatchSize,
                batteryPercent = batteryPercent,
                bypassBatteryWarning = bypassBatteryWarning,
                apfsCowWriteUnlocked = isApfsCowUnlocked
            )

            when (preFlight) {
                is PreFlightResult.Blocked -> {
                    _uiState.update { it.copy(activeError = preFlight.error) }
                    return@launch
                }
                is PreFlightResult.AdvisoryWarning -> {
                    pendingBatteryStagedIds = stagedIds
                    _uiState.update { it.copy(pendingBatteryWarningUris = uris) }
                    return@launch
                }
                PreFlightResult.Approved -> Unit
            }

            // Also verify individual FAT32 4 GB limits across every file in the batch
            for (meta in metas) {
                val perFileCheck = SafetySentinel.validateUploadPreFlight(
                    volume = volume,
                    globalWriteProtectEnabled = _uiState.value.globalWriteProtectEnabled,
                    fileName = meta.displayName,
                    fileSizeBytes = meta.sizeBytes,
                    batteryPercent = batteryPercent,
                    bypassBatteryWarning = true,
                    apfsCowWriteUnlocked = isApfsCowUnlocked
                )
                if (perFileCheck is PreFlightResult.Blocked) {
                    _uiState.update { it.copy(activeError = perFileCheck.error) }
                    return@launch
                }
            }

            if (isApfsCowUnlocked) {
                startApfsCowUploadBatch(volume, uris, metas, stagedIds)
            } else {
                startAtomicUploadBatch(volume, uris, metas, stagedIds)
            }
        }
    }

    private fun startApfsCowUploadBatch(
        volume: DriveVolume,
        uris: List<Uri>,
        metas: List<com.example.data.storage.SourceFileMeta>,
        stagedIds: List<Long?> = emptyList()
    ) {
        val parentInodeId = _uiState.value.breadcrumbs.lastOrNull()?.apfsInodeId ?: ApfsReadOnlyReader.ROOT_DIR_INODE
        val usbDev = volume.usbDeviceId?.let { usbEngine.findAndroidUsbDevice(it) }
        val hwDev = _uiState.value.usbDevices.firstOrNull { it.deviceId == volume.usbDeviceId }
        val part = hwDev?.partitions?.firstOrNull { it.index == volume.partitionIndex }
        if (usbDev == null || hwDev == null || part == null) {
            _uiState.update { it.copy(activeError = StorageError.UnexpectedFault("APFS SSD is no longer connected.")) }
            return
        }

        closeActiveUsbProxy()
        activeTransferJob?.cancel()
        usbSafetyManager.clearPauseUnmountGate()
        activeBatchUris = uris
        activeBatchStagedIds = stagedIds
        activeBatchIndex = 0

        activeTransferJob = viewModelScope.launch(exceptionHandler) {
            val verifiedNames = mutableListOf<String>()
            val resolver = getApplication<Application>().contentResolver
            volumesWithRecentWrites.add(volume.id)
            safelyEjectedVolumeIds.remove(volume.id)

            for (idx in metas.indices) {
                activeBatchIndex = idx
                val meta = metas[idx]
                val remainingNames = metas.drop(idx + 1).map { it.displayName }

                val journalId = localRepo.beginTransferJournal(
                    TransferRecordEntity(
                        fileName = meta.displayName,
                        tempArtifactName = null,
                        volumeId = volume.id,
                        volumeName = volume.displayName,
                        direction = TransferDirection.UPLOAD_TO_SSD.name,
                        totalBytes = meta.sizeBytes,
                        transferredBytes = 0L,
                        averageSpeedBytesPerSec = 0L,
                        sourceSha256 = null,
                        destinationSha256 = null,
                        status = TransferStatus.IN_PROGRESS.name,
                        detailMessage = "APFS Copy-on-Write commit in progress..."
                    )
                )

                _uiState.update {
                    it.copy(
                        activeTab = DriveVaultTab.TRANSFERS,
                        activeTransfer = ActiveTransferState(
                            jobId = journalId,
                            fileName = meta.displayName,
                            tempFileName = null,
                            volumeId = volume.id,
                            volumeName = volume.displayName,
                            direction = TransferDirection.UPLOAD_TO_SSD,
                            phase = TransferPhase.PRE_FLIGHT,
                            bytesTransferred = 0L,
                            totalBytes = meta.sizeBytes,
                            speedBytesPerSec = 0L,
                            currentFileIndex = idx + 1,
                            totalFilesInBatch = metas.size,
                            verifiedFilesInBatch = verifiedNames.toList(),
                            remainingQueuedFiles = remainingNames
                        )
                    )
                }

                val startNs = System.nanoTime()
                val res = usbEngine.uploadFileToApfsCow(
                    device = usbDev,
                    partition = part,
                    parentInodeId = parentInodeId,
                    logicalBlockSize = hwDev.logicalBlockSize,
                    fileName = meta.displayName,
                    sourceSizeBytes = meta.sizeBytes,
                    openSourceStream = { runCatching { resolver.openInputStream(meta.uri) }.getOrNull() },
                    isPausedProvider = { _uiState.value.activeTransfer?.isPaused == true },
                    shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() },
                    onPhaseChanged = { phase ->
                        _uiState.update { st ->
                            st.copy(activeTransfer = st.activeTransfer?.copy(phase = phase))
                        }
                    },
                    onProgress = { written ->
                        val elapsed = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                        val speed = (written / elapsed).toLong()
                        _uiState.update { st ->
                            st.copy(
                                activeTransfer = st.activeTransfer?.copy(
                                    bytesTransferred = written,
                                    speedBytesPerSec = speed
                                )
                            )
                        }
                    }
                )

                res.fold(
                    onSuccess = { commit ->
                        verifiedNames.add(commit.finalName)
                        activeBatchStagedIds.getOrNull(idx)?.let { stagedId ->
                            localRepo.removeStagedTransfer(stagedId)
                        }
                        val elapsed = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                        localRepo.completeTransferJournal(
                            id = journalId,
                            status = TransferStatus.VERIFIED.name,
                            transferredBytes = commit.bytesWritten,
                            speedBytesPerSec = (commit.bytesWritten / elapsed).toLong(),
                            sourceSha256 = commit.sha256,
                            destinationSha256 = commit.sha256,
                            detailMessage = "APFS CoW checkpoint xid ${commit.previousXid} -> ${commit.committedXid}, Fletcher-64 & SHA-256 verified."
                        )
                    },
                    onFailure = { err ->
                        val wasDisconnectAbort = usbSafetyManager.isIoPausedOrAborted()
                        localRepo.completeTransferJournal(
                            id = journalId,
                            status = if (wasDisconnectAbort) TransferStatus.INTERRUPTED.name else TransferStatus.FAILED.name,
                            transferredBytes = _uiState.value.activeTransfer?.bytesTransferred ?: 0L,
                            speedBytesPerSec = 0L,
                            sourceSha256 = null,
                            destinationSha256 = null,
                            detailMessage = err.localizedMessage ?: "APFS CoW commit aborted safely."
                        )
                        if (wasDisconnectAbort) {
                            _uiState.update { it.copy(activeTransfer = null) }
                        } else {
                            _uiState.update {
                                it.copy(
                                    activeTransfer = null,
                                    activeError = StorageError.UnexpectedFault(
                                        err.localizedMessage ?: "APFS CoW commit aborted — previous checkpoint untouched."
                                    )
                                )
                            }
                        }
                        return@launch
                    }
                )
            }

            activeBatchUris = emptyList()
            activeBatchStagedIds = emptyList()
            activeBatchIndex = 0
            _uiState.update {
                it.copy(
                    activeTransfer = null,
                    snackbarMessage = "${verifiedNames.size} file(s) committed to APFS with Fletcher-64 & SHA-256 verification."
                )
            }
            refreshUsbHardware()
            loadCurrentDirectory(forceRefresh = true)
        }
    }

    private fun startAtomicUploadBatch(
        volume: DriveVolume,
        uris: List<Uri>,
        metas: List<com.example.data.storage.SourceFileMeta>,
        stagedIds: List<Long?> = emptyList()
    ) {
        val parentDocId = _uiState.value.breadcrumbs.lastOrNull()?.id
            ?: runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(volume.treeUriString)) }.getOrDefault("")
        val settings = _uiState.value.safetySettings

        activeTransferJob?.cancel()
        usbSafetyManager.clearPauseUnmountGate()
        activeBatchUris = uris
        activeBatchStagedIds = stagedIds
        activeBatchIndex = 0

        activeTransferJob = viewModelScope.launch(exceptionHandler) {
            val verifiedNames = mutableListOf<String>()
            val treeUri = Uri.parse(volume.treeUriString)
            var existingSnapshot = _uiState.value.rawItems
            volumesWithRecentWrites.add(volume.id)
            safelyEjectedVolumeIds.remove(volume.id)

            for (idx in metas.indices) {
                activeBatchIndex = idx
                val meta = metas[idx]
                val remainingNames = metas.drop(idx + 1).map { it.displayName }

                val journalId = localRepo.beginTransferJournal(
                    TransferRecordEntity(
                        fileName = meta.displayName,
                        tempArtifactName = if (settings.atomicTempStaging) ".${meta.displayName}.ssdvault.tmp" else null,
                        volumeId = volume.id,
                        volumeName = volume.displayName,
                        direction = TransferDirection.UPLOAD_TO_SSD.name,
                        totalBytes = meta.sizeBytes,
                        transferredBytes = 0L,
                        averageSpeedBytesPerSec = 0L,
                        sourceSha256 = null,
                        destinationSha256 = null,
                        status = TransferStatus.IN_PROGRESS.name,
                        detailMessage = "Atomic staging in progress..."
                    )
                )

                _uiState.update {
                    it.copy(
                        activeTab = DriveVaultTab.TRANSFERS,
                        activeTransfer = ActiveTransferState(
                            jobId = journalId,
                            fileName = meta.displayName,
                            tempFileName = null,
                            volumeId = volume.id,
                            volumeName = volume.displayName,
                            direction = TransferDirection.UPLOAD_TO_SSD,
                            phase = TransferPhase.PRE_FLIGHT,
                            bytesTransferred = 0L,
                            totalBytes = meta.sizeBytes,
                            speedBytesPerSec = 0L,
                            currentFileIndex = idx + 1,
                            totalFilesInBatch = metas.size,
                            verifiedFilesInBatch = verifiedNames.toList(),
                            remainingQueuedFiles = remainingNames
                        )
                    )
                }

                val outcome = safRepo.uploadFileSafely(
                    source = meta,
                    destTreeUri = treeUri,
                    destParentDocId = parentDocId,
                    existingItems = existingSnapshot,
                    conflictPolicy = settings.conflictPolicy,
                    useAtomicStaging = settings.atomicTempStaging,
                    verifySha256AfterWrite = settings.verifySha256AfterWrite,
                    isPausedProvider = { _uiState.value.activeTransfer?.isPaused == true },
                    shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() },
                    onPhaseChanged = { phase, tempName ->
                        _uiState.update { st ->
                            st.copy(
                                activeTransfer = st.activeTransfer?.copy(
                                    phase = phase,
                                    tempFileName = tempName ?: st.activeTransfer.tempFileName
                                )
                            )
                        }
                    },
                    onProgress = { bytes, speed, chunkSize ->
                        _uiState.update { st ->
                            st.copy(
                                activeTransfer = st.activeTransfer?.copy(
                                    bytesTransferred = bytes,
                                    speedBytesPerSec = speed,
                                    chunkSizeBytes = chunkSize
                                )
                            )
                        }
                    }
                )

                when (outcome) {
                    is TransferExecutionResult.Success -> {
                        val res = outcome.outcome
                        verifiedNames.add(res.finalFileName)
                        // Remove from Outbox only after this individual file is 100% verified on the SSD
                        activeBatchStagedIds.getOrNull(idx)?.let { stagedId ->
                            localRepo.removeStagedTransfer(stagedId)
                        }
                        localRepo.completeTransferJournal(
                            id = journalId,
                            status = TransferStatus.VERIFIED.name,
                            transferredBytes = res.bytesWritten,
                            speedBytesPerSec = res.averageSpeedBytesPerSec,
                            sourceSha256 = res.sourceSha256,
                            destinationSha256 = res.destinationSha256,
                            detailMessage = if (res.skippedBecauseDuplicate) {
                                "Skipped existing file (Duplicate Protection)."
                            } else if (res.destinationSha256 != null) {
                                "Atomic commit & SHA-256 read-back match verified."
                            } else {
                                "Atomic commit completed."
                            }
                        )
                        existingSnapshot = safRepo.listChildren(treeUri, parentDocId).getOrDefault(existingSnapshot)
                    }
                    is TransferExecutionResult.Failure -> {
                        val err = outcome.error
                        localRepo.completeTransferJournal(
                            id = journalId,
                            status = if (err is StorageError.DeviceDetached) TransferStatus.INTERRUPTED.name else TransferStatus.FAILED.name,
                            transferredBytes = outcome.bytesTransferredBeforeFailure,
                            speedBytesPerSec = 0L,
                            sourceSha256 = null,
                            destinationSha256 = null,
                            detailMessage = "${err.title}: ${err.message}"
                        )
                        if (outcome.orphanTempName != null) {
                            localRepo.setPendingOrphan(volume.treeUriString, outcome.orphanTempName)
                        }

                        // If I/O failed due to physical disconnect, trigger UsbSafetyManager Pause/Unmount & full Safety Verdict!
                        if (err is StorageError.DeviceDetached) {
                            usbSafetyManager.triggerImmediatePauseAndUnmount(
                                deviceId = volume.usbDeviceId ?: -1,
                                driveName = volume.displayName,
                                wasCleanEject = false
                            )
                            val activeSnapshot = _uiState.value.activeTransfer
                            if (activeSnapshot != null) {
                                preserveInterruptedBatchToOutbox(activeSnapshot)
                                val report = SafetySentinel.evaluateDisconnect(
                                    driveName = volume.displayName,
                                    wasSafelyEjected = false,
                                    wasWritableSession = true,
                                    activeTransfer = activeSnapshot
                                )
                                recordDisconnectReport(report)
                                _uiState.update { it.copy(activeTransfer = null, disconnectReport = report) }
                            }
                        } else {
                            _uiState.update { it.copy(activeTransfer = null, activeError = err) }
                        }
                        return@launch
                    }
                }
            }

            activeBatchUris = emptyList()
            activeBatchStagedIds = emptyList()
            activeBatchIndex = 0
            _uiState.update {
                it.copy(
                    activeTransfer = null,
                    snackbarMessage = "${verifiedNames.size} file(s) uploaded & SHA-256 verified safely."
                )
            }
            loadCurrentDirectory()
        }
    }

    fun togglePauseActiveTransfer() {
        _uiState.update { state ->
            val current = state.activeTransfer ?: return@update state
            state.copy(activeTransfer = current.copy(isPaused = !current.isPaused))
        }
    }

    fun cancelActiveTransfer() {
        val current = _uiState.value.activeTransfer ?: return
        activeTransferJob?.cancel(CancellationException("USER_CANCELLED"))
        activeTransferJob = null
        viewModelScope.launch(exceptionHandler) {
            localRepo.completeTransferJournal(
                id = current.jobId,
                status = TransferStatus.CANCELLED.name,
                transferredBytes = current.bytesTransferred,
                speedBytesPerSec = 0L,
                sourceSha256 = null,
                destinationSha256 = null,
                detailMessage = "Cancelled cleanly by user; partial temporary file removed."
            )
            _uiState.update {
                it.copy(
                    activeTransfer = null,
                    snackbarMessage = "Transfer cancelled cleanly — existing SSD files untouched."
                )
            }
            loadCurrentDirectory()
        }
    }

    fun stageFilesToOutbox(uris: List<Uri>, reason: String = "Staged for next writable SSD") {
        viewModelScope.launch(exceptionHandler) {
            var added = 0
            for (uri in uris) {
                safRepo.takePersistentReadPermission(uri)
                val meta = safRepo.resolveSourceFileMeta(uri)
                val hash = safRepo.computeSha256ForUri(uri)
                localRepo.addStagedTransfer(
                    StagedTransferEntity(
                        sourceUriString = uri.toString(),
                        displayName = meta.displayName,
                        mimeType = meta.mimeType,
                        sizeBytes = meta.sizeBytes,
                        precomputedSha256 = hash,
                        targetSubfolder = _uiState.value.breadcrumbs.lastOrNull()?.label ?: "Root",
                        reason = reason
                    )
                )
                added++
            }
            _uiState.update {
                it.copy(
                    pendingReadOnlyRedirectUris = null,
                    activeTab = DriveVaultTab.TRANSFERS,
                    snackbarMessage = "$added file(s) hashed & queued safely in Local Outbox."
                )
            }
        }
    }

    fun flushOutboxToActiveVolume() {
        val staged = _uiState.value.stagedOutbox
        if (staged.isEmpty()) return
        val volume = _uiState.value.activeVolume
        if (volume == null || _uiState.value.isEffectiveReadOnly) {
            _uiState.update {
                it.copy(
                    activeError = StorageError.WriteProtected(
                        "Connect and unlock a writable exFAT, FAT32, or eligible APFS volume before uploading your saved files."
                    )
                )
            }
            return
        }
        val uris = staged.map { Uri.parse(it.sourceUriString) }
        val stagedIds: List<Long?> = staged.map { it.id }
        uploadFilesToActiveVolume(uris = uris, stagedIds = stagedIds)
    }

    fun removeStagedItem(id: Long) {
        viewModelScope.launch(exceptionHandler) { localRepo.removeStagedTransfer(id) }
    }

    fun resolveExternalReadOnlyUri(item: StorageItem): Uri? {
        if (SafetySentinel.isSafeLocalContentUri(item.uriString)) {
            return Uri.parse(item.uriString)
        }
        if (item.engine == VolumeEngine.USB_RAW_READ_ONLY && !item.isDirectory) {
            val activeVol = _uiState.value.activeVolume ?: return null
            val devId = activeVol.usbDeviceId ?: return null
            val partIdx = activeVol.partitionIndex ?: return null
            return com.example.data.storage.DriveVaultDocumentsProvider.buildDocumentUriForItem(
                deviceId = devId,
                partitionIndex = partIdx,
                item = item
            )
        }
        return null
    }

    fun toggleItemSelection(item: StorageItem) {
        _uiState.update { state ->
            val next = if (item.id in state.selectedItemIds) {
                state.selectedItemIds - item.id
            } else {
                state.selectedItemIds + item.id
            }
            state.copy(selectedItemIds = next)
        }
    }

    fun selectAllVisibleItems() {
        _uiState.update { state ->
            val visibleIds = if (state.viewMode == ExplorerViewMode.TREE) {
                state.treeRows.map { it.item.id }.toSet()
            } else {
                state.filteredItems.map { it.id }.toSet()
            }
            val next = if (visibleIds.isNotEmpty() && visibleIds.all { it in state.selectedItemIds }) {
                emptySet()
            } else {
                visibleIds
            }
            state.copy(selectedItemIds = next)
        }
    }

    fun clearSelection() {
        _uiState.update { it.copy(selectedItemIds = emptySet()) }
    }

    fun prepareBatchExportSelected(): Boolean {
        val state = _uiState.value
        val selectedIds = state.selectedItemIds
        if (selectedIds.isEmpty()) return false
        val byId = LinkedHashMap<String, StorageItem>()
        state.rawItems.forEach { byId[it.id] = it }
        state.treeRows.forEach { byId[it.item.id] = it.item }
        val items = selectedIds.mapNotNull { byId[it] }
        if (items.isEmpty()) return false
        pendingBatchExportItems = items
        return true
    }

    fun completePendingBatchExport(phoneTreeUri: Uri?) {
        val items = pendingBatchExportItems
        pendingBatchExportItems = emptyList()
        if (phoneTreeUri != null && items.isNotEmpty()) {
            clearSelection()
            exportItemsToPhoneFolder(items, phoneTreeUri)
        }
    }

    /**
     * Strictly READ-ONLY batch & recursive folder copy from ANY connected SSD
     * (Mac APFS, FileVault-unlocked APFS, HFS+/HFSX, or exFAT/FAT32) to a chosen Phone folder.
     * Zero bytes are written to the SSD; every saved file on the phone is fsynced and SHA-256 verified.
     */
    fun exportItemsToPhoneFolder(items: List<StorageItem>, phoneTreeUri: Uri) {
        if (items.isEmpty()) return
        activeTransferJob?.cancel()
        closeActiveUsbProxy()
        usbSafetyManager.clearPauseUnmountGate()

        activeTransferJob = viewModelScope.launch(exceptionHandler) {
            val volume = _uiState.value.activeVolume ?: return@launch
            val resolver = getApplication<Application>().contentResolver
            val rootPhoneDocId: String = runCatching { DocumentsContract.getTreeDocumentId(phoneTreeUri) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: run {
                    _uiState.update {
                        it.copy(activeError = StorageError.UnexpectedFault("Selected phone folder could not be opened."))
                    }
                    return@launch
                }

            data class PlannedExport(val item: StorageItem, val relFolders: List<String>)
            val plan = mutableListOf<PlannedExport>()
            val visitedDirIds = HashSet<String>()

            suspend fun collectItems(entries: List<StorageItem>, prefixFolders: List<String>, depth: Int) {
                for (entry in entries) {
                    if (plan.size >= 2_000 || usbSafetyManager.isIoPausedOrAborted()) break
                    if (entry.isDirectory) {
                        if (depth >= 8 || !visitedDirIds.add(entry.id)) continue
                        val children = fetchDirectoryItems(
                            volume = volume,
                            folderId = entry.id,
                            hfsCnid = entry.hfsCnid,
                            apfsInodeId = entry.apfsInodeId,
                            exFatFirstCluster = entry.exFatFirstCluster,
                            exFatNoFatChain = entry.exFatNoFatChain,
                            forceRefresh = false
                        ).getOrDefault(emptyList()).filterNot { it.isTempOrphan }
                        collectItems(children, prefixFolders + entry.name, depth + 1)
                    } else {
                        plan.add(PlannedExport(entry, prefixFolders))
                    }
                }
            }

            _uiState.update {
                it.copy(
                    activeTab = DriveVaultTab.TRANSFERS,
                    activeTransfer = ActiveTransferState(
                        jobId = 0L,
                        fileName = "Scanning ${items.size} item(s) on ${volume.displayName}...",
                        tempFileName = null,
                        volumeId = volume.id,
                        volumeName = volume.displayName,
                        direction = TransferDirection.EXPORT_TO_PHONE,
                        phase = TransferPhase.PRE_FLIGHT,
                        bytesTransferred = 0L,
                        totalBytes = 0L,
                        speedBytesPerSec = 0L,
                        currentFileIndex = 1,
                        totalFilesInBatch = items.size
                    )
                )
            }

            collectItems(items, emptyList(), 0)
            if (plan.isEmpty()) {
                _uiState.update {
                    it.copy(
                        activeTransfer = null,
                        snackbarMessage = "No files found inside the selected folder(s)."
                    )
                }
                return@launch
            }

            val folderDocIdCache = HashMap<List<String>, String>().apply {
                put(emptyList(), rootPhoneDocId)
            }

            suspend fun ensurePhoneSubfolder(segments: List<String>): Result<String> {
                folderDocIdCache[segments]?.let { return Result.success(it) }
                var parentDoc = rootPhoneDocId
                val built = mutableListOf<String>()
                for (seg in segments) {
                    built.add(seg)
                    val key = built.toList()
                    val cached = folderDocIdCache[key]
                    if (cached != null) {
                        parentDoc = cached
                    } else {
                        val nextId = safRepo.createOrGetSubfolder(phoneTreeUri, parentDoc, seg)
                            .getOrElse { return Result.failure(it) }
                        folderDocIdCache[key] = nextId
                        parentDoc = nextId
                    }
                }
                return Result.success(parentDoc)
            }

            val verifiedNames = mutableListOf<String>()
            for (idx in plan.indices) {
                val entry = plan[idx]
                val item = entry.item
                val remainingNames = plan.drop(idx + 1).map { it.item.name }

                val targetFolderDocId = ensurePhoneSubfolder(entry.relFolders).getOrElse { err ->
                    _uiState.update {
                        it.copy(
                            activeTransfer = null,
                            activeError = StorageError.UnexpectedFault(err.localizedMessage ?: "Could not create phone folder.")
                        )
                    }
                    return@launch
                }

                val (destUri, finalName) = safRepo.createConflictSafeDestinationFile(
                    treeUri = phoneTreeUri,
                    parentDocId = targetFolderDocId,
                    mimeType = item.mimeType,
                    desiredName = item.name
                ).getOrElse { err ->
                    _uiState.update {
                        it.copy(
                            activeTransfer = null,
                            activeError = StorageError.UnexpectedFault(err.localizedMessage ?: "Could not create file on phone.")
                        )
                    }
                    return@launch
                }

                val journalId = localRepo.beginTransferJournal(
                    TransferRecordEntity(
                        fileName = finalName,
                        tempArtifactName = null,
                        volumeId = volume.id,
                        volumeName = volume.displayName,
                        direction = TransferDirection.EXPORT_TO_PHONE.name,
                        totalBytes = item.sizeBytes,
                        transferredBytes = 0L,
                        averageSpeedBytesPerSec = 0L,
                        sourceSha256 = null,
                        destinationSha256 = null,
                        status = TransferStatus.IN_PROGRESS.name,
                        detailMessage = "Copying verified read-only copy to phone..."
                    )
                )

                _uiState.update {
                    it.copy(
                        activeTransfer = ActiveTransferState(
                            jobId = journalId,
                            fileName = finalName,
                            tempFileName = null,
                            volumeId = volume.id,
                            volumeName = volume.displayName,
                            direction = TransferDirection.EXPORT_TO_PHONE,
                            phase = TransferPhase.STREAMING,
                            bytesTransferred = 0L,
                            totalBytes = item.sizeBytes,
                            speedBytesPerSec = 0L,
                            currentFileIndex = idx + 1,
                            totalFilesInBatch = plan.size,
                            verifiedFilesInBatch = verifiedNames.toList(),
                            remainingQueuedFiles = remainingNames
                        )
                    )
                }

                val res = executeSingleExportReadOnly(volume = volume, item = item, destinationUri = destUri, resolver = resolver)
                res.fold(
                    onSuccess = { (srcHash, dstHash) ->
                        verifiedNames.add(finalName)
                        localRepo.completeTransferJournal(
                            id = journalId,
                            status = TransferStatus.VERIFIED.name,
                            transferredBytes = item.sizeBytes,
                            speedBytesPerSec = _uiState.value.activeTransfer?.speedBytesPerSec ?: 0L,
                            sourceSha256 = srcHash,
                            destinationSha256 = dstHash,
                            detailMessage = "Safe read-only copy verified on phone (SHA-256 match)."
                        )
                    },
                    onFailure = { err ->
                        val wasDisconnectAbort = usbSafetyManager.isIoPausedOrAborted()
                        localRepo.completeTransferJournal(
                            id = journalId,
                            status = if (wasDisconnectAbort) TransferStatus.INTERRUPTED.name else TransferStatus.FAILED.name,
                            transferredBytes = _uiState.value.activeTransfer?.bytesTransferred ?: 0L,
                            speedBytesPerSec = 0L,
                            sourceSha256 = null,
                            destinationSha256 = null,
                            detailMessage = err.localizedMessage ?: "Export failed."
                        )
                        if (wasDisconnectAbort) {
                            _uiState.update { it.copy(activeTransfer = null) }
                        } else {
                            _uiState.update {
                                it.copy(
                                    activeTransfer = null,
                                    activeError = StorageError.UnexpectedFault(err.localizedMessage ?: "Export interrupted.")
                                )
                            }
                        }
                        return@launch
                    }
                )
            }

            _uiState.update {
                it.copy(
                    activeTransfer = null,
                    snackbarMessage = "Saved ${verifiedNames.size} SHA-256 verified file(s) to phone (SSD untouched)."
                )
            }
        }
    }

    fun exportItemToPhone(item: StorageItem, destinationUri: Uri) {
        activeTransferJob?.cancel()
        closeActiveUsbProxy()
        usbSafetyManager.clearPauseUnmountGate()
        activeTransferJob = viewModelScope.launch(exceptionHandler) {
            val volume = _uiState.value.activeVolume ?: return@launch
            val resolver = getApplication<Application>().contentResolver
            val journalId = localRepo.beginTransferJournal(
                TransferRecordEntity(
                    fileName = item.name,
                    tempArtifactName = null,
                    volumeId = volume.id,
                    volumeName = volume.displayName,
                    direction = TransferDirection.EXPORT_TO_PHONE.name,
                    totalBytes = item.sizeBytes,
                    transferredBytes = 0L,
                    averageSpeedBytesPerSec = 0L,
                    sourceSha256 = null,
                    destinationSha256 = null,
                    status = TransferStatus.IN_PROGRESS.name,
                    detailMessage = "Copying verified read-only copy to phone..."
                )
            )

            _uiState.update {
                it.copy(
                    activeTab = DriveVaultTab.TRANSFERS,
                    previewPayload = null,
                    previewPdfBitmap = null,
                    previewImageBitmap = null,
                    previewStreamPfd = null,
                    activeTransfer = ActiveTransferState(
                        jobId = journalId,
                        fileName = item.name,
                        tempFileName = null,
                        volumeId = volume.id,
                        volumeName = volume.displayName,
                        direction = TransferDirection.EXPORT_TO_PHONE,
                        phase = TransferPhase.STREAMING,
                        bytesTransferred = 0L,
                        totalBytes = item.sizeBytes,
                        speedBytesPerSec = 0L,
                        currentFileIndex = 1,
                        totalFilesInBatch = 1
                    )
                )
            }

            val result = executeSingleExportReadOnly(volume = volume, item = item, destinationUri = destinationUri, resolver = resolver)

            result.fold(
                onSuccess = { (srcHash, dstHash) ->
                    localRepo.completeTransferJournal(
                        id = journalId,
                        status = TransferStatus.VERIFIED.name,
                        transferredBytes = item.sizeBytes,
                        speedBytesPerSec = _uiState.value.activeTransfer?.speedBytesPerSec ?: 0L,
                        sourceSha256 = srcHash,
                        destinationSha256 = dstHash,
                        detailMessage = "Safe read-only copy verified on phone (SHA-256 match)."
                    )
                    _uiState.update {
                        it.copy(
                            activeTransfer = null,
                            snackbarMessage = "Saved verified copy of \"${item.name}\" to phone."
                        )
                    }
                },
                onFailure = { err ->
                    val wasDisconnectAbort = usbSafetyManager.isIoPausedOrAborted()
                    localRepo.completeTransferJournal(
                        id = journalId,
                        status = if (wasDisconnectAbort) TransferStatus.INTERRUPTED.name else TransferStatus.FAILED.name,
                        transferredBytes = _uiState.value.activeTransfer?.bytesTransferred ?: 0L,
                        speedBytesPerSec = 0L,
                        sourceSha256 = null,
                        destinationSha256 = null,
                        detailMessage = err.localizedMessage ?: "Export failed."
                    )
                    if (wasDisconnectAbort) {
                        _uiState.update { it.copy(activeTransfer = null) }
                    } else {
                        _uiState.update {
                            it.copy(
                                activeTransfer = null,
                                activeError = StorageError.UnexpectedFault(err.localizedMessage ?: "Export interrupted.")
                            )
                        }
                    }
                }
            )
        }
    }

    private suspend fun executeSingleExportReadOnly(
        volume: DriveVolume,
        item: StorageItem,
        destinationUri: Uri,
        resolver: android.content.ContentResolver
    ): Result<Pair<String, String>> {
        return when (item.engine) {
            VolumeEngine.SAF -> safRepo.exportSafFileToDestination(
                sourceUri = Uri.parse(item.uriString),
                destinationUri = destinationUri,
                totalBytes = item.sizeBytes,
                isPausedProvider = { _uiState.value.activeTransfer?.isPaused == true },
                shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() },
                onPhaseChanged = { phase ->
                    _uiState.update { st ->
                        st.copy(activeTransfer = st.activeTransfer?.copy(phase = phase))
                    }
                },
                onProgress = { copied, speed ->
                    _uiState.update { st ->
                        st.copy(activeTransfer = st.activeTransfer?.copy(bytesTransferred = copied, speedBytesPerSec = speed))
                    }
                }
            )
            VolumeEngine.USB_RAW_READ_ONLY -> {
                val usbDev = volume.usbDeviceId?.let { usbEngine.findAndroidUsbDevice(it) }
                val hwDev = _uiState.value.usbDevices.firstOrNull { it.deviceId == volume.usbDeviceId }
                val part = hwDev?.partitions?.firstOrNull { it.index == volume.partitionIndex }
                val pfd = runCatching { resolver.openFileDescriptor(destinationUri, "w") }.getOrNull()
                if (usbDev != null && hwDev != null && part != null && pfd != null) {
                    val startNs = System.nanoTime()
                    val exportRes = pfd.use { descriptor ->
                        java.io.FileOutputStream(descriptor.fileDescriptor).use { stream ->
                            val onCopied: (Long) -> Unit = { copied ->
                                val elapsed = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                                val speed = (copied / elapsed).toLong()
                                _uiState.update { st ->
                                    st.copy(activeTransfer = st.activeTransfer?.copy(bytesTransferred = copied, speedBytesPerSec = speed))
                                }
                            }
                            val streamRes = when (part.filesystem) {
                                FilesystemType.APFS -> usbEngine.exportApfsFileReadOnly(
                                    device = usbDev,
                                    partition = part,
                                    item = item,
                                    logicalBlockSize = hwDev.logicalBlockSize,
                                    outputStream = stream,
                                    isPausedProvider = { _uiState.value.activeTransfer?.isPaused == true },
                                    shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() },
                                    onProgress = onCopied
                                )
                                FilesystemType.EXFAT -> usbEngine.exportExFatFileReadOnly(
                                    device = usbDev,
                                    partition = part,
                                    item = item,
                                    logicalBlockSize = hwDev.logicalBlockSize,
                                    outputStream = stream,
                                    isPausedProvider = { _uiState.value.activeTransfer?.isPaused == true },
                                    shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() },
                                    onProgress = onCopied
                                )
                                else -> usbEngine.exportHfsPlusFileReadOnly(
                                    device = usbDev,
                                    partition = part,
                                    item = item,
                                    logicalBlockSize = hwDev.logicalBlockSize,
                                    outputStream = stream,
                                    isPausedProvider = { _uiState.value.activeTransfer?.isPaused == true },
                                    shouldAbortIoProvider = { usbSafetyManager.isIoPausedOrAborted() },
                                    onProgress = onCopied
                                )
                            }
                            streamRes.also { res ->
                                if (res.isSuccess) {
                                    _uiState.update { st ->
                                        st.copy(activeTransfer = st.activeTransfer?.copy(phase = TransferPhase.FLUSHING))
                                    }
                                    runCatching { descriptor.fileDescriptor.sync() }
                                }
                            }
                        }
                    }
                    exportRes.fold(
                        onSuccess = { srcHash ->
                            _uiState.update { st ->
                                st.copy(activeTransfer = st.activeTransfer?.copy(phase = TransferPhase.VERIFYING_SHA256))
                            }
                            val dstHash = safRepo.computeSha256ForUri(destinationUri) {
                                usbSafetyManager.isIoPausedOrAborted()
                            }
                            if (dstHash != null && dstHash.equals(srcHash, ignoreCase = true)) {
                                Result.success(srcHash to dstHash)
                            } else {
                                runCatching { DocumentsContract.deleteDocument(resolver, destinationUri) }
                                Result.failure(IllegalStateException("SHA-256 verification failed on saved phone copy."))
                            }
                        },
                        onFailure = { err ->
                            runCatching { DocumentsContract.deleteDocument(resolver, destinationUri) }
                            Result.failure(err)
                        }
                    )
                } else {
                    pfd?.let { runCatching { it.close() } }
                    runCatching { DocumentsContract.deleteDocument(resolver, destinationUri) }
                    Result.failure(IllegalStateException("USB read-only stream unavailable."))
                }
            }
        }
    }

    fun safeEjectVolume(volume: DriveVolume) {
        if (_uiState.value.activeTransfer != null) {
            _uiState.update {
                it.copy(
                    activeError = StorageError.WriteProtected(
                        "Cannot Safe Eject while \"${it.activeTransfer?.fileName}\" is actively transferring. Wait for SHA-256 verification or cancel cleanly first."
                    )
                )
            }
            return
        }

        viewModelScope.launch(exceptionHandler) {
            closeActiveUsbProxy()
            safelyEjectedVolumeIds.add(volume.id)
            volumesWithRecentWrites.remove(volume.id)
            if (volume.engine == VolumeEngine.SAF) {
                localRepo.recordSafeEject(volume.treeUriString)
            } else if (volume.usbDeviceId != null) {
                usbSafetyManager.markDeviceSafelyEjected(volume.usbDeviceId)
                UsbStorageRegistry.ramKeyVault.lockDevice(volume.usbDeviceId)
                usbEngine.findAndroidUsbDevice(volume.usbDeviceId)?.let { usbEngine.sendSafeStopUnit(it) }
                UsbStorageRegistry.notifyDocumentsProviderChanged(getApplication())
            }
            localRepo.logSafetyIncident(
                SafetyIncidentEntity(
                    severity = com.example.domain.model.DisconnectSeverity.SAFE_CLEAN.name,
                    driveName = volume.displayName,
                    headline = "Safe Eject Completed",
                    summary = "All DriveVault buffers flushed cleanly. Ready to unmount in Android Storage Settings or unplug safely.",
                    interruptedFile = null,
                    orphanTempFile = null,
                    resolved = true
                )
            )
            _uiState.update { state ->
                val updatedList = state.mountedVolumes.map {
                    if (it.id == volume.id) it.copy(lastSafeEjectTimestamp = System.currentTimeMillis()) else it
                }
                state.copy(
                    mountedVolumes = updatedList,
                    apfsWriteUnlockedVolumeIds = state.apfsWriteUnlockedVolumeIds - volume.id,
                    snackbarMessage = "${volume.displayName} prepared for Safe Eject — ready to unplug cleanly."
                )
            }
        }
    }

    fun safeEjectUsbDevice(device: UsbHardwareDevice) {
        if (_uiState.value.activeTransfer != null) {
            _uiState.update {
                it.copy(
                    activeError = StorageError.WriteProtected(
                        "Transfer in progress — finish or cancel cleanly before ejecting ${device.productName}."
                    )
                )
            }
            return
        }
        viewModelScope.launch(exceptionHandler) {
            closeActiveUsbProxy()
            usbSafetyManager.markDeviceSafelyEjected(device.deviceId)
            UsbStorageRegistry.ramKeyVault.lockDevice(device.deviceId)
            usbEngine.findAndroidUsbDevice(device.deviceId)?.let { usbEngine.sendSafeStopUnit(it) }
            UsbStorageRegistry.notifyDocumentsProviderChanged(getApplication())
            _uiState.update { state ->
                val ejectedVolIds = state.mountedVolumes.filter { it.usbDeviceId == device.deviceId }.map { it.id }.toSet()
                state.copy(
                    usbDevices = state.usbDevices.map {
                        if (it.deviceId == device.deviceId) it.copy(isSafelyEjected = true) else it
                    },
                    apfsWriteUnlockedVolumeIds = state.apfsWriteUnlockedVolumeIds - ejectedVolIds,
                    snackbarMessage = "${device.productName} parked cleanly — RAM keys cleared, safe to unplug."
                )
            }
        }
    }

    fun cleanOrphansOnActiveVolume() {
        val volume = _uiState.value.activeVolume ?: return
        if (volume.engine != VolumeEngine.SAF) return
        val parentId = _uiState.value.breadcrumbs.lastOrNull()?.id
            ?: runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(volume.treeUriString)) }.getOrDefault("")

        viewModelScope.launch(exceptionHandler) {
            val removed = safRepo.cleanOrphanTempFiles(Uri.parse(volume.treeUriString), parentId)
            localRepo.setPendingOrphan(volume.treeUriString, null)
            _uiState.update {
                it.copy(snackbarMessage = "Cleaned $removed leftover .ssdvault.tmp orphan file(s) safely.")
            }
            loadCurrentDirectory()
        }
    }

    fun removePinnedSafVolume(volume: DriveVolume) {
        viewModelScope.launch(exceptionHandler) {
            localRepo.removePinnedVolume(volume.treeUriString)
            _uiState.update { state ->
                val nextList = state.mountedVolumes.filterNot { it.id == volume.id }
                state.copy(
                    mountedVolumes = nextList,
                    activeVolume = if (state.activeVolume?.id == volume.id) nextList.firstOrNull() else state.activeVolume,
                    snackbarMessage = "${volume.displayName} unpinned from DriveVault."
                )
            }
        }
    }

    // Settings mutations
    fun setWriteProtectOnMount(enabled: Boolean) = viewModelScope.launch { prefsRepo.setWriteProtectOnMount(enabled) }
    fun setVerifySha256(enabled: Boolean) = viewModelScope.launch { prefsRepo.setVerifySha256(enabled) }
    fun setAtomicTempStaging(enabled: Boolean) = viewModelScope.launch { prefsRepo.setAtomicTempStaging(enabled) }
    fun setKeepScreenAwake(enabled: Boolean) = viewModelScope.launch { prefsRepo.setKeepScreenAwake(enabled) }
    fun setBlockScreenshots(enabled: Boolean) = viewModelScope.launch { prefsRepo.setBlockScreenshots(enabled) }
    fun setConflictPolicy(policy: ConflictPolicy) = viewModelScope.launch { prefsRepo.setConflictPolicy(policy) }
    fun setThemeMode(mode: ThemeMode) = viewModelScope.launch { prefsRepo.setThemeMode(mode) }

    fun toggleMacGuideStep(stepNumber: Int) {
        viewModelScope.launch(exceptionHandler) {
            prefsRepo.toggleMacGuideStep(stepNumber)
        }
    }

    fun wipeLocalPrivacyData() {
        viewModelScope.launch(exceptionHandler) {
            localRepo.clearCompletedTransfers()
            localRepo.clearAllIncidents()
            localRepo.clearStagedTransfers()
            directoryCache.clear()
            usbEngine.clearCache()
            UsbStorageRegistry.wipeAllVolatileState(getApplication())
            val app = getApplication<Application>()
            if (app is com.example.DriveVaultApplication) {
                app.clearVolatileMediaAndCache()
            } else {
                runCatching { app.cacheDir.listFiles()?.forEach { it.deleteRecursively() } }
            }
            dismissPreview()
            _uiState.update {
                it.copy(
                    crashRecoveryRecords = emptyList(),
                    apfsWriteUnlockedVolumeIds = emptySet(),
                    globalWriteProtectEnabled = true,
                    snackbarMessage = "Local logs, FileVault RAM keys, and cache wiped. Your SSD files were not touched."
                )
            }
        }
    }

    fun showMessage(message: String) {
        _uiState.update { it.copy(snackbarMessage = message) }
    }

    fun clearTransferHistory() = viewModelScope.launch { localRepo.clearCompletedTransfers() }
    fun clearSafetyIncidents() = viewModelScope.launch { localRepo.clearAllIncidents() }
    fun dismissDisconnectReport() {
        usbSafetyManager.clearPauseUnmountGate()
        _uiState.update { it.copy(disconnectReport = null) }
    }
    fun dismissActiveError() = _uiState.update { it.copy(activeError = null) }
    fun dismissCrashRecovery() = _uiState.update { it.copy(crashRecoveryRecords = emptyList()) }
    fun dismissBatteryWarning() {
        pendingBatteryStagedIds = emptyList()
        _uiState.update { it.copy(pendingBatteryWarningUris = null) }
    }

    fun confirmBatteryWarningProceed() {
        val uris = _uiState.value.pendingBatteryWarningUris ?: return
        val stagedIds = pendingBatteryStagedIds
        pendingBatteryStagedIds = emptyList()
        _uiState.update { it.copy(pendingBatteryWarningUris = null) }
        uploadFilesToActiveVolume(uris = uris, bypassBatteryWarning = true, stagedIds = stagedIds)
    }

    fun dismissReadOnlyRedirect() = _uiState.update { it.copy(pendingReadOnlyRedirectUris = null) }
    fun stagePendingReadOnlyUris() {
        val uris = _uiState.value.pendingReadOnlyRedirectUris ?: return
        val fsLabel = _uiState.value.activeVolume?.filesystem?.displayName ?: "Read-Only Drive"
        stageFilesToOutbox(uris, "Protected from writing to $fsLabel")
    }

    fun requestExitGuard(show: Boolean) = _uiState.update { it.copy(showActiveTransferExitGuard = show) }
    fun clearSnackbar() = _uiState.update { it.copy(snackbarMessage = null) }

    private fun readBatteryPercent(): Int? {
        val intent = runCatching {
            getApplication<Application>().registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return null
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level >= 0 && scale > 0) (level * 100) / scale else null
    }

    private fun mergeSafVolumes(existing: List<DriveVolume>, incomingSaf: List<DriveVolume>): List<DriveVolume> {
        val byId = LinkedHashMap<String, DriveVolume>()
        existing.forEach { byId[it.id] = it }
        incomingSaf.forEach { byId[it.id] = it }
        return byId.values.toList()
    }

    private fun pickPrimaryBrowsableVolume(
        volumes: List<DriveVolume>,
        usbDevices: List<UsbHardwareDevice>
    ): DriveVolume? {
        if (volumes.isEmpty()) return null
        val partByKey = HashMap<Pair<Int, Int>, PartitionInfo>()
        usbDevices.forEach { dev ->
            dev.partitions.forEach { part -> partByKey[dev.deviceId to part.index] = part }
        }
        val systemRoles = setOf(0x0001, 0x0004, 0x0008, 0x0010, 0x00C0)
        return volumes.maxByOrNull { vol ->
            val part = if (vol.usbDeviceId != null && vol.partitionIndex != null) {
                partByKey[vol.usbDeviceId to vol.partitionIndex]
            } else null
            val nameLower = vol.displayName.lowercase()
            val isSystemHidden = (part != null && part.apfsVolumeRole in systemRoles) ||
                nameLower == "efi" ||
                nameLower == "preboot" ||
                nameLower == "recovery" ||
                nameLower == "vm" ||
                nameLower == "update"
            val roleScore = when {
                isSystemHidden -> 0L
                vol.engine == VolumeEngine.SAF -> 4_000_000_000_000L
                part?.apfsVolumeRole == 0x0040 -> 3_000_000_000_000L // APFS Data volume
                else -> 2_000_000_000_000L
            }
            roleScore + (vol.totalBytes ?: 0L).coerceAtMost(1_000_000_000_000L)
        }
    }

    private fun syncReadOnlyUsbVolumes(
        existing: List<DriveVolume>,
        usbDevices: List<UsbHardwareDevice>
    ): List<DriveVolume> {
        val safOnly = existing.filter { it.engine == VolumeEngine.SAF }
        val usbReadOnly = usbDevices.flatMap { dev ->
            dev.partitions.filter { it.canBrowseReadOnly }.map { part ->
                val uriPrefix = when (part.filesystem) {
                    FilesystemType.APFS -> "usb-apfs"
                    FilesystemType.EXFAT -> "usb-exfat"
                    else -> "usb-hfs"
                }
                val apfsFree = (part.apfsWriteEligibility as? ApfsWriteEligibility.Eligible)?.freeBytes
                DriveVolume(
                    id = "usb_${dev.deviceId}_p${part.index}",
                    displayName = part.name,
                    treeUriString = "$uriPrefix://${dev.deviceId}/${part.index}",
                    engine = VolumeEngine.USB_RAW_READ_ONLY,
                    filesystem = part.filesystem,
                    isWritable = false,
                    totalBytes = part.sizeBytes,
                    freeBytes = apfsFree,
                    usbDeviceId = dev.deviceId,
                    partitionIndex = part.index,
                    apfsCheckpointXid = part.apfsCheckpointXid,
                    apfsFletcher64Verified = part.apfsFletcher64Verified,
                    apfsWriteEligibility = part.apfsWriteEligibility,
                    isFileVaultUnlocked = part.isFileVaultUnlocked
                )
            }
        }
        return safOnly + usbReadOnly
    }

    private fun buildDirectoryStatsSummary(items: List<StorageItem>): String {
        if (items.isEmpty()) return "Empty folder"
        val folders = items.count { it.isDirectory }
        val files = items.size - folders
        val totalBytes = items.filterNot { it.isDirectory }.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        val parts = buildList {
            if (folders > 0) add(if (folders == 1) "1 folder" else "$folders folders")
            if (files > 0) add(if (files == 1) "1 file" else "$files files")
            if (totalBytes > 0L) add(formatByteSize(totalBytes))
        }
        return parts.joinToString(" · ")
    }

    private fun buildTreeRows(
        volumeId: String,
        rootItems: List<StorageItem>,
        expandedIds: Set<String>,
        loadingIds: Set<String>,
        query: String,
        category: FileCategory,
        sort: SortOption
    ): List<ExplorerTreeRow> {
        val result = ArrayList<ExplorerTreeRow>(rootItems.size * 2)
        val visited = HashSet<String>()

        fun appendLevel(items: List<StorageItem>, depth: Int) {
            val ordered = applyFiltersAndSort(items, query, category, sort)
            for (item in ordered) {
                if (item.isDirectory && !visited.add(item.id)) continue
                val expanded = item.isDirectory && item.id in expandedIds
                val loading = item.isDirectory && item.id in loadingIds
                val cachedChildren = if (item.isDirectory) {
                    directoryCache[dirCacheKey(volumeId, item.id)]?.filterNot { it.isTempOrphan }
                } else null
                result.add(
                    ExplorerTreeRow(
                        item = item,
                        depth = depth,
                        isExpanded = expanded,
                        isLoadingChildren = loading,
                        childCount = cachedChildren?.size
                    )
                )
                if (expanded && depth < 6 && cachedChildren != null) {
                    appendLevel(cachedChildren, depth + 1)
                }
            }
        }

        appendLevel(rootItems, depth = 0)
        return result
    }

    private fun applyFiltersAndSort(
        items: List<StorageItem>,
        query: String,
        category: FileCategory,
        sort: SortOption
    ): List<StorageItem> {
        val q = query.trim().lowercase()
        val filtered = items.filter { item ->
            val matchesQuery = q.isEmpty() || item.name.lowercase().contains(q)
            val matchesCategory = category == FileCategory.ALL || item.isDirectory || item.category == category
            matchesQuery && matchesCategory
        }
        val comparator: Comparator<StorageItem> = when (sort) {
            SortOption.NAME_ASC -> compareByDescending<StorageItem> { it.isDirectory }.thenBy { it.name.lowercase() }
            SortOption.DATE_DESC -> compareByDescending<StorageItem> { it.isDirectory }.thenByDescending { it.lastModifiedMillis }
            SortOption.SIZE_DESC -> compareByDescending<StorageItem> { it.isDirectory }.thenByDescending { it.sizeBytes }
            SortOption.TYPE_ASC -> compareByDescending<StorageItem> { it.isDirectory }.thenBy { it.extension }.thenBy { it.name.lowercase() }
        }
        return filtered.sortedWith(comparator)
    }
}
