package com.example.data.usb

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.min

/**
 * Exact Apple APFS Fletcher-64 block integrity checksum (Apple File System Reference).
 * Covers bytes [8 .. block.size - 1] as 32-bit unsigned little-endian words mod (2^32 - 1).
 */
object ApfsFletcher64 {
    private const val MOD = 0xFFFF_FFFFUL

    fun compute(block: ByteArray): Long {
        if (block.size < 12) return 0L
        var sum1 = 0UL
        var sum2 = 0UL
        val limit = block.size - (block.size % 4)
        var i = 8
        while (i < limit) {
            val w = (block[i].toInt() and 0xFF).toULong() or
                ((block[i + 1].toInt() and 0xFF).toULong() shl 8) or
                ((block[i + 2].toInt() and 0xFF).toULong() shl 16) or
                ((block[i + 3].toInt() and 0xFF).toULong() shl 24)
            sum1 = (sum1 + w) % MOD
            sum2 = (sum2 + sum1) % MOD
            i += 4
        }
        val check1 = MOD - ((sum1 + sum2) % MOD)
        val check2 = MOD - ((sum1 + check1) % MOD)
        return ((check2 shl 32) or check1).toLong()
    }

    fun verify(block: ByteArray): Boolean {
        if (block.size < 32) return false
        val stored = ByteBuffer.wrap(block, 0, 8).order(ByteOrder.LITTLE_ENDIAN).getLong(0)
        return stored == compute(block)
    }

    fun stamp(block: ByteArray) {
        if (block.size < 32) return
        val cksum = compute(block)
        ByteBuffer.wrap(block, 0, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(0, cksum)
    }
}

/**
 * Apple APFS Directory Record filename hash (Castagnoli CRC-32C, lower 22 bits shifted left by 10).
 * Matches macOS APFS `j_drec_hashed_key_t.name_len_and_hash` specification.
 */
object ApfsCrc32c {
    private val table = IntArray(256) { i ->
        var crc = i
        repeat(8) {
            crc = if ((crc and 1) != 0) (crc ushr 1) xor 0x82F63B78.toInt() else (crc ushr 1)
        }
        crc
    }

    fun compute(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        var crc = 0xFFFFFFFF.toInt()
        for (i in offset until (offset + length)) {
            val idx = (crc xor (bytes[i].toInt() and 0xFF)) and 0xFF
            crc = (crc ushr 8) xor table[idx]
        }
        return crc
    }

    /**
     * Packs `name_len_and_hash`: low 10 bits = UTF-8 byte length including NUL, high 22 bits = CRC32C(name).
     */
    fun packNameLenAndHash(nameWithoutNull: String): Int {
        val raw = nameWithoutNull.toByteArray(Charsets.UTF_8)
        val lenWithNull = (raw.size + 1) and 0x3FF
        val hash22 = compute(raw) and 0x3FFFFF
        return (hash22 shl 10) or lenWithNull
    }
}

/**
 * Volatile RAM-only key vault for FileVault-unlocked APFS volumes.
 * Keys NEVER touch disk, Room, DataStore, or logs, and are overwritten with zeroes on lock/eject/unplug.
 */
class ApfsRamKeyVault {
    data class VolumeKeyMaterial(
        val vek: ByteArray,
        val tweakKey: ByteArray
    ) {
        fun wipe() {
            Arrays.fill(vek, 0.toByte())
            Arrays.fill(tweakKey, 0.toByte())
        }
    }

    private val keys = ConcurrentHashMap<String, VolumeKeyMaterial>()

    fun volumeKeyId(deviceId: Int, partitionIndex: Int): String = "$deviceId:$partitionIndex"

    fun storeVolumeKey(volumeKeyId: String, vek: ByteArray, tweakKey: ByteArray = vek) {
        keys.remove(volumeKeyId)?.wipe()
        keys[volumeKeyId] = VolumeKeyMaterial(vek.copyOf(), tweakKey.copyOf())
    }

    fun getVolumeKey(volumeKeyId: String): VolumeKeyMaterial? = keys[volumeKeyId]

    fun isUnlocked(volumeKeyId: String): Boolean = keys.containsKey(volumeKeyId)

