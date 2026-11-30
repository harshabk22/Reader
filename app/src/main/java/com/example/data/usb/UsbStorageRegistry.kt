package com.example.data.usb

import android.content.Context
import android.provider.DocumentsContract
import com.example.data.storage.DriveVaultDocumentsProvider
import com.example.domain.model.UsbHardwareDevice

/**
 * Process-wide coordinator shared between DriveVaultViewModel and DriveVaultDocumentsProvider.
 *
 * Ensures a single UsbMassStorageEngine instance (and its single usbBusMutex) plus the
 * volatile RAM-only FileVault KeyVault are shared across the entire process without
 * USB interface contention or any disk persistence.
 */
object UsbStorageRegistry {

    val ramKeyVault: ApfsRamKeyVault = ApfsRamKeyVault()

    @Volatile
    private var sharedUsbEngine: UsbMassStorageEngine? = null

    @Volatile
    var connectedDevicesSnapshot: List<UsbHardwareDevice> = emptyList()

    @Volatile
    var isIoAbortedProvider: () -> Boolean = { false }

    fun getUsbEngine(context: Context): UsbMassStorageEngine {
        return sharedUsbEngine ?: synchronized(this) {
            sharedUsbEngine ?: UsbMassStorageEngine(
                context = context.applicationContext,
                ramKeyVault = ramKeyVault
            ).also { sharedUsbEngine = it }
        }
    }

    fun updateConnectedDevices(context: Context, devices: List<UsbHardwareDevice>) {
        connectedDevicesSnapshot = devices
        notifyDocumentsProviderChanged(context)
    }

    fun notifyDocumentsProviderChanged(context: Context) {
        runCatching {
            val rootsUri = DocumentsContract.buildRootsUri(DriveVaultDocumentsProvider.AUTHORITY)
            context.applicationContext.contentResolver.notifyChange(rootsUri, null)
        }
    }

    fun wipeVolatileStateForDevice(context: Context, deviceId: Int) {
        sharedUsbEngine?.closeAllProxiesForDevice(deviceId)
        ramKeyVault.lockDevice(deviceId)
        connectedDevicesSnapshot = connectedDevicesSnapshot.filterNot { it.deviceId == deviceId }
        notifyDocumentsProviderChanged(context)
    }

    fun wipeAllVolatileState(context: Context) {
        sharedUsbEngine?.closeAllProxies()
        ramKeyVault.wipeAll()
        sharedUsbEngine?.clearCache()
        notifyDocumentsProviderChanged(context)
    }
}
