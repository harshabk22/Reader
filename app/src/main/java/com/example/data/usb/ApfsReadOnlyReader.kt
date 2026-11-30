package com.example.data.usb

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.min

/**
 * Pure-Kotlin, strictly READ-ONLY Apple APFS (NXSB -> OMAP -> APSB -> Catalog B-Tree) reader.
 *
 * Implements Apple's published APFS on-disk specification:
 * - Resolves the latest Container Superblock (`NXSB`) across checkpoint descriptors.
 * - Traverses Container and Volume Object Maps (`OMAP` B-Trees) to translate virtual OIDs -> physical blocks.
 * - Lists exact folder hierarchies (`APFS_TYPE_DIR_REC`), file sizes & timestamps (`APFS_TYPE_INODE` + `INO_EXT_TYPE_DSTREAM`),
 *   and physical data extents (`APFS_TYPE_FILE_EXTENT`) in O(log N) time with an LRU block cache.
 * - Contains ZERO write logic; operates strictly on read-only block slices.
 */
data class ApfsVolumeDescriptor(
    val volumeIndex: Int,
    val volumeOid: Long,
    val volumePhysBlock: Long,
    val volumeName: String,
    val volumeOmapOid: Long,
    val rootTreeOid: Long,
    val isEncrypted: Boolean,
    val fileCount: Long,
    val dirCount: Long,
    val checkpointXid: Long = 0L,
    val fletcher64Verified: Boolean = false,
    val snapshotCount: Long = 0L,
    val volumeRole: Int = 0,
    val isFusion: Boolean = false,
    val keylockerStartBlock: Long = 0L,
    val keylockerBlockCount: Long = 0L,
    val nextObjId: Long = 16L,
    val spacemanOid: Long = 0L,
    val volumeUuidHex: String? = null
)

data class ApfsFileExtent(
    val logicalOffset: Long,
    val lengthBytes: Long,
    val physicalBlock: Long
)

data class ApfsCatalogEntry(
    val inodeId: Long,
    val parentId: Long,
    val privateId: Long,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val modifiedMillis: Long,
    val isCompressed: Boolean = false,
    val extents: List<ApfsFileExtent> = emptyList()
)

