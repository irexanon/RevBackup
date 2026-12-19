package com.revbackup.core.sba

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SbaContainerTest {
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

    private fun sampleEntries(): List<SbaEntryInput> = listOf(
        SbaEntryInput(
            name = SbaContainerFormat.DAT_ENTRY_CE,
            data = "hello-ce-data-".repeat(1200).toByteArray(Charsets.UTF_8),
            totalCount = 11L,
            dirCount = 6L,
            fileCount = 5L
        ),
        SbaEntryInput(
            name = SbaContainerFormat.DAT_ENTRY_DE,
            data = Random(42).nextBytes(20_000),
            totalCount = 1L,
            dirCount = 0L,
            fileCount = 1L
        )
    )

    @Test
    fun releaseBuildCannotReachTestCryptoStandIns() {
        try {
            SbaCrypto.resolveBackend(
                isDebugBuild = false,
                nativeAvailable = false,
                testOverride = SbaTestCryptoBackend
            )
            fail("Expected SecurityException when release build has no native library")
        } catch (e: SecurityException) {
            assertEquals(SbaCrypto.ERR_NATIVE_CRYPTO_REQUIRED, e.message)
        }

        assertEquals(
            CryptoBackendKind.NATIVE,
            SbaCrypto.resolveBackend(
                isDebugBuild = false,
                nativeAvailable = true,
                testOverride = SbaTestCryptoBackend
            )
        )

        try {
            SbaCrypto.resolveBackend(
                isDebugBuild = true,
                nativeAvailable = false,
                testOverride = null
            )
            fail("Expected SecurityException when no backend is available")
        } catch (e: SecurityException) {
            assertEquals(SbaCrypto.ERR_NATIVE_CRYPTO_REQUIRED, e.message)
        }

        val forbiddenTokens = listOf("SbaAegis256", "SBA-JVM-FALLBACK-ARGON2ID", "SBA-JVM-TEST-ARGON2ID", "SbaTestCryptoBackend")
        val moduleRoot = generateSequence(File(".").canonicalFile) { it.parentFile }
            .firstOrNull { File(it, "revcore/src/main").isDirectory }
            ?: File(".").canonicalFile.let { if (File(it, "src/main").isDirectory) it.parentFile else it }

        val mainRoots = listOfNotNull(
            File(moduleRoot, "revcore/src/main").takeIf { it.isDirectory },
            File(moduleRoot, "app/src/main").takeIf { it.isDirectory }
        )
        assertTrue("Expected at least one src/main directory to scan (root=$moduleRoot)", mainRoots.isNotEmpty())
        val violations = mutableListOf<String>()
        for (root in mainRoots) {
            root.walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java" || it.extension == "c" || it.extension == "h") }
                .forEach { file ->
                    val text = file.readText()
                    for (token in forbiddenTokens) {
                        if (text.contains(token)) {
                            violations.add("${file.path} contains forbidden token '$token'")
                        }
                    }
                }
        }
        assertTrue("Release source contains test-only crypto stand-ins:\n${violations.joinToString("\n")}", violations.isEmpty())
    }

    @Test
    fun tarStreamRoundTripsPaxLongPathXattrsSparseAndRejectsUnsafePaths() {
        val longPath = "data/" + "nested_segment_".repeat(10) + "file_é_über.bin"
        val capBytes = byteArrayOf(0x01, 0x00, 0x00, 0x02, 0x00, 0x00, 0x00, 0x00, 0x7F, 0xFF.toByte())
        val selinuxBytes = "u:object_r:app_data_file:s0:c512,c768".toByteArray(Charsets.UTF_8)
        val userBytes = byteArrayOf(0x00, 0x11, 0x22, 0x0A, 0x3D, 0xFF.toByte())
        val sparseData = "SPARSE-HEAD".toByteArray(Charsets.UTF_8) + "TAIL".toByteArray(Charsets.UTF_8)
        val sparseExtents = listOf(
            SbaTarStream.SparseExtent(offset = 0L, length = 11L),
            SbaTarStream.SparseExtent(offset = 16_384L, length = 4L)
        )
        val entries = listOf(
            SbaTarStream.TarEntryData(
                meta = SbaTarStream.TarEntryMeta(
                    path = "files/sub",
                    type = SbaTarStream.EntryType.DIR,
                    mode = 0b111_101_000,
                    uid = 10_245L,
                    gid = 20_245L,
                    mtimeSec = 1_700_000_010L,
                    mtimeNsec = 123_456_789,
                    xattrs = linkedMapOf("security.selinux" to selinuxBytes)
                ),
                data = ByteArray(0)
            ),
            SbaTarStream.TarEntryData(
                meta = SbaTarStream.TarEntryMeta(
                    path = longPath,
                    type = SbaTarStream.EntryType.FILE,
                    mode = 0b110_100_000,
                    uid = 99_999_999L,
                    gid = 88_888_888L,
                    mtimeSec = 1_700_000_020L,
                    mtimeNsec = 987_654_321,
                    realSize = 5L,
                    xattrs = linkedMapOf(
                        "security.capability" to capBytes,
                        "security.selinux" to selinuxBytes,
                        "user.custom" to userBytes
                    )
                ),
                data = "hello".toByteArray(Charsets.UTF_8)
            ),
            SbaTarStream.TarEntryData(
                meta = SbaTarStream.TarEntryMeta(
                    path = "files/sparse.db",
                    type = SbaTarStream.EntryType.FILE,
                    mode = 0b110_100_000,
                    uid = 10_245L,
                    gid = 10_245L,
                    mtimeSec = 1_700_000_030L,
                    realSize = 16_388L,
                    sparseExtents = sparseExtents
                ),
                data = sparseData
            ),
            SbaTarStream.TarEntryData(
                meta = SbaTarStream.TarEntryMeta(
                    path = "files/link_to_long",
                    type = SbaTarStream.EntryType.SYMLINK,
                    linkTarget = longPath
                ),
                data = ByteArray(0)
            )
        )

        val tarBytes = SbaTarStream.writeAllBytes(entries)
        assertTrue("Expected ustar magic in tar header", String(tarBytes, 257, 5, Charsets.US_ASCII) == "ustar")
        val parsed = SbaTarStream.readAll(ByteArrayInputStream(tarBytes))
        assertEquals(4, parsed.size)

        assertEquals("files/sub", parsed[0].meta.path)
        assertEquals(SbaTarStream.EntryType.DIR, parsed[0].meta.type)
        assertEquals(123_456_789, parsed[0].meta.mtimeNsec)
        assertArrayEquals(selinuxBytes, parsed[0].meta.xattrs["security.selinux"])

        assertEquals(longPath, parsed[1].meta.path)
        assertEquals(99_999_999L, parsed[1].meta.uid)
        assertEquals(88_888_888L, parsed[1].meta.gid)
        assertEquals(987_654_321, parsed[1].meta.mtimeNsec)
        assertArrayEquals(capBytes, parsed[1].meta.xattrs["security.capability"])
        assertArrayEquals(userBytes, parsed[1].meta.xattrs["user.custom"])
        assertArrayEquals("hello".toByteArray(Charsets.UTF_8), parsed[1].data)

        assertEquals("files/sparse.db", parsed[2].meta.path)
        assertEquals(16_388L, parsed[2].meta.realSize)
        assertEquals(sparseExtents, parsed[2].meta.sparseExtents)
        assertArrayEquals(sparseData, parsed[2].data)

        assertEquals(SbaTarStream.EntryType.SYMLINK, parsed[3].meta.type)
        assertEquals(longPath, parsed[3].meta.linkTarget)

        assertFalse(SbaTarStream.isSafeRelativePath("../evil"))
        assertFalse(SbaTarStream.isSafeRelativePath("a/../../evil"))
        assertFalse(SbaTarStream.isSafeRelativePath("/etc/passwd"))
        assertFalse(SbaTarStream.isSafeRelativePath("bad\u0000name"))
        assertTrue(SbaTarStream.isSafeRelativePath("files/ok..name.txt"))

        val gnuBytes = buildGnuLongNameTar(longPath, "files/gnu_long_link", "target/" + "x".repeat(120))
        val gnuParsed = SbaTarStream.readAll(ByteArrayInputStream(gnuBytes))
        assertEquals(2, gnuParsed.size)
        assertEquals(longPath, gnuParsed[0].meta.path)
        assertArrayEquals("abc".toByteArray(Charsets.UTF_8), gnuParsed[0].data)
        assertEquals("files/gnu_long_link", gnuParsed[1].meta.path)
        assertEquals("target/" + "x".repeat(120), gnuParsed[1].meta.linkTarget)
    }

    private fun buildGnuLongNameTar(longName: String, linkPath: String, linkTarget: String): ByteArray {
        fun putOct(hdr: ByteArray, off: Int, len: Int, v: Long) {
            val s = v.toString(8).padStart(len - 1, '0').toByteArray(Charsets.US_ASCII)
            System.arraycopy(s, 0, hdr, off, s.size)
            hdr[off + len - 1] = 0
        }
        fun seal(hdr: ByteArray): ByteArray {
            for (i in 148 until 156) hdr[i] = ' '.code.toByte()
            var sum = 0L
            for (b in hdr) sum += b.toInt() and 0xFF
            val cs = sum.toString(8).padStart(6, '0').toByteArray(Charsets.US_ASCII)
            System.arraycopy(cs, 0, hdr, 148, 6)
            hdr[154] = 0
            hdr[155] = ' '.code.toByte()
            return hdr
        }
        fun emit(out: ByteArrayOutputStream, name: String, type: Byte, data: ByteArray) {
            val hdr = ByteArray(512)
            val nb = name.toByteArray(Charsets.UTF_8)
            System.arraycopy(nb, 0, hdr, 0, minOf(100, nb.size))
            putOct(hdr, 100, 8, 0b110_100_100)
            putOct(hdr, 124, 12, data.size.toLong())
            hdr[156] = type
            System.arraycopy("ustar\u000000".toByteArray(Charsets.US_ASCII), 0, hdr, 257, 8)
            out.write(seal(hdr))
            if (data.isNotEmpty()) {
                out.write(data)
                val rem = data.size % 512
                if (rem != 0) out.write(ByteArray(512 - rem))
            }
        }
        val out = ByteArrayOutputStream()
        emit(out, "././@LongLink", SbaTarStream.TYPE_GNU_LONGNAME, (longName + "\u0000").toByteArray(Charsets.UTF_8))
        emit(out, "truncated", SbaTarStream.TYPE_FILE, "abc".toByteArray(Charsets.UTF_8))
        emit(out, "././@LongLink", SbaTarStream.TYPE_GNU_LONGLINK, (linkTarget + "\u0000").toByteArray(Charsets.UTF_8))
        emit(out, linkPath, SbaTarStream.TYPE_SYMLINK, ByteArray(0))
        out.write(ByteArray(1024))
        return out.toByteArray()
    }

    @Test
    fun v2PlainAndZstdRoundTrip() {
        val entries = sampleEntries()
        for (preset in SbaContainerFormat.CompressionPreset.entries) {
            val out = File(tmp.root, "plain_lvl${preset.zstdLevel}.dat")
            val hdr = SbaContainerWriter.write(
                outputFile = out,
                entries = entries,
                zstdLevel = preset.zstdLevel,
                passphrase = null,
                archiveMetadata = SbaContainerFormat.buildAppDataMetaJson(
                    packageName = "com.example.app",
                    entries = listOf("data", "data_de"),
                    encrypted = false,
                    compressionPreset = preset
                )
            )
            assertEquals(SbaContainerFormat.HEADER_SIZE_V2, hdr.headerSize)
            assertEquals(SbaContainerFormat.VERSION_2, hdr.version)
            val read = SbaContainerReader.readAll(out)
            assertEquals(SbaContainerFormat.VERSION_2, read.header.version)
            assertEquals(preset.zstdLevel, read.header.zstdLevel)
            assertEquals(entries.size, read.records.size)
            assertEquals(11L, read.records[0].totalCount)
            assertEquals(6L, read.records[0].dirCount)
            assertEquals(5L, read.records[0].fileCount)
            assertArrayEquals(entries[0].data, read.entries[SbaContainerFormat.DAT_ENTRY_CE])
            assertArrayEquals(entries[1].data, read.entries[SbaContainerFormat.DAT_ENTRY_DE])
        }
    }

    @Test
    fun v2Aegis256EncryptedRoundTripMultiChunkAndEmptyEntry() {
        val out = File(tmp.root, "enc_v2.dat")
        val bigData = Random(99).nextBytes(40_000) // 10 chunks at 4096B chunk size
        val entries = listOf(
            SbaEntryInput(name = SbaContainerFormat.DAT_ENTRY_CE, data = bigData),
            SbaEntryInput(name = SbaContainerFormat.DAT_ENTRY_DE, data = ByteArray(0)), // empty entry
            SbaEntryInput(name = "extra_small", data = "device-protected-secret".toByteArray(Charsets.UTF_8))
        )
        val hdr = SbaContainerWriter.write(
            outputFile = out,
            entries = entries,
            zstdLevel = SbaContainerFormat.CompressionPreset.NONE.zstdLevel,
            passphrase = "correct-horse-battery-staple",
            chunkSize = SbaContainerFormat.MIN_CHUNK_SIZE
        )
        assertTrue(hdr.isEncrypted)
        assertEquals(SbaContainerFormat.ENC_AEGIS_256, hdr.encryptionMethod)
        assertEquals(SbaContainerFormat.KDF_ARGON2ID, hdr.kdfId)
        assertEquals(SbaContainerFormat.KEY_CHECK_LEN, hdr.keyCheck.size)
        assertEquals(SbaContainerFormat.INDEX_MAC_LEN, hdr.indexMac.size)

        val read = SbaContainerReader.readAll(out, "correct-horse-battery-staple")
        assertArrayEquals(bigData, read.entries[SbaContainerFormat.DAT_ENTRY_CE])
        assertArrayEquals(ByteArray(0), read.entries[SbaContainerFormat.DAT_ENTRY_DE])
        assertArrayEquals("device-protected-secret".toByteArray(Charsets.UTF_8), read.entries["extra_small"])
        // Raw framing: NO 4-byte chunk length prefix! storedSize == compressedSize + chunkCount * 16
        assertEquals(bigData.size.toLong() + 10L * 16L, read.records[0].storedSize)
        assertEquals(16L, read.records[1].storedSize) // 0 bytes + 16B tag
        assertEquals(23L + 16L, read.records[2].storedSize)
    }

    @Test
    fun wrongPasswordRejected() {
        val out = File(tmp.root, "wrong_pwd.dat")
        SbaContainerWriter.write(
            outputFile = out,
            entries = sampleEntries(),
            passphrase = "right-password"
        )
        try {
            SbaContainerReader.readAll(out, "wrong-password")
            fail("Expected SecurityException for wrong password")
        } catch (e: SecurityException) {
            assertEquals(SbaContainerFormat.ERROR_WRONG_PASSWORD, e.message)
        }
    }

    @Test
    fun footerAndIndexCrcMismatchDetected() {
        val out = File(tmp.root, "bad_crc.dat")
        SbaContainerWriter.write(outputFile = out, entries = sampleEntries())
        RandomAccessFile(out, "rw").use { raf ->
            raf.seek(out.length() - 1)
            val b = raf.readByte().toInt()
            raf.seek(out.length() - 1)
            raf.writeByte(b xor 0xFF)
        }
        try {
            SbaContainerReader.readAll(out)
            fail("Expected footer CRC mismatch")
        } catch (e: IllegalStateException) {
            assertEquals(SbaContainerFormat.ERROR_FOOTER_CRC_MISMATCH, e.message)
        }

        // Now corrupt a byte in SAI1 index while keeping SAF1 footer CRC valid -> indexCrc32 must catch it
        val out2 = File(tmp.root, "bad_idx_crc.dat")
        SbaContainerWriter.write(outputFile = out2, entries = sampleEntries())
        val bytes = out2.readBytes()
        val footerOff = bytes.size - SbaContainerFormat.FOOTER_SIZE
        val idxOff = SbaCrypto.getBe64(bytes, footerOff + 8).toInt()
        bytes[idxOff + 20] = (bytes[idxOff + 20].toInt() xor 0xFF).toByte()
        out2.writeBytes(bytes)
        try {
            SbaContainerReader.readAll(out2)
            fail("Expected index CRC mismatch")
        } catch (e: IllegalStateException) {
            assertEquals(SbaContainerFormat.ERROR_INDEX_CRC_MISMATCH, e.message)
        }
    }

    @Test
    fun v2IndexMacMismatchDetected() {
        val out = File(tmp.root, "bad_idx_mac.dat")
        SbaContainerWriter.write(
            outputFile = out,
            entries = sampleEntries(),
            passphrase = "secret"
        )
        RandomAccessFile(out, "rw").use { raf ->
            raf.seek(SbaContainerFormat.INDEX_MAC_OFFSET_V2.toLong())
            val b = raf.readByte().toInt()
            raf.seek(SbaContainerFormat.INDEX_MAC_OFFSET_V2.toLong())
            raf.writeByte(b xor 0x55)
        }
        try {
            SbaContainerReader.readAll(out, "secret")
            fail("Expected index MAC mismatch")
        } catch (e: SecurityException) {
            assertEquals(SbaContainerFormat.ERROR_INDEX_MAC_MISMATCH, e.message)
        }
    }

    @Test
    fun truncationDetected() {
        val out = File(tmp.root, "trunc.dat")
        SbaContainerWriter.write(outputFile = out, entries = sampleEntries())
        val truncated = File(tmp.root, "trunc_cut.dat")
        truncated.writeBytes(out.readBytes().copyOf(out.length().toInt() - 10))
        try {
            SbaContainerReader.readAll(truncated)
            fail("Expected truncation error")
        } catch (_: Exception) {
            // Expected
        }
    }

    @Test
    fun chunkReorderDetectedByAegis256() {
        val out = File(tmp.root, "reorder.dat")
        val data = Random(123).nextBytes(12_288) // 3 chunks at 4096B
        SbaContainerWriter.write(
            outputFile = out,
            entries = listOf(SbaEntryInput("data", data)),
            zstdLevel = 0,
            passphrase = "secret",
            chunkSize = SbaContainerFormat.MIN_CHUNK_SIZE
        )
        val bytes = out.readBytes()
        val payloadStart = SbaContainerFormat.HEADER_SIZE_V2 + SbaContainerFormat.ENTRY_HEADER_SIZE + "data".length
        val chunkTotalLen = SbaContainerFormat.MIN_CHUNK_SIZE + SbaContainerFormat.AEGIS_TAG_LEN
        val c0 = bytes.copyOfRange(payloadStart, payloadStart + chunkTotalLen)
        val c1 = bytes.copyOfRange(payloadStart + chunkTotalLen, payloadStart + chunkTotalLen * 2)
        System.arraycopy(c1, 0, bytes, payloadStart, chunkTotalLen)
        System.arraycopy(c0, 0, bytes, payloadStart + chunkTotalLen, chunkTotalLen)
        out.writeBytes(bytes)

        try {
            SbaContainerReader.readAll(out, "secret")
            fail("Expected AEGIS-256 to reject reordered chunks")
        } catch (e: SecurityException) {
            assertTrue(e.message!!.contains("AEGIS-256"))
        }
    }

    @Test
    fun localMetadataRejectsOver100KiB() {
        val huge = "x".repeat(SbaContainerFormat.MAX_LOCAL_METADATA_BYTES + 500)
        val meta = LocalMetadata(
            packageName = "com.example.big",
            name = "Big",
            versionCode = 1L,
            versionName = "1.0",
            note = huge
        )
        try {
            meta.toJsonBytes()
            fail("Expected metadata > 100 KiB to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("100 KiB"))
        }
    }

    @Test
    fun layoutNamingPackagePrefixedPartsAndRawApk() {
        repeat(50) {
            val name = SbaLayoutManager.generateBackupFolderName()
            assertTrue("Bad folder name: $name", SbaLayoutManager.isValidBackupFolderName(name))
        }
        assertFalse(SbaLayoutManager.isValidBackupFolderName("20261218-120000-AA"))

        val root = tmp.newFolder("revbackup")
        val pkg = "com.example.app"
        val dir = SbaLayoutManager.allocateBackupDir(root, pkg)
        assertTrue(SbaLayoutManager.isValidBackupFolderName(dir.name))
        assertFalse(SbaLayoutManager.isValidBackupDir(dir))

        val meta = LocalMetadata(pkg, "Example", 10L, "1.0")
        SbaLayoutManager.writeMetadataAtomic(dir, meta)
        assertFalse(SbaLayoutManager.isValidBackupDir(dir))

        val appFile = File(dir, SbaContainerFormat.partFileName(pkg, SbaContainerFormat.PART_APP))
        appFile.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0x00))
        assertTrue(SbaLayoutManager.hasApkZipMagic(appFile))
        assertTrue(SbaLayoutManager.isValidBackupDir(dir))
        assertTrue(SbaLayoutManager.isSbaBackupDir(dir))
        assertEquals(appFile.name, SbaLayoutManager.findPartFile(dir, SbaContainerFormat.PART_APP)?.name)

        val splits = File(dir, SbaContainerFormat.partFileName(pkg, SbaContainerFormat.PART_SPLITS)).apply { writeBytes(byteArrayOf(1)) }
        val libs = File(dir, SbaContainerFormat.partFileName(pkg, SbaContainerFormat.PART_LIBS)).apply { writeBytes(byteArrayOf(1)) }
        SbaLayoutManager.pruneStaleApkSidecars(dir, hasSplits = false, hasLibs = false, packageName = pkg)
        assertFalse(splits.exists())
        assertFalse(libs.exists())

        val badDir = SbaLayoutManager.allocateBackupDir(root, "com.example.bad")
        assertTrue(SbaLayoutManager.cleanupIfInvalid(badDir))
        assertFalse(badDir.exists())
    }
}
