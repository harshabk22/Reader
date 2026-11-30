package com.example.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.data.usb.UsbAttachmentState
import com.example.data.usb.UsbSafetySnapshot
import com.example.domain.model.ApfsWriteEligibility
import com.example.domain.model.StorageItem
import com.example.domain.model.SystemStorageVolumeInfo
import com.example.domain.model.UsbHardwareDevice
import com.example.ui.components.ActiveTransferExitDialog
import com.example.ui.components.ApfsCowPreFlightDialog
import com.example.ui.components.DisconnectSafetyReportDialog
import com.example.ui.components.FileVaultUnlockDialog
import com.example.ui.components.LowBatteryConfirmDialog
import com.example.ui.components.ReadOnlyRedirectDialog
import com.example.ui.components.StorageErrorDialog
import com.example.ui.screens.DrivesScreen
import com.example.ui.screens.ExploreScreen
import com.example.ui.screens.SafetyScreen
import com.example.ui.screens.TransfersScreen
import com.example.ui.theme.LocalSafetyColors
import com.example.ui.theme.MonoTelemetryStyle
import com.example.viewmodel.DriveVaultTab
import com.example.viewmodel.DriveVaultUiState
import com.example.viewmodel.DriveVaultViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DriveVaultApp(
    uiState: DriveVaultUiState,
    viewModel: DriveVaultViewModel,
    onMountSafVolumeClick: () -> Unit,
    onOpenSystemVolume: (SystemStorageVolumeInfo) -> Unit,
    onRequestUsbPermission: (UsbHardwareDevice) -> Unit,
    onPickPhotosForUpload: () -> Unit,
    onPickDocumentsForUpload: () -> Unit,
    onStageFilesPicker: () -> Unit,
    onExportItemToPhone: (StorageItem) -> Unit,
    onExportSelectedToPhone: () -> Unit,
    onOpenWithExternalApp: (StorageItem) -> Unit,
    onOpenAndroidStorageSettings: () -> Unit
) {
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(uiState.snackbarMessage) {
        val msg = uiState.snackbarMessage
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearSnackbar()
        }
    }

    // Intercept Back press cleanly for active transfers, multi-select mode, nested Explorer folders, and non-home tabs
    BackHandler(
        enabled = uiState.activeTransfer != null ||
            uiState.isSelectionMode ||
            (uiState.activeTab == DriveVaultTab.EXPLORE && uiState.breadcrumbs.size > 1) ||
            uiState.activeTab != DriveVaultTab.DRIVES
    ) {
        when {
            uiState.activeTransfer != null -> viewModel.requestExitGuard(true)
            uiState.isSelectionMode -> viewModel.clearSelection()
            uiState.activeTab == DriveVaultTab.EXPLORE && viewModel.navigateUpDirectory() -> Unit
            uiState.activeTab != DriveVaultTab.DRIVES -> viewModel.selectTab(DriveVaultTab.DRIVES)
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 600.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = when (uiState.activeTab) {
                                DriveVaultTab.DRIVES -> "DriveVault"
                                DriveVaultTab.EXPLORE -> uiState.activeVolume?.displayName ?: "Explore"
                                DriveVaultTab.TRANSFERS -> "Transfers"
                                DriveVaultTab.SAFETY -> "Safety"
                            },
                            style = MaterialTheme.typography.titleLarge
                        )
                    },
                    actions = {
                        UsbBusStatusPill(
                            snapshot = uiState.usbSafetySnapshot,
                            onClick = {
                                if (uiState.usbSafetySnapshot.isIoPaused) {
                                    viewModel.acknowledgeUsbPauseGate()
                                } else {
                                    viewModel.selectTab(DriveVaultTab.SAFETY)
                                }
                            },
                            modifier = Modifier.padding(end = 12.dp)
                        )
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.background
                    )
                )
            },
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!useNavigationRail) {
                    NavigationBar(windowInsets = WindowInsets.navigationBars) {
                        DriveVaultTab.entries.forEach { tab ->
                            val selected = uiState.activeTab == tab
                            val badgeCount = badgeCountForTab(tab, uiState)
                            NavigationBarItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(tab) },
                                icon = {
                                    TabIconWithBadge(
                                        icon = tabIcon(tab, selected),
                                        label = tab.title,
                                        badgeCount = badgeCount
                                    )
                                },
                                label = { Text(tab.title) },
                                modifier = Modifier.testTag("nav_tab_${tab.name.lowercase()}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useNavigationRail) {
                    NavigationRail {
                        DriveVaultTab.entries.forEach { tab ->
                            val selected = uiState.activeTab == tab
                            val badgeCount = badgeCountForTab(tab, uiState)
                            NavigationRailItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(tab) },
                                icon = {
                                    TabIconWithBadge(
                                        icon = tabIcon(tab, selected),
                                        label = tab.title,
                                        badgeCount = badgeCount
                                    )
                                },
                                label = { Text(tab.title) },
                                modifier = Modifier.testTag("rail_tab_${tab.name.lowercase()}")
                            )
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f)) {
                    when (uiState.activeTab) {
                        DriveVaultTab.DRIVES -> DrivesScreen(
                            uiState = uiState,
                            onMountSafVolumeClick = onMountSafVolumeClick,
                            onOpenSystemVolume = onOpenSystemVolume,
                            onScanUsbClick = { viewModel.refreshUsbHardware() },
                            onRequestUsbPermission = onRequestUsbPermission,
                            onOpenVolume = { viewModel.openVolumeRoot(it, switchTab = true) },
                            onOpenReadOnlyPartition = { dev, part -> viewModel.openReadOnlyPartition(dev, part) },
                            onUnlockFileVault = { dev, part -> viewModel.openFileVaultUnlock(dev, part) },
                            onLockFileVault = { dev, part -> viewModel.lockFileVaultVolume(dev, part) },
                            onSafeEjectVolume = { viewModel.safeEjectVolume(it) },
                            onSafeEjectUsb = { viewModel.safeEjectUsbDevice(it) },
                            onRemovePinnedVolume = { viewModel.removePinnedSafVolume(it) },
                            onToggleWriteProtect = { viewModel.toggleGlobalWriteProtect(it) },
                            onDismissCrashRecovery = { viewModel.dismissCrashRecovery() },
                            onAcknowledgePauseGate = { viewModel.acknowledgeUsbPauseGate() },
                            onOpenTransfersTab = { viewModel.selectTab(DriveVaultTab.TRANSFERS) },
                            onOpenSafetyTab = { viewModel.selectTab(DriveVaultTab.SAFETY) }
                        )

                        DriveVaultTab.EXPLORE -> ExploreScreen(
                            uiState = uiState,
                            onMountSafVolumeClick = onMountSafVolumeClick,
                            onOpenSystemVolume = onOpenSystemVolume,
                            onScanUsbClick = { viewModel.refreshUsbHardware(autoOpenIfNone = true) },
                            onRequestUsbPermission = onRequestUsbPermission,
                            onOpenVolume = { viewModel.openVolumeRoot(it, switchTab = true) },
                            onOpenReadOnlyPartition = { dev, part -> viewModel.openReadOnlyPartition(dev, part) },
                            onUnlockFileVault = { dev, part -> viewModel.openFileVaultUnlock(dev, part) },
                            onToggleWriteProtect = { viewModel.toggleGlobalWriteProtect(it) },
                            onCleanOrphans = { viewModel.cleanOrphansOnActiveVolume() },
                            onNavigateUp = { viewModel.navigateUpDirectory() },
                            onBreadcrumbClick = { viewModel.navigateToBreadcrumb(it) },
                            onSearchChanged = { viewModel.updateSearchQuery(it) },
                            onCategorySelected = { viewModel.selectCategory(it) },
                            onSortSelected = { viewModel.selectSortOption(it) },
                            onSelectViewMode = { viewModel.setExplorerViewMode(it) },
                            onToggleFolderExpanded = { viewModel.toggleFolderExpanded(it) },
                            onRefreshDir = { viewModel.loadCurrentDirectory(forceRefresh = true) },
                            onItemClick = { viewModel.openFilePreview(it) },
                            onCreateFolder = { viewModel.createNewFolder(it) },
                            onPickPhotosUpload = onPickPhotosForUpload,
                            onPickDocumentsUpload = onPickDocumentsForUpload,
                            onDismissPreview = { viewModel.dismissPreview() },
                            onLoadPdfPage = { viewModel.loadPdfPage(it) },
                            onComputePreviewSha256 = { viewModel.computePreviewSha256() },
                            onExportItemToPhone = onExportItemToPhone,
                            onExportSelectedToPhone = onExportSelectedToPhone,
                            onToggleItemSelection = { viewModel.toggleItemSelection(it) },
                            onSelectAllVisible = { viewModel.selectAllVisibleItems() },
                            onClearSelection = { viewModel.clearSelection() },
                            onOpenWithExternalApp = onOpenWithExternalApp
                        )

                        DriveVaultTab.TRANSFERS -> TransfersScreen(
                            uiState = uiState,
                            onTogglePause = { viewModel.togglePauseActiveTransfer() },
                            onCancelTransfer = { viewModel.cancelActiveTransfer() },
                            onStageFilesClick = onStageFilesPicker,
                            onFlushOutboxClick = { viewModel.flushOutboxToActiveVolume() },
                            onRemoveStagedItem = { viewModel.removeStagedItem(it) },
                            onClearHistory = { viewModel.clearTransferHistory() }
                        )

                        DriveVaultTab.SAFETY -> SafetyScreen(
                            uiState = uiState,
                            onSafeEjectActiveVolume = {
                                uiState.activeVolume?.let { viewModel.safeEjectVolume(it) }
                            },
                            onOpenAndroidStorageSettings = onOpenAndroidStorageSettings,
                            onToggleMacGuideStep = { viewModel.toggleMacGuideStep(it) },
                            onClearIncidents = { viewModel.clearSafetyIncidents() },
                            onSetWriteProtectOnMount = { viewModel.setWriteProtectOnMount(it) },
                            onSetVerifySha256 = { viewModel.setVerifySha256(it) },
                            onSetAtomicStaging = { viewModel.setAtomicTempStaging(it) },
                            onSetKeepScreenAwake = { viewModel.setKeepScreenAwake(it) },
                            onSetBlockScreenshots = { viewModel.setBlockScreenshots(it) },
                            onWipeLocalPrivacyData = { viewModel.wipeLocalPrivacyData() },
                            onSetConflictPolicy = { viewModel.setConflictPolicy(it) },
                            onSetThemeMode = { viewModel.setThemeMode(it) }
                        )
                    }
                }
            }
        }
    }

    // Global Real-Time Hot-Unplug Safety Verdict Overlay
    uiState.disconnectReport?.let { report ->
        DisconnectSafetyReportDialog(
            report = report,
            onDismiss = { viewModel.dismissDisconnectReport() },
            onOpenTransfers = { viewModel.selectTab(DriveVaultTab.TRANSFERS) }
        )
    }

    // Typed Storage Error Recovery Dialog
    uiState.activeError?.let { error ->
        StorageErrorDialog(
            error = error,
            onDismiss = { viewModel.dismissActiveError() }
        )
    }

    // Read-Only Shield -> Outbox Redirect Dialog
    uiState.pendingReadOnlyRedirectUris?.let { uris ->
        ReadOnlyRedirectDialog(
            fileCount = uris.size,
            filesystemLabel = uiState.activeVolume?.filesystem?.displayName ?: "Read-Only",
            onStageToOutbox = { viewModel.stagePendingReadOnlyUris() },
            onOpenMacGuide = {
                viewModel.dismissReadOnlyRedirect()
                viewModel.selectTab(DriveVaultTab.SAFETY)
            },
            onDismiss = { viewModel.dismissReadOnlyRedirect() }
        )
    }

    // Low Battery Pre-Flight Confirmation
    if (uiState.pendingBatteryWarningUris != null) {
        LowBatteryConfirmDialog(
            onProceedAnyway = { viewModel.confirmBatteryWarningProceed() },
            onDismiss = { viewModel.dismissBatteryWarning() }
        )
    }

    // Active Transfer Back/Exit Guard
    if (uiState.showActiveTransferExitGuard && uiState.activeTransfer != null) {
        ActiveTransferExitDialog(
            fileName = uiState.activeTransfer.fileName,
            onContinueTransfer = { viewModel.requestExitGuard(false) },
            onCancelAndExit = {
                viewModel.requestExitGuard(false)
                viewModel.cancelActiveTransfer()
            }
        )
    }

    // RAM-Only FileVault Password Unlock Dialog
    uiState.pendingFileVaultTarget?.let { (_, part) ->
        FileVaultUnlockDialog(
            volumeName = part.name,
            isUnlocking = uiState.isUnlockingFileVault,
            errorMessage = uiState.fileVaultError,
            onUnlock = { chars -> viewModel.submitFileVaultPassword(chars) },
            onDismiss = { viewModel.dismissFileVaultUnlock() }
        )
    }

    // Guarded APFS CoW Pre-Flight Confirmation Dialog
    uiState.pendingApfsWriteConfirmVolume?.let { vol ->
        val elig = vol.apfsWriteEligibility as? ApfsWriteEligibility.Eligible
        if (elig != null) {
            ApfsCowPreFlightDialog(
                volume = vol,
                eligibility = elig,
                onConfirm = { viewModel.confirmApfsWriteUnlock() },
                onDismiss = { viewModel.dismissApfsWriteUnlock() }
            )
        }
    }
}

