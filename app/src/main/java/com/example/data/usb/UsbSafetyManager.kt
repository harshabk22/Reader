package com.example.data.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean

enum class UsbAttachmentState {
    IDLE_NO_DEVICE,
    ATTACHED_LOCKED,
    CONNECTED_READY,
    SAFELY_EJECTED,
    UNEXPECTED_DISCONNECT_PAUSED
}

data class TrackedUsbDevice(
    val deviceId: Int,
    val deviceName: String,
    val displayName: String,
    val vendorId: Int,
    val productId: Int,
    val hasPermission: Boolean,
    val isMassStorage: Boolean,
    val isSafelyEjected: Boolean = false
)

sealed class IoSafetySignal {
    data object Ready : IoSafetySignal()
    data class PauseAndUnmount(
        val deviceId: Int,
        val driveName: String,
        val wasCleanEject: Boolean,
        val timestampMillis: Long = System.currentTimeMillis()
    ) : IoSafetySignal()
}

data class UsbSafetySnapshot(
    val attachmentState: UsbAttachmentState = UsbAttachmentState.IDLE_NO_DEVICE,
    val trackedDevices: List<TrackedUsbDevice> = emptyList(),
    val activePauseReason: String? = null,
    val lastEventTimestampMillis: Long = 0L
) {
    val massStorageCount: Int
        get() = trackedDevices.count { it.isMassStorage }

    val isIoPaused: Boolean
        get() = attachmentState == UsbAttachmentState.UNEXPECTED_DISCONNECT_PAUSED
}

sealed class UsbHardwareEvent {
    data class Attached(val device: UsbDevice) : UsbHardwareEvent()
    data class PermissionResult(val device: UsbDevice, val granted: Boolean) : UsbHardwareEvent()
    data class Detached(
        val device: UsbDevice,
        val driveName: String,
        val wasSafelyEjected: Boolean
    ) : UsbHardwareEvent()
}

/**
 * Centralized hardware watchdog backed by Android's UsbManager.
 *
 * Responsibilities:
 * 1. Tracks real-time USB mass storage attachment, permission, and clean-eject states.
 * 2. Maintains a lock-free AtomicBoolean I/O safety gate (`shouldAbortIo`) checked on every chunk.
 * 3. Broadcasts an immediate `IoSafetySignal.PauseAndUnmount` signal to all active I/O workers
 *    the instant an SSD is unexpectedly disconnected.
 */
class UsbSafetyManager(private val context: Context) {

    private val usbManager: UsbManager? =
        context.getSystemService(Context.USB_SERVICE) as? UsbManager

