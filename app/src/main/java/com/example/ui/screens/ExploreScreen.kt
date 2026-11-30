package com.example.ui.screens

import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.example.R
import com.example.domain.model.DriveVolume
import com.example.domain.model.ExplorerTreeRow
import com.example.domain.model.ExplorerViewMode
import com.example.domain.model.FileCategory
import com.example.domain.model.PartitionInfo
import com.example.domain.model.PreviewPayload
import com.example.domain.model.SortOption
import com.example.domain.model.StorageItem
import com.example.domain.model.SystemStorageVolumeInfo
import com.example.domain.model.UsbHardwareDevice
import com.example.domain.model.VolumeEngine
import com.example.domain.model.formatByteSize
import com.example.ui.components.FileTypeIconBox
import com.example.ui.components.OrphanSweeperBanner
import com.example.ui.components.SafetyModeBanner
import com.example.ui.theme.MonoCodeStyle
import com.example.ui.theme.MonoTelemetryStyle
import com.example.viewmodel.DriveVaultUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExploreScreen(
    uiState: DriveVaultUiState,
    onMountSafVolumeClick: () -> Unit,
    onOpenSystemVolume: (SystemStorageVolumeInfo) -> Unit,
    onScanUsbClick: () -> Unit,
    onRequestUsbPermission: (UsbHardwareDevice) -> Unit,
    onOpenVolume: (DriveVolume) -> Unit,
    onOpenReadOnlyPartition: (UsbHardwareDevice, PartitionInfo) -> Unit,
    onUnlockFileVault: (UsbHardwareDevice, PartitionInfo) -> Unit,
    onToggleWriteProtect: (Boolean) -> Unit,
    onCleanOrphans: () -> Unit,
    onNavigateUp: () -> Unit,
    onBreadcrumbClick: (Int) -> Unit,
    onSearchChanged: (String) -> Unit,
    onCategorySelected: (FileCategory) -> Unit,
    onSortSelected: (SortOption) -> Unit,
    onSelectViewMode: (ExplorerViewMode) -> Unit,
    onToggleFolderExpanded: (StorageItem) -> Unit,
    onRefreshDir: () -> Unit,
    onItemClick: (StorageItem) -> Unit,
    onCreateFolder: (String) -> Unit,
    onPickPhotosUpload: () -> Unit,
    onPickDocumentsUpload: () -> Unit,
    onDismissPreview: () -> Unit,
    onLoadPdfPage: (Int) -> Unit,
    onComputePreviewSha256: () -> Unit,
    onExportItemToPhone: (StorageItem) -> Unit,
    onExportSelectedToPhone: () -> Unit,
    onToggleItemSelection: (StorageItem) -> Unit,
    onSelectAllVisible: () -> Unit,
    onClearSelection: () -> Unit,
    onOpenWithExternalApp: (StorageItem) -> Unit
) {
    var showSortMenu by remember { mutableStateOf(false) }
    var showUploadMenu by remember { mutableStateOf(false) }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        if (uiState.activeVolume == null) {
            ExploreDriveLauncher(
                uiState = uiState,
                onMountSafVolumeClick = onMountSafVolumeClick,
                onOpenSystemVolume = onOpenSystemVolume,
                onScanUsbClick = onScanUsbClick,
                onRequestUsbPermission = onRequestUsbPermission,
                onOpenVolume = onOpenVolume,
                onOpenReadOnlyPartition = onOpenReadOnlyPartition,
                onUnlockFileVault = onUnlockFileVault
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 840.dp)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                SafetyModeBanner(
                    volume = uiState.activeVolume,
                    globalWriteProtect = uiState.globalWriteProtectEnabled,
                    isApfsCowWritable = uiState.isActiveApfsCowWritable,
                    onToggleWriteProtect = onToggleWriteProtect
                )

                if (uiState.mountedVolumes.size > 1) {
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("explore_volume_switcher")
                    ) {
                        items(uiState.mountedVolumes, key = { "vol_chip_${it.id}" }) { vol ->
                            val isCurrent = vol.id == uiState.activeVolume.id
                            FilterChip(
                                selected = isCurrent,
                                onClick = { if (!isCurrent) onOpenVolume(vol) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Filled.Storage,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                label = {
                                    Text(
                                        text = "${vol.displayName} (${vol.filesystem.displayName})",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            )
                        }
                    }
                }

                if (uiState.activeVolume.pendingOrphanCount > 0) {
                    OrphanSweeperBanner(
                        orphanCount = uiState.activeVolume.pendingOrphanCount,
                        onCleanNow = onCleanOrphans
                    )
                }

                // Clean Breadcrumb + Minimal Controls (Hick's Law)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (uiState.breadcrumbs.size > 1) {
                        IconButton(
                            onClick = onNavigateUp,
                            modifier = Modifier.testTag("explore_up_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.cd_navigate_up)
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        uiState.breadcrumbs.forEachIndexed { idx, crumb ->
                            if (idx > 0) {
                                Text(
                                    text = " / ",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(
                                onClick = { onBreadcrumbClick(idx) },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = crumb.label,
                                    style = MaterialTheme.typography.labelLarge,
                                    maxLines = 1
                                )
                            }
                        }
                    }

                    if (uiState.filteredItems.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                if (uiState.isSelectionMode) onClearSelection() else onSelectAllVisible()
                            },
                            modifier = Modifier.testTag("explore_select_mode_btn")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Checklist,
                                contentDescription = if (uiState.isSelectionMode) "Exit selection" else "Select files to save to phone",
                                tint = if (uiState.isSelectionMode) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }

                    Box {
                        IconButton(
                            onClick = { showSortMenu = true },
                            modifier = Modifier.testTag("explore_sort_btn")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = "Folder options")
                        }
                        DropdownMenu(
                            expanded = showSortMenu,
                            onDismissRequest = { showSortMenu = false }
                        ) {
                            if (!uiState.isEffectiveReadOnly) {
                                DropdownMenuItem(
                                    text = { Text("New Folder") },
                                    leadingIcon = { Icon(Icons.Filled.CreateNewFolder, contentDescription = null) },
                                    onClick = {
                                        showSortMenu = false
                                        showNewFolderDialog = true
                                    }
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Refresh Folder") },
                                leadingIcon = { Icon(Icons.Filled.Refresh, contentDescription = null) },
                                onClick = {
                                    showSortMenu = false
                                    onRefreshDir()
                                }
                            )
                            SortOption.entries.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text("Sort: ${option.label}") },
                                    onClick = {
                                        showSortMenu = false
                                        onSortSelected(option)
                                    }
                                )
                            }
                        }
                    }
                }

                if (uiState.isSelectionMode) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("explore_selection_bar")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${uiState.selectedItemIds.size} selected (Read-Only copy)",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = onSelectAllVisible) {
                                Text("All")
                            }
                            TextButton(onClick = onClearSelection) {
                                Text("Clear")
                            }
                        }
                    }
                }

                // View Mode Segmented Strip (Tree / List / Grid) + Instant Directory Stats Summary
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = uiState.directoryStatsSummary.ifBlank { "Ready" },
                        style = MonoTelemetryStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp)
                    )
                    ExplorerViewModeBar(
                        selectedMode = uiState.viewMode,
                        onSelectMode = onSelectViewMode
                    )
                }

                // Clean Search Input
                OutlinedTextField(
                    value = uiState.searchQuery,
                    onValueChange = onSearchChanged,
                    placeholder = { Text("Search files & folders...") },
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                    trailingIcon = if (uiState.searchQuery.isNotEmpty()) {
                        {
                            IconButton(onClick = { onSearchChanged("") }) {
                                Icon(Icons.Filled.Close, contentDescription = "Clear search")
                            }
                        }
                    } else null,
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("explore_search_input")
                )

                // File Category Chips
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    items(FileCategory.entries) { category ->
                        FilterChip(
                            selected = uiState.selectedCategory == category,
                            onClick = { onCategorySelected(category) },
                            label = { Text(category.label) },
                            modifier = Modifier.testTag("category_chip_${category.name.lowercase()}")
                        )
                    }
                }

                if (uiState.isLoadingDirectory && uiState.filteredItems.isNotEmpty()) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(999.dp))
                    )
                }

                // File Tree, List, or Grid
                if (uiState.isLoadingDirectory && uiState.filteredItems.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                } else if (uiState.filteredItems.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = if (uiState.searchQuery.isNotBlank() || uiState.selectedCategory != FileCategory.ALL) {
                                    "No matching files"
                                } else {
                                    "Folder is empty"
                                },
                                style = MaterialTheme.typography.titleMedium
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = if (uiState.isEffectiveReadOnly) {
                                    "No visible files inside this read-only folder."
                                } else {
                                    "Tap Upload below to add files safely."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else when (uiState.viewMode) {
                    ExplorerViewMode.TREE -> {
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(bottom = 88.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(
                                items = uiState.treeRows,
                                key = { "tree_${it.depth}_${it.item.id}" }
                            ) { row ->
                                FileTreeRow(
                                    row = row,
                                    isSelectionMode = uiState.isSelectionMode,
                                    isSelected = row.item.id in uiState.selectedItemIds,
                                    onToggleExpand = { onToggleFolderExpanded(row.item) },
                                    onItemClick = {
                                        if (uiState.isSelectionMode) onToggleItemSelection(row.item)
                                        else onItemClick(row.item)
                                    },
                                    onQuickSaveToPhone = { onExportItemToPhone(row.item) }
                                )
                            }
                        }
                    }
                    ExplorerViewMode.LIST -> {
                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(bottom = 88.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(uiState.filteredItems, key = { it.id }) { item ->
                                FileListRow(
                                    item = item,
                                    isSelectionMode = uiState.isSelectionMode,
                                    isSelected = item.id in uiState.selectedItemIds,
                                    onClick = {
                                        if (uiState.isSelectionMode) onToggleItemSelection(item)
                                        else onItemClick(item)
                                    },
                                    onQuickSaveToPhone = { onExportItemToPhone(item) }
                                )
                            }
                        }
                    }
                    ExplorerViewMode.GRID -> {
                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(minSize = 148.dp),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(bottom = 88.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(uiState.filteredItems, key = { it.id }) { item ->
                                FileGridTile(
                                    item = item,
                                    isSelectionMode = uiState.isSelectionMode,
                                    isSelected = item.id in uiState.selectedItemIds,
                                    onClick = {
                                        if (uiState.isSelectionMode) onToggleItemSelection(item)
                                        else onItemClick(item)
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Context-aware Extended FAB: "Save X to Phone" in selection mode, or "Upload" normally
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(20.dp)
            ) {
                if (uiState.isSelectionMode) {
                    ExtendedFloatingActionButton(
                        onClick = onExportSelectedToPhone,
                        icon = {
                            Icon(
                                imageVector = Icons.Filled.Download,
                                contentDescription = "Save selected files to phone"
                            )
                        },
                        text = { Text("Save ${uiState.selectedItemIds.size} to Phone") },
                        modifier = Modifier.testTag("explore_save_selected_fab")
                    )
                } else {
                    ExtendedFloatingActionButton(
                        onClick = { showUploadMenu = true },
                        icon = {
                            Icon(
                                imageVector = Icons.Filled.FileUpload,
                                contentDescription = stringResource(R.string.cd_upload_files)
                            )
                        },
                        text = { Text("Upload") },
                        modifier = Modifier.testTag("explore_upload_fab")
                    )
                    DropdownMenu(
                        expanded = showUploadMenu,
                        onDismissRequest = { showUploadMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Photos & Videos") },
                            leadingIcon = { Icon(Icons.Filled.PhotoLibrary, contentDescription = null) },
                            onClick = {
                                showUploadMenu = false
                                onPickPhotosUpload()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Any Files or Docs") },
                            leadingIcon = { Icon(Icons.Filled.FileUpload, contentDescription = null) },
                            onClick = {
                                showUploadMenu = false
                                onPickDocumentsUpload()
                            }
                        )
                    }
                }
            }
        }
    }

    if (showNewFolderDialog) {
        AlertDialog(
            onDismissRequest = { showNewFolderDialog = false },
            title = { Text("Create Folder on SSD") },
            text = {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = { newFolderName = it },
                    label = { Text("Folder name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (newFolderName.isNotBlank()) {
                            onCreateFolder(newFolderName.trim())
                            newFolderName = ""
                            showNewFolderDialog = false
                        }
                    }
                ) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showNewFolderDialog = false }) { Text("Cancel") }
            }
        )
    }

    uiState.previewPayload?.let { payload ->
        ModalBottomSheet(
            onDismissRequest = onDismissPreview,
            modifier = Modifier.testTag("file_preview_sheet")
        ) {
            FilePreviewSheetContent(
                payload = payload,
                pdfBitmap = uiState.previewPdfBitmap,
                usbImageBitmap = uiState.previewImageBitmap,
                streamPfd = uiState.previewStreamPfd,
                pdfPageIndex = uiState.previewPdfPageIndex,
                isLoading = uiState.isPreviewLoading,
                onLoadPdfPage = onLoadPdfPage,
                onComputeSha256 = onComputePreviewSha256,
                onExportToPhone = {
                    onDismissPreview()
                    onExportItemToPhone(payload.item)
                },
                onOpenExternal = { onOpenWithExternalApp(payload.item) }
            )
        }
    }
}

@Composable
private fun ExploreDriveLauncher(
    uiState: DriveVaultUiState,
    onMountSafVolumeClick: () -> Unit,
    onOpenSystemVolume: (SystemStorageVolumeInfo) -> Unit,
    onScanUsbClick: () -> Unit,
    onRequestUsbPermission: (UsbHardwareDevice) -> Unit,
    onOpenVolume: (DriveVolume) -> Unit,
    onOpenReadOnlyPartition: (UsbHardwareDevice, PartitionInfo) -> Unit,
    onUnlockFileVault: (UsbHardwareDevice, PartitionInfo) -> Unit
) {
    val massStorageDevices = uiState.usbDevices.filter { it.isMassStorage }
    val lockedFileVaultParts = massStorageDevices.flatMap { dev ->
        dev.partitions.filter { it.isEncrypted && !it.isFileVaultUnlocked }.map { dev to it }
    }
    val browsableUsbParts = massStorageDevices.flatMap { dev ->
        dev.partitions.filter { it.canBrowseReadOnly }.map { dev to it }
    }
    val mountedSystemVols = uiState.systemRemovableVolumes.filter { it.isMounted }
    val hasDetectedHardware = massStorageDevices.isNotEmpty() ||
        uiState.mountedVolumes.isNotEmpty() ||
        mountedSystemVols.isNotEmpty()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .widthIn(max = 560.dp)
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (uiState.isScanningUsb) {
            CircularProgressIndicator(modifier = Modifier.size(44.dp))
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = "Scanning USB-C SSD Safely...",
                style = MaterialTheme.typography.titleLarge
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Reading partition table and Mac APFS / HFS+ / exFAT folder structure strictly Read-Only.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else if (hasDetectedHardware) {
            Icon(
                imageVector = Icons.Filled.Storage,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(48.dp)
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "Connected SSD Ready",
                style = MaterialTheme.typography.headlineSmall
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Select a connected drive below to view its exact folder structure strictly Read-Only.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(18.dp))

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                uiState.mountedVolumes.forEach { vol ->
                    Button(
                        onClick = { onOpenVolume(vol) },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .testTag("explore_open_vol_${vol.id.hashCode()}")
                    ) {
                        Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Open ${vol.displayName} (${vol.filesystem.displayName})")
                    }
                }

                if (uiState.mountedVolumes.isEmpty()) {
                    browsableUsbParts.forEach { (dev, part) ->
                        Button(
                            onClick = { onOpenReadOnlyPartition(dev, part) },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp)
                                .testTag("explore_open_part_${part.index}")
                        ) {
                            Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Browse ${part.name} (${part.filesystem.displayName})")
                        }
                    }
                }

                massStorageDevices.filter { !it.hasPermission }.forEach { dev ->
                    val label = dev.scsiProduct?.takeIf { it.isNotBlank() } ?: dev.productName
                    Button(
                        onClick = { onRequestUsbPermission(dev) },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .testTag("explore_grant_usb_${dev.deviceId}")
                    ) {
                        Icon(Icons.Filled.Shield, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Connect & Browse $label")
                    }
                }

                lockedFileVaultParts.forEach { (dev, part) ->
                    Button(
                        onClick = { onUnlockFileVault(dev, part) },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .testTag("explore_unlock_fv_${part.index}")
                    ) {
                        Icon(Icons.Filled.Key, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Unlock ${part.name} (FileVault Read-Only)")
                    }
                }

                mountedSystemVols.forEach { sysVol ->
                    FilledTonalButton(
                        onClick = { onOpenSystemVolume(sysVol) },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("explore_open_sys_${sysVol.id.hashCode()}")
                    ) {
                        Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Mount ${sysVol.description} (Writable)")
                    }
                }

                massStorageDevices.filter { it.hasPermission && it.partitions.isEmpty() }.forEach { dev ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = dev.inspectionError
                                    ?: "SSD detected (${dev.productName}), waiting for drive spin-up or USB bridge readiness.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            FilledTonalButton(
                                onClick = onScanUsbClick,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("explore_retry_usb_scan")
                            ) {
                                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Retry SSD Scan")
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onScanUsbClick,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("explore_rescan_usb_btn")
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Scan USB")
                    }
                    OutlinedButton(
                        onClick = onMountSafVolumeClick,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("explore_empty_mount_btn")
                    ) {
                        Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Android Picker")
                    }
                }
            }
        } else {
            Icon(
                imageVector = Icons.Filled.FolderOpen,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(52.dp)
            )
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = "No Drive Open",
                style = MaterialTheme.typography.headlineSmall
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Plug in your Mac APFS, HFS+, or exFAT USB-C SSD to view its exact folder structure strictly Read-Only.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = onScanUsbClick,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("explore_scan_usb_empty_btn")
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Scan USB-C SSD")
                }
                OutlinedButton(
                    onClick = onMountSafVolumeClick,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("explore_empty_mount_btn")
                ) {
                    Text("Open Drive")
                }
            }
        }
    }
}