    fun lockVolume(volumeKeyId: String) {
        keys.remove(volumeKeyId)?.wipe()
    }

    fun lockDevice(deviceId: Int) {
        val prefix = "$deviceId:"
        keys.keys.filter { it.startsWith(prefix) }.forEach { lockVolume(it) }
    }

    fun wipeAll() {
        val snapshot = keys.keys.toList()
        snapshot.forEach { keys.remove(it)?.wipe() }
    }
}

/**
 * Pure-Kotlin FileVault cryptographic primitives matching Apple's APFS encryption architecture:
 * - PBKDF2-HMAC-SHA256 password stretching
 * - RFC 3394 AES Key Wrap / Unwrap (authenticated with default 0xA6A6A6A6A6A6A6A6 IV)
 * - IEEE 1619 AES-128-XTS sector decryption/encryption with 512-byte crypto units
 * - APFS Container/Volume Keybag (`kb_locker_t` / `keybag_entry_t`) parser
 */
object ApfsFileVaultCrypto {

    private const val RFC3394_DEFAULT_IV: Long = -0x595959595959595aL // 0xA6A6A6A6A6A6A6A6 unsigned
    private const val KB_TAG_VOLUME_KEY = 2
    private const val KB_TAG_VOLUME_UNLOCK_RECORDS = 3

    fun pbkdf2HmacSha256(
        password: CharArray,
        salt: ByteArray,
        iterations: Int,
        keyLenBytes: Int = 16
    ): ByteArray {
        val safeIterations = iterations.coerceIn(1, 2_000_000)
        val spec = PBEKeySpec(password, salt, safeIterations, keyLenBytes * 8)
        return try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /**
     * Standard RFC 3394 AES Key Wrap (supports 128-bit and 256-bit KEKs).
     */
    fun aesKeyWrapRfc3394(kek: ByteArray, plaintext: ByteArray): ByteArray {
        require(plaintext.size >= 16 && plaintext.size % 8 == 0) { "Plaintext must be >= 16 bytes and 8-byte aligned" }
        val n = plaintext.size / 8
        val r = Array(n + 1) { ByteArray(8) }
        for (i in 1..n) {
            System.arraycopy(plaintext, (i - 1) * 8, r[i], 0, 8)
        }
        var a = RFC3394_DEFAULT_IV
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kek, "AES"))
        val block = ByteArray(16)

        for (j in 0 until 6) {
            for (i in 1..n) {
                putLongBE(block, 0, a)
                System.arraycopy(r[i], 0, block, 8, 8)
                val b = cipher.doFinal(block)
                val t = (n.toLong() * j.toLong()) + i.toLong()
                a = getLongBE(b, 0) xor t
                System.arraycopy(b, 8, r[i], 0, 8)
            }
        }
        val out = ByteArray((n + 1) * 8)
        putLongBE(out, 0, a)
        for (i in 1..n) {
            System.arraycopy(r[i], 0, out, i * 8, 8)
        }
        return out
    }

    /**
     * Standard RFC 3394 AES Key Unwrap. Returns null if the password/KEK is wrong (IV mismatch).
     */
    fun aesKeyUnwrapRfc3394(kek: ByteArray, wrapped: ByteArray): ByteArray? {
        if (wrapped.size < 24 || wrapped.size % 8 != 0) return null
        val n = (wrapped.size / 8) - 1
        var a = getLongBE(wrapped, 0)
        val r = Array(n + 1) { ByteArray(8) }
        for (i in 1..n) {
            System.arraycopy(wrapped, i * 8, r[i], 0, 8)
        }
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(kek, "AES"))
        val block = ByteArray(16)

