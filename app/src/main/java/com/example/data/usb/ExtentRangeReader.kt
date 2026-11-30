package com.example.data.usb

import kotlin.math.min

/**
 * Maps a contiguous logical byte range of a file to physical 512/4096-byte disk sectors.
 * When `physicalStartLba < 0L`, the extent represents a sparse zero-filled hole.
 */
data class ByteExtent(
    val logicalOffset: Long,
    val lengthBytes: Long,
    val physicalStartLba: Long
)

/**
 * Pure-Kotlin random-access reader over fragmented APFS or HFS+ file extents with a 128 KB
 * sliding read-ahead window. Enables instant seeking for multi-GB 4K videos, PDFs, and photos
 * directly off a read-only USB-C SSD with zero bytes written to phone storage.
 */
class ExtentRangeReader(
    val fileSizeBytes: Long,
    extents: List<ByteExtent>,
    private val logicalBlockSize: Int,
    private val readSectorsBurst: (startLba: Long, sectorCount: Int) -> ByteArray?,
    private val shouldAbort: () -> Boolean = { false }
) {
    private val sortedExtents: List<ByteExtent> = extents.sortedBy { it.logicalOffset }

    // 128 KB sliding read-ahead window (at 512B/sector = 256 sectors; at 4096B/sector = 32 sectors)
    private val burstSectorCount: Int = (131_072 / logicalBlockSize.coerceAtLeast(512)).coerceIn(8, 256)
    private var cachedStartLba: Long = -1L
    private var cachedBytes: ByteArray? = null

    fun clearWindow() {
        cachedStartLba = -1L
        cachedBytes = null
    }

    /**
     * Reads up to `size` bytes starting at `offset` into `dest[0 until returned]`.
     * Returns 0 at EOF, or -1 if the read was aborted or failed on the USB bus.
     */
    fun readAt(offset: Long, size: Int, dest: ByteArray): Int {
        if (shouldAbort()) return -1
        if (offset < 0L || offset >= fileSizeBytes || size <= 0) return 0

        val targetCount = min(size.toLong(), min(dest.size.toLong(), fileSizeBytes - offset)).toInt()
        if (targetCount <= 0) return 0

        var destPos = 0
        var cursor = offset

        while (destPos < targetCount) {
            if (shouldAbort()) return -1
            val remaining = targetCount - destPos

            // Locate extent covering cursor (or gap before the next extent)
            val extIdx = findExtentIndex(cursor)
            if (extIdx < 0) {
                // Cursor lies in a hole before the next extent or after the last extent
                val nextStart = sortedExtents.firstOrNull { it.logicalOffset > cursor }?.logicalOffset ?: fileSizeBytes
                val holeLen = min(remaining.toLong(), (nextStart - cursor).coerceAtLeast(1L)).toInt()
                java.util.Arrays.fill(dest, destPos, destPos + holeLen, 0.toByte())
                destPos += holeLen
                cursor += holeLen
                continue
            }

            val ext = sortedExtents[extIdx]
            val offsetInExtent = cursor - ext.logicalOffset
            val availInExtent = (ext.lengthBytes - offsetInExtent).coerceAtLeast(0L)
            if (availInExtent <= 0L) {
                // Defensive guard against zero-length extent
                dest[destPos++] = 0
                cursor++
                continue
            }

            val stepBytes = min(remaining.toLong(), availInExtent).toInt()
            if (ext.physicalStartLba < 0L) {
                // Explicit sparse zero extent
                java.util.Arrays.fill(dest, destPos, destPos + stepBytes, 0.toByte())
                destPos += stepBytes
                cursor += stepBytes
                continue
            }

            val sectorOffsetInExtent = offsetInExtent / logicalBlockSize
            val byteOffsetInSector = (offsetInExtent % logicalBlockSize).toInt()
            val targetLba = ext.physicalStartLba + sectorOffsetInExtent

            val window = ensureWindowContains(targetLba, byteOffsetInSector + stepBytes)
                ?: return -1

            val windowByteOffset = ((targetLba - cachedStartLba) * logicalBlockSize + byteOffsetInSector).toInt()
            if (windowByteOffset < 0 || windowByteOffset >= window.size) return -1

            val copyLen = min(stepBytes, window.size - windowByteOffset)
            if (copyLen <= 0) return -1

            System.arraycopy(window, windowByteOffset, dest, destPos, copyLen)
            destPos += copyLen
            cursor += copyLen
        }

        return destPos
    }

    private fun findExtentIndex(logicalPos: Long): Int {
        var lo = 0
        var hi = sortedExtents.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val ext = sortedExtents[mid]
            val end = ext.logicalOffset + ext.lengthBytes
            when {
                logicalPos < ext.logicalOffset -> hi = mid - 1
                logicalPos >= end -> lo = mid + 1
                else -> return mid
            }
        }
        return -1
    }

    private fun ensureWindowContains(lba: Long, minBytesFromLbaStart: Int): ByteArray? {
        val current = cachedBytes
        if (current != null && cachedStartLba >= 0L) {
            val cachedEndLba = cachedStartLba + (current.size / logicalBlockSize)
            if (lba >= cachedStartLba && lba < cachedEndLba) {
                return current
            }
        }
        val sectorsNeeded = ((minBytesFromLbaStart + logicalBlockSize - 1) / logicalBlockSize)
            .coerceIn(1, burstSectorCount)
        val fetchCount = maxOf(sectorsNeeded, burstSectorCount)
        val fetched = readSectorsBurst(lba, fetchCount)
            ?: readSectorsBurst(lba, sectorsNeeded)
            ?: return null
        cachedStartLba = lba
        cachedBytes = fetched
        return fetched
    }
}
