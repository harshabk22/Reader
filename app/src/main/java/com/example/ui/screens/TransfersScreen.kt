package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Outbox
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.local.StagedTransferEntity
import com.example.data.local.TransferRecordEntity
import com.example.domain.model.ActiveTransferState
import com.example.domain.model.TransferDirection
import com.example.domain.model.TransferStatus
import com.example.domain.model.formatByteSize
import com.example.ui.theme.LocalSafetyColors
import com.example.ui.theme.MonoTelemetryStyle
import com.example.viewmodel.DriveVaultUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun TransfersScreen(
    uiState: DriveVaultUiState,
    onTogglePause: () -> Unit,
    onCancelTransfer: () -> Unit,
    onStageFilesClick: () -> Unit,
    onFlushOutboxClick: () -> Unit,
    onRemoveStagedItem: (Long) -> Unit,
    onClearHistory: () -> Unit
) {
    val safety = LocalSafetyColors.current

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 760.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Live Active Transfer Telemetry Card
            uiState.activeTransfer?.let { active ->
                item(key = "active_transfer") {
                    ActiveTransferCard(
                        transfer = active,
                        onTogglePause = onTogglePause,
                        onCancel = onCancelTransfer
                    )
                }
            }

            // Saved for Later Header
            item(key = "outbox_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Filled.Outbox,
                            contentDescription = null,
                            tint = safety.telemetry,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Saved for Later",
                            style = MaterialTheme.typography.titleLarge
                        )
                    }
                    TextButton(
                        onClick = onStageFilesClick,
                        modifier = Modifier.testTag("stage_files_outbox_btn")
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Add Files")
                    }
                }
            }

            if (uiState.stagedOutbox.isEmpty()) {
                item(key = "outbox_empty") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Text(
                            text = "Queue files here whenever a Mac drive is read-only. Upload everything in one tap when a writable drive connects.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            } else {
                item(key = "outbox_flush_action") {
                    val canFlush = uiState.activeVolume != null && !uiState.isEffectiveReadOnly
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = if (canFlush) safety.safeContainer else safety.shieldContainer,
                        border = BorderStroke(
                            1.dp,
                            (if (canFlush) safety.safe else safety.shield).copy(alpha = 0.4f)
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${uiState.stagedOutbox.size} file(s) ready to send",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (canFlush) safety.onSafeContainer else safety.onShieldContainer
                                )
                                Text(
                                    text = if (canFlush) {
                                        "Target: ${uiState.activeVolume?.displayName}"
                                    } else {
                                        "Unlock an exFAT or eligible APFS drive to send."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = (if (canFlush) safety.onSafeContainer else safety.onShieldContainer).copy(alpha = 0.85f)
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Button(
                                onClick = onFlushOutboxClick,
                                enabled = canFlush && uiState.activeTransfer == null,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.testTag("flush_outbox_button")
                            ) {
                                Icon(Icons.Filled.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Upload All")
                            }
                        }
                    }
                }

                items(uiState.stagedOutbox, key = { "staged_${it.id}" }) { staged ->
                    StagedTransferCard(
                        item = staged,
                        onRemove = { onRemoveStagedItem(staged.id) }
                    )
                }
            }

            // Transfer History Header
            item(key = "ledger_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Filled.VerifiedUser,
                            contentDescription = null,
                            tint = safety.safe,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Transfer History",
                            style = MaterialTheme.typography.titleLarge
                        )
                    }
                    if (uiState.transferHistory.isNotEmpty()) {
                        TextButton(
                            onClick = onClearHistory,
                            modifier = Modifier.testTag("clear_ledger_btn")
                        ) {
                            Text("Clear")
                        }
                    }
                }
            }

            if (uiState.transferHistory.isEmpty()) {
                item(key = "ledger_empty") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Text(
                            text = "No transfers yet. Completed uploads and copies show up here with full SHA-256 proof.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            } else {
                items(uiState.transferHistory, key = { "rec_${it.id}" }) { record ->
                    TransferLedgerCard(record = record)
                }
            }

            item { Spacer(modifier = Modifier.height(24.dp)) }
        }
    }
}

