package com.revbackup.core

import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.archive.RevLz4Frame
import com.revbackup.core.archive.RevTarWire
import com.revbackup.core.crypto.RevRecoveryKit
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.engine.RevScheduleRunner
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.ScheduleJob
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Random

class RevV23CodecAndXattrTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun xxHash32_matchesOfficialReferenceVectors() {
        assertEquals(0x02CC5D05, RevLz4Frame.XxHash32.hash(ByteArray(0), seed = 0))
        assertEquals(0x36B78AE7, RevLz4Frame.XxHash32.hash(ByteArray(0), seed = 0x9E3779B1.toInt()))
        val msg = "Nobody inspects the spammish repetition".toByteArray(Charsets.UTF_8)
        assertEquals(0xE2293B2F.toInt(), RevLz4Frame.XxHash32.hash(msg, seed = 0))
    }

    @Test
    fun lz4Frame_roundtripSmallRepetitiveRandomAndMultiBlock() {
        val cases = listOf(
            ByteArray(0),
            "hello lz4 frame".toByteArray(),
            ByteArray(96 * 1024) { (it % 17).toByte() },
            ByteArray(210 * 1024).also { Random(42L).nextBytes(it) }
        )
        for ((idx, original) in cases.withIndex()) {
            val baos = ByteArrayOutputStream()
            RevLz4Frame.Lz4FrameOutputStream(baos).use { out ->
                out.write(original)
            }
            val compressed = baos.toByteArray()
            assertTrue("Case $idx must start with LZ4 Frame magic", compressed.size >= 11)
            assertEquals(0x04.toByte(), compressed[0])
            assertEquals(0x22.toByte(), compressed[1])
            assertEquals(0x4D.toByte(), compressed[2])
            assertEquals(0x18.toByte(), compressed[3])

            val restored = RevLz4Frame.Lz4FrameInputStream(ByteArrayInputStream(compressed)).use { it.readBytes() }
            assertArrayEquals("Case $idx payload mismatch", original, restored)
        }
    }

    @Test
    fun lz4Frame_detectsCorruptedContentChecksum() {
        val original = "integrity-protected-lz4-payload".repeat(200).toByteArray()
        val baos = ByteArrayOutputStream()
        RevLz4Frame.Lz4FrameOutputStream(baos).use { it.write(original) }
        val bytes = baos.toByteArray()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0xFF).toByte()
        try {
            RevLz4Frame.Lz4FrameInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
            fail("Expected IOException on corrupt LZ4 content checksum")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun archiveEngine_allFourCodecsRoundtripPlaintextAndEncrypted() {
        val src = tempFolder.newFolder("src_tree")
        File(src, "prefs.xml").writeText("<map><string name=\"k\">value</string></map>")
        val sub = File(src, "databases").apply { mkdirs() }
        val bin = ByteArray(40 * 1024) { ((it * 31) and 0xFF).toByte() }
        File(sub, "app.db").writeBytes(bin)

        val codecs = listOf("none", "gzip", "lz4", "zstd:3")
        val pass = "CorrectHorseBatteryStaple!23"

        for (codec in codecs) {
            for (encrypted in listOf(false, true)) {
                val ext = RevArchiveEngine.archiveExtensionForCodec(codec, encrypted)
                val outArchive = File(tempFolder.root, "pack_${codec.replace(':', '_')}_$encrypted.$ext")
                val stats = RevArchiveEngine.packTreesToArchive(
                    sources = listOf(RevArchiveEngine.TreeSource(rootDir = src, archivePrefix = "ce")),
                    outArchiveFile = outArchive,
                    passphrase = if (encrypted) pass else "",
                    codec = codec
                )
                assertTrue("Archive created for $codec enc=$encrypted", outArchive.exists() && outArchive.length() > 0L)
                assertTrue("At least 2 files archived for $codec", stats.entriesProcessed >= 2)
                if (encrypted) {
                    assertTrue(RevVaultCrypto.isEncryptedContainer(outArchive))
                } else {
                    assertFalse(RevVaultCrypto.isEncryptedContainer(outArchive))
                }

                val verifyStats = RevArchiveEngine.verifyArchive(outArchive, if (encrypted) pass else "")
                assertTrue("Verify succeeded for $codec enc=$encrypted", verifyStats.entriesProcessed >= 2)

                val dst = tempFolder.newFolder("dst_${codec.replace(':', '_')}_$encrypted")
                RevArchiveEngine.unpackArchiveToTargets(
                    archiveFile = outArchive,
                    targets = listOf(
                        RevArchiveEngine.RestoreTarget(
                            archivePrefix = "ce",
                            targetDir = dst,
                            targetUid = -1,
                            targetGid = -1,
                            restoreSelinux = false
                        )
                    ),
                    passphrase = if (encrypted) pass else "",
                    cleanRestore = true
                )
                assertEquals(
                    "<map><string name=\"k\">value</string></map>",
                    File(dst, "prefs.xml").readText()
                )
                assertArrayEquals(bin, File(dst, "databases/app.db").readBytes())
            }
        }
    }

    @Test
    fun paxBinaryHeaders_preserveSecurityCapabilityAndCustomXattrsByteForByte() {
        val capBytes = byteArrayOf(
            0x01, 0x00, 0x00, 0x02,
            0x00, 0x04, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
            0xFF.toByte(), 0x80.toByte(), 0x7F, 0x00,
            0x00, 0x00, 0x00, 0x00
        )
        val userTag = "revbackup-xattr-value-42".toByteArray(Charsets.UTF_8)
        val rawPax = RevTarWire.buildPaxPayloadBinary(
            linkedMapOf(
                "path" to "ce/bin/helper".toByteArray(Charsets.UTF_8),
                "RHT.security.selinux" to "u:object_r:app_data_file:s0:c512,c768".toByteArray(Charsets.UTF_8),
                "SCHILY.xattr.security.capability" to capBytes,
                "SCHILY.xattr.user.rev_tag" to userTag
            )
        )
        val parsed = RevTarWire.parsePaxPayloadBinary(rawPax)
        assertEquals("ce/bin/helper", parsed["path"]?.toString(Charsets.UTF_8))
        assertEquals("u:object_r:app_data_file:s0:c512,c768", parsed["RHT.security.selinux"]?.toString(Charsets.UTF_8))
        assertArrayEquals(capBytes, parsed["SCHILY.xattr.security.capability"])
        assertArrayEquals(userTag, parsed["SCHILY.xattr.user.rev_tag"])
    }

    @Test
    fun recoveryKit_writesMarkdownAndPythonScript() {
        val dir = tempFolder.newFolder("kit")
        RevRecoveryKit.writeRecoveryKit(dir, "com.example.vault", "lz4", encrypted = true)
        val md = File(dir, RevRecoveryKit.RECOVERY_MD_NAME)
        val py = File(dir, RevRecoveryKit.DECRYPT_SCRIPT_NAME)
        assertTrue(md.exists())
        assertTrue(py.exists())
        assertTrue(md.readText().contains("lz4 -dc data.tar.lz4 | tar -xf -"))
        assertTrue(md.readText().contains("meta.rvb2"))
        assertTrue(py.readText().contains("RVB2"))
        assertTrue(py.readText().contains("derive_argon2id"))
    }

    @Test
    fun scheduleRunner_selectTargetBackupsForRestorePicksNewestPerPackage() {
        val backups = listOf(
            BackupRecord(ref = "/b/a1", packageName = "com.alpha", label = "Alpha", versionName = "1.0", versionCode = 1L, createdAt = "2026-01-01T00:00:00Z", tags = listOf("games")),
            BackupRecord(ref = "/b/a2", packageName = "com.alpha", label = "Alpha", versionName = "1.1", versionCode = 2L, createdAt = "2026-01-05T00:00:00Z", tags = listOf("games")),
            BackupRecord(ref = "/b/b1", packageName = "com.beta", label = "Beta", versionName = "2.0", versionCode = 20L, createdAt = "2026-01-03T00:00:00Z", tags = listOf("work"))
        )
        val allJob = ScheduleJob(id = "r1", name = "Restore All", action = "restore", targetMode = "all")
        val selectedAll = RevScheduleRunner.selectTargetBackupsForRestore(backups, allJob)
        assertEquals(listOf("/b/a2", "/b/b1"), selectedAll.map { it.ref })

        val tagJob = ScheduleJob(id = "r2", name = "Restore Games", action = "restore", targetMode = "tag", tagFilter = "GAMES")
        val selectedTag = RevScheduleRunner.selectTargetBackupsForRestore(backups, tagJob)
        assertEquals(listOf("/b/a2"), selectedTag.map { it.ref })

        val setJob = ScheduleJob(id = "r3", name = "Restore Beta", action = "restore", targetMode = "set", packages = listOf("com.beta"))
        val selectedSet = RevScheduleRunner.selectTargetBackupsForRestore(backups, setJob)
        assertEquals(listOf("/b/b1"), selectedSet.map { it.ref })
    }
}
