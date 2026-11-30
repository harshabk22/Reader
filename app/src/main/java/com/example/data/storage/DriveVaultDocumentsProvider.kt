package com.example.data.storage

import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.util.Base64
import com.example.R
import com.example.data.usb.ApfsReadOnlyReader
import com.example.data.usb.UsbStorageRegistry
import com.example.domain.model.FilesystemType
import com.example.domain.model.PartitionInfo
import com.example.domain.model.StorageItem
import com.example.domain.model.UsbHardwareDevice
import com.example.domain.model.VolumeEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.FileNotFoundException

/**
 * Strictly READ-ONLY Android Storage Access Framework DocumentsProvider exposing connected
 * Mac APFS and HFS+/HFSX USB-C SSD volumes system-wide to Android Files, VLC, Gmail,
 * Lightroom, and other apps without copying files to phone storage.
 *
 * SECURITY & SAFETY GUARANTEE:
 * - Zero write flags are ever advertised on roots or documents.
 * - Any non-read openDocument mode (e.g. "w", "rw", "wa") is immediately rejected with SecurityException.
 * - Streams directly off the SSD via seekable kernel FUSE ProxyFileDescriptor (API 26+) or read-only pipe.
 */
class DriveVaultDocumentsProvider : DocumentsProvider() {

    companion object {
        const val AUTHORITY = "com.aistudio.drivevault.kxzpmr.documents"

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_AVAILABLE_BYTES
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
            Document.COLUMN_SIZE
        )

        fun buildRootId(deviceId: Int, partitionIndex: Int): String =
            "dv_root:$deviceId:$partitionIndex"

        fun buildRootDocId(deviceId: Int, partitionIndex: Int): String =
            "root:$deviceId:$partitionIndex"

        fun encodeEntryDocId(deviceId: Int, partitionIndex: Int, item: StorageItem): String {
            val nodeId = item.apfsInodeId ?: item.hfsCnid?.toLong() ?: item.exFatFirstCluster ?: 0L
            val privateId = item.apfsPrivateId ?: if (item.exFatFirstCluster != null) {
                if (item.exFatNoFatChain) 1L else 0L
            } else {
                nodeId
            }
            val hfsStart = item.hfsExtentStartBlock ?: -1L
            val hfsCount = item.hfsExtentBlockCount ?: 0L
            val nameB64 = Base64.encodeToString(
                item.name.toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )
            val base = "entry:$deviceId:$partitionIndex:$nodeId:$privateId:${item.sizeBytes}:${if (item.isDirectory) 1 else 0}:${if (item.isDecmpfsCompressed) 1 else 0}:$hfsStart:$hfsCount:$nameB64"
            return if (item.hfsExtents.size > 1) {
                val encodedExtents = item.hfsExtents.joinToString(";") { "${it.first},${it.second}" }
                "$base:$encodedExtents"
            } else {
                base
            }
        }