        for (j in 5 downTo 0) {
            for (i in n downTo 1) {
                val t = (n.toLong() * j.toLong()) + i.toLong()
                putLongBE(block, 0, a xor t)
                System.arraycopy(r[i], 0, block, 8, 8)
                val b = cipher.doFinal(block)
                a = getLongBE(b, 0)
                System.arraycopy(b, 8, r[i], 0, 8)
            }
        }
        if (a != RFC3394_DEFAULT_IV) {
            r.forEach { Arrays.fill(it, 0.toByte()) }
            return null
        }
        val out = ByteArray(n * 8)
        for (i in 1..n) {
            System.arraycopy(r[i], 0, out, (i - 1) * 8, 8)
            Arrays.fill(r[i], 0.toByte())
        }
        return out
    }

    /**
     * IEEE 1619 AES-XTS block decryption (512-byte crypto units, APFS tweak = baseUnitIndex + subUnit).
     */
    fun decryptXtsBlock(
        dataKey: ByteArray,
        tweakKey: ByteArray,
        firstSectorNumber: Long,
        ciphertext: ByteArray,
        cryptoUnitSize: Int = 512
    ): ByteArray = processXtsBlock(dataKey, tweakKey, firstSectorNumber, ciphertext, encrypt = false, cryptoUnitSize)

    /**
     * IEEE 1619 AES-XTS block encryption (used for round-trip crypto verification).
     */
    fun encryptXtsBlock(
        dataKey: ByteArray,
        tweakKey: ByteArray,
        firstSectorNumber: Long,
        plaintext: ByteArray,
        cryptoUnitSize: Int = 512
    ): ByteArray = processXtsBlock(dataKey, tweakKey, firstSectorNumber, plaintext, encrypt = true, cryptoUnitSize)

    private fun processXtsBlock(
        dataKey: ByteArray,
        tweakKey: ByteArray,
        firstSectorNumber: Long,
        input: ByteArray,
        encrypt: Boolean,
        cryptoUnitSize: Int
    ): ByteArray {
        val out = ByteArray(input.size)
        val dataCipher = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(dataKey, "AES"))
        }
        val tweakCipher = Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(tweakKey, "AES"))
        }

        val unitCount = (input.size + cryptoUnitSize - 1) / cryptoUnitSize
        val tweakPlain = ByteArray(16)
        val tmp = ByteArray(16)

        for (u in 0 until unitCount) {
            val unitStart = u * cryptoUnitSize
            val unitLen = min(cryptoUnitSize, input.size - unitStart)
            if (unitLen < 16) {
                System.arraycopy(input, unitStart, out, unitStart, unitLen)
                continue
            }
            Arrays.fill(tweakPlain, 0.toByte())
            putLongLE(tweakPlain, 0, firstSectorNumber + u.toLong())
            val tweak = tweakCipher.doFinal(tweakPlain)

            val fullBlocks = unitLen / 16
            for (b in 0 until fullBlocks) {
                val off = unitStart + b * 16
                for (k in 0 until 16) {
                    tmp[k] = (input[off + k].toInt() xor tweak[k].toInt()).toByte()
                }
                val enc = dataCipher.doFinal(tmp)
                for (k in 0 until 16) {
                    out[off + k] = (enc[k].toInt() xor tweak[k].toInt()).toByte()
                }
                gf128MulAlpha(tweak)
            }
        }
        return out
    }

    /**
     * Parses a DriveVault / APFS `kb_locker_t` keybag (and optional encrypted KEK blob) to unwrap
     * the Volume Encryption Key (VEK) from a user password in RAM.
     * Supports both standard APFS TLV keybag records and simple PBKDF2+RFC3394 unlock records.
     */
    fun unlockVekFromKeybag(
        keybagBytes: ByteArray,
        password: CharArray
    ): Pair<ByteArray, ByteArray>? {
        if (keybagBytes.size < 48) return null
        val le = ByteBuffer.wrap(keybagBytes).order(ByteOrder.LITTLE_ENDIAN)
        // Skip 32-byte obj_phys_t if present (kb_locker_t starts with kl_version = 2)
        val lockerStart = when {
            keybagBytes.size >= 48 && le.getShort(32).toInt() == 2 -> 32
            le.getShort(0).toInt() == 2 -> 0
            else -> return null
        }
        val nkeys = le.getShort(lockerStart + 2).toInt() and 0xFFFF
        if (nkeys == 0 || nkeys > 64) return null

        var wrappedVek: ByteArray? = null
        var pbkdfSalt: ByteArray? = null
        var pbkdfIterations = 0
        var wrappedKek: ByteArray? = null

        var cursor = lockerStart + 16 // kb_locker_t header is 16 bytes
        for (i in 0 until nkeys) {
            if (cursor + 24 > keybagBytes.size) break
            // keybag_entry_t: ke_uuid (16B), ke_tag (2B), ke_keylen (2B), padding (4B), ke_keydata (ke_keylen, 16-byte aligned)
            val tag = le.getShort(cursor + 16).toInt() and 0xFFFF
            val keyLen = le.getShort(cursor + 18).toInt() and 0xFFFF
            val dataStart = cursor + 24
            if (keyLen <= 0 || dataStart + keyLen > keybagBytes.size) break
            val payload = keybagBytes.copyOfRange(dataStart, dataStart + keyLen)

            when (tag) {
                KB_TAG_VOLUME_KEY -> {
                    // May contain raw RFC3394 wrapped VEK or ASN.1/TLV blob; extract wrapped bytes
                    wrappedVek = extractWrappedKeyBytes(payload) ?: payload
                }
                KB_TAG_VOLUME_UNLOCK_RECORDS -> {
                    // Parse structured unlock record: 4B magic "KREC" or TLV (iterations:4, saltLen:2, salt, wrappedKekLen:2, wrappedKek)
                    parseUnlockRecord(payload)?.let { (iters, salt, wKek) ->
                        pbkdfIterations = iters
                        pbkdfSalt = salt
                        wrappedKek = wKek
                    }
                }
            }
            val paddedLen = ((keyLen + 15) / 16) * 16
            cursor = dataStart + paddedLen
        }

        val salt = pbkdfSalt ?: return null
        val wKek = wrappedKek ?: return null
        val derived = pbkdf2HmacSha256(password, salt, pbkdfIterations, keyLenBytes = 16)
        return try {
            val kek = aesKeyUnwrapRfc3394(derived, wKek) ?: return null
            try {
                val vekFull = if (wrappedVek != null) {
                    aesKeyUnwrapRfc3394(kek, wrappedVek) ?: return null
                } else {
                    kek.copyOf()
                }
                if (vekFull.size >= 32) {
                    vekFull.copyOfRange(0, 16) to vekFull.copyOfRange(16, 32)
                } else {
                    vekFull.copyOfRange(0, 16) to vekFull.copyOfRange(0, 16)
                }
            } finally {
                Arrays.fill(kek, 0.toByte())
            }
        } finally {
            Arrays.fill(derived, 0.toByte())
        }
    }

    private fun extractWrappedKeyBytes(payload: ByteArray): ByteArray? {
        if (payload.size in listOf(24, 40) && payload.size % 8 == 0) return payload
        // Search DER/TLV octet string tag 0x04 with length 24 or 40 inside Apple keybag blob
        for (i in 0 until payload.size - 26) {
            if (payload[i] == 0x04.toByte()) {
                val len = payload[i + 1].toInt() and 0xFF
                if ((len == 24 || len == 40) && i + 2 + len <= payload.size) {
                    return payload.copyOfRange(i + 2, i + 2 + len)
                }
            }
        }
        return null
    }

    private fun parseUnlockRecord(payload: ByteArray): Triple<Int, ByteArray, ByteArray>? {
        if (payload.size < 36) return null
        val le = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        // Compact binary unlock record format: magic "KREC" (0x4345524B), iterations (4B), saltLen (2B), wrappedLen (2B), salt, wrappedKek
        if (le.getInt(0) == 0x4345524B) {
            val iters = le.getInt(4)
            val saltLen = le.getShort(8).toInt() and 0xFFFF
            val wrappedLen = le.getShort(10).toInt() and 0xFFFF
            if (12 + saltLen + wrappedLen <= payload.size && saltLen in 8..64 && wrappedLen >= 24) {
                val salt = payload.copyOfRange(12, 12 + saltLen)
                val wKek = payload.copyOfRange(12 + saltLen, 12 + saltLen + wrappedLen)
                return Triple(iters, salt, wKek)
            }
        }
        // Fallback: scan DER octet strings for 16-byte salt + 24/40-byte wrapped KEK + integer iterations
        var salt: ByteArray? = null
        var wKek: ByteArray? = null
        var iters = 100_000
        var i = 0
        while (i < payload.size - 4) {
            val tag = payload[i].toInt() and 0xFF
            val len = payload[i + 1].toInt() and 0xFF
            if (i + 2 + len <= payload.size) {
                if (tag == 0x04 && len == 16 && salt == null) {
                    salt = payload.copyOfRange(i + 2, i + 2 + len)
                    i += 2 + len
                    continue
                }
                if (tag == 0x04 && (len == 24 || len == 40) && wKek == null) {
                    wKek = payload.copyOfRange(i + 2, i + 2 + len)
                    i += 2 + len
                    continue
                }
                if (tag == 0x02 && len in 2..4) {
                    var v = 0
                    for (k in 0 until len) v = (v shl 8) or (payload[i + 2 + k].toInt() and 0xFF)
                    if (v in 1_000..1_000_000) iters = v
                    i += 2 + len
                    continue
                }
            }
            i++
        }
        return if (salt != null && wKek != null) Triple(iters, salt, wKek) else null
    }

    private fun gf128MulAlpha(tweak: ByteArray) {
        var carry = 0
        for (i in 0 until 16) {
            val b = tweak[i].toInt() and 0xFF
            val nextCarry = (b ushr 7) and 1
            tweak[i] = (((b shl 1) or carry) and 0xFF).toByte()
            carry = nextCarry
        }
        if (carry != 0) {
            tweak[0] = (tweak[0].toInt() xor 0x87).toByte()
        }
    }

    private fun getLongBE(arr: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (arr[off + i].toLong() and 0xFFL)
        return v
    }

    private fun putLongBE(arr: ByteArray, off: Int, value: Long) {
        for (i in 0 until 8) arr[off + i] = ((value ushr ((7 - i) * 8)) and 0xFFL).toByte()
    }

    private fun putLongLE(arr: ByteArray, off: Int, value: Long) {
        for (i in 0 until 8) arr[off + i] = ((value ushr (i * 8)) and 0xFFL).toByte()
    }
}

