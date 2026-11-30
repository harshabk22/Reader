package com.example.data.usb

import com.example.domain.model.FilesystemType
import com.example.domain.model.PartitionInfo
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class SuperblockProbeResult(
    val filesystem: FilesystemType,
    val volumeLabel: String? = null,
    val isJournaled: Boolean = false,
    val isEncrypted: Boolean = false,
    val volumeUuid: String? = null,
    val blockSizeBytes: Int = 512,
    val fileCountEstimate: Long? = null,
    val hfsCatalogStartBlock: Long? = null,
    val hfsCatalogBlockCount: Long? = null,
    val hfsCatalogExtents: List<HfsPlusExtentDescriptor> = emptyList(),
    val hfsExtentsOverflowExtents: List<HfsPlusExtentDescriptor> = emptyList()
)

data class HfsBTreeHeader(
    val treeDepth: Int,
    val rootNode: Int,
    val firstLeafNode: Int,
    val lastLeafNode: Int,
    val nodeSize: Int,
    val totalNodes: Int
)

data class HfsPlusExtentDescriptor(
    val startBlock: Long,
    val blockCount: Long
)

data class HfsPlusCatalogEntry(
    val cnid: Int,
    val parentCnid: Int,
    val name: String,
    val isDirectory: Boolean,
    val logicalSizeBytes: Long,
    val firstExtentStartBlock: Long,
    val firstExtentBlockCount: Long,
    val extents: List<HfsPlusExtentDescriptor> = emptyList(),
    val modifiedMillis: Long = 0L
)

/**
 * Pure-Kotlin, strictly READ-ONLY binary parser for MBR, GPT, APFS, HFS+/HFSX, exFAT, FAT32, NTFS, and EXT4.
 * Operates exclusively on immutable ByteArrays read from storage—zero write operations exist.
 */
object FilesystemSignatureParser {

    const val GUID_APPLE_APFS = "7C3457EF-0000-11AA-AA11-00306543ECAC"
    const val GUID_APPLE_HFS_PLUS = "48465300-0000-11AA-AA11-00306543ECAC"
    const val GUID_MICROSOFT_BASIC_DATA = "EBD0A0A2-B9E5-4433-87C0-68B6B72699C7"
    const val GUID_EFI_SYSTEM = "C12A7328-F81F-11D2-BA4B-00A0C93EC93B"
    const val GUID_LINUX_FS = "0FC63DAF-8483-4772-8E79-3D69D8477DE4"
    private const val GUID_EMPTY = "00000000-0000-0000-0000-000000000000"

    fun hasGptSignature(lba1Sector: ByteArray): Boolean {
        if (lba1Sector.size < 8) return false
        return String(lba1Sector, 0, 8, Charsets.US_ASCII) == "EFI PART"
    }

    fun parseGptPartitions(
        lba1Header: ByteArray,
        entriesBytes: ByteArray,
        logicalBlockSize: Int = 512
    ): List<PartitionInfo> {
        if (!hasGptSignature(lba1Header) || lba1Header.size < 92) return emptyList()
        val hdr = ByteBuffer.wrap(lba1Header).order(ByteOrder.LITTLE_ENDIAN)
        val numEntries = hdr.getInt(80).coerceIn(0, 128)
        val entrySize = hdr.getInt(84).coerceAtLeast(128)

        val result = mutableListOf<PartitionInfo>()
        for (i in 0 until numEntries) {
            val offset = i * entrySize
            if (offset + 128 > entriesBytes.size) break
            val typeGuid = readMixedEndianGuid(entriesBytes, offset)
            if (typeGuid == GUID_EMPTY) continue

            val buf = ByteBuffer.wrap(entriesBytes, offset, 128).order(ByteOrder.LITTLE_ENDIAN)
            val firstLba = buf.getLong(32)
            val lastLba = buf.getLong(40)
            if (lastLba < firstLba) continue

            val sectorCount = (lastLba - firstLba) + 1L
            val name = readUtf16LeNullTerminated(entriesBytes, offset + 56, 72)
                .ifBlank { defaultPartitionNameForGuid(typeGuid, result.size + 1) }

            val initialFs = guessFilesystemFromGuid(typeGuid)
            result.add(
                PartitionInfo(
                    index = result.size,
                    name = name,
                    typeGuid = typeGuid,
                    filesystem = initialFs,
                    startLba = firstLba,
                    sectorCount = sectorCount,
                    sizeBytes = sectorCount * logicalBlockSize.toLong(),
                    canBrowseReadOnly = initialFs == FilesystemType.HFS_PLUS || initialFs == FilesystemType.HFSX
                )
            )
        }
        return result
    }

