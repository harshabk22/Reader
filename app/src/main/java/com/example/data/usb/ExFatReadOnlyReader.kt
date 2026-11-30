package com.example.data.usb

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.min

/**
 * Pure-Kotlin, strictly READ-ONLY Microsoft exFAT parser for raw USB-OTG Mass Storage.
 *
 * Guarantees that even if Android OS fails to mount an exFAT partition (or on dual-partition
 * Mac APFS + exFAT SSDs), DriveVault can immediately browse the exact folder hierarchy,
 * preview/stream large videos and PDFs, and export SHA-256 verified copies to the phone
 * with ZERO writes to the SSD.
 */
data class ExFatVolumeInfo(
    val bytesPerSector: Int,
    val sectorsPerCluster: Int,
    val clusterSizeBytes: Int,
    val fatOffsetSectors: Long,
    val fatLengthSectors: Long,
    val clusterHeapOffsetSectors: Long,
    val clusterCount: Long,
    val rootDirFirstCluster: Long,
    val volumeLabel: String?
)

data class ExFatEntry(
    val name: String,
    val isDirectory: Boolean,
    val firstCluster: Long,
    val sizeBytes: Long,
    val noFatChain: Boolean,
    val modifiedMillis: Long
)

class ExFatReadOnlyReader(
    private val readPartitionSectors: (relativeSector: Long, sectorCount: Int, logicalBlockSize: Int) -> ByteArray?,
    private val logicalBlockSize: Int = 512
) {
    companion object {
        private const val ENTRY_END_OF_DIR = 0x00
        private const val ENTRY_VOLUME_LABEL = 0x83
        private const val ENTRY_FILE = 0x85
        private const val ENTRY_STREAM_EXT = 0xC0
        private const val ENTRY_FILE_NAME = 0xC1
        private const val ATTR_DIRECTORY = 0x0010
        private const val FLAG_NO_FAT_CHAIN = 0x02
        private const val MAX_CHAIN_CLUSTERS = 2_000_000
    }

    private val fatSectorCache = object : LinkedHashMap<Long, ByteArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean = size > 128
    }

    fun parseVolumeInfo(): ExFatVolumeInfo? {
        val boot = readPartitionSectors(0L, (512 / logicalBlockSize).coerceAtLeast(1), logicalBlockSize)
            ?: return null
        if (boot.size < 512) return null
        if (String(boot, 3, 8, Charsets.US_ASCII) != "EXFAT   ") return null

        val le = ByteBuffer.wrap(boot).order(ByteOrder.LITTLE_ENDIAN)
        val bpsShift = (boot[108].toInt() and 0xFF).coerceIn(9, 12)
        val spcShift = (boot[109].toInt() and 0xFF).coerceIn(0, 25 - bpsShift)
        val bytesPerSector = 1 shl bpsShift
        val sectorsPerCluster = 1 shl spcShift
        val clusterSize = bytesPerSector * sectorsPerCluster
        val fatOffset = le.getInt(80).toLong() and 0xFFFFFFFFL
        val fatLength = le.getInt(84).toLong() and 0xFFFFFFFFL
        val clusterHeapOffset = le.getInt(88).toLong() and 0xFFFFFFFFL
        val clusterCount = le.getInt(92).toLong() and 0xFFFFFFFFL
        val rootFirstCluster = le.getInt(96).toLong() and 0xFFFFFFFFL
        if (clusterCount <= 0L || rootFirstCluster < 2L) return null

        val base = ExFatVolumeInfo(
            bytesPerSector = bytesPerSector,
            sectorsPerCluster = sectorsPerCluster,
            clusterSizeBytes = clusterSize,
            fatOffsetSectors = fatOffset,
            fatLengthSectors = fatLength,
            clusterHeapOffsetSectors = clusterHeapOffset,
            clusterCount = clusterCount,
            rootDirFirstCluster = rootFirstCluster,
            volumeLabel = null
        )
        val label = runCatching { readVolumeLabel(base) }.getOrNull()
        return base.copy(volumeLabel = label)
    }

    fun listDirectory(
        info: ExFatVolumeInfo,
        dirFirstCluster: Long = info.rootDirFirstCluster,
        noFatChain: Boolean = false,
        dirSizeBytes: Long = 0L,
        shouldAbort: () -> Boolean = { false }
    ): List<ExFatEntry> {
        val clusters = resolveClusterChain(
            info = info,
            firstCluster = dirFirstCluster,
            noFatChain = noFatChain,
            expectedSizeBytes = if (dirSizeBytes > 0L) dirSizeBytes else (info.clusterSizeBytes.toLong() * 512L),
            maxClusters = 512,
            shouldAbort = shouldAbort
        )
        if (clusters.isEmpty()) return emptyList()

        val entries = mutableListOf<ExFatEntry>()
        var inFileSet = false
        var expectedSecondary = 0
        var seenSecondary = 0
        var curIsDir = false
        var curModMillis = 0L
        var curFirstCluster = 0L
        var curDataLength = 0L
        var curNoFatChain = false
        var curNameLen = 0
        val curNameBuilder = StringBuilder()

        fun flushFileSet() {
            if (inFileSet && curNameBuilder.isNotEmpty()) {
                val finalName = if (curNameLen > 0 && curNameBuilder.length > curNameLen) {
                    curNameBuilder.substring(0, curNameLen)
                } else {
                    curNameBuilder.toString()
                }
                if (finalName.isNotBlank() && finalName != "." && finalName != "..") {
                    entries.add(
                        ExFatEntry(
                            name = finalName,
                            isDirectory = curIsDir,
                            firstCluster = curFirstCluster,
                            sizeBytes = if (curIsDir) 0L else curDataLength.coerceAtLeast(0L),
                            noFatChain = curNoFatChain,
                            modifiedMillis = curModMillis
                        )
                    )
                }
            }
            inFileSet = false
            expectedSecondary = 0
            seenSecondary = 0
            curNameBuilder.setLength(0)
            curNameLen = 0
        }

        outer@ for (cluster in clusters) {
            if (shouldAbort()) break
            val clusterBytes = readCluster(info, cluster) ?: break
            var off = 0
            while (off + 32 <= clusterBytes.size) {
                val entryType = clusterBytes[off].toInt() and 0xFF
                if (entryType == ENTRY_END_OF_DIR) {
                    flushFileSet()
                    break@outer
                }
                when (entryType) {
                    ENTRY_FILE -> {
                        flushFileSet()
                        val le = ByteBuffer.wrap(clusterBytes, off, 32).slice().order(ByteOrder.LITTLE_ENDIAN)
                        expectedSecondary = clusterBytes[off + 1].toInt() and 0xFF
                        val attrs = le.getShort(4).toInt() and 0xFFFF
                        val modDos = le.getInt(12)
                        val mod10ms = clusterBytes[off + 21].toInt() and 0xFF
                        curIsDir = (attrs and ATTR_DIRECTORY) != 0
                        curModMillis = decodeExFatTimestamp(modDos, mod10ms)
                        curFirstCluster = 0L
                        curDataLength = 0L
                        curNoFatChain = false
                        curNameLen = 0
                        curNameBuilder.setLength(0)
                        seenSecondary = 0
                        inFileSet = expectedSecondary >= 2
                    }
                    ENTRY_STREAM_EXT -> {
                        if (inFileSet) {
                            val le = ByteBuffer.wrap(clusterBytes, off, 32).slice().order(ByteOrder.LITTLE_ENDIAN)
                            val genFlags = clusterBytes[off + 1].toInt() and 0xFF
                            curNoFatChain = (genFlags and FLAG_NO_FAT_CHAIN) != 0
                            curNameLen = clusterBytes[off + 3].toInt() and 0xFF
                            val validDataLen = le.getLong(8)
                            curFirstCluster = le.getInt(20).toLong() and 0xFFFFFFFFL
                            val dataLen = le.getLong(24)
                            curDataLength = if (dataLen > 0L) dataLen else validDataLen
                            seenSecondary++
                        }
                    }
                    ENTRY_FILE_NAME -> {
                        if (inFileSet) {
                            val le = ByteBuffer.wrap(clusterBytes, off, 32).slice().order(ByteOrder.LITTLE_ENDIAN)
                            for (c in 0 until 15) {
                                val ch = le.getShort(2 + c * 2).toInt() and 0xFFFF
                                if (ch == 0) break
                                curNameBuilder.append(ch.toChar())
                            }
                            seenSecondary++
                            if (seenSecondary >= expectedSecondary) {
                                flushFileSet()
                            }
                        }
                    }
                    else -> {
                        if (inFileSet && (entryType and 0x80) != 0 && (entryType and 0x40) == 0) {
                            flushFileSet()
                        } else if (inFileSet && (entryType and 0xC0) == 0xC0) {
                            seenSecondary++
                            if (seenSecondary >= expectedSecondary) flushFileSet()
                        }
                    }
                }
                off += 32
            }
        }
        flushFileSet()
        return entries.sortedWith(
            compareByDescending<ExFatEntry> { it.isDirectory }.thenBy { it.name.lowercase() }
        )
    }

    /**
     * Resolves contiguous physical LBA ByteExtents for seekable FUSE proxy playback (video/audio/PDF)
     * without copying anything to phone storage.
     */
    fun resolveByteExtents(
        info: ExFatVolumeInfo,
        partitionStartLba: Long,
        firstCluster: Long,
        fileSizeBytes: Long,
        noFatChain: Boolean,
        shouldAbort: () -> Boolean = { false }
    ): List<ByteExtent> {
        if (fileSizeBytes <= 0L || firstCluster < 2L) return emptyList()
        val clusterSize = info.clusterSizeBytes.toLong()
        val totalClusters = ((fileSizeBytes + clusterSize - 1L) / clusterSize).toInt().coerceAtLeast(1)

        if (noFatChain) {
            val relSector = clusterToPartitionSector(info, firstCluster)
            val physLba = partitionStartLba + ((relSector * info.bytesPerSector) / logicalBlockSize)
            return listOf(
                ByteExtent(
                    logicalOffset = 0L,
                    lengthBytes = totalClusters.toLong() * clusterSize,
                    physicalStartLba = physLba
                )
            )
        }

        val clusters = resolveClusterChain(
            info = info,
            firstCluster = firstCluster,
            noFatChain = false,
            expectedSizeBytes = fileSizeBytes,
            maxClusters = totalClusters,
            shouldAbort = shouldAbort
        )
        if (clusters.isEmpty()) return emptyList()

        // Coalesce contiguous clusters into large ByteExtents for fast burst reads
        val extents = mutableListOf<ByteExtent>()
        var runStart = clusters[0]
        var runCount = 1L
        var logicalOffset = 0L
        for (i in 1 until clusters.size) {
            if (clusters[i] == runStart + runCount) {
                runCount++
            } else {
                val relSec = clusterToPartitionSector(info, runStart)
                val physLba = partitionStartLba + ((relSec * info.bytesPerSector) / logicalBlockSize)
                val lenBytes = runCount * clusterSize
                extents.add(ByteExtent(logicalOffset, lenBytes, physLba))
                logicalOffset += lenBytes
                runStart = clusters[i]
                runCount = 1L
            }
        }
        val relSec = clusterToPartitionSector(info, runStart)
        val physLba = partitionStartLba + ((relSec * info.bytesPerSector) / logicalBlockSize)
        extents.add(ByteExtent(logicalOffset, runCount * clusterSize, physLba))
        return extents
    }

    /**
     * Streams up to `maxBytes` of an exFAT file strictly READ-ONLY while computing its SHA-256 digest.
     */
    fun streamFileReadOnly(
        info: ExFatVolumeInfo,
        firstCluster: Long,
        fileSizeBytes: Long,
        noFatChain: Boolean,
        outputStream: OutputStream,
        maxBytes: Long = Long.MAX_VALUE,
        isPaused: () -> Boolean = { false },
        shouldAbort: () -> Boolean = { false },
        onProgress: (Long) -> Unit = {}
    ): Result<String> {
        val targetBytes = min(fileSizeBytes, maxBytes).coerceAtLeast(0L)
        if (targetBytes == 0L) {
            val emptyHash = MessageDigest.getInstance("SHA-256").digest().joinToString("") { "%02x".format(it) }
            return Result.success(emptyHash)
        }
        if (firstCluster < 2L) {
            return Result.failure(IllegalStateException("exFAT file has no allocated clusters."))
        }

        val clusterSize = info.clusterSizeBytes.toLong()
        val neededClusters = ((targetBytes + clusterSize - 1L) / clusterSize).toInt().coerceAtLeast(1)
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        var remaining = targetBytes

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

        // Build contiguous cluster runs so large files stream in 128 KB USB bursts
        val runs: List<Pair<Long, Int>> = if (noFatChain) {
            listOf(firstCluster to neededClusters)
        } else {
            val chain = resolveClusterChain(info, firstCluster, false, targetBytes, neededClusters, shouldAbort)
            if (chain.isEmpty()) return Result.failure(IllegalStateException("Could not resolve exFAT cluster chain."))
            val grouped = mutableListOf<Pair<Long, Int>>()
            var start = chain[0]
            var count = 1
            for (i in 1 until chain.size) {
                if (chain[i] == start + count) count++
                else {
                    grouped.add(start to count)
                    start = chain[i]
                    count = 1
                }
            }
            grouped.add(start to count)
            grouped
        }

        val maxBurstBytes = 128 * 1024
        val maxBurstClusters = (maxBurstBytes / info.clusterSizeBytes).coerceAtLeast(1)

        for ((runStart, runLen) in runs) {
            var curCluster = runStart
            var leftInRun = runLen
            while (leftInRun > 0 && remaining > 0L) {
                if (waitWhilePausedOrAbort()) {
                    return Result.failure(IllegalStateException("USB disconnected — exFAT read paused cleanly."))
                }
                val burstClusters = min(leftInRun, maxBurstClusters)
                val chunk = readClustersBurst(info, curCluster, burstClusters)
                    ?: return Result.failure(IllegalStateException("USB read interrupted while streaming exFAT file."))
                val toWrite = min(remaining, chunk.size.toLong()).toInt()
                outputStream.write(chunk, 0, toWrite)
                digest.update(chunk, 0, toWrite)
                written += toWrite
                remaining -= toWrite
                curCluster += burstClusters
                leftInRun -= burstClusters
                onProgress(written)
            }
            if (remaining <= 0L) break
        }

        if (written != targetBytes) {
            return Result.failure(IllegalStateException("exFAT file read ended early ($written of $targetBytes bytes)."))
        }
        outputStream.flush()
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        return Result.success(sha256)
    }

    private fun readVolumeLabel(info: ExFatVolumeInfo): String? {
        val rootBytes = readCluster(info, info.rootDirFirstCluster) ?: return null
        var off = 0
        while (off + 32 <= rootBytes.size) {
            val type = rootBytes[off].toInt() and 0xFF
            if (type == ENTRY_END_OF_DIR) break
            if (type == ENTRY_VOLUME_LABEL) {
                val charCount = (rootBytes[off + 1].toInt() and 0xFF).coerceIn(0, 11)
                if (charCount == 0) return null
                val le = ByteBuffer.wrap(rootBytes, off + 2, charCount * 2).slice().order(ByteOrder.LITTLE_ENDIAN)
                val sb = StringBuilder(charCount)
                for (i in 0 until charCount) {
                    sb.append((le.getShort(i * 2).toInt() and 0xFFFF).toChar())
                }
                return sb.toString().trim().takeIf { it.isNotBlank() }
            }
            off += 32
        }
        return null
    }

    private fun resolveClusterChain(
        info: ExFatVolumeInfo,
        firstCluster: Long,
        noFatChain: Boolean,
        expectedSizeBytes: Long,
        maxClusters: Int,
        shouldAbort: () -> Boolean
    ): List<Long> {
        if (firstCluster < 2L) return emptyList()
        val limit = min(maxClusters, MAX_CHAIN_CLUSTERS)
        if (noFatChain) {
            val needed = ((expectedSizeBytes + info.clusterSizeBytes - 1L) / info.clusterSizeBytes)
                .toInt().coerceIn(1, limit)
            return List(needed) { firstCluster + it }
        }
        val out = ArrayList<Long>(min(limit, 64))
        var cur = firstCluster
        val visited = HashSet<Long>()
        while (cur >= 2L && cur < info.clusterCount + 2L && out.size < limit && !shouldAbort()) {
            if (!visited.add(cur)) break
            out.add(cur)
            val next = readFatEntry(info, cur) ?: break
            if (next >= 0xFFFFFFF8L || next < 2L) break
            cur = next
        }
        return out
    }

    private fun readFatEntry(info: ExFatVolumeInfo, cluster: Long): Long? {
        val byteOffset = cluster * 4L
        val fatSectorIndex = byteOffset / info.bytesPerSector
        val offsetInSector = (byteOffset % info.bytesPerSector).toInt()
        val relPartSector = info.fatOffsetSectors + fatSectorIndex
        val logicalSectorsPerFatSector = (info.bytesPerSector / logicalBlockSize).coerceAtLeast(1)
        val relLogicalSector = (relPartSector * info.bytesPerSector) / logicalBlockSize

        val sectorData = fatSectorCache[relLogicalSector] ?: run {
            val fetched = readPartitionSectors(relLogicalSector, logicalSectorsPerFatSector, logicalBlockSize)
                ?: return null
            fatSectorCache[relLogicalSector] = fetched
            fetched
        }
        if (offsetInSector + 4 > sectorData.size) return null
        return ByteBuffer.wrap(sectorData, offsetInSector, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    }

    private fun clusterToPartitionSector(info: ExFatVolumeInfo, cluster: Long): Long {
        return info.clusterHeapOffsetSectors + (cluster - 2L) * info.sectorsPerCluster.toLong()
    }

    private fun readCluster(info: ExFatVolumeInfo, cluster: Long): ByteArray? {
        return readClustersBurst(info, cluster, 1)
    }

    private fun readClustersBurst(info: ExFatVolumeInfo, startCluster: Long, clusterCount: Int): ByteArray? {
        if (startCluster < 2L || clusterCount <= 0) return null
        val relExFatSector = clusterToPartitionSector(info, startCluster)
        val relLogicalSector = (relExFatSector * info.bytesPerSector) / logicalBlockSize
        val totalBytes = clusterCount.toLong() * info.clusterSizeBytes.toLong()
        val logicalSectors = (totalBytes / logicalBlockSize).toInt().coerceAtLeast(1)
        return readPartitionSectors(relLogicalSector, logicalSectors, logicalBlockSize)
    }

    private fun decodeExFatTimestamp(dosDateTime: Int, tenMsIncrement: Int): Long {
        if (dosDateTime == 0) return 0L
        val seconds = (dosDateTime and 0x1F) * 2 + (tenMsIncrement / 100)
        val minutes = (dosDateTime ushr 5) and 0x3F
        val hours = (dosDateTime ushr 11) and 0x1F
        val day = ((dosDateTime ushr 16) and 0x1F).coerceIn(1, 31)
        val month = ((dosDateTime ushr 21) and 0x0F).coerceIn(1, 12)
        val year = 1980 + ((dosDateTime ushr 25) and 0x7F)
        val cal = Calendar.getInstance(TimeZone.getDefault())
        cal.set(year, month - 1, day, hours.coerceIn(0, 23), minutes.coerceIn(0, 59), seconds.coerceIn(0, 59))
        cal.set(Calendar.MILLISECOND, (tenMsIncrement % 100) * 10)
        return cal.timeInMillis
    }
}