        fun buildDocumentUriForItem(deviceId: Int, partitionIndex: Int, item: StorageItem): Uri {
            val docId = encodeEntryDocId(deviceId, partitionIndex, item)
            return DocumentsContract.buildDocumentUri(AUTHORITY, docId)
        }
    }

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_ROOT_PROJECTION)
        val devices = UsbStorageRegistry.connectedDevicesSnapshot
        devices.forEach { dev ->
            dev.partitions
                .filter {
                    it.canBrowseReadOnly && (
                        it.filesystem == FilesystemType.APFS ||
                            it.filesystem == FilesystemType.HFS_PLUS ||
                            it.filesystem == FilesystemType.HFSX ||
                            it.filesystem == FilesystemType.EXFAT
                        )
                }
                .forEach { part ->
                    val rootId = buildRootId(dev.deviceId, part.index)
                    val docId = buildRootDocId(dev.deviceId, part.index)
                    val summary = buildString {
                        append(part.filesystem.displayName)
                        append(" · Read-Only")
                        if (part.isFileVaultUnlocked) append(" · Unlocked")
                    }
                    result.newRow().apply {
                        add(Root.COLUMN_ROOT_ID, rootId)
                        add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY)
                        add(Root.COLUMN_ICON, R.mipmap.ic_launcher)
                        add(Root.COLUMN_TITLE, "${part.name} (DriveVault)")
                        add(Root.COLUMN_SUMMARY, summary)
                        add(Root.COLUMN_DOCUMENT_ID, docId)
                        add(Root.COLUMN_AVAILABLE_BYTES, part.sizeBytes.coerceAtLeast(0L))
                    }
                }
        }
        return result
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val parsed = parseDocId(documentId)
            ?: throw FileNotFoundException("Unknown DriveVault document: $documentId")

        when (parsed) {
            is ParsedDocId.Root -> {
                val (_, part) = findDeviceAndPartition(parsed.deviceId, parsed.partitionIndex)
                    ?: throw FileNotFoundException("Mac SSD partition is disconnected.")
                result.newRow().apply {
                    add(Document.COLUMN_DOCUMENT_ID, documentId)
                    add(Document.COLUMN_MIME_TYPE, Document.MIME_TYPE_DIR)
                    add(Document.COLUMN_DISPLAY_NAME, part.name)
                    add(Document.COLUMN_LAST_MODIFIED, System.currentTimeMillis())
                    add(Document.COLUMN_FLAGS, 0)
                    add(Document.COLUMN_SIZE, part.sizeBytes.coerceAtLeast(0L))
                }
            }
            is ParsedDocId.Entry -> {
                result.newRow().apply {
                    add(Document.COLUMN_DOCUMENT_ID, documentId)
                    add(
                        Document.COLUMN_MIME_TYPE,
                        if (parsed.isDir) Document.MIME_TYPE_DIR else guessMimeType(parsed.name)
                    )
                    add(Document.COLUMN_DISPLAY_NAME, parsed.name)
                    add(Document.COLUMN_LAST_MODIFIED, System.currentTimeMillis())
                    add(Document.COLUMN_FLAGS, 0)
                    add(Document.COLUMN_SIZE, if (parsed.isDir) 0L else parsed.sizeBytes)
                }
            }
        }
        return result
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val result = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)
        val ctx = context ?: return result
        val parsed = parseDocId(parentDocumentId) ?: return result

        val (hwDev, part) = findDeviceAndPartition(parsed.deviceId, parsed.partitionIndex) ?: return result
        val engine = UsbStorageRegistry.getUsbEngine(ctx)
        val usbDev = engine.findAndroidUsbDevice(hwDev.deviceId) ?: return result

        val children: List<StorageItem> = runBlocking(Dispatchers.IO) {
            when (part.filesystem) {
                FilesystemType.APFS -> {
                    val parentInode = when (parsed) {
                        is ParsedDocId.Root -> ApfsReadOnlyReader.ROOT_DIR_INODE
                        is ParsedDocId.Entry -> parsed.nodeId
                    }
                    engine.listApfsDirectoryReadOnly(
                        device = usbDev,
                        partition = part,
                        parentInodeId = parentInode,
                        logicalBlockSize = hwDev.logicalBlockSize,
                        shouldAbortIoProvider = UsbStorageRegistry.isIoAbortedProvider
                    ).getOrDefault(emptyList())
                }
                FilesystemType.EXFAT -> {
                    val dirCluster = when (parsed) {
                        is ParsedDocId.Root -> null
                        is ParsedDocId.Entry -> parsed.nodeId
                    }
                    val noFatChain = parsed is ParsedDocId.Entry && parsed.privateId == 1L
                    engine.listExFatDirectoryReadOnly(
                        device = usbDev,
                        partition = part,
                        dirFirstCluster = dirCluster,
                        noFatChain = noFatChain,
                        logicalBlockSize = hwDev.logicalBlockSize,
                        shouldAbortIoProvider = UsbStorageRegistry.isIoAbortedProvider
                    ).getOrDefault(emptyList())
                }
                else -> {
                    val parentCnid = when (parsed) {
                        is ParsedDocId.Root -> 2
                        is ParsedDocId.Entry -> parsed.nodeId.toInt()
                    }
                    engine.listHfsPlusDirectoryReadOnly(
                        device = usbDev,
                        partition = part,
                        parentCnid = parentCnid,
                        logicalBlockSize = hwDev.logicalBlockSize,
                        shouldAbortIoProvider = UsbStorageRegistry.isIoAbortedProvider
                    ).getOrDefault(emptyList())
                }
            }
        }

        children.forEach { item ->
            val docId = encodeEntryDocId(hwDev.deviceId, part.index, item)
            result.newRow().apply {
                add(Document.COLUMN_DOCUMENT_ID, docId)
                add(
                    Document.COLUMN_MIME_TYPE,
                    if (item.isDirectory) Document.MIME_TYPE_DIR else item.mimeType
                )
                add(Document.COLUMN_DISPLAY_NAME, item.name)
                add(Document.COLUMN_LAST_MODIFIED, item.lastModifiedMillis)
                add(Document.COLUMN_FLAGS, 0) // Strictly Read-Only: zero write/delete/rename flags
                add(Document.COLUMN_SIZE, if (item.isDirectory) 0L else item.sizeBytes)
            }
        }
        return result
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {
        if (mode != "r") {
            throw SecurityException("DriveVault DocumentsProvider is strictly Read-Only. Write mode '$mode' is blocked.")
        }
        val ctx = context ?: throw FileNotFoundException("Provider context unavailable.")
        val parsed = parseDocId(documentId) as? ParsedDocId.Entry
            ?: throw FileNotFoundException("Cannot open directory or invalid document: $documentId")
        if (parsed.isDir) {
            throw FileNotFoundException("Document is a directory.")
        }

        val (hwDev, part) = findDeviceAndPartition(parsed.deviceId, parsed.partitionIndex)
            ?: throw FileNotFoundException("Mac SSD partition is no longer connected.")
        val engine = UsbStorageRegistry.getUsbEngine(ctx)
        val usbDev = engine.findAndroidUsbDevice(hwDev.deviceId)
            ?: throw FileNotFoundException("USB SSD device is no longer attached.")

        val item = StorageItem(
            id = documentId,
            uriString = "usb-doc://$documentId",
            name = parsed.name,
            mimeType = guessMimeType(parsed.name),
            sizeBytes = parsed.sizeBytes,
            lastModifiedMillis = 0L,
            isDirectory = false,
            engine = VolumeEngine.USB_RAW_READ_ONLY,
            hfsCnid = if (part.filesystem == FilesystemType.HFS_PLUS || part.filesystem == FilesystemType.HFSX) parsed.nodeId.toInt() else null,
            hfsExtentStartBlock = parsed.hfsStartBlock.takeIf { it >= 0L },
            hfsExtentBlockCount = parsed.hfsBlockCount.takeIf { it > 0L },
            hfsExtents = parsed.hfsExtents,
            apfsInodeId = if (part.filesystem == FilesystemType.APFS) parsed.nodeId else null,
            apfsPrivateId = if (part.filesystem == FilesystemType.APFS) parsed.privateId else null,
            isDecmpfsCompressed = parsed.isCompressed,
            exFatFirstCluster = if (part.filesystem == FilesystemType.EXFAT) parsed.nodeId else null,
            exFatNoFatChain = part.filesystem == FilesystemType.EXFAT && parsed.privateId == 1L
        )

        val abortCheck = {
            (signal?.isCanceled == true) || UsbStorageRegistry.isIoAbortedProvider()
        }

        // Prefer seekable kernel FUSE ProxyFileDescriptor (API 26+) so VLC / PDF / Gallery can seek 20 GB+ files directly
        val proxyHandle = runBlocking(Dispatchers.IO) {
            engine.openReadOnlySeekableProxyFd(
                device = usbDev,
                partition = part,
                item = item,
                logicalBlockSize = hwDev.logicalBlockSize,
                shouldAbortIoProvider = abortCheck
            )
        }
        if (proxyHandle != null) {
            return proxyHandle.pfd
        }

        // Fallback streaming read-only pipe for API < 26 or zero-byte files
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        Thread {
            writeEnd.use { outPfd ->
                ParcelFileDescriptor.AutoCloseOutputStream(outPfd).use { outStream ->
                    runBlocking(Dispatchers.IO) {
                        when (part.filesystem) {
                            FilesystemType.APFS -> {
                                engine.exportApfsFileReadOnly(
                                    device = usbDev,
                                    partition = part,
                                    item = item,
                                    logicalBlockSize = hwDev.logicalBlockSize,
                                    outputStream = outStream,
                                    shouldAbortIoProvider = abortCheck
                                )
                            }
                            FilesystemType.EXFAT -> {
                                engine.exportExFatFileReadOnly(
                                    device = usbDev,
                                    partition = part,
                                    item = item,
                                    logicalBlockSize = hwDev.logicalBlockSize,
                                    outputStream = outStream,
                                    shouldAbortIoProvider = abortCheck
                                )
                            }
                            else -> {
                                engine.exportHfsPlusFileReadOnly(
                                    device = usbDev,
                                    partition = part,
                                    item = item,
                                    logicalBlockSize = hwDev.logicalBlockSize,
                                    outputStream = outStream,
                                    shouldAbortIoProvider = abortCheck,
                                    onProgress = {}
                                )
                            }
                        }
                    }
                }
            }
        }.start()
        return readEnd
    }

    private fun findDeviceAndPartition(deviceId: Int, partitionIndex: Int): Pair<UsbHardwareDevice, PartitionInfo>? {
        val dev = UsbStorageRegistry.connectedDevicesSnapshot.firstOrNull { it.deviceId == deviceId } ?: return null
        val part = dev.partitions.firstOrNull { it.index == partitionIndex } ?: return null
        return dev to part
    }

    private sealed class ParsedDocId(val deviceId: Int, val partitionIndex: Int) {
        class Root(deviceId: Int, partitionIndex: Int) : ParsedDocId(deviceId, partitionIndex)
        class Entry(
            deviceId: Int,
            partitionIndex: Int,
            val nodeId: Long,
            val privateId: Long,
            val sizeBytes: Long,
            val isDir: Boolean,
            val isCompressed: Boolean,
            val hfsStartBlock: Long,
            val hfsBlockCount: Long,
            val name: String,
            val hfsExtents: List<Pair<Long, Long>> = emptyList()
        ) : ParsedDocId(deviceId, partitionIndex)
    }

    private fun parseDocId(docId: String): ParsedDocId? {
        val parts = docId.split(':')
        if (parts.size == 3 && parts[0] == "root") {
            val devId = parts[1].toIntOrNull() ?: return null
            val partIdx = parts[2].toIntOrNull() ?: return null
            return ParsedDocId.Root(devId, partIdx)
        }
        if ((parts.size == 11 || parts.size == 12) && parts[0] == "entry") {
            val devId = parts[1].toIntOrNull() ?: return null
            val partIdx = parts[2].toIntOrNull() ?: return null
            val nodeId = parts[3].toLongOrNull() ?: return null
            val privateId = parts[4].toLongOrNull() ?: return null
            val size = parts[5].toLongOrNull() ?: return null
            val isDir = parts[6] == "1"
            val isComp = parts[7] == "1"
            val hfsStart = parts[8].toLongOrNull() ?: -1L
            val hfsCount = parts[9].toLongOrNull() ?: 0L
            val name = runCatching {
                String(Base64.decode(parts[10], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8)
            }.getOrDefault("File")
            val hfsExtents = if (parts.size == 12 && parts[11].isNotBlank()) {
                parts[11].split(';').mapNotNull { token ->
                    val pair = token.split(',')
                    val s = pair.getOrNull(0)?.toLongOrNull()
                    val c = pair.getOrNull(1)?.toLongOrNull()
                    if (s != null && c != null && c > 0L) s to c else null
                }
            } else {
                emptyList()
            }
            return ParsedDocId.Entry(devId, partIdx, nodeId, privateId, size, isDir, isComp, hfsStart, hfsCount, name, hfsExtents)
        }
        return null
    }

    private fun guessMimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "heic", "heif" -> "image/heic"
        "pdf" -> "application/pdf"
        "mp4", "mov", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "mp3", "m4a", "wav", "flac" -> "audio/*"
        "txt", "md", "json", "xml", "csv", "kt", "swift", "py", "js" -> "text/plain"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }
}
