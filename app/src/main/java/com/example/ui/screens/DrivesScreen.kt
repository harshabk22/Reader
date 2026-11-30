package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Eject
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.usb.UsbAttachmentState
import com.example.domain.model.ApfsWriteEligibility
import com.example.domain.model.DriveVolume
import com.example.domain.model.FilesystemType
import com.example.domain.model.PartitionInfo
import com.example.domain.model.SystemStorageVolumeInfo
import com.example.domain.model.UsbHardwareDevice
import com.example.domain.model.VolumeEngine
import com.example.domain.model.formatByteSize
import com.example.ui.components.CrashRecoveryBanner
import com.example.ui.theme.LocalSafetyColors
import com.example.ui.theme.MonoTelemetryStyle
import com.example.viewmodel.DriveVaultUiState

@Composable
fun DrivesScreen(
    uiState: DriveVaultUiState,
    onMountSafVolumeClick: () -> Unit,
    onOpenSystemVolume: (SystemStorageVolumeInfo) -> Unit,
    onScanUsbClick: () -> Unit,
    onRequestUsbPermission: (UsbHardwareDevice) -> Unit,
    onOpenVolume: (DriveVolume) -> Unit,
    onOpenReadOnlyPartition: (UsbHardwareDevice, PartitionInfo) -> Unit,
    onUnlockFileVault: (UsbHardwareDevice, PartitionInfo) -> Unit,
    onLockFileVault: (UsbHardwareDevice, PartitionInfo) -> Unit,
    onSafeEjectVolume: (DriveVolume) -> Unit,
    onSafeEjectUsb: (UsbHardwareDevice) -> Unit,
    onRemovePinnedVolume: (DriveVolume) -> Unit,
    onToggleWriteProtect: (Boolean) -> Unit,
    onDismissCrashRecovery: () -> Unit,
    onAcknowledgePauseGate: () -> Unit,
    onOpenTransfersTab: () -> Unit,
    onOpenSafetyTab: () -> Unit
) {
    val safety = LocalSafetyColors.current
    val hasAnyDrive = uiState.usbDevices.isNotEmpty() ||
        uiState.mountedVolumes.isNotEmpty() ||
        uiState.systemRemovableVolumes.isNotEmpty()

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Immediate Pause/Unmount Banner (only visible when triggered)
            if (uiState.usbSafetySnapshot.isIoPaused) {
                item(key = "usb_pause_gate_banner") {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("usb_pause_unmount_banner"),
                        shape = RoundedCornerShape(16.dp),
                        color = safety.alertContainer,
                        border = BorderStroke(1.dp, safety.alert.copy(alpha = 0.5f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.PauseCircle,
                                contentDescription = "Transfers paused",
                                tint = safety.alert,
                                modifier = Modifier.size(24.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Transfers Paused Safely",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = safety.onAlertContainer
                                )
                                Text(
                                    text = uiState.usbSafetySnapshot.activePauseReason
                                        ?: "Drive disconnected unexpectedly. All transfers stopped.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = safety.onAlertContainer.copy(alpha = 0.9f)
                                )
                            }
                            TextButton(
                                onClick = onAcknowledgePauseGate,
                                modifier = Modifier.testTag("reset_usb_pause_btn")
                            ) {
                                Text("Reset", color = safety.alert)
                            }
                        }
                    }
                }
            }

            if (uiState.crashRecoveryRecords.isNotEmpty()) {
                item(key = "crash_recovery") {
                    CrashRecoveryBanner(
                        records = uiState.crashRecoveryRecords,
                        onDismiss = onDismissCrashRecovery,
                        onOpenTransfers = onOpenTransfersTab
                    )
                }
            }

            // 1. Primary Hero Card (Hick's Law: 1 dominant action, 1 subtle secondary)
            item(key = "hero_bay") {
                HardwareHeroBayCard(
                    attachmentState = uiState.usbSafetySnapshot.attachmentState,
                    isScanningUsb = uiState.isScanningUsb,
                    onMountSafClick = onMountSafVolumeClick,
                    onScanUsbClick = onScanUsbClick
                )
            }

            // 2. Single-Row Read-Only Lock Strip (clear & effortless)
            item(key = "write_protect_master") {
                val isLocked = uiState.globalWriteProtectEnabled
                val accent = if (isLocked) safety.shield else safety.safe
                val container = if (isLocked) safety.shieldContainer else safety.safeContainer

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("master_write_protect_card"),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.35f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(container),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (isLocked) Icons.Filled.Lock else Icons.Filled.LockOpen,
                                contentDescription = stringResource(R.string.cd_write_protect_shield),
                                tint = accent,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isLocked) "Read-Only Lock On" else "Uploads Enabled",
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = if (isLocked) {
                                    "Safe browsing — blocks all writes."
                                } else {
                                    "exFAT/FAT32 writable. Eligible APFS uses opt-in CoW."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = isLocked,
                            onCheckedChange = onToggleWriteProtect,
                            modifier = Modifier.testTag("master_write_protect_switch")
                        )
                    }
                }
            }

            // 3. Unified Drives Area — Zero Duplicate Empty Boxes!
            if (!hasAnyDrive) {
                item(key = "unified_quick_start") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = "Quick Start",
                                style = MaterialTheme.typography.titleMedium
                            )
                            QuickStepRow(number = "1", text = "Plug your SSD into your phone with USB-C.")
                            QuickStepRow(number = "2", text = "Tap Open Drive above to browse or upload safely.")
                            QuickStepRow(number = "3", text = "Tap Safe Eject before unplugging to protect your files.")

                            FilledTonalButton(
                                onClick = onOpenSafetyTab,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("empty_mac_guide_button"),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Filled.Shield, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Using a Mac SSD? Read the Safe Guide")
                            }
                        }
                    }
                }
            } else {
                if (uiState.mountedVolumes.isNotEmpty()) {
                    item(key = "volumes_header") {
                        SectionHeading(
                            title = "Ready to Browse",
                            trailing = "${uiState.mountedVolumes.size} drive(s)"
                        )
                    }
                    items(uiState.mountedVolumes, key = { it.id }) { volume ->
                        MountedVolumeCard(
                            volume = volume,
                            isActive = uiState.activeVolume?.id == volume.id,
                            onOpen = { onOpenVolume(volume) },
                            onSafeEject = { onSafeEjectVolume(volume) },
                            onRemove = { onRemovePinnedVolume(volume) }
                        )
                    }
                }

                if (uiState.systemRemovableVolumes.isNotEmpty()) {
                    item(key = "sys_removable_header") {
                        SectionHeading(
                            title = "Detected USB-C Storage",
                            trailing = "${uiState.systemRemovableVolumes.size} volume(s)"
                        )
                    }
                    items(uiState.systemRemovableVolumes, key = { "sys_${it.id}" }) { sysVol ->
                        SystemRemovableVolumeCard(
                            volume = sysVol,
                            onOpenRoot = { onOpenSystemVolume(sysVol) }
                        )
                    }
                }

                if (uiState.usbDevices.isNotEmpty()) {
                    item(key = "usb_header") {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "USB-C Hardware (Direct Mac Bridge)",
                                    style = MaterialTheme.typography.titleLarge
                                )
                                if (uiState.isScanningUsb) {
                                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                }
                            }
                            if (uiState.hasMacBridgeVolumes) {
                                Surface(
                                    color = safety.safeContainer,
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier.testTag("android_files_bridge_pill")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.Verified,
                                            contentDescription = null,
                                            tint = safety.safe,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = "Visible in Android Files, VLC & Gmail (Read-Only)",
                                            style = MonoTelemetryStyle,
                                            color = safety.onSafeContainer
                                        )
                                    }
                                }
                            }
                        }
                    }
                    items(uiState.usbDevices, key = { "usb_${it.deviceId}" }) { device ->
                        UsbHardwareCard(
                            device = device,
                            onGrantPermission = { onRequestUsbPermission(device) },
                            onRetryScan = onScanUsbClick,
                            onMountWritableSaf = onMountSafVolumeClick,
                            onOpenReadOnlyPartition = { part -> onOpenReadOnlyPartition(device, part) },
                            onUnlockFileVault = { part -> onUnlockFileVault(device, part) },
                            onLockFileVault = { part -> onLockFileVault(device, part) },
                            onSafeEject = { onSafeEjectUsb(device) },
                            onOpenMacGuide = onOpenSafetyTab
                        )
                    }
                }
            }

            item { Spacer(modifier = Modifier.height(20.dp)) }
        }
    }
}

