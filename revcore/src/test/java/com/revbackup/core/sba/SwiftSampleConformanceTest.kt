package com.revbackup.core.sba

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile
import kotlin.random.Random

/**
 * Conformance inspector derived from the REAL Swift Backup v5.1.1 sample (`gg.altare.verify`):
 * - All multi-byte fields are BIG-ENDIAN.
 * - `<pkg>.app` is a RAW APK (`PK\x03\x04`).
 * - `<pkg>.dat` is a 144B `SBA1` v2 header (16B keyCheck), 24B `SAE1` + inline UTF-8 entry name,
 *   raw back-to-back AEGIS-256 chunks (NO 4B chunk-length prefix), 16B `SAI1` header + JSON +
 *   per-entry (108B record + inline UTF-8 entry name), and 32B `SAF1` footer with both CRCs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SwiftSampleConformanceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun setUp() {
        SbaTestCryptoBackend.install()
    }

    @After
    fun tearDown() {
        SbaTestCryptoBackend.clear()
    }

    data class FieldDiff(val field: String, val expected: String, val actual: String)

    data class InspectionReport(
        val fileName: String,
        val fileSize: Long,
        val kind: String,
        val fieldTable: String,
        val diffs: List<FieldDiff>,
        val decryptNote: String = ""
    ) {
        fun format(): String = buildString {
            appendLine("=== Swift v5.1.1 Conformance: $fileName ($fileSize bytes, $kind) ===")
            if (fieldTable.isNotEmpty()) append(fieldTable)
            if (decryptNote.isNotEmpty()) appendLine(decryptNote)
            if (diffs.isEmpty()) {
                appendLine("RESULT: PASS (0 field diffs)")
            } else {
                appendLine("RESULT: DIFFS (${diffs.size}):")
                for (d in diffs) {
                    appendLine("  - ${d.field}: expected=${d.expected}, actual=${d.actual}")
                }
            }
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun inspectPartFile(file: File, passphrase: String? = null): InspectionReport {
        if (file.name.endsWith(".app")) {
            val diffs = mutableListOf<FieldDiff>()
            val isZip = SbaLayoutManager.hasApkZipMagic(file)
            if (!isZip) {
                diffs.add(FieldDiff("app.magic", "PK\\x03\\x04 (raw APK)", "not ZIP/APK"))
            }
            val table = buildString {
                appendLine("  [RAW APK] magic=${if (isZip) "504b0304 (PK\\x03\\x04)" else "INVALID"} size=${file.length()}")
            }
            return InspectionReport(file.name, file.length(), "RAW_APK", table, diffs)
        }

        val diffs = mutableListOf<FieldDiff>()
        val table = StringBuilder()
        val fileLen = file.length()
        val minSize = (SbaContainerFormat.HEADER_SIZE_V2 + SbaContainerFormat.FOOTER_SIZE).toLong()
        if (fileLen < minSize) {
            diffs.add(FieldDiff("file.size", ">= $minSize", "$fileLen"))
            return InspectionReport(file.name, fileLen, "SBA1", "", diffs)
        }

        var decryptNote = ""
        RandomAccessFile(file, "r").use { raf ->
            // 1. SAF1 Footer (32B, BIG-ENDIAN)
            val footerBytes = ByteArray(SbaContainerFormat.FOOTER_SIZE)
            raf.seek(fileLen - SbaContainerFormat.FOOTER_SIZE)
            raf.readFully(footerBytes)
            val footerMagic = String(footerBytes, 0, 4, Charsets.US_ASCII)
            val footerSize = SbaCrypto.getBe16(footerBytes, 4)
            val footerVersion = SbaCrypto.getBe16(footerBytes, 6)
            val indexOffset = SbaCrypto.getBe64(footerBytes, 8)
            val indexSize = SbaCrypto.getBe64(footerBytes, 16)
            val storedIndexCrc = SbaCrypto.getBe32(footerBytes, 24).toLong() and 0xFFFF_FFFFL
            val storedFooterCrc = SbaCrypto.getBe32(footerBytes, 28).toLong() and 0xFFFF_FFFFL
            val computedFooterCrc = SbaCrypto.crc32(footerBytes, 0, 28)

            if (footerMagic != SbaContainerFormat.MAGIC_FOOTER) {
                diffs.add(FieldDiff("footer.magic", SbaContainerFormat.MAGIC_FOOTER, footerMagic))
            }
            if (footerSize != SbaContainerFormat.FOOTER_SIZE) {
                diffs.add(FieldDiff("footer.footerSize", "${SbaContainerFormat.FOOTER_SIZE}", "$footerSize"))
            }
            if (footerVersion != SbaContainerFormat.VERSION_2) {
                diffs.add(FieldDiff("footer.version", "${SbaContainerFormat.VERSION_2}", "$footerVersion"))
            }
            if (storedFooterCrc != computedFooterCrc) {
                diffs.add(
                    FieldDiff(
                        "footer.footerCrc32",
                        "0x${computedFooterCrc.toString(16)}",
                        "0x${storedFooterCrc.toString(16)}"
                    )
                )
            }

            // 2. SBA1 Header (144B, BIG-ENDIAN)
            val hdrBytes = ByteArray(SbaContainerFormat.HEADER_SIZE_V2)
            raf.seek(0L)
            raf.readFully(hdrBytes)
            val headerMagic = String(hdrBytes, 0, 4, Charsets.US_ASCII)
            val version = SbaCrypto.getBe16(hdrBytes, 4)
            val headerSize = SbaCrypto.getBe16(hdrBytes, 6)
            val flags = SbaCrypto.getBe32(hdrBytes, 8)
            val ctimeMs = SbaCrypto.getBe64(hdrBytes, 12)
            val compMethod = SbaCrypto.getBe16(hdrBytes, 20)
            val zstdLevel = SbaCrypto.getBe16(hdrBytes, 22)
            val encMethod = SbaCrypto.getBe16(hdrBytes, 24)
            val kdfId = SbaCrypto.getBe16(hdrBytes, 26)
            val aIters = SbaCrypto.getBe16(hdrBytes, 28)
            val aMemMiB = SbaCrypto.getBe16(hdrBytes, 30)
            val saltLen = SbaCrypto.getBe16(hdrBytes, 32)
            val nonceLen = SbaCrypto.getBe16(hdrBytes, 34)
            val salt = hdrBytes.copyOfRange(36, 52)
            val nonceSeed = hdrBytes.copyOfRange(52, 68)
            val keyCheck = hdrBytes.copyOfRange(68, 84)
            val chunkSize = SbaCrypto.getBe64(hdrBytes, 84)
            val aMemKiB = SbaCrypto.getBe32(hdrBytes, 92)
            val aPar = SbaCrypto.getBe16(hdrBytes, 96)
            val kdfFlag = SbaCrypto.getBe16(hdrBytes, 98)
            val kdfOutLen = SbaCrypto.getBe16(hdrBytes, 100)
            val indexMacFlag = SbaCrypto.getBe16(hdrBytes, 102)
            val indexMac = hdrBytes.copyOfRange(104, 136)
            val reserved = hdrBytes.copyOfRange(136, 144)

            if (headerMagic != SbaContainerFormat.MAGIC_FILE) diffs.add(FieldDiff("header.magic", "SBA1", headerMagic))
            if (version != SbaContainerFormat.VERSION_2) diffs.add(FieldDiff("header.version", "2", "$version"))
            if (headerSize != SbaContainerFormat.HEADER_SIZE_V2) diffs.add(FieldDiff("header.headerSize", "144", "$headerSize"))
            val isCompressed = (flags and SbaContainerFormat.FLAG_COMPRESSED) != 0
            val isEncrypted = (flags and SbaContainerFormat.FLAG_ENCRYPTED) != 0
            if ((flags and (SbaContainerFormat.FLAG_COMPRESSED or SbaContainerFormat.FLAG_ENCRYPTED).inv()) != 0) {
                diffs.add(FieldDiff("header.flags", "subset of 0x3", "0x${flags.toString(16)}"))
            }
            if (isCompressed && (compMethod != SbaContainerFormat.COMP_ZSTD || zstdLevel !in 1..22)) {
                diffs.add(FieldDiff("header.comp", "comp=1 zstdLevel=1..22", "comp=$compMethod zstdLevel=$zstdLevel"))
            }
            if (isEncrypted) {
                if (encMethod != SbaContainerFormat.ENC_AEGIS_256) diffs.add(FieldDiff("header.encMethod", "4 (AEGIS-256)", "$encMethod"))
                if (kdfId != SbaContainerFormat.KDF_ARGON2ID) diffs.add(FieldDiff("header.kdfId", "1 (Argon2id)", "$kdfId"))
                if (saltLen != 16 || nonceLen != 16) diffs.add(FieldDiff("header.salt/nonceLen", "16/16", "$saltLen/$nonceLen"))
                if (aIters !in 1..100) diffs.add(FieldDiff("header.argon2Iters", "1..100", "$aIters"))
                if (aMemKiB !in 16384..65536) diffs.add(FieldDiff("header.argon2MemKiB", "16384..65536", "$aMemKiB"))
                if (aPar !in 1..8) diffs.add(FieldDiff("header.argon2Par", "1..8", "$aPar"))
                if (kdfOutLen != 32) diffs.add(FieldDiff("header.kdfOutLen", "32", "$kdfOutLen"))
            }
            if (chunkSize !in SbaContainerFormat.MIN_CHUNK_SIZE.toLong()..SbaContainerFormat.MAX_CHUNK_SIZE.toLong()) {
                diffs.add(FieldDiff("header.chunkSize", "4096..16777216", "$chunkSize"))
            }
            if (!reserved.all { it == 0.toByte() }) {
                diffs.add(FieldDiff("header.reserved[136..143]", "all zeros", reserved.toHex()))
            }

            table.appendLine("  [SBA1 HEADER 144B BE]")
            table.appendLine("    [0..3]     magic=$headerMagic")
            table.appendLine("    [4..7]     version=$version headerSize=$headerSize")
            table.appendLine("    [8..11]    flags=0x${flags.toString(16)} (comp=$isCompressed enc=$isEncrypted)")
            table.appendLine("    [12..19]   creationTimeMs=$ctimeMs")
            table.appendLine("    [20..27]   comp=$compMethod zstdLevel=$zstdLevel enc=$encMethod kdf=$kdfId")
            table.appendLine("    [28..35]   iters=$aIters memMiB=$aMemMiB saltLen=$saltLen nonceLen=$nonceLen")
            table.appendLine("    [36..51]   salt=${salt.toHex()}")
            table.appendLine("    [52..67]   nonceSeed=${nonceSeed.toHex()}")
            table.appendLine("    [68..83]   keyCheck[16]=${keyCheck.toHex()}")
            table.appendLine("    [84..91]   chunkSize=$chunkSize")
            table.appendLine("    [92..95]   argon2MemoryKiB=$aMemKiB")
            table.appendLine("    [96..103]  par=$aPar kdfFlag=$kdfFlag kdfOutLen=$kdfOutLen indexMacFlag=$indexMacFlag")
            table.appendLine("    [104..135] indexMac[32]=${indexMac.toHex()}")

            // 3. SAI1 Index + indexCrc32 verification
            if (indexOffset < headerSize.toLong() ||
                indexSize < SbaContainerFormat.INDEX_HEADER_SIZE.toLong() ||
                indexOffset + indexSize != fileLen - SbaContainerFormat.FOOTER_SIZE
            ) {
                diffs.add(FieldDiff("footer.indexBounds", "offset+size==${fileLen - 32}", "offset=$indexOffset size=$indexSize"))
                return InspectionReport(file.name, fileLen, "SBA1", table.toString(), diffs)
            }
            val indexBuf = ByteArray(indexSize.toInt())
            raf.seek(indexOffset)
            raf.readFully(indexBuf)
            val computedIndexCrc = SbaCrypto.crc32(indexBuf)
            if (storedIndexCrc != computedIndexCrc) {
                diffs.add(
                    FieldDiff(
                        "footer.indexCrc32",
                        "0x${computedIndexCrc.toString(16)}",
                        "0x${storedIndexCrc.toString(16)}"
                    )
                )
            }
            val indexMagic = String(indexBuf, 0, 4, Charsets.US_ASCII)
            val idxHdrSize = SbaCrypto.getBe16(indexBuf, 4)
            val idxVer = SbaCrypto.getBe16(indexBuf, 6)
            val entryCount = SbaCrypto.getBe32(indexBuf, 8)
            val metaLen = SbaCrypto.getBe32(indexBuf, 12)
            if (indexMagic != SbaContainerFormat.MAGIC_INDEX) diffs.add(FieldDiff("index.magic", "SAI1", indexMagic))
            if (idxHdrSize != SbaContainerFormat.INDEX_HEADER_SIZE) diffs.add(FieldDiff("index.hdrSize", "16", "$idxHdrSize"))
            if (idxVer != SbaContainerFormat.VERSION_2) diffs.add(FieldDiff("index.version", "2", "$idxVer"))
            val metaJson = String(indexBuf, idxHdrSize, metaLen, Charsets.UTF_8)

            table.appendLine("  [SAI1 INDEX offset=$indexOffset size=$indexSize]")
            table.appendLine("    hdr magic=$indexMagic hdrSize=$idxHdrSize ver=$idxVer entryCount=$entryCount metaLen=$metaLen")
            table.appendLine("    meta=$metaJson")

            var pos = idxHdrSize + metaLen
            var expectedOff = headerSize.toLong()
            for (i in 0 until entryCount) {
                val eoff = SbaCrypto.getBe64(indexBuf, pos + 0)
                val doff = SbaCrypto.getBe64(indexBuf, pos + 8)
                val ssz = SbaCrypto.getBe64(indexBuf, pos + 16)
                val csz = SbaCrypto.getBe64(indexBuf, pos + 24)
                val usz = SbaCrypto.getBe64(indexBuf, pos + 32)
                val efl = SbaCrypto.getBe32(indexBuf, pos + 40)
                val nlen = SbaCrypto.getBe16(indexBuf, pos + 44)
                val tcnt = SbaCrypto.getBe64(indexBuf, pos + 84)
                val dcnt = SbaCrypto.getBe64(indexBuf, pos + 92)
                val fcnt = SbaCrypto.getBe64(indexBuf, pos + 100)
                pos += SbaContainerFormat.INDEX_RECORD_SIZE_V2
                val ename = String(indexBuf, pos, nlen, Charsets.UTF_8)
                pos += nlen

                if (eoff != expectedOff) diffs.add(FieldDiff("entry[$i].entryOffset", "$expectedOff", "$eoff"))
                if (doff != eoff + SbaContainerFormat.ENTRY_HEADER_SIZE + nlen) {
                    diffs.add(FieldDiff("entry[$i].dataOffset", "${eoff + 24 + nlen}", "$doff"))
                }
                val chunks = if (isEncrypted) SbaContainerFormat.encryptedChunkCount(csz, chunkSize.toInt()) else 0
                if (isEncrypted) {
                    val expectedStored = csz + chunks.toLong() * SbaContainerFormat.AEGIS_TAG_LEN
                    if (ssz != expectedStored) {
                        diffs.add(FieldDiff("entry[$i].storedSize", "$expectedStored (csz+$chunks*16)", "$ssz"))
                    }
                }
                if ((efl and SbaContainerFormat.ENTRY_FLAG_TAR) != 0 && usz % 512L != 0L) {
                    diffs.add(FieldDiff("entry[$i].tarAlign", "multiple of 512", "$usz"))
                }

                // Verify SAE1 header + inline name
                val ehdr = ByteArray(SbaContainerFormat.ENTRY_HEADER_SIZE + nlen)
                raf.seek(eoff)
                raf.readFully(ehdr)
                val emagic = String(ehdr, 0, 4, Charsets.US_ASCII)
                val ehsz = SbaCrypto.getBe16(ehdr, 4)
                val ehfl = SbaCrypto.getBe16(ehdr, 10)
                val ehNlen = SbaCrypto.getBe16(ehdr, 12)
                val ehName = String(ehdr, SbaContainerFormat.ENTRY_HEADER_SIZE, nlen, Charsets.UTF_8)
                if (emagic != SbaContainerFormat.MAGIC_ENTRY) diffs.add(FieldDiff("entry[$i].SAE1.magic", "SAE1", emagic))
                if (ehsz != SbaContainerFormat.ENTRY_HEADER_SIZE) diffs.add(FieldDiff("entry[$i].SAE1.hdrSize", "24", "$ehsz"))
                if (ehNlen != nlen || ehName != ename) diffs.add(FieldDiff("entry[$i].SAE1.name", ename, ehName))

                table.appendLine(
                    "    entry[$i] name='$ename' eoff=$eoff doff=$doff stored=$ssz comp=$csz uncomp=$usz " +
                        "chunks=$chunks flags=0x${efl.toString(16)} counts=($tcnt,$dcnt,$fcnt) SAE1=(hsz=$ehsz fl=0x${ehfl.toString(16)})"
                )
                expectedOff = doff + ssz
            }
            if (pos != indexBuf.size) diffs.add(FieldDiff("index.endPos", "${indexBuf.size}", "$pos"))
            if (expectedOff != indexOffset) diffs.add(FieldDiff("entries.endOffset", "$indexOffset", "$expectedOff"))

            table.appendLine("  [SAF1 FOOTER 32B BE]")
            table.appendLine(
                "    magic=$footerMagic size=$footerSize ver=$footerVersion indexOffset=$indexOffset indexSize=$indexSize " +
                    "indexCrc32=0x${storedIndexCrc.toString(16)} (calc 0x${computedIndexCrc.toString(16)}) " +
                    "footerCrc32=0x${storedFooterCrc.toString(16)} (calc 0x${computedFooterCrc.toString(16)})"
            )

            // 4. Optional decryption if passphrase provided
            if (isEncrypted) {
                if (passphrase.isNullOrEmpty()) {
                    decryptNote = "DECRYPTION: SKIPPED (no -Dswift.sample.passphrase / SWIFT_SAMPLE_PASSPHRASE provided)"
                } else {
                    try {
                        val contents = SbaContainerReader.readAll(file, passphrase)
                        for (rec in contents.records) {
                            if ((rec.entryFlags and SbaContainerFormat.ENTRY_FLAG_TAR) != 0) {
                                val data = contents.entries.getValue(rec.name)
                                val tarEntries = SbaTarStream.readAll(ByteArrayInputStream(data))
                                table.appendLine("    decrypted+untarred '${rec.name}': ${tarEntries.size} tar entries")
                            }
                        }
                        decryptNote = "DECRYPTION: OK (keyCheck verified, all entries decrypted & untarred)"
                    } catch (t: Throwable) {
                        diffs.add(FieldDiff("decrypt", "success with provided passphrase", t.message ?: t.javaClass.simpleName))
                    }
                }
            }
        }

        return InspectionReport(file.name, fileLen, "SBA1", table.toString(), diffs, decryptNote)
    }

    private fun locateSamplesDir(): File? {
        val moduleRoot = generateSequence(File(".").canonicalFile) { it.parentFile }
            .firstOrNull { File(it, "revcore/src/test/resources/swift_samples").isDirectory }
            ?: File(".").canonicalFile.let { if (File(it, "src/test/resources/swift_samples").isDirectory) it.parentFile else it }
        return listOf(
            File(moduleRoot, "revcore/src/test/resources/swift_samples"),
            File(moduleRoot, "src/test/resources/swift_samples")
        ).firstOrNull { it.isDirectory }
    }

    @Test
    fun realSwiftSampleConformance() {
        val samplesDir = locateSamplesDir()
        val samples = samplesDir?.listFiles()
            ?.filter { it.isFile && !it.name.startsWith(".") && it.name != "README.txt" }
            ?.sortedBy { it.name }
            .orEmpty()
        Assume.assumeTrue(
            "SKIPPED: No real Swift Backup v5.1.1 sample files found under revcore/src/test/resources/swift_samples/.",
            samples.isNotEmpty()
        )

        val pass = System.getProperty("swift.sample.passphrase")
            ?.ifBlank { null }
            ?: System.getenv("SWIFT_SAMPLE_PASSPHRASE")?.ifBlank { null }
        val reports = samples.map { inspectPartFile(it, pass) }
        val combined = reports.joinToString("\n") { it.format() }
        println(combined)
        val totalDiffs = reports.sumOf { it.diffs.size }
        assertTrue("Swift Backup v5.1.1 sample conformance mismatches found:\n$combined", totalDiffs == 0)
    }

    @Test
    fun realSwiftPasswordSampleStructuralConformance() {
        val samplesDir = locateSamplesDir()
        val pwSample = samplesDir?.let { File(it, "gg.altare.verify.pw.dat") }
        Assume.assumeTrue(
            "SKIPPED: gg.altare.verify.pw.dat not found under swift_samples/",
            pwSample != null && pwSample.isFile
        )
        val file = pwSample!!
        val report = inspectPartFile(file, passphrase = null)
        println(report.format())
        assertTrue("gg.altare.verify.pw.dat structural conformance diffs:\n${report.format()}", report.diffs.isEmpty())

        val structure = SbaContainerReader.readStructure(file)
        assertEquals(2, structure.records.size)
        assertEquals("data", structure.records[0].name)
        assertEquals(291_328L, structure.records[0].uncompressedSize)
        assertEquals("data_de", structure.records[1].name)
        assertEquals(2_560L, structure.records[1].uncompressedSize)
        assertEquals(0xadef51e9L, structure.footer.indexCrc32)
        assertEquals(0xecc0598dL, structure.footer.footerCrc32)
    }

    @Test
    fun realArgon2idRoundTripAndHeaderMacTamperDetection() {
        SbaTestCryptoBackend.install(realArgon2 = true)
        try {
            val out = File(tmp.root, "rev_real_argon2.dat")
            val pass = "1234567890"
            val tarPayload = SbaTarStream.writeAllBytes(
                listOf(
                    SbaTarStream.TarEntryData(
                        meta = SbaTarStream.TarEntryMeta(
                            path = "shared_prefs/app.xml",
                            type = SbaTarStream.EntryType.FILE,
                            mode = 0b110_100_000,
                            realSize = 18L
                        ),
                        data = "<map name='rev'/>\n".toByteArray(Charsets.UTF_8)
                    )
                )
            )
            val entries = listOf(
                SbaEntryInput(SbaContainerFormat.DAT_ENTRY_CE, tarPayload, totalCount = 1L, dirCount = 0L, fileCount = 1L, isTar = true),
                SbaEntryInput(SbaContainerFormat.DAT_ENTRY_DE, SbaTarStream.writeAllBytes(emptyList()), totalCount = 0L, dirCount = 0L, fileCount = 0L, isTar = true)
            )
            SbaContainerWriter.write(
                outputFile = out,
                entries = entries,
                zstdLevel = 1,
                passphrase = pass,
                argon2Iterations = 3,
                argon2MemoryKiB = 16_384,
                argon2Parallelism = 1
            )

            // Full structural + decryption conformance using real RFC-9106 Argon2id + AEGIS-256 + Zstd
            val report = inspectPartFile(out, pass)
            println(report.format())
            assertTrue(report.format(), report.diffs.isEmpty())

            // Tampering with creationTimeMs in SBA1 header must be rejected by SBA2 indexMac
            val tampered = File(tmp.root, "rev_real_argon2_hdr_tamper.dat")
            val bytes = out.readBytes()
            bytes[19] = (bytes[19].toInt() xor 0x01).toByte()
            tampered.writeBytes(bytes)
            val err = runCatching { SbaContainerReader.readAll(tampered, pass) }.exceptionOrNull()
            assertTrue("Expected SecurityException for tampered header, got $err", err is SecurityException)
            assertEquals(SbaContainerFormat.ERROR_INDEX_MAC_MISMATCH, err?.message)

            // Wrong password rejected by keyCheck
            val wrongErr = runCatching { SbaContainerReader.readAll(out, "0987654321") }.exceptionOrNull()
            assertTrue("Expected SecurityException for wrong password, got $wrongErr", wrongErr is SecurityException)
            assertEquals(SbaContainerFormat.ERROR_WRONG_PASSWORD, wrongErr?.message)
        } finally {
            SbaTestCryptoBackend.install(realArgon2 = false)
        }
    }

    @Test
    fun writerReverseConformance() {
        val longName = "files/" + "deep_dir_".repeat(12) + "config.dat"
        val tarPayload = SbaTarStream.writeAllBytes(
            listOf(
                SbaTarStream.TarEntryData(
                    meta = SbaTarStream.TarEntryMeta(
                        path = longName,
                        type = SbaTarStream.EntryType.FILE,
                        mode = 0b110_100_000,
                        uid = 10_245L,
                        gid = 10_245L,
                        mtimeSec = 1_700_000_000L,
                        mtimeNsec = 500_000_000,
                        realSize = 19L,
                        xattrs = mapOf("security.selinux" to "u:object_r:app_data_file:s0".toByteArray(Charsets.UTF_8))
                    ),
                    data = "reverse-conformance".toByteArray(Charsets.UTF_8)
                ),
                SbaTarStream.TarEntryData(
                    meta = SbaTarStream.TarEntryMeta(
                        path = "databases/sparse.db",
                        type = SbaTarStream.EntryType.FILE,
                        mode = 0b110_100_000,
                        realSize = 8192L,
                        sparseExtents = listOf(
                            SbaTarStream.SparseExtent(0L, 4L),
                            SbaTarStream.SparseExtent(4096L, 4L)
                        )
                    ),
                    data = "HEADTAIL".toByteArray(Charsets.UTF_8)
                )
            )
        )
        // Real tar payload > 1 MiB (1,198,080B random file -> 1,199,616B tar) to exercise multi-chunk at 1 MiB chunkSize
        val multiChunkFileBytes = Random(77).nextBytes(1_198_080)
        val multiChunkTar = SbaTarStream.writeAllBytes(
            listOf(
                SbaTarStream.TarEntryData(
                    meta = SbaTarStream.TarEntryMeta(
                        path = "files/large_blob.bin",
                        type = SbaTarStream.EntryType.FILE,
                        mode = 0b110_100_000,
                        realSize = multiChunkFileBytes.size.toLong()
                    ),
                    data = multiChunkFileBytes
                )
            )
        )
        val emptyTar = SbaTarStream.writeAllBytes(emptyList())

        val cases = listOf(
            Triple("plain", 0, null),
            Triple("zstd", 1, null),
            Triple("aegis", 1, "swift-conformance-pass"),
            Triple("aegis_multichunk_raw", 0, "swift-conformance-pass")
        )
        for ((label, zstdLevel, pass) in cases) {
            val deData = if (label == "aegis_multichunk_raw") multiChunkTar else emptyTar
            val deFiles = if (label == "aegis_multichunk_raw") 1L else 0L
            val entries = listOf(
                SbaEntryInput(SbaContainerFormat.DAT_ENTRY_CE, tarPayload, totalCount = 2L, dirCount = 0L, fileCount = 2L, isTar = true),
                SbaEntryInput(SbaContainerFormat.DAT_ENTRY_DE, deData, totalCount = deFiles, dirCount = 0L, fileCount = deFiles, isTar = true),
                SbaEntryInput("empty_raw", ByteArray(0), totalCount = 0L, dirCount = 0L, fileCount = 0L, isTar = false)
            )
            val out = File(tmp.root, "rev_$label.dat")
            val meta = SbaContainerFormat.buildAppDataMetaJson(
                packageName = "com.revbackup.conformance",
                entries = entries.map { it.name },
                encrypted = pass != null,
                compressionPreset = SbaContainerFormat.CompressionPreset.fromLevel(zstdLevel),
                includeDeviceProtectedData = true,
                dataSize = tarPayload.size.toLong(),
                deDataSize = entries[1].data.size.toLong(),
                versionCode = 1L,
                versionName = "1.0"
            )
            SbaContainerWriter.write(
                outputFile = out,
                entries = entries,
                zstdLevel = zstdLevel,
                passphrase = pass,
                archiveMetadata = meta
            )
            val report = inspectPartFile(out, pass)
            println(report.format())
            assertTrue(report.format(), report.diffs.isEmpty())

            val readBack = SbaContainerReader.readAll(out, pass)
            val ceTar = readBack.entries.getValue(SbaContainerFormat.DAT_ENTRY_CE)
            val parsedTar = SbaTarStream.readAll(ByteArrayInputStream(ceTar))
            assertEquals(2, parsedTar.size)
            assertEquals(longName, parsedTar[0].meta.path)
            assertArrayEquals("reverse-conformance".toByteArray(Charsets.UTF_8), parsedTar[0].data)
            assertEquals("databases/sparse.db", parsedTar[1].meta.path)
            assertEquals(8192L, parsedTar[1].meta.realSize)
            assertArrayEquals(entries[1].data, readBack.entries.getValue(SbaContainerFormat.DAT_ENTRY_DE))
            assertArrayEquals(ByteArray(0), readBack.entries.getValue("empty_raw"))
            if (label == "aegis_multichunk_raw") {
                val rec = readBack.records[1]
                assertEquals(2, SbaContainerFormat.encryptedChunkCount(rec.compressedSize, SbaContainerFormat.DEFAULT_CHUNK_SIZE))
                assertEquals(multiChunkTar.size.toLong() + 32L, rec.storedSize)
            }
        }
    }
}
