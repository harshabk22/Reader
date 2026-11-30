package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.UsbOff
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.local.TransferRecordEntity
import com.example.domain.model.ApfsWriteEligibility
import com.example.domain.model.DisconnectSafetyReport
import com.example.domain.model.DisconnectSeverity
import com.example.domain.model.DriveVolume
import com.example.domain.model.FileCategory
import com.example.domain.model.FilesystemType
import com.example.domain.model.StorageError
import com.example.domain.model.StorageItem
import com.example.domain.model.formatByteSize
import com.example.ui.theme.BadgeArchive
import com.example.ui.theme.BadgeAudio
import com.example.ui.theme.BadgeCode
import com.example.ui.theme.BadgeDocument
import com.example.ui.theme.BadgeGeneric
import com.example.ui.theme.BadgePhoto
import com.example.ui.theme.BadgeVideo
import com.example.ui.theme.LocalSafetyColors
import com.example.ui.theme.MonoTelemetryStyle

@Composable
fun SafetyModeBanner(
    volume: DriveVolume?,
    globalWriteProtect: Boolean,
    isApfsCowWritable: Boolean = false,
    onToggleWriteProtect: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val safety = LocalSafetyColors.current
    val isEligibleApfs = volume != null &&
        volume.filesystem == FilesystemType.APFS &&
        volume.apfsWriteEligibility is ApfsWriteEligibility.Eligible
    val isHardwareReadOnly = volume == null ||
        (!isEligibleApfs && (!volume.isWritable || !volume.filesystem.supportsSafeWriteOnAndroid))
    val isEffectiveReadOnly = when {
        isApfsCowWritable -> false
        isEligibleApfs -> true
        else -> isHardwareReadOnly || globalWriteProtect
    }

    val containerColor by animateColorAsState(
        targetValue = if (isEffectiveReadOnly) safety.shieldContainer else safety.safeContainer,
        label = "safety_banner_bg"
    )
    val contentColor by animateColorAsState(
        targetValue = if (isEffectiveReadOnly) safety.onShieldContainer else safety.onSafeContainer,
        label = "safety_banner_fg"
    )
    val accentColor by animateColorAsState(
        targetValue = if (isEffectiveReadOnly) safety.shield else safety.safe,
        label = "safety_banner_accent"
    )

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("safety_mode_banner"),
        shape = RoundedCornerShape(14.dp),
        color = containerColor,
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.35f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(accentColor.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isEffectiveReadOnly) Icons.Filled.Lock else Icons.Filled.LockOpen,
                    contentDescription = "Safety Shield status",
                    tint = accentColor,
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = when {
                        volume == null -> "No Drive Open"
                        isApfsCowWritable -> "APFS Copy-on-Write Mode"
                        isEligibleApfs -> "Read-Only (Apple APFS)"
                        isHardwareReadOnly -> "Read-Only (${volume.filesystem.displayName})"
                        globalWriteProtect -> "Read-Only Lock On"
                        else -> "Ready to Upload"
                    },
                    style = MaterialTheme.typography.titleSmall,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = when {
                        volume == null -> "Open a drive from the Drives tab."
                        isApfsCowWritable -> "New files & folders only · Fletcher-64 + SHA-256."
                        isEligibleApfs -> "Switch off to review APFS CoW upload safety checks."
                        isHardwareReadOnly -> {
                            val roReason = (volume.apfsWriteEligibility as? ApfsWriteEligibility.ReadOnlyOnly)?.badgeLabel
                            if (roReason != null) "$roReason · Copy to phone anytime."
                            else "Mac drive protected. Copy to phone anytime."
                        }
                        globalWriteProtect -> "Switch off to allow verified uploads."
                        else -> "Every upload is staged & verified."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (!isHardwareReadOnly) {
                Spacer(modifier = Modifier.width(8.dp))
                Switch(
                    checked = isEffectiveReadOnly,
                    onCheckedChange = onToggleWriteProtect,
                    modifier = Modifier.testTag("banner_write_protect_switch")
                )
            }
        }
    }
}