    private val usbPermissionAction: String = "${context.packageName}.USB_PERMISSION"
    private val ioPauseGate = AtomicBoolean(false)
    private val safelyEjectedIds = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Int, Boolean>())
    private val knownDeviceNames = java.util.concurrent.ConcurrentHashMap<Int, String>()
    private var isReceiverRegistered = false

    private val _snapshot = MutableStateFlow(UsbSafetySnapshot())
    val snapshot: StateFlow<UsbSafetySnapshot> = _snapshot.asStateFlow()

    private val _ioSafetySignal = MutableSharedFlow<IoSafetySignal>(
        replay = 0,
        extraBufferCapacity = 16
    )
    val ioSafetySignal: SharedFlow<IoSafetySignal> = _ioSafetySignal.asSharedFlow()

    private val _hardwareEvents = MutableSharedFlow<UsbHardwareEvent>(
        replay = 0,
        extraBufferCapacity = 16
    )
    val hardwareEvents: SharedFlow<UsbHardwareEvent> = _hardwareEvents.asSharedFlow()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            val device = extractUsbDevice(intent)
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (device != null) handleDeviceAttached(device) else refreshConnectedDevices()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (device != null) handleDeviceDetached(device)
                }
                usbPermissionAction -> {
                    val targetDevice = device ?: usbManager?.deviceList?.values?.firstOrNull {
                        hasMassStorageInterface(it)
                    }
                    if (targetDevice != null && isDevicePresentOnBus(targetDevice)) {
                        // Always verify actual kernel grant via UsbManager rather than trusting broadcast extras alone
                        val granted = runCatching { usbManager?.hasPermission(targetDevice) == true }
                            .getOrDefault(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
                        handlePermissionResult(targetDevice, granted)
                    }
                }
            }
        }
    }

    /**
     * Fast lock-free check invoked inside every chunk read/write/verify loop.
     */
    fun isIoPausedOrAborted(): Boolean = ioPauseGate.get()

    fun startMonitoring() {
        if (!isReceiverRegistered) {
            val systemFilter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            ContextCompat.registerReceiver(
                context,
                receiver,
                systemFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            // On Android 14/15 OEM ROMs (OxygenOS/ColorOS/OneUI), SystemUI dispatches the USB permission
            // PendingIntent across processes; RECEIVER_EXPORTED ensures delivery while kernel hasPermission() verifies authenticity.
            val permFilter = IntentFilter(usbPermissionAction)
            ContextCompat.registerReceiver(
                context,
                permissionReceiver,
                permFilter,
                ContextCompat.RECEIVER_EXPORTED
            )
            isReceiverRegistered = true
        }
        refreshConnectedDevices()
    }

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != usbPermissionAction) return
            val device = extractUsbDevice(intent) ?: usbManager?.deviceList?.values?.firstOrNull {
                hasMassStorageInterface(it)
            }
            if (device != null && isDevicePresentOnBus(device)) {
                val granted = runCatching { usbManager?.hasPermission(device) == true }
                    .getOrDefault(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
                handlePermissionResult(device, granted)
            }
        }
    }

    fun stopMonitoring() {
        if (isReceiverRegistered) {
            runCatching { context.unregisterReceiver(receiver) }
            runCatching { context.unregisterReceiver(permissionReceiver) }
            isReceiverRegistered = false
        }
    }

    fun refreshConnectedDevices(): List<TrackedUsbDevice> {
        val manager = usbManager ?: return emptyList()
        val rawDevices = runCatching { manager.deviceList.values.toList() }.getOrDefault(emptyList())
        val tracked = rawDevices.map { dev ->
            val label = resolveFriendlyDeviceName(dev)
            knownDeviceNames[dev.deviceId] = label
            TrackedUsbDevice(
                deviceId = dev.deviceId,
                deviceName = dev.deviceName,
                displayName = label,
                vendorId = dev.vendorId,
                productId = dev.productId,
                hasPermission = runCatching { manager.hasPermission(dev) }.getOrDefault(false),
                isMassStorage = hasMassStorageInterface(dev),
                isSafelyEjected = dev.deviceId in safelyEjectedIds
            )
        }.sortedByDescending { it.isMassStorage }

        val storageDevices = tracked.filter { it.isMassStorage }
        val nextState = when {
            ioPauseGate.get() && storageDevices.isEmpty() -> UsbAttachmentState.UNEXPECTED_DISCONNECT_PAUSED
            storageDevices.isEmpty() -> UsbAttachmentState.IDLE_NO_DEVICE
            storageDevices.all { it.isSafelyEjected } -> UsbAttachmentState.SAFELY_EJECTED
            storageDevices.any { it.hasPermission } -> UsbAttachmentState.CONNECTED_READY
            else -> UsbAttachmentState.ATTACHED_LOCKED
        }

        _snapshot.update { current ->
            current.copy(
                attachmentState = nextState,
                trackedDevices = tracked,
                lastEventTimestampMillis = System.currentTimeMillis()
            )
        }
        return tracked
    }

    fun handleDeviceAttached(device: UsbDevice) {
        safelyEjectedIds.remove(device.deviceId)
        val label = resolveFriendlyDeviceName(device)
        knownDeviceNames[device.deviceId] = label

        // A freshly attached drive clears any prior disconnect pause gate
        clearPauseUnmountGate()
        refreshConnectedDevices()
        _hardwareEvents.tryEmit(UsbHardwareEvent.Attached(device))
    }

    fun handlePermissionResult(device: UsbDevice, granted: Boolean) {
        refreshConnectedDevices()
        _hardwareEvents.tryEmit(UsbHardwareEvent.PermissionResult(device, granted))
    }

    /**
     * Immediately flips the atomic I/O safety gate and emits `IoSafetySignal.PauseAndUnmount`
     * whenever a USB SSD is detached unexpectedly.
     */
    fun handleDeviceDetached(device: UsbDevice) {
        val driveName = knownDeviceNames.remove(device.deviceId) ?: resolveFriendlyDeviceName(device)
        val wasCleanEject = safelyEjectedIds.remove(device.deviceId)
        val timestamp = System.currentTimeMillis()

        // Immediately signal all running I/O operations to pause & unmount safely
        triggerImmediatePauseAndUnmount(
            deviceId = device.deviceId,
            driveName = driveName,
            wasCleanEject = wasCleanEject,
            timestampMillis = timestamp
        )

        _hardwareEvents.tryEmit(
            UsbHardwareEvent.Detached(
                device = device,
                driveName = driveName,
                wasSafelyEjected = wasCleanEject
            )
        )
    }

    /**
     * Testable & directly invocable trigger when either USB BroadcastReceiver OR an underlying I/O pipe
     * detects a sudden SSD disconnect.
     */
    fun triggerImmediatePauseAndUnmount(
        deviceId: Int,
        driveName: String,
        wasCleanEject: Boolean,
        timestampMillis: Long = System.currentTimeMillis()
    ) {
        if (!wasCleanEject) {
            ioPauseGate.set(true)
        }

        val remainingTracked = _snapshot.value.trackedDevices.filterNot { it.deviceId == deviceId }
        val newState = when {
            !wasCleanEject -> UsbAttachmentState.UNEXPECTED_DISCONNECT_PAUSED
            remainingTracked.any { it.isMassStorage } -> UsbAttachmentState.CONNECTED_READY
            else -> UsbAttachmentState.IDLE_NO_DEVICE
        }

        _snapshot.value = UsbSafetySnapshot(
            attachmentState = newState,
            trackedDevices = remainingTracked,
            activePauseReason = if (!wasCleanEject) {
                "Immediate Pause & Unmount triggered: $driveName disconnected unexpectedly."
            } else {
                null
            },
            lastEventTimestampMillis = timestampMillis
        )

        _ioSafetySignal.tryEmit(
            IoSafetySignal.PauseAndUnmount(
                deviceId = deviceId,
                driveName = driveName,
                wasCleanEject = wasCleanEject,
                timestampMillis = timestampMillis
            )
        )
    }

    fun markDeviceSafelyEjected(deviceId: Int) {
        safelyEjectedIds.add(deviceId)
        _snapshot.update { current ->
            val updated = current.trackedDevices.map {
                if (it.deviceId == deviceId) it.copy(isSafelyEjected = true) else it
            }
            val allEjected = updated.filter { it.isMassStorage }.all { it.isSafelyEjected }
            current.copy(
                attachmentState = if (allEjected && updated.any { it.isMassStorage }) {
                    UsbAttachmentState.SAFELY_EJECTED
                } else {
                    current.attachmentState
                },
                trackedDevices = updated,
                lastEventTimestampMillis = System.currentTimeMillis()
            )
        }
    }

    fun isDeviceMarkedSafelyEjected(deviceId: Int): Boolean = deviceId in safelyEjectedIds

    fun clearPauseUnmountGate() {
        ioPauseGate.set(false)
        _ioSafetySignal.tryEmit(IoSafetySignal.Ready)
        _snapshot.update { current ->
            val nextState = if (current.attachmentState == UsbAttachmentState.UNEXPECTED_DISCONNECT_PAUSED) {
                if (current.massStorageCount > 0) UsbAttachmentState.CONNECTED_READY
                else UsbAttachmentState.IDLE_NO_DEVICE
            } else {
                current.attachmentState
            }
            current.copy(
                attachmentState = nextState,
                activePauseReason = null,
                lastEventTimestampMillis = System.currentTimeMillis()
            )
        }
    }

    fun requestUsbPermission(deviceId: Int): Boolean {
        val manager = usbManager ?: return false
        val device = runCatching {
            manager.deviceList.values.firstOrNull { it.deviceId == deviceId }
        }.getOrNull() ?: return false

        val permIntent = Intent(usbPermissionAction).apply { setPackage(context.packageName) }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pending = PendingIntent.getBroadcast(context, device.deviceId, permIntent, flags)
        manager.requestPermission(device, pending)
        return true
    }

    fun getPermissionAction(): String = usbPermissionAction

    fun isDevicePresentOnBus(device: UsbDevice): Boolean {
        val manager = usbManager ?: return false
        return runCatching {
            manager.deviceList.values.any { it.deviceId == device.deviceId }
        }.getOrDefault(false)
    }

    fun extractUsbDevice(intent: Intent?): UsbDevice? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    private fun hasMassStorageInterface(device: UsbDevice): Boolean {
        for (i in 0 until device.interfaceCount) {
            if (device.getInterface(i).interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE) {
                return true
            }
        }
        return false
    }

    private fun resolveFriendlyDeviceName(device: UsbDevice): String {
        val prod = runCatching { device.productName }.getOrNull()?.trim()
        if (!prod.isNullOrBlank()) return prod
        val mfg = runCatching { device.manufacturerName }.getOrNull()?.trim()
        if (!mfg.isNullOrBlank()) return "$mfg SSD"
        return "USB-C SSD (${device.deviceId})"
    }
}
