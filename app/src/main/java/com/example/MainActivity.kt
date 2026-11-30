package com.example

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.domain.model.StorageItem
import com.example.domain.model.ThemeMode
import com.example.domain.safety.SafetySentinel
import com.example.ui.DriveVaultApp
import com.example.ui.theme.DriveVaultTheme
import com.example.viewmodel.DriveVaultViewModel

class MainActivity : ComponentActivity() {

    private val viewModel: DriveVaultViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Hide SSD filenames and previews in Android's App Switcher / Recents screen automatically (Android 13+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setRecentsScreenshotEnabled(false)
        }

        // Forward USB_DEVICE_ATTACHED launch intents directly to UsbSafetyManager
        viewModel.handleUsbLaunchIntent(intent)

        setContent {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            val systemDark = isSystemInDarkTheme()
            val darkTheme = when (uiState.safetySettings.themeMode) {
                ThemeMode.SYSTEM -> systemDark
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }

            // Keep status & navigation bar icons readable whenever user switches Light/Dark theme
            DisposableEffect(darkTheme) {
                enableEdgeToEdge(
                    statusBarStyle = if (darkTheme) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    },
                    navigationBarStyle = if (darkTheme) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    }
                )
                onDispose {}
            }

            // Sync FLAG_KEEP_SCREEN_ON during active transfers to prevent Android deep sleep USB dropouts
            LaunchedEffect(uiState.shouldKeepScreenOn) {
                if (uiState.shouldKeepScreenOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            // Optional strict screenshot & screen-recording blocker (FLAG_SECURE)
            LaunchedEffect(uiState.safetySettings.blockScreenshots) {
                if (uiState.safetySettings.blockScreenshots) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                }
            }

            // SAF Volume Tree Picker (zero restricted permissions)
            val openTreeLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocumentTree()
            ) { treeUri ->
                if (treeUri != null) viewModel.mountSafVolume(treeUri)
            }

            // Direct-to-SSD-Root launcher via StorageVolume.createOpenDocumentTreeIntent() (Android 10+)
            val openDirectVolumeLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.StartActivityForResult()
            ) { result ->
                val treeUri = result.data?.data
                if (treeUri != null) viewModel.mountSafVolume(treeUri)
            }

            // Play-compliant Android Photo Picker for Photos & Videos upload
            val photoPickerLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.PickMultipleVisualMedia()
            ) { uris ->
                if (uris.isNotEmpty()) viewModel.uploadFilesToActiveVolume(uris)
            }

            // Multi-document SAF picker for any file type upload
            val uploadDocumentsLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenMultipleDocuments()
            ) { uris ->
                if (uris.isNotEmpty()) viewModel.uploadFilesToActiveVolume(uris)
            }

            // Multi-document SAF picker directly into Local Staging Outbox
            val stageOutboxLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenMultipleDocuments()
            ) { uris ->
                if (uris.isNotEmpty()) viewModel.stageFilesToOutbox(uris)
            }

            // Save Verified Copy to Phone destination picker (state stored in ViewModel to survive rotation)
            val exportDocumentLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.CreateDocument("*/*")
            ) { destUri ->
                viewModel.completePendingExport(destUri)
            }

            // Pick a Phone folder to save multiple SSD files or folders (zero restricted permissions)
            val exportFolderTreeLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.OpenDocumentTree()
            ) { phoneTreeUri ->
                viewModel.completePendingBatchExport(phoneTreeUri)
            }

            DriveVaultTheme(themeMode = uiState.safetySettings.themeMode) {
                DriveVaultApp(
                    uiState = uiState,
                    viewModel = viewModel,
                    onMountSafVolumeClick = {
                        // If Android OS already sees a mounted removable USB drive, jump straight to its root
                        val mountedRemovable = uiState.systemRemovableVolumes.firstOrNull { it.isMounted }
                        val directIntent = mountedRemovable?.let { viewModel.createOpenTreeIntentForSystemVolume(it.id) }
                        if (directIntent != null) {
                            runCatching { openDirectVolumeLauncher.launch(directIntent) }
                                .onFailure {
                                    runCatching { openTreeLauncher.launch(null) }
                                        .onFailure { viewModel.showMessage("Could not open Android file picker.") }
                                }
                        } else {
                            runCatching { openTreeLauncher.launch(null) }
                                .onFailure { viewModel.showMessage("Could not open Android file picker.") }
                        }
                    },
                    onOpenSystemVolume = { sysVol ->
                        val directIntent = viewModel.createOpenTreeIntentForSystemVolume(sysVol.id)
                        if (directIntent != null) {
                            runCatching { openDirectVolumeLauncher.launch(directIntent) }
                                .onFailure {
                                    runCatching { openTreeLauncher.launch(null) }
                                        .onFailure { viewModel.showMessage("Could not open Android file picker.") }
                                }
                        } else {
                            runCatching { openTreeLauncher.launch(null) }
                                .onFailure { viewModel.showMessage("Could not open Android file picker.") }
                        }
                    },
                    onRequestUsbPermission = { hwDev -> viewModel.requestUsbPermission(hwDev.deviceId) },
                    onPickPhotosForUpload = {
                        runCatching {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                            )
                        }.onFailure {
                            uploadDocumentsLauncher.launch(arrayOf("image/*", "video/*"))
                        }
                    },
                    onPickDocumentsForUpload = {
                        runCatching { uploadDocumentsLauncher.launch(arrayOf("*/*")) }
                            .onFailure { viewModel.showMessage("Could not open document picker.") }
                    },
                    onStageFilesPicker = {
                        runCatching { stageOutboxLauncher.launch(arrayOf("*/*")) }
                            .onFailure { viewModel.showMessage("Could not open file picker.") }
                    },
                    onExportItemToPhone = { item ->
                        viewModel.setPendingExportItem(item)
                        runCatching { exportDocumentLauncher.launch(item.name) }
                            .onFailure {
                                viewModel.completePendingExport(null)
                                viewModel.showMessage("Could not open save picker on this device.")
                            }
                    },
                    onExportSelectedToPhone = {
                        if (viewModel.prepareBatchExportSelected()) {
                            runCatching { exportFolderTreeLauncher.launch(null) }
                                .onFailure {
                                    viewModel.completePendingBatchExport(null)
                                    viewModel.showMessage("Could not open phone folder picker.")
                                }
                        }
                    },
                    onOpenWithExternalApp = { item -> openWithSystemViewer(item) },
                    onOpenAndroidStorageSettings = { openDeviceStorageSettings() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.onAppResumed()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        viewModel.handleUsbLaunchIntent(intent)
    }

    private fun openDeviceStorageSettings() {
        val candidates = listOf(
            Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
            Settings.ACTION_MEMORY_CARD_SETTINGS,
            Settings.ACTION_SETTINGS
        )
        for (action in candidates) {
            val opened = runCatching { startActivity(Intent(action)) }.isSuccess
            if (opened) return
        }
        viewModel.showMessage("Open your phone's Settings > Storage to unmount external drives.")
    }

    private fun openWithSystemViewer(item: StorageItem) {
        val resolvedUri = viewModel.resolveExternalReadOnlyUri(item)
        if (resolvedUri == null || !SafetySentinel.isSafeLocalContentUri(resolvedUri.toString())) {
            viewModel.showMessage("Only local storage files can be opened directly. Tap Save Verified Copy instead.")
            return
        }
        val opened = runCatching {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(resolvedUri, item.mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(viewIntent, "Open ${item.name}"))
        }.isSuccess
        if (!opened) {
            viewModel.showMessage("No app found to open ${item.name}. Tap Save Verified Copy instead.")
        }
    }
}