@Composable
private fun QuickStepRow(number: String, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = number,
                style = MonoTelemetryStyle,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun SectionHeading(title: String, trailing: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = title, style = MaterialTheme.typography.titleLarge)
        Text(
            text = trailing,
            style = MonoTelemetryStyle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun HardwareHeroBayCard(
    attachmentState: UsbAttachmentState,
    isScanningUsb: Boolean,
    onMountSafClick: () -> Unit,
    onScanUsbClick: () -> Unit
) {
    val safety = LocalSafetyColors.current
    val (pillText, dotColor) = when (attachmentState) {
        UsbAttachmentState.IDLE_NO_DEVICE -> "READY · 100% LOCAL" to safety.safe
        UsbAttachmentState.ATTACHED_LOCKED -> "SSD DETECTED" to safety.shield
        UsbAttachmentState.CONNECTED_READY -> "SSD PROTECTED" to safety.safe
        UsbAttachmentState.SAFELY_EJECTED -> "SAFE TO UNPLUG" to safety.safe
        UsbAttachmentState.UNEXPECTED_DISCONNECT_PAUSED -> "PAUSED" to safety.alert
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("hero_ssd_bay_card"),
        shape = RoundedCornerShape(22.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(204.dp)
        ) {
            Image(
                painter = painterResource(id = R.drawable.img_ssd_hero_bay_1795860871176),
                contentDescription = stringResource(R.string.cd_ssd_hero),
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(
                                Color(0xF00E1116),
                                Color(0xCC0E1116),
                                Color(0x450E1116)
                            )
                        )
                    )
            )
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(20.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Surface(
                    color = dotColor.copy(alpha = 0.22f),
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(1.dp, dotColor.copy(alpha = 0.55f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = pillText,
                            style = MonoTelemetryStyle,
                            color = Color.White
                        )
                    }
                }

                Column {
                    Text(
                        text = "Your External SSD",
                        style = MaterialTheme.typography.headlineMedium,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Read Mac APFS/HFS+ drives. Upload safely to exFAT or eligible APFS.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFE5E7EB),
                        maxLines = 2
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onMountSafClick,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("hero_mount_volume_button")
                    ) {
                        Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Open Drive")
                    }
                    OutlinedButton(
                        onClick = onScanUsbClick,
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("hero_scan_usb_button")
                    ) {
                        Icon(
                            Icons.Filled.Refresh,
                            contentDescription = stringResource(R.string.cd_refresh_hardware),
                            tint = Color.White,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isScanningUsb) "Scanning..." else "Scan USB",
                            color = Color.White
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SystemRemovableVolumeCard(
    volume: SystemStorageVolumeInfo,
    onOpenRoot: () -> Unit
) {
    val safety = LocalSafetyColors.current
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("sys_removable_card_${volume.id.hashCode()}"),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, safety.safe.copy(alpha = 0.4f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(safety.safeContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.Storage,
                    contentDescription = "Detected USB storage",
                    tint = safety.safe,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = volume.description,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (volume.isMounted) {
                        "Ready · Tap to grant root folder access"
                    } else {
                        "Status: ${volume.state}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Button(
                onClick = onOpenRoot,
                enabled = volume.isMounted,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .height(48.dp)
                    .testTag("open_sys_volume_btn")
            ) {
                Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Open Root")
            }
        }
    }
}

@Composable
private fun UsbHardwareCard(
    device: UsbHardwareDevice,
    onGrantPermission: () -> Unit,
    onRetryScan: () -> Unit,
    onMountWritableSaf: () -> Unit,
    onOpenReadOnlyPartition: (PartitionInfo) -> Unit,
    onUnlockFileVault: (PartitionInfo) -> Unit,
    onLockFileVault: (PartitionInfo) -> Unit,
    onSafeEject: () -> Unit,
    onOpenMacGuide: () -> Unit
) {
    val safety = LocalSafetyColors.current
    var showHardwareDetails by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("usb_device_card_${device.deviceId}"),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(safety.telemetryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Memory,
                        contentDescription = "USB SSD",
                        tint = safety.telemetry,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = device.scsiProduct?.takeIf { it.isNotBlank() } ?: device.productName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (device.totalCapacityBytes > 0) {
                            "${formatByteSize(device.totalCapacityBytes)} · ${device.partitions.size} partition(s)"
                        } else {
                            device.manufacturerName
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = { showHardwareDetails = !showHardwareDetails }) {
                    Icon(
                        imageVector = if (showHardwareDetails) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = "Hardware details"
                    )
                }
            }

            AnimatedVisibility(visible = showHardwareDetails) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(text = "${device.vidPidLabel} · ${device.usbVersionLabel}", style = MonoTelemetryStyle)
                        Text(
                            text = "Power: ${if (device.maxPowerMa > 0) "${device.maxPowerMa} mA" else "Standard"} · ${device.partitionScheme}",
                            style = MonoTelemetryStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (device.isHighPowerDraw) {
                Surface(color = safety.shieldContainer, shape = RoundedCornerShape(12.dp)) {
                    Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Bolt, contentDescription = null, tint = safety.shield, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "High power (${device.maxPowerMa} mA). Use a powered USB-C hub for large transfers.",
                            style = MaterialTheme.typography.bodySmall,
                            color = safety.onShieldContainer
                        )
                    }
                }
            }

            if (!device.hasPermission) {
                Button(
                    onClick = onGrantPermission,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("grant_usb_permission_${device.deviceId}")
                ) {
                    Icon(Icons.Filled.Shield, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Inspect Safely (Read-Only)")
                }
            } else {
                device.inspectionError?.let { err ->
                    Text(text = err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                if (device.partitions.isEmpty()) {
                    FilledTonalButton(
                        onClick = onRetryScan,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("retry_usb_scan_${device.deviceId}")
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Retry Read-Only Partition Scan")
                    }
                }

                device.partitions.forEach { part ->
                    val isReadOnlyFs = !part.filesystem.supportsSafeWriteOnAndroid
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = part.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Surface(
                                    color = if (isReadOnlyFs) safety.shieldContainer else safety.safeContainer,
                                    shape = RoundedCornerShape(999.dp)
                                ) {
                                    Text(
                                        text = part.filesystem.displayName,
                                        style = MonoTelemetryStyle,
                                        color = if (isReadOnlyFs) safety.onShieldContainer else safety.onSafeContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            }
                            Text(
                                text = buildString {
                                    append(formatByteSize(part.sizeBytes))
                                    part.fileCountEstimate?.let { append(" · $it items") }
                                    if (part.filesystem == FilesystemType.APFS) {
                                        if (part.apfsFletcher64Verified) append(" · Fletcher-64 OK")
                                        part.apfsCheckpointXid?.takeIf { it > 0L }?.let { append(" · xid $it") }
                                    } else if (part.isJournaled) {
                                        append(" · Journaled")
                                    }
                                    if (part.isEncrypted) {
                                        append(if (part.isFileVaultUnlocked) " · FileVault Unlocked (RAM)" else " · FileVault Locked")
                                    }
                                },
                                style = MonoTelemetryStyle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (part.filesystem == FilesystemType.APFS && part.apfsWriteEligibility != null) {
                                val (eligText, eligBg, eligFg) = when (val e = part.apfsWriteEligibility) {
                                    is ApfsWriteEligibility.Eligible -> Triple(
                                        "CoW Upload Eligible (${formatByteSize(e.freeBytes)} free)",
                                        safety.safeContainer,
                                        safety.onSafeContainer
                                    )
                                    is ApfsWriteEligibility.ReadOnlyOnly -> Triple(
                                        e.badgeLabel,
                                        safety.shieldContainer,
                                        safety.onShieldContainer
                                    )
                                }
                                Surface(color = eligBg, shape = RoundedCornerShape(999.dp)) {
                                    Text(
                                        text = eligText,
                                        style = MonoTelemetryStyle,
                                        color = eligFg,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                            }
                            if (part.canBrowseReadOnly) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilledTonalButton(
                                        onClick = { onOpenReadOnlyPartition(part) },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(48.dp)
                                            .testTag("browse_readonly_part_${part.index}")
                                    ) {
                                        Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text("Browse Folder Tree")
                                    }
                                    if (part.filesystem.supportsSafeWriteOnAndroid) {
                                        OutlinedButton(
                                            onClick = onMountWritableSaf,
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier
                                                .height(48.dp)
                                                .testTag("mount_writable_saf_${part.index}")
                                        ) {
                                            Text("Writable")
                                        }
                                    }
                                    if (part.isFileVaultUnlocked) {
                                        OutlinedButton(
                                            onClick = { onLockFileVault(part) },
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier
                                                .height(48.dp)
                                                .testTag("lock_filevault_btn_${part.index}")
                                        ) {
                                            Icon(Icons.Filled.Lock, contentDescription = "Lock FileVault", modifier = Modifier.size(18.dp))
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text("Lock")
                                        }
                                    }
                                }
                            } else if (part.isEncrypted) {
                                Text(
                                    text = "FileVault encrypted APFS volume. Unlock in volatile RAM to browse read-only.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = safety.shield
                                )
                                Button(
                                    onClick = { onUnlockFileVault(part) },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("unlock_filevault_btn_${part.index}")
                                ) {
                                    Icon(Icons.Filled.Key, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Unlock FileVault (RAM Read-Only)")
                                }
                            } else if (isReadOnlyFs) {
                                OutlinedButton(onClick = onOpenMacGuide, modifier = Modifier.height(48.dp)) {
                                    Text("How to Upload Safely")
                                }
                            }
                        }
                    }
                }

                OutlinedButton(
                    onClick = onSafeEject,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("eject_usb_${device.deviceId}")
                ) {
                    Icon(Icons.Filled.Eject, contentDescription = stringResource(R.string.cd_safe_eject), modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (device.isSafelyEjected) "Safe to Unplug" else "Safe Eject")
                }
            }
        }
    }
}

@Composable
private fun MountedVolumeCard(
    volume: DriveVolume,
    isActive: Boolean,
    onOpen: () -> Unit,
    onSafeEject: () -> Unit,
    onRemove: () -> Unit
) {
    val safety = LocalSafetyColors.current
    val isReadOnly = !volume.isWritable || !volume.filesystem.supportsSafeWriteOnAndroid
    val badgeBg = if (isReadOnly) safety.shieldContainer else safety.safeContainer
    val badgeFg = if (isReadOnly) safety.onShieldContainer else safety.onSafeContainer

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("volume_card_${volume.id.hashCode()}"),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = if (isActive) 1.5.dp else 1.dp,
            color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(badgeBg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Filled.Storage, contentDescription = null, tint = badgeFg, modifier = Modifier.size(22.dp))
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = volume.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (isReadOnly) "Read-Only · ${volume.filesystem.displayName}" else "Read & Upload · ${volume.filesystem.displayName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (volume.engine == VolumeEngine.SAF) {
                    IconButton(onClick = onRemove) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Remove drive",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (volume.totalBytes != null && volume.freeBytes != null) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    LinearProgressIndicator(
                        progress = { volume.usageFraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(7.dp)
                            .clip(RoundedCornerShape(999.dp))
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "${formatByteSize(volume.freeBytes)} free",
                            style = MonoTelemetryStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "${formatByteSize(volume.totalBytes)} total",
                            style = MonoTelemetryStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (volume.pendingOrphanCount > 0) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Warning, contentDescription = null, tint = safety.telemetry, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "${volume.pendingOrphanCount} leftover temp file(s) ready to clean.",
                        style = MaterialTheme.typography.bodySmall,
                        color = safety.telemetry
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = onOpen,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("explore_volume_button")
                ) {
                    Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Browse")
                }
                OutlinedButton(
                    onClick = onSafeEject,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("safe_eject_volume_button")
                ) {
                    Icon(Icons.Filled.Eject, contentDescription = stringResource(R.string.cd_safe_eject), modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Safe Eject")
                }
            }
        }
    }
}
