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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Eject
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.LaptopMac
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.UsbOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.local.SafetyIncidentEntity
import com.example.domain.model.ConflictPolicy
import com.example.domain.model.DisconnectSeverity
import com.example.domain.model.ThemeMode
import com.example.domain.safety.SafetySentinel
import com.example.ui.theme.LocalSafetyColors
import com.example.ui.theme.MonoTelemetryStyle
import com.example.viewmodel.DriveVaultUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SafetyScreen(
    uiState: DriveVaultUiState,
    onSafeEjectActiveVolume: () -> Unit,
    onOpenAndroidStorageSettings: () -> Unit,
    onToggleMacGuideStep: (Int) -> Unit,
    onClearIncidents: () -> Unit,
    onSetWriteProtectOnMount: (Boolean) -> Unit,
    onSetVerifySha256: (Boolean) -> Unit,
    onSetAtomicStaging: (Boolean) -> Unit,
    onSetKeepScreenAwake: (Boolean) -> Unit,
    onSetBlockScreenshots: (Boolean) -> Unit,
    onWipeLocalPrivacyData: () -> Unit,
    onSetConflictPolicy: (ConflictPolicy) -> Unit,
    onSetThemeMode: (ThemeMode) -> Unit
) {
    val safety = LocalSafetyColors.current
    val macSteps = remember { SafetySentinel.macDualPartitionGuideSteps() }
    val settings = uiState.safetySettings
    var macGuideExpanded by remember { mutableStateOf(false) }

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. Safe Eject Card
            item(key = "safe_eject_guard") {
                val transferActive = uiState.activeTransfer != null
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("safe_eject_center_card"),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(
                        1.dp,
                        (if (transferActive) safety.alert else safety.safe).copy(alpha = 0.4f)
                    )
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (transferActive) safety.alertContainer else safety.safeContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Eject,
                                    contentDescription = "Safe Eject",
                                    tint = if (transferActive) safety.alert else safety.safe,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Safe Eject",
                                    style = MaterialTheme.typography.titleLarge
                                )
                                Text(
                                    text = if (transferActive) {
                                        "Wait — a file is copying right now."
                                    } else {
                                        "Unplug alerts stay active automatically."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (transferActive) safety.alert else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = onSafeEjectActiveVolume,
                                enabled = uiState.activeVolume != null && !transferActive,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("safety_eject_active_btn")
                            ) {
                                Icon(Icons.Filled.Eject, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Eject Active Drive")
                            }
                            OutlinedButton(
                                onClick = onOpenAndroidStorageSettings,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("open_android_storage_settings_btn")
                            ) {
                                Text("Phone Storage")
                            }
                        }
                    }
                }
            }

            // 2. Progressive-Disclosure Mac SSD Guide Card (clean & compact until opened)
            item(key = "mac_guide_collapsible") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("mac_guide_card"),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { macGuideExpanded = !macGuideExpanded }
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.LaptopMac,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Mac SSD Guide",
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    text = "Add a shared exFAT partition without erasing Mac files (${uiState.completedMacGuideSteps.size}/${macSteps.size})",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Icon(
                                imageVector = if (macGuideExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                                contentDescription = "Expand Mac guide"
                            )
                        }

                        AnimatedVisibility(visible = macGuideExpanded) {
                            Column(
                                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                macSteps.forEach { step ->
                                    val done = step.stepNumber in uiState.completedMacGuideSteps
                                    Surface(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(14.dp))
                                            .clickable { onToggleMacGuideStep(step.stepNumber) }
                                            .testTag("mac_guide_step_${step.stepNumber}"),
                                        shape = RoundedCornerShape(14.dp),
                                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                        border = BorderStroke(
                                            1.dp,
                                            if (done) safety.safe.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outlineVariant
                                        )
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(12.dp),
                                            verticalAlignment = Alignment.Top
                                        ) {
                                            Icon(
                                                imageVector = if (done) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                                                contentDescription = "Step ${step.stepNumber}",
                                                tint = if (done) safety.safe else MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(top = 2.dp)
                                            )
                                            Spacer(modifier = Modifier.width(10.dp))
                                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Text(
                                                    text = "${step.stepNumber}. ${step.title}",
                                                    style = MaterialTheme.typography.titleSmall
                                                )
                                                Text(
                                                    text = step.summary,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                Text(
                                                    text = "Tip: ${step.safetyTip}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = safety.safe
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

            // 3. Protection Settings (Plain English, zero clutter)
            item(key = "protocol_settings_header") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.Settings,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Protection Settings",
                        style = MaterialTheme.typography.titleLarge
                    )
                }
            }

            item(key = "protocol_settings_card") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        SafetyToggleRow(
                            title = "Start in Read-Only Mode",
                            subtitle = "Locks newly opened drives until you turn uploads on.",
                            checked = settings.writeProtectOnMount,
                            onCheckedChange = onSetWriteProtectOnMount,
                            tag = "setting_write_protect_mount"
                        )
                        SafetyToggleRow(
                            title = "Verify Every File",
                            subtitle = "Double-checks every upload with SHA-256 after saving.",
                            checked = settings.verifySha256AfterWrite,
                            onCheckedChange = onSetVerifySha256,
                            tag = "setting_sha256_verify"
                        )
                        SafetyToggleRow(
                            title = "Safe Copy Staging",
                            subtitle = "Writes to a temp file first so unplugging never harms existing data.",
                            checked = settings.atomicTempStaging,
                            onCheckedChange = onSetAtomicStaging,
                            tag = "setting_atomic_staging"
                        )
                        SafetyToggleRow(
                            title = "Keep Screen Awake",
                            subtitle = "Stops phone sleep from interrupting USB power during transfers.",
                            checked = settings.keepScreenAwakeDuringTransfer,
                            onCheckedChange = onSetKeepScreenAwake,
                            tag = "setting_keep_awake"
                        )
                        SafetyToggleRow(
                            title = "Block Screenshots",
                            subtitle = "Prevents screenshots and screen recording while DriveVault is open.",
                            checked = settings.blockScreenshots,
                            onCheckedChange = onSetBlockScreenshots,
                            tag = "setting_block_screenshots"
                        )

                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(text = "If a File Already Exists", style = MaterialTheme.typography.titleSmall)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                ConflictPolicy.entries.forEach { policy ->
                                    val shortLabel = when (policy) {
                                        ConflictPolicy.AUTO_RENAME -> "Rename"
                                        ConflictPolicy.SKIP_EXISTING -> "Skip"
                                        ConflictPolicy.VERIFY_REPLACE -> "Replace"
                                    }
                                    FilterChip(
                                        selected = settings.conflictPolicy == policy,
                                        onClick = { onSetConflictPolicy(policy) },
                                        label = { Text(shortLabel) }
                                    )
                                }
                            }
                            Text(
                                text = settings.conflictPolicy.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(text = "Theme", style = MaterialTheme.typography.titleSmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                ThemeMode.entries.forEach { mode ->
                                    FilterChip(
                                        selected = settings.themeMode == mode,
                                        onClick = { onSetThemeMode(mode) },
                                        label = { Text(mode.label) },
                                        modifier = Modifier.testTag("theme_chip_${mode.name.lowercase()}")
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 3b. Strict Offline Privacy Card
            item(key = "offline_privacy_card") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("offline_privacy_card"),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, safety.safe.copy(alpha = 0.4f))
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(safety.safeContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Lock,
                                    contentDescription = "Strict Offline Privacy",
                                    tint = safety.safe,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "100% Offline Privacy",
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    text = "Nothing leaves this phone.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = safety.safe
                                )
                            }
                        }

                        Text(
                            text = "• No internet, Wi-Fi, or ad-tracking permissions\n" +
                                "• Cloud backup & device-transfer extraction blocked\n" +
                                "• Image previews stay in RAM only (zero disk cache)\n" +
                                "• FileVault keys stay in volatile RAM only (zeroed on eject)\n" +
                                "• App Switcher preview hidden automatically",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        OutlinedButton(
                            onClick = onWipeLocalPrivacyData,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("wipe_local_privacy_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.DeleteSweep,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Wipe Local Logs & Cache")
                        }
                    }
                }
            }

            // 4. Disconnect History
            item(key = "incidents_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Filled.History,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Disconnect History",
                            style = MaterialTheme.typography.titleLarge
                        )
                    }
                    if (uiState.safetyIncidents.isNotEmpty()) {
                        TextButton(onClick = onClearIncidents) {
                            Text("Clear")
                        }
                    }
                }
            }

            if (uiState.safetyIncidents.isEmpty()) {
                item(key = "incidents_empty") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Filled.Shield, contentDescription = null, tint = safety.safe)
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(
                                text = "All clear — safe ejects and unplug alerts appear here.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(uiState.safetyIncidents, key = { "inc_${it.id}" }) { incident ->
                    SafetyIncidentCard(incident = incident)
                }
            }

            item { Spacer(modifier = Modifier.height(20.dp)) }
        }
    }
}

