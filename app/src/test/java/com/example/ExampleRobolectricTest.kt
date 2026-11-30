package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.DriveVaultDatabase
import com.example.data.local.DriveVaultLocalRepository
import com.example.data.local.SafetyIncidentEntity
import com.example.data.local.TransferRecordEntity
import com.example.data.usb.IoSafetySignal
import com.example.data.usb.UsbAttachmentState
import com.example.data.usb.UsbSafetyManager
import com.example.domain.model.DisconnectSeverity
import com.example.domain.model.TransferDirection
import com.example.domain.model.TransferStatus
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExampleRobolectricTest {

    @Test
    fun `app name matches DriveVault branding`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("DriveVault", context.getString(R.string.app_name))
        val safetyManager = UsbSafetyManager(context)
        assertEquals("${context.packageName}.USB_PERMISSION", safetyManager.getPermissionAction())
    }

    @Test
    fun `UsbSafetyManager triggers immediate PauseAndUnmount signal on unexpected disconnect`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val safetyManager = UsbSafetyManager(context)

        assertFalse(safetyManager.isIoPausedOrAborted())
        assertEquals(UsbAttachmentState.IDLE_NO_DEVICE, safetyManager.snapshot.value.attachmentState)

        val signalDeferred = async { safetyManager.ioSafetySignal.first() }
        testScheduler.runCurrent()

        safetyManager.triggerImmediatePauseAndUnmount(
            deviceId = 101,
            driveName = "Samsung T7 Shield",
            wasCleanEject = false
        )

        val receivedSignal = signalDeferred.await()
        assertTrue(receivedSignal is IoSafetySignal.PauseAndUnmount)
        val pauseSignal = receivedSignal as IoSafetySignal.PauseAndUnmount
        assertEquals(101, pauseSignal.deviceId)
        assertEquals("Samsung T7 Shield", pauseSignal.driveName)
        assertFalse(pauseSignal.wasCleanEject)
        assertTrue(safetyManager.isIoPausedOrAborted())
        assertEquals(UsbAttachmentState.UNEXPECTED_DISCONNECT_PAUSED, safetyManager.snapshot.value.attachmentState)

        // Resetting clears the I/O pause gate cleanly
        safetyManager.clearPauseUnmountGate()
        assertFalse(safetyManager.isIoPausedOrAborted())
        assertEquals(UsbAttachmentState.IDLE_NO_DEVICE, safetyManager.snapshot.value.attachmentState)
    }

    @Test
    fun `UsbSafetyManager allows clean disconnect without tripping emergency pause gate`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val safetyManager = UsbSafetyManager(context)

        safetyManager.markDeviceSafelyEjected(202)
        assertTrue(safetyManager.isDeviceMarkedSafelyEjected(202))

        val signalDeferred = async { safetyManager.ioSafetySignal.first() }
        testScheduler.runCurrent()

        safetyManager.triggerImmediatePauseAndUnmount(
            deviceId = 202,
            driveName = "Crucial X9 Pro",
            wasCleanEject = true
        )

        val received = signalDeferred.await() as IoSafetySignal.PauseAndUnmount
        assertTrue(received.wasCleanEject)
        assertFalse(safetyManager.isIoPausedOrAborted())
        assertEquals(UsbAttachmentState.IDLE_NO_DEVICE, safetyManager.snapshot.value.attachmentState)
    }

    @Test
    fun `room crash recovery detects unfinished transfer journals and logs disconnect incidents`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, DriveVaultDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = DriveVaultLocalRepository(db)
            val id = repo.beginTransferJournal(
                TransferRecordEntity(
                    fileName = "RawShoot.dng",
                    tempArtifactName = ".RawShoot.dng.9912.ssdvault.tmp",
                    volumeId = "content://ssd",
                    volumeName = "AndroidShare",
                    direction = TransferDirection.UPLOAD_TO_SSD.name,
                    totalBytes = 42_000_000L,
                    transferredBytes = 12_000_000L,
                    averageSpeedBytesPerSec = 30_000_000L,
                    sourceSha256 = null,
                    destinationSha256 = null,
                    status = TransferStatus.IN_PROGRESS.name,
                    detailMessage = "Streaming..."
                )
            )
            assertTrue(id > 0)

            val crashed = repo.findCrashedTransferJournals()
            assertEquals(1, crashed.size)
            assertEquals("RawShoot.dng", crashed.first().fileName)

            repo.logSafetyIncident(
                SafetyIncidentEntity(
                    severity = DisconnectSeverity.CRITICAL_MID_TRANSFER.name,
                    driveName = "AndroidShare",
                    headline = "Drive Unplugged Mid-Transfer",
                    summary = "Isolated .ssdvault.tmp kept existing files safe.",
                    interruptedFile = "RawShoot.dng",
                    orphanTempFile = ".RawShoot.dng.9912.ssdvault.tmp",
                    autoRequeuedCount = 1
                )
            )
            val incidents = repo.safetyIncidents.first()
            assertEquals(1, incidents.size)
            assertEquals(DisconnectSeverity.CRITICAL_MID_TRANSFER.name, incidents.first().severity)
        } finally {
            db.close()
        }
    }

    @Test
    fun `merged manifest declares zero network or tracking permissions`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        @Suppress("DEPRECATION")
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            android.content.pm.PackageManager.GET_PERMISSIONS
        )
        val requested = pkgInfo.requestedPermissions?.toSet() ?: emptySet()

        assertFalse("INTERNET must never be present", "android.permission.INTERNET" in requested)
        assertFalse("ACCESS_NETWORK_STATE must never be present", "android.permission.ACCESS_NETWORK_STATE" in requested)
        assertFalse("ACCESS_WIFI_STATE must never be present", "android.permission.ACCESS_WIFI_STATE" in requested)
        assertFalse("AD_ID must never be present", "com.google.android.gms.permission.AD_ID" in requested)
    }

    @Test
    fun `DriveVaultApplication enforces RAM-only Coil image previews and blocks outbound HTTP`() {
        val app = ApplicationProvider.getApplicationContext<Context>() as DriveVaultApplication
        val loader = app.newImageLoader()
        assertEquals(null, loader.diskCache)

        val request = okhttp3.Request.Builder().url("https://example.com/private.jpg").build()
        val call = DriveVaultApplication.OfflineBlockingCallFactory.newCall(request)
        var blocked = false
        try {
            call.execute()
        } catch (_: java.io.IOException) {
            blocked = true
        }
        assertTrue("Offline call factory must hard-block outbound network requests", blocked)
    }

    @Test
    fun `SafetySentinel blocks path traversal names and non-content URIs`() {
        assertEquals("etc_passwd", com.example.domain.safety.SafetySentinel.sanitizeEntryName("../../etc/passwd"))
        assertEquals("Untitled", com.example.domain.safety.SafetySentinel.sanitizeEntryName(".."))
        assertEquals("report_final.pdf", com.example.domain.safety.SafetySentinel.sanitizeEntryName("report/final.pdf"))

        assertTrue(com.example.domain.safety.SafetySentinel.isSafeLocalContentUri("content://com.android.externalstorage.documents/document/1234-5678%3Aphoto.jpg"))
        assertFalse(com.example.domain.safety.SafetySentinel.isSafeLocalContentUri("https://example.com/photo.jpg"))
        assertFalse(com.example.domain.safety.SafetySentinel.isSafeLocalContentUri("http://127.0.0.1/leak"))
        assertFalse(com.example.domain.safety.SafetySentinel.isSafeLocalContentUri("file:///etc/passwd"))
        assertFalse(com.example.domain.safety.SafetySentinel.isSafeLocalContentUri("javascript:alert(1)"))
    }

    @Test
    fun `DriveVaultDocumentsProvider advertises Read-Only Mac APFS roots and rejects write open modes`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fakeMacDevice = com.example.domain.model.UsbHardwareDevice(
            deviceId = 77,
            deviceName = "/dev/bus/usb/001/002",
            vendorId = 0x0781,
            productId = 0x5588,
            manufacturerName = "SanDisk",
            productName = "Extreme Pro Mac SSD",
            serialNumber = null,
            maxPowerMa = 400,
            usbVersionLabel = "USB 3.x",
            hasPermission = true,
            isMassStorage = true,
            partitions = listOf(
                com.example.domain.model.PartitionInfo(
                    index = 0,
                    name = "Macintosh Data",
                    typeGuid = "7C3457EF-0000-11AA-AA11-00306543ECAC",
                    filesystem = com.example.domain.model.FilesystemType.APFS,
                    startLba = 40L,
                    sectorCount = 1_000_000L,
                    sizeBytes = 512_000_000L,
                    canBrowseReadOnly = true,
                    apfsVolumeOmapOid = 4L,
                    apfsRootTreeOid = 2001L
                )
            )
        )
        com.example.data.usb.UsbStorageRegistry.connectedDevicesSnapshot = listOf(fakeMacDevice)

        val providerInfo = context.packageManager.resolveContentProvider(
            com.example.data.storage.DriveVaultDocumentsProvider.AUTHORITY,
            0
        ) ?: error("DriveVaultDocumentsProvider not registered in AndroidManifest.xml")
        assertTrue(providerInfo.exported)
        assertTrue(providerInfo.grantUriPermissions)
        assertEquals(android.Manifest.permission.MANAGE_DOCUMENTS, providerInfo.readPermission)
        assertEquals(android.Manifest.permission.MANAGE_DOCUMENTS, providerInfo.writePermission)

        val provider = org.robolectric.Robolectric
            .buildContentProvider(com.example.data.storage.DriveVaultDocumentsProvider::class.java)
            .create(providerInfo)
            .get()

        val rootsCursor = provider.queryRoots(null)
        try {
            assertEquals(1, rootsCursor.count)
            assertTrue(rootsCursor.moveToFirst())
            val titleIdx = rootsCursor.getColumnIndexOrThrow(android.provider.DocumentsContract.Root.COLUMN_TITLE)
            val flagsIdx = rootsCursor.getColumnIndexOrThrow(android.provider.DocumentsContract.Root.COLUMN_FLAGS)
            assertEquals("Macintosh Data (DriveVault)", rootsCursor.getString(titleIdx))
            val flags = rootsCursor.getInt(flagsIdx)
            assertEquals(android.provider.DocumentsContract.Root.FLAG_LOCAL_ONLY, flags)
            assertEquals(0, flags and android.provider.DocumentsContract.Root.FLAG_SUPPORTS_CREATE)
        } finally {
            rootsCursor.close()
        }

        // Attempting to open any document in write mode MUST throw SecurityException
        var writeBlocked = false
        try {
            provider.openDocument("entry:77:0:20:200:1024:0:0:-1:0:Tm90ZXMudHh0", "w", null)
        } catch (_: SecurityException) {
            writeBlocked = true
        }
        assertTrue("DocumentsProvider must strictly reject write modes", writeBlocked)

        com.example.data.usb.UsbStorageRegistry.connectedDevicesSnapshot = emptyList()
    }
}

