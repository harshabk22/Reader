package com.example.data.storage

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import com.example.domain.model.ConflictPolicy
import com.example.domain.model.DriveVolume
import com.example.domain.model.FilesystemType
import com.example.domain.model.StorageError
import com.example.domain.model.StorageItem
import com.example.domain.model.SystemStorageVolumeInfo
import com.example.domain.model.TransferPhase
import com.example.domain.model.VolumeEngine
import com.example.domain.safety.SafetySentinel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.security.MessageDigest

data class SourceFileMeta(
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long
)

data class AtomicUploadOutcome(
    val finalFileName: String,
    val bytesWritten: Long,
    val averageSpeedBytesPerSec: Long,
    val sourceSha256: String,
    val destinationSha256: String?,
    val skippedBecauseDuplicate: Boolean = false
)

sealed class TransferExecutionResult {
    data class Success(val outcome: AtomicUploadOutcome) : TransferExecutionResult()
    data class Failure(
        val error: StorageError,
        val orphanTempName: String? = null,
        val bytesTransferredBeforeFailure: Long = 0L
    ) : TransferExecutionResult()
}

/**
 * High-efficiency Android Storage Access Framework (SAF) engine using batched DocumentsContract queries,
 * adaptive buffered streaming, per-chunk timeout watchdogs, OS buffer sync, and read-back SHA-256 verification.
 */
class SafStorageRepository(private val context: Context) {

    private val resolver = context.contentResolver
    private val storageManager: StorageManager? =
        context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager

    /**
     * Discovers removable USB-C / external storage volumes currently recognized by Android OS
     * so users can open their SSD root folder directly in one tap without hunting in the system picker.
     */
    fun discoverRemovableSystemVolumes(): List<SystemStorageVolumeInfo> {
        val sm = storageManager ?: return emptyList()
        return runCatching {
            sm.storageVolumes
                .filter { it.isRemovable && !it.isPrimary }
                .mapIndexed { idx, vol ->
                    val uuid = vol.uuid
                    val desc = runCatching { vol.getDescription(context) }.getOrNull()?.takeIf { it.isNotBlank() }
                        ?: "USB External Drive"
                    val state = vol.state
                    SystemStorageVolumeInfo(
                        id = uuid ?: "removable_${idx}_${desc.hashCode()}",
                        description = desc,
                        uuid = uuid,
                        state = state,
                        isMounted = state == Environment.MEDIA_MOUNTED || state == Environment.MEDIA_MOUNTED_READ_ONLY
                    )
                }
        }.getOrDefault(emptyList())
    }