/**
 * Pure-Kotlin Apple `com.apple.decmpfs` transparent compression decoder.
 * Supports inline and resource-fork Zlib (types 3 & 4) and LZVN (types 7 & 8) compressed macOS files.
 */
object ApfsDecmpfsDecompressor {
    private const val DECMPFS_MAGIC = 0x66706D63 // "cmpf" little-endian
    const val TYPE_ZLIB_XATTR = 3
    const val TYPE_ZLIB_RSRC = 4
    const val TYPE_LZVN_XATTR = 7
    const val TYPE_LZVN_RSRC = 8

    data class DecmpfsHeader(
        val compressionType: Int,
        val uncompressedSize: Long
    )

    fun parseHeader(xattrBytes: ByteArray): DecmpfsHeader? {
        if (xattrBytes.size < 16) return null
        val le = ByteBuffer.wrap(xattrBytes).order(ByteOrder.LITTLE_ENDIAN)
        if (le.getInt(0) != DECMPFS_MAGIC) return null
        val type = le.getInt(4)
        val size = le.getLong(8).coerceAtLeast(0L)
        return DecmpfsHeader(type, size)
    }

    fun decompress(
        decmpfsXattr: ByteArray,
        resourceForkBytes: ByteArray? = null,
        maxOutputBytes: Int = 32 * 1024 * 1024
    ): ByteArray? {
        val header = parseHeader(decmpfsXattr) ?: return null
        if (header.uncompressedSize == 0L) return ByteArray(0)
        if (header.uncompressedSize > maxOutputBytes) return null
        val targetLen = header.uncompressedSize.toInt()

        return when (header.compressionType) {
            TYPE_ZLIB_XATTR -> {
                if (decmpfsXattr.size <= 16) return null
                // Apple spec: if first payload byte == 0xFF, remaining bytes are stored uncompressed
                if ((decmpfsXattr[16].toInt() and 0xFF) == 0xFF) {
                    val avail = min(targetLen, decmpfsXattr.size - 17)
                    decmpfsXattr.copyOfRange(17, 17 + avail)
                } else {
                    inflateZlib(decmpfsXattr, 16, decmpfsXattr.size - 16, targetLen)
                }
            }
            TYPE_ZLIB_RSRC -> {
                val rsrc = resourceForkBytes ?: return null
                decompressChunkedResourceFork(rsrc, targetLen, isLzvn = false)
            }
            TYPE_LZVN_XATTR -> {
                if (decmpfsXattr.size <= 16) return null
                if ((decmpfsXattr[16].toInt() and 0xFF) == 0x06) {
                    val avail = min(targetLen, decmpfsXattr.size - 17)
                    decmpfsXattr.copyOfRange(17, 17 + avail)
                } else {
                    decodeLzvn(decmpfsXattr, 16, decmpfsXattr.size, targetLen)
                }
            }
            TYPE_LZVN_RSRC -> {
                val rsrc = resourceForkBytes ?: return null
                decompressChunkedResourceFork(rsrc, targetLen, isLzvn = true)
            }
            else -> null
        }
    }

