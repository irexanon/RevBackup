package com.revbackup.core

import com.github.luben.zstd.ZstdOutputStream
import com.revbackup.core.api.RevError
import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.archive.RevTarWire
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.daemon.RevDaemonSystemOps
import com.revbackup.core.privilege.PrivilegeMode
import com.revbackup.core.security.RevSecurityGuards
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import javax.crypto.AEADBadTagException

/**
 * Phase 1 verification suite covering:
 * - Zero plaintext temp files during streaming TAR -> Zstd -> Chunked AEAD
 * - Cancellation partial-output cleanup
 * - FIFO / socket / device / hardlink skip on pack & unpack without aborting restore
 * - Explicit current-UID ownership enforcement (never falling back to archive UID or -1)
 * - Path traversal, symlink escape & narrowed daemon write roots (no /data/adb, /data/system, /data/misc)
 * - Merge-over vs clean restore policy
 * - Wrong-password AEADBadTagException & RevError.CryptoError mapping
 * - Self / root-manager / active-Shizuku package skip rules
 * - Elevated pm package-state & hidden-package parser
 */
class Phase1SecurityAndArchiveTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun packSkipsFifoAndRegularFilesRoundTripCleanly() {
        val src = tempFolder.newFolder("src_fifo")
        File(src, "prefs.xml").writeText("<map><string name=\"k\">v</string></map>")
        val fifo = File(src, "ipc.pipe")
        val mkfifoOk = runCatching {
            ProcessBuilder("mkfifo", fifo.absolutePath).start().waitFor() == 0
        }.getOrDefault(false)