@Composable
fun CrashRecoveryBanner(
    records: List<TransferRecordEntity>,
    onDismiss: () -> Unit,
    onOpenTransfers: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (records.isEmpty()) return
    val safety = LocalSafetyColors.current
    Card(
        modifier = modifier
            .fillMaxWidth()
            .testTag("crash_recovery_banner"),
        colors = CardDefaults.cardColors(containerColor = safety.shieldContainer),
        border = BorderStroke(1.dp, safety.shield.copy(alpha = 0.5f)),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.Warning,
                    contentDescription = "Crash recovery warning",
                    tint = safety.shield,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Last Copy Was Stopped",
                    style = MaterialTheme.typography.titleSmall,
                    color = safety.onShieldContainer
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "${records.size} file(s) stopped before finishing (e.g., ${records.first().fileName}). Your existing SSD files are untouched.",
                style = MaterialTheme.typography.bodySmall,
                color = safety.onShieldContainer.copy(alpha = 0.9f)
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onOpenTransfers,
                    modifier = Modifier.testTag("crash_recovery_inspect_btn")
                ) {
                    Text("View History")
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("crash_recovery_dismiss_btn")
                ) {
                    Text("Dismiss")
                }
            }
        }
    }
}

@Composable
fun OrphanSweeperBanner(
    orphanCount: Int,
    onCleanNow: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (orphanCount <= 0) return
    val safety = LocalSafetyColors.current
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("orphan_sweeper_banner"),
        color = safety.telemetryContainer,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, safety.telemetry.copy(alpha = 0.4f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Filled.CleaningServices,
                contentDescription = "Orphan temporary files",
                tint = safety.telemetry,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "$orphanCount Incomplete Temp File(s)",
                    style = MaterialTheme.typography.titleSmall,
                    color = safety.onTelemetryContainer
                )
                Text(
                    text = "Left from a stopped copy. Safe to delete—real files stay untouched.",
                    style = MaterialTheme.typography.bodySmall,
                    color = safety.onTelemetryContainer.copy(alpha = 0.85f)
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Button(
                onClick = onCleanNow,
                modifier = Modifier.testTag("clean_orphans_button")
            ) {
                Text("Clean")
            }
        }
    }
}

/**
 * S+ Tier Real-Time USB Hot-Unplug Safety Verdict Modal.
 */
@Composable
fun DisconnectSafetyReportDialog(
    report: DisconnectSafetyReport,
    onDismiss: () -> Unit,
    onOpenTransfers: () -> Unit
) {
    val safety = LocalSafetyColors.current
    val (accent, container, onContainer, icon) = when (report.severity) {
        DisconnectSeverity.SAFE_CLEAN -> Quad(
            safety.safe, safety.safeContainer, safety.onSafeContainer, Icons.Filled.CheckCircle
        )
        DisconnectSeverity.IMPROPER_CAUTION -> Quad(
            safety.shield, safety.shieldContainer, safety.onShieldContainer, Icons.Filled.Warning
        )
        DisconnectSeverity.CRITICAL_MID_TRANSFER -> Quad(
            safety.alert, safety.alertContainer, safety.onAlertContainer, Icons.Filled.UsbOff
        )
    }

    AlertDialog(
        modifier = Modifier.testTag("disconnect_safety_dialog"),
        onDismissRequest = onDismiss,
        icon = {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(container),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = report.severity.badgeLabel,
                    tint = accent,
                    modifier = Modifier.size(28.dp)
                )
            }
        },
        title = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Surface(
                    color = container,
                    shape = RoundedCornerShape(999.dp)
                ) {
                    Text(
                        text = report.severity.badgeLabel,
                        style = MonoTelemetryStyle.copy(fontWeight = FontWeight.SemiBold),
                        color = onContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = report.headline,
                    style = MaterialTheme.typography.titleLarge
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = report.explanation,
                    style = MaterialTheme.typography.bodyMedium
                )

                Surface(
                    color = container.copy(alpha = 0.7f),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.35f))
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = "Your Files",
                            style = MaterialTheme.typography.titleSmall,
                            color = onContainer
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = report.dataSafetySummary,
                            style = MaterialTheme.typography.bodySmall,
                            color = onContainer
                        )
                    }
                }

                if (report.verifiedSafeFiles.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Already Safe (${report.verifiedSafeFiles.size}):",
                            style = MaterialTheme.typography.labelLarge,
                            color = safety.safe
                        )
                        report.verifiedSafeFiles.take(4).forEach { name ->
                            Text(
                                text = "• $name",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                if (report.interruptedFile != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Text(
                                text = "Stopped File: ${report.interruptedFile}",
                                style = MaterialTheme.typography.labelLarge
                            )
                            if (report.orphanTempArtifact != null) {
                                Text(
                                    text = "Temp file: ${report.orphanTempArtifact}",
                                    style = MonoTelemetryStyle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (report.autoRequeuedCount > 0) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "${report.autoRequeuedCount} file(s) saved to upload later.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = safety.telemetry
                                )
                            }
                        }
                    }
                }

                if (report.recommendedActions.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "What to Do Next",
                            style = MaterialTheme.typography.titleSmall
                        )
                        report.recommendedActions.forEachIndexed { idx, step ->
                            Text(
                                text = "${idx + 1}. $step",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(containerColor = accent),
                modifier = Modifier.testTag("disconnect_dialog_ack_btn")
            ) {
                Text("Got It")
            }
        },
        dismissButton = if (report.autoRequeuedCount > 0) {
            {
                TextButton(
                    onClick = {
                        onDismiss()
                        onOpenTransfers()
                    },
                    modifier = Modifier.testTag("disconnect_dialog_outbox_btn")
                ) {
                    Text("View Saved")
                }
            }
        } else null
    )
}