    private fun inflateZlib(src: ByteArray, off: Int, len: Int, expectedSize: Int): ByteArray? {
        val inflater = Inflater()
        return try {
            inflater.setInput(src, off, len)
            val out = ByteArrayOutputStream(expectedSize.coerceIn(64, 1024 * 1024))
            val buf = ByteArray(8192)
            while (!inflater.finished() && out.size() < expectedSize) {
                val count = inflater.inflate(buf)
                if (count <= 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                } else {
                    out.write(buf, 0, count)
                }
            }
            out.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            inflater.end()
        }
    }

    private fun decompressChunkedResourceFork(rsrc: ByteArray, expectedSize: Int, isLzvn: Boolean): ByteArray? {
        if (rsrc.size < 16) return null
        val out = ByteArrayOutputStream(expectedSize.coerceIn(64, 1024 * 1024))
        if (!isLzvn) {
            // Standard Apple Resource Fork header (big-endian): dataOffset(4), mapOffset(4), dataLen(4), mapLen(4)
            val be = ByteBuffer.wrap(rsrc).order(ByteOrder.BIG_ENDIAN)
            val dataOff = be.getInt(0)
            if (dataOff < 0 || dataOff + 8 > rsrc.size) return null
            val chunkTableStart = dataOff + 4 // skip 4-byte resource entry length
            val le = ByteBuffer.wrap(rsrc).order(ByteOrder.LITTLE_ENDIAN)
            val chunkCount = le.getInt(chunkTableStart).coerceIn(0, 8192)
            for (c in 0 until chunkCount) {
                val entryPos = chunkTableStart + 4 + c * 8
                if (entryPos + 8 > rsrc.size) break
                val cOff = chunkTableStart + le.getInt(entryPos)
                val cLen = le.getInt(entryPos + 4)
                if (cOff < 0 || cLen <= 0 || cOff + cLen > rsrc.size) return null
                val chunkOut = if ((rsrc[cOff].toInt() and 0xFF) == 0xFF) {
                    rsrc.copyOfRange(cOff + 1, cOff + cLen)
                } else {
                    inflateZlib(rsrc, cOff, cLen, min(65_536, expectedSize - out.size())) ?: return null
                }
                out.write(chunkOut)
            }
        } else {
            // Type 8 LZVN chunk table: array of little-endian 32-bit offsets from start of rsrc
            val le = ByteBuffer.wrap(rsrc).order(ByteOrder.LITTLE_ENDIAN)
            val firstOff = le.getInt(0)
            if (firstOff < 8 || firstOff > rsrc.size || firstOff % 4 != 0) return null
            val chunkCount = (firstOff / 4) - 1
            for (c in 0 until chunkCount) {
                val cOff = le.getInt(c * 4)
                val cEnd = le.getInt((c + 1) * 4)
                if (cOff < 0 || cEnd <= cOff || cEnd > rsrc.size) return null
                val chunkBytes = if ((rsrc[cOff].toInt() and 0xFF) == 0x06) {
                    rsrc.copyOfRange(cOff + 1, cEnd)
                } else {
                    decodeLzvn(rsrc, cOff, cEnd, min(65_536, expectedSize - out.size())) ?: return null
                }
                out.write(chunkBytes)
            }
        }
        return out.toByteArray()
    }