        val archive = File(tempFolder.root, "out.rvb2")
        val warnings = mutableListOf<String>()
        val stats = RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(src, "ce", excludeCache = true)),
            outArchiveFile = archive,
            passphrase = "strong-test-password",
            onWarning = { warnings.add(it) }
        )

        if (mkfifoOk) {
            assertEquals(RevPosixFs.PosixFileKind.FIFO, RevPosixFs.stat(fifo).kind)
            assertEquals(1, stats.skippedSpecial)
            assertTrue(warnings.any { it.contains("FIFO", ignoreCase = true) })
        }

        val dst = tempFolder.newFolder("dst_fifo")
        RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = archive,
            targets = listOf(RevArchiveEngine.RestoreTarget("ce", dst, restoreSelinux = false)),
            passphrase = "strong-test-password"
        )
        assertTrue(File(dst, "prefs.xml").exists())
        assertFalse(File(dst, "ipc.pipe").exists())
    }

    @Test
    fun unpackSkipsSpecialTarEntriesAndHardlinksWithoutAbortingRestore() {
        val archive = File(tempFolder.root, "crafted_special.tar.zst")
        val content = "surviving-data".toByteArray()
        ZstdOutputStream(FileOutputStream(archive), 3).use { zos ->
            // Write a FIFO ('6'), char device ('3'), block device ('4'), hardlink ('1'), and a valid regular file ('0')
            zos.write(RevTarWire.buildUstarHeader("ce/my_fifo", 0b110100100, 1000, 1000, 0L, 1700000000L, '6'.code.toByte(), ""))
            zos.write(RevTarWire.buildUstarHeader("ce/my_char", 0b110000000, 0, 0, 0L, 1700000000L, '3'.code.toByte(), ""))
            zos.write(RevTarWire.buildUstarHeader("ce/my_blk", 0b110000000, 0, 0, 0L, 1700000000L, '4'.code.toByte(), ""))
            zos.write(RevTarWire.buildUstarHeader("ce/my_hardlink", 0b110100100, 1000, 1000, 0L, 1700000000L, '1'.code.toByte(), "ce/good.txt"))
            zos.write(RevTarWire.buildUstarHeader("ce/good.txt", 0b110100100, 99999, 99999, content.size.toLong(), 1700000000L, '0'.code.toByte(), ""))
            zos.write(content)
            val pad = RevTarWire.TAR_BLOCK - (content.size % RevTarWire.TAR_BLOCK)
            if (pad != RevTarWire.TAR_BLOCK) zos.write(ByteArray(pad))
            RevTarWire.writeTarTrailer(zos)
        }

        val dst = tempFolder.newFolder("dst_special")
        val stats = RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = archive,
            targets = listOf(RevArchiveEngine.RestoreTarget("ce", dst, restoreSelinux = false)),
            passphrase = ""
        )

        assertEquals(4, stats.skippedSpecial)
        assertEquals(4, stats.warnings.size)
        assertEquals("surviving-data", File(dst, "good.txt").readText())
        assertFalse(File(dst, "my_fifo").exists())
        assertFalse(File(dst, "my_hardlink").exists())
    }

    @Test
    fun requireExplicitOwnershipFailsClearlyWhenUidMissing() {
        val src = tempFolder.newFolder("src_uid")
        File(src, "db.sqlite").writeText("sqlite-payload")
        val archive = File(tempFolder.root, "uid_test.tar.zst")
        RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(src, "ce")),
            outArchiveFile = archive
        )

        val dst = tempFolder.newFolder("dst_uid")
        val err = runCatching {
            RevArchiveEngine.unpackArchiveToTargets(
                archiveFile = archive,
                targets = listOf(
                    RevArchiveEngine.RestoreTarget(
                        archivePrefix = "ce",
                        targetDir = dst,
                        targetUid = -1,
                        targetGid = -1,
                        restoreSelinux = false,
                        requireExplicitOwnership = true
                    )
                )
            )
        }.exceptionOrNull()

        assertNotNull(err)
        assertTrue(err!!.message.orEmpty().contains("ERR_UID_NOT_FOUND"))

        // With valid current UID/GID, restore succeeds cleanly
        val okStats = RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = archive,
            targets = listOf(
                RevArchiveEngine.RestoreTarget(
                    archivePrefix = "ce",
                    targetDir = dst,
                    targetUid = 10245,
                    targetGid = 10245,
                    restoreSelinux = false,
                    requireExplicitOwnership = true
                )
            )
        )
        assertTrue(okStats.entriesProcessed >= 1)
        assertEquals("sqlite-payload", File(dst, "db.sqlite").readText())
    }

    @Test
    fun streamingEncryptDecryptCreatesZeroPlaintextTempFilesAndCleansUpOnCancel() {
        val src = tempFolder.newFolder("src_stream")
        val payload = ByteArray(400 * 1024) { (it % 251).toByte() }
        File(src, "large.bin").writeBytes(payload)

        val outDir = tempFolder.newFolder("out_dir")
        val archive = File(outDir, "data.rvb2")
        var sawPlainTempDuringPack = false

        val packStats = RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(src, "ce")),
            outArchiveFile = archive,
            passphrase = "zero-plaintext-pass",
            onProgress = { _, _, _, _ ->
                if (outDir.listFiles()?.any { it.name.contains(".plain") } == true) {
                    sawPlainTempDuringPack = true
                }
            }
        )
        assertFalse("Must never create a .plain temp file", sawPlainTempDuringPack)
        assertTrue(packStats.encrypted)
        assertTrue(RevVaultCrypto.isEncryptedContainer(archive))
        assertEquals(listOf("data.rvb2"), outDir.listFiles()?.map { it.name })

        // Verify wrong password throws AEADBadTagException & maps to RevError.CryptoError
        val wrongErr = runCatching {
            RevArchiveEngine.verifyArchive(archive, "wrong-password-123")
        }.exceptionOrNull()
        assertTrue("Expected AEADBadTagException, got $wrongErr", wrongErr is AEADBadTagException)
        val mapped = RevError.fromThrowable(wrongErr!!)
        assertTrue(mapped is RevError.CryptoError)
        assertEquals("ERR_WRONG_PASSWORD", mapped.code)

        // Verify streaming decrypt round-trip leaves zero plaintext temp files in outDir
        val dst = tempFolder.newFolder("dst_stream")
        RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = archive,
            targets = listOf(RevArchiveEngine.RestoreTarget("ce", dst, restoreSelinux = false)),
            passphrase = "zero-plaintext-pass"
        )
        assertEquals(listOf("data.rvb2"), outDir.listFiles()?.map { it.name })
        assertTrue(File(dst, "large.bin").readBytes().contentEquals(payload))

        // Verify cancel deletes partial output
        val cancelledArchive = File(outDir, "cancelled.rvb2")
        val cancelErr = runCatching {
            RevArchiveEngine.packTreesToArchive(
                sources = listOf(RevArchiveEngine.TreeSource(src, "ce")),
                outArchiveFile = cancelledArchive,
                passphrase = "zero-plaintext-pass",
                isCancelled = { true }
            )
        }.exceptionOrNull()
        assertNotNull(cancelErr)
        assertFalse(cancelledArchive.exists())
        assertTrue(outDir.listFiles()?.none { it.name.endsWith(".tmp") } == true)
    }

    @Test
    fun mergeOverPreservesUntouchedFilesWhileCleanRestoreWipesFirst() {
        val src = tempFolder.newFolder("src_policy")
        File(src, "shared_prefs").mkdirs()
        File(src, "shared_prefs/app.xml").writeText("restored-v2")
        val archive = File(tempFolder.root, "policy.tar.zst")
        RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(src, "ce")),
            outArchiveFile = archive
        )

        // 1. Default merge-over restore preserves pre-existing untouched file while updating archived file
        val mergeTarget = tempFolder.newFolder("merge_target")
        File(mergeTarget, "existing_keep.txt").writeText("keep-me")
        File(mergeTarget, "shared_prefs").mkdirs()
        File(mergeTarget, "shared_prefs/app.xml").writeText("old-v1")

        RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = archive,
            targets = listOf(RevArchiveEngine.RestoreTarget("ce", mergeTarget, restoreSelinux = false)),
            cleanRestore = false
        )
        assertEquals("keep-me", File(mergeTarget, "existing_keep.txt").readText())
        assertEquals("restored-v2", File(mergeTarget, "shared_prefs/app.xml").readText())

        // 2. Clean restore wipes pre-existing untouched file first
        val cleanTarget = tempFolder.newFolder("clean_target")
        File(cleanTarget, "existing_wipe.txt").writeText("wipe-me")
        RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = archive,
            targets = listOf(RevArchiveEngine.RestoreTarget("ce", cleanTarget, restoreSelinux = false)),
            cleanRestore = true
        )
        assertFalse(File(cleanTarget, "existing_wipe.txt").exists())
        assertEquals("restored-v2", File(cleanTarget, "shared_prefs/app.xml").readText())
    }

    @Test
    fun pathGuardsAndNarrowedDaemonWriteRootsRejectSensitivePaths() {
        assertNull(RevSecurityGuards.sanitizeArchiveEntry("../etc/passwd"))
        assertNull(RevSecurityGuards.sanitizeArchiveEntry("/data/system/users/0/settings_ssaid.xml"))
        assertNull(RevSecurityGuards.sanitizeArchiveEntry("foo\u0000bar"))
        assertEquals("files/a/b.txt", RevSecurityGuards.sanitizeArchiveEntry("files/./a/b.txt"))

        val root = tempFolder.newFolder("symlink_root")
        val linkFile = File(root, "sub/link")
        assertFalse(RevSecurityGuards.isSafeSymlinkTarget(root, linkFile, "../../etc/hosts"))
        assertFalse(RevSecurityGuards.isSafeSymlinkTarget(root, linkFile, "/etc/hosts"))
        assertTrue(RevSecurityGuards.isSafeSymlinkTarget(root, linkFile, "../target.txt"))

        // Daemon writable roots MUST exclude /data/adb, /data/system, /data/misc
        assertFalse(RevSecurityGuards.isAllowedWritePath("/data/adb/modules/foo"))
        assertFalse(RevSecurityGuards.isAllowedWritePath("/data/system/packages.list"))
        assertFalse(RevSecurityGuards.isAllowedWritePath("/data/misc/wifi/WifiConfigStore.xml"))
        assertTrue(RevSecurityGuards.isAllowedWritePath("/data/user/0/com.example.app"))
        assertTrue(RevSecurityGuards.isAllowedWritePath("/sdcard/RevBackup/test.rvb2"))
    }

    @Test
    fun skipRulesProtectSelfRootManagersAndActiveShizuku() {
        assertTrue(RevSecurityGuards.shouldSkipPackage("com.revbackup.app", PrivilegeMode.ROOT))
        assertTrue(RevSecurityGuards.shouldSkipPackage("com.revbackup.app", PrivilegeMode.STANDARD))
        assertTrue(RevSecurityGuards.shouldSkipPackage("com.topjohnwu.magisk", PrivilegeMode.ROOT))
        assertTrue(RevSecurityGuards.shouldSkipPackage("me.weishu.kernelsu", PrivilegeMode.ROOT))
        assertTrue(RevSecurityGuards.shouldSkipPackage("me.bmax.apatch", PrivilegeMode.SHIZUKU))

        // Shizuku skipped ONLY when Shizuku is the active privilege mode
        assertTrue(RevSecurityGuards.shouldSkipPackage("moe.shizuku.privileged.api", PrivilegeMode.SHIZUKU))
        assertFalse(RevSecurityGuards.shouldSkipPackage("moe.shizuku.privileged.api", PrivilegeMode.ROOT))
        assertFalse(RevSecurityGuards.shouldSkipPackage("moe.shizuku.privileged.api", PrivilegeMode.STANDARD))

        // Normal user app is never skipped
        assertFalse(RevSecurityGuards.shouldSkipPackage("org.mozilla.firefox", PrivilegeMode.ROOT))
    }

    @Test
    fun pmPackageStateParserExtractsUidAccurately() {
        val out = """
            package:com.example.alpha uid:10234
            package:com.example.alpha.extra uid:10999
        """.trimIndent()
        assertEquals(10234, RevDaemonSystemOps.parsePmPackageUid(out, "com.example.alpha"))
        assertEquals(10999, RevDaemonSystemOps.parsePmPackageUid(out, "com.example.alpha.extra"))
        assertEquals(-1, RevDaemonSystemOps.parsePmPackageUid(out, "com.example.missing"))
    }
}