@Composable
fun StorageErrorDialog(
    error: StorageError,
    onDismiss: () -> Unit
) {
    val safety = LocalSafetyColors.current
    AlertDialog(
        modifier = Modifier.testTag("storage_error_dialog"),
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Filled.Error,
                contentDescription = "Protected storage error",
                tint = safety.alert,
                modifier = Modifier.size(32.dp)
            )
        },
        title = { Text(error.title, style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(error.message, style = MaterialTheme.typography.bodyMedium)
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        text = error.recoveryHint,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                modifier = Modifier.testTag("storage_error_ok_btn")
            ) {
                Text("Got It")
            }
        }
    )
}

@Composable
fun ReadOnlyRedirectDialog(
    fileCount: Int,
    filesystemLabel: String,
    onStageToOutbox: () -> Unit,
    onOpenMacGuide: () -> Unit,
    onDismiss: () -> Unit
) {
    val safety = LocalSafetyColors.current
    AlertDialog(
        modifier = Modifier.testTag("readonly_redirect_dialog"),
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Filled.Shield,
                contentDescription = "Read-only protection",
                tint = safety.shield,
                modifier = Modifier.size(32.dp)
            )
        },
        title = { Text("Drive Is Read-Only") },
        text = {
            Text(
                text = "This drive ($filesystemLabel) is locked in Read-Only mode so your files cannot be damaged. Save $fileCount file(s) now to upload in one tap when a writable drive is ready?",
                style = MaterialTheme.typography.bodyMedium
            )
        },
        confirmButton = {
            Button(
                onClick = onStageToOutbox,
                modifier = Modifier.testTag("redirect_stage_outbox_btn")
            ) {
                Text("Save for Later")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onOpenMacGuide) {
                    Text("Mac Guide")
                }
                TextButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        }
    )
}