@Composable
private fun ExplorerViewModeBar(
    selectedMode: ExplorerViewMode,
    onSelectMode: (ExplorerViewMode) -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier.padding(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ExplorerViewMode.entries.forEach { mode ->
                val isSelected = mode == selectedMode
                val icon = when (mode) {
                    ExplorerViewMode.TREE -> Icons.Filled.AccountTree
                    ExplorerViewMode.LIST -> Icons.AutoMirrored.Filled.ViewList
                    ExplorerViewMode.GRID -> Icons.Filled.GridView
                }
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { onSelectMode(mode) }
                        .testTag("view_mode_${mode.name.lowercase()}")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = "${mode.label} view",
                            tint = if (isSelected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = mode.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (isSelected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FileTreeRow(
    row: ExplorerTreeRow,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onToggleExpand: () -> Unit,
    onItemClick: () -> Unit,
    onQuickSaveToPhone: () -> Unit
) {
    val item = row.item
    val indentDp = (row.depth * 18).dp

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = indentDp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onItemClick)
            .testTag("tree_item_${item.name}"),
        shape = RoundedCornerShape(14.dp),
        color = when {
            isSelected -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            row.depth == 0 -> MaterialTheme.colorScheme.surface
            else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (isSelected || row.isExpanded) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isSelectionMode) {
                Checkbox(
                    checked = isSelected,
                    onCheckedChange = { onItemClick() }
                )
            } else if (item.isDirectory) {
                IconButton(
                    onClick = onToggleExpand,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("tree_expand_${item.name}")
                ) {
                    if (row.isLoadingChildren) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(
                            imageVector = if (row.isExpanded) {
                                Icons.Filled.KeyboardArrowDown
                            } else {
                                Icons.AutoMirrored.Filled.KeyboardArrowRight
                            },
                            contentDescription = if (row.isExpanded) "Collapse ${item.name}" else "Expand ${item.name}",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            } else {
                Spacer(modifier = Modifier.width(14.dp))
            }

            FileTypeIconBox(item = item)
            Spacer(modifier = Modifier.width(10.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (item.isDirectory) {
                            when {
                                row.isLoadingChildren -> "Loading..."
                                row.childCount != null -> "${row.childCount} item(s)"
                                else -> "Folder"
                            }
                        } else {
                            formatByteSize(item.sizeBytes)
                        },
                        style = MonoTelemetryStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!item.isDirectory && item.extension.isNotBlank()) {
                        Text(
                            text = item.extension.uppercase(),
                            style = MonoTelemetryStyle,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            if (!isSelectionMode && !item.isDirectory) {
                IconButton(
                    onClick = onQuickSaveToPhone,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("quick_save_tree_${item.name}")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Download,
                        contentDescription = "Save ${item.name} to phone",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun FileListRow(
    item: StorageItem,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onQuickSaveToPhone: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .testTag("file_item_${item.name}"),
        shape = RoundedCornerShape(14.dp),
        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f) else MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isSelectionMode) {
                Checkbox(
                    checked = isSelected,
                    onCheckedChange = { onClick() }
                )
            }
            FileTypeIconBox(item = item)
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (item.isDirectory) "Folder" else formatByteSize(item.sizeBytes),
                        style = MonoTelemetryStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!item.isDirectory && item.extension.isNotBlank()) {
                        Text(
                            text = item.extension.uppercase(),
                            style = MonoTelemetryStyle,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    if (item.lastModifiedMillis > 0) {
                        Text(
                            text = formatShortDate(item.lastModifiedMillis),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            if (!isSelectionMode && !item.isDirectory) {
                IconButton(
                    onClick = onQuickSaveToPhone,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("quick_save_list_${item.name}")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Download,
                        contentDescription = "Save ${item.name} to phone",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun FileGridTile(
    item: StorageItem,
    isSelectionMode: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surface
        ),
        border = BorderStroke(
            width = 1.dp,
            color = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f) else MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!item.isDirectory &&
                item.category == FileCategory.PHOTOS &&
                item.engine == VolumeEngine.SAF &&
                com.example.domain.safety.SafetySentinel.isSafeLocalContentUri(item.uriString)
            ) {
                val context = LocalContext.current
                val thumbnailRequest = remember(item.uriString) {
                    ImageRequest.Builder(context)
                        .data(Uri.parse(item.uriString))
                        .size(256, 256)
                        .crossfade(false)
                        .build()
                }
                AsyncImage(
                    model = thumbnailRequest,
                    contentDescription = item.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(92.dp)
                        .clip(RoundedCornerShape(10.dp))
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(72.dp),
                    contentAlignment = Alignment.Center
                ) {
                    FileTypeIconBox(item = item)
                    if (isSelectionMode) {
                        Checkbox(
                            checked = isSelected,
                            onCheckedChange = { onClick() },
                            modifier = Modifier.align(Alignment.TopEnd)
                        )
                    }
                }
            }
            Text(
                text = item.name,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = if (item.isDirectory) "Folder" else formatByteSize(item.sizeBytes),
                style = MonoTelemetryStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun FilePreviewSheetContent(
    payload: PreviewPayload,
    pdfBitmap: Bitmap?,
    usbImageBitmap: Bitmap?,
    streamPfd: ParcelFileDescriptor?,
    pdfPageIndex: Int,
    isLoading: Boolean,
    onLoadPdfPage: (Int) -> Unit,
    onComputeSha256: () -> Unit,
    onExportToPhone: () -> Unit,
    onOpenExternal: () -> Unit
) {
    val item = payload.item
    var zoomScale by remember { mutableFloatStateOf(1f) }
    val isInlineMedia = (item.category == FileCategory.VIDEOS || item.category == FileCategory.AUDIO) &&
        (
            (item.engine == VolumeEngine.SAF && com.example.domain.safety.SafetySentinel.isSafeLocalContentUri(item.uriString)) ||
                (item.engine == VolumeEngine.USB_RAW_READ_ONLY && streamPfd != null)
            )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            FileTypeIconBox(item = item)
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${formatByteSize(item.sizeBytes)} · ${item.mimeType}",
                    style = MonoTelemetryStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Rich Preview Body (Downsampled RAM-only photo rendering for both SAF and USB APFS/HFS+)
        if (item.engine == VolumeEngine.SAF &&
            item.category == FileCategory.PHOTOS &&
            com.example.domain.safety.SafetySentinel.isSafeLocalContentUri(item.uriString)
        ) {
            val context = LocalContext.current
            val previewRequest = remember(item.uriString) {
                ImageRequest.Builder(context)
                    .data(Uri.parse(item.uriString))
                    .size(1440, 1440)
                    .crossfade(false)
                    .build()
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(260.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .pointerInput(Unit) {
                        detectTransformGestures { _, _, zoom, _ ->
                            zoomScale = (zoomScale * zoom).coerceIn(1f, 4f)
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                AsyncImage(
                    model = previewRequest,
                    contentDescription = item.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(scaleX = zoomScale, scaleY = zoomScale)
                )
            }
        } else if (usbImageBitmap != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(260.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .pointerInput(Unit) {
                        detectTransformGestures { _, _, zoom, _ ->
                            zoomScale = (zoomScale * zoom).coerceIn(1f, 4f)
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Image(
                    bitmap = usbImageBitmap.asImageBitmap(),
                    contentDescription = item.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(scaleX = zoomScale, scaleY = zoomScale)
                )
            }
        } else if (payload.pdfPageCount > 0) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (pdfBitmap != null) {
                    Image(
                        bitmap = pdfBitmap.asImageBitmap(),
                        contentDescription = "PDF page ${pdfPageIndex + 1}",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .clip(RoundedCornerShape(12.dp))
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    IconButton(
                        onClick = { onLoadPdfPage(pdfPageIndex - 1) },
                        enabled = pdfPageIndex > 0
                    ) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Previous page")
                    }
                    Text(
                        text = "Page ${pdfPageIndex + 1} / ${payload.pdfPageCount}",
                        style = MonoTelemetryStyle
                    )
                    IconButton(
                        onClick = { onLoadPdfPage(pdfPageIndex + 1) },
                        enabled = pdfPageIndex < payload.pdfPageCount - 1
                    ) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Next page")
                    }
                }
            }
        } else if (isInlineMedia) {
            InlineMediaPlayerBox(
                item = item,
                streamPfd = streamPfd
            )
        } else if (payload.textContent != null) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 100.dp, max = 260.dp)
            ) {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(12.dp)
                ) {
                    Text(
                        text = payload.textContent.ifEmpty { "(Empty file)" },
                        style = MonoCodeStyle
                    )
                    if (payload.textTruncated) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Preview capped for instant memory safety. Save a verified copy to view all bytes.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        } else if (isLoading && payload.computedSha256 == null) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(
                        text = "Opening read-only stream from SSD...",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        } else {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Info,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "Tap Open With to stream read-only in VLC or another app, or Save to Phone for a SHA-256 verified copy.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // SHA-256 Verification Box
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "Cryptographic Integrity (SHA-256)",
                    style = MaterialTheme.typography.titleSmall
                )
                if (payload.computedSha256 != null) {
                    Text(
                        text = payload.computedSha256,
                        style = MonoTelemetryStyle,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else {
                    OutlinedButton(
                        onClick = onComputeSha256,
                        enabled = !isLoading,
                        modifier = Modifier.testTag("preview_compute_sha256_btn")
                    ) {
                        Icon(Icons.Filled.Fingerprint, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (isLoading) "Hashing..." else "Compute SHA-256 Digest")
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = onExportToPhone,
                modifier = Modifier
                    .weight(1f)
                    .testTag("preview_save_copy_btn")
            ) {
                Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Save to Phone")
            }
            if (!item.isDirectory) {
                FilledTonalButton(
                    onClick = onOpenExternal,
                    modifier = Modifier.testTag("preview_open_external_btn")
                ) {
                    Icon(Icons.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Open With")
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun InlineMediaPlayerBox(
    item: StorageItem,
    streamPfd: ParcelFileDescriptor?
) {
    val context = LocalContext.current
    val isVideo = item.category == FileCategory.VIDEOS
    var isPrepared by remember(item.id, streamPfd) { mutableStateOf(false) }
    var isPlaying by remember(item.id, streamPfd) { mutableStateOf(false) }
    var durationMs by remember(item.id, streamPfd) { mutableIntStateOf(0) }
    var positionMs by remember(item.id, streamPfd) { mutableIntStateOf(0) }
    var errorMessage by remember(item.id, streamPfd) { mutableStateOf<String?>(null) }
    var playerInstance by remember(item.id, streamPfd) { mutableStateOf<MediaPlayer?>(null) }
    var activeHolder by remember(item.id, streamPfd) { mutableStateOf<SurfaceHolder?>(null) }

    DisposableEffect(item.id, streamPfd) {
        val mp = MediaPlayer()
        playerInstance = mp
        mp.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(if (isVideo) AudioAttributes.CONTENT_TYPE_MOVIE else AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        )
        if (isVideo) {
            activeHolder?.let { holder ->
                runCatching {
                    mp.setDisplay(holder)
                    mp.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT)
                }
            }
        }
        mp.setOnPreparedListener { player ->
            durationMs = player.duration.coerceAtLeast(0)
            isPrepared = true
            runCatching {
                if (isVideo) {
                    activeHolder?.let { holder ->
                        player.setDisplay(holder)
                        player.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT)
                    }
                }
                player.start()
                isPlaying = true
            }
        }
        mp.setOnCompletionListener {
            isPlaying = false
            positionMs = durationMs
        }
        mp.setOnErrorListener { _, _, _ ->
            isPrepared = false
            isPlaying = false
            errorMessage = "Built-in player does not support this codec. Tap Open With to stream directly in VLC, or Save to Phone."
            true
        }

        val initOk = runCatching {
            if (item.engine == VolumeEngine.SAF) {
                mp.setDataSource(context, Uri.parse(item.uriString))
            } else if (streamPfd != null) {
                mp.setDataSource(streamPfd.fileDescriptor, 0L, item.sizeBytes)
            } else {
                throw IllegalStateException("Stream unavailable")
            }
            mp.prepareAsync()
            true
        }.getOrDefault(false)

        if (!initOk) {
            errorMessage = "Could not open media stream directly from SSD. Use Save Verified Copy to open locally."
        }

        onDispose {
            playerInstance = null
            runCatching { mp.setDisplay(null) }
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
    }

    LaunchedEffect(isPrepared, isPlaying, playerInstance) {
        while (isPrepared && isPlaying) {
            playerInstance?.let { mp ->
                runCatching { positionMs = mp.currentPosition.coerceAtLeast(0) }
            }
            delay(350L)
        }
    }

    if (errorMessage != null) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = errorMessage!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        return
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("preview_inline_media_player")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (isVideo) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(210.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(androidx.compose.ui.graphics.Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            SurfaceView(ctx).apply {
                                holder.addCallback(object : SurfaceHolder.Callback {
                                    override fun surfaceCreated(holder: SurfaceHolder) {
                                        activeHolder = holder
                                        playerInstance?.let { mp ->
                                            runCatching {
                                                mp.setDisplay(holder)
                                                mp.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT)
                                            }
                                        }
                                    }

                                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

                                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                                        activeHolder = null
                                        playerInstance?.let { mp ->
                                            runCatching { mp.setDisplay(null) }
                                        }
                                    }
                                })
                            }
                        }
                    )
                    if (!isPrepared) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(
                                color = androidx.compose.ui.graphics.Color.White,
                                modifier = Modifier.size(28.dp),
                                strokeWidth = 2.5.dp
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Streaming directly from SSD...",
                                style = MaterialTheme.typography.bodySmall,
                                color = androidx.compose.ui.graphics.Color.White.copy(alpha = 0.85f)
                            )
                        }
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.AudioFile,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(28.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isPrepared) "Direct Read-Only Audio Stream" else "Buffering audio from SSD...",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = "Zero bytes copied to phone storage",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                IconButton(
                    onClick = {
                        val mp = playerInstance ?: return@IconButton
                        if (!isPrepared) return@IconButton
                        runCatching {
                            if (mp.isPlaying) {
                                mp.pause()
                                isPlaying = false
                            } else {
                                mp.start()
                                isPlaying = true
                            }
                        }
                    },
                    enabled = isPrepared,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("preview_media_play_pause")
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (isPlaying) "Pause" else "Play"
                    )
                }

                Slider(
                    value = if (durationMs > 0) positionMs.toFloat().coerceIn(0f, durationMs.toFloat()) else 0f,
                    onValueChange = { target ->
                        positionMs = target.toInt()
                    },
                    onValueChangeFinished = {
                        if (isPrepared && durationMs > 0) {
                            runCatching { playerInstance?.seekTo(positionMs) }
                        }
                    },
                    valueRange = 0f..durationMs.coerceAtLeast(1).toFloat(),
                    enabled = isPrepared && durationMs > 0,
                    modifier = Modifier.weight(1f)
                )

                Text(
                    text = "${formatMediaTime(positionMs)} / ${formatMediaTime(durationMs)}",
                    style = MonoTelemetryStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private fun formatMediaTime(ms: Int): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val hrs = totalSec / 3600
    val mins = (totalSec % 3600) / 60
    val secs = totalSec % 60
    return if (hrs > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
    } else {
        String.format(Locale.US, "%02d:%02d", mins, secs)
    }
}

private fun formatShortDate(millis: Long): String {
    return runCatching {
        SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(millis))
    }.getOrDefault("")
}