@Composable
private fun ActiveTransferCard(
    transfer: ActiveTransferState,
    onTogglePause: () -> Unit,
    onCancel: () -> Unit
) {
    val safety = LocalSafetyColors.current
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("active_transfer_card"),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.5.dp, safety.telemetry)
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(color = safety.telemetryContainer, shape = RoundedCornerShape(999.dp)) {
                    Text(
                        text = transfer.phase.label.uppercase(),
                        style = MonoTelemetryStyle,
                        color = safety.onTelemetryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
                Text(
                    text = "File ${transfer.currentFileIndex} of ${transfer.totalFilesInBatch}",
                    style = MonoTelemetryStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Text(
                text = transfer.fileName,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            LinearProgressIndicator(
                progress = { transfer.progressFraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(999.dp))
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "${formatByteSize(transfer.bytesTransferred)} / ${formatByteSize(transfer.totalBytes)}",
                    style = MonoTelemetryStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "%.1f MB/s · %dKB chunks".format(transfer.speedMbPerSec, transfer.chunkSizeBytes / 1024),
                    style = MonoTelemetryStyle,
                    color = safety.telemetry
                )
            }

            transfer.tempFileName?.let { tmp ->
                Text(
                    text = "Temp file: $tmp",
                    style = MonoTelemetryStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(
                    onClick = onTogglePause,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = if (transfer.isPaused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (transfer.isPaused) "Resume" else "Pause")
                }
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Filled.Cancel, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Cancel")
                }
            }
        }
    }
}

@Composable
private fun StagedTransferCard(
    item: StagedTransferEntity,
    onRemove: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.Schedule,
                    contentDescription = "Staged file",
                    tint = LocalSafetyColors.current.telemetry,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${formatByteSize(item.sizeBytes)} · ${item.reason}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                item.precomputedSha256?.let { hash ->
                    Text(
                        text = "SHA-256: ${hash.take(18)}...",
                        style = MonoTelemetryStyle,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            IconButton(onClick = onRemove) {
                Icon(
                    imageVector = Icons.Filled.DeleteOutline,
                    contentDescription = "Remove staged file"
                )
            }
        }
    }
}

@Composable
private fun TransferLedgerCard(record: TransferRecordEntity) {
    val safety = LocalSafetyColors.current
    var expanded by remember { mutableStateOf(false) }

    val statusEnum = runCatching { TransferStatus.valueOf(record.status) }.getOrDefault(TransferStatus.FAILED)
    val isUpload = record.direction == TransferDirection.UPLOAD_TO_SSD.name
    val (statusColor, statusBg, statusIcon) = when (statusEnum) {
        TransferStatus.VERIFIED -> Triple(safety.safe, safety.safeContainer, Icons.Filled.CheckCircle)
        TransferStatus.INTERRUPTED -> Triple(safety.shield, safety.shieldContainer, Icons.Filled.Warning)
        TransferStatus.IN_PROGRESS -> Triple(safety.telemetry, safety.telemetryContainer, Icons.Filled.Schedule)
        TransferStatus.FAILED, TransferStatus.CANCELLED -> Triple(safety.alert, safety.alertContainer, Icons.Filled.Error)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable { expanded = !expanded },
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(statusBg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isUpload) Icons.Filled.Upload else Icons.Filled.Download,
                        contentDescription = record.direction,
                        tint = statusColor,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = record.fileName,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${formatByteSize(record.transferredBytes)} · ${record.volumeName} · ${formatTimestamp(record.timestampMillis)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    imageVector = statusIcon,
                    contentDescription = statusEnum.label,
                    tint = statusColor,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = "Expand receipt",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = record.detailMessage,
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (record.averageSpeedBytesPerSec > 0) {
                        Text(
                            text = "Throughput: %.2f MB/s".format(record.averageSpeedBytesPerSec / (1024.0 * 1024.0)),
                            style = MonoTelemetryStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    record.sourceSha256?.let { src ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Source SHA-256", style = MaterialTheme.typography.labelMedium)
                                Text(src, style = MonoTelemetryStyle)
                                record.destinationSha256?.let { dst ->
                                    Text("SSD Read-Back SHA-256", style = MaterialTheme.typography.labelMedium)
                                    Text(
                                        text = dst,
                                        style = MonoTelemetryStyle,
                                        color = if (dst.equals(src, ignoreCase = true)) safety.safe else safety.alert
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatTimestamp(millis: Long): String {
    return runCatching {
        SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(millis))
    }.getOrDefault("")
}