@Composable
fun LowBatteryConfirmDialog(
    onProceedAnyway: () -> Unit,
    onDismiss: () -> Unit
) {
    val safety = LocalSafetyColors.current
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = "Low battery warning",
                tint = safety.shield,
                modifier = Modifier.size(30.dp)
            )
        },
        title = { Text("Low Phone Battery") },
        text = {
            Text(
                "SSDs draw extra power from your phone. Uploading under 15% battery can cause a sudden disconnect. Safe temp-file protection is on—continue anyway?"
            )
        },
        confirmButton = {
            Button(onClick = onProceedAnyway) { Text("Upload Anyway") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
fun ActiveTransferExitDialog(
    fileName: String,
    onContinueTransfer: () -> Unit,
    onCancelAndExit: () -> Unit
) {
    val safety = LocalSafetyColors.current
    AlertDialog(
        onDismissRequest = onContinueTransfer,
        icon = {
            Icon(
                imageVector = Icons.Filled.Shield,
                contentDescription = "Transfer guard",
                tint = safety.alert,
                modifier = Modifier.size(30.dp)
            )
        },
        title = { Text("Copy In Progress") },
        text = {
            Text(
                "\"$fileName\" is still copying and being verified. Stay until it finishes, or cancel cleanly so no temp files are left behind."
            )
        },
        confirmButton = {
            Button(onClick = onContinueTransfer) { Text("Keep Copying") }
        },
        dismissButton = {
            TextButton(onClick = onCancelAndExit) { Text("Cancel Copy") }
        }
    )
}

@Composable
fun FileTypeIconBox(
    item: StorageItem,
    modifier: Modifier = Modifier
) {
    val (icon, tint) = if (item.isDirectory) {
        Icons.Filled.Folder to LocalSafetyColors.current.telemetry
    } else {
        categoryIconAndColor(item.category)
    }

    Box(
        modifier = modifier
            .size(42.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(tint.copy(alpha = 0.14f)),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = if (item.isDirectory) "Folder" else item.category.label,
            tint = tint,
            modifier = Modifier.size(22.dp)
        )
    }
}

fun categoryIconAndColor(category: FileCategory): Pair<ImageVector, Color> = when (category) {
    FileCategory.PHOTOS -> Icons.Filled.Image to BadgePhoto
    FileCategory.VIDEOS -> Icons.Filled.VideoFile to BadgeVideo
    FileCategory.DOCUMENTS -> Icons.Filled.Description to BadgeDocument
    FileCategory.CODE -> Icons.Filled.Code to BadgeCode
    FileCategory.AUDIO -> Icons.Filled.AudioFile to BadgeAudio
    FileCategory.ARCHIVES -> Icons.Filled.FolderZip to BadgeArchive
    else -> Icons.Filled.InsertDriveFile to BadgeGeneric
}

@Composable
fun FileVaultUnlockDialog(
    volumeName: String,
    isUnlocking: Boolean,
    errorMessage: String?,
    onUnlock: (CharArray) -> Unit,
    onDismiss: () -> Unit
) {
    val safety = LocalSafetyColors.current
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }

    AlertDialog(
        modifier = Modifier.testTag("filevault_unlock_dialog"),
        onDismissRequest = {
            if (!isUnlocking) {
                password = ""
                onDismiss()
            }
        },
        icon = {
            Icon(
                imageVector = Icons.Filled.Key,
                contentDescription = "FileVault unlock",
                tint = safety.shield,
                modifier = Modifier.size(30.dp)
            )
        },
        title = { Text("Unlock \"$volumeName\"") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(
                    color = safety.safeContainer,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        text = "RAM-Only Read-Only Unlock: Your password and unwrapped encryption key stay strictly in memory, never touch disk, and are zeroed immediately on eject or unplug.",
                        style = MaterialTheme.typography.bodySmall,
                        color = safety.onSafeContainer,
                        modifier = Modifier.padding(10.dp)
                    )
                }
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("FileVault Password") },
                    singleLine = true,
                    enabled = !isUnlocking,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Password,
                        autoCorrectEnabled = false
                    ),
                    visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { passwordVisible = !passwordVisible }) {
                            Icon(
                                imageVector = if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                contentDescription = if (passwordVisible) "Hide password" else "Show password"
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("filevault_password_input")
                )
                if (errorMessage != null) {
                    Text(
                        text = errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = safety.alert
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val chars = password.toCharArray()
                    password = ""
                    onUnlock(chars)
                },
                enabled = password.isNotEmpty() && !isUnlocking,
                modifier = Modifier.testTag("filevault_unlock_confirm_btn")
            ) {
                if (isUnlocking) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Unlocking...")
                } else {
                    Text("Unlock Read-Only")
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    password = ""
                    onDismiss()
                },
                enabled = !isUnlocking
            ) {
                Text("Cancel")
            }
        }
    )
}

@Composable
fun ApfsCowPreFlightDialog(
    volume: DriveVolume,
    eligibility: ApfsWriteEligibility.Eligible,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val safety = LocalSafetyColors.current
    AlertDialog(
        modifier = Modifier.testTag("apfs_cow_preflight_dialog"),
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Filled.Shield,
                contentDescription = "APFS Copy-on-Write Pre-Flight",
                tint = safety.safe,
                modifier = Modifier.size(30.dp)
            )
        },
        title = { Text("Enable APFS CoW Uploads?") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "\"${volume.displayName}\" passed all 5 APFS Copy-on-Write safety checks:",
                    style = MaterialTheme.typography.bodyMedium
                )
                PreFlightCheckRow("Fletcher-64 Checksum Verified (xid ${eligibility.checkpointXid})", safety.safe)
                PreFlightCheckRow("Unencrypted Data Volume (Keybags untouched)", safety.safe)
                PreFlightCheckRow("Zero Active APFS / Time Machine Snapshots", safety.safe)
                PreFlightCheckRow("Non-System Role (macOS System volumes blocked)", safety.safe)
                PreFlightCheckRow("Free Space Headroom (${formatByteSize(eligibility.freeBytes)} free)", safety.safe)

                Spacer(modifier = Modifier.height(2.dp))
                Surface(
                    color = safety.shieldContainer,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Text(
                        text = "Session-only writes create new files and folders into free blocks with SHA-256 read-back and dual cache sync. Existing Mac files are never overwritten, and unplugging re-locks automatically.",
                        style = MaterialTheme.typography.bodySmall,
                        color = safety.onShieldContainer,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = safety.safe),
                modifier = Modifier.testTag("confirm_apfs_cow_btn")
            ) {
                Text("Enable Session Uploads")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Keep Read-Only")
            }
        }
    )
}

@Composable
private fun PreFlightCheckRow(label: String, tint: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = Icons.Filled.CheckCircle,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(text = label, style = MaterialTheme.typography.bodySmall)
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
