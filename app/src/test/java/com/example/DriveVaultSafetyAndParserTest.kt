package com.example

import com.example.data.usb.FilesystemSignatureParser
import com.example.domain.model.ActiveTransferState
import com.example.domain.model.ConflictPolicy
import com.example.domain.model.DisconnectSeverity
import com.example.domain.model.DriveVolume
import com.example.domain.model.FilesystemType
import com.example.domain.model.PreFlightResult
import com.example.domain.model.StorageError
import com.example.domain.model.TransferDirection
import com.example.domain.model.TransferPhase
import com.example.domain.model.VolumeEngine
import com.example.domain.safety.SafetySentinel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DriveVaultSafetyAndParserTest {

    @Test
    fun `detects APFS container superblock strictly read-only`() {
        val sector = ByteArray(2048)
        System.arraycopy("NXSB".toByteArray(Charsets.US_ASCII), 0, sector, 32, 4)
        ByteBuffer.wrap(sector).order(ByteOrder.LITTLE_ENDIAN).putInt(36, 4096)
        ByteBuffer.wrap(sector).order(ByteOrder.LITTLE_ENDIAN).putLong(48, 0x04L) // NX_FEATURE_CRYPTO_SW at nx_features (0x30)

        val probe = FilesystemSignatureParser.inspectPartitionSuperblock(sector)
        assertEquals(FilesystemType.APFS, probe.filesystem)
        assertFalse(probe.filesystem.supportsSafeWriteOnAndroid)
        assertEquals(4096, probe.blockSizeBytes)
        assertTrue(probe.isEncrypted)
    }

    @Test
    fun `detects Journaled HFS+ volume header with counts`() {
        val sector = ByteArray(2048)
        System.arraycopy("H+".toByteArray(Charsets.US_ASCII), 0, sector, 1024, 2)
        val be = ByteBuffer.wrap(sector).order(ByteOrder.BIG_ENDIAN)
        be.putInt(1024 + 4, 1 shl 13) // kHFSVolumeJournaledBit
        be.putInt(1024 + 32, 120) // files
        be.putInt(1024 + 36, 14) // folders
        be.putInt(1024 + 40, 4096) // blockSize

        val probe = FilesystemSignatureParser.inspectPartitionSuperblock(sector)
        assertEquals(FilesystemType.HFS_PLUS, probe.filesystem)
        assertTrue(probe.isJournaled)
        assertEquals(134L, probe.fileCountEstimate)
        assertEquals(4096, probe.blockSizeBytes)
        assertFalse(probe.filesystem.supportsSafeWriteOnAndroid)
    }

    @Test
    fun `detects exFAT and NTFS boot sectors accurately`() {
        val exfat = ByteArray(1024)
        System.arraycopy("EXFAT   ".toByteArray(Charsets.US_ASCII), 0, exfat, 3, 8)
        exfat[108] = 9 // 512 bytes/sector
        exfat[109] = 6 // 64 sectors/cluster = 32 KB
        val exfatProbe = FilesystemSignatureParser.inspectPartitionSuperblock(exfat)
        assertEquals(FilesystemType.EXFAT, exfatProbe.filesystem)
        assertTrue(exfatProbe.filesystem.supportsSafeWriteOnAndroid)
        assertEquals(32768, exfatProbe.blockSizeBytes)

        val ntfs = ByteArray(1024)
        System.arraycopy("NTFS    ".toByteArray(Charsets.US_ASCII), 0, ntfs, 3, 8)
        val ntfsProbe = FilesystemSignatureParser.inspectPartitionSuperblock(ntfs)
        assertEquals(FilesystemType.NTFS, ntfsProbe.filesystem)
        assertFalse(ntfsProbe.filesystem.supportsSafeWriteOnAndroid)
    }

    @Test
    fun `hot-unplug sentinel classifies all 3 disconnect severity tiers accurately`() {
        // Tier 1: Safe Clean Eject
        val safeReport = SafetySentinel.evaluateDisconnect(
            driveName = "SanDisk Extreme Pro",
            wasSafelyEjected = true,
            wasWritableSession = true,
            activeTransfer = null
        )
        assertEquals(DisconnectSeverity.SAFE_CLEAN, safeReport.severity)

        // Tier 2: Improper Unplug while writable & idle
        val cautionReport = SafetySentinel.evaluateDisconnect(
            driveName = "SanDisk Extreme Pro",
            wasSafelyEjected = false,
            wasWritableSession = true,
            activeTransfer = null
        )
        assertEquals(DisconnectSeverity.IMPROPER_CAUTION, cautionReport.severity)

        // Tier 3: Critical Mid-Transfer Unplug
        val active = ActiveTransferState(
            jobId = 42L,
            fileName = "DJI_4K_Clip.mov",
            tempFileName = ".DJI_4K_Clip.mov.12345.ssdvault.tmp",
            volumeId = "content://vol",
            volumeName = "AndroidShare",
            direction = TransferDirection.UPLOAD_TO_SSD,
            phase = TransferPhase.STREAMING,
            bytesTransferred = 20_000_000L,
            totalBytes = 100_000_000L,
            speedBytesPerSec = 45_000_000L,
            currentFileIndex = 2,
            totalFilesInBatch = 4,
            verifiedFilesInBatch = listOf("IMG_001.HEIC"),
            remainingQueuedFiles = listOf("Notes.pdf", "Backup.zip")
        )
        val criticalReport = SafetySentinel.evaluateDisconnect(
            driveName = "AndroidShare",
            wasSafelyEjected = false,
            wasWritableSession = true,
            activeTransfer = active
        )
        assertEquals(DisconnectSeverity.CRITICAL_MID_TRANSFER, criticalReport.severity)
        assertEquals("DJI_4K_Clip.mov", criticalReport.interruptedFile)
        assertEquals(".DJI_4K_Clip.mov.12345.ssdvault.tmp", criticalReport.orphanTempArtifact)
        assertEquals(listOf("IMG_001.HEIC"), criticalReport.verifiedSafeFiles)
        assertEquals(3, criticalReport.autoRequeuedCount)
    }

    @Test
    fun `pre-flight blocks APFS writes, FAT32 over 4GB, low headroom, and flags low battery`() {
        val apfsVol = DriveVolume(
            id = "apfs1",
            displayName = "Mac SSD",
            treeUriString = "usb://1",
            engine = VolumeEngine.USB_RAW_READ_ONLY,
            filesystem = FilesystemType.APFS,
            isWritable = false,
            totalBytes = 500_000_000_000L,
            freeBytes = 100_000_000_000L
        )
        val apfsRes = SafetySentinel.validateUploadPreFlight(apfsVol, false, "photo.jpg", 1024L)
        assertTrue(apfsRes is PreFlightResult.Blocked && apfsRes.error is StorageError.ReadOnlyFilesystem)

        val fat32Vol = DriveVolume(
            id = "fat1",
            displayName = "FAT32 Drive",
            treeUriString = "content://fat",
            engine = VolumeEngine.SAF,
            filesystem = FilesystemType.FAT32,
            isWritable = true,
            totalBytes = 64_000_000_000L,
            freeBytes = 32_000_000_000L
        )
        val fatRes = SafetySentinel.validateUploadPreFlight(fat32Vol, false, "movie.mov", 5_000_000_000L)
        assertTrue(fatRes is PreFlightResult.Blocked && fatRes.error is StorageError.FileTooLargeForFat32)

        val almostFullExfat = fat32Vol.copy(filesystem = FilesystemType.EXFAT, freeBytes = 40L * 1024 * 1024)
        val fullRes = SafetySentinel.validateUploadPreFlight(almostFullExfat, false, "doc.pdf", 5L * 1024 * 1024)
        assertTrue(fullRes is PreFlightResult.Blocked && fullRes.error is StorageError.InsufficientSpace)

        val healthyExfat = fat32Vol.copy(filesystem = FilesystemType.EXFAT)
        val lowBatRes = SafetySentinel.validateUploadPreFlight(healthyExfat, false, "doc.pdf", 5L * 1024 * 1024, batteryPercent = 10)
        assertTrue(lowBatRes is PreFlightResult.AdvisoryWarning && lowBatRes.error is StorageError.LowBatteryWarning)

        val okRes = SafetySentinel.validateUploadPreFlight(healthyExfat, false, "doc.pdf", 5L * 1024 * 1024, batteryPercent = 80)
        assertEquals(PreFlightResult.Approved, okRes)
    }

    @Test
    fun `conflict resolution never overwrites when Auto-Rename or Skip is selected`() {
        val existing = setOf("Report.pdf", "Report (1).pdf")
        assertEquals(
            "Report (2).pdf",
            SafetySentinel.resolveConflictName("Report.pdf", existing, ConflictPolicy.AUTO_RENAME)
        )
        assertNull(
            SafetySentinel.resolveConflictName("Report.pdf", existing, ConflictPolicy.SKIP_EXISTING)
        )
        assertEquals(
            "Report.pdf",
            SafetySentinel.resolveConflictName("Report.pdf", existing, ConflictPolicy.VERIFY_REPLACE)
        )
    }

    @Test
    fun `parses HFS+ catalog leaf records with 2-byte alignment and multiple extents`() {
        val nodeSize = 512
        val catalogBytes = ByteArray(nodeSize * 2)
        val be = ByteBuffer.wrap(catalogBytes).order(ByteOrder.BIG_ENDIAN)

        // Node 0: Header Node (kind = 1 at offset 8, nodeSize = 512 at offset 14 + 18 = 32)
        catalogBytes[8] = 1
        be.putShort(32, nodeSize.toShort())

        // Node 1: Leaf Node (kind = 0xFF at offset 512 + 8 = 520, numRecords = 1 at offset 512 + 10 = 522)
        val nodeBase = 512
        catalogBytes[nodeBase + 8] = 0xFF.toByte()
        be.putShort(nodeBase + 10, 1)

        // Record 0 starts at offset 14 inside Node 1
        val recRelOffset = 14
        be.putShort(nodeBase + nodeSize - 2, recRelOffset.toShort())
        val recPos = nodeBase + recRelOffset

        // Key: parentCnid (4) + nameCharCount (2) + 4 chars ("Test", 8 bytes) = 14 bytes
        val keyLength = 14
        be.putShort(recPos, keyLength.toShort())
        be.putInt(recPos + 2, 2) // parentCnid = 2 (Root)
        be.putShort(recPos + 6, 4) // 4 chars
        "Test".forEachIndexed { i, ch ->
            be.putShort(recPos + 8 + i * 2, ch.code.toShort())
        }

        // Data record at recPos + 2 + 14 = recPos + 16 (already even)
        val dataPos = recPos + 16
        be.putShort(dataPos, 0x0002) // kHFSPlusFileRecord
        be.putInt(dataPos + 8, 99) // CNID = 99
        val forkPos = dataPos + 88
        be.putLong(forkPos, 10_485_760L) // 10 MB
        // Extent 0: startBlock = 500, blockCount = 1280
        be.putInt(forkPos + 16, 500)
        be.putInt(forkPos + 20, 1280)
        // Extent 1: startBlock = 2000, blockCount = 1280
        be.putInt(forkPos + 24, 2000)
        be.putInt(forkPos + 28, 1280)

        val entries = FilesystemSignatureParser.parseHfsPlusCatalogNodes(catalogBytes, targetParentCnid = 2)
        assertEquals(1, entries.size)
        val fileEntry = entries.first()
        assertEquals("Test", fileEntry.name)
        assertEquals(99, fileEntry.cnid)
        assertEquals(10_485_760L, fileEntry.logicalSizeBytes)
        assertEquals(2, fileEntry.extents.size)
        assertEquals(500L, fileEntry.extents[0].startBlock)
        assertEquals(2000L, fileEntry.extents[1].startBlock)
    }

    @Test
    fun `apfs read-only engine discovers volume, lists folder hierarchy, and streams verified file bytes`() {
        val bs = 4096
        val blocks = HashMap<Long, ByteArray>()
        fun blk(num: Long): ByteBuffer {
            val arr = blocks.getOrPut(num) { ByteArray(bs) }
            return ByteBuffer.wrap(arr).order(ByteOrder.LITTLE_ENDIAN)
        }

        // Block 0: NXSB Container Superblock
        blk(0L).apply {
            putLong(16, 10L) // o_xid
            putInt(32, 0x4253584E) // "NXSB"
            putInt(36, bs)
            putLong(40, 100L) // blockCount
            putLong(160, 1L) // nx_omap_oid -> block 1
            putInt(180, 1) // nx_max_file_systems = 1
            putLong(184, 1001L) // nx_fs_oid[0] = 1001
        }

        // Block 1: Container OMAP physical object -> tree at block 2
        blk(1L).putLong(48, 2L)

        // Block 2: Container OMAP B-Tree root leaf (FIXED_KV_SIZE): maps OID 1001 -> physical block 3
        blk(2L).apply {
            putShort(32, 0x0007) // BTNODE_ROOT | BTNODE_LEAF | BTNODE_FIXED_KV_SIZE
            putInt(36, 1) // 1 key
            putShort(40, 0) // toc off
            putShort(42, 4) // toc len (1 * 4B kvoff_t)
            putShort(44, 0) // free space off
            putShort(46, 0)
            // keyAreaStart = 56 + 4 = 60; valAreaEnd = 4096 - 40 = 4056
            // kvoff_t[0]: k=0, v=16
            putShort(56, 0)
            putShort(58, 16)
            // Key at 60: ok_oid=1001, ok_xid=10
            putLong(60, 1001L)
            putLong(68, 10L)
            // Val at 4056 - 16 = 4040: ov_flags=0, ov_size=4096, ov_paddr=3
            putInt(4040, 0)
            putInt(4044, bs)
            putLong(4048, 3L)
        }

        // Block 3: APSB Volume Superblock ("MacSSD", unencrypted, volOmapOid=4, rootTreeOid=2001)
        blk(3L).apply {
            putInt(32, 0x42535041) // "APSB"
            putLong(264, 1L) // APFS_FS_UNENCRYPTED at offset 0x108 (apfs_fs_flags)
            putLong(128, 4L) // apfs_omap_oid -> block 4
            putLong(136, 2001L) // apfs_root_tree_oid = 2001
            putLong(184, 1L) // fileCount
            putLong(192, 1L) // dirCount
            val volName = "MacSSD".toByteArray(Charsets.UTF_8)
            System.arraycopy(volName, 0, blocks[3L]!!, 704, volName.size)
        }

        // Block 4: Volume OMAP physical object -> tree at block 5
        blk(4L).putLong(48, 5L)

        // Block 5: Volume OMAP B-Tree root leaf: maps OID 2001 -> physical block 6
        blk(5L).apply {
            putShort(32, 0x0007)
            putInt(36, 1)
            putShort(40, 0)
            putShort(42, 4)
            putShort(56, 0)
            putShort(58, 16)
            putLong(60, 2001L)
            putLong(68, 10L)
            putInt(4040, 0)
            putInt(4044, bs)
            putLong(4048, 6L)
        }

        // Block 7: File Data Block for "Notes.txt"
        val fileText = "Hello from Mac APFS SSD!"
        val fileBytes = fileText.toByteArray(Charsets.UTF_8)
        blk(7L)
        System.arraycopy(fileBytes, 0, blocks[7L]!!, 0, fileBytes.size)

        // Block 6: FS-Root B-Tree root leaf (variable KV: BTNODE_ROOT | BTNODE_LEAF = 0x0003)
        // Records (in sorted order by objId, objType):
        // 0: (objId=2, type=DIR_REC=9) "Projects" -> inode 10, DT_DIR (4)
        // 1: (objId=2, type=DIR_REC=9) "Notes.txt" -> inode 20, DT_REG (8)
        // 2: (objId=10, type=INODE=3) -> folder inode 10
        // 3: (objId=20, type=INODE=3) -> file inode 20 with privateId=200 & DSTREAM size = fileBytes.size
        // 4: (objId=200, type=FILE_EXTENT=8) -> logicalOff=0, length=4096, physBlock=7
        fun makeKey(objId: Long, objType: Int, extra: ByteArray = ByteArray(0)): ByteArray {
            val out = ByteArray(8 + extra.size)
            ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(0, (objType.toLong() shl 60) or objId)
            System.arraycopy(extra, 0, out, 8, extra.size)
            return out
        }

        fun makeDrecKey(parentId: Long, name: String): ByteArray {
            val nameBytes = (name + "\u0000").toByteArray(Charsets.UTF_8)
            val extra = ByteArray(4 + nameBytes.size)
            ByteBuffer.wrap(extra).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0, nameBytes.size) // lower 10 bits = length including NUL
            System.arraycopy(nameBytes, 0, extra, 4, nameBytes.size)
            return makeKey(parentId, 9, extra)
        }

        fun makeDrecVal(childId: Long, dType: Int): ByteArray {
            val v = ByteArray(18)
            ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN).apply {
                putLong(0, childId)
                putLong(8, 1_700_000_000_000_000_000L)
                putShort(16, dType.toShort())
            }
            return v
        }

        fun makeInodeVal(privateId: Long, isDir: Boolean, sizeBytes: Long?): ByteArray {
            if (sizeBytes == null) {
                val v = ByteArray(92)
                ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN).apply {
                    putLong(8, privateId)
                    putShort(80, (if (isDir) 0x41ED else 0x81A4).toShort())
                }
                return v
            }
            // 92-byte inode + xf_blob_t (4B: xf_num_exts=1, xf_used_data=40) + x_field_t (4B: type=8, flags=0, size=40) + dstream (40B)
            val v = ByteArray(92 + 4 + 4 + 40)
            ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN).apply {
                putLong(8, privateId)
                putShort(80, 0x81A4.toShort())
                putShort(92, 1) // xf_num_exts
                putShort(94, 40) // xf_used_data
                v[96] = 8 // INO_EXT_TYPE_DSTREAM
                v[97] = 0
                putShort(98, 40)
                // dstream starts at 92 + 4 + 4 = 100 (aligned to 8: 100 -> 104? Wait: let's check alignment in reader!)
                putLong(100, sizeBytes)
                putLong(108, 4096L)
            }
            return v
        }

        val records = listOf(
            makeDrecKey(2L, "Projects") to makeDrecVal(10L, 4),
            makeDrecKey(2L, "Notes.txt") to makeDrecVal(20L, 8),
            makeKey(10L, 3) to makeInodeVal(10L, isDir = true, sizeBytes = null),
            makeKey(20L, 3) to makeInodeVal(200L, isDir = false, sizeBytes = fileBytes.size.toLong()),
            makeKey(200L, 8, ByteArray(8)) to ByteArray(24).also { v ->
                ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN).apply {
                    putLong(0, 4096L) // len_and_flags
                    putLong(8, 7L) // phys_block_num = 7
                }
            }
        )

        val tocLen = records.size * 8 // kvloc_t = 8 bytes each
        val keyAreaStart = 56 + tocLen
        val valAreaEnd = bs - 40
        val fsBuf = blk(6L)
        fsBuf.putShort(32, 0x0003) // BTNODE_ROOT | BTNODE_LEAF
        fsBuf.putInt(36, records.size)
        fsBuf.putShort(40, 0)
        fsBuf.putShort(42, tocLen.toShort())

        var kCursor = 0
        var vBackCursor = 0
        records.forEachIndexed { i, (k, v) ->
            vBackCursor += v.size
            val tocPos = 56 + i * 8
            fsBuf.putShort(tocPos, kCursor.toShort())
            fsBuf.putShort(tocPos + 2, k.size.toShort())
            fsBuf.putShort(tocPos + 4, vBackCursor.toShort())
            fsBuf.putShort(tocPos + 6, v.size.toShort())
            System.arraycopy(k, 0, blocks[6L]!!, keyAreaStart + kCursor, k.size)
            System.arraycopy(v, 0, blocks[6L]!!, valAreaEnd - vBackCursor, v.size)
            kCursor += k.size
        }

        val reader = com.example.data.usb.ApfsReadOnlyReader(
            readContainerBlock = { num, _ -> blocks[num] }
        )

        val (detectedBs, volumes) = reader.discoverVolumes()
        assertEquals(4096, detectedBs)
        assertEquals(1, volumes.size)
        assertEquals("MacSSD", volumes.first().volumeName)
        assertFalse(volumes.first().isEncrypted)

        val entries = reader.listDirectory(volumes.first(), detectedBs)
        assertEquals(2, entries.size)
        assertEquals("Projects", entries[0].name)
        assertTrue(entries[0].isDirectory)
        assertEquals("Notes.txt", entries[1].name)
        assertFalse(entries[1].isDirectory)
        assertEquals(fileBytes.size.toLong(), entries[1].sizeBytes)
        assertEquals(200L, entries[1].privateId)

        val out = java.io.ByteArrayOutputStream()
        val hashRes = reader.streamFileReadOnly(
            volume = volumes.first(),
            blockSize = detectedBs,
            privateId = entries[1].privateId,
            fileSizeBytes = entries[1].sizeBytes,
            outputStream = out
        )
        assertTrue(hashRes.isSuccess)
        assertEquals(fileText, out.toByteArray().toString(Charsets.UTF_8))
        val expectedSha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(fileBytes)
            .joinToString("") { "%02x".format(it) }
        assertEquals(expectedSha, hashRes.getOrNull())
    }

    @Test
    fun `hfs+ b-tree header and index routing find target child node in O(log N)`() {
        val nodeSize = 512
        val headerNode = ByteArray(nodeSize)
        val hb = ByteBuffer.wrap(headerNode).order(ByteOrder.BIG_ENDIAN)
        headerNode[8] = 1 // kBTHeaderNode
        hb.putInt(14 + 2, 5) // rootNode = 5
        hb.putInt(14 + 10, 12) // firstLeafNode = 12
        hb.putShort(14 + 18, nodeSize.toShort())
        hb.putInt(14 + 22, 64) // totalNodes

        val parsedHeader = FilesystemSignatureParser.parseHfsBTreeHeader(headerNode)
        assertEquals(5, parsedHeader?.rootNode)
        assertEquals(12, parsedHeader?.firstLeafNode)
        assertEquals(512, parsedHeader?.nodeSize)

        // Build an Index Node with 2 pointers: parentCnid=2 -> child 12, parentCnid=50 -> child 19
        val indexNode = ByteArray(nodeSize)
        val ib = ByteBuffer.wrap(indexNode).order(ByteOrder.BIG_ENDIAN)
        indexNode[8] = 0 // kBTIndexNode
        ib.putShort(10, 2) // 2 records

        // Record 0 at offset 14: keyLen=6 (parentCnid=2, nameLen=0), childNode=12
        ib.putShort(nodeSize - 2, 14)
        ib.putShort(14, 6)
        ib.putInt(16, 2)
        ib.putShort(20, 0)
        ib.putInt(22, 12)

        // Record 1 at offset 26: keyLen=6 (parentCnid=50, nameLen=0), childNode=19
        ib.putShort(nodeSize - 4, 26)
        ib.putShort(26, 6)
        ib.putInt(28, 50)
        ib.putShort(32, 0)
        ib.putInt(34, 19)

        assertEquals(12, FilesystemSignatureParser.findHfsIndexChildNode(indexNode, nodeSize, targetParentCnid = 2))
        assertEquals(12, FilesystemSignatureParser.findHfsIndexChildNode(indexNode, nodeSize, targetParentCnid = 25))
        assertEquals(19, FilesystemSignatureParser.findHfsIndexChildNode(indexNode, nodeSize, targetParentCnid = 50))
        assertEquals(19, FilesystemSignatureParser.findHfsIndexChildNode(indexNode, nodeSize, targetParentCnid = 99))
    }

    @Test
    fun `extent range reader seeks accurately across fragmented extents, sparse holes, and aborts cleanly`() {
        val blockSize = 512
        // Virtual disk: sector 10..11 = 1024 bytes of 0xAA, sector 30..31 = 1024 bytes of 0xBB
        val diskSectors = HashMap<Long, ByteArray>()
        diskSectors[10L] = ByteArray(blockSize) { 0x11 }
        diskSectors[11L] = ByteArray(blockSize) { 0x22 }
        diskSectors[30L] = ByteArray(blockSize) { 0x33 }
        diskSectors[31L] = ByteArray(blockSize) { 0x44 }

        // File layout (total 3000 bytes):
        // [0..1024)    -> physical LBA 10 (0x11, 0x22)
        // [1024..2048) -> sparse hole (physicalStartLba = -1 -> zeroes)
        // [2048..3072) -> physical LBA 30 (0x33, 0x44), clamped by fileSizeBytes = 3000
        val extents = listOf(
            com.example.data.usb.ByteExtent(logicalOffset = 0L, lengthBytes = 1024L, physicalStartLba = 10L),
            com.example.data.usb.ByteExtent(logicalOffset = 1024L, lengthBytes = 1024L, physicalStartLba = -1L),
            com.example.data.usb.ByteExtent(logicalOffset = 2048L, lengthBytes = 1024L, physicalStartLba = 30L)
        )

        var aborted = false
        val reader = com.example.data.usb.ExtentRangeReader(
            fileSizeBytes = 3000L,
            extents = extents,
            logicalBlockSize = blockSize,
            readSectorsBurst = { startLba, count ->
                val out = ByteArray(count * blockSize)
                for (i in 0 until count) {
                    val sec = diskSectors[startLba + i] ?: ByteArray(blockSize)
                    System.arraycopy(sec, 0, out, i * blockSize, blockSize)
                }
                out
            },
            shouldAbort = { aborted }
        )

        // Read spanning across extent 0 (0x22), sparse hole (0x00), and extent 2 (0x33)
        val crossBuf = ByteArray(1500)
        val readCross = reader.readAt(offset = 900L, size = 1500, dest = crossBuf)
        assertEquals(1500, readCross)
        assertEquals(0x22.toByte(), crossBuf[0])       // offset 900 (in LBA 11)
        assertEquals(0x22.toByte(), crossBuf[123])     // offset 1023
        assertEquals(0x00.toByte(), crossBuf[124])     // offset 1024 (start of sparse hole)
        assertEquals(0x00.toByte(), crossBuf[1147])    // offset 2047 (end of sparse hole)
        assertEquals(0x33.toByte(), crossBuf[1148])    // offset 2048 (start of LBA 30)

        // Seek near EOF (offset 2900 -> only 100 bytes remain before 3000)
        val tailBuf = ByteArray(512)
        val readTail = reader.readAt(offset = 2900L, size = 512, dest = tailBuf)
        assertEquals(100, readTail)
        assertEquals(0x44.toByte(), tailBuf[0])
        assertEquals(0x44.toByte(), tailBuf[99])

        // Past EOF returns 0
        assertEquals(0, reader.readAt(offset = 3000L, size = 64, dest = tailBuf))

        // USB hot-unplug abort returns -1 immediately
        aborted = true
        assertEquals(-1, reader.readAt(offset = 0L, size = 64, dest = tailBuf))
    }

    @Test
    fun `apfs fletcher64 checksum stamps, verifies, and rejects any 1-bit flip`() {
        val block = ByteArray(4096) { idx -> ((idx * 37 + 13) and 0xFF).toByte() }
        com.example.data.usb.ApfsFletcher64.stamp(block)
        assertTrue(com.example.data.usb.ApfsFletcher64.verify(block))

        // Flip a single bit in payload -> verification must immediately fail
        block[1024] = (block[1024].toInt() xor 0x01).toByte()
        assertFalse(com.example.data.usb.ApfsFletcher64.verify(block))
    }

    @Test
    fun `apfs checkpoint ring skips corrupt higher-xid block and mounts latest valid checkpoint`() {
        val bs = 4096
        val blocks = buildSyntheticCowApfsContainer(bs)

        // Add a valid newer checkpoint at ring slot 10 (xid=11)
        val validCp = blocks[0L]!!.copyOf()
        ByteBuffer.wrap(validCp).order(ByteOrder.LITTLE_ENDIAN).putLong(16, 11L)
        com.example.data.usb.ApfsFletcher64.stamp(validCp)
        blocks[10L] = validCp

        // Add a torn/corrupt higher-xid checkpoint at ring slot 11 (xid=12, corrupted byte!)
        val corruptCp = blocks[0L]!!.copyOf()
        ByteBuffer.wrap(corruptCp).order(ByteOrder.LITTLE_ENDIAN).putLong(16, 12L)
        com.example.data.usb.ApfsFletcher64.stamp(corruptCp)
        corruptCp[200] = (corruptCp[200].toInt() xor 0x80).toByte()
        blocks[11L] = corruptCp

        val reader = com.example.data.usb.ApfsReadOnlyReader(readContainerBlock = { n, _ -> blocks[n] })
        val (_, volumes) = reader.discoverVolumes()
        assertEquals(1, volumes.size)
        assertEquals(11L, volumes.first().checkpointXid)
        assertTrue(volumes.first().fletcher64Verified)
    }

    @Test
    fun `apfs filevault keybag pbkdf2 rfc3394 unwrap, aes-128-xts roundtrip, and ram vault zeroization`() {
        val password = "MacSecretPassword!2026"
        val salt = ByteArray(16) { (it + 1).toByte() }
        val iterations = 2000
        val kek = ByteArray(16) { (0xA0 + it).toByte() }
        val vek = ByteArray(16) { (0x10 + it).toByte() }
        val tweakKey = ByteArray(16) { (0x50 + it).toByte() }

        val derived = com.example.data.usb.ApfsFileVaultCrypto.pbkdf2HmacSha256(password.toCharArray(), salt, iterations, 16)
        val wrappedKek = com.example.data.usb.ApfsFileVaultCrypto.aesKeyWrapRfc3394(derived, kek)
        val wrappedVek = com.example.data.usb.ApfsFileVaultCrypto.aesKeyWrapRfc3394(kek, vek + tweakKey)

        // Build kb_locker_t with 2 entries: KB_TAG_VOLUME_KEY (2) and KB_TAG_VOLUME_UNLOCK_RECORDS (3)
        val krec = ByteArray(12 + salt.size + wrappedKek.size)
        ByteBuffer.wrap(krec).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0, 0x4345524B) // "KREC"
            putInt(4, iterations)
            putShort(8, salt.size.toShort())
            putShort(10, wrappedKek.size.toShort())
        }
        System.arraycopy(salt, 0, krec, 12, salt.size)
        System.arraycopy(wrappedKek, 0, krec, 12 + salt.size, wrappedKek.size)

        val keybag = ByteArray(512)
        val kbLe = ByteBuffer.wrap(keybag).order(ByteOrder.LITTLE_ENDIAN)
        // kb_locker_t at offset 32 (after 32B obj_phys_t): version=2, nkeys=2
        kbLe.putShort(32, 2)
        kbLe.putShort(34, 2)
        // Entry 0 at 48: tag=2 (VEK), len=wrappedVek.size
        kbLe.putShort(48 + 16, 2)
        kbLe.putShort(48 + 18, wrappedVek.size.toShort())
        System.arraycopy(wrappedVek, 0, keybag, 48 + 24, wrappedVek.size)
        val entry1Start = 48 + 24 + ((wrappedVek.size + 15) / 16) * 16
        kbLe.putShort(entry1Start + 16, 3)
        kbLe.putShort(entry1Start + 18, krec.size.toShort())
        System.arraycopy(krec, 0, keybag, entry1Start + 24, krec.size)

        // Wrong password must fail cleanly
        assertNull(com.example.data.usb.ApfsFileVaultCrypto.unlockVekFromKeybag(keybag, "WrongPassword".toCharArray()))

        // Correct password must unwrap exact VEK + tweakKey
        val unwrapped = com.example.data.usb.ApfsFileVaultCrypto.unlockVekFromKeybag(keybag, password.toCharArray())
        assertTrue(unwrapped != null)
        assertTrue(vek.contentEquals(unwrapped!!.first))
        assertTrue(tweakKey.contentEquals(unwrapped.second))

        // IEEE 1619 AES-128-XTS encrypt -> decrypt round-trip across 2 sectors (1024 bytes)
        val plain = ByteArray(1024) { ((it * 17) and 0xFF).toByte() }
        val cipher = com.example.data.usb.ApfsFileVaultCrypto.encryptXtsBlock(unwrapped.first, unwrapped.second, 42L, plain)
        assertFalse(plain.contentEquals(cipher))
        val recovered = com.example.data.usb.ApfsFileVaultCrypto.decryptXtsBlock(unwrapped.first, unwrapped.second, 42L, cipher)
        assertTrue(plain.contentEquals(recovered))

        // RAM KeyVault zeroization check
        val vault = com.example.data.usb.ApfsRamKeyVault()
        vault.storeVolumeKey("1:0", unwrapped.first, unwrapped.second)
        val storedRef = vault.getVolumeKey("1:0")!!
        assertTrue(vault.isUnlocked("1:0"))
        vault.wipeAll()
        assertFalse(vault.isUnlocked("1:0"))
        assertTrue(storedRef.vek.all { it == 0.toByte() })
        assertTrue(storedRef.tweakKey.all { it == 0.toByte() })
    }

    @Test
    fun `apfs decmpfs transparently decompresses zlib type 3 and lzvn type 7 macos payloads`() {
        val original = "DriveVault macOS com.apple.decmpfs transparent decompression verification!".toByteArray(Charsets.UTF_8)

        // 1. Zlib inline (Type 3)
        val deflater = java.util.zip.Deflater()
        deflater.setInput(original)
        deflater.finish()
        val compBuf = ByteArray(256)
        val compLen = deflater.deflate(compBuf)
        deflater.end()

        val zlibXattr = ByteArray(16 + compLen)
        ByteBuffer.wrap(zlibXattr).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0, 0x66706D63) // "cmpf"
            putInt(4, com.example.data.usb.ApfsDecmpfsDecompressor.TYPE_ZLIB_XATTR)
            putLong(8, original.size.toLong())
        }
        System.arraycopy(compBuf, 0, zlibXattr, 16, compLen)

        val zlibOut = com.example.data.usb.ApfsDecmpfsDecompressor.decompress(zlibXattr)
        assertTrue(original.contentEquals(zlibOut))

        // 2. LZVN inline (Type 7): literal "ABCD" (0xE4 + "ABCD") + small match dist=4, len=4 (op = 0x00 | (1 shl 3) = 0x08, b1 = 0x04) + EOS (0x06)
        val lzvnStream = byteArrayOf(
            0xE4.toByte(), 'A'.code.toByte(), 'B'.code.toByte(), 'C'.code.toByte(), 'D'.code.toByte(),
            0x08.toByte(), 0x04.toByte(), // sml_d: lit=0, match=1+3=4, dist=4 -> repeats "ABCD"
            0x06.toByte() // EOS
        )
        val lzvnXattr = ByteArray(16 + lzvnStream.size)
        ByteBuffer.wrap(lzvnXattr).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0, 0x66706D63)
            putInt(4, com.example.data.usb.ApfsDecmpfsDecompressor.TYPE_LZVN_XATTR)
            putLong(8, 8L)
        }
        System.arraycopy(lzvnStream, 0, lzvnXattr, 16, lzvnStream.size)
        val lzvnOut = com.example.data.usb.ApfsDecmpfsDecompressor.decompress(lzvnXattr)
        assertEquals("ABCDABCD", lzvnOut?.toString(Charsets.UTF_8))
    }

    @Test
    fun `apfs cow write engine commits new file and folder atomically and rolls back safely on mid-write abort`() {
        val bs = 4096
        val blocks = buildSyntheticCowApfsContainer(bs)
        var syncCount = 0

        val reader1 = com.example.data.usb.ApfsReadOnlyReader(readContainerBlock = { n, _ -> blocks[n] })
        val (_, vols1) = reader1.discoverVolumes()
        assertEquals(1, vols1.size)
        val vol1 = vols1.first()
        assertTrue(vol1.fletcher64Verified)

        val cowEngine = com.example.data.usb.ApfsCowWriteEngine(
            readBlock = { n, _ -> blocks[n] },
            writeBlock = { n, data -> blocks[n] = data.copyOf(); true },
            syncCache = { syncCount++; true }
        )

        // Eligibility passes with test headroom
        val elig = cowEngine.assessWriteEligibility(vol1, bs, minHeadroomBytes = 64 * 1024L)
        assertTrue(elig is com.example.domain.model.ApfsWriteEligibility.Eligible)

        // 1. Commit a brand-new file via Copy-on-Write
        val uploadPayload = "Brand new Android photo metadata uploaded cleanly to Mac APFS SSD!".toByteArray(Charsets.UTF_8)
        val fileCommit = cowEngine.commitNewFile(
            volume = vol1,
            blockSize = bs,
            parentInodeId = com.example.data.usb.ApfsReadOnlyReader.ROOT_DIR_INODE,
            desiredName = "VacationNote.txt",
            sourceSizeBytes = uploadPayload.size.toLong(),
            openSourceStream = { java.io.ByteArrayInputStream(uploadPayload) },
            minHeadroomBytes = 64 * 1024L
        )
        assertTrue("Expected CoW file commit to succeed: ${fileCommit.exceptionOrNull()}", fileCommit.isSuccess)
        val commitMeta = fileCommit.getOrThrow()
        assertEquals(10L, commitMeta.previousXid)
        assertEquals(11L, commitMeta.committedXid)
        assertEquals(2, syncCount) // Dual SYNCHRONIZE CACHE(10) before & after NXSB flip

        // Remount fresh with ApfsReadOnlyReader -> must see xid=11, original Notes.txt AND new VacationNote.txt
        val reader2 = com.example.data.usb.ApfsReadOnlyReader(readContainerBlock = { n, _ -> blocks[n] })
        val (_, vols2) = reader2.discoverVolumes()
        val vol2 = vols2.first()
        assertEquals(11L, vol2.checkpointXid)
        assertTrue(vol2.fletcher64Verified)

        val entriesAfterFile = reader2.listDirectory(vol2, bs)
        assertTrue(entriesAfterFile.any { it.name == "Notes.txt" })
        val uploadedEntry = entriesAfterFile.firstOrNull { it.name == "VacationNote.txt" }
        assertTrue(uploadedEntry != null)
        assertEquals(uploadPayload.size.toLong(), uploadedEntry!!.sizeBytes)

        val outStream = java.io.ByteArrayOutputStream()
        val readBackHash = reader2.streamFileReadOnly(vol2, bs, uploadedEntry.privateId, uploadedEntry.sizeBytes, outStream)
        assertTrue(readBackHash.isSuccess)
        assertTrue(uploadPayload.contentEquals(outStream.toByteArray()))
        assertEquals(commitMeta.sha256, readBackHash.getOrNull())

        // 2. Commit a new folder via Copy-on-Write (xid 11 -> 12)
        val folderCommit = cowEngine.commitNewFolder(
            volume = vol2,
            blockSize = bs,
            parentInodeId = com.example.data.usb.ApfsReadOnlyReader.ROOT_DIR_INODE,
            desiredName = "AndroidUploads",
            minHeadroomBytes = 64 * 1024L
        )
        assertTrue(folderCommit.isSuccess)
        assertEquals(12L, folderCommit.getOrThrow().committedXid)

        val reader3 = com.example.data.usb.ApfsReadOnlyReader(readContainerBlock = { n, _ -> blocks[n] })
        val (_, vols3) = reader3.discoverVolumes()
        assertEquals(12L, vols3.first().checkpointXid)
        assertTrue(reader3.listDirectory(vols3.first(), bs).any { it.name == "AndroidUploads" && it.isDirectory })

        // 3. Simulate sudden USB unplug mid-write BEFORE NXSB flip -> xid 12 must remain 100% intact!
        var abortNow = false
        val abortedEngine = com.example.data.usb.ApfsCowWriteEngine(
            readBlock = { n, _ -> blocks[n] },
            writeBlock = { n, data -> blocks[n] = data.copyOf(); true },
            syncCache = { abortNow = true; false } // Simulate USB loss at first cache sync
        )
        val abortedCommit = abortedEngine.commitNewFile(
            volume = vols3.first(),
            blockSize = bs,
            parentInodeId = com.example.data.usb.ApfsReadOnlyReader.ROOT_DIR_INODE,
            desiredName = "InterruptedFile.bin",
            sourceSizeBytes = 128L,
            openSourceStream = { java.io.ByteArrayInputStream(ByteArray(128) { 0x55 }) },
            minHeadroomBytes = 64 * 1024L,
            shouldAbort = { abortNow }
        )
        assertTrue(abortedCommit.isFailure)

        val readerAfterAbort = com.example.data.usb.ApfsReadOnlyReader(readContainerBlock = { n, _ -> blocks[n] })
        val (_, volsAfterAbort) = readerAfterAbort.discoverVolumes()
        assertEquals(12L, volsAfterAbort.first().checkpointXid)
        val intactEntries = readerAfterAbort.listDirectory(volsAfterAbort.first(), bs)
        assertFalse(intactEntries.any { it.name == "InterruptedFile.bin" })
        assertTrue(intactEntries.any { it.name == "VacationNote.txt" })
        assertTrue(intactEntries.any { it.name == "AndroidUploads" })
    }

    @Test
    fun `apfs cow write guardrails block encrypted, snapshot, system-role, and fusion volumes`() {
        val bs = 4096
        val blocks = buildSyntheticCowApfsContainer(bs)
        val cow = com.example.data.usb.ApfsCowWriteEngine(
            readBlock = { n, _ -> blocks[n] },
            writeBlock = { _, _ -> false },
            syncCache = { false }
        )
        val baseVol = com.example.data.usb.ApfsReadOnlyReader(readContainerBlock = { n, _ -> blocks[n] }).discoverVolumes().second.first()

        assertTrue(cow.assessWriteEligibility(baseVol.copy(isEncrypted = true), bs, 64 * 1024L) is com.example.domain.model.ApfsWriteEligibility.ReadOnlyOnly)
        assertTrue(cow.assessWriteEligibility(baseVol.copy(snapshotCount = 2L), bs, 64 * 1024L) is com.example.domain.model.ApfsWriteEligibility.ReadOnlyOnly)
        assertTrue(cow.assessWriteEligibility(baseVol.copy(volumeRole = 0x0001), bs, 64 * 1024L) is com.example.domain.model.ApfsWriteEligibility.ReadOnlyOnly) // System role
        assertTrue(cow.assessWriteEligibility(baseVol.copy(volumeRole = 0x0004), bs, 64 * 1024L) is com.example.domain.model.ApfsWriteEligibility.ReadOnlyOnly) // Recovery role
        assertTrue(cow.assessWriteEligibility(baseVol.copy(isFusion = true), bs, 64 * 1024L) is com.example.domain.model.ApfsWriteEligibility.ReadOnlyOnly)
        assertTrue(cow.assessWriteEligibility(baseVol.copy(fletcher64Verified = false), bs, 64 * 1024L) is com.example.domain.model.ApfsWriteEligibility.ReadOnlyOnly)

        // Multi-level FS-Root B-Tree (non-leaf root node) must be rejected upfront before write unlock
        val multiLevelBlocks = buildSyntheticCowApfsContainer(bs)
        val rootTreeBuf = ByteBuffer.wrap(multiLevelBlocks[6L]!!).order(ByteOrder.LITTLE_ENDIAN)
        rootTreeBuf.putShort(32, 0x0001) // BTNODE_ROOT without BTNODE_LEAF
        rootTreeBuf.putShort(34, 1) // bt_level = 1
        com.example.data.usb.ApfsFletcher64.stamp(multiLevelBlocks[6L]!!)
        val multiLevelCow = com.example.data.usb.ApfsCowWriteEngine(
            readBlock = { n, _ -> multiLevelBlocks[n] },
            writeBlock = { _, _ -> false },
            syncCache = { false }
        )
        assertTrue(
            multiLevelCow.assessWriteEligibility(baseVol, bs, 64 * 1024L) is com.example.domain.model.ApfsWriteEligibility.ReadOnlyOnly
        )
    }

    @Test
    fun `apfs crc32c packs valid 22-bit hash and nul-inclusive length into drec key`() {
        val packed = com.example.data.usb.ApfsCrc32c.packNameLenAndHash("VacationNote.txt")
        val lenBits = packed and 0x3FF
        val hashBits = packed ushr 10
        assertEquals("VacationNote.txt".toByteArray(Charsets.UTF_8).size + 1, lenBits)
        assertTrue("22-bit APFS CRC-32C hash must be non-zero", hashBits != 0)
        // Deterministic across calls and distinct for different filenames
        assertEquals(packed, com.example.data.usb.ApfsCrc32c.packNameLenAndHash("VacationNote.txt"))
        assertTrue(packed != com.example.data.usb.ApfsCrc32c.packNameLenAndHash("OtherNote.txt"))
    }

    /**
     * Helper building a complete, Fletcher-64-stamped virtual APFS container with NXSB,
     * Checkpoint Ring (blocks 10..13), Space Manager (block 20 -> CIB block 21 -> Bitmap block 22),
     * Container OMAP, APSB, Volume OMAP, FS-Root leaf, and 1 existing file ("Notes.txt").
     */
    private fun buildSyntheticCowApfsContainer(bs: Int): HashMap<Long, ByteArray> {
        val blocks = HashMap<Long, ByteArray>()
        fun blk(num: Long): ByteBuffer {
            val arr = blocks.getOrPut(num) { ByteArray(bs) }
            return ByteBuffer.wrap(arr).order(ByteOrder.LITTLE_ENDIAN)
        }
        fun stamp(num: Long) = com.example.data.usb.ApfsFletcher64.stamp(blocks[num]!!)

        // Block 0: NXSB Container Superblock with checkpoint ring at blocks 10..13 & spaceman at block 20
        blk(0L).apply {
            putLong(16, 10L) // o_xid = 10
            putInt(32, 0x4253584E) // "NXSB"
            putInt(36, bs)
            putLong(40, 256L) // total blocks
            putInt(104, 4) // nx_xp_desc_blocks = 4
            putLong(112, 10L) // nx_xp_desc_base = 10
            putLong(152, 20L) // nx_spaceman_oid = 20
            putLong(160, 1L) // nx_omap_oid = 1
            putInt(180, 1) // max_fs = 1
            putLong(184, 1001L) // fs_oid[0] = 1001
        }
        stamp(0L)

        // Block 1: Container OMAP -> tree at block 2
        blk(1L).apply {
            putLong(8, 1L)
            putLong(16, 10L)
            putLong(48, 2L)
        }
        stamp(1L)

        // Block 2: Container OMAP B-Tree (OID 1001 -> block 3)
        blk(2L).apply {
            putLong(16, 10L)
            putShort(32, 0x0007)
            putInt(36, 1)
            putShort(40, 0)
            putShort(42, 4)
            putShort(56, 0)
            putShort(58, 16)
            putLong(60, 1001L)
            putLong(68, 10L)
            putInt(bs - 40 - 16, 0)
            putInt(bs - 40 - 12, bs)
            putLong(bs - 40 - 8, 3L)
        }
        stamp(2L)

        // Block 3: APSB ("MacData", unencrypted, 0 snapshots, role=DATA 0x0040, nextObjId=30)
        blk(3L).apply {
            putLong(16, 10L)
            putInt(32, 0x42535041) // "APSB"
            putLong(264, 1L) // APFS_FS_UNENCRYPTED at offset 0x108 (apfs_fs_flags)
            putLong(128, 4L) // apfs_omap_oid = 4
            putLong(136, 2001L) // apfs_root_tree_oid = 2001
            putLong(176, 30L) // apfs_next_obj_id = 30
            putLong(184, 1L) // num_files
            putLong(192, 0L) // num_dirs
            putLong(216, 0L) // num_snapshots = 0
            putShort(964, 0x0040) // APFS_VOL_ROLE_DATA
            val name = "MacData".toByteArray(Charsets.UTF_8)
            System.arraycopy(name, 0, blocks[3L]!!, 704, name.size)
        }
        stamp(3L)

        // Block 4: Volume OMAP -> tree at block 5
        blk(4L).apply {
            putLong(8, 4L)
            putLong(16, 10L)
            putLong(48, 5L)
        }
        stamp(4L)

        // Block 5: Volume OMAP B-Tree (OID 2001 -> block 6)
        blk(5L).apply {
            putLong(16, 10L)
            putShort(32, 0x0007)
            putInt(36, 1)
            putShort(40, 0)
            putShort(42, 4)
            putShort(56, 0)
            putShort(58, 16)
            putLong(60, 2001L)
            putLong(68, 10L)
            putInt(bs - 40 - 16, 0)
            putInt(bs - 40 - 12, bs)
            putLong(bs - 40 - 8, 6L)
        }
        stamp(5L)

        // Block 7: Original file data for "Notes.txt"
        val orig = "Original Mac File".toByteArray(Charsets.UTF_8)
        blk(7L)
        System.arraycopy(orig, 0, blocks[7L]!!, 0, orig.size)

        // Block 6: FS-Root leaf with "Notes.txt" (inode 20, privateId 200, block 7)
        val drecName = "Notes.txt\u0000".toByteArray(Charsets.UTF_8)
        val drecKey = ByteArray(12 + drecName.size).also { k ->
            ByteBuffer.wrap(k).order(ByteOrder.LITTLE_ENDIAN).apply {
                putLong(0, (9L shl 60) or 2L)
                putInt(8, drecName.size)
            }
            System.arraycopy(drecName, 0, k, 12, drecName.size)
        }
        val drecVal = ByteArray(18).also { v ->
            ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN).apply {
                putLong(0, 20L)
                putLong(8, 1_700_000_000_000_000_000L)
                putShort(16, 8) // DT_REG
            }
        }
        val inoKey = ByteArray(8).also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putLong(0, (3L shl 60) or 20L)
        }
        val inoVal = ByteArray(92 + 4 + 4 + 40).also { v ->
            ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN).apply {
                putLong(8, 200L)
                putShort(80, 0x81A4.toShort())
                putShort(92, 1)
                putShort(94, 40)
                v[96] = 8
                putShort(98, 40)
                putLong(100, orig.size.toLong())
                putLong(108, bs.toLong())
            }
        }
        val extKey = ByteArray(16).also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putLong(0, (8L shl 60) or 200L)
        }
        val extVal = ByteArray(24).also { v ->
            ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN).apply {
                putLong(0, bs.toLong())
                putLong(8, 7L)
            }
        }

        val recs = listOf(drecKey to drecVal, inoKey to inoVal, extKey to extVal)
        val tocLen = recs.size * 8
        val keyAreaStart = 56 + tocLen
        val valAreaEnd = bs - 40
        blk(6L).apply {
            putLong(16, 10L)
            putShort(32, 0x0003) // BTNODE_ROOT | BTNODE_LEAF
            putInt(36, recs.size)
            putShort(40, 0)
            putShort(42, tocLen.toShort())
            var kc = 0
            var vc = 0
            recs.forEachIndexed { i, (k, v) ->
                vc += v.size
                putShort(56 + i * 8, kc.toShort())
                putShort(56 + i * 8 + 2, k.size.toShort())
                putShort(56 + i * 8 + 4, vc.toShort())
                putShort(56 + i * 8 + 6, v.size.toShort())
                System.arraycopy(k, 0, blocks[6L]!!, keyAreaStart + kc, k.size)
                System.arraycopy(v, 0, blocks[6L]!!, valAreaEnd - vc, v.size)
                kc += k.size
            }
        }
        stamp(6L)

        // Block 20: Space Manager (1 CIB at block 21, 0 CABs, 200 free blocks)
        blk(20L).apply {
            putLong(16, 10L)
            putInt(0x20, bs) // sm_block_size
            putInt(0x24, 256) // sm_blocks_per_chunk
            putLong(0x30, 256L) // main block_count
            putLong(0x38, 1L) // chunk_count
            putInt(0x40, 1) // cib_count = 1
            putInt(0x44, 0) // cab_count = 0
            putLong(0x48, 200L) // free_count = 200 blocks (800 KB)
            putInt(0x50, 0xA0) // addr_offset = 0xA0
            putLong(0xA0, 21L) // cib[0] = block 21
        }
        stamp(20L)

        // Block 21: Chunk Info Block (CIB): chunk[0] starts at block 0, 256 blocks, 200 free, bitmap at block 22
        blk(21L).apply {
            putLong(16, 10L)
            putInt(36, 1) // cib_chunk_info_count = 1
            putLong(40, 10L) // ci_xid
            putLong(48, 0L) // ci_addr = 0
            putInt(52, 256) // ci_block_count
            putInt(56, 200) // ci_free_count
            putLong(64, 22L) // ci_bitmap_addr = 22
        }
        stamp(21L)

        // Block 22: Allocation Bitmap — mark blocks 0..55 used, blocks 56..255 free (200 free blocks)
        blk(22L)
        for (bit in 0 until 56) {
            blocks[22L]!![bit / 8] = (blocks[22L]!![bit / 8].toInt() or (1 shl (bit % 8))).toByte()
        }

        return blocks
    }

    @Test
    fun `apfs streamFileReadOnly pads trailing sparse holes to exact byte count and computes matching SHA-256`() {
        val bs = 4096
        val blocks = buildSyntheticCowApfsContainer(bs)
        val reader = com.example.data.usb.ApfsReadOnlyReader(readContainerBlock = { n, _ -> blocks[n] })
        val (_, vols) = reader.discoverVolumes()
        val vol = vols.first()

        // File "Notes.txt" has 1 physical extent of 4096 bytes (block 7), starting with "Original Mac File".
        // Request streaming 6000 bytes (4096 physical + 1904 trailing sparse zero bytes).
        val out = java.io.ByteArrayOutputStream()
        val res = reader.streamFileReadOnly(
            volume = vol,
            blockSize = bs,
            privateId = 200L,
            fileSizeBytes = 6000L,
            outputStream = out
        )
        assertTrue("Expected sparse-tail stream to succeed: ${res.exceptionOrNull()}", res.isSuccess)
        val streamed = out.toByteArray()
        assertEquals(6000, streamed.size)
        assertEquals("Original Mac File", String(streamed, 0, 17, Charsets.UTF_8))
        // Trailing sparse hole bytes [4096..5999] must all be 0x00
        for (i in 4096 until 6000) {
            assertEquals("Sparse tail byte $i must be 0", 0.toByte(), streamed[i])
        }
        val expectedSha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(streamed)
            .joinToString("") { "%02x".format(it) }
        assertEquals(expectedSha, res.getOrNull())
    }

    @Test
    fun `hfs+ extents overflow b-tree follows TN1150 fileID-first ordering and volume header parses overflow fork`() {
        // 1. Verify Volume Header parses Extents Overflow File fork extents at offset 1024 + 192 = 1216
        val headerBuf = ByteArray(2048)
        System.arraycopy("H+".toByteArray(Charsets.US_ASCII), 0, headerBuf, 1024, 2)
        val hdrBe = ByteBuffer.wrap(headerBuf).order(ByteOrder.BIG_ENDIAN)
        hdrBe.putInt(1024 + 40, 4096) // blockSize
        // Extents Overflow fork logicalSize at 1216, first extent at 1216 + 16 = 1232
        hdrBe.putLong(1216, 4096L * 16)
        hdrBe.putInt(1232, 300) // startBlock = 300
        hdrBe.putInt(1236, 16)  // blockCount = 16
        val probe = FilesystemSignatureParser.inspectPartitionSuperblock(headerBuf)
        assertEquals(1, probe.hfsExtentsOverflowExtents.size)
        assertEquals(300L, probe.hfsExtentsOverflowExtents[0].startBlock)
        assertEquals(16L, probe.hfsExtentsOverflowExtents[0].blockCount)

        // 2. Verify Extents Overflow Index & Leaf nodes sort by fileID FIRST, then forkType (TN1150)
        // Record 0: CNID=50, forkType=0xFF (Resource Fork), startBlock=0
        // Record 1: CNID=99, forkType=0x00 (Data Fork), startBlock=100 -> overflow extent (start=8000, count=25)
        // Record 2: CNID=120, forkType=0x00 (Data Fork), startBlock=0
        val nodeSize = 512
        val indexNode = ByteArray(nodeSize)
        val ib = ByteBuffer.wrap(indexNode).order(ByteOrder.BIG_ENDIAN)
        indexNode[8] = 0 // kBTIndexNode
        ib.putShort(10, 2) // 2 records

        // Index Rec 0 at 14: keyLen=10, forkType=0xFF, fileID=50, startBlock=0 -> childNode=4
        ib.putShort(nodeSize - 2, 14)
        ib.putShort(14, 10)
        indexNode[16] = 0xFF.toByte()
        ib.putInt(18, 50)
        ib.putInt(22, 0)
        ib.putInt(26, 4)

        // Index Rec 1 at 30: keyLen=10, forkType=0x00, fileID=99, startBlock=100 -> childNode=9
        ib.putShort(nodeSize - 4, 30)
        ib.putShort(30, 10)
        indexNode[32] = 0x00
        ib.putInt(34, 99)
        ib.putInt(38, 100)
        ib.putInt(42, 9)

        assertEquals(
            9,
            FilesystemSignatureParser.findHfsExtentIndexChildNode(
                nodeBytes = indexNode,
                nodeSize = nodeSize,
                targetCnid = 99,
                targetStartBlock = 100L
            )
        )

        // Leaf Node containing CNID=50 resource fork (0xFF), CNID=99 data fork (0x00), CNID=120 data fork
        val leafNode = ByteArray(nodeSize)
        val lb = ByteBuffer.wrap(leafNode).order(ByteOrder.BIG_ENDIAN)
        leafNode[8] = 0xFF.toByte() // kBTLeafNode
        lb.putShort(10, 3) // 3 records

        // Leaf Rec 0 at 14 (12B key + 64B extents = 76B -> ends at 90)
        lb.putShort(nodeSize - 2, 14)
        lb.putShort(14, 10)
        leafNode[16] = 0xFF.toByte() // Resource fork of CNID 50 must NOT prematurely abort CNID 99 Data fork!
        lb.putInt(18, 50)
        lb.putInt(22, 0)
        lb.putInt(26, 555)
        lb.putInt(30, 3)

        // Leaf Rec 1 at 90 (12B key + 64B extents = 76B -> ends at 166)
        lb.putShort(nodeSize - 4, 90)
        lb.putShort(90, 10)
        leafNode[92] = 0x00 // Data fork of CNID 99
        lb.putInt(94, 99)
        lb.putInt(98, 100) // startBlockOffset = 100
        lb.putInt(102, 8000) // overflow startBlock = 8000
        lb.putInt(106, 25)   // overflow blockCount = 25

        // Leaf Rec 2 at 166: CNID 120 -> signals passedTarget = true
        lb.putShort(nodeSize - 6, 166)
        lb.putShort(166, 10)
        leafNode[168] = 0x00
        lb.putInt(170, 120)
        lb.putInt(174, 0)
        lb.putInt(178, 9000)
        lb.putInt(182, 10)

        val (overflowRecords, fLink, passedTarget) = FilesystemSignatureParser.parseSingleHfsExtentLeafNode(
            nodeBytes = leafNode,
            nodeSize = nodeSize,
            targetCnid = 99
        )
        assertEquals(0, fLink)
        assertTrue(passedTarget)
        assertEquals(1, overflowRecords.size)
        assertEquals(100L, overflowRecords[0].first)
        assertEquals(1, overflowRecords[0].second.size)
        assertEquals(8000L, overflowRecords[0].second[0].startBlock)
        assertEquals(25L, overflowRecords[0].second[0].blockCount)
    }

    @Test
    fun `apfs volume encryption flag is read at Apple spec offset 0x108 not apfs_meta_crypto at 0x68`() {
        val bs = 4096
        val unencryptedBlocks = buildSyntheticCowApfsContainer(bs)
        // Ensure offset 104 (0x68 inside apfs_meta_crypto) is 0L, just like on real unencrypted Mac SSDs!
        ByteBuffer.wrap(unencryptedBlocks[3L]!!).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(104, 0L)
            putLong(264, 1L) // APFS_FS_UNENCRYPTED
        }
        com.example.data.usb.ApfsFletcher64.stamp(unencryptedBlocks[3L]!!)

        val unencReader = com.example.data.usb.ApfsReadOnlyReader(readContainerBlock = { n, _ -> unencryptedBlocks[n] })
        val (_, unencVols) = unencReader.discoverVolumes()
        assertEquals(1, unencVols.size)
        assertFalse("Real unencrypted Mac APFS SSD must NOT be flagged as FileVault encrypted", unencVols.first().isEncrypted)

        // Now clear APFS_FS_UNENCRYPTED at 0x108 -> must be detected as FileVault encrypted
        val encryptedBlocks = buildSyntheticCowApfsContainer(bs)
        ByteBuffer.wrap(encryptedBlocks[3L]!!).order(ByteOrder.LITTLE_ENDIAN).putLong(264, 0L)
        com.example.data.usb.ApfsFletcher64.stamp(encryptedBlocks[3L]!!)

        val encReader = com.example.data.usb.ApfsReadOnlyReader(readContainerBlock = { n, _ -> encryptedBlocks[n] })
        val (_, encVols) = encReader.discoverVolumes()
        assertEquals(1, encVols.size)
        assertTrue("APFS volume without APFS_FS_UNENCRYPTED bit at 0x108 must be flagged as FileVault encrypted", encVols.first().isEncrypted)
    }

    @Test
    fun `exfat read-only reader parses volume label, directory tree, and streams NoFatChain and FAT-chained files`() {
        val sectorSize = 512
        val clusterSize = 4096 // 8 sectors per cluster
        val fatOffsetSectors = 16L
        val clusterHeapOffsetSectors = 32L
        val sectors = HashMap<Long, ByteArray>()

        fun putSector(lba: Long, data: ByteArray) {
            for (i in 0 until (data.size / sectorSize)) {
                val slice = ByteArray(sectorSize)
                System.arraycopy(data, i * sectorSize, slice, 0, sectorSize)
                sectors[lba + i] = slice
            }
        }
        fun clusterLba(cluster: Long): Long = clusterHeapOffsetSectors + (cluster - 2L) * 8L

        // Boot sector at LBA 0
        val boot = ByteArray(sectorSize)
        System.arraycopy("EXFAT   ".toByteArray(Charsets.US_ASCII), 0, boot, 3, 8)
        ByteBuffer.wrap(boot).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(72, 2048L) // volumeLength
            putInt(80, fatOffsetSectors.toInt())
            putInt(84, 16) // fatLength
            putInt(88, clusterHeapOffsetSectors.toInt())
            putInt(92, 200) // clusterCount
            putInt(96, 2) // rootDirFirstCluster = 2
            boot[108] = 9 // 512B sector
            boot[109] = 3 // 2^3 = 8 sectors/cluster (4096B)
            boot[110] = 1 // 1 FAT
            boot[510] = 0x55
            boot[511] = 0xAA.toByte()
        }
        putSector(0L, boot)

        // FAT table at LBA 16: cluster 2 = EOF, cluster 4 -> cluster 6 -> EOF (fragmented FAT-chained file)
        val fat = ByteArray(sectorSize)
        ByteBuffer.wrap(fat).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(2 * 4, 0xFFFFFFFF.toInt()) // root dir single cluster
            putInt(4 * 4, 6) // cluster 4 -> 6
            putInt(6 * 4, 0xFFFFFFFF.toInt()) // cluster 6 -> EOF
        }
        putSector(fatOffsetSectors, fat)

        // Helper to build a 32-byte exFAT entry set (0x85 + 0xC0 + 0xC1)
        fun writeEntrySet(buf: ByteArray, offset: Int, name: String, isDir: Boolean, firstCluster: Long, size: Long, noFatChain: Boolean): Int {
            val le = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            val nameChunks = (name.length + 14) / 15
            // 0x85 File entry
            buf[offset] = 0x85.toByte()
            buf[offset + 1] = (1 + nameChunks).toByte() // secondaryCount
            le.putShort(offset + 4, if (isDir) 0x0010 else 0x0020)
            // 0xC0 Stream extension
            val sOff = offset + 32
            buf[sOff] = 0xC0.toByte()
            buf[sOff + 1] = if (noFatChain) 0x03 else 0x01 // bit 1 = NoFatChain
            buf[sOff + 3] = name.length.toByte()
            le.putLong(sOff + 8, size) // validDataLength
            le.putInt(sOff + 20, firstCluster.toInt())
            le.putLong(sOff + 24, size) // dataLength
            // 0xC1 File name entries
            var cursor = sOff + 32
            var charIdx = 0
            for (c in 0 until nameChunks) {
                buf[cursor] = 0xC1.toByte()
                for (j in 0 until 15) {
                    val ch = if (charIdx < name.length) name[charIdx++].code else 0
                    le.putShort(cursor + 2 + j * 2, ch.toShort())
                }
                cursor += 32
            }
            return cursor
        }

        // Cluster 2: Root Directory (Volume label "StudioSSD", Folder "Photos" -> cluster 3, File "Clip.bin" -> cluster 4 FAT-chained)
        val rootDir = ByteArray(clusterSize)
        val label = "StudioSSD"
        rootDir[0] = 0x83.toByte()
        rootDir[1] = label.length.toByte()
        val rootLe = ByteBuffer.wrap(rootDir).order(ByteOrder.LITTLE_ENDIAN)
        label.forEachIndexed { idx, ch -> rootLe.putShort(2 + idx * 2, ch.code.toShort()) }
        var pos = 32
        pos = writeEntrySet(rootDir, pos, "Photos", isDir = true, firstCluster = 3L, size = clusterSize.toLong(), noFatChain = true)
        val fatFileBytes = ByteArray(5000) { idx -> ((idx * 13 + 7) and 0xFF).toByte() }
        writeEntrySet(rootDir, pos, "Clip.bin", isDir = false, firstCluster = 4L, size = fatFileBytes.size.toLong(), noFatChain = false)
        putSector(clusterLba(2L), rootDir)

        // Cluster 3: Subfolder "Photos" containing contiguous NoFatChain file "Shot.jpg" at cluster 5
        val subDir = ByteArray(clusterSize)
        val shotBytes = "EXFAT-CONTIGUOUS-PHOTO-PAYLOAD".toByteArray(Charsets.UTF_8)
        writeEntrySet(subDir, 0, "Shot.jpg", isDir = false, firstCluster = 5L, size = shotBytes.size.toLong(), noFatChain = true)
        putSector(clusterLba(3L), subDir)

        // Cluster 4 & 6: Fragmented data for "Clip.bin" (4096B in cluster 4, remaining 904B in cluster 6)
        val c4 = ByteArray(clusterSize)
        System.arraycopy(fatFileBytes, 0, c4, 0, clusterSize)
        putSector(clusterLba(4L), c4)
        val c6 = ByteArray(clusterSize)
        System.arraycopy(fatFileBytes, clusterSize, c6, 0, fatFileBytes.size - clusterSize)
        putSector(clusterLba(6L), c6)

        // Cluster 5: Contiguous data for "Shot.jpg"
        val c5 = ByteArray(clusterSize)
        System.arraycopy(shotBytes, 0, c5, 0, shotBytes.size)
        putSector(clusterLba(5L), c5)

        val reader = com.example.data.usb.ExFatReadOnlyReader(
            readPartitionBytes = { byteOffset, length ->
                val out = ByteArray(length)
                var copied = 0
                while (copied < length) {
                    val cur = byteOffset + copied
                    val lba = cur / sectorSize
                    val offInSec = (cur % sectorSize).toInt()
                    val take = minOf(length - copied, sectorSize - offInSec)
                    val sec = sectors[lba] ?: ByteArray(sectorSize)
                    System.arraycopy(sec, offInSec, out, copied, take)
                    copied += take
                }
                out
            }
        )

        val info = reader.parseVolumeInfo()
        assertTrue(info != null)
        assertEquals("StudioSSD", reader.readVolumeLabel(info!!))

        val rootEntries = reader.listDirectory(info, info.rootDirFirstCluster, noFatChain = false)
        assertEquals(2, rootEntries.size)
        assertEquals("Photos", rootEntries[0].name)
        assertTrue(rootEntries[0].isDirectory)
        assertEquals("Clip.bin", rootEntries[1].name)
        assertEquals(5000L, rootEntries[1].sizeBytes)

        // Stream fragmented FAT-chained file across clusters 4 -> 6 and verify SHA-256
        val clipOut = java.io.ByteArrayOutputStream()
        val clipHashRes = reader.streamFileReadOnly(info, rootEntries[1].firstCluster, rootEntries[1].sizeBytes, rootEntries[1].noFatChain, clipOut)
        assertTrue(clipHashRes.isSuccess)
        assertTrue(fatFileBytes.contentEquals(clipOut.toByteArray()))
        val expectedClipSha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(fatFileBytes).joinToString("") { "%02x".format(it) }
        assertEquals(expectedClipSha, clipHashRes.getOrNull())

        // Verify seekable ByteExtents resolve to 2 distinct non-contiguous extents for clusters 4 and 6
        val clipExtents = reader.resolveByteExtents(info, partitionStartLba = 100L, logicalBlockSize = 512, firstCluster = 4L, fileSizeBytes = 5000L, noFatChain = false)
        assertEquals(2, clipExtents.size)
        assertEquals(100L + clusterLba(4L), clipExtents[0].physicalStartLba)
        assertEquals(100L + clusterLba(6L), clipExtents[1].physicalStartLba)

        // List subfolder "Photos" (NoFatChain) and stream contiguous "Shot.jpg"
        val subEntries = reader.listDirectory(info, rootEntries[0].firstCluster, noFatChain = rootEntries[0].noFatChain)
        assertEquals(1, subEntries.size)
        assertEquals("Shot.jpg", subEntries[0].name)
        val shotOut = java.io.ByteArrayOutputStream()
        val shotHashRes = reader.streamFileReadOnly(info, subEntries[0].firstCluster, subEntries[0].sizeBytes, subEntries[0].noFatChain, shotOut)
        assertTrue(shotHashRes.isSuccess)
        assertEquals("EXFAT-CONTIGUOUS-PHOTO-PAYLOAD", shotOut.toByteArray().toString(Charsets.UTF_8))
    }
}