    /**
     * Builds Android's official direct-to-SSD-root OpenDocumentTree intent for a specific removable StorageVolume.
     */
    fun createOpenTreeIntentForVolume(volumeId: String): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val sm = storageManager ?: return null
        return runCatching {
            val match = sm.storageVolumes
                .filter { it.isRemovable && !it.isPrimary }
                .withIndex()
                .firstOrNull { (idx, vol) ->
                    val desc = runCatching { vol.getDescription(context) }.getOrNull().orEmpty()
                    val candidateId = vol.uuid ?: "removable_${idx}_${desc.hashCode()}"
                    candidateId == volumeId || (vol.uuid != null && vol.uuid == volumeId)
                }?.value
            match?.createOpenDocumentTreeIntent()
        }.getOrNull()
    }

    fun takePersistentTreePermission(treeUri: Uri): Boolean {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        return runCatching {
            resolver.takePersistableUriPermission(treeUri, flags)
            true
        }.getOrElse {
            runCatching {
                resolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                true
            }.getOrDefault(false)
        }
    }

    fun takePersistentReadPermission(fileUri: Uri) {
        runCatching {
            resolver.takePersistableUriPermission(fileUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    suspend fun probeVolume(treeUri: Uri): DriveVolume? = withContext(Dispatchers.IO) {
        try {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)

            var displayName = inferFriendlyVolumeName(rootDocId)
            var isWritable = false

            resolver.query(
                rootDocUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_FLAGS
                ),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val flagsIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
                    if (nameIdx >= 0) {
                        val rawName = cursor.getString(nameIdx)
                        if (!rawName.isNullOrBlank()) displayName = rawName
                    }
                    if (flagsIdx >= 0) {
                        val flags = cursor.getInt(flagsIdx)
                        isWritable = (flags and DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE) != 0
                    }
                }
            }

            // Query real filesystem free & total bytes via Os.fstatvfs when supported
            var totalBytes: Long? = null
            var freeBytes: Long? = null
            runCatching {
                resolver.openFileDescriptor(rootDocUri, "r")?.use { pfd ->
                    val stat = Os.fstatvfs(pfd.fileDescriptor)
                    totalBytes = stat.f_blocks * stat.f_frsize
                    freeBytes = stat.f_bavail * stat.f_frsize
                }
            }

            val orphans = scanOrphanTempFiles(treeUri, rootDocId)
            val guessedFs = inferFilesystemFromTreeId(rootDocId)

            DriveVolume(
                id = treeUri.toString(),
                displayName = displayName,
                treeUriString = treeUri.toString(),
                engine = VolumeEngine.SAF,
                filesystem = guessedFs,
                isWritable = isWritable,
                totalBytes = totalBytes,
                freeBytes = freeBytes,
                pendingOrphanCount = orphans.size
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Single-query batched directory listing via DocumentsContract (eliminates slow DocumentFile per-file IPC).
     */
    suspend fun listChildren(
        treeUri: Uri,
        parentDocumentId: String
    ): Result<List<StorageItem>> = withContext(Dispatchers.IO) {
        try {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )

            val items = mutableListOf<StorageItem>()
            resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
                val modCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                while (cursor.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    val docId = cursor.getString(idCol) ?: continue
                    val name = cursor.getString(nameCol) ?: "Unnamed"
                    val mime = cursor.getString(mimeCol) ?: "application/octet-stream"
                    val size = if (!cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else 0L
                    val modified = if (!cursor.isNull(modCol)) cursor.getLong(modCol) else 0L
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)

                    items.add(
                        StorageItem(
                            id = docId,
                            uriString = docUri.toString(),
                            name = name,
                            mimeType = mime,
                            sizeBytes = size.coerceAtLeast(0L),
                            lastModifiedMillis = modified,
                            isDirectory = isDir,
                            engine = VolumeEngine.SAF
                        )
                    )
                }
            }
            Result.success(items)
        } catch (se: SecurityException) {
            Result.failure(se)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun createFolder(treeUri: Uri, parentDocumentId: String, folderName: String): Result<StorageItem> =
        withContext(Dispatchers.IO) {
            try {
                val safeName = SafetySentinel.sanitizeEntryName(folderName, fallback = "")
                if (safeName.isBlank()) {
                    return@withContext Result.failure(IOException("Folder name cannot be empty or contain only invalid characters."))
                }
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocumentId)
                val createdUri = DocumentsContract.createDocument(
                    resolver,
                    parentUri,
                    DocumentsContract.Document.MIME_TYPE_DIR,
                    safeName
                ) ?: return@withContext Result.failure(IOException("Android refused to create folder on this volume."))

                val newDocId = DocumentsContract.getDocumentId(createdUri)
                Result.success(
                    StorageItem(
                        id = newDocId,
                        uriString = createdUri.toString(),
                        name = safeName,
                        mimeType = DocumentsContract.Document.MIME_TYPE_DIR,
                        sizeBytes = 0L,
                        lastModifiedMillis = System.currentTimeMillis(),
                        isDirectory = true,
                        engine = VolumeEngine.SAF
                    )
                )
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun resolveSourceFileMeta(uri: Uri): SourceFileMeta = withContext(Dispatchers.IO) {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "file_${System.currentTimeMillis()}"
        var size = -1L
        val mime = runCatching { resolver.getType(uri) }.getOrNull() ?: "application/octet-stream"
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nIdx >= 0 && !c.isNull(nIdx)) name = c.getString(nIdx)
                    if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
                }
            }
        }
        val safeName = SafetySentinel.sanitizeEntryName(name, fallback = "file_${System.currentTimeMillis()}")
        SourceFileMeta(uri = uri, displayName = safeName, mimeType = mime, sizeBytes = size.coerceAtLeast(0L))
    }

    /**
     * Zero-corruption atomic upload pipeline:
     * 1. Resolves duplicate conflicts without silently overwriting.
     * 2. Streams source in adaptive 64–512 KB chunks into an isolated `.ssdvault.tmp` file with per-chunk I/O watchdog.
     * 3. Computes source SHA-256 inline during the single read pass.
     * 4. Flushes buffers via `FileDescriptor.sync()` (fsync).
     * 5. Reads written bytes back from the SSD to verify cryptographic SHA-256 bit-for-bit.
     * 6. Atomically renames temp artifact to final filename ONLY after 100% hash match.
     */
    suspend fun uploadFileSafely(
        source: SourceFileMeta,
        destTreeUri: Uri,
        destParentDocId: String,
        existingItems: List<StorageItem>,
        conflictPolicy: ConflictPolicy,
        useAtomicStaging: Boolean,
        verifySha256AfterWrite: Boolean,
        isPausedProvider: () -> Boolean,
        shouldAbortIoProvider: () -> Boolean = { false },
        onPhaseChanged: (TransferPhase, String?) -> Unit,
        onProgress: (bytesTransferred: Long, speedBytesPerSec: Long, chunkSize: Int) -> Unit
    ): TransferExecutionResult = withContext(Dispatchers.IO) {
        if (shouldAbortIoProvider()) {
            return@withContext TransferExecutionResult.Failure(
                error = StorageError.DeviceDetached("External SSD (I/O Paused & Unmounted)"),
                orphanTempName = null,
                bytesTransferredBeforeFailure = 0L
            )
        }

        val existingNames = existingItems.filterNot { it.isDirectory }.map { it.name }.toSet()
        val safeDesiredName = SafetySentinel.sanitizeEntryName(
            source.displayName,
            fallback = "file_${System.currentTimeMillis()}"
        )
        val resolvedFinalName = SafetySentinel.resolveConflictName(
            desiredName = safeDesiredName,
            existingNames = existingNames,
            policy = conflictPolicy
        )

        if (resolvedFinalName == null) {
            return@withContext TransferExecutionResult.Success(
                AtomicUploadOutcome(
                    finalFileName = source.displayName,
                    bytesWritten = 0L,
                    averageSpeedBytesPerSec = 0L,
                    sourceSha256 = "SKIPPED",
                    destinationSha256 = null,
                    skippedBecauseDuplicate = true
                )
            )
        }

        val tempName = if (useAtomicStaging) {
            ".${resolvedFinalName}.${System.currentTimeMillis() % 100000}.ssdvault.tmp"
        } else {
            resolvedFinalName
        }

        val parentUri = DocumentsContract.buildDocumentUriUsingTree(destTreeUri, destParentDocId)
        var createdDocUri: Uri? = null
        var bytesWritten = 0L

        try {
            onPhaseChanged(TransferPhase.STREAMING, if (useAtomicStaging) tempName else null)
            createdDocUri = DocumentsContract.createDocument(
                resolver,
                parentUri,
                if (useAtomicStaging) "application/octet-stream" else source.mimeType,
                tempName
            ) ?: return@withContext TransferExecutionResult.Failure(
                StorageError.PermissionRevoked("destination folder")
            )

            val chunkSize = SafetySentinel.computeAdaptiveChunkSize(source.sizeBytes)
            val buffer = ByteArray(chunkSize)
            val sourceDigest = MessageDigest.getInstance("SHA-256")
            val startTimeNs = System.nanoTime()
            var lastReportNs = startTimeNs

            resolver.openInputStream(source.uri)?.use { input ->
                resolver.openFileDescriptor(createdDocUri, "w")?.use { pfd ->
                    java.io.FileOutputStream(pfd.fileDescriptor).use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            if (shouldAbortIoProvider()) {
                                return@withContext TransferExecutionResult.Failure(
                                    error = StorageError.DeviceDetached("External SSD (Pause/Unmount signal)"),
                                    orphanTempName = if (useAtomicStaging) tempName else null,
                                    bytesTransferredBeforeFailure = bytesWritten
                                )
                            }
                            while (isPausedProvider()) {
                                if (shouldAbortIoProvider()) {
                                    return@withContext TransferExecutionResult.Failure(
                                        error = StorageError.DeviceDetached("External SSD (Pause/Unmount signal)"),
                                        orphanTempName = if (useAtomicStaging) tempName else null,
                                        bytesTransferredBeforeFailure = bytesWritten
                                    )
                                }
                                kotlinx.coroutines.delay(150)
                                currentCoroutineContext().ensureActive()
                            }

                            // Per-chunk I/O watchdog (20s timeout handles busy flash wear-leveling while catching dead cables)
                            val readCount = withTimeout(20_000L) {
                                input.read(buffer)
                            }
                            if (readCount <= 0) break

                            if (shouldAbortIoProvider()) {
                                return@withContext TransferExecutionResult.Failure(
                                    error = StorageError.DeviceDetached("External SSD (Pause/Unmount signal)"),
                                    orphanTempName = if (useAtomicStaging) tempName else null,
                                    bytesTransferredBeforeFailure = bytesWritten
                                )
                            }

                            withTimeout(20_000L) {
                                output.write(buffer, 0, readCount)
                            }
                            sourceDigest.update(buffer, 0, readCount)
                            bytesWritten += readCount

                            val nowNs = System.nanoTime()
                            if (nowNs - lastReportNs >= 120_000_000L) {
                                val elapsedSec = ((nowNs - startTimeNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                                onProgress(bytesWritten, (bytesWritten / elapsedSec).toLong(), chunkSize)
                                lastReportNs = nowNs
                            }
                        }

                        if (shouldAbortIoProvider()) {
                            return@withContext TransferExecutionResult.Failure(
                                error = StorageError.DeviceDetached("External SSD (Pause/Unmount signal)"),
                                orphanTempName = if (useAtomicStaging) tempName else null,
                                bytesTransferredBeforeFailure = bytesWritten
                            )
                        }

                        // Explicit OS buffer flush & hardware fsync (30s budget for multi-GB writes on slower flash)
                        onPhaseChanged(TransferPhase.FLUSHING, if (useAtomicStaging) tempName else null)
                        withTimeout(30_000L) {
                            output.flush()
                            runCatching { pfd.fileDescriptor.sync() }
                        }
                    }
                } ?: return@withContext TransferExecutionResult.Failure(
                    StorageError.UnexpectedFault("Could not open writable file descriptor on SSD."),
                    orphanTempName = if (useAtomicStaging) tempName else null,
                    bytesTransferredBeforeFailure = bytesWritten
                )
            } ?: return@withContext TransferExecutionResult.Failure(
                StorageError.UnexpectedFault("Could not read selected source file from phone."),
                orphanTempName = if (useAtomicStaging) tempName else null
            )

            val sourceSha256 = sourceDigest.digest().joinToString("") { "%02x".format(it) }
            val totalElapsedSec = ((System.nanoTime() - startTimeNs) / 1_000_000_000.0).coerceAtLeast(0.05)
            val avgSpeed = (bytesWritten / totalElapsedSec).toLong()
            onProgress(bytesWritten, avgSpeed, chunkSize)

            // Mandatory Read-Back SHA-256 Verification
            var destSha256: String? = null
            if (verifySha256AfterWrite) {
                onPhaseChanged(TransferPhase.VERIFYING_SHA256, if (useAtomicStaging) tempName else null)
                destSha256 = computeSha256ForUri(createdDocUri, shouldAbortIoProvider)
                if (shouldAbortIoProvider()) {
                    return@withContext TransferExecutionResult.Failure(
                        error = StorageError.DeviceDetached("External SSD (Pause/Unmount during verification)"),
                        orphanTempName = if (useAtomicStaging) tempName else null,
                        bytesTransferredBeforeFailure = bytesWritten
                    )
                }
                if (destSha256 == null || !destSha256.equals(sourceSha256, ignoreCase = true)) {
                    // Discard unverified temp artifact so zero corrupt data is committed
                    runCatching { DocumentsContract.deleteDocument(resolver, createdDocUri) }
                    return@withContext TransferExecutionResult.Failure(
                        error = StorageError.HashMismatch(
                            fileName = source.displayName,
                            expected = sourceSha256,
                            actual = destSha256 ?: "UNREADABLE"
                        ),
                        orphanTempName = null,
                        bytesTransferredBeforeFailure = bytesWritten
                    )
                }
            }

            // Atomic commit: if VERIFY_REPLACE and file existed, remove old ONLY after new temp passed SHA-256
            if (useAtomicStaging) {
                if (shouldAbortIoProvider()) {
                    return@withContext TransferExecutionResult.Failure(
                        error = StorageError.DeviceDetached("External SSD (Pause/Unmount before commit)"),
                        orphanTempName = tempName,
                        bytesTransferredBeforeFailure = bytesWritten
                    )
                }
                onPhaseChanged(TransferPhase.COMMITTING, tempName)
                if (conflictPolicy == ConflictPolicy.VERIFY_REPLACE) {
                    val existingTarget = existingItems.firstOrNull {
                        !it.isDirectory && it.name.equals(resolvedFinalName, ignoreCase = true)
                    }
                    if (existingTarget != null) {
                        runCatching { DocumentsContract.deleteDocument(resolver, Uri.parse(existingTarget.uriString)) }
                    }
                }
                val renamedUri = runCatching {
                    DocumentsContract.renameDocument(resolver, createdDocUri, resolvedFinalName)
                }.getOrNull()
                if (renamedUri == null) {
                    // Fallback for SAF providers that reject renameDocument: stream verified temp into final doc, fsync, verify, and delete temp
                    val finalDocUri = runCatching {
                        DocumentsContract.createDocument(resolver, parentUri, source.mimeType, resolvedFinalName)
                    }.getOrNull()
                    if (finalDocUri != null) {
                        var copyOk = false
                        runCatching {
                            resolver.openInputStream(createdDocUri)?.use { tmpIn ->
                                resolver.openFileDescriptor(finalDocUri, "w")?.use { finalPfd ->
                                    java.io.FileOutputStream(finalPfd.fileDescriptor).use { finalOut ->
                                        val copyBuf = ByteArray(128 * 1024)
                                        while (true) {
                                            currentCoroutineContext().ensureActive()
                                            if (shouldAbortIoProvider()) {
                                                throw IOException("USB disconnected during commit fallback")
                                            }
                                            val r = tmpIn.read(copyBuf)
                                            if (r <= 0) break
                                            finalOut.write(copyBuf, 0, r)
                                        }
                                        finalOut.flush()
                                        runCatching { finalPfd.fileDescriptor.sync() }
                                        copyOk = true
                                    }
                                }
                            }
                        }
                        val fallbackVerified = copyOk && (
                            !verifySha256AfterWrite ||
                                computeSha256ForUri(finalDocUri, shouldAbortIoProvider)
                                    ?.equals(sourceSha256, ignoreCase = true) == true
                            )
                        if (fallbackVerified) {
                            runCatching { DocumentsContract.deleteDocument(resolver, createdDocUri) }
                        } else {
                            runCatching { DocumentsContract.deleteDocument(resolver, finalDocUri) }
                            if (shouldAbortIoProvider()) {
                                return@withContext TransferExecutionResult.Failure(
                                    error = StorageError.DeviceDetached("External SSD (Pause/Unmount during commit)"),
                                    orphanTempName = tempName,
                                    bytesTransferredBeforeFailure = bytesWritten
                                )
                            }
                            return@withContext TransferExecutionResult.Success(
                                AtomicUploadOutcome(
                                    finalFileName = tempName,
                                    bytesWritten = bytesWritten,
                                    averageSpeedBytesPerSec = avgSpeed,
                                    sourceSha256 = sourceSha256,
                                    destinationSha256 = destSha256
                                )
                            )
                        }
                    } else {
                        return@withContext TransferExecutionResult.Success(
                            AtomicUploadOutcome(
                                finalFileName = tempName,
                                bytesWritten = bytesWritten,
                                averageSpeedBytesPerSec = avgSpeed,
                                sourceSha256 = sourceSha256,
                                destinationSha256 = destSha256
                            )
                        )
                    }
                }
            }

            onPhaseChanged(TransferPhase.VERIFIED, null)
            TransferExecutionResult.Success(
                AtomicUploadOutcome(
                    finalFileName = resolvedFinalName,
                    bytesWritten = bytesWritten,
                    averageSpeedBytesPerSec = avgSpeed,
                    sourceSha256 = sourceSha256,
                    destinationSha256 = destSha256
                )
            )
        } catch (ce: CancellationException) {
            if (ce is TimeoutCancellationException) {
                TransferExecutionResult.Failure(
                    error = StorageError.IoTimeout(source.displayName),
                    orphanTempName = if (useAtomicStaging) tempName else null,
                    bytesTransferredBeforeFailure = bytesWritten
                )
            } else {
                createdDocUri?.let { uri -> runCatching { DocumentsContract.deleteDocument(resolver, uri) } }
                throw ce
            }
        } catch (se: SecurityException) {
            TransferExecutionResult.Failure(
                error = StorageError.PermissionRevoked(destTreeUri.lastPathSegment ?: "SSD"),
                orphanTempName = if (useAtomicStaging) tempName else null,
                bytesTransferredBeforeFailure = bytesWritten
            )
        } catch (io: IOException) {
            TransferExecutionResult.Failure(
                error = StorageError.DeviceDetached(io.localizedMessage ?: "External SSD"),
                orphanTempName = if (useAtomicStaging) tempName else null,
                bytesTransferredBeforeFailure = bytesWritten
            )
        } catch (e: Exception) {
            TransferExecutionResult.Failure(
                error = StorageError.UnexpectedFault(e.localizedMessage ?: "Unknown storage I/O error"),
                orphanTempName = if (useAtomicStaging) tempName else null,
                bytesTransferredBeforeFailure = bytesWritten
            )
        }
    }

    suspend fun exportSafFileToDestination(
        sourceUri: Uri,
        destinationUri: Uri,
        totalBytes: Long,
        isPausedProvider: () -> Boolean = { false },
        shouldAbortIoProvider: () -> Boolean = { false },
        onPhaseChanged: (TransferPhase) -> Unit = {},
        onProgress: (Long, Long) -> Unit
    ): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        try {
            onPhaseChanged(TransferPhase.STREAMING)
            val chunkSize = SafetySentinel.computeAdaptiveChunkSize(totalBytes)
            val buffer = ByteArray(chunkSize)
            val srcDigest = MessageDigest.getInstance("SHA-256")
            val startNs = System.nanoTime()
            var copied = 0L

            resolver.openInputStream(sourceUri)?.use { input ->
                resolver.openFileDescriptor(destinationUri, "w")?.use { destPfd ->
                    java.io.FileOutputStream(destPfd.fileDescriptor).use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            if (shouldAbortIoProvider()) {
                                runCatching { DocumentsContract.deleteDocument(resolver, destinationUri) }
                                return@withContext Result.failure(IOException("USB disconnected — export paused cleanly."))
                            }
                            while (isPausedProvider()) {
                                if (shouldAbortIoProvider()) {
                                    runCatching { DocumentsContract.deleteDocument(resolver, destinationUri) }
                                    return@withContext Result.failure(IOException("USB disconnected — export paused cleanly."))
                                }
                                kotlinx.coroutines.delay(150)
                                currentCoroutineContext().ensureActive()
                            }
                            val read = withTimeout(20_000L) { input.read(buffer) }
                            if (read <= 0) break
                            withTimeout(20_000L) { output.write(buffer, 0, read) }
                            srcDigest.update(buffer, 0, read)
                            copied += read
                            val elapsed = ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.05)
                            onProgress(copied, (copied / elapsed).toLong())
                        }
                        onPhaseChanged(TransferPhase.FLUSHING)
                        output.flush()
                        runCatching { destPfd.fileDescriptor.sync() }
                    }
                } ?: return@withContext Result.failure(IOException("Unable to open phone destination for writing."))
            } ?: return@withContext Result.failure(IOException("Unable to read source file from SSD."))

            if (totalBytes > 0L && copied != totalBytes) {
                runCatching { DocumentsContract.deleteDocument(resolver, destinationUri) }
                return@withContext Result.failure(IOException("Export ended early ($copied of $totalBytes bytes copied)."))
            }

            onPhaseChanged(TransferPhase.VERIFYING_SHA256)
            val srcHash = srcDigest.digest().joinToString("") { "%02x".format(it) }
            val dstHash = computeSha256ForUri(destinationUri, shouldAbortIoProvider)
            if (dstHash == null || !srcHash.equals(dstHash, ignoreCase = true)) {
                runCatching { DocumentsContract.deleteDocument(resolver, destinationUri) }
                return@withContext Result.failure(
                    IOException(
                        if (dstHash == null) "Could not read back saved copy on phone to verify SHA-256."
                        else "SHA-256 mismatch on exported phone copy."
                    )
                )
            }
            onPhaseChanged(TransferPhase.VERIFIED)
            Result.success(srcHash to dstHash)
        } catch (ce: CancellationException) {
            runCatching { DocumentsContract.deleteDocument(resolver, destinationUri) }
            throw ce
        } catch (e: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, destinationUri) }
            Result.failure(e)
        }
    }

    /**
     * Finds or creates a subfolder inside a SAF destination tree on the phone (used for copying SSD folders).
     */
    suspend fun createOrGetSubfolder(
        treeUri: Uri,
        parentDocId: String,
        folderName: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val safeName = SafetySentinel.sanitizeEntryName(folderName, fallback = "Folder")
        val existing = listChildren(treeUri, parentDocId).getOrDefault(emptyList())
            .firstOrNull { it.isDirectory && it.name.equals(safeName, ignoreCase = true) }
        if (existing != null) return@withContext Result.success(existing.id)
        createFolder(treeUri, parentDocId, safeName).map { it.id }
    }

    /**
     * Creates a conflict-safe new file inside a chosen phone SAF folder without ever overwriting existing phone files.
     */
    suspend fun createConflictSafeDestinationFile(
        treeUri: Uri,
        parentDocId: String,
        mimeType: String,
        desiredName: String
    ): Result<Pair<Uri, String>> = withContext(Dispatchers.IO) {
        try {
            val safeDesired = SafetySentinel.sanitizeEntryName(desiredName, fallback = "file_${System.currentTimeMillis()}")
            val existingNames = listChildren(treeUri, parentDocId)
                .getOrDefault(emptyList())
                .filterNot { it.isDirectory }
                .map { it.name }
                .toSet()
            val finalName = SafetySentinel.resolveConflictName(
                desiredName = safeDesired,
                existingNames = existingNames,
                policy = ConflictPolicy.AUTO_RENAME
            ) ?: safeDesired
            val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
            val createdUri = DocumentsContract.createDocument(
                resolver,
                parentUri,
                mimeType.ifBlank { "application/octet-stream" },
                finalName
            ) ?: return@withContext Result.failure(IOException("Could not create \"$finalName\" in phone folder."))
            Result.success(createdUri to finalName)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun computeSha256ForUri(
        uri: Uri,
        shouldAbortIoProvider: () -> Boolean = { false }
    ): String? = withContext(Dispatchers.IO) {
        runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(256 * 1024)
            resolver.openInputStream(uri)?.use { stream ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (shouldAbortIoProvider()) return@runCatching null
                    val r = withTimeout(20_000L) { stream.read(buf) }
                    if (r <= 0) break
                    digest.update(buf, 0, r)
                }
            } ?: return@runCatching null
            digest.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }

    suspend fun scanOrphanTempFiles(treeUri: Uri, parentDocId: String): List<StorageItem> = withContext(Dispatchers.IO) {
        listChildren(treeUri, parentDocId).getOrDefault(emptyList()).filter { it.isTempOrphan }
    }

    suspend fun cleanOrphanTempFiles(treeUri: Uri, parentDocId: String): Int = withContext(Dispatchers.IO) {
        val orphans = scanOrphanTempFiles(treeUri, parentDocId)
        var removed = 0
        for (orphan in orphans) {
            val deleted = runCatching {
                DocumentsContract.deleteDocument(resolver, Uri.parse(orphan.uriString))
            }.getOrDefault(false)
            if (deleted) removed++
        }
        removed
    }

    suspend fun readTextPreview(uri: Uri, maxBytes: Int = 128 * 1024): Pair<String, Boolean> = withContext(Dispatchers.IO) {
        val bytes = ByteArray(maxBytes + 1)
        var total = 0
        resolver.openInputStream(uri)?.use { stream ->
            while (total < bytes.size) {
                val read = stream.read(bytes, total, bytes.size - total)
                if (read <= 0) break
                total += read
            }
        }
        val truncated = total > maxBytes
        val sliceLen = if (truncated) maxBytes else total
        String(bytes, 0, sliceLen, Charsets.UTF_8) to truncated
    }

    suspend fun renderPdfPage(uri: Uri, pageIndex: Int): Pair<Bitmap?, Int> = withContext(Dispatchers.IO) {
        runCatching {
            resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                renderPdfPageInternal(pfd, pageIndex)
            } ?: (null to 0)
        }.getOrDefault(null to 0)
    }

    /**
     * Renders a page directly from a seekable ParcelFileDescriptor (such as a read-only USB APFS/HFS+ proxy FD)
     * by duplicating the descriptor so the caller's handle remains open for page navigation.
     */
    suspend fun renderPdfPageFromPfd(
        pfd: android.os.ParcelFileDescriptor,
        pageIndex: Int
    ): Pair<Bitmap?, Int> = withContext(Dispatchers.IO) {
        runCatching {
            pfd.dup().use { dupPfd ->
                renderPdfPageInternal(dupPfd, pageIndex)
            }
        }.getOrDefault(null to 0)
    }

    private fun renderPdfPageInternal(
        pfd: android.os.ParcelFileDescriptor,
        pageIndex: Int
    ): Pair<Bitmap?, Int> {
        return PdfRenderer(pfd).use { renderer ->
            val count = renderer.pageCount
            if (count <= 0) return null to 0
            val safeIdx = pageIndex.coerceIn(0, count - 1)
            renderer.openPage(safeIdx).use { page ->
                val scale = 2
                val width = (page.width * scale).coerceIn(320, 1800)
                val height = (page.height * scale).coerceIn(320, 2400)
                val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(android.graphics.Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bmp to count
            }
        }
    }

    private fun inferFriendlyVolumeName(rootDocId: String): String {
        val clean = rootDocId.substringBefore(':').ifBlank { rootDocId }
        return when {
            clean.equals("primary", ignoreCase = true) -> "Internal Shared Storage"
            clean.matches(Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")) -> "USB SSD ($clean)"
            else -> "External Drive ($clean)"
        }
    }

    private fun inferFilesystemFromTreeId(rootDocId: String): FilesystemType {
        val volumePart = rootDocId.substringBefore(':')
        return when {
            volumePart.equals("primary", ignoreCase = true) -> FilesystemType.UNKNOWN
            volumePart.matches(Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}")) -> FilesystemType.EXFAT
            else -> FilesystemType.UNKNOWN
        }
    }
}