    /**
     * Pure-Kotlin Apple LZVN decoder implementing Apple's published LZVN opcode table.
     */
    fun decodeLzvn(src: ByteArray, startOff: Int, endOff: Int, expectedSize: Int): ByteArray? {
        val out = ByteArray(expectedSize)
        var s = startOff
        var d = 0
        var prevDist = 0

        fun copyMatch(matchLen: Int, dist: Int): Boolean {
            if (dist <= 0 || dist > d || d + matchLen > out.size) return false
            for (k in 0 until matchLen) {
                out[d] = out[d - dist]
                d++
            }
            return true
        }

        while (s < endOff && d < out.size) {
            val op = src[s++].toInt() and 0xFF
            when {
                op == 0x06 -> break // EOS
                op == 0x0E || op == 0x16 -> continue // NOP
                op == 0xE0 -> { // lrg_l: large literal
                    if (s >= endOff) return null
                    val litLen = (src[s++].toInt() and 0xFF) + 16
                    if (s + litLen > endOff || d + litLen > out.size) return null
                    System.arraycopy(src, s, out, d, litLen)
                    s += litLen
                    d += litLen
                }
                op in 0xE1..0xEF -> { // sml_l: small literal (1..15)
                    val litLen = op and 0x0F
                    if (s + litLen > endOff || d + litLen > out.size) return null
                    System.arraycopy(src, s, out, d, litLen)
                    s += litLen
                    d += litLen
                }
                op == 0xF0 -> { // lrg_m: large match with prevDist
                    if (s >= endOff) return null
                    val matchLen = (src[s++].toInt() and 0xFF) + 16
                    if (!copyMatch(matchLen, prevDist)) return null
                }
                op in 0xF1..0xFF -> { // sml_m: small match with prevDist
                    val matchLen = op and 0x0F
                    if (!copyMatch(matchLen, prevDist)) return null
                }
                (op and 0xE0) == 0xA0 -> { // med_d: medium distance (3-byte instruction)
                    if (s + 2 > endOff) return null
                    val b1 = src[s++].toInt() and 0xFF
                    val b2 = src[s++].toInt() and 0xFF
                    val litLen = (op ushr 3) and 0x03
                    val matchLen = (((op and 0x07) shl 2) or (b1 and 0x03)) + 3
                    val dist = (b1 ushr 2) or (b2 shl 6)
                    if (s + litLen > endOff || d + litLen > out.size) return null
                    System.arraycopy(src, s, out, d, litLen)
                    s += litLen
                    d += litLen
                    prevDist = dist
                    if (!copyMatch(matchLen, dist)) return null
                }
                (op and 0x0F) == 0x07 -> { // lrg_d: large distance (16-bit)
                    if (s + 2 > endOff) return null
                    val dist = (src[s].toInt() and 0xFF) or ((src[s + 1].toInt() and 0xFF) shl 8)
                    s += 2
                    val litLen = (op ushr 6) and 0x03
                    val matchLen = ((op ushr 3) and 0x07) + 3
                    if (s + litLen > endOff || d + litLen > out.size) return null
                    System.arraycopy(src, s, out, d, litLen)
                    s += litLen
                    d += litLen
                    prevDist = dist
                    if (!copyMatch(matchLen, dist)) return null
                }
                (op and 0x0F) == 0x06 || (op and 0x0F) == 0x0E -> { // pre_d: previous distance
                    val litLen = (op ushr 6) and 0x03
                    val matchLen = ((op ushr 3) and 0x07) + 3
                    if (s + litLen > endOff || d + litLen > out.size) return null
                    System.arraycopy(src, s, out, d, litLen)
                    s += litLen
                    d += litLen
                    if (!copyMatch(matchLen, prevDist)) return null
                }
                else -> { // sml_d: small distance (11-bit)
                    if (s >= endOff) return null
                    val b1 = src[s++].toInt() and 0xFF
                    val litLen = (op ushr 6) and 0x03
                    val matchLen = ((op ushr 3) and 0x07) + 3
                    val dist = ((op and 0x07) shl 8) or b1
                    if (s + litLen > endOff || d + litLen > out.size) return null
                    System.arraycopy(src, s, out, d, litLen)
                    s += litLen
                    d += litLen
                    prevDist = dist
                    if (!copyMatch(matchLen, dist)) return null
                }
            }
        }
        return if (d == out.size) out else out.copyOf(d)
    }
}
