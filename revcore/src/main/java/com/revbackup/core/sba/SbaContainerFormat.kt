package com.revbackup.core.sba

import org.json.JSONArray
import org.json.JSONObject

/**
 * Exact SBA1 / SBA2 container format constants, presets, and enums
 * derived from the real Swift Backup v5.1.1 sample (`gg.altare.verify.dat`).
 *
 * All multi-byte integers across SBA1, SAE1, SAI1, and SAF1 are BIG-ENDIAN.
 */
object SbaContainerFormat {
    const val MAGIC_FILE = "SBA1"
    const val MAGIC_ENTRY = "SAE1"
    const val MAGIC_INDEX = "SAI1"
    const val MAGIC_FOOTER = "SAF1"

    val MAGIC_FILE_BYTES: ByteArray = MAGIC_FILE.toByteArray(Charsets.US_ASCII)
    val MAGIC_ENTRY_BYTES: ByteArray = MAGIC_ENTRY.toByteArray(Charsets.US_ASCII)
    val MAGIC_INDEX_BYTES: ByteArray = MAGIC_INDEX.toByteArray(Charsets.US_ASCII)
    val MAGIC_FOOTER_BYTES: ByteArray = MAGIC_FOOTER.toByteArray(Charsets.US_ASCII)
    val APK_ZIP_MAGIC_BYTES: ByteArray = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

    const val VERSION_2 = 2

    const val HEADER_SIZE_V2 = 144
    const val ENTRY_HEADER_SIZE = 24
    const val INDEX_HEADER_SIZE = 16
    const val INDEX_RECORD_SIZE_V2 = 108
    const val FOOTER_SIZE = 32

    const val INDEX_MAC_OFFSET_V2 = 104
    const val INDEX_MAC_LEN = 32
    const val SALT_LEN = 16
    const val NONCE_SEED_LEN = 16
    const val KEY_CHECK_LEN = 16
    const val AEGIS_TAG_LEN = 16

    // File header flags
    const val FLAG_COMPRESSED = 0x01
    const val FLAG_ENCRYPTED = 0x02

    // Entry header & index flags (observed 0x0017 = compressed | encrypted | tar | chunked)
    const val ENTRY_FLAG_COMPRESSED = 0x01
    const val ENTRY_FLAG_ENCRYPTED = 0x02
    const val ENTRY_FLAG_TAR = 0x04
    const val ENTRY_FLAG_CHUNKED = 0x10

    const val COMP_NONE = 0
    const val COMP_ZSTD = 1

    const val ENC_NONE = 0
    const val ENC_7ZAES = 1
    const val ENC_AES_256_GCM = 2
    const val ENC_GCM_SIV = 3
    const val ENC_AEGIS_256 = 4
    const val ENC_AEGIS_128X2 = 5

    const val KDF_NONE = 0
    const val KDF_ARGON2ID = 1

    const val MIN_CHUNK_SIZE = 4_096
    const val MAX_CHUNK_SIZE = 16 * 1024 * 1024
    const val DEFAULT_CHUNK_SIZE = 1_048_576 // 1 MiB

    const val MIN_ARGON2_ITERS = 1
    const val MAX_ARGON2_ITERS = 100
    const val DEFAULT_ARGON2_ITERS = 3

    const val MIN_ARGON2_MEM_KIB = 16_384
    const val MAX_ARGON2_MEM_KIB = 65_536
    const val DEFAULT_ARGON2_MEM_KIB = 16_384

    const val MIN_ARGON2_PAR = 1
    const val MAX_ARGON2_PAR = 8
    const val DEFAULT_ARGON2_PAR = 1

    const val MIN_KDF_OUT_LEN = 16
    const val MAX_KDF_OUT_LEN = 128
    const val DEFAULT_KDF_OUT_LEN = 32

    const val MAX_ARCHIVE_META_BYTES = 1024 * 1024 // 1 MiB
    const val MAX_LOCAL_METADATA_BYTES = 100 * 1024 // 100 KiB

    const val DOMAIN_AAD = "SBA1-AEGIS256-entry-chunk-aad-v1"
    const val DOMAIN_NONCE = "SBA1-AEGIS256-entry-chunk-nonce-v1"
    const val DOMAIN_KEY_CHECK = "SBA1-AEGIS256-key-check-v1"
    const val DOMAIN_INDEX_MAC = "SBA2-index-mac-key-v1"
    const val DOMAIN_INDEX_META_MAC = "SBA2-index-metadata-mac-v1"

    // Exact part code names per Swift Backup v5.1.1 sample (`<pkg>.<part>`)
    const val PART_APP = "app"
    const val PART_SPLITS = "splits"
    const val PART_LIBS = "libs"
    const val PART_DAT = "dat"
    const val PART_EXTDAT = "extdat"
    const val PART_EXP = "exp"
    const val PART_MED = "med"
    const val PART_EXTRA = "extra"

    const val DAT_ENTRY_CE = "data"
    const val DAT_ENTRY_DE = "data_de"