class ApfsReadOnlyReader(
    private val readContainerBlock: (blockNumber: Long, blockSize: Int) -> ByteArray?,
    private val readContainerBlocks: ((startBlock: Long, blockCount: Int, blockSize: Int) -> ByteArray?)? = null,
    private val volumeKeyMaterial: ApfsRamKeyVault.VolumeKeyMaterial? = null
) {
    companion object {
        const val ROOT_DIR_INODE = 2L

        private const val MAGIC_NXSB = 0x4253584E // "NXSB" little-endian
        private const val MAGIC_APSB = 0x42535041 // "APSB" little-endian

        private const val BTNODE_ROOT = 0x0001
        private const val BTNODE_LEAF = 0x0002
        private const val BTNODE_FIXED_KV_SIZE = 0x0004

        private const val APFS_TYPE_INODE = 3
        private const val APFS_TYPE_XATTR = 4
        private const val APFS_TYPE_FILE_EXTENT = 8
        private const val APFS_TYPE_DIR_REC = 9

        private const val XATTR_DATA_STREAM = 0x0001
        private const val XATTR_DATA_EMBEDDED = 0x0002

        private const val DT_DIR = 4
        private const val INO_EXT_TYPE_DSTREAM = 8
        private const val APFS_FS_UNENCRYPTED = 0x00000001L

        private const val OBJ_ID_MASK = 0x0FFF_FFFF_FFFF_FFFFL
        private const val EXTENT_LEN_MASK = 0x00FF_FFFF_FFFF_FFFFL
        private const val BTREE_HEADER_SIZE = 56
        private const val BTREE_INFO_FOOTER_SIZE = 40
    }

    private data class ContainerSuperblock(
        val blockSize: Int,
        val blockCount: Long,
        val xid: Long,
        val omapOid: Long,
        val spacemanOid: Long,
        val isFusion: Boolean,
        val keylockerStartBlock: Long,
        val keylockerBlockCount: Long,
        val fletcher64Verified: Boolean,
        val fsOids: List<Long>
    )

    private val blockCache = object : LinkedHashMap<Long, ByteArray>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean = size > 192
    }

    private var cachedBlockSize: Int = 4096

    fun clearCache() {
        blockCache.clear()
    }

    private fun readBlockCached(blockNum: Long, blockSize: Int): ByteArray? {
        if (blockNum < 0L) return null
        blockCache[blockNum]?.let { if (it.size >= blockSize) return it }
        val data = readContainerBlock(blockNum, blockSize) ?: return null
        if (data.size >= blockSize) {
            blockCache[blockNum] = data
        }
        return data
    }

    /**
     * Discovers the latest committed APFS container superblock and enumerates all APFS volumes inside it.
     */
    fun discoverVolumes(): Pair<Int, List<ApfsVolumeDescriptor>> {
        val block0 = readBlockCached(0L, 4096) ?: return 4096 to emptyList()
        val initialSb = parseContainerSuperblock(block0) ?: return 4096 to emptyList()
        cachedBlockSize = initialSb.blockSize

        // Scan checkpoint descriptor area (if present) for a newer committed NXSB (higher o_xid)
        val latestSb = resolveLatestCheckpointSuperblock(block0, initialSb)
        val bs = latestSb.blockSize
        cachedBlockSize = bs

        val omapTreeRootBlock = readOmapTreeRootBlock(latestSb.omapOid, bs) ?: return bs to emptyList()
        val volumes = mutableListOf<ApfsVolumeDescriptor>()

        latestSb.fsOids.forEachIndexed { idx, volOid ->
            val volPhysBlock = resolveOmapOid(omapTreeRootBlock, volOid, bs) ?: return@forEachIndexed
            val volBlock = readBlockCached(volPhysBlock, bs) ?: return@forEachIndexed
            parseVolumeSuperblock(volBlock, idx, volOid, volPhysBlock, latestSb)?.let { volumes.add(it) }
        }
        return bs to volumes
    }

    /**
     * Lists all folders and files inside `parentInodeId` (`2L` = volume root) of the specified APFS volume.
     */
    fun listDirectory(
        volume: ApfsVolumeDescriptor,
        blockSize: Int,
        parentInodeId: Long = ROOT_DIR_INODE,
        shouldAbort: () -> Boolean = { false }
    ): List<ApfsCatalogEntry> {
        if (volume.isEncrypted && volumeKeyMaterial == null) return emptyList()
        val volOmapTreeRoot = readOmapTreeRootBlock(volume.volumeOmapOid, blockSize) ?: return emptyList()
        val fsRootPhysBlock = resolveOmapOid(volOmapTreeRoot, volume.rootTreeOid, blockSize) ?: return emptyList()

        // 1. Collect all APFS_TYPE_DIR_REC entries for parentInodeId via O(log N) B-tree traversal
        data class RawDirRec(val name: String, val childInode: Long, val isDir: Boolean, val dateAddedMillis: Long)
        val rawDirEntries = mutableListOf<RawDirRec>()

        scanFsTreeForObjectId(
            nodePhysBlock = fsRootPhysBlock,
            volOmapTreeRoot = volOmapTreeRoot,
            blockSize = blockSize,
            targetObjId = parentInodeId,
            targetObjType = APFS_TYPE_DIR_REC,
            shouldAbort = shouldAbort
        ) { keyBytes, keyOff, keyLen, valBytes, valOff, valLen ->
            if (keyLen >= 10 && valLen >= 18) {
                val name = parseDrecName(keyBytes, keyOff, keyLen)
                if (name.isNotBlank() && !name.startsWith("\u0000")) {
                    val vBuf = ByteBuffer.wrap(valBytes, valOff, valLen).slice().order(ByteOrder.LITTLE_ENDIAN)
                    val childFileId = vBuf.getLong(0)
                    val dateAddedNs = vBuf.getLong(8)
                    val flags = vBuf.getShort(16).toInt() and 0xFFFF
                    val dType = flags and 0x0F
                    rawDirEntries.add(
                        RawDirRec(
                            name = name,
                            childInode = childFileId,
                            isDir = dType == DT_DIR,
                            dateAddedMillis = if (dateAddedNs > 0L) dateAddedNs / 1_000_000L else 0L
                        )
                    )
                }
            }
        }

        // 2. For each child entry, look up its INODE metadata (logical size, mod_time, private_id)
        val results = ArrayList<ApfsCatalogEntry>(rawDirEntries.size)
        for (raw in rawDirEntries) {
            if (shouldAbort()) break
            var sizeBytes = 0L
            var modMillis = raw.dateAddedMillis
            var privateId = raw.childInode
            var isDirResolved = raw.isDir

            var isCompressed = false
            var bsdFlags = 0
            scanFsTreeForObjectId(
                nodePhysBlock = fsRootPhysBlock,
                volOmapTreeRoot = volOmapTreeRoot,
                blockSize = blockSize,
                targetObjId = raw.childInode,
                targetObjType = APFS_TYPE_INODE,
                shouldAbort = shouldAbort
            ) { _, _, _, valBytes, valOff, valLen ->
                if (valLen >= 92) {
                    val vBuf = ByteBuffer.wrap(valBytes, valOff, valLen).slice().order(ByteOrder.LITTLE_ENDIAN)
                    val pId = vBuf.getLong(8)
                    if (pId > 0L) privateId = pId
                    val modTimeNs = vBuf.getLong(24)
                    if (modTimeNs > 0L) modMillis = modTimeNs / 1_000_000L
                    bsdFlags = vBuf.getInt(68)
                    val mode = vBuf.getShort(80).toInt() and 0xFFFF
                    val fileTypeBits = mode and 0xF000
                    if (fileTypeBits == 0x4000) isDirResolved = true
                    else if (fileTypeBits == 0x8000) isDirResolved = false

                    // Parse xfields blob starting at offset 92 for INO_EXT_TYPE_DSTREAM (8) -> exact logical size
                    val dstreamSize = parseInodeDstreamSize(valBytes, valOff + 92, valLen - 92)
                    if (dstreamSize != null) {
                        sizeBytes = dstreamSize
                    } else if ((bsdFlags and 0x20) != 0) {
                        // UF_COMPRESSED (0x20): j_inode_val_t.uncompressed_size sits at offset 84
                        val uncomp = vBuf.getLong(84)
                        if (uncomp > 0L) {
                            sizeBytes = uncomp
                            isCompressed = true
                        }
                    }
                }
            }

            if (!isDirResolved && sizeBytes == 0L && (bsdFlags and 0x20) != 0) {
                val decmpfs = readXattrBytes(
                    fsRootPhysBlock = fsRootPhysBlock,
                    volOmapTreeRoot = volOmapTreeRoot,
                    blockSize = blockSize,
                    inodeId = raw.childInode,
                    xattrName = "com.apple.decmpfs",
                    isEncrypted = volume.isEncrypted,
                    shouldAbort = shouldAbort
                )
                val decmpfsHdr = decmpfs?.let { ApfsDecmpfsDecompressor.parseHeader(it) }
                if (decmpfsHdr != null && decmpfsHdr.uncompressedSize > 0L) {
                    sizeBytes = decmpfsHdr.uncompressedSize
                    isCompressed = true
                }
            }

            results.add(
                ApfsCatalogEntry(
                    inodeId = raw.childInode,
                    parentId = parentInodeId,
                    privateId = privateId,
                    name = raw.name,
                    isDirectory = isDirResolved,
                    sizeBytes = if (isDirResolved) 0L else sizeBytes,
                    modifiedMillis = modMillis,
                    isCompressed = isCompressed
                )
            )
        }

        return results.sortedWith(
            compareByDescending<ApfsCatalogEntry> { it.isDirectory }.thenBy { it.name.lowercase() }
        )
    }

    /**
     * Resolves all physical extents for an APFS file by its `privateId` (or `inodeId`).
     */
    fun resolveFileExtents(
        volume: ApfsVolumeDescriptor,
        blockSize: Int,
        privateId: Long,
        shouldAbort: () -> Boolean = { false }
    ): List<ApfsFileExtent> {
        if (volume.isEncrypted && volumeKeyMaterial == null) return emptyList()
        val volOmapTreeRoot = readOmapTreeRootBlock(volume.volumeOmapOid, blockSize) ?: return emptyList()
        val fsRootPhysBlock = resolveOmapOid(volOmapTreeRoot, volume.rootTreeOid, blockSize) ?: return emptyList()

        val extents = mutableListOf<ApfsFileExtent>()
        scanFsTreeForObjectId(
            nodePhysBlock = fsRootPhysBlock,
            volOmapTreeRoot = volOmapTreeRoot,
            blockSize = blockSize,
            targetObjId = privateId,
            targetObjType = APFS_TYPE_FILE_EXTENT,
            shouldAbort = shouldAbort
        ) { keyBytes, keyOff, keyLen, valBytes, valOff, valLen ->
            if (keyLen >= 16 && valLen >= 24) {
                val kBuf = ByteBuffer.wrap(keyBytes, keyOff, keyLen).slice().order(ByteOrder.LITTLE_ENDIAN)
                val logicalOffset = kBuf.getLong(8)
                val vBuf = ByteBuffer.wrap(valBytes, valOff, valLen).slice().order(ByteOrder.LITTLE_ENDIAN)
                val lenAndFlags = vBuf.getLong(0)
                val lengthBytes = lenAndFlags and EXTENT_LEN_MASK
                val physBlock = vBuf.getLong(8)
                if (lengthBytes > 0L) {
                    extents.add(ApfsFileExtent(logicalOffset, lengthBytes, physBlock))
                }
            }
        }
        return extents.sortedBy { it.logicalOffset }
    }

    /**
     * Streams up to `maxBytes` (or the entire file if `maxBytes == Long.MAX_VALUE`) of an APFS file
     * sequentially in large multi-block USB bursts while computing its SHA-256 digest.
     */
    fun streamFileReadOnly(
        volume: ApfsVolumeDescriptor,
        blockSize: Int,
        privateId: Long,
        fileSizeBytes: Long,
        outputStream: OutputStream,
        maxBytes: Long = Long.MAX_VALUE,
        inodeIdForXattr: Long? = null,
        isPaused: () -> Boolean = { false },
        shouldAbort: () -> Boolean = { false },
        onProgress: (Long) -> Unit = {}
    ): Result<String> {
        if (volume.isEncrypted && volumeKeyMaterial == null) {
            return Result.failure(IllegalStateException("Volume is FileVault encrypted. Unlock it in Drives first."))
        }
        val targetBytes = min(fileSizeBytes, maxBytes).coerceAtLeast(0L)
        if (targetBytes == 0L) {
            val emptyHash = MessageDigest.getInstance("SHA-256").digest().joinToString("") { "%02x".format(it) }
            return Result.success(emptyHash)
        }

        val extents = resolveFileExtents(volume, blockSize, privateId, shouldAbort)
        if (extents.isEmpty()) {
            // Check for transparent macOS com.apple.decmpfs compression (Zlib / LZVN)
            val xattrInode = inodeIdForXattr ?: privateId
            val decompressed = readDecmpfsFileBytes(volume, blockSize, xattrInode, shouldAbort)
            if (decompressed != null) {
                val sliceLen = min(targetBytes, decompressed.size.toLong()).toInt().coerceAtLeast(0)
                val digest = MessageDigest.getInstance("SHA-256")
                outputStream.write(decompressed, 0, sliceLen)
                outputStream.flush()
                digest.update(decompressed, 0, sliceLen)
                onProgress(sliceLen.toLong())
                val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
                return Result.success(sha256)
            }
            return Result.failure(IllegalStateException("No readable data extents found for this APFS file."))
        }

        val digest = MessageDigest.getInstance("SHA-256")
        var remaining = targetBytes
        var written = 0L
        val zeroBlock = ByteArray(blockSize)
        val cryptoUnitsPerBlock = (blockSize / 512).coerceAtLeast(1)

        fun waitWhilePausedOrAbort(): Boolean {
            while (isPaused()) {
                if (shouldAbort()) return true
                try {
                    Thread.sleep(120L)
                } catch (_: InterruptedException) {
                    return true
                }
            }
            return shouldAbort()
        }

        for (ext in extents) {
            if (remaining <= 0L) break
            if (waitWhilePausedOrAbort()) {
                return Result.failure(IllegalStateException("USB disconnected — APFS read paused cleanly."))
            }

            // Skip extents already covered by earlier logical range
            val extEnd = ext.logicalOffset + ext.lengthBytes
            if (extEnd <= written) continue

            // Fill sparse hole if logical offset jumps ahead of current written offset
            while (ext.logicalOffset > written && remaining > 0L) {
                if (waitWhilePausedOrAbort()) {
                    return Result.failure(IllegalStateException("USB disconnected — APFS read paused cleanly."))
                }
                val gap = min(min(ext.logicalOffset - written, remaining), blockSize.toLong()).toInt()
                outputStream.write(zeroBlock, 0, gap)
                digest.update(zeroBlock, 0, gap)
                written += gap
                remaining -= gap
                onProgress(written)
            }
            if (remaining <= 0L) break

            // Trim prefix if this extent overlaps already-written bytes
            val trimBytes = (written - ext.logicalOffset).coerceAtLeast(0L)
            val skipBlocks = trimBytes / blockSize
            var intraBlockSkip = (trimBytes % blockSize).toInt()
            var extentBytesLeft = min(ext.lengthBytes - trimBytes, remaining)
            var currentBlock = if (ext.physicalBlock == 0L) 0L else ext.physicalBlock + skipBlocks

            while (extentBytesLeft > 0L && remaining > 0L) {
                if (waitWhilePausedOrAbort()) {
                    return Result.failure(IllegalStateException("USB disconnected — APFS read paused cleanly."))
                }
                if (ext.physicalBlock == 0L) {
                    val toZero = min(extentBytesLeft, blockSize.toLong()).toInt()
                    outputStream.write(zeroBlock, 0, toZero)
                    digest.update(zeroBlock, 0, toZero)
                    written += toZero
                    remaining -= toZero
                    extentBytesLeft -= toZero
                    onProgress(written)
                    continue
                }

                val blocksNeeded = ((extentBytesLeft + intraBlockSkip + blockSize - 1) / blockSize).coerceAtLeast(1L)
                // Burst up to 32 blocks (128 KB at 4 KB block size) per SCSI read for fast large-file throughput
                val burstBlocks = min(32L, blocksNeeded).toInt()
                val rawChunk = if (readContainerBlocks != null && burstBlocks > 1) {
                    readContainerBlocks.invoke(currentBlock, burstBlocks, blockSize)
                } else {
                    readContainerBlock(currentBlock, blockSize)
                } ?: return Result.failure(IllegalStateException("USB read interrupted while streaming APFS file."))

                val plainChunk = if (volume.isEncrypted && volumeKeyMaterial != null) {
                    ApfsFileVaultCrypto.decryptXtsBlock(
                        dataKey = volumeKeyMaterial.vek,
                        tweakKey = volumeKeyMaterial.tweakKey,
                        firstSectorNumber = currentBlock * cryptoUnitsPerBlock,
                        ciphertext = rawChunk,
                        cryptoUnitSize = 512
                    )
                } else {
                    rawChunk
                }

                val availInChunk = (plainChunk.size - intraBlockSkip).coerceAtLeast(0)
                val toWrite = min(extentBytesLeft, availInChunk.toLong()).toInt()
                if (toWrite <= 0) {
                    return Result.failure(IllegalStateException("USB read returned an empty APFS block chunk."))
                }
                outputStream.write(plainChunk, intraBlockSkip, toWrite)
                digest.update(plainChunk, intraBlockSkip, toWrite)
                written += toWrite
                remaining -= toWrite
                extentBytesLeft -= toWrite
                intraBlockSkip = 0
                val consumedBlocks = (plainChunk.size / blockSize).coerceAtLeast(1)
                currentBlock += consumedBlocks
                onProgress(written)
            }
        }

        // Fill any trailing sparse bytes up to exact logical file size
        while (remaining > 0L) {
            if (waitWhilePausedOrAbort()) {
                return Result.failure(IllegalStateException("USB disconnected — APFS read paused cleanly."))
            }
            val pad = min(remaining, blockSize.toLong()).toInt()
            outputStream.write(zeroBlock, 0, pad)
            digest.update(zeroBlock, 0, pad)
            written += pad
            remaining -= pad
            onProgress(written)
        }

        if (written != targetBytes) {
            return Result.failure(IllegalStateException("APFS file read ended early ($written of $targetBytes bytes)."))
        }

        outputStream.flush()
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        return Result.success(sha256)
    }

    /**
     * Reads and transparently decompresses a macOS `com.apple.decmpfs` compressed file into memory.
     */
    fun readDecmpfsFileBytes(
        volume: ApfsVolumeDescriptor,
        blockSize: Int,
        inodeId: Long,
        shouldAbort: () -> Boolean = { false }
    ): ByteArray? {
        val volOmapTreeRoot = readOmapTreeRootBlock(volume.volumeOmapOid, blockSize) ?: return null
        val fsRootPhysBlock = resolveOmapOid(volOmapTreeRoot, volume.rootTreeOid, blockSize) ?: return null
        val decmpfs = readXattrBytes(fsRootPhysBlock, volOmapTreeRoot, blockSize, inodeId, "com.apple.decmpfs", volume.isEncrypted, shouldAbort)
            ?: return null
        val hdr = ApfsDecmpfsDecompressor.parseHeader(decmpfs) ?: return null
        val rsrc = if (hdr.compressionType == ApfsDecmpfsDecompressor.TYPE_ZLIB_RSRC ||
            hdr.compressionType == ApfsDecmpfsDecompressor.TYPE_LZVN_RSRC
        ) {
            readXattrBytes(fsRootPhysBlock, volOmapTreeRoot, blockSize, inodeId, "com.apple.ResourceFork", volume.isEncrypted, shouldAbort)
        } else null
        return ApfsDecmpfsDecompressor.decompress(decmpfs, rsrc)
    }

    private fun readXattrBytes(
        fsRootPhysBlock: Long,
        volOmapTreeRoot: Long,
        blockSize: Int,
        inodeId: Long,
        xattrName: String,
        isEncrypted: Boolean,
        shouldAbort: () -> Boolean
    ): ByteArray? {
        var found: ByteArray? = null
        scanFsTreeForObjectId(
            nodePhysBlock = fsRootPhysBlock,
            volOmapTreeRoot = volOmapTreeRoot,
            blockSize = blockSize,
            targetObjId = inodeId,
            targetObjType = APFS_TYPE_XATTR,
            shouldAbort = shouldAbort
        ) { keyBytes, keyOff, keyLen, valBytes, valOff, valLen ->
            if (found != null || keyLen < 11 || valLen < 4) return@scanFsTreeForObjectId
            val kBuf = ByteBuffer.wrap(keyBytes, keyOff, keyLen).slice().order(ByteOrder.LITTLE_ENDIAN)
            val nameLen = kBuf.getShort(8).toInt() and 0xFFFF
            if (10 + nameLen > keyLen) return@scanFsTreeForObjectId
            val name = readNullTerminatedUtf8(keyBytes, keyOff + 10, nameLen)
            if (name != xattrName) return@scanFsTreeForObjectId

            val vBuf = ByteBuffer.wrap(valBytes, valOff, valLen).slice().order(ByteOrder.LITTLE_ENDIAN)
            val xFlags = vBuf.getShort(0).toInt() and 0xFFFF
            val dataLen = vBuf.getShort(2).toInt() and 0xFFFF
            if ((xFlags and XATTR_DATA_EMBEDDED) != 0 && 4 + dataLen <= valLen) {
                found = valBytes.copyOfRange(valOff + 4, valOff + 4 + dataLen)
            } else if ((xFlags and XATTR_DATA_STREAM) != 0 && valLen >= 20) {
                // Stream-backed xattr (e.g. ResourceFork): j_xattr_dstream_t -> xattr_obj_id (8B) + dstream.size (8B)
                val xattrObjId = vBuf.getLong(4)
                val dstreamSize = vBuf.getLong(12).coerceIn(0L, 16L * 1024 * 1024).toInt()
                if (xattrObjId > 0L && dstreamSize > 0) {
                    val out = java.io.ByteArrayOutputStream(dstreamSize)
                    val xExtents = mutableListOf<ApfsFileExtent>()
                    scanFsTreeForObjectId(
                        nodePhysBlock = fsRootPhysBlock,
                        volOmapTreeRoot = volOmapTreeRoot,
                        blockSize = blockSize,
                        targetObjId = xattrObjId,
                        targetObjType = APFS_TYPE_FILE_EXTENT,
                        shouldAbort = shouldAbort
                    ) { ek, ekOff, ekLen, ev, evOff, evLen ->
                        if (ekLen >= 16 && evLen >= 24) {
                            val ekb = ByteBuffer.wrap(ek, ekOff, ekLen).slice().order(ByteOrder.LITTLE_ENDIAN)
                            val evb = ByteBuffer.wrap(ev, evOff, evLen).slice().order(ByteOrder.LITTLE_ENDIAN)
                            val len = evb.getLong(0) and EXTENT_LEN_MASK
                            val pb = evb.getLong(8)
                            if (len > 0L) xExtents.add(ApfsFileExtent(ekb.getLong(8), len, pb))
                        }
                    }
                    var rem = dstreamSize
                    val cryptoUnitsPerBlock = (blockSize / 512).coerceAtLeast(1)
                    for (ext in xExtents.sortedBy { it.logicalOffset }) {
                        if (rem <= 0) break
                        var pb = ext.physicalBlock
                        var extLeft = min(ext.lengthBytes.toInt(), rem)
                        while (extLeft > 0 && rem > 0) {
                            val rawBlk = readBlockCached(pb, blockSize) ?: break
                            val blk = if (isEncrypted && volumeKeyMaterial != null) {
                                ApfsFileVaultCrypto.decryptXtsBlock(
                                    dataKey = volumeKeyMaterial.vek,
                                    tweakKey = volumeKeyMaterial.tweakKey,
                                    firstSectorNumber = pb * cryptoUnitsPerBlock,
                                    ciphertext = rawBlk,
                                    cryptoUnitSize = 512
                                )
                            } else rawBlk
                            val take = min(extLeft, blk.size)
                            out.write(blk, 0, take)
                            extLeft -= take
                            rem -= take
                            pb++
                        }
                    }
                    found = out.toByteArray()
                }
            }
        }
        return found
    }

    // -------------------------------------------------------------------------
    // Internal APFS Structural Parsers
    // -------------------------------------------------------------------------

    private fun parseContainerSuperblock(block: ByteArray): ContainerSuperblock? {
        if (block.size < 256) return null
        val le = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
        val magic = le.getInt(32)
        if (magic != MAGIC_NXSB) return null

        val storedCksum = le.getLong(0)
        val cksumValid = ApfsFletcher64.verify(block)
        // If a non-zero checksum is stamped (every real Mac APFS disk), reject torn/corrupt blocks immediately
        if (storedCksum != 0L && !cksumValid) return null

        val xid = le.getLong(16)
        val blockSize = le.getInt(36).takeIf { it in 4096..65536 && (it and (it - 1)) == 0 } ?: 4096
        val blockCount = le.getLong(40)
        val spacemanOid = le.getLong(152) // 0x98
        val omapOid = le.getLong(160) // 0xA0
        val maxFs = le.getInt(180).coerceIn(1, 100) // 0xB4

        val keylockerStart = if (block.size >= 1304) le.getLong(1288) else 0L // 0x508
        val keylockerCount = if (block.size >= 1304) le.getLong(1296) else 0L
        val fusionMtOid = if (block.size >= 1360) le.getLong(1352) else 0L // 0x548

        val fsOids = mutableListOf<Long>()
        val arrayStart = 184 // 0xB8
        for (i in 0 until maxFs) {
            val pos = arrayStart + i * 8
            if (pos + 8 > block.size) break
            val oid = le.getLong(pos)
            if (oid != 0L) fsOids.add(oid)
        }

        return ContainerSuperblock(
            blockSize = blockSize,
            blockCount = blockCount,
            xid = xid,
            omapOid = omapOid,
            spacemanOid = spacemanOid,
            isFusion = fusionMtOid != 0L,
            keylockerStartBlock = keylockerStart,
            keylockerBlockCount = keylockerCount,
            fletcher64Verified = cksumValid,
            fsOids = fsOids
        )
    }

    private fun resolveLatestCheckpointSuperblock(
        block0: ByteArray,
        initial: ContainerSuperblock
    ): ContainerSuperblock {
        if (block0.size < 136) return initial
        val le = ByteBuffer.wrap(block0).order(ByteOrder.LITTLE_ENDIAN)
        // nx_xp_desc_blocks at 0x68 (104), nx_xp_desc_base at 0x70 (112)
        val xpDescBlocksRaw = le.getInt(104)
        val isTree = (xpDescBlocksRaw and Int.MIN_VALUE) != 0
        // Large 1 TB–4 TB Mac SSDs commonly have 256–1024 checkpoint ring blocks; scan in fast 32-block bursts
        val xpDescBlocks = (xpDescBlocksRaw and 0x7FFF_FFFF).coerceIn(0, 1024)
        val xpDescBase = le.getLong(112)
        if (isTree || xpDescBase <= 0L || xpDescBlocks <= 0) return initial

        var best = initial
        val bs = initial.blockSize
        var i = 0
        while (i < xpDescBlocks) {
            val burst = min(32, xpDescBlocks - i)
            val rawBurst = if (readContainerBlocks != null && burst > 1) {
                readContainerBlocks.invoke(xpDescBase + i, burst, bs)
            } else null

            if (rawBurst != null && rawBurst.size >= bs) {
                val blocksInBurst = min(burst, rawBurst.size / bs)
                for (b in 0 until blocksInBurst) {
                    val off = b * bs
                    // Quick magic check ("NXSB" at +32) before copying block
                    if (rawBurst[off + 32] == 'N'.code.toByte() &&
                        rawBurst[off + 33] == 'X'.code.toByte() &&
                        rawBurst[off + 34] == 'S'.code.toByte() &&
                        rawBurst[off + 35] == 'B'.code.toByte()
                    ) {
                        val candidateBlock = rawBurst.copyOfRange(off, off + bs)
                        val parsed = parseContainerSuperblock(candidateBlock) ?: continue
                        if (parsed.xid > best.xid && parsed.omapOid > 0L) {
                            best = parsed
                        }
                    }
                }
                i += blocksInBurst.coerceAtLeast(1)
            } else {
                val candidateBlock = readBlockCached(xpDescBase + i, bs)
                if (candidateBlock != null) {
                    val parsed = parseContainerSuperblock(candidateBlock)
                    if (parsed != null && parsed.xid > best.xid && parsed.omapOid > 0L) {
                        best = parsed
                    }
                }
                i++
            }
        }
        return best
    }

    private fun readOmapTreeRootBlock(omapPhysBlock: Long, blockSize: Int): Long? {
        val omapBlock = readBlockCached(omapPhysBlock, blockSize) ?: return null
        if (omapBlock.size < 56) return null
        val le = ByteBuffer.wrap(omapBlock).order(ByteOrder.LITTLE_ENDIAN)
        val treeOid = le.getLong(48) // om_tree_oid at 0x30
        return treeOid.takeIf { it > 0L }
    }

    /**
     * Resolves a virtual APFS OID to its latest physical block address using an OMAP B-Tree.
     */
    private fun resolveOmapOid(
        omapRootPhysBlock: Long,
        targetOid: Long,
        blockSize: Int,
        maxDepth: Int = 12
    ): Long? {
        var currentBlock = omapRootPhysBlock
        var depth = 0

        while (depth < maxDepth) {
            depth++
            val node = readBlockCached(currentBlock, blockSize) ?: return null
            if (node.size < BTREE_HEADER_SIZE) return null
            val le = ByteBuffer.wrap(node).order(ByteOrder.LITTLE_ENDIAN)
            val flags = le.getShort(32).toInt() and 0xFFFF
            val nkeys = le.getInt(36).coerceIn(0, 2048)
            val tableOff = le.getShort(40).toInt() and 0xFFFF
            val tableLen = le.getShort(42).toInt() and 0xFFFF

            val isRoot = (flags and BTNODE_ROOT) != 0
            val isLeaf = (flags and BTNODE_LEAF) != 0
            val isFixed = (flags and BTNODE_FIXED_KV_SIZE) != 0

            val tocStart = BTREE_HEADER_SIZE + tableOff
            val keyAreaBase = tocStart + tableLen
            val valAreaEnd = if (isRoot) blockSize - BTREE_INFO_FOOTER_SIZE else blockSize

            if (nkeys == 0 || keyAreaBase >= valAreaEnd) return null

        if (isLeaf) {
                // Binary search for first key with oid >= targetOid (O(log K))
                var lo = 0
                var hi = nkeys
                while (lo < hi) {
                    val mid = (lo + hi) ushr 1
                    val entry = readTocEntry(le, tocStart, mid, isFixed, keyAreaBase, valAreaEnd, 16, 16)
                    if (entry == null || entry.kPos + 8 > node.size) {
                        lo = 0
                        break
                    }
                    val midOid = le.getLong(entry.kPos)
                    if (midOid < targetOid) lo = mid + 1 else hi = mid
                }

                var bestXid = Long.MIN_VALUE
                var bestPaddr: Long? = null
                for (i in lo until nkeys) {
                    val (kPos, _, vPos, vLen) = readTocEntry(le, tocStart, i, isFixed, keyAreaBase, valAreaEnd, 16, 16)
                        ?: continue
                    if (kPos + 16 > node.size || vPos < 0 || vPos + 16 > node.size || vLen < 16) continue
                    val oid = le.getLong(kPos)
                    val xid = le.getLong(kPos + 8)
                    if (oid == targetOid && xid >= bestXid) {
                        val ovFlags = le.getInt(vPos)
                        val paddr = le.getLong(vPos + 8)
                        bestXid = xid
                        bestPaddr = if ((ovFlags and 0x00000001) != 0 || paddr <= 0L) null else paddr
                    } else if (oid > targetOid) {
                        break
                    }
                }
                return bestPaddr
            } else {
                // Internal OMAP node: binary search for last key where key.oid <= targetOid
                var lo = 0
                var hi = nkeys - 1
                var chosenIdx = -1
                while (lo <= hi) {
                    val mid = (lo + hi) ushr 1
                    val entry = readTocEntry(le, tocStart, mid, isFixed, keyAreaBase, valAreaEnd, 16, 8)
                    if (entry == null || entry.kPos + 8 > node.size) break
                    val oid = le.getLong(entry.kPos)
                    if (oid <= targetOid) {
                        chosenIdx = mid
                        lo = mid + 1
                    } else {
                        hi = mid - 1
                    }
                }
                val chosenEntry = if (chosenIdx >= 0) {
                    readTocEntry(le, tocStart, chosenIdx, isFixed, keyAreaBase, valAreaEnd, 16, 8)
                } else null
                val chosenChildBlock = chosenEntry?.takeIf {
                    it.vPos >= 0 && it.vPos + 8 <= node.size && it.vLen >= 8
                }?.let { le.getLong(it.vPos) }
                currentBlock = chosenChildBlock?.takeIf { it > 0L } ?: return null
            }
        }
        return null
    }

    private fun parseVolumeSuperblock(
        block: ByteArray,
        volumeIndex: Int,
        volumeOid: Long,
        volumePhysBlock: Long,
        container: ContainerSuperblock
    ): ApfsVolumeDescriptor? {
        if (block.size < 1024) return null
        val le = ByteBuffer.wrap(block).order(ByteOrder.LITTLE_ENDIAN)
        if (le.getInt(32) != MAGIC_APSB) return null

        val storedCksum = le.getLong(0)
        val volCksumValid = ApfsFletcher64.verify(block)
        if (storedCksum != 0L && !volCksumValid) return null

        // Per Apple APFS Reference (`apfs_superblock_t`):
        // 0x60..0x73 = apfs_meta_crypto (20B), 0xF0..0xFF = apfs_vol_uuid (16B),
        // 0x100 = apfs_last_mod_time (8B), 0x108 (264) = apfs_fs_flags (8B).
        val fsFlags = le.getLong(264) // apfs_fs_flags at 0x108
        val omapOid = le.getLong(128) // apfs_omap_oid at 0x80
        val rootTreeOid = le.getLong(136) // apfs_root_tree_oid at 0x88
        val nextObjId = le.getLong(176).coerceAtLeast(16L) // apfs_next_obj_id at 0xB0
        val numFiles = le.getLong(184).coerceAtLeast(0L) // apfs_num_files at 0xB8
        val numDirs = le.getLong(192).coerceAtLeast(0L) // apfs_num_directories at 0xC0
        val numSnapshots = le.getLong(216).coerceAtLeast(0L) // apfs_num_snapshots at 0xD8
        val volRole = le.getShort(964).toInt() and 0xFFFF // apfs_role at 0x3C4

        val uuidHex = if (block.size >= 256) {
            val u = block.copyOfRange(240, 256)
            if (u.any { it != 0.toByte() }) {
                u.joinToString("") { "%02x".format(it) }
            } else null
        } else null

        val volName = readNullTerminatedUtf8(block, 704, 256).trim()
            .ifBlank { readNullTerminatedUtf8(block, 960, 256).trim() }
            .ifBlank { "APFS Volume ${volumeIndex + 1}" }

        // If APFS_FS_UNENCRYPTED bit (0x01) in apfs_fs_flags (0x108) is NOT set, volume is FileVault encrypted
        val isEncrypted = (fsFlags and APFS_FS_UNENCRYPTED) == 0L

        return ApfsVolumeDescriptor(
            volumeIndex = volumeIndex,
            volumeOid = volumeOid,
            volumePhysBlock = volumePhysBlock,
            volumeName = volName,
            volumeOmapOid = omapOid,
            rootTreeOid = rootTreeOid,
            isEncrypted = isEncrypted,
            fileCount = numFiles,
            dirCount = numDirs,
            checkpointXid = container.xid,
            fletcher64Verified = container.fletcher64Verified && volCksumValid,
            snapshotCount = numSnapshots,
            volumeRole = volRole,
            isFusion = container.isFusion,
            keylockerStartBlock = container.keylockerStartBlock,
            keylockerBlockCount = container.keylockerBlockCount,
            nextObjId = nextObjId,
            spacemanOid = container.spacemanOid,
            volumeUuidHex = uuidHex
        )
    }

    /**
     * Traverses the APFS File System B-Tree (FS-Root) in O(log N) to visit all leaf records
     * matching `(targetObjId, targetObjType)`. Handles multi-leaf spans cleanly.
     */
    private fun scanFsTreeForObjectId(
        nodePhysBlock: Long,
        volOmapTreeRoot: Long,
        blockSize: Int,
        targetObjId: Long,
        targetObjType: Int,
        shouldAbort: () -> Boolean,
        depth: Int = 0,
        onMatch: (keyBytes: ByteArray, keyOff: Int, keyLen: Int, valBytes: ByteArray, valOff: Int, valLen: Int) -> Unit
    ) {
        if (depth > 14 || shouldAbort()) return
        val node = readBlockCached(nodePhysBlock, blockSize) ?: return
        if (node.size < BTREE_HEADER_SIZE) return

        val le = ByteBuffer.wrap(node).order(ByteOrder.LITTLE_ENDIAN)
        val flags = le.getShort(32).toInt() and 0xFFFF
        val nkeys = le.getInt(36).coerceIn(0, 2048)
        val tableOff = le.getShort(40).toInt() and 0xFFFF
        val tableLen = le.getShort(42).toInt() and 0xFFFF

        val isRoot = (flags and BTNODE_ROOT) != 0
        val isLeaf = (flags and BTNODE_LEAF) != 0
        val isFixed = (flags and BTNODE_FIXED_KV_SIZE) != 0

        val tocStart = BTREE_HEADER_SIZE + tableOff
        val keyAreaBase = tocStart + tableLen
        val valAreaEnd = if (isRoot) blockSize - BTREE_INFO_FOOTER_SIZE else blockSize
        if (nkeys == 0 || keyAreaBase >= valAreaEnd) return

        if (isLeaf) {
            // Binary search for first leaf key with (objId, objType) >= (targetObjId, targetObjType)
            var lo = 0
            var hi = nkeys
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                val entry = readTocEntry(le, tocStart, mid, isFixed, keyAreaBase, valAreaEnd, 8, 8)
                if (entry == null || entry.kLen < 8 || entry.kPos + 8 > node.size) {
                    lo = 0
                    break
                }
                val hdr = le.getLong(entry.kPos)
                val midObjId = hdr and OBJ_ID_MASK
                val midObjType = (hdr ushr 60).toInt()
                if (midObjId < targetObjId || (midObjId == targetObjId && midObjType < targetObjType)) {
                    lo = mid + 1
                } else {
                    hi = mid
                }
            }
            for (i in lo until nkeys) {
                if (shouldAbort()) return
                val (kPos, kLen, vPos, vLen) = readTocEntry(le, tocStart, i, isFixed, keyAreaBase, valAreaEnd, 8, 8)
                    ?: continue
                if (kLen < 8 || kPos + kLen > node.size || vPos < 0 || vPos + vLen > node.size) continue
                val hdr = le.getLong(kPos)
                val objId = hdr and OBJ_ID_MASK
                val objType = (hdr ushr 60).toInt()
                if (objId == targetObjId && objType == targetObjType) {
                    onMatch(node, kPos, kLen, node, vPos, vLen)
                } else if (objId > targetObjId || (objId == targetObjId && objType > targetObjType)) {
                    break
                }
            }
        } else {
            // Collect child indices whose key range can contain (targetObjId, targetObjType)
            data class ChildRange(val firstObjId: Long, val firstType: Int, val childVirtualOid: Long)
            val children = ArrayList<ChildRange>(nkeys)
            for (i in 0 until nkeys) {
                val (kPos, kLen, vPos, vLen) = readTocEntry(le, tocStart, i, isFixed, keyAreaBase, valAreaEnd, 8, 8)
                    ?: continue
                if (kLen < 8 || vLen < 8 || kPos + 8 > node.size || vPos < 0 || vPos + 8 > node.size) continue
                val hdr = le.getLong(kPos)
                val objId = hdr and OBJ_ID_MASK
                val objType = (hdr ushr 60).toInt()
                val childOid = le.getLong(vPos)
                children.add(ChildRange(objId, objType, childOid))
            }

            for (idx in children.indices) {
                if (shouldAbort()) return
                val cur = children[idx]
                val next = children.getOrNull(idx + 1)
                val startsAtOrBeforeTarget = cur.firstObjId < targetObjId ||
                    (cur.firstObjId == targetObjId && cur.firstType <= targetObjType)
                val nextStartsAfterTarget = next != null && (
                    next.firstObjId > targetObjId ||
                        (next.firstObjId == targetObjId && next.firstType > targetObjType)
                    )
                // Also include if current is strictly <= target AND (no next OR next >= target)
                val nextStillBeforeTarget = next != null && (
                    next.firstObjId < targetObjId ||
                        (next.firstObjId == targetObjId && next.firstType < targetObjType)
                    )
                if (startsAtOrBeforeTarget && !nextStillBeforeTarget) {
                    val childPhys = resolveOmapOid(volOmapTreeRoot, cur.childVirtualOid, blockSize) ?: continue
                    scanFsTreeForObjectId(
                        nodePhysBlock = childPhys,
                        volOmapTreeRoot = volOmapTreeRoot,
                        blockSize = blockSize,
                        targetObjId = targetObjId,
                        targetObjType = targetObjType,
                        shouldAbort = shouldAbort,
                        depth = depth + 1,
                        onMatch = onMatch
                    )
                    if (nextStartsAfterTarget) break
                }
            }
        }
    }

    private data class TocEntry(val kPos: Int, val kLen: Int, val vPos: Int, val vLen: Int)

    private fun readTocEntry(
        le: ByteBuffer,
        tocStart: Int,
        index: Int,
        isFixed: Boolean,
        keyAreaBase: Int,
        valAreaEnd: Int,
        fixedKeyLen: Int,
        fixedValLen: Int
    ): TocEntry? {
        return if (isFixed) {
            val pos = tocStart + index * 4
            if (pos + 4 > le.limit()) return null
            val kOff = le.getShort(pos).toInt() and 0xFFFF
            val vOff = le.getShort(pos + 2).toInt() and 0xFFFF
            TocEntry(
                kPos = keyAreaBase + kOff,
                kLen = fixedKeyLen,
                vPos = valAreaEnd - vOff,
                vLen = fixedValLen
            )
        } else {
            val pos = tocStart + index * 8
            if (pos + 8 > le.limit()) return null
            val kOff = le.getShort(pos).toInt() and 0xFFFF
            val kLen = le.getShort(pos + 2).toInt() and 0xFFFF
            val vOff = le.getShort(pos + 4).toInt() and 0xFFFF
            val vLen = le.getShort(pos + 6).toInt() and 0xFFFF
            TocEntry(
                kPos = keyAreaBase + kOff,
                kLen = kLen,
                vPos = valAreaEnd - vOff,
                vLen = vLen
            )
        }
    }

    private fun parseDrecName(bytes: ByteArray, keyOff: Int, keyLen: Int): String {
        val le = ByteBuffer.wrap(bytes, keyOff, keyLen).slice().order(ByteOrder.LITTLE_ENDIAN)
        // Prefer exact length match for hashed key (j_drec_hashed_key_t): 8B hdr + 4B name_len_and_hash + name
        if (keyLen >= 13) {
            val hashedLen = le.getInt(8) and 0x3FF
            if (hashedLen in 1..1023 && 12 + hashedLen == keyLen) {
                return readNullTerminatedUtf8(bytes, keyOff + 12, hashedLen)
            }
        }
        // Prefer exact length match for unhashed key (j_drec_key_t): 8B hdr + 2B name_len + name
        if (keyLen >= 11) {
            val plainLen = le.getShort(8).toInt() and 0xFFFF
            if (plainLen in 1..1023 && 10 + plainLen == keyLen) {
                return readNullTerminatedUtf8(bytes, keyOff + 10, plainLen)
            }
        }
        // Bounded fallback for padded keys
        if (keyLen >= 13) {
            val hashedLen = le.getInt(8) and 0x3FF
            if (hashedLen in 1..1023 && 12 + hashedLen <= keyLen) {
                return readNullTerminatedUtf8(bytes, keyOff + 12, hashedLen)
            }
        }
        if (keyLen >= 11) {
            val plainLen = le.getShort(8).toInt() and 0xFFFF
            if (plainLen in 1..1023 && 10 + plainLen <= keyLen) {
                return readNullTerminatedUtf8(bytes, keyOff + 10, plainLen)
            }
        }
        return ""
    }

    private fun parseInodeDstreamSize(bytes: ByteArray, xfOff: Int, xfAvail: Int): Long? {
        if (xfAvail < 4 || xfOff + 4 > bytes.size) return null
        val le = ByteBuffer.wrap(bytes, xfOff, xfAvail).slice().order(ByteOrder.LITTLE_ENDIAN)
        val numExts = le.getShort(0).toInt() and 0xFFFF
        if (numExts == 0 || numExts > 64) return null
        val headersEnd = 4 + numExts * 4
        if (headersEnd > xfAvail) return null

        var dataCursor = headersEnd
        for (i in 0 until numExts) {
            val hPos = 4 + i * 4
            val xType = bytes[xfOff + hPos].toInt() and 0xFF
            val xSize = le.getShort(hPos + 2).toInt() and 0xFFFF
            if (dataCursor + xSize > xfAvail) break
            if (xType == INO_EXT_TYPE_DSTREAM && xSize >= 8) {
                return le.getLong(dataCursor).coerceAtLeast(0L)
            }
            // Extended field payloads are 8-byte aligned inside xf_blob_t
            dataCursor += ((xSize + 7) / 8) * 8
        }
        return null
    }

    private fun readNullTerminatedUtf8(bytes: ByteArray, offset: Int, maxLen: Int): String {
        if (offset < 0 || offset >= bytes.size) return ""
        val limit = min(bytes.size, offset + maxLen)
        var end = offset
        while (end < limit && bytes[end] != 0.toByte()) {
            end++
        }
        if (end <= offset) return ""
        return String(bytes, offset, end - offset, Charsets.UTF_8)
    }
}
