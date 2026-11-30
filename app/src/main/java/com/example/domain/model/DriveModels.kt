package com.example.domain.model

enum class VolumeEngine {
    SAF,
    USB_RAW_READ_ONLY
}

enum class FilesystemType(
    val displayName: String,
    val supportsSafeWriteOnAndroid: Boolean,
    val maxSingleFileBytes: Long?,
    val safetyNote: String
) {
    EXFAT(
        displayName = "exFAT",
        supportsSafeWriteOnAndroid = true,
        maxSingleFileBytes = null,
        safetyNote = "Native cross-platform format for macOS & Android. Full atomic verified Read/Write supported."
    ),
    FAT32(
        displayName = "FAT32",
        supportsSafeWriteOnAndroid = true,
        maxSingleFileBytes = 4_294_967_295L, // 4 GiB - 1 byte
        safetyNote = "Cross-platform format with a strict 4 GB single-file limit. DriveVault blocks oversized uploads before writing."
    ),
    APFS(
        displayName = "Apple APFS",
        supportsSafeWriteOnAndroid = false,
        maxSingleFileBytes = null,
        safetyNote = "Closed-source macOS filesystem. Hardware Write-Block Shield is enforced permanently so Mac data can never be corrupted."
    ),
    HFS_PLUS(
        displayName = "Mac OS Extended (HFS+)",
        supportsSafeWriteOnAndroid = false,
        maxSingleFileBytes = null,
        safetyNote = "Legacy macOS filesystem. Strictly Read-Only mode protects the Mac Catalog B-Tree and journal from damage."
    ),
    HFSX(
        displayName = "Mac OS Extended (HFSX)",
        supportsSafeWriteOnAndroid = false,
        maxSingleFileBytes = null,
        safetyNote = "Case-sensitive macOS filesystem. Strictly Read-Only mode protects volume integrity."
    ),
    NTFS(
        displayName = "NTFS",
        supportsSafeWriteOnAndroid = false,
        maxSingleFileBytes = null,
        safetyNote = "Windows filesystem. Inspected in Read-Only mode over raw USB-OTG unless mounted read/write by the Android OS."
    ),
    EXT4(
        displayName = "Linux ext4",
        supportsSafeWriteOnAndroid = false,
        maxSingleFileBytes = null,
        safetyNote = "Linux journaling filesystem. Inspected in strict Read-Only mode over USB-OTG."
    ),
    UNKNOWN(
        displayName = "Mounted Volume",
        supportsSafeWriteOnAndroid = true,
        maxSingleFileBytes = null,
        safetyNote = "OS-managed storage volume accessed safely through Android Storage Access Framework."
    )
}

sealed class ApfsWriteEligibility {
    data class Eligible(
        val freeBytes: Long,
        val checkpointXid: Long
    ) : ApfsWriteEligibility()

    data class ReadOnlyOnly(
        val badgeLabel: String,
        val reason: String
    ) : ApfsWriteEligibility()
}

data class PartitionInfo(
    val index: Int,
    val name: String,
    val typeGuid: String,
    val filesystem: FilesystemType,
    val startLba: Long,
    val sectorCount: Long,
    val sizeBytes: Long,
    val isJournaled: Boolean = false,
    val isEncrypted: Boolean = false,
    val isFileVaultUnlocked: Boolean = false,
    val volumeUuid: String? = null,
    val blockSizeBytes: Int = 512,
    val fileCountEstimate: Long? = null,
    val canBrowseReadOnly: Boolean = false,
    val apfsVolumeIndex: Int? = null,
    val apfsVolumeOid: Long? = null,
    val apfsVolumeOmapOid: Long? = null,
    val apfsRootTreeOid: Long? = null,
    val apfsCheckpointXid: Long? = null,
    val apfsFletcher64Verified: Boolean = false,
    val apfsSnapshotCount: Long = 0L,
    val apfsVolumeRole: Int = 0,
    val apfsIsFusion: Boolean = false,
    val apfsKeylockerStartBlock: Long = 0L,
    val apfsKeylockerBlockCount: Long = 0L,
    val apfsWriteEligibility: ApfsWriteEligibility? = null
)

/**
 * Represents a real removable external storage volume reported by Android's StorageManager
 * (e.g., an exFAT or FAT32 USB-C SSD automatically mounted by Android OS).
 */
data class SystemStorageVolumeInfo(
    val id: String,
    val description: String,
    val uuid: String?,
    val state: String,
    val isMounted: Boolean
)

data class UsbHardwareDevice(
    val deviceId: Int,
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val manufacturerName: String,
    val productName: String,
    val serialNumber: String?,
    val maxPowerMa: Int,
    val usbVersionLabel: String,
    val hasPermission: Boolean,
    val isMassStorage: Boolean,
    val scsiVendor: String? = null,
    val scsiProduct: String? = null,
    val totalCapacityBytes: Long = 0L,
    val logicalBlockSize: Int = 512,
    val partitionScheme: String = "Pending scan",
    val partitions: List<PartitionInfo> = emptyList(),
    val inspectionError: String? = null,
    val isSafelyEjected: Boolean = false
) {
    val isHighPowerDraw: Boolean
        get() = maxPowerMa > 500

    val vidPidLabel: String
        get() = "VID:%04X  PID:%04X".format(vendorId, productId)
}

