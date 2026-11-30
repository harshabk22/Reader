package com.example.data.usb

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import com.example.domain.model.FilesystemType
import com.example.domain.model.PartitionInfo
import com.example.domain.model.StorageItem
import com.example.domain.model.TransferPhase
import com.example.domain.model.UsbHardwareDevice
import com.example.domain.model.VolumeEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * Self-cleaning handle for a strictly READ-ONLY seekable kernel FUSE ParcelFileDescriptor
 * backed directly by APFS or HFS+ USB-OTG extents (zero bytes written to phone storage).
 */
class UsbProxyHandle(
    val pfd: ParcelFileDescriptor,
    private val cleanup: () -> Unit
) : Closeable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { pfd.close() }
            runCatching { cleanup() }
        }
    }
}

/**
 * Android USB Host SCSI Bulk-Only Transport (BOT) Engine.
 *
 * SAFETY ARCHITECTURE:
 * - All inspection, browsing, preview, streaming, and DocumentsProvider access are strictly READ-ONLY.
 * - SCSI WRITE(10/16) and SYNCHRONIZE CACHE(10) are private and exclusively reachable through
 *   ApfsCowWriteEngine after passing every mandatory APFS CoW Pre-Flight guardrail.
 */
class UsbMassStorageEngine(
    private val context: Context,
    private val ramKeyVault: ApfsRamKeyVault = UsbStorageRegistry.ramKeyVault
) {

    private val usbManager: UsbManager? =
        context.getSystemService(Context.USB_SERVICE) as? UsbManager

    private val storageManager: StorageManager? =
        context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager

    // Serializes raw USB Host claimInterface / SCSI BOT commands so concurrent Tree expansions never collide
    private val usbBusMutex = Mutex()

    // Thread-safe CBW tag counter shared between usbBusMutex coroutines and FUSE proxy HandlerThreads
    private val cbwTagCounter = AtomicInteger(0x1000)

    // Tracks open seekable FUSE proxy handles per USB device so eject/unplug/CoW writes release them immediately
    private val activeProxyHandles = ConcurrentHashMap<Int, CopyOnWriteArrayList<UsbProxyHandle>>()

    // Volatile RAM-only LRU cache for read-only metadata/directory sectors (~4 MB max; cleared on unplug & privacy wipe)
    private val sectorCache = object : LinkedHashMap<String, ByteArray>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean = size > 1024
    }

    fun clearCache() {
        synchronized(sectorCache) {
            sectorCache.clear()
        }
    }

    fun closeAllProxiesForDevice(deviceId: Int) {
        val handles = activeProxyHandles.remove(deviceId) ?: return
        handles.forEach { runCatching { it.close() } }
    }

    fun closeAllProxies() {
        activeProxyHandles.keys.toList().forEach { closeAllProxiesForDevice(it) }
    }

    private fun registerProxyHandle(deviceId: Int, handle: UsbProxyHandle) {
        activeProxyHandles.computeIfAbsent(deviceId) { CopyOnWriteArrayList() }.add(handle)
    }

    private fun unregisterProxyHandle(deviceId: Int, handle: UsbProxyHandle) {
        activeProxyHandles[deviceId]?.remove(handle)
    }

    fun scanConnectedDevices(): List<UsbHardwareDevice> {
        val manager = usbManager ?: return emptyList()
        val rawMap = runCatching { manager.deviceList }.getOrDefault(emptyMap())
        return rawMap.values.map { device ->
            val massStorageInterface = findMassStorageInterface(device)
            val maxPowerMa = if (device.configurationCount > 0) {
                runCatching { device.getConfiguration(0).maxPower }.getOrDefault(0)
            } else 0
            val hasPerm = runCatching { manager.hasPermission(device) }.getOrDefault(false)
            UsbHardwareDevice(
                deviceId = device.deviceId,
                deviceName = device.deviceName,
                vendorId = device.vendorId,
                productId = device.productId,
                manufacturerName = runCatching { device.manufacturerName }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: "USB-C Storage Controller",
                productName = runCatching { device.productName }.getOrNull()?.takeIf { it.isNotBlank() }
                    ?: "External SSD (${device.deviceId})",
                serialNumber = if (hasPerm) runCatching { device.serialNumber }.getOrNull() else null,
                maxPowerMa = maxPowerMa,
                usbVersionLabel = inferUsbSpeedLabel(device),
                hasPermission = hasPerm,
                isMassStorage = massStorageInterface != null
            )
        }.sortedByDescending { it.isMassStorage }
    }

    fun findAndroidUsbDevice(deviceId: Int): UsbDevice? {
        return runCatching { usbManager?.deviceList?.values?.firstOrNull { it.deviceId == deviceId } }.getOrNull()
    }

    suspend fun inspectDeviceReadOnly(device: UsbDevice): UsbHardwareDevice = withContext(Dispatchers.IO) {
        usbBusMutex.withLock { inspectDeviceReadOnlyLocked(device) }
    }

    private fun inspectDeviceReadOnlyLocked(device: UsbDevice): UsbHardwareDevice {
        val base = scanConnectedDevices().firstOrNull { it.deviceId == device.deviceId }
            ?: UsbHardwareDevice(
                deviceId = device.deviceId,
                deviceName = device.deviceName,
                vendorId = device.vendorId,
                productId = device.productId,
                manufacturerName = device.manufacturerName ?: "USB Storage",
                productName = device.productName ?: "External SSD",
                serialNumber = null,
                maxPowerMa = 0,
                usbVersionLabel = inferUsbSpeedLabel(device),
                hasPermission = false,
                isMassStorage = findMassStorageInterface(device) != null
            )

        val manager = usbManager ?: return base.copy(inspectionError = "USB Host service unavailable.")
        if (!manager.hasPermission(device)) {
            return base.copy(inspectionError = "Tap Grant USB Access to inspect partitions read-only.")
        }

        val usbInterface = findMassStorageInterface(device)
            ?: return base.copy(inspectionError = "Device does not expose USB Mass Storage (Bulk-Only Transport).")

        val endpoints = findBulkEndpoints(usbInterface)
            ?: return base.copy(inspectionError = "Bulk IN/OUT endpoints not found on USB interface.")

        val connection = manager.openDevice(device)
            ?: return base.copy(inspectionError = "Could not open USB device handle.")

        return try {
            if (!claimAndPrepareBotInterface(connection, usbInterface, endpoints, warmupUnitReady = true)) {
                return base.copy(inspectionError = "USB interface is currently busy with Android OS mount.")
            }

            // 2. SCSI INQUIRY (0x12)
            val inquiryData = sendScsiReadCommand(
                connection,
                endpoints,
                byteArrayOf(0x12, 0, 0, 0, 36, 0),
                36
            )
            val scsiVendor = inquiryData?.takeIf { it.size >= 16 }?.let {
                String(it, 8, 8, Charsets.US_ASCII).trim()
            }
            val scsiProduct = inquiryData?.takeIf { it.size >= 32 }?.let {
                String(it, 16, 16, Charsets.US_ASCII).trim()
            }

            // 3. SCSI READ CAPACITY(10) (0x25), falling back to READ CAPACITY(16) (0x9E) for >2 TB drives
            val capData = sendScsiReadCommand(
                connection,
                endpoints,
                byteArrayOf(0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0),
                8
            )
            var blockSize = 512
            var totalCapacity = 0L
            if (capData != null && capData.size >= 8) {
                val capBuf = ByteBuffer.wrap(capData).order(ByteOrder.BIG_ENDIAN)
                val lastLba32 = capBuf.getInt(0).toLong() and 0xFFFFFFFFL
                val reportedBlockSize = capBuf.getInt(4)
                if (reportedBlockSize in 512..4096) blockSize = reportedBlockSize
                if (lastLba32 == 0xFFFFFFFFL) {
                    // > 2 TB drive: issue READ CAPACITY(16) (0x9E / 0x10)
                    val cdb16 = ByteArray(16).apply {
                        this[0] = 0x9E.toByte()
                        this[1] = 0x10.toByte()
                        this[13] = 32.toByte()
                    }
                    val cap16 = sendScsiReadCommand(connection, endpoints, cdb16, 32)
                    if (cap16 != null && cap16.size >= 12) {
                        val buf16 = ByteBuffer.wrap(cap16).order(ByteOrder.BIG_ENDIAN)
                        val lastLba64 = buf16.getLong(0)
                        val blk16 = buf16.getInt(8)
                        if (blk16 in 512..4096) blockSize = blk16
                        if (lastLba64 > 0L) totalCapacity = (lastLba64 + 1L) * blockSize.toLong()
                    }
                } else {
                    totalCapacity = (lastLba32 + 1L) * blockSize.toLong()
                }
            }

            // 4. Read LBA 0 (MBR) & LBA 1 (GPT Header)
            val lba0 = readSectors(connection, endpoints, 0L, 1, blockSize)
            val lba1 = readSectors(connection, endpoints, 1L, 1, blockSize)

            var partitionScheme = "Unknown"
            val parsedTablePartitions = if (lba1 != null && FilesystemSignatureParser.hasGptSignature(lba1)) {
                partitionScheme = "GUID Partition Table (GPT)"
                val hdr = ByteBuffer.wrap(lba1).order(ByteOrder.LITTLE_ENDIAN)
                val entryStartLba = if (lba1.size >= 80) hdr.getLong(72).coerceAtLeast(2L) else 2L
                val numEntries = if (lba1.size >= 84) hdr.getInt(80).coerceIn(1, 128) else 128
                val entrySize = if (lba1.size >= 88) hdr.getInt(84).coerceIn(128, 512) else 128
                val totalEntryBytes = numEntries * entrySize
                val entrySectors = ((totalEntryBytes + blockSize - 1) / blockSize).coerceIn(1, 64)
                val entriesBytes = readSectors(connection, endpoints, entryStartLba, entrySectors, blockSize) ?: ByteArray(0)
                FilesystemSignatureParser.parseGptPartitions(lba1, entriesBytes, blockSize)
            } else if (lba0 != null) {
                partitionScheme = "Master Boot Record (MBR)"
                FilesystemSignatureParser.parseMbrPartitions(lba0, blockSize)
            } else {
                emptyList()
            }

            // Superfloppy / whole-disk formatted drive fallback (no GPT/MBR table, filesystem starts directly at LBA 0)
            val rawPartitions = if (parsedTablePartitions.isNotEmpty()) {
                parsedTablePartitions
            } else if (lba0 != null) {
                val wholeDiskHead = readSectorsCached(device.deviceId, connection, endpoints, 0L, (4096 / blockSize).coerceAtLeast(1), blockSize)
                val wholeProbe = wholeDiskHead?.let { FilesystemSignatureParser.inspectPartitionSuperblock(it) }
                if (wholeProbe != null && wholeProbe.filesystem != FilesystemType.UNKNOWN) {
                    partitionScheme = "Whole-Disk Volume (No Partition Table)"
                    listOf(
                        PartitionInfo(
                            index = 0,
                            name = wholeProbe.volumeLabel ?: scsiProduct?.takeIf { it.isNotBlank() } ?: base.productName,
                            typeGuid = "WHOLE-DISK",
                            filesystem = wholeProbe.filesystem,
                            startLba = 0L,
                            sectorCount = (totalCapacity / blockSize.toLong()).coerceAtLeast(1L),
                            sizeBytes = totalCapacity,
                            canBrowseReadOnly = wholeProbe.filesystem == FilesystemType.APFS ||
                                wholeProbe.filesystem == FilesystemType.HFS_PLUS ||
                                wholeProbe.filesystem == FilesystemType.HFSX ||
                                wholeProbe.filesystem == FilesystemType.EXFAT
                        )
                    )
                } else {
                    emptyList()
                }
            } else {
                emptyList()
            }

            // 5. Probe each partition's first 4 KB superblock strictly READ-ONLY
            val sectorsFor4Kb = (4096 / blockSize).coerceAtLeast(1)
            val enrichedPartitions = mutableListOf<PartitionInfo>()
            rawPartitions.forEach { part ->
                val headBytes = readSectorsCached(device.deviceId, connection, endpoints, part.startLba, sectorsFor4Kb, blockSize)
                if (headBytes != null) {
                    val probe = FilesystemSignatureParser.inspectPartitionSuperblock(headBytes)
                    val resolvedFs = if (probe.filesystem != FilesystemType.UNKNOWN) probe.filesystem else part.filesystem

                    if (resolvedFs == FilesystemType.APFS) {
                        // Discover actual macOS APFS volumes inside the NXSB container (strictly read-only)
                        val apfsReader = createApfsReader(device.deviceId, connection, endpoints, part.startLba, blockSize)
                        val (apfsBlockSize, apfsVolumes) = runCatching { apfsReader.discoverVolumes() }
                            .getOrDefault(probe.blockSizeBytes to emptyList())
                        if (apfsVolumes.isNotEmpty()) {
                            // Read-only eligibility assessor (write & sync lambdas are disabled no-ops)
                            val eligibilityChecker = ApfsCowWriteEngine(
                                readBlock = { blkNum, blkSz ->
                                    val spb = (blkSz / blockSize).coerceAtLeast(1)
                                    val lba = part.startLba + (blkNum * spb)
                                    readSectorsCached(device.deviceId, connection, endpoints, lba, spb, blockSize)
                                },
                                writeBlock = { _, _ -> false },
                                syncCache = { false }
                            )
                            apfsVolumes.forEach { vol ->
                                val partIdx = enrichedPartitions.size
                                val keyId = ramKeyVault.volumeKeyId(device.deviceId, partIdx)
                                val isUnlocked = vol.isEncrypted && ramKeyVault.isUnlocked(keyId)
                                val eligibility = runCatching {
                                    eligibilityChecker.assessWriteEligibility(vol, apfsBlockSize)
                                }.getOrNull()
                                enrichedPartitions.add(
                                    part.copy(
                                        index = partIdx,
                                        name = vol.volumeName,
                                        filesystem = FilesystemType.APFS,
                                        isJournaled = true,
                                        isEncrypted = vol.isEncrypted,
                                        isFileVaultUnlocked = isUnlocked,
                                        volumeUuid = vol.volumeUuidHex ?: probe.volumeUuid,
                                        blockSizeBytes = apfsBlockSize,
                                        fileCountEstimate = (vol.fileCount + vol.dirCount).takeIf { it > 0L },
                                        canBrowseReadOnly = (!vol.isEncrypted || isUnlocked) && vol.volumeOmapOid > 0L && vol.rootTreeOid > 0L,
                                        apfsVolumeIndex = vol.volumeIndex,
                                        apfsVolumeOid = vol.volumeOid,
                                        apfsVolumeOmapOid = vol.volumeOmapOid,
                                        apfsRootTreeOid = vol.rootTreeOid,
                                        apfsCheckpointXid = vol.checkpointXid,
                                        apfsFletcher64Verified = vol.fletcher64Verified,
                                        apfsSnapshotCount = vol.snapshotCount,
                                        apfsVolumeRole = vol.volumeRole,
                                        apfsIsFusion = vol.isFusion,
                                        apfsKeylockerStartBlock = vol.keylockerStartBlock,
                                        apfsKeylockerBlockCount = vol.keylockerBlockCount,
                                        apfsWriteEligibility = eligibility
                                    )
                                )
                            }
                            return@forEach
                        }
                    }

                    val exFatLabel = if (resolvedFs == FilesystemType.EXFAT) {
                        runCatching {
                            createExFatReader(device.deviceId, connection, endpoints, part.startLba, blockSize)
                                .parseVolumeInfo()?.volumeLabel
                        }.getOrNull()
                    } else null

                    val resolvedName = exFatLabel
                        ?: probe.volumeLabel?.takeIf { part.name.startsWith("Partition ") || part.name.startsWith("Data Partition") }
                        ?: part.name

                    enrichedPartitions.add(
                        part.copy(
                            index = enrichedPartitions.size,
                            filesystem = resolvedFs,
                            name = resolvedName,
                            isJournaled = probe.isJournaled,
                            isEncrypted = probe.isEncrypted,
                            volumeUuid = probe.volumeUuid,
                            blockSizeBytes = probe.blockSizeBytes,
                            fileCountEstimate = probe.fileCountEstimate,
                            canBrowseReadOnly = (
                                resolvedFs == FilesystemType.HFS_PLUS ||
                                    resolvedFs == FilesystemType.HFSX ||
                                    resolvedFs == FilesystemType.EXFAT
                                ) && !probe.isEncrypted
                        )
                    )
                } else {
                    enrichedPartitions.add(part.copy(index = enrichedPartitions.size))
                }
            }

            base.copy(
                scsiVendor = scsiVendor,
                scsiProduct = scsiProduct,
                totalCapacityBytes = totalCapacity,
                logicalBlockSize = blockSize,
                partitionScheme = partitionScheme,
                partitions = enrichedPartitions,
                inspectionError = null
            )
        } catch (e: Exception) {
            base.copy(inspectionError = "Read-only probe paused: ${e.localizedMessage ?: "USB bus busy"}")
        } finally {
            runCatching { connection.releaseInterface(usbInterface) }
            runCatching { connection.close() }
        }
    }

    /**
     * Strictly READ-ONLY directory listing for an unencrypted Apple APFS volume via raw USB-OTG.
     */
    suspend fun listApfsDirectoryReadOnly(
        device: UsbDevice,
        partition: PartitionInfo,
        parentInodeId: Long = ApfsReadOnlyReader.ROOT_DIR_INODE,
        logicalBlockSize: Int = 512,
        shouldAbortIoProvider: () -> Boolean = { false }
    ): Result<List<StorageItem>> = withContext(Dispatchers.IO) {
        usbBusMutex.withLock {
            val omapOid = partition.apfsVolumeOmapOid
            val rootTreeOid = partition.apfsRootTreeOid
            val keyMaterial = ramKeyVault.getVolumeKey(ramKeyVault.volumeKeyId(device.deviceId, partition.index))
            if (omapOid == null || rootTreeOid == null || (partition.isEncrypted && keyMaterial == null)) {
                return@withLock Result.failure(IllegalStateException("APFS volume is FileVault encrypted or missing volume metadata."))
            }
            val manager = usbManager ?: return@withLock Result.failure(IllegalStateException("USB Host unavailable"))
            if (!manager.hasPermission(device)) return@withLock Result.failure(SecurityException("USB permission required"))
            val usbInterface = findMassStorageInterface(device)
                ?: return@withLock Result.failure(IllegalStateException("Mass storage interface not found"))
            val endpoints = findBulkEndpoints(usbInterface)
                ?: return@withLock Result.failure(IllegalStateException("Bulk endpoints unavailable"))
            val connection = manager.openDevice(device)
                ?: return@withLock Result.failure(IllegalStateException("Failed to open USB handle"))

            try {
                if (!claimAndPrepareBotInterface(connection, usbInterface, endpoints)) {
                    return@withLock Result.failure(IllegalStateException("USB interface busy"))
                }
            val reader = createApfsReader(device.deviceId, connection, endpoints, partition.startLba, logicalBlockSize, keyMaterial)
            val descriptor = ApfsVolumeDescriptor(
                volumeIndex = partition.apfsVolumeIndex ?: 0,
                volumeOid = partition.apfsVolumeOid ?: 0L,
                volumePhysBlock = 0L,
                volumeName = partition.name,
                volumeOmapOid = omapOid,
                rootTreeOid = rootTreeOid,
                isEncrypted = partition.isEncrypted,
                fileCount = 0L,
                dirCount = 0L
            )
            val entries = reader.listDirectory(
                volume = descriptor,
                blockSize = partition.blockSizeBytes.coerceAtLeast(4096),
                parentInodeId = parentInodeId,
                shouldAbort = shouldAbortIoProvider
            )
            val items = entries.map { entry ->
                StorageItem(
                    id = "apfs_${device.deviceId}_${partition.index}_${entry.inodeId}",
                    uriString = "usb-apfs://${device.deviceId}/${partition.index}/${entry.inodeId}",
                    name = entry.name,
                    mimeType = if (entry.isDirectory) "inode/directory" else guessMimeFromName(entry.name),
                    sizeBytes = entry.sizeBytes,
                    lastModifiedMillis = entry.modifiedMillis,
                    isDirectory = entry.isDirectory,
                    engine = VolumeEngine.USB_RAW_READ_ONLY,
                    apfsInodeId = entry.inodeId,
                    apfsPrivateId = entry.privateId,
                    isDecmpfsCompressed = entry.isCompressed
                )
            }
            Result.success(items)
        } catch (e: Exception) {
            Result.failure(e)
            } finally {
                runCatching { connection.releaseInterface(usbInterface) }
                runCatching { connection.close() }
            }
        }
    }

    /**
     * Strictly READ-ONLY O(log N) B-Tree directory listing for an unencrypted HFS+ / HFSX partition via raw USB-OTG.
     * Traverses B-Tree index nodes on demand with LRU caching so even 2 TB drives with 100 MB+ catalogs load instantly.
     */
    suspend fun listHfsPlusDirectoryReadOnly(
        device: UsbDevice,
        partition: PartitionInfo,
        parentCnid: Int = 2,
        logicalBlockSize: Int = 512,
        shouldAbortIoProvider: () -> Boolean = { false }
    ): Result<List<StorageItem>> = withContext(Dispatchers.IO) {
        usbBusMutex.withLock {
            val manager = usbManager ?: return@withLock Result.failure(IllegalStateException("USB Host unavailable"))
            if (!manager.hasPermission(device)) return@withLock Result.failure(SecurityException("USB permission required"))
            val usbInterface = findMassStorageInterface(device)
                ?: return@withLock Result.failure(IllegalStateException("Mass storage interface not found"))
            val endpoints = findBulkEndpoints(usbInterface)
                ?: return@withLock Result.failure(IllegalStateException("Bulk endpoints unavailable"))
            val connection = manager.openDevice(device)
                ?: return@withLock Result.failure(IllegalStateException("Failed to open USB handle"))

            try {
                if (!claimAndPrepareBotInterface(connection, usbInterface, endpoints)) {
                    return@withLock Result.failure(IllegalStateException("USB interface busy"))
                }
                val headBytes = readSectorsCached(
                    device.deviceId,
                    connection,
                    endpoints,
                    partition.startLba,
                    (4096 / logicalBlockSize).coerceAtLeast(1),
                    logicalBlockSize
                ) ?: return@withLock Result.failure(IllegalStateException("Could not read HFS+ volume header"))

                val probe = FilesystemSignatureParser.inspectPartitionSuperblock(headBytes)
                val catalogExtents = probe.hfsCatalogExtents.ifEmpty {
                    val start = probe.hfsCatalogStartBlock
                        ?: return@withLock Result.failure(IllegalStateException("HFS+ catalog fork not found"))
                    listOf(HfsPlusExtentDescriptor(start, (probe.hfsCatalogBlockCount ?: 64L).coerceAtLeast(1L)))
                }
                val allocBlockSize = probe.blockSizeBytes.coerceAtLeast(512)

                fun readCatalogNode(nodeIndex: Int, nodeSize: Int): ByteArray? {
                    if (nodeIndex < 0) return null
                    val byteOffset = nodeIndex.toLong() * nodeSize.toLong()
                    val allocBlockIndex = byteOffset / allocBlockSize
                    val offsetInAllocBlock = (byteOffset % allocBlockSize).toInt()
                    var cumulative = 0L
                    for (ext in catalogExtents) {
                        if (allocBlockIndex < cumulative + ext.blockCount) {
                            val physAllocBlock = ext.startBlock + (allocBlockIndex - cumulative)
                            val startLba = partition.startLba +
                                ((physAllocBlock * allocBlockSize + offsetInAllocBlock) / logicalBlockSize)
                            val sectors = ((nodeSize + logicalBlockSize - 1) / logicalBlockSize).coerceAtLeast(1)
                            return readSectorsCached(device.deviceId, connection, endpoints, startLba, sectors, logicalBlockSize)
                        }
                        cumulative += ext.blockCount
                    }
                    return null
                }

                // Read Node 0 (Header Node) to obtain exact nodeSize, rootNode, and firstLeafNode
                val headerProbe = readCatalogNode(0, 4096)
                    ?: return@withLock Result.failure(IllegalStateException("Could not read HFS+ Catalog B-Tree header"))
                val btreeHeader = FilesystemSignatureParser.parseHfsBTreeHeader(headerProbe)
                    ?: return@withLock Result.failure(IllegalStateException("Invalid HFS+ Catalog B-Tree header"))

                // Walk down Index Nodes from rootNode -> leaf node in O(log N) reads
                var currentNodeIdx = if (btreeHeader.rootNode > 0) btreeHeader.rootNode else btreeHeader.firstLeafNode
                var steps = 0
                while (steps < 16 && currentNodeIdx > 0) {
                    if (shouldAbortIoProvider()) {
                        return@withLock Result.failure(IllegalStateException("USB disconnected while browsing folder."))
                    }
                steps++
                val nodeBytes = readCatalogNode(currentNodeIdx, btreeHeader.nodeSize) ?: break
                val kind = nodeBytes[8].toInt() and 0xFF
                if (kind == 0xFF) break // Reached leaf level
                if (kind != 0) {
                    currentNodeIdx = btreeHeader.firstLeafNode
                    break
                }
                val childNode = FilesystemSignatureParser.findHfsIndexChildNode(nodeBytes, btreeHeader.nodeSize, parentCnid)
                if (childNode == null || childNode == currentNodeIdx) break
                currentNodeIdx = childNode
            }

            // Walk sequential leaf chain via fLink until we pass target parentCnid
            val entries = mutableListOf<HfsPlusCatalogEntry>()
            val visitedLeaves = mutableSetOf<Int>()
            var leafIdx = currentNodeIdx
            var leavesWalked = 0
            while (leafIdx > 0 && leafIdx !in visitedLeaves && leavesWalked < 256) {
                if (shouldAbortIoProvider()) break
                visitedLeaves.add(leafIdx)
                leavesWalked++
                val leafBytes = readCatalogNode(leafIdx, btreeHeader.nodeSize) ?: break
                val (leafEntries, nextLeaf, passedTarget) = FilesystemSignatureParser.parseSingleHfsLeafNode(
                    nodeBytes = leafBytes,
                    nodeSize = btreeHeader.nodeSize,
                    targetParentCnid = parentCnid
                )
                entries.addAll(leafEntries)
                if (passedTarget || nextLeaf <= 0) break
                leafIdx = nextLeaf
            }

            val sortedEntries = entries.sortedWith(
                compareByDescending<HfsPlusCatalogEntry> { it.isDirectory }.thenBy { it.name.lowercase() }
            )
            val items = sortedEntries.map { entry ->
                StorageItem(
                    id = "hfs_${device.deviceId}_${partition.index}_${entry.cnid}",
                    uriString = "usb-hfs://${device.deviceId}/${partition.index}/${entry.cnid}",
                    name = entry.name,
                    mimeType = if (entry.isDirectory) "inode/directory" else guessMimeFromName(entry.name),
                    sizeBytes = entry.logicalSizeBytes,
                    lastModifiedMillis = entry.modifiedMillis,
                    isDirectory = entry.isDirectory,
                    engine = VolumeEngine.USB_RAW_READ_ONLY,
                    hfsCnid = entry.cnid,
                    hfsExtentStartBlock = entry.firstExtentStartBlock,
                    hfsExtentBlockCount = entry.firstExtentBlockCount,
                    hfsExtents = entry.extents.map { it.startBlock to it.blockCount }
                )
            }
            Result.success(items)
        } catch (e: Exception) {
            Result.failure(e)
            } finally {
                runCatching { connection.releaseInterface(usbInterface) }
                runCatching { connection.close() }
            }
        }
    }

    /**
     * Streams a read-only APFS file (or bounded preview prefix) into an OutputStream while computing SHA-256.
     */
    suspend fun exportApfsFileReadOnly(
        device: UsbDevice,
        partition: PartitionInfo,
        item: StorageItem,
        logicalBlockSize: Int,
        outputStream: OutputStream,
        maxBytes: Long = Long.MAX_VALUE,
        isPausedProvider: () -> Boolean = { false },
        shouldAbortIoProvider: () -> Boolean = { false },
        onProgress: (Long) -> Unit = {}
    ): Result<String> = withContext(Dispatchers.IO) {
        usbBusMutex.withLock {
            val omapOid = partition.apfsVolumeOmapOid
            val rootTreeOid = partition.apfsRootTreeOid
            val privateId = item.apfsPrivateId ?: item.apfsInodeId
            val keyMaterial = ramKeyVault.getVolumeKey(ramKeyVault.volumeKeyId(device.deviceId, partition.index))
            if (omapOid == null || rootTreeOid == null || privateId == null || (partition.isEncrypted && keyMaterial == null)) {
                return@withLock Result.failure(IllegalArgumentException("Missing APFS volume or FileVault unlock key"))
            }

            val manager = usbManager ?: return@withLock Result.failure(IllegalStateException("USB Host unavailable"))
            val usbInterface = findMassStorageInterface(device)
                ?: return@withLock Result.failure(IllegalStateException("Mass storage interface missing"))
            val endpoints = findBulkEndpoints(usbInterface)
                ?: return@withLock Result.failure(IllegalStateException("Bulk endpoints missing"))
            val connection = manager.openDevice(device)
                ?: return@withLock Result.failure(IllegalStateException("Could not open USB connection"))

            try {
                if (!claimAndPrepareBotInterface(connection, usbInterface, endpoints)) {
                    return@withLock Result.failure(IllegalStateException("USB interface busy"))
                }
                val reader = createApfsReader(device.deviceId, connection, endpoints, partition.startLba, logicalBlockSize, keyMaterial)
                val descriptor = ApfsVolumeDescriptor(
                    volumeIndex = partition.apfsVolumeIndex ?: 0,
                    volumeOid = partition.apfsVolumeOid ?: 0L,
                    volumePhysBlock = 0L,
                    volumeName = partition.name,
                    volumeOmapOid = omapOid,
                    rootTreeOid = rootTreeOid,
                    isEncrypted = partition.isEncrypted,
                    fileCount = 0L,
                    dirCount = 0L
                )
                reader.streamFileReadOnly(
                    volume = descriptor,
                    blockSize = partition.blockSizeBytes.coerceAtLeast(4096),
                    privateId = privateId,
                    fileSizeBytes = item.sizeBytes,
                    outputStream = outputStream,
                    maxBytes = maxBytes,
                    inodeIdForXattr = item.apfsInodeId,
                    isPaused = isPausedProvider,
                    shouldAbort = shouldAbortIoProvider,
                    onProgress = onProgress
                )
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                runCatching { connection.releaseInterface(usbInterface) }
                runCatching { connection.close() }
            }
        }
    }

    /**
     * Strictly READ-ONLY directory listing for an exFAT partition via raw USB-OTG.
     */
    suspend fun listExFatDirectoryReadOnly(
        device: UsbDevice,
        partition: PartitionInfo,
        dirFirstCluster: Long? = null,
        noFatChain: Boolean = false,
        logicalBlockSize: Int = 512,
        shouldAbortIoProvider: () -> Boolean = { false }
    ): Result<List<StorageItem>> = withContext(Dispatchers.IO) {
        usbBusMutex.withLock {
            val manager = usbManager ?: return@withLock Result.failure(IllegalStateException("USB Host unavailable"))
            if (!manager.hasPermission(device)) return@withLock Result.failure(SecurityException("USB permission required"))
            val usbInterface = findMassStorageInterface(device)
                ?: return@withLock Result.failure(IllegalStateException("Mass storage interface not found"))
            val endpoints = findBulkEndpoints(usbInterface)
                ?: return@withLock Result.failure(IllegalStateException("Bulk endpoints unavailable"))
            val connection = manager.openDevice(device)
                ?: return@withLock Result.failure(IllegalStateException("Failed to open USB handle"))

            try {
                if (!claimAndPrepareBotInterface(connection, usbInterface, endpoints)) {
                    return@withLock Result.failure(IllegalStateException("USB interface busy"))
                }
                val reader = createExFatReader(device.deviceId, connection, endpoints, partition.startLba, logicalBlockSize)
                val info = reader.parseVolumeInfo()
                    ?: return@withLock Result.failure(IllegalStateException("Could not read exFAT boot sector."))
                val targetCluster = dirFirstCluster ?: info.rootDirFirstCluster
                val entries = reader.listDirectory(
                    info = info,
                    dirFirstCluster = targetCluster,
                    noFatChain = if (dirFirstCluster == null) false else noFatChain,
                    shouldAbort = shouldAbortIoProvider
                )
                val items = entries.mapIndexed { idx, entry ->
                    StorageItem(
                        id = "exfat_${device.deviceId}_${partition.index}_${entry.firstCluster}_${entry.name.hashCode()}_$idx",
                        uriString = "usb-exfat://${device.deviceId}/${partition.index}/${entry.firstCluster}/${entry.name}",
                        name = entry.name,
                        mimeType = if (entry.isDirectory) "inode/directory" else guessMimeFromName(entry.name),
                        sizeBytes = entry.sizeBytes,
                        lastModifiedMillis = entry.modifiedMillis,
                        isDirectory = entry.isDirectory,
                        engine = VolumeEngine.USB_RAW_READ_ONLY,
                        exFatFirstCluster = entry.firstCluster,
                        exFatNoFatChain = entry.noFatChain
                    )
                }
                Result.success(items)
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                runCatching { connection.releaseInterface(usbInterface) }
                runCatching { connection.close() }
            }
        }
    }

    /**
     * Strictly READ-ONLY streaming export of an exFAT file via raw USB-OTG while computing SHA-256.
     */
    suspend fun exportExFatFileReadOnly(
        device: UsbDevice,
        partition: PartitionInfo,
        item: StorageItem,
        logicalBlockSize: Int,
        outputStream: OutputStream,
        maxBytes: Long = Long.MAX_VALUE,
        isPausedProvider: () -> Boolean = { false },
        shouldAbortIoProvider: () -> Boolean = { false },
        onProgress: (Long) -> Unit = {}
    ): Result<String> = withContext(Dispatchers.IO) {
        usbBusMutex.withLock {
            val firstCluster = item.exFatFirstCluster
            if (item.sizeBytes <= 0L) {
                val emptyHash = MessageDigest.getInstance("SHA-256").digest().joinToString("") { "%02x".format(it) }
                return@withLock Result.success(emptyHash)
            }
            if (firstCluster == null || firstCluster < 2L) {
                return@withLock Result.failure(IllegalArgumentException("Missing exFAT cluster metadata"))
            }
            val manager = usbManager ?: return@withLock Result.failure(IllegalStateException("USB Host unavailable"))
            val usbInterface = findMassStorageInterface(device)
                ?: return@withLock Result.failure(IllegalStateException("Mass storage interface missing"))
            val endpoints = findBulkEndpoints(usbInterface)
                ?: return@withLock Result.failure(IllegalStateException("Bulk endpoints missing"))
            val connection = manager.openDevice(device)
                ?: return@withLock Result.failure(IllegalStateException("Could not open USB connection"))

            try {
                if (!claimAndPrepareBotInterface(connection, usbInterface, endpoints)) {
                    return@withLock Result.failure(IllegalStateException("USB interface busy"))
                }
                val reader = createExFatReader(device.deviceId, connection, endpoints, partition.startLba, logicalBlockSize)
                val info = reader.parseVolumeInfo()
                    ?: return@withLock Result.failure(IllegalStateException("Could not read exFAT boot sector."))
                reader.streamFileReadOnly(
                    info = info,
                    firstCluster = firstCluster,
                    fileSizeBytes = item.sizeBytes,
                    noFatChain = item.exFatNoFatChain,
                    outputStream = outputStream,
                    maxBytes = maxBytes,
                    isPaused = isPausedProvider,
                    shouldAbort = shouldAbortIoProvider,
                    onProgress = onProgress
                )
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                runCatching { connection.releaseInterface(usbInterface) }
                runCatching { connection.close() }
            }
        }
    }

    /**
     * Reads a bounded byte prefix (e.g., 64 KB for text preview or up to 12 MB for photo preview)
     * from an APFS, HFS+, or exFAT read-only USB file without loading multi-GB files into RAM.
     */
    suspend fun readUsbFilePreviewBytesReadOnly(
        device: UsbDevice,
        partition: PartitionInfo,
        item: StorageItem,
        logicalBlockSize: Int,
        maxBytes: Int,
        shouldAbortIoProvider: () -> Boolean = { false }
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        val baos = java.io.ByteArrayOutputStream(min(item.sizeBytes, maxBytes.toLong()).toInt().coerceAtLeast(256))
        val res = when (partition.filesystem) {
            FilesystemType.APFS -> exportApfsFileReadOnly(
                device = device,
                partition = partition,
                item = item,
                logicalBlockSize = logicalBlockSize,
                outputStream = baos,
                maxBytes = maxBytes.toLong(),
                shouldAbortIoProvider = shouldAbortIoProvider
            )
            FilesystemType.EXFAT -> exportExFatFileReadOnly(
                device = device,
                partition = partition,
                item = item,
                logicalBlockSize = logicalBlockSize,
                outputStream = baos,
                maxBytes = maxBytes.toLong(),
                shouldAbortIoProvider = shouldAbortIoProvider
            )
            else -> exportHfsPlusFileReadOnly(
                device = device,
                partition = partition,
                item = item.copy(sizeBytes = min(item.sizeBytes, maxBytes.toLong())),
                logicalBlockSize = logicalBlockSize,
                outputStream = baos,
                shouldAbortIoProvider = shouldAbortIoProvider,
                onProgress = {}
            )
        }
        res.map { baos.toByteArray() }
    }

    /**
     * Streams a read-only HFS+ file fork into an OutputStream while computing its SHA-256 hash.
     */
    suspend fun exportHfsPlusFileReadOnly(
        device: UsbDevice,
        partition: PartitionInfo,
        item: StorageItem,
        logicalBlockSize: Int,
        outputStream: OutputStream,
        isPausedProvider: () -> Boolean = { false },
        shouldAbortIoProvider: () -> Boolean = { false },
        onProgress: (Long) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        usbBusMutex.withLock {
            if (item.sizeBytes <= 0L) {
                val emptyHash = MessageDigest.getInstance("SHA-256").digest().joinToString("") { "%02x".format(it) }
                return@withLock Result.success(emptyHash)
            }

            val manager = usbManager ?: return@withLock Result.failure(IllegalStateException("USB Host unavailable"))
            val usbInterface = findMassStorageInterface(device)
                ?: return@withLock Result.failure(IllegalStateException("Mass storage interface missing"))
            val endpoints = findBulkEndpoints(usbInterface)
                ?: return@withLock Result.failure(IllegalStateException("Bulk endpoints missing"))
            val connection = manager.openDevice(device)
                ?: return@withLock Result.failure(IllegalStateException("Could not open USB connection"))

            try {
                if (!claimAndPrepareBotInterface(connection, usbInterface, endpoints)) {
                    return@withLock Result.failure(IllegalStateException("USB interface busy"))
                }
                val extentsToStream = resolveFullHfsExtentsLocked(
                    deviceId = device.deviceId,
                    connection = connection,
                    endpoints = endpoints,
                    partition = partition,
                    item = item,
                    logicalBlockSize = logicalBlockSize,
                    shouldAbort = shouldAbortIoProvider
                )
                if (extentsToStream.isEmpty()) {
                    return@withLock Result.failure(IllegalArgumentException("Missing HFS+ extent metadata"))
                }

                val digest = MessageDigest.getInstance("SHA-256")
                val allocBlockSize = partition.blockSizeBytes.coerceAtLeast(512)
                val sectorsPerAllocBlock = (allocBlockSize / logicalBlockSize).coerceAtLeast(1)
                var remaining = item.sizeBytes
                var written = 0L

                for ((extentStartBlock, extentBlockCount) in extentsToStream) {
                    if (remaining <= 0L) break
                    var currentLba = partition.startLba + (extentStartBlock * sectorsPerAllocBlock)
                    var extentSectorsLeft = (extentBlockCount * sectorsPerAllocBlock).coerceAtLeast(1L)

                    while (remaining > 0L && extentSectorsLeft > 0L) {
                        while (isPausedProvider()) {
                            if (shouldAbortIoProvider()) {
                                return@withLock Result.failure(IllegalStateException("USB disconnected — read-only export paused cleanly."))
                            }
                            try {
                                Thread.sleep(120L)
                            } catch (_: InterruptedException) {
                                return@withLock Result.failure(IllegalStateException("HFS+ export cancelled."))
                            }
                        }
                        if (shouldAbortIoProvider()) {
                            return@withLock Result.failure(IllegalStateException("USB disconnected — read-only export paused cleanly."))
                        }
                        val neededSectors = ((remaining + logicalBlockSize - 1) / logicalBlockSize).coerceAtLeast(1L)
                        // 256 sectors = 128 KB burst per SCSI READ for fast large-file throughput
                        val batchSectors = min(256L, min(extentSectorsLeft, neededSectors)).toInt().coerceAtLeast(1)
                        val data = readSectors(connection, endpoints, currentLba, batchSectors, logicalBlockSize)
                            ?: return@withLock Result.failure(IllegalStateException("USB read interrupted mid-stream"))
                        val bytesToWrite = min(remaining, data.size.toLong()).toInt()
                        outputStream.write(data, 0, bytesToWrite)
                        digest.update(data, 0, bytesToWrite)
                        remaining -= bytesToWrite
                        written += bytesToWrite
                        currentLba += batchSectors
                        extentSectorsLeft -= batchSectors
                        onProgress(written)
                    }
                }
                if (written != item.sizeBytes) {
                    return@withLock Result.failure(
                        IllegalStateException("HFS+ file extents ended early ($written of ${item.sizeBytes} bytes read).")
                    )
                }
                outputStream.flush()
                val hashHex = digest.digest().joinToString("") { "%02x".format(it) }
                Result.success(hashHex)
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                runCatching { connection.releaseInterface(usbInterface) }
                runCatching { connection.close() }
            }
        }
    }

    /**
     * Resolves all HFS+ data-fork extents for a file, transparently walking the HFS+ Extents Overflow
     * B-Tree strictly read-only whenever a fragmented file spans more than 8 inline extents.
     */
    private fun resolveFullHfsExtentsLocked(
        deviceId: Int,
        connection: UsbDeviceConnection,
        endpoints: BulkEndpoints,
        partition: PartitionInfo,
        item: StorageItem,
        logicalBlockSize: Int,
        shouldAbort: () -> Boolean
    ): List<Pair<Long, Long>> {
        val allocBlockSize = partition.blockSizeBytes.coerceAtLeast(512)
        val inlineExtents: List<Pair<Long, Long>> = when {
            item.hfsExtents.isNotEmpty() -> item.hfsExtents
            item.hfsExtentStartBlock != null -> {
                val fallbackBlocks = item.hfsExtentBlockCount?.takeIf { it > 0L }
                    ?: ((item.sizeBytes + allocBlockSize - 1) / allocBlockSize).coerceAtLeast(1L)
                listOf(item.hfsExtentStartBlock to fallbackBlocks)
            }
            else -> emptyList()
        }
        val inlineCoveredBlocks = inlineExtents.sumOf { it.second }
        val neededBlocks = (item.sizeBytes + allocBlockSize - 1) / allocBlockSize
        val cnid = item.hfsCnid
        if (cnid == null || inlineCoveredBlocks >= neededBlocks) {
            return inlineExtents
        }

        // File is fragmented beyond 8 inline extents — read HFS+ Extents Overflow B-Tree strictly read-only
        val headBytes = readSectorsCached(
            deviceId,
            connection,
            endpoints,
            partition.startLba,
            (4096 / logicalBlockSize).coerceAtLeast(1),
            logicalBlockSize
        ) ?: return inlineExtents
        val probe = FilesystemSignatureParser.inspectPartitionSuperblock(headBytes)
        val ovfExtents = probe.hfsExtentsOverflowExtents
        if (ovfExtents.isEmpty()) return inlineExtents

        fun readOverflowNode(nodeIndex: Int, nodeSize: Int): ByteArray? {
            if (nodeIndex < 0) return null
            val byteOffset = nodeIndex.toLong() * nodeSize.toLong()
            val allocBlockIndex = byteOffset / allocBlockSize
            val offsetInAllocBlock = (byteOffset % allocBlockSize).toInt()
            var cumulative = 0L
            for (ext in ovfExtents) {
                if (allocBlockIndex < cumulative + ext.blockCount) {
                    val physAllocBlock = ext.startBlock + (allocBlockIndex - cumulative)
                    val startLba = partition.startLba + ((physAllocBlock * allocBlockSize + offsetInAllocBlock) / logicalBlockSize)
                    val sectors = ((nodeSize + logicalBlockSize - 1) / logicalBlockSize).coerceAtLeast(1)
                    return readSectorsCached(deviceId, connection, endpoints, startLba, sectors, logicalBlockSize)
                }
                cumulative += ext.blockCount
            }
            return null
        }

        val headerProbe = readOverflowNode(0, 4096) ?: return inlineExtents
        val btreeHdr = FilesystemSignatureParser.parseHfsBTreeHeader(headerProbe) ?: return inlineExtents

        var currentNodeIdx = if (btreeHdr.rootNode > 0) btreeHdr.rootNode else btreeHdr.firstLeafNode
        var steps = 0
        while (steps < 16 && currentNodeIdx > 0) {
            if (shouldAbort()) return inlineExtents
            steps++
            val nodeBytes = readOverflowNode(currentNodeIdx, btreeHdr.nodeSize) ?: break
            val kind = nodeBytes[8].toInt() and 0xFF
            if (kind == 0xFF) break
            if (kind != 0) {
                currentNodeIdx = btreeHdr.firstLeafNode
                break
            }
            val child = FilesystemSignatureParser.findHfsExtentIndexChildNode(
                nodeBytes = nodeBytes,
                nodeSize = btreeHdr.nodeSize,
                targetCnid = cnid,
                targetStartBlock = inlineCoveredBlocks
            )
            if (child == null || child == currentNodeIdx) break
            currentNodeIdx = child
        }

        val overflowByOffset = sortedMapOf<Long, List<HfsPlusExtentDescriptor>>()
        val visitedLeaves = mutableSetOf<Int>()
        var leafIdx = currentNodeIdx
        var leavesWalked = 0
        while (leafIdx > 0 && leafIdx !in visitedLeaves && leavesWalked < 128) {
            if (shouldAbort()) break
            visitedLeaves.add(leafIdx)
            leavesWalked++
            val leafBytes = readOverflowNode(leafIdx, btreeHdr.nodeSize) ?: break
            val (records, nextLeaf, passedTarget) = FilesystemSignatureParser.parseSingleHfsExtentLeafNode(
                nodeBytes = leafBytes,
                nodeSize = btreeHdr.nodeSize,
                targetCnid = cnid
            )
            for ((startBlkOffset, exts) in records) {
                if (startBlkOffset >= inlineCoveredBlocks) {
                    overflowByOffset[startBlkOffset] = exts
                }
            }
            if (passedTarget || nextLeaf <= 0) break
            leafIdx = nextLeaf
        }

        if (overflowByOffset.isEmpty()) return inlineExtents
        val combined = ArrayList<Pair<Long, Long>>(inlineExtents.size + overflowByOffset.size * 8)
        combined.addAll(inlineExtents)
        overflowByOffset.values.forEach { list ->
            list.forEach { combined.add(it.startBlock to it.blockCount) }
        }
        return combined
    }

    /**
     * Opens a strictly READ-ONLY, seekable kernel FUSE ParcelFileDescriptor (API 26+) backed directly
     * by APFS or HFS+ file extents with a 128 KB sliding read-ahead window.
     * Allows streaming 20 GB+ 4K videos, multi-page PDFs, and large photos directly off a Mac SSD
     * with ZERO bytes copied to phone storage.
     */
    suspend fun openReadOnlySeekableProxyFd(
        device: UsbDevice,
        partition: PartitionInfo,
        item: StorageItem,
        logicalBlockSize: Int,
        shouldAbortIoProvider: () -> Boolean = { false }
    ): UsbProxyHandle? = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return@withContext null
        val sm = storageManager ?: return@withContext null
        val manager = usbManager ?: return@withContext null
        if (!manager.hasPermission(device) || item.sizeBytes <= 0L) return@withContext null

        val keyMaterial = ramKeyVault.getVolumeKey(ramKeyVault.volumeKeyId(device.deviceId, partition.index))
        if (partition.isEncrypted && keyMaterial == null) return@withContext null

        val usbInterface = findMassStorageInterface(device) ?: return@withContext null
        val endpoints = findBulkEndpoints(usbInterface) ?: return@withContext null

        // Transparent RAM-backed proxy for macOS com.apple.decmpfs compressed files
        if (partition.filesystem == FilesystemType.APFS && item.isDecmpfsCompressed) {
            val decompressed: ByteArray? = usbBusMutex.withLock {
                val conn = manager.openDevice(device) ?: return@withLock null
                try {
                    if (!claimAndPrepareBotInterface(conn, usbInterface, endpoints)) return@withLock null
                    val omapOid = partition.apfsVolumeOmapOid ?: return@withLock null
                    val rootTreeOid = partition.apfsRootTreeOid ?: return@withLock null
                    val inodeId = item.apfsInodeId ?: return@withLock null
                    val apfsBlockSize = partition.blockSizeBytes.coerceAtLeast(4096)
                    val reader = createApfsReader(device.deviceId, conn, endpoints, partition.startLba, logicalBlockSize, keyMaterial)
                    val desc = ApfsVolumeDescriptor(
                        volumeIndex = partition.apfsVolumeIndex ?: 0,
                        volumeOid = partition.apfsVolumeOid ?: 0L,
                        volumePhysBlock = 0L,
                        volumeName = partition.name,
                        volumeOmapOid = omapOid,
                        rootTreeOid = rootTreeOid,
                        isEncrypted = partition.isEncrypted,
                        fileCount = 0L,
                        dirCount = 0L
                    )
                    reader.readDecmpfsFileBytes(desc, apfsBlockSize, inodeId, shouldAbortIoProvider)
                } finally {
                    runCatching { conn.releaseInterface(usbInterface) }
                    runCatching { conn.close() }
                }
            }
            if (decompressed != null) {
                val ht = HandlerThread("DriveVaultMemProxy").apply { start() }
                val h = Handler(ht.looper)
                val released = AtomicBoolean(false)
                var handleRef: UsbProxyHandle? = null
                fun cleanupMem() {
                    if (released.compareAndSet(false, true)) {
                        handleRef?.let { unregisterProxyHandle(device.deviceId, it) }
                        Arrays.fill(decompressed, 0.toByte())
                        runCatching { ht.quitSafely() }
                    }
                }
                val memCb = object : ProxyFileDescriptorCallback() {
                    override fun onGetSize(): Long = decompressed.size.toLong()
                    override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                        if (released.get() || shouldAbortIoProvider()) throw ErrnoException("onRead", OsConstants.EIO)
                        if (offset >= decompressed.size) return 0
                        val toCopy = min(size, (decompressed.size - offset).toInt()).coerceAtLeast(0)
                        System.arraycopy(decompressed, offset.toInt(), data, 0, toCopy)
                        return toCopy
                    }
                    override fun onRelease() = cleanupMem()
                }
                val pfd = runCatching {
                    sm.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, memCb, h)
                }.getOrNull()
                if (pfd != null) {
                    val handle = UsbProxyHandle(pfd, ::cleanupMem)
                    handleRef = handle
                    registerProxyHandle(device.deviceId, handle)
                    return@withContext handle
                }
                cleanupMem()
                return@withContext null
            }
        }

        // Resolve file extents once under usbBusMutex, then hand off a dedicated read-only stream connection
        val byteExtents: List<ByteExtent> = usbBusMutex.withLock {
            val conn = manager.openDevice(device) ?: return@withLock emptyList()
            try {
                if (!claimAndPrepareBotInterface(conn, usbInterface, endpoints)) return@withLock emptyList()
                when (partition.filesystem) {
                    FilesystemType.APFS -> {
                        val omapOid = partition.apfsVolumeOmapOid ?: return@withLock emptyList()
                        val rootTreeOid = partition.apfsRootTreeOid ?: return@withLock emptyList()
                        val privateId = item.apfsPrivateId ?: item.apfsInodeId ?: return@withLock emptyList()
                        val apfsBlockSize = partition.blockSizeBytes.coerceAtLeast(4096)
                        val sectorsPerBlock = (apfsBlockSize / logicalBlockSize).coerceAtLeast(1)
                        val reader = createApfsReader(device.deviceId, conn, endpoints, partition.startLba, logicalBlockSize, keyMaterial)
                        val desc = ApfsVolumeDescriptor(
                            volumeIndex = partition.apfsVolumeIndex ?: 0,
                            volumeOid = partition.apfsVolumeOid ?: 0L,
                            volumePhysBlock = 0L,
                            volumeName = partition.name,
                            volumeOmapOid = omapOid,
                            rootTreeOid = rootTreeOid,
                            isEncrypted = partition.isEncrypted,
                            fileCount = 0L,
                            dirCount = 0L
                        )
                        reader.resolveFileExtents(desc, apfsBlockSize, privateId, shouldAbortIoProvider).map { ext ->
                            ByteExtent(
                                logicalOffset = ext.logicalOffset,
                                lengthBytes = ext.lengthBytes,
                                physicalStartLba = if (ext.physicalBlock == 0L) -1L else partition.startLba + (ext.physicalBlock * sectorsPerBlock)
                            )
                        }
                    }
                    FilesystemType.EXFAT -> {
                        val firstCluster = item.exFatFirstCluster ?: return@withLock emptyList()
                        val reader = createExFatReader(device.deviceId, conn, endpoints, partition.startLba, logicalBlockSize)
                        val info = reader.parseVolumeInfo() ?: return@withLock emptyList()
                        reader.resolveByteExtents(
                            info = info,
                            partitionStartLba = partition.startLba,
                            firstCluster = firstCluster,
                            fileSizeBytes = item.sizeBytes,
                            noFatChain = item.exFatNoFatChain,
                            shouldAbort = shouldAbortIoProvider
                        )
                    }
                    else -> {
                        val allocBlockSize = partition.blockSizeBytes.coerceAtLeast(512)
                        val sectorsPerAllocBlock = (allocBlockSize / logicalBlockSize).coerceAtLeast(1)
                        val rawExtents = resolveFullHfsExtentsLocked(
                            deviceId = device.deviceId,
                            connection = conn,
                            endpoints = endpoints,
                            partition = partition,
                            item = item,
                            logicalBlockSize = logicalBlockSize,
                            shouldAbort = shouldAbortIoProvider
                        )
                        var cursor = 0L
                        rawExtents.map { (startBlk, blkCount) ->
                            val len = blkCount * allocBlockSize
                            val ext = ByteExtent(
                                logicalOffset = cursor,
                                lengthBytes = len,
                                physicalStartLba = partition.startLba + (startBlk * sectorsPerAllocBlock)
                            )
                            cursor += len
                            ext
                        }
                    }
                }
            } finally {
                runCatching { conn.releaseInterface(usbInterface) }
                runCatching { conn.close() }
            }
        }
        if (byteExtents.isEmpty()) return@withContext null

        val streamConnection = manager.openDevice(device) ?: return@withContext null
        if (!claimAndPrepareBotInterface(streamConnection, usbInterface, endpoints)) {
            runCatching { streamConnection.close() }
            return@withContext null
        }

        val ioLock = Any()
        val released = AtomicBoolean(false)
        val rangeReader = ExtentRangeReader(
            fileSizeBytes = item.sizeBytes,
            extents = byteExtents,
            logicalBlockSize = logicalBlockSize,
            readSectorsBurst = { startLba, sectorCount ->
                if (released.get() || shouldAbortIoProvider()) null
                else synchronized(ioLock) {
                    if (released.get() || shouldAbortIoProvider()) null
                    else {
                        val raw = readSectors(streamConnection, endpoints, startLba, sectorCount, logicalBlockSize)
                        if (raw != null && partition.filesystem == FilesystemType.APFS && partition.isEncrypted && keyMaterial != null) {
                            val cryptoUnitNum = ((startLba - partition.startLba) * logicalBlockSize.toLong()) / 512L
                            ApfsFileVaultCrypto.decryptXtsBlock(
                                dataKey = keyMaterial.vek,
                                tweakKey = keyMaterial.tweakKey,
                                firstSectorNumber = cryptoUnitNum.coerceAtLeast(0L),
                                ciphertext = raw,
                                cryptoUnitSize = 512
                            )
                        } else {
                            raw
                        }
                    }
                }
            },
            shouldAbort = { released.get() || shouldAbortIoProvider() }
        )

        val handlerThread = HandlerThread("DriveVaultUsbProxy").apply { start() }
        val handler = Handler(handlerThread.looper)
        var handleRef: UsbProxyHandle? = null

        fun releaseResources() {
            if (released.compareAndSet(false, true)) {
                handleRef?.let { unregisterProxyHandle(device.deviceId, it) }
                synchronized(ioLock) {
                    rangeReader.clearWindow()
                    runCatching { streamConnection.releaseInterface(usbInterface) }
                    runCatching { streamConnection.close() }
                }
                runCatching { handlerThread.quitSafely() }
            }
        }

        val callback = object : ProxyFileDescriptorCallback() {
            override fun onGetSize(): Long = item.sizeBytes

            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                if (released.get() || shouldAbortIoProvider()) {
                    throw ErrnoException("onRead", OsConstants.EIO)
                }
                val read = rangeReader.readAt(offset, size, data)
                if (read < 0) {
                    throw ErrnoException("onRead", OsConstants.EIO)
                }
                return read
            }

            override fun onRelease() {
                releaseResources()
            }
        }

        val pfd = runCatching {
            sm.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, handler)
        }.getOrNull()

        if (pfd == null) {
            releaseResources()
            return@withContext null
        }
        val handle = UsbProxyHandle(pfd = pfd, cleanup = ::releaseResources)
        handleRef = handle
        registerProxyHandle(device.deviceId, handle)
        handle
    }

    /**
     * Sends SCSI START STOP UNIT (0x1B) with LoEj=1, Start=0 to park/stop the USB drive safely before unplugging.
     */
    suspend fun sendSafeStopUnit(device: UsbDevice): Boolean = withContext(Dispatchers.IO) {
        closeAllProxiesForDevice(device.deviceId)
        usbBusMutex.withLock {
            val manager = usbManager ?: return@withLock false
            if (!manager.hasPermission(device)) return@withLock false
            val usbInterface = findMassStorageInterface(device) ?: return@withLock false
            val endpoints = findBulkEndpoints(usbInterface) ?: return@withLock false
            val connection = manager.openDevice(device) ?: return@withLock false
            try {
                if (!claimAndPrepareBotInterface(connection, usbInterface, endpoints)) return@withLock false
                // SCSI START STOP UNIT: opcode 0x1B, byte 4 = 0x02 (LoEj=1, Start=0)
                sendScsiReadCommand(connection, endpoints, byteArrayOf(0x1B, 0, 0, 0, 0x02, 0), 0)
                true
            } catch (_: Exception) {
                false
            } finally {
                runCatching { connection.releaseInterface(usbInterface) }
                runCatching { connection.close() }
            }
        }
    }

    /**
     * Unlocks a FileVault-encrypted APFS volume strictly in volatile RAM (Read-Only).
     * Never writes to the SSD or Android disk; password buffer is immediately zeroed in finally.
     */
    suspend fun unlockFileVaultVolumeReadOnly(
        device: UsbDevice,
        partition: PartitionInfo,
        logicalBlockSize: Int,
        password: CharArray
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            usbBusMutex.withLock {
                if (partition.apfsKeylockerStartBlock <= 0L) {
                    return@withLock Result.failure(IllegalStateException("FileVault keybag block not found on this APFS container."))
                }
                val manager = usbManager ?: return@withLock Result.failure(IllegalStateException("USB Host unavailable"))
                if (!manager.hasPermission(device)) return@withLock Result.failure(SecurityException("USB permission required"))
                val usbInterface = findMassStorageInterface(device)
                    ?: return@withLock Result.failure(IllegalStateException("Mass storage interface not found"))
                val endpoints = findBulkEndpoints(usbInterface)
                    ?: return@withLock Result.failure(IllegalStateException("Bulk endpoints unavailable"))
                val connection = manager.openDevice(device)
                    ?: return@withLock Result.failure(IllegalStateException("Failed to open USB handle"))

                try {
                    if (!claimAndPrepareBotInterface(connection, usbInterface, endpoints)) {
                        return@withLock Result.failure(IllegalStateException("USB interface busy"))
                    }
                    val apfsBlockSize = partition.blockSizeBytes.coerceAtLeast(4096)
                    val sectorsPerBlock = (apfsBlockSize / logicalBlockSize).coerceAtLeast(1)
                    val blocksToRead = partition.apfsKeylockerBlockCount.coerceIn(1L, 4L).toInt()
                    val keybagLba = partition.startLba + (partition.apfsKeylockerStartBlock * sectorsPerBlock)
                    val keybagBytes = readSectors(connection, endpoints, keybagLba, blocksToRead * sectorsPerBlock, logicalBlockSize)
                        ?: return@withLock Result.failure(IllegalStateException("Could not read APFS FileVault keybag from SSD."))

                    val unwrapped = ApfsFileVaultCrypto.unlockVekFromKeybag(keybagBytes, password)
                        ?: return@withLock Result.failure(IllegalArgumentException("Incorrect FileVault password or unsupported Apple keybag version."))

                    val keyId = ramKeyVault.volumeKeyId(device.deviceId, partition.index)
                    ramKeyVault.storeVolumeKey(keyId, unwrapped.first, unwrapped.second)
                    Arrays.fill(unwrapped.first, 0.toByte())
                    Arrays.fill(unwrapped.second, 0.toByte())
                    clearCache()
                    Result.success(true)
                } finally {
                    runCatching { connection.releaseInterface(usbInterface) }
                    runCatching { connection.close() }
                }
            }
        } finally {
            Arrays.fill(password, '\u0000')
        }
    }

    /**
     * Guarded Copy-on-Write APFS Upload (New File Only — Zero In-Place Overwrites).
     * Enforces every APFS CoW guardrail, Fletcher-64 checksum, SHA-256 read-back, and dual SYNCHRONIZE CACHE(10).
     */
    suspend fun uploadFileToApfsCow(
        device: UsbDevice,
        partition: PartitionInfo,
        parentInodeId: Long,
        logicalBlockSize: Int,
        fileName: String,
        sourceSizeBytes: Long,
        openSourceStream: () -> InputStream?,
        isPausedProvider: () -> Boolean = { false },
        shouldAbortIoProvider: () -> Boolean = { false },
        onPhaseChanged: (TransferPhase) -> Unit = {},
        onProgress: (Long) -> Unit = {}
    ): Result<ApfsCowCommitResult> = withContext(Dispatchers.IO) {
        closeAllProxiesForDevice(device.deviceId)
        usbBusMutex.withLock {
            val manager = usbManager ?: return@withLock Result.failure(IllegalStateException("USB Host unavailable"))
            if (!manager.hasPermission(device)) return@withLock Result.failure(SecurityException("USB permission required"))
            val usbInterface = findMassStorageInterface(device)
                ?: return@withLock Result.failure(IllegalStateException("Mass storage interface not found"))
            val endpoints = findBulkEndpoints(usbInterface)
                ?: return@withLock Result.failure(IllegalStateException("Bulk endpoints unavailable"))
            val connection = manager.openDevice(device)
                ?: return@withLock Result.failure(IllegalStateException("Failed to open USB handle"))

            try {
                if (!claimAndPrepareBotInterface(connection, usbInterface, endpoints)) {
                    return@withLock Result.failure(IllegalStateException("USB interface busy"))
                }
                val reader = createApfsReader(device.deviceId, connection, endpoints, partition.startLba, logicalBlockSize)
                val (apfsBlockSize, volumes) = reader.discoverVolumes()
                val liveVol = volumes.firstOrNull { it.volumeOid == partition.apfsVolumeOid }
                    ?: volumes.getOrNull(partition.apfsVolumeIndex ?: 0)
                    ?: return@withLock Result.failure(IllegalStateException("Target APFS volume no longer found."))

                val cowEngine = createApfsCowEngine(connection, endpoints, partition.startLba, logicalBlockSize)
                val result = cowEngine.commitNewFile(
                    volume = liveVol,
                    blockSize = apfsBlockSize,
                    parentInodeId = parentInodeId,
                    desiredName = fileName,
                    sourceSizeBytes = sourceSizeBytes,
                    openSourceStream = openSourceStream,
                    isPaused = isPausedProvider,
                    shouldAbort = shouldAbortIoProvider,
                    onPhaseChanged = onPhaseChanged,
                    onProgress = onProgress
                )
                if (result.isSuccess) clearCache()
                result
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                runCatching { connection.releaseInterface(usbInterface) }
                runCatching { connection.close() }
            }
        }
    }

    /**
     * Guarded Copy-on-Write APFS New Folder creation.
     */
    suspend fun createFolderOnApfsCow(
        device: UsbDevice,
        partition: PartitionInfo,
        parentInodeId: Long,
        logicalBlockSize: Int,
        folderName: String,
        shouldAbortIoProvider: () -> Boolean = { false }
    ): Result<ApfsCowCommitResult> = withContext(Dispatchers.IO) {
        closeAllProxiesForDevice(device.deviceId)
        usbBusMutex.withLock {
            val manager = usbManager ?: return@withLock Result.failure(IllegalStateException("USB Host unavailable"))
            if (!manager.hasPermission(device)) return@withLock Result.failure(SecurityException("USB permission required"))
            val usbInterface = findMassStorageInterface(device)
                ?: return@withLock Result.failure(IllegalStateException("Mass storage interface not found"))
            val endpoints = findBulkEndpoints(usbInterface)
                ?: return@withLock Result.failure(IllegalStateException("Bulk endpoints unavailable"))
            val connection = manager.openDevice(device)
                ?: return@withLock Result.failure(IllegalStateException("Failed to open USB handle"))

            try {
                if (!claimAndPrepareBotInterface(connection, usbInterface, endpoints)) {
                    return@withLock Result.failure(IllegalStateException("USB interface busy"))
                }
                val reader = createApfsReader(device.deviceId, connection, endpoints, partition.startLba, logicalBlockSize)
                val (apfsBlockSize, volumes) = reader.discoverVolumes()
                val liveVol = volumes.firstOrNull { it.volumeOid == partition.apfsVolumeOid }
                    ?: volumes.getOrNull(partition.apfsVolumeIndex ?: 0)
                    ?: return@withLock Result.failure(IllegalStateException("Target APFS volume no longer found."))

                val cowEngine = createApfsCowEngine(connection, endpoints, partition.startLba, logicalBlockSize)
                val result = cowEngine.commitNewFolder(
                    volume = liveVol,
                    blockSize = apfsBlockSize,
                    parentInodeId = parentInodeId,
                    desiredName = folderName,
                    shouldAbort = shouldAbortIoProvider
                )
                if (result.isSuccess) clearCache()
                result
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                runCatching { connection.releaseInterface(usbInterface) }
                runCatching { connection.close() }
            }
        }
    }

    private fun createApfsCowEngine(
        connection: UsbDeviceConnection,
        endpoints: BulkEndpoints,
        partitionStartLba: Long,
        logicalBlockSize: Int
    ): ApfsCowWriteEngine {
        return ApfsCowWriteEngine(
            readBlock = { blockNum, apfsBlockSize ->
                val spb = (apfsBlockSize / logicalBlockSize).coerceAtLeast(1)
                val lba = partitionStartLba + (blockNum * spb)
                readSectors(connection, endpoints, lba, spb, logicalBlockSize)
            },
            writeBlock = { blockNum, data ->
                val spb = (data.size / logicalBlockSize).coerceAtLeast(1)
                val lba = partitionStartLba + (blockNum * spb)
                writeSectors(connection, endpoints, lba, data, logicalBlockSize)
            },
            syncCache = {
                sendSynchronizeCache(connection, endpoints)
            }
        )
    }

    private data class BulkEndpoints(val inEp: UsbEndpoint, val outEp: UsbEndpoint)

    /**
     * Claims the Bulk-Only Transport (BOT, 0x50) interface and explicitly invokes `setInterface(usbInterface)`
     * so modern UASP SSDs (Samsung T7/T9, SanDisk Extreme, Crucial X8/X9, NVMe enclosures) switch cleanly
     * from Alternate Setting 1 (UAS, 0x62) back to Alternate Setting 0 (BOT, 0x50).
     * Optionally drains initial Unit Attention / Power-On Reset states via TEST UNIT READY + REQUEST SENSE.
     */
    private fun claimAndPrepareBotInterface(
        connection: UsbDeviceConnection,
        usbInterface: UsbInterface,
        endpoints: BulkEndpoints,
        warmupUnitReady: Boolean = false
    ): Boolean {
        if (!connection.claimInterface(usbInterface, true)) return false
        // Critical on UASP drives: switches hardware controller out of UAS (alt 1) into BOT (alt 0)
        runCatching { connection.setInterface(usbInterface) }
        if (warmupUnitReady) {
            for (attempt in 0 until 3) {
                val tur = sendScsiReadCommandOnce(
                    connection,
                    endpoints,
                    byteArrayOf(0x00, 0, 0, 0, 0, 0),
                    0
                )
                if (tur.ok) break
                if (tur.cswStatus == 1) {
                    // Drain CHECK CONDITION / Unit Attention (Power On / Reset Occurred)
                    sendScsiReadCommandOnce(
                        connection,
                        endpoints,
                        byteArrayOf(0x03, 0, 0, 0, 18, 0),
                        18
                    )
                    runCatching { Thread.sleep(60L) }
                } else {
                    performBotReset(connection, usbInterface.id, endpoints)
                    runCatching { Thread.sleep(80L) }
                }
            }
        }
        return true
    }

    private fun performBotReset(
        connection: UsbDeviceConnection,
        interfaceId: Int,
        endpoints: BulkEndpoints
    ) {
        // USB Mass Storage Class Bulk-Only Reset (bmRequestType=0x21, bRequest=0xFF)
        runCatching { connection.controlTransfer(0x21, 0xFF, 0, interfaceId, null, 0, 1_500) }
        clearEndpointHalt(connection, endpoints.inEp)
        clearEndpointHalt(connection, endpoints.outEp)
    }

    private fun clearEndpointHalt(connection: UsbDeviceConnection, endpoint: UsbEndpoint) {
        // Standard USB CLEAR_FEATURE(ENDPOINT_HALT): bmRequestType=0x02, bRequest=0x01, wValue=0, wIndex=epAddr
        runCatching { connection.controlTransfer(0x02, 0x01, 0, endpoint.address, null, 0, 1_500) }
    }

    private fun findMassStorageInterface(device: UsbDevice): UsbInterface? {
        // Prefer standard SCSI Bulk-Only Transport (Class 8, Subclass 6, Protocol 0x50) with valid Bulk IN/OUT endpoints
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                intf.interfaceSubclass == 6 &&
                intf.interfaceProtocol == 0x50 &&
                findBulkEndpoints(intf) != null
            ) {
                return intf
            }
        }
        // Also scan all configuration interfaces (some OEM HALs list alternate settings under configuration 0)
        for (c in 0 until device.configurationCount) {
            val cfg = runCatching { device.getConfiguration(c) }.getOrNull() ?: continue
            for (i in 0 until cfg.interfaceCount) {
                val intf = cfg.getInterface(i)
                if (intf.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                    intf.interfaceProtocol == 0x50 &&
                    findBulkEndpoints(intf) != null
                ) {
                    return intf
                }
            }
        }
        // Fallback: any Mass Storage BOT (0x50) subclass (e.g., RBC / SFF-8070i) with Bulk IN/OUT endpoints
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            if (intf.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                intf.interfaceProtocol != 0x62 && // Never send BOT CBW to a UAS (0x62) interface
                findBulkEndpoints(intf) != null
            ) {
                return intf
            }
        }
        return null
    }

    private fun findBulkEndpoints(usbInterface: UsbInterface): BulkEndpoints? {
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null
        for (i in 0 until usbInterface.endpointCount) {
            val ep = usbInterface.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN && inEp == null) inEp = ep
                else if (ep.direction == UsbConstants.USB_DIR_OUT && outEp == null) outEp = ep
            }
        }
        return if (inEp != null && outEp != null) BulkEndpoints(inEp, outEp) else null
    }

    private fun createExFatReader(
        deviceId: Int,
        connection: UsbDeviceConnection,
        endpoints: BulkEndpoints,
        partitionStartLba: Long,
        logicalBlockSize: Int
    ): ExFatReadOnlyReader {
        return ExFatReadOnlyReader(
            readPartitionSectors = { relSector, sectorCount, blkSz ->
                val lba = partitionStartLba + relSector
                if (sectorCount <= 64) {
                    readSectorsCached(deviceId, connection, endpoints, lba, sectorCount, blkSz)
                } else {
                    readSectors(connection, endpoints, lba, sectorCount, blkSz)
                }
            },
            logicalBlockSize = logicalBlockSize
        )
    }

    private fun createApfsReader(
        deviceId: Int,
        connection: UsbDeviceConnection,
        endpoints: BulkEndpoints,
        partitionStartLba: Long,
        logicalBlockSize: Int,
        volumeKeyMaterial: ApfsRamKeyVault.VolumeKeyMaterial? = null
    ): ApfsReadOnlyReader {
        return ApfsReadOnlyReader(
            readContainerBlock = { blockNum, apfsBlockSize ->
                val sectorsPerBlock = (apfsBlockSize / logicalBlockSize).coerceAtLeast(1)
                val lba = partitionStartLba + (blockNum * sectorsPerBlock)
                readSectorsCached(deviceId, connection, endpoints, lba, sectorsPerBlock, logicalBlockSize)
            },
            readContainerBlocks = { startBlock, blockCount, apfsBlockSize ->
                val sectorsPerBlock = (apfsBlockSize / logicalBlockSize).coerceAtLeast(1)
                val lba = partitionStartLba + (startBlock * sectorsPerBlock)
                val totalSectors = (blockCount * sectorsPerBlock).coerceAtMost(512)
                readSectors(connection, endpoints, lba, totalSectors, logicalBlockSize)
            },
            volumeKeyMaterial = volumeKeyMaterial
        )
    }

    private fun readSectorsCached(
        deviceId: Int,
        connection: UsbDeviceConnection,
        endpoints: BulkEndpoints,
        lba: Long,
        sectorCount: Int,
        blockSize: Int
    ): ByteArray? {
        val key = "$deviceId:$lba:$sectorCount"
        synchronized(sectorCache) {
            sectorCache[key]?.let { return it }
        }
        val fetched = readSectors(connection, endpoints, lba, sectorCount, blockSize) ?: return null
        if (fetched.size <= 32 * 1024) {
            synchronized(sectorCache) {
                sectorCache[key] = fetched
            }
        }
        return fetched
    }

    private fun readSectors(
        connection: UsbDeviceConnection,
        endpoints: BulkEndpoints,
        lba: Long,
        sectorCount: Int,
        blockSize: Int
    ): ByteArray? {
        if (lba < 0L || sectorCount <= 0 || sectorCount > 0xFFFF) return null
        return if (lba <= 0xFFFFFFFFL) {
            // SCSI READ(10) command (0x28) — strictly read-only
            val cdb = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN).apply {
                put(0x28.toByte())
                put(0)
                putInt(lba.toInt())
                put(0)
                putShort(sectorCount.toShort())
                put(0)
            }.array()
            sendScsiReadCommand(connection, endpoints, cdb, sectorCount * blockSize)
        } else {
            // SCSI READ(16) command (0x88) for >2 TB LBA addresses — strictly read-only
            val cdb16 = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN).apply {
                put(0x88.toByte())
                put(0)
                putLong(lba)
                putInt(sectorCount)
                put(0)
                put(0)
            }.array()
            sendScsiReadCommand(connection, endpoints, cdb16, sectorCount * blockSize)
        }
    }

    private data class ScsiReadAttempt(val ok: Boolean, val data: ByteArray?, val cswStatus: Int)

    private fun sendScsiReadCommand(
        connection: UsbDeviceConnection,
        endpoints: BulkEndpoints,
        cdb: ByteArray,
        expectedBytes: Int
    ): ByteArray? {
        val first = sendScsiReadCommandOnce(connection, endpoints, cdb, expectedBytes)
        if (first.ok) return first.data

        // Per USB BOT Spec 6.7.2: recover cleanly from Unit Attention (CHECK CONDITION = 1) or endpoint stall
        if (first.cswStatus == 1) {
            // Drain SCSI sense data via REQUEST SENSE (0x03) and retry the read once
            sendScsiReadCommandOnce(connection, endpoints, byteArrayOf(0x03, 0, 0, 0, 18, 0), 18)
            val retry = sendScsiReadCommandOnce(connection, endpoints, cdb, expectedBytes)
            return if (retry.ok) retry.data else null
        }
        if (first.cswStatus == 2 || first.cswStatus < 0) {
            // Phase error or bus stall: clear endpoint halts and retry once
            clearEndpointHalt(connection, endpoints.inEp)
            clearEndpointHalt(connection, endpoints.outEp)
            val retry = sendScsiReadCommandOnce(connection, endpoints, cdb, expectedBytes)
            return if (retry.ok) retry.data else null
        }
        return null
    }

    private fun sendScsiReadCommandOnce(
        connection: UsbDeviceConnection,
        endpoints: BulkEndpoints,
        cdb: ByteArray,
        expectedBytes: Int
    ): ScsiReadAttempt {
        val tag = cbwTagCounter.incrementAndGet()
        val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x43425355) // "USBC" CBW signature
            putInt(tag)
            putInt(expectedBytes)
            put(if (expectedBytes > 0) 0x80.toByte() else 0x00.toByte()) // Direction: Device-to-Host IN
            put(0) // LUN 0
            put(cdb.size.toByte())
            put(cdb)
        }.array()

        val cbwSent = connection.bulkTransfer(endpoints.outEp, cbw, cbw.size, 3_000)
        if (cbwSent != 31) {
            clearEndpointHalt(connection, endpoints.outEp)
            return ScsiReadAttempt(false, null, -1)
        }

        val dataBuffer = if (expectedBytes > 0) ByteArray(expectedBytes) else ByteArray(0)
        var dataStalled = false
        var offset = 0
        if (expectedBytes > 0) {
            val maxPacketSize = endpoints.inEp.maxPacketSize.coerceAtLeast(64)
            while (offset < expectedBytes) {
                // Cap per-call size at 16 KB (Linux MAX_USBFS_BUFFER_SIZE) so every Android kernel accepts the URB cleanly
                val chunkLen = min(16_384, expectedBytes - offset)
                val read = connection.bulkTransfer(endpoints.inEp, dataBuffer, offset, chunkLen, 4_000)
                if (read < 0) {
                    // Per USB BOT spec: clear STALL on IN pipe before reading 13-byte CSW
                    clearEndpointHalt(connection, endpoints.inEp)
                    dataStalled = true
                    break
                }
                if (read == 0) break
                offset += read
                // Per USB Bulk-Only Transport spec, only an actual short packet (< maxPacketSize multiple) terminates transfer early
                if (read % maxPacketSize != 0) break
            }
        }

        // Read 13-byte Command Status Wrapper (CSW) and validate "USBS" signature + tag
        val csw = ByteArray(13)
        var cswRead = connection.bulkTransfer(endpoints.inEp, csw, csw.size, 3_000)
        if (cswRead < 0) {
            clearEndpointHalt(connection, endpoints.inEp)
            cswRead = connection.bulkTransfer(endpoints.inEp, csw, csw.size, 3_000)
        }
        if (cswRead != 13) return ScsiReadAttempt(false, null, -2)
        val cswBuf = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
        val cswSig = cswBuf.getInt(0)
        val cswTag = cswBuf.getInt(4)
        if (cswSig != 0x53425355 || cswTag != tag) return ScsiReadAttempt(false, null, 2)
        val cswStatus = csw[12].toInt() and 0xFF
        if (cswStatus != 0 || dataStalled) return ScsiReadAttempt(false, null, cswStatus)
        if (offset < expectedBytes && expectedBytes >= 512) return ScsiReadAttempt(false, null, -3)
        return ScsiReadAttempt(true, dataBuffer, 0)
    }

    /**
     * Strictly private SCSI WRITE(10) / WRITE(16) helper invoked ONLY by ApfsCowWriteEngine.
     */
    private fun writeSectors(
        connection: UsbDeviceConnection,
        endpoints: BulkEndpoints,
        lba: Long,
        data: ByteArray,
        blockSize: Int
    ): Boolean {
        if (lba < 0L || data.isEmpty() || data.size % blockSize != 0) return false
        val sectorCount = data.size / blockSize
        if (sectorCount <= 0 || sectorCount > 0xFFFF) return false
        return if (lba <= 0xFFFFFFFFL) {
            val cdb = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN).apply {
                put(0x2A.toByte()) // SCSI WRITE(10)
                put(0)
                putInt(lba.toInt())
                put(0)
                putShort(sectorCount.toShort())
                put(0)
            }.array()
            sendScsiWriteCommand(connection, endpoints, cdb, data)
        } else {
            val cdb16 = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN).apply {
                put(0x8A.toByte()) // SCSI WRITE(16)
                put(0)
                putLong(lba)
                putInt(sectorCount)
                put(0)
                put(0)
            }.array()
            sendScsiWriteCommand(connection, endpoints, cdb16, data)
        }
    }

    private fun sendScsiWriteCommand(
        connection: UsbDeviceConnection,
        endpoints: BulkEndpoints,
        cdb: ByteArray,
        payload: ByteArray
    ): Boolean {
        val tag = cbwTagCounter.incrementAndGet()
        val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x43425355) // "USBC"
            putInt(tag)
            putInt(payload.size)
            put(0x00.toByte()) // Direction: Host-to-Device OUT
            put(0) // LUN 0
            put(cdb.size.toByte())
            put(cdb)
        }.array()

        if (connection.bulkTransfer(endpoints.outEp, cbw, cbw.size, 3_000) != 31) return false

        var offset = 0
        while (offset < payload.size) {
            val chunkLen = min(16_384, payload.size - offset)
            val sent = connection.bulkTransfer(endpoints.outEp, payload, offset, chunkLen, 4_000)
            if (sent <= 0) return false
            offset += sent
        }

        val csw = ByteArray(13)
        if (connection.bulkTransfer(endpoints.inEp, csw, csw.size, 4_000) != 13) return false
        val cswBuf = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
        if (cswBuf.getInt(0) != 0x53425355 || cswBuf.getInt(4) != tag) return false
        return (csw[12].toInt() and 0xFF) == 0
    }

    /**
     * SCSI SYNCHRONIZE CACHE(10) (0x35) — forces SSD DRAM write cache to non-volatile NAND flash.
     */
    private fun sendSynchronizeCache(
        connection: UsbDeviceConnection,
        endpoints: BulkEndpoints
    ): Boolean {
        val cdb = ByteArray(10).apply { this[0] = 0x35.toByte() }
        return sendScsiReadCommand(connection, endpoints, cdb, 0) != null
    }

    private fun inferUsbSpeedLabel(device: UsbDevice): String {
        val maxPacket = (0 until device.interfaceCount).flatMap { i ->
            val intf = device.getInterface(i)
            (0 until intf.endpointCount).map { j -> intf.getEndpoint(j).maxPacketSize }
        }.maxOrNull() ?: 64

        return when {
            maxPacket >= 1024 -> "USB 3.x SuperSpeed (5–10 Gbps)"
            maxPacket >= 512 -> "USB 2.0 High-Speed (480 Mbps)"
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> "USB-C OTG"
            else -> "USB OTG"
        }
    }

    private fun guessMimeFromName(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "heic", "heif" -> "image/heic"
        "pdf" -> "application/pdf"
        "mp4", "mov", "m4v" -> "video/mp4"
        "mp3", "m4a", "wav", "flac" -> "audio/*"
        "txt", "md", "json", "xml", "csv", "kt", "swift", "py", "js" -> "text/plain"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }
}