private data class UsbPillStyle(
    val dot: androidx.compose.ui.graphics.Color,
    val bg: androidx.compose.ui.graphics.Color,
    val fg: androidx.compose.ui.graphics.Color,
    val label: String
)

@Composable
private fun UsbBusStatusPill(
    snapshot: UsbSafetySnapshot,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val safety = LocalSafetyColors.current
    val style = when (snapshot.attachmentState) {
        UsbAttachmentState.IDLE_NO_DEVICE -> UsbPillStyle(
            dot = MaterialTheme.colorScheme.onSurfaceVariant,
            bg = MaterialTheme.colorScheme.surfaceVariant,
            fg = MaterialTheme.colorScheme.onSurfaceVariant,
            label = "No SSD"
        )
        UsbAttachmentState.ATTACHED_LOCKED -> UsbPillStyle(
            dot = safety.shield,
            bg = safety.shieldContainer,
            fg = safety.onShieldContainer,
            label = "Locked"
        )
        UsbAttachmentState.CONNECTED_READY -> UsbPillStyle(
            dot = safety.safe,
            bg = safety.safeContainer,
            fg = safety.onSafeContainer,
            label = "Protected"
        )
        UsbAttachmentState.SAFELY_EJECTED -> UsbPillStyle(
            dot = safety.safe,
            bg = safety.safeContainer,
            fg = safety.onSafeContainer,
            label = "Safe to Unplug"
        )
        UsbAttachmentState.UNEXPECTED_DISCONNECT_PAUSED -> UsbPillStyle(
            dot = safety.alert,
            bg = safety.alertContainer,
            fg = safety.onAlertContainer,
            label = "Paused"
        )
    }

    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clickable(onClick = onClick)
            .testTag("usb_bus_status_pill"),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = style.bg,
            border = BorderStroke(1.dp, style.dot.copy(alpha = 0.35f))
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(style.dot)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = style.label,
                    style = MonoTelemetryStyle,
                    color = style.fg
                )
            }
        }
    }
}