    const val KIND_APP_DATA = "swiftbackup.app-data"
    const val DEFAULT_APP_ID = "revbackup"

    val VALID_PRIMARY_PARTS = setOf(PART_APP, PART_DAT, PART_EXTDAT, PART_EXP, PART_MED)
    val ALL_PART_CODES = setOf(
        PART_APP, PART_SPLITS, PART_LIBS, PART_DAT,
        PART_EXTDAT, PART_EXP, PART_MED, PART_EXTRA
    )

    fun partFileName(packageName: String, partCode: String): String =
        if (packageName.isNotBlank()) "$packageName.$partCode" else partCode

    fun entryFlags(isCompressed: Boolean, isEncrypted: Boolean, isTar: Boolean = true): Int =
        (if (isCompressed) ENTRY_FLAG_COMPRESSED else 0) or
            (if (isEncrypted) ENTRY_FLAG_ENCRYPTED else 0) or
            (if (isTar) ENTRY_FLAG_TAR else 0) or
            ENTRY_FLAG_CHUNKED

    fun encryptedChunkCount(compressedSize: Long, chunkSize: Int): Int {
        if (compressedSize <= 0L) return 1
        val cs = chunkSize.toLong().coerceAtLeast(1L)
        return ((compressedSize + cs - 1L) / cs).toInt()
    }

    fun buildAppDataMetaJson(
        packageName: String,
        entries: List<String>,
        encrypted: Boolean,
        compressionPreset: CompressionPreset,
        backupCache: Boolean = false,
        includeDeviceProtectedData: Boolean = false,
        dataSize: Long = 0L,
        deDataSize: Long = 0L,
        versionCode: Long = 0L,
        versionName: String = "",
        appId: String = DEFAULT_APP_ID
    ): String = JSONObject().apply {
        put("appId", appId)
        put("backupCache", backupCache)
        put("compressionLevel", compressionPreset.name)
        put("dataSize", dataSize)
        put("deDataSize", deDataSize)
        put("encrypted", encrypted)
        put("entries", JSONArray(entries))
        put("includeDeviceProtectedData", includeDeviceProtectedData)
        put("kind", KIND_APP_DATA)
        put("packageName", packageName)
        put("version", 1)
        put("versionCode", versionCode)
        put("versionName", versionName)
    }.toString()

    // Compression presets per spec
    enum class CompressionPreset(val zstdLevel: Int) {
        NONE(0),
        FASTEST(1),
        FAST(3),
        NORMAL(5),
        MAXIMUM(7),
        ULTRA(9);

        companion object {
            fun fromLevel(level: Int): CompressionPreset =
                entries.firstOrNull { it.zstdLevel == level } ?: FASTEST
        }
    }

    const val ERROR_FOOTER_CRC_MISMATCH = "SBA footer CRC mismatch"
    const val ERROR_INDEX_CRC_MISMATCH = "SBA index CRC mismatch"
    const val ERROR_INDEX_MAC_MISMATCH = "SBA index MAC mismatch"
    const val ERROR_WRONG_PASSWORD = "Wrong password"
}

data class SbaHeader(
    val version: Int,
    val headerSize: Int,
    val flags: Int,
    val creationTimeMs: Long,
    val compressionMethod: Int,
    val zstdLevel: Int,
    val encryptionMethod: Int,
    val kdfId: Int,
    val argon2Iterations: Int,
    val argon2MemoryMiB: Int,
    val saltLen: Int,
    val nonceSeedLen: Int,
    val salt: ByteArray,
    val nonceSeed: ByteArray,
    val keyCheck: ByteArray,
    val chunkSize: Long,
    val argon2MemoryKiB: Int,
    val argon2Parallelism: Int,
    val kdfFlag: Int,
    val kdfOutputLen: Int,
    val indexMacFlag: Int,
    val indexMac: ByteArray
) {
    val isCompressed: Boolean get() = (flags and SbaContainerFormat.FLAG_COMPRESSED) != 0
    val isEncrypted: Boolean get() = (flags and SbaContainerFormat.FLAG_ENCRYPTED) != 0
}

data class SbaIndexRecord(
    val name: String,
    val entryOffset: Long,
    val dataOffset: Long,
    val storedSize: Long,
    val compressedSize: Long,
    val uncompressedSize: Long,
    val entryFlags: Int,
    val totalCount: Long = 0L,
    val dirCount: Long = 0L,
    val fileCount: Long = 0L
)

data class SbaFooter(
    val footerSize: Int,
    val version: Int,
    val indexOffset: Long,
    val indexSize: Long,
    val indexCrc32: Long,
    val footerCrc32: Long
)

data class SbaEntryInput(
    val name: String,
    val data: ByteArray,
    val totalCount: Long = 0L,
    val dirCount: Long = 0L,
    val fileCount: Long = 0L,
    val isTar: Boolean = true
)

data class SbaArchiveContents(
    val header: SbaHeader,
    val archiveMetadata: String,
    val records: List<SbaIndexRecord>,
    val entries: Map<String, ByteArray>,
    val footer: SbaFooter
)