@Composable
private fun SafetyToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    tag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(tag)
        )
    }
}

@Composable
private fun SafetyIncidentCard(incident: SafetyIncidentEntity) {
    val safety = LocalSafetyColors.current
    val sev = runCatching { DisconnectSeverity.valueOf(incident.severity) }
        .getOrDefault(DisconnectSeverity.IMPROPER_CAUTION)
    val (accent, bg, icon) = when (sev) {
        DisconnectSeverity.SAFE_CLEAN -> Triple(safety.safe, safety.safeContainer, Icons.Filled.CheckCircle)
        DisconnectSeverity.IMPROPER_CAUTION -> Triple(safety.shield, safety.shieldContainer, Icons.Filled.Warning)
        DisconnectSeverity.CRITICAL_MID_TRANSFER -> Triple(safety.alert, safety.alertContainer, Icons.Filled.UsbOff)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.4f))
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(bg),
                contentAlignment = Alignment.Center
            ) {
                Icon(imageVector = icon, contentDescription = sev.badgeLabel, tint = accent, modifier = Modifier.size(18.dp))
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = incident.headline,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = formatIncidentDate(incident.timestampMillis),
                        style = MonoTelemetryStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    text = incident.driveName,
                    style = MonoTelemetryStyle,
                    color = accent
                )
                Text(
                    text = incident.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private fun formatIncidentDate(millis: Long): String {
    return runCatching {
        SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(millis))
    }.getOrDefault("")
}