@Composable
private fun TabIconWithBadge(
    icon: ImageVector,
    label: String,
    badgeCount: Int
) {
    if (badgeCount > 0) {
        BadgedBox(
            badge = { Badge { Text(badgeCount.coerceAtMost(99).toString()) } }
        ) {
            Icon(imageVector = icon, contentDescription = label, modifier = Modifier.size(22.dp))
        }
    } else {
        Icon(imageVector = icon, contentDescription = label, modifier = Modifier.size(22.dp))
    }
}

private fun badgeCountForTab(tab: DriveVaultTab, state: DriveVaultUiState): Int = when (tab) {
    DriveVaultTab.TRANSFERS -> state.stagedOutbox.size + if (state.activeTransfer != null) 1 else 0
    DriveVaultTab.DRIVES -> state.usbDevices.count { it.isMassStorage }
    else -> 0
}

private fun tabIcon(tab: DriveVaultTab, selected: Boolean): ImageVector = when (tab) {
    DriveVaultTab.DRIVES -> if (selected) Icons.Filled.Storage else Icons.Outlined.Storage
    DriveVaultTab.EXPLORE -> if (selected) Icons.Filled.Folder else Icons.Outlined.Folder
    DriveVaultTab.TRANSFERS -> if (selected) Icons.Filled.SwapVert else Icons.Outlined.SwapVert
    DriveVaultTab.SAFETY -> if (selected) Icons.Filled.Shield else Icons.Outlined.Shield
}