data class DriveVolume(
    val id: String,
    val displayName: String,
    val treeUriString: String,
    val engine: VolumeEngine,
    val filesystem: FilesystemType,
    val isWritable: Boolean,
    val totalBytes: Long?,
    val freeBytes: Long?,
    val pendingOrphanCount: Int = 0,
    val lastSafeEjectTimestamp: Long? = null,
    val usbDeviceId: Int? = null,
    val partitionIndex: Int? = null,
    val apfsCheckpointXid: Long? = null,
    val apfsFletcher64Verified: Boolean = false,
    val apfsWriteEligibility: ApfsWriteEligibility? = null,
    val isFileVaultUnlocked: Boolean = false
) {
    val usedBytes: Long?
        get() = if (totalBytes != null && freeBytes != null) (totalBytes - freeBytes).coerceAtLeast(0L) else null

    val usageFraction: Float
        get() = if (totalBytes != null && totalBytes > 0 && usedBytes != null) {
            (usedBytes!!.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else 0f
}

enum class FileCategory(val label: String) {
    ALL("All"),
    PHOTOS("Photos"),
    VIDEOS("Videos"),
    DOCUMENTS("Documents"),
    CODE("Code & Text"),
    AUDIO("Audio"),
    ARCHIVES("Archives"),
    OTHER("Other");

    companion object {
        private val photoExts = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "dng", "raw", "cr2", "cr3", "nef", "arw", "tiff", "tif", "svg")
        private val videoExts = setOf("mp4", "mov", "mkv", "avi", "webm", "m4v", "3gp", "mts", "prores", "ts")
        private val docExts = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "pages", "numbers", "key", "rtf", "odt", "epub")
        private val codeExts = setOf("txt", "md", "json", "xml", "yaml", "yml", "csv", "log", "kt", "java", "swift", "py", "js", "ts", "tsx", "html", "css", "c", "cpp", "h", "sh", "gradle", "toml", "ini", "sql")
        private val audioExts = setOf("mp3", "wav", "flac", "aac", "m4a", "ogg", "opus", "aiff", "alac")
        private val archiveExts = setOf("zip", "tar", "gz", "tgz", "7z", "rar", "bz2", "xz", "dmg", "iso")

        fun fromExtension(ext: String, mimeType: String? = null): FileCategory {
            val clean = ext.lowercase()
            return when {
                clean in photoExts || mimeType?.startsWith("image/") == true -> PHOTOS
                clean in videoExts || mimeType?.startsWith("video/") == true -> VIDEOS
                clean in docExts || mimeType == "application/pdf" -> DOCUMENTS
                clean in codeExts || mimeType?.startsWith("text/") == true -> CODE
                clean in audioExts || mimeType?.startsWith("audio/") == true -> AUDIO
                clean in archiveExts -> ARCHIVES
                else -> OTHER
            }
        }
    }
}

data class StorageItem(
    val id: String,
    val uriString: String,
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val lastModifiedMillis: Long,
    val isDirectory: Boolean,
    val engine: VolumeEngine,
    val hfsCnid: Int? = null,
    val hfsExtentStartBlock: Long? = null,
    val hfsExtentBlockCount: Long? = null,
    val hfsExtents: List<Pair<Long, Long>> = emptyList(),
    val apfsInodeId: Long? = null,
    val apfsPrivateId: Long? = null,
    val isDecmpfsCompressed: Boolean = false,
    val exFatFirstCluster: Long? = null,
    val exFatNoFatChain: Boolean = false
) {
    val extension: String
        get() = if (isDirectory) "" else name.substringAfterLast('.', "").lowercase()

    val category: FileCategory
        get() = if (isDirectory) FileCategory.OTHER else FileCategory.fromExtension(extension, mimeType)

    val isTempOrphan: Boolean
        get() = !isDirectory && name.endsWith(".ssdvault.tmp", ignoreCase = true)
}

enum class SortOption(val label: String) {
    NAME_ASC("Name (A–Z)"),
    DATE_DESC("Newest first"),
    SIZE_DESC("Largest first"),
    TYPE_ASC("File type")
}

enum class ExplorerViewMode(val label: String) {
    TREE("Tree"),
    LIST("List"),
    GRID("Grid")
}

data class ExplorerTreeRow(
    val item: StorageItem,
    val depth: Int,
    val isExpanded: Boolean,
    val isLoadingChildren: Boolean,
    val childCount: Int? = null
)

enum class ConflictPolicy(val label: String, val description: String) {
    AUTO_RENAME("Auto-Rename (Safest)", "Never overwrites existing files; appends (1), (2), etc."),
    SKIP_EXISTING("Skip Existing", "Keeps existing SSD files untouched and skips duplicates."),
    VERIFY_REPLACE("Verify & Replace", "Stages atomically and replaces only after SHA-256 passes.")
}

enum class ThemeMode(val label: String) {
    SYSTEM("System"),
    LIGHT("Light"),
    DARK("Dark")
}

data class SafetySettings(
    val writeProtectOnMount: Boolean = true,
    val verifySha256AfterWrite: Boolean = true,
    val atomicTempStaging: Boolean = true,
    val keepScreenAwakeDuringTransfer: Boolean = true,
    val blockScreenshots: Boolean = false,
    val conflictPolicy: ConflictPolicy = ConflictPolicy.AUTO_RENAME,
    val themeMode: ThemeMode = ThemeMode.SYSTEM
)

data class BreadcrumbNode(
    val id: String,
    val label: String,
    val uriString: String,
    val hfsCnid: Int? = null,
    val apfsInodeId: Long? = null,
    val exFatFirstCluster: Long? = null,
    val exFatNoFatChain: Boolean = false
)

fun formatByteSize(bytes: Long): String {
    if (bytes < 0) return "—"
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "%.1f KB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return "%.2f MB".format(mb)
    val gb = mb / 1024.0
    if (gb < 1024.0) return "%.2f GB".format(gb)
    val tb = gb / 1024.0
    return "%.2f TB".format(tb)
}