    fun parseMbrPartitions(
        lba0Sector: ByteArray,
        logicalBlockSize: Int = 512
    ): List<PartitionInfo> {
        if (lba0Sector.size < 512) return emptyList()
        val sig0 = lba0Sector[510].toInt() and 0xFF
        val sig1 = lba0Sector[511].toInt() and 0xFF
        if (sig0 != 0x55 || sig1 != 0xAA) return emptyList()

        val result = mutableListOf<PartitionInfo>()
        val buf = ByteBuffer.wrap(lba0Sector).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until 4) {
            val offset = 446 + i * 16
            val typeCode = lba0Sector[offset + 4].toInt() and 0xFF
            if (typeCode == 0x00 || typeCode == 0xEE) continue // Empty or Protective GPT MBR
            val startLba = buf.getInt(offset + 8).toLong() and 0xFFFFFFFFL
            val sectorCount = buf.getInt(offset + 12).toLong() and 0xFFFFFFFFL
            if (sectorCount == 0L) continue

            val fs = when (typeCode) {
                0x07 -> FilesystemType.EXFAT // exFAT or NTFS; superblock probe refines
                0x0B, 0x0C -> FilesystemType.FAT32
                0xAF -> FilesystemType.HFS_PLUS
                0x83 -> FilesystemType.EXT4
                else -> FilesystemType.UNKNOWN
            }
            result.add(
                PartitionInfo(
                    index = result.size,
                    name = "Partition ${result.size + 1} (MBR 0x${typeCode.toString(16).uppercase()})",
                    typeGuid = "MBR-0x${typeCode.toString(16).uppercase().padStart(2, '0')}",
                    filesystem = fs,
                    startLba = startLba,
                    sectorCount = sectorCount,
                    sizeBytes = sectorCount * logicalBlockSize.toLong(),
                    canBrowseReadOnly = fs == FilesystemType.HFS_PLUS
                )
            )
        }
        return result
    }

    /**
     * Inspects the first >= 2048 bytes of a partition to determine exact filesystem superblock signatures.
     */
    fun inspectPartitionSuperblock(partitionHeadBytes: ByteArray): SuperblockProbeResult {
        if (partitionHeadBytes.size < 512) {
            return SuperblockProbeResult(FilesystemType.UNKNOWN)
        }

        // 1. APFS Container Superblock ("NXSB" at byte offset 32)
        if (partitionHeadBytes.size >= 120) {
            val magic32 = String(partitionHeadBytes, 32, 4, Charsets.US_ASCII)
            if (magic32 == "NXSB") {
                val le = ByteBuffer.wrap(partitionHeadBytes).order(ByteOrder.LITTLE_ENDIAN)
                val blockSize = le.getInt(36).takeIf { it in 512..65536 } ?: 4096
                val uuid = readBigEndianUuid(partitionHeadBytes, 72)
                // Per Apple APFS spec (`nx_superblock_t`): nx_features is at 0x30 (48), nx_incompatible_features at 0x40 (64)
                val features = if (partitionHeadBytes.size >= 56) le.getLong(48) else 0L
                val isEncryptedHint = (features and 0x04L) != 0L
                return SuperblockProbeResult(
                    filesystem = FilesystemType.APFS,
                    volumeLabel = "APFS Container",
                    isJournaled = true,
                    isEncrypted = isEncryptedHint,
                    volumeUuid = uuid,
                    blockSizeBytes = blockSize
                )
            }
        }

        // 2. HFS+ / HFSX Volume Header ("H+" or "HX" at byte offset 1024)
        if (partitionHeadBytes.size >= 1320) {
            val hfsSig = String(partitionHeadBytes, 1024, 2, Charsets.US_ASCII)
            if (hfsSig == "H+" || hfsSig == "HX") {
                val be = ByteBuffer.wrap(partitionHeadBytes).order(ByteOrder.BIG_ENDIAN)
                val attributes = be.getInt(1024 + 4)
                val isJournaled = (attributes and (1 shl 13)) != 0
                val fileCount = be.getInt(1024 + 32).toLong() and 0xFFFFFFFFL
                val folderCount = be.getInt(1024 + 36).toLong() and 0xFFFFFFFFL
                val blockSize = be.getInt(1024 + 40).takeIf { it in 512..65536 } ?: 4096
                // Extents Overflow File ForkData starts at VolumeHeader + 192 (1024 + 192 = 1216)
                val overflowExtents = mutableListOf<HfsPlusExtentDescriptor>()
                val ovfBase = 1024 + 192 + 16
                for (eIdx in 0 until 8) {
                    val pos = ovfBase + eIdx * 8
                    if (pos + 8 > partitionHeadBytes.size) break
                    val startBlk = be.getInt(pos).toLong() and 0xFFFFFFFFL
                    val blkCnt = be.getInt(pos + 4).toLong() and 0xFFFFFFFFL
                    if (blkCnt > 0L) overflowExtents.add(HfsPlusExtentDescriptor(startBlk, blkCnt))
                }
                // Catalog File ForkData starts at VolumeHeader + 272 (1024 + 272 = 1296)
                // ForkData: logicalSize(8), clumpSize(4), totalBlocks(4), extents[0..7] (8 * 8 = 64 bytes)
                val catalogExtents = mutableListOf<HfsPlusExtentDescriptor>()
                val extBase = 1024 + 272 + 16
                for (eIdx in 0 until 8) {
                    val pos = extBase + eIdx * 8
                    if (pos + 8 > partitionHeadBytes.size) break
                    val startBlk = be.getInt(pos).toLong() and 0xFFFFFFFFL
                    val blkCnt = be.getInt(pos + 4).toLong() and 0xFFFFFFFFL
                    if (blkCnt > 0L) catalogExtents.add(HfsPlusExtentDescriptor(startBlk, blkCnt))
                }
                val catalogStartBlock = catalogExtents.firstOrNull()?.startBlock
                val catalogBlockCount = catalogExtents.firstOrNull()?.blockCount
                return SuperblockProbeResult(
                    filesystem = if (hfsSig == "HX") FilesystemType.HFSX else FilesystemType.HFS_PLUS,
                    isJournaled = isJournaled,
                    isEncrypted = false,
                    blockSizeBytes = blockSize,
                    fileCountEstimate = fileCount + folderCount,
                    hfsCatalogStartBlock = catalogStartBlock,
                    hfsCatalogBlockCount = catalogBlockCount,
                    hfsCatalogExtents = catalogExtents,
                    hfsExtentsOverflowExtents = overflowExtents
                )
            }
        }

        // 3. exFAT ("EXFAT   " at offset 3)
        val oemId = String(partitionHeadBytes, 3, 8, Charsets.US_ASCII)
        if (oemId == "EXFAT   ") {
            val le = ByteBuffer.wrap(partitionHeadBytes).order(ByteOrder.LITTLE_ENDIAN)
            val bytesPerSectorShift = (partitionHeadBytes[108].toInt() and 0xFF).coerceIn(9, 12)
            val sectorsPerClusterShift = (partitionHeadBytes[109].toInt() and 0xFF).coerceIn(0, 25)
            val clusterSize = (1 shl bytesPerSectorShift) * (1 shl sectorsPerClusterShift.coerceAtMost(12))
            val serial = le.getInt(100)
            return SuperblockProbeResult(
                filesystem = FilesystemType.EXFAT,
                volumeUuid = "%08X".format(serial),
                blockSizeBytes = clusterSize
            )
        }

        // 4. NTFS ("NTFS    " at offset 3)
        if (oemId == "NTFS    ") {
            val le = ByteBuffer.wrap(partitionHeadBytes).order(ByteOrder.LITTLE_ENDIAN)
            val bytesPerSector = le.getShort(11).toInt() and 0xFFFF
            val sectorsPerCluster = partitionHeadBytes[13].toInt() and 0xFF
            return SuperblockProbeResult(
                filesystem = FilesystemType.NTFS,
                isJournaled = true,
                blockSizeBytes = (bytesPerSector * sectorsPerCluster).takeIf { it > 0 } ?: 4096
            )
        }

        // 5. FAT32 ("FAT32   " at offset 82)
        if (partitionHeadBytes.size >= 90 && String(partitionHeadBytes, 82, 8, Charsets.US_ASCII) == "FAT32   ") {
            val label = String(partitionHeadBytes, 71, 11, Charsets.US_ASCII).trim()
            return SuperblockProbeResult(
                filesystem = FilesystemType.FAT32,
                volumeLabel = label.takeIf { it.isNotBlank() && it != "NO NAME" }
            )
        }

        // 6. EXT4 Superblock (magic 0xEF53 at byte offset 1024 + 56 = 1080)
        if (partitionHeadBytes.size >= 1088) {
            val le = ByteBuffer.wrap(partitionHeadBytes).order(ByteOrder.LITTLE_ENDIAN)
            val extMagic = le.getShort(1080).toInt() and 0xFFFF
            if (extMagic == 0xEF53) {
                return SuperblockProbeResult(
                    filesystem = FilesystemType.EXT4,
                    isJournaled = true,
                    blockSizeBytes = 4096
                )
            }
        }

        return SuperblockProbeResult(FilesystemType.UNKNOWN)
    }

    /**
     * Parses HFS+ Catalog B-Tree leaf nodes (read-only) to extract real files and folders for a parent CNID.
     * Standard HFS+ root folder CNID is 2.
     */
    fun parseHfsPlusCatalogNodes(
        catalogBytes: ByteArray,
        targetParentCnid: Int = 2
    ): List<HfsPlusCatalogEntry> {
        if (catalogBytes.size < 1024) return emptyList()
        val be = ByteBuffer.wrap(catalogBytes).order(ByteOrder.BIG_ENDIAN)
        // B-Tree Header Node (Node 0): BTNodeDescriptor(14 bytes) + BTHeaderRec
        val headerNodeKind = catalogBytes[8].toInt() and 0xFF
        if (headerNodeKind != 1) return emptyList() // 1 == kBTHeaderNode

        val nodeSize = be.getShort(14 + 18).toInt() and 0xFFFF
        if (nodeSize < 512 || nodeSize > 32768) return emptyList()

        val entries = mutableListOf<HfsPlusCatalogEntry>()
        val totalNodesInBuffer = catalogBytes.size / nodeSize

        // Read firstLeafNode from BTHeaderRec (offset 14 + 10 = 24) to follow leaf fLink chain when available,
        // and also scan all leaf nodes (0xFF) in the buffer so non-contiguous leaf placements are never missed.
        for (nodeIndex in 1 until totalNodesInBuffer) {
            val nodeBase = nodeIndex * nodeSize
            val kind = catalogBytes[nodeBase + 8].toInt() and 0xFF
            if (kind != 0xFF) continue // 0xFF == kBTLeafNode

            val numRecords = be.getShort(nodeBase + 10).toInt() and 0xFFFF
            for (recIdx in 0 until numRecords) {
                val offsetSlot = nodeBase + nodeSize - ((recIdx + 1) * 2)
                if (offsetSlot < nodeBase + 14 || offsetSlot + 2 > catalogBytes.size) continue
                val recRelOffset = be.getShort(offsetSlot).toInt() and 0xFFFF
                val recPos = nodeBase + recRelOffset
                if (recPos + 10 >= nodeBase + nodeSize) continue

                val keyLength = be.getShort(recPos).toInt() and 0xFFFF
                if (keyLength < 6 || recPos + 2 + keyLength + 4 > nodeBase + nodeSize) continue

                val parentCnid = be.getInt(recPos + 2)
                if (parentCnid != targetParentCnid) continue

                val nameCharCount = be.getShort(recPos + 6).toInt() and 0xFFFF
                if (nameCharCount == 0 || recPos + 8 + nameCharCount * 2 > nodeBase + nodeSize) continue

                val nameChars = CharArray(nameCharCount)
                for (c in 0 until nameCharCount) {
                    nameChars[c] = be.getShort(recPos + 8 + c * 2).toInt().toChar()
                }
                val name = String(nameChars)
                if (name.startsWith("\u0000")) continue // Hide HFS+ internal metadata nodes

                // Data record immediately follows key (2-byte aligned per HFS+ TN1150 spec)
                val rawDataPos = recPos + 2 + keyLength
                val dataPos = if (rawDataPos % 2 != 0) rawDataPos + 1 else rawDataPos
                if (dataPos + 88 > nodeBase + nodeSize) continue
                val recordType = be.getShort(dataPos).toInt() and 0xFFFF
                when (recordType) {
                    0x0001 -> { // kHFSPlusFolderRecord
                        val cnid = be.getInt(dataPos + 8)
                        entries.add(
                            HfsPlusCatalogEntry(
                                cnid = cnid,
                                parentCnid = parentCnid,
                                name = name,
                                isDirectory = true,
                                logicalSizeBytes = 0L,
                                firstExtentStartBlock = 0L,
                                firstExtentBlockCount = 0L,
                                extents = emptyList()
                            )
                        )
                    }
                    0x0002 -> { // kHFSPlusFileRecord
                        val cnid = be.getInt(dataPos + 8)
                        // Data fork starts at offset 88 inside HFSPlusCatalogFile (80 bytes total: 16 header + 8*8 extents)
                        val forkPos = dataPos + 88
                        if (forkPos + 24 <= nodeBase + nodeSize) {
                            val logicalSize = be.getLong(forkPos).coerceAtLeast(0L)
                            val parsedExtents = mutableListOf<HfsPlusExtentDescriptor>()
                            val maxExtentBytes = minOf(8, (nodeBase + nodeSize - (forkPos + 16)) / 8)
                            for (extIdx in 0 until maxExtentBytes) {
                                val extOffset = forkPos + 16 + (extIdx * 8)
                                val startBlk = be.getInt(extOffset).toLong() and 0xFFFFFFFFL
                                val blkCount = be.getInt(extOffset + 4).toLong() and 0xFFFFFFFFL
                                if (blkCount > 0L) {
                                    parsedExtents.add(HfsPlusExtentDescriptor(startBlk, blkCount))
                                }
                            }
                            val firstStart = parsedExtents.firstOrNull()?.startBlock ?: 0L
                            val firstCount = parsedExtents.firstOrNull()?.blockCount ?: 0L
                            entries.add(
                                HfsPlusCatalogEntry(
                                    cnid = cnid,
                                    parentCnid = parentCnid,
                                    name = name,
                                    isDirectory = false,
                                    logicalSizeBytes = logicalSize,
                                    firstExtentStartBlock = firstStart,
                                    firstExtentBlockCount = firstCount,
                                    extents = parsedExtents
                                )
                            )
                        }
                    }
                }
            }
        }
        return entries.sortedWith(compareByDescending<HfsPlusCatalogEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    /**
     * Parses Node 0 (BTHeaderRec) of an HFS+ Catalog B-Tree for O(log N) on-demand traversal.
     */
    fun parseHfsBTreeHeader(node0Bytes: ByteArray): HfsBTreeHeader? {
        if (node0Bytes.size < 64) return null
        val kind = node0Bytes[8].toInt() and 0xFF
        if (kind != 1) return null // 1 == kBTHeaderNode
        val be = ByteBuffer.wrap(node0Bytes).order(ByteOrder.BIG_ENDIAN)
        val treeDepth = be.getShort(14).toInt() and 0xFFFF
        val rootNode = be.getInt(14 + 2)
        val firstLeaf = be.getInt(14 + 10)
        val lastLeaf = be.getInt(14 + 14)
        val nodeSize = be.getShort(14 + 18).toInt() and 0xFFFF
        val totalNodes = be.getInt(14 + 22)
        if (nodeSize < 512 || nodeSize > 32768 || rootNode < 0) return null
        return HfsBTreeHeader(
            treeDepth = treeDepth,
            rootNode = rootNode,
            firstLeafNode = firstLeaf,
            lastLeafNode = lastLeaf,
            nodeSize = nodeSize,
            totalNodes = totalNodes
        )
    }

    /**
     * Given a single HFS+ Catalog B-Tree Index Node (kind == 0), finds the child node index
     * that can contain keys starting at `targetParentCnid`.
     */
    fun findHfsIndexChildNode(nodeBytes: ByteArray, nodeSize: Int, targetParentCnid: Int): Int? {
        if (nodeBytes.size < nodeSize) return null
        val kind = nodeBytes[8].toInt() and 0xFF
        if (kind != 0) return null // 0 == kBTIndexNode
        val be = ByteBuffer.wrap(nodeBytes).order(ByteOrder.BIG_ENDIAN)
        val numRecords = be.getShort(10).toInt() and 0xFFFF
        var chosenChild: Int? = null
        for (recIdx in 0 until numRecords) {
            val offsetSlot = nodeSize - ((recIdx + 1) * 2)
            if (offsetSlot < 14 || offsetSlot + 2 > nodeSize) continue
            val recPos = be.getShort(offsetSlot).toInt() and 0xFFFF
            if (recPos + 10 > nodeSize) continue
            val keyLength = be.getShort(recPos).toInt() and 0xFFFF
            val keyParentCnid = be.getInt(recPos + 2)
            val keyNameLen = if (keyLength >= 6 && recPos + 8 <= nodeSize) be.getShort(recPos + 6).toInt() and 0xFFFF else 0
            val rawChildPos = recPos + 2 + keyLength
            val childPos = if (rawChildPos % 2 != 0) rawChildPos + 1 else rawChildPos
            if (childPos + 4 > nodeSize) continue
            val childNodeNum = be.getInt(childPos)
            if (keyParentCnid < targetParentCnid) {
                chosenChild = childNodeNum
            } else if (keyParentCnid == targetParentCnid) {
                // If keyNameLen == 0, this is the absolute minimum key for targetParentCnid, so jump straight to childNodeNum.
                // Otherwise keep the previous child (if any) so earlier names for targetParentCnid in that leaf are never missed.
                if (keyNameLen == 0 || chosenChild == null) {
                    chosenChild = childNodeNum
                }
                break
            } else {
                break
            }
        }
        return chosenChild
    }

    /**
     * Parses a single HFS+ Catalog B-Tree Leaf Node (kind == 0xFF) and returns:
     * - Matching entries for `targetParentCnid`
     * - `fLink` (next leaf node number, 0 if end of chain)
     * - `passedTarget` (true once a key has parentCnid > targetParentCnid, so leaf walk can stop immediately)
     */
    fun parseSingleHfsLeafNode(
        nodeBytes: ByteArray,
        nodeSize: Int,
        targetParentCnid: Int
    ): Triple<List<HfsPlusCatalogEntry>, Int, Boolean> {
        if (nodeBytes.size < nodeSize) return Triple(emptyList(), 0, true)
        val kind = nodeBytes[8].toInt() and 0xFF
        if (kind != 0xFF) return Triple(emptyList(), 0, true)
        val be = ByteBuffer.wrap(nodeBytes).order(ByteOrder.BIG_ENDIAN)
        val fLink = be.getInt(0)
        val numRecords = be.getShort(10).toInt() and 0xFFFF
        val entries = mutableListOf<HfsPlusCatalogEntry>()
        var passedTarget = false

        for (recIdx in 0 until numRecords) {
            val offsetSlot = nodeSize - ((recIdx + 1) * 2)
            if (offsetSlot < 14 || offsetSlot + 2 > nodeSize) continue
            val recPos = be.getShort(offsetSlot).toInt() and 0xFFFF
            if (recPos + 10 >= nodeSize) continue
            val keyLength = be.getShort(recPos).toInt() and 0xFFFF
            if (keyLength < 6 || recPos + 2 + keyLength + 4 > nodeSize) continue
            val parentCnid = be.getInt(recPos + 2)
            if (parentCnid > targetParentCnid) {
                passedTarget = true
                break
            }
            if (parentCnid != targetParentCnid) continue

            val nameCharCount = be.getShort(recPos + 6).toInt() and 0xFFFF
            if (nameCharCount == 0 || recPos + 8 + nameCharCount * 2 > nodeSize) continue
            val nameChars = CharArray(nameCharCount)
            for (c in 0 until nameCharCount) {
                nameChars[c] = be.getShort(recPos + 8 + c * 2).toInt().toChar()
            }
            val name = String(nameChars)
            if (name.startsWith("\u0000")) continue

            val rawDataPos = recPos + 2 + keyLength
            val dataPos = if (rawDataPos % 2 != 0) rawDataPos + 1 else rawDataPos
            if (dataPos + 88 > nodeSize) continue
            val recordType = be.getShort(dataPos).toInt() and 0xFFFF
            when (recordType) {
                0x0001 -> {
                    val cnid = be.getInt(dataPos + 8)
                    val modMillis = hfsTimestampToUnixMillis(be.getInt(dataPos + 16))
                    entries.add(
                        HfsPlusCatalogEntry(
                            cnid = cnid,
                            parentCnid = parentCnid,
                            name = name,
                            isDirectory = true,
                            logicalSizeBytes = 0L,
                            firstExtentStartBlock = 0L,
                            firstExtentBlockCount = 0L,
                            extents = emptyList(),
                            modifiedMillis = modMillis
                        )
                    )
                }
                0x0002 -> {
                    val cnid = be.getInt(dataPos + 8)
                    val modMillis = hfsTimestampToUnixMillis(be.getInt(dataPos + 16))
                    val forkPos = dataPos + 88
                    if (forkPos + 24 <= nodeSize) {
                        val logicalSize = be.getLong(forkPos).coerceAtLeast(0L)
                        val parsedExtents = mutableListOf<HfsPlusExtentDescriptor>()
                        val maxExtentCount = minOf(8, (nodeSize - (forkPos + 16)) / 8)
                        for (extIdx in 0 until maxExtentCount) {
                            val extOffset = forkPos + 16 + (extIdx * 8)
                            val startBlk = be.getInt(extOffset).toLong() and 0xFFFFFFFFL
                            val blkCount = be.getInt(extOffset + 4).toLong() and 0xFFFFFFFFL
                            if (blkCount > 0L) parsedExtents.add(HfsPlusExtentDescriptor(startBlk, blkCount))
                        }
                        entries.add(
                            HfsPlusCatalogEntry(
                                cnid = cnid,
                                parentCnid = parentCnid,
                                name = name,
                                isDirectory = false,
                                logicalSizeBytes = logicalSize,
                                firstExtentStartBlock = parsedExtents.firstOrNull()?.startBlock ?: 0L,
                                firstExtentBlockCount = parsedExtents.firstOrNull()?.blockCount ?: 0L,
                                extents = parsedExtents,
                                modifiedMillis = modMillis
                            )
                        )
                    }
                }
            }
        }
        return Triple(entries, fLink, passedTarget)
    }

    /**
     * Finds the child node in an HFS+ Extents Overflow B-Tree Index Node (kind == 0)
     * for `(forkType = 0x00 Data Fork, fileID = targetCnid, startBlock = targetStartBlock)`.
     * HFSPlusExtentKey layout (12 bytes): keyLength(2)=10, forkType(1), pad(1), fileID(4), startBlock(4).
     */
    fun findHfsExtentIndexChildNode(
        nodeBytes: ByteArray,
        nodeSize: Int,
        targetCnid: Int,
        targetStartBlock: Long,
        targetForkType: Int = 0
    ): Int? {
        if (nodeBytes.size < nodeSize) return null
        if ((nodeBytes[8].toInt() and 0xFF) != 0) return null
        val be = ByteBuffer.wrap(nodeBytes).order(ByteOrder.BIG_ENDIAN)
        val numRecords = be.getShort(10).toInt() and 0xFFFF
        var chosenChild: Int? = null
        val targetCnidU = targetCnid.toLong() and 0xFFFFFFFFL

        for (recIdx in 0 until numRecords) {
            val offsetSlot = nodeSize - ((recIdx + 1) * 2)
            if (offsetSlot < 14 || offsetSlot + 2 > nodeSize) continue
            val recPos = be.getShort(offsetSlot).toInt() and 0xFFFF
            if (recPos + 16 > nodeSize) continue
            val keyLength = be.getShort(recPos).toInt() and 0xFFFF
            if (keyLength < 10) continue
            val forkType = nodeBytes[recPos + 2].toInt() and 0xFF
            val fileIdU = be.getInt(recPos + 4).toLong() and 0xFFFFFFFFL
            val startBlkU = be.getInt(recPos + 8).toLong() and 0xFFFFFFFFL
            val rawChildPos = recPos + 2 + keyLength
            val childPos = if (rawChildPos % 2 != 0) rawChildPos + 1 else rawChildPos
            if (childPos + 4 > nodeSize) continue
            val childNodeNum = be.getInt(childPos)

            val cmp = compareHfsExtentKey(forkType, fileIdU, startBlkU, targetForkType, targetCnidU, targetStartBlock)
            if (cmp <= 0) {
                chosenChild = childNodeNum
            } else {
                break
            }
        }
        return chosenChild
    }

    /**
     * Parses a single HFS+ Extents Overflow B-Tree Leaf Node (kind == 0xFF) to extract
     * `(startBlockOffset -> List<HfsPlusExtentDescriptor>)` records for `targetCnid` (Data Fork).
     */
    fun parseSingleHfsExtentLeafNode(
        nodeBytes: ByteArray,
        nodeSize: Int,
        targetCnid: Int,
        targetForkType: Int = 0
    ): Triple<List<Pair<Long, List<HfsPlusExtentDescriptor>>>, Int, Boolean> {
        if (nodeBytes.size < nodeSize) return Triple(emptyList(), 0, true)
        if ((nodeBytes[8].toInt() and 0xFF) != 0xFF) return Triple(emptyList(), 0, true)
        val be = ByteBuffer.wrap(nodeBytes).order(ByteOrder.BIG_ENDIAN)
        val fLink = be.getInt(0)
        val numRecords = be.getShort(10).toInt() and 0xFFFF
        val results = mutableListOf<Pair<Long, List<HfsPlusExtentDescriptor>>>()
        var passedTarget = false
        val targetCnidU = targetCnid.toLong() and 0xFFFFFFFFL

        for (recIdx in 0 until numRecords) {
            val offsetSlot = nodeSize - ((recIdx + 1) * 2)
            if (offsetSlot < 14 || offsetSlot + 2 > nodeSize) continue
            val recPos = be.getShort(offsetSlot).toInt() and 0xFFFF
            if (recPos + 12 > nodeSize) continue
            val keyLength = be.getShort(recPos).toInt() and 0xFFFF
            if (keyLength < 10) continue
            val forkType = nodeBytes[recPos + 2].toInt() and 0xFF
            val fileIdU = be.getInt(recPos + 4).toLong() and 0xFFFFFFFFL
            val startBlkU = be.getInt(recPos + 8).toLong() and 0xFFFFFFFFL

            if (fileIdU > targetCnidU || (fileIdU == targetCnidU && forkType > targetForkType)) {
                passedTarget = true
                break
            }
            if (fileIdU != targetCnidU || forkType != targetForkType) continue

            val rawDataPos = recPos + 2 + keyLength
            val dataPos = if (rawDataPos % 2 != 0) rawDataPos + 1 else rawDataPos
            if (dataPos + 64 > nodeSize) continue
            val recordExtents = mutableListOf<HfsPlusExtentDescriptor>()
            for (e in 0 until 8) {
                val p = dataPos + e * 8
                val s = be.getInt(p).toLong() and 0xFFFFFFFFL
                val c = be.getInt(p + 4).toLong() and 0xFFFFFFFFL
                if (c > 0L) recordExtents.add(HfsPlusExtentDescriptor(s, c))
            }
            if (recordExtents.isNotEmpty()) {
                results.add(startBlkU to recordExtents)
            }
        }
        return Triple(results, fLink, passedTarget)
    }

    /**
     * Per Apple TN1150 / XNU (`hfs_extents.c`): HFSPlusExtentKey is sorted by
     * `fileID` FIRST, then `forkType`, then `startBlock` (even though `forkType`
     * precedes `fileID` in the on-disk struct layout).
     */
    private fun compareHfsExtentKey(
        f1: Int, id1: Long, blk1: Long,
        f2: Int, id2: Long, blk2: Long
    ): Int {
        if (id1 != id2) return id1.compareTo(id2)
        if (f1 != f2) return f1.compareTo(f2)
        return blk1.compareTo(blk2)
    }

    private fun hfsTimestampToUnixMillis(hfsSecondsRaw: Int): Long {
        val hfsSec = hfsSecondsRaw.toLong() and 0xFFFFFFFFL
        if (hfsSec <= 2_082_844_800L) return 0L
        return (hfsSec - 2_082_844_800L) * 1000L
    }

    private fun readMixedEndianGuid(bytes: ByteArray, offset: Int): String {
        val le = ByteBuffer.wrap(bytes, offset, 16).order(ByteOrder.LITTLE_ENDIAN)
        val p1 = le.getInt(0)
        val p2 = le.getShort(4).toInt() and 0xFFFF
        val p3 = le.getShort(6).toInt() and 0xFFFF
        val p4 = ((bytes[offset + 8].toInt() and 0xFF) shl 8) or (bytes[offset + 9].toInt() and 0xFF)
        val sb = StringBuilder("%08X-%04X-%04X-%04X-".format(p1, p2, p3, p4))
        for (k in 10..15) {
            sb.append("%02X".format(bytes[offset + k].toInt() and 0xFF))
        }
        return sb.toString()
    }

    private fun readBigEndianUuid(bytes: ByteArray, offset: Int): String {
        val hex = (0 until 16).joinToString("") { "%02X".format(bytes[offset + it].toInt() and 0xFF) }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20, 32)}"
    }

    private fun readUtf16LeNullTerminated(bytes: ByteArray, offset: Int, maxBytes: Int): String {
        val sb = StringBuilder()
        var i = 0
        while (i + 1 < maxBytes && offset + i + 1 < bytes.size) {
            val lo = bytes[offset + i].toInt() and 0xFF
            val hi = bytes[offset + i + 1].toInt() and 0xFF
            val ch = (hi shl 8) or lo
            if (ch == 0) break
            sb.append(ch.toChar())
            i += 2
        }
        return sb.toString().trim()
    }

    private fun guessFilesystemFromGuid(guid: String): FilesystemType = when (guid) {
        GUID_APPLE_APFS -> FilesystemType.APFS
        GUID_APPLE_HFS_PLUS -> FilesystemType.HFS_PLUS
        GUID_MICROSOFT_BASIC_DATA -> FilesystemType.EXFAT
        GUID_EFI_SYSTEM -> FilesystemType.FAT32
        GUID_LINUX_FS -> FilesystemType.EXT4
        else -> FilesystemType.UNKNOWN
    }

    private fun defaultPartitionNameForGuid(guid: String, index: Int): String = when (guid) {
        GUID_APPLE_APFS -> "Apple APFS Container"
        GUID_APPLE_HFS_PLUS -> "Mac OS Extended Volume"
        GUID_MICROSOFT_BASIC_DATA -> "Data Partition $index"
        GUID_EFI_SYSTEM -> "EFI System Partition"
        GUID_LINUX_FS -> "Linux Partition $index"
        else -> "Partition $index"
    }
}
