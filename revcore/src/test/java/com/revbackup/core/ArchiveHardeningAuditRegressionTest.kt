package com.revbackup.core

import com.revbackup.core.archive.ArchiveCodecEngine
import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.archive.RevFolderIncrementalEngine
import com.revbackup.core.archive.RevMirrorEngine
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.archive.RevSnapshotEngine
import com.revbackup.core.archive.RevTarWire
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.security.RevSecurityGuards
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

class ArchiveHardeningAuditRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun item17_cleanRestoreDoesNotWipeTargetOnWrongPasswordOrTruncatedArchive() {
        val src = tempFolder.newFolder("src17")
        File(src, "fresh.txt").writeText("fresh-data")
        val encArchive = File(tempFolder.root, "enc17.tar.zst.rvb2")
        RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(src, "")),
            outArchiveFile = encArchive,
            passphrase = "correct-password-17"
        )

        val target = tempFolder.newFolder("target17")
        val existing = File(target, "important_existing.txt").apply { writeText("do-not-lose-me") }

        // Wrong passphrase with cleanRestore=true must NOT wipe existing data
        var wrongPassFailed = false
        try {
            RevArchiveEngine.unpackArchiveToTargets(
                archiveFile = encArchive,
                targets = listOf(RevArchiveEngine.RestoreTarget("", target, restoreSelinux = false)),
                passphrase = "wrong-password-17",
                cleanRestore = true
            )
        } catch (_: Throwable) {
            wrongPassFailed = true
        }
        assertTrue("Wrong password must throw", wrongPassFailed)
        assertTrue("Existing file must survive failed clean restore", existing.exists())
        assertEquals("do-not-lose-me", existing.readText())

        // Truncated plain TAR with cleanRestore=true must NOT wipe existing data
        val plainTar = File(tempFolder.root, "plain17.tar")
        RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(src, "")),
            outArchiveFile = plainTar,
            codec = "none"
        )
        val truncatedTar = File(tempFolder.root, "trunc17.tar")
        truncatedTar.writeBytes(plainTar.readBytes().copyOf(plainTar.length().toInt() - 600))

        var truncFailed = false
        try {
            RevArchiveEngine.unpackArchiveToTargets(
                archiveFile = truncatedTar,
                targets = listOf(RevArchiveEngine.RestoreTarget("", target, restoreSelinux = false)),
                cleanRestore = true
            )
        } catch (_: EOFException) {
            truncFailed = true
        }
        assertTrue("Truncated archive must throw EOFException", truncFailed)
        assertTrue("Existing file must survive truncated clean restore", existing.exists())
        assertEquals("do-not-lose-me", existing.readText())
    }

    @Test
    fun item19_selinuxMcsCompatibilityDetectsReinstallCategoryChange() {
        assertTrue(
            RevPosixFs.isSelinuxMcsCompatible(
                "u:object_r:app_data_file:s0:c12,c256,c512,c768",
                "u:object_r:app_data_file:s0:c12,c256,c512,c768"
            )
        )
        assertFalse(
            RevPosixFs.isSelinuxMcsCompatible(
                "u:object_r:app_data_file:s0:c12,c256,c512,c768",
                "u:object_r:app_data_file:s0:c44,c256,c512,c768"
            )
        )
        assertFalse(
            RevPosixFs.isSelinuxMcsCompatible(
                "u:object_r:app_data_file:s0:c12,c256",
                null
            )
        )
    }

    @Test
    fun item20_nonCleanRestorePreservesExecutableModeAndMtime() {
        val src = tempFolder.newFolder("src20")
        val script = File(src, "run.sh").apply {
            writeText("#!/bin/sh\necho hi\n")
            setExecutable(true, false)
        }
        val fixedMtimeSec = 1_700_000_000L
        script.setLastModified(fixedMtimeSec * 1000L)

        val archive = File(tempFolder.root, "mode20.tar.zst")
        RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(src, "")),
            outArchiveFile = archive
        )

        val target = tempFolder.newFolder("target20")
        File(target, "keep.txt").writeText("untouched")

        RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = archive,
            targets = listOf(RevArchiveEngine.RestoreTarget("", target, restoreSelinux = false)),
            cleanRestore = false
        )

        val restoredScript = File(target, "run.sh")
        assertTrue(restoredScript.exists())
        assertTrue("Executable bit must be preserved in non-clean restore", restoredScript.canExecute())
        assertEquals(fixedMtimeSec, restoredScript.lastModified() / 1000L)
        assertTrue("Existing file preserved in merge", File(target, "keep.txt").exists())
    }

    @Test
    fun item21_verifyArchiveChecksHeaderChecksumEofAndExpectedSha256() {
        val src = tempFolder.newFolder("src21")
        File(src, "hello.txt").writeText("hello-world-21")
        val archive = File(tempFolder.root, "good21.tar.zst")
        val packed = RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(src, "")),
            outArchiveFile = archive
        )

        // Matching expectedSha256 succeeds
        val verified = RevArchiveEngine.verifyArchive(archive, expectedSha256 = packed.archiveSha256)
        assertEquals(1, verified.entriesProcessed)
        assertEquals(packed.archiveSha256, verified.archiveSha256)

        // Wrong expectedSha256 throws SecurityException
        var shaRejected = false
        try {
            RevArchiveEngine.verifyArchive(archive, expectedSha256 = "0".repeat(64))
        } catch (_: SecurityException) {
            shaRejected = true
        }
        assertTrue("verifyArchive must fail on SHA-256 mismatch", shaRejected)

        // Corrupt TAR header checksum throws IOException
        val plainTar = File(tempFolder.root, "plain21.tar")
        RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(src, "")),
            outArchiveFile = plainTar,
            codec = "none"
        )
        val corruptBytes = plainTar.readBytes()
        corruptBytes[5] = (corruptBytes[5].toInt() xor 0xFF).toByte()
        val corruptTar = File(tempFolder.root, "corrupt21.tar").apply { writeBytes(corruptBytes) }
        var hdrRejected = false
        try {
            RevArchiveEngine.verifyArchive(corruptTar)
        } catch (_: IOException) {
            hdrRejected = true
        }
        assertTrue("verifyArchive must reject invalid TAR header checksum", hdrRejected)

        // Truncated TAR without two zero blocks throws EOFException
        val truncTar = File(tempFolder.root, "trunc21.tar").apply {
            writeBytes(plainTar.readBytes().copyOf(plainTar.length().toInt() - 512))
        }
        var truncRejected = false
        try {
            RevArchiveEngine.verifyArchive(truncTar)
        } catch (_: EOFException) {
            truncRejected = true
        }
        assertTrue("verifyArchive must reject TAR missing end-of-archive zero blocks", truncRejected)
    }

    @Test
    fun item22_absoluteSymlinkInsideAppAllowedAndEscapingSymlinkSkippedWithWarning() {
        val target = tempFolder.newFolder("target22")
        val innerReal = File(target, "files/bin/tool")
        val intraAppAbsTarget = innerReal.canonicalPath

        // Build TAR with: normal file + safe intra-app absolute symlink + escaping /etc/passwd symlink
        val tarFile = File(tempFolder.root, "symlinks22.tar")
        FileOutputStream(tarFile).use { fos ->
            val payload = "binary-data".toByteArray()
            fos.write(RevTarWire.buildUstarHeader("files/bin/tool", 0b111101101, 0, 0, payload.size.toLong(), 1_700_000_000L, '0'.code.toByte(), ""))
            fos.write(payload)
            fos.write(ByteArray(RevTarWire.TAR_BLOCK - payload.size))

            // Safe absolute symlink pointing inside targetDir (e.g., Termux)
            val safeStat = RevPosixFs.PosixStat(0, 0, 0b111111111, 1_700_000_000L, 0L, false, true, intraAppAbsTarget, null)
            RevTarWire.writeTarEntry(fos, "files/bin/tool_abs_link", safeStat, null, ByteArray(4096))

            // Unsafe absolute symlink pointing outside targetDir
            val unsafeStat = RevPosixFs.PosixStat(0, 0, 0b111111111, 1_700_000_000L, 0L, false, true, "/etc/passwd", null)
            RevTarWire.writeTarEntry(fos, "files/escape_link", unsafeStat, null, ByteArray(4096))

            RevTarWire.writeTarTrailer(fos)
        }

        val warnings = mutableListOf<String>()
        RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = tarFile,
            targets = listOf(RevArchiveEngine.RestoreTarget("", target, restoreSelinux = false)),
            cleanRestore = true,
            onWarning = { warnings.add(it) }
        )

        assertTrue("Regular file must restore even when an unsafe symlink is present", innerReal.exists())
        assertEquals("binary-data", innerReal.readText())
        assertTrue("Intra-app absolute symlink must be preserved", RevPosixFs.isSymlink(File(target, "files/bin/tool_abs_link")))
        assertFalse("Escaping symlink must not be created", RevPosixFs.isReadableLinkOrFile(File(target, "files/escape_link")))
        assertTrue("Escaping symlink must emit a warning", warnings.any { it.contains("escape_link") })
    }

    @Test
    fun item24_mirrorSkipsPruneOnWalkErrorAndCopiesAtomically() {
        val src = tempFolder.newFolder("mirror_src24")
        val dst = tempFolder.newFolder("mirror_dst24")
        File(src, "keep.txt").writeText("v1")
        val sub = File(src, "secret_dir").apply { mkdirs() }
        File(sub, "inside.txt").writeText("secret")

        val first = RevMirrorEngine.syncTree(src, dst)
        assertEquals(2, first.copiedFiles)
        assertEquals(0, first.walkErrors)

        // Make subdirectory unreadable (if host OS enforces non-root chmod 000)
        val unreadableApplied = sub.setReadable(false, false) && sub.setExecutable(false, false)
        try {
            if (unreadableApplied && sub.listFiles() == null) {
                File(dst, "extra_in_mirror.txt").writeText("should-not-be-pruned-on-error")
                val res = RevMirrorEngine.syncTree(src, dst, deleteExtraneous = true)
                assertTrue("Walk error must be recorded on EACCES", res.walkErrors > 0)
                assertEquals("Must not delete extraneous files when source walk failed", 0, res.deletedFiles)
                assertTrue(File(dst, "extra_in_mirror.txt").exists())
            }
        } finally {
            sub.setReadable(true, false)
            sub.setExecutable(true, false)
        }
    }

    @Test
    fun item25_snapshotSingleArgon2PerRepoAuthenticatedManifestChunkVerifyAndSafePrune() {
        val prevDeriver = RevVaultCrypto.argon2idDeriver
        val kdfCalls = AtomicInteger(0)
        RevVaultCrypto.clearSessionCache()
        RevVaultCrypto.argon2idDeriver = { pass, salt ->
            kdfCalls.incrementAndGet()
            val md = MessageDigest.getInstance("SHA-256")
            md.update(String(pass).toByteArray(Charsets.UTF_8))
            md.update(salt)
            md.digest()
        }
        try {
            val src = tempFolder.newFolder("snap_src25")
            val repo = tempFolder.newFolder("snap_repo25")
            // 4 distinct chunks (> 900 KiB) so per-chunk KDF would have triggered 4+ times
            val bigData = ByteArray(900 * 1024).also { java.util.Random(42L).nextBytes(it) }
            File(src, "big.bin").writeBytes(bigData)

            val snap = RevSnapshotEngine.createSnapshot(src, repo, passphrase = "repo-secret-25")
            assertTrue("Should write multiple chunks", snap.newChunksWritten >= 3)
            assertEquals("Argon2id must run strictly ONCE per repo on backup", 1, kdfCalls.get())

            // Clear cache and restore: Argon2id must run strictly ONCE for the entire multi-chunk restore
            RevVaultCrypto.clearSessionCache()
            kdfCalls.set(0)
            val restoreTarget = tempFolder.newFolder("snap_restore25")
            val restored = RevSnapshotEngine.restoreSnapshot(
                repoDir = repo,
                snapshotId = snap.snapshotId,
                targetDir = restoreTarget,
                passphrase = "repo-secret-25",
                cleanRestore = true
            )
            assertEquals(1, restored)
            assertArrayEquals(bigData, File(restoreTarget, "big.bin").readBytes())
            assertEquals("Argon2id must run strictly ONCE per repo on restore", 1, kdfCalls.get())

            // Tampered manifest must fail BEFORE wiping target
            val existingMarker = File(restoreTarget, "existing_before_tamper.txt").apply { writeText("safe") }
            val manifestFile = File(File(repo, "snapshots"), "${snap.snapshotId}.revsnap")
            val origManifest = manifestFile.readText()
            manifestFile.writeText(origManifest.replace("note=", "note=tampered"))
            var tamperRejected = false
            try {
                RevSnapshotEngine.restoreSnapshot(repo, snap.snapshotId, restoreTarget, "repo-secret-25", cleanRestore = true)
            } catch (_: SecurityException) {
                tamperRejected = true
            }
            assertTrue("Tampered encrypted snapshot manifest must be rejected", tamperRejected)
            assertTrue("Target must not be wiped on tampered manifest", existingMarker.exists())
            manifestFile.writeText(origManifest)

            // Prune must never delete .tmp chunks and must not reap chunks if any manifest is unparseable
            val tmpChunk = File(File(repo, "chunks"), "ff/deadbeef.rvb2.tmp").apply {
                parentFile?.mkdirs()
                writeText("in-flight")
            }
            val corruptManifest = File(File(repo, "snapshots"), "broken_corrupt.revsnap").apply {
                writeText("NOT_A_VALID_MANIFEST")
            }
            val orphanChunk = File(File(repo, "chunks"), "aa/0000000000000000000000000000000000000000000000000000000000000000.rvb2").apply {
                parentFile?.mkdirs()
                writeText("orphan")
            }
            val pruneWithCorrupt = RevSnapshotEngine.pruneSnapshots(repo, RevSnapshotEngine.RetentionPolicy(keepLast = 1))
            assertEquals(1, pruneWithCorrupt.unparseableManifests)
            assertEquals("Must reap 0 chunks when an unparseable manifest exists", 0, pruneWithCorrupt.deletedChunks)
            assertTrue("Orphan chunk preserved when manifest parse fails", orphanChunk.exists())
            assertTrue(".tmp in-flight chunk preserved", tmpChunk.exists())

            corruptManifest.delete()
            val pruneClean = RevSnapshotEngine.pruneSnapshots(repo, RevSnapshotEngine.RetentionPolicy(keepLast = 1))
            assertEquals(0, pruneClean.unparseableManifests)
            assertEquals(1, pruneClean.deletedChunks)
            assertFalse("Orphan chunk reaped once manifests are healthy", orphanChunk.exists())
            assertTrue(".tmp in-flight chunk must STILL never be deleted by prune", tmpChunk.exists())
        } finally {
            RevVaultCrypto.argon2idDeriver = prevDeriver
            RevVaultCrypto.clearSessionCache()
        }
    }

    @Test
    fun item26_archiveCodecPreservesDotfilesAndLeadingDotDirs() = runBlocking {
        val src = tempFolder.newFolder("dot_src26")
        File(src, ".config/app.conf").apply {
            parentFile?.mkdirs()
            writeText("theme=dark")
        }
        File(src, ".env").writeText("KEY=VAL")

        val archive = File(tempFolder.root, "dotfiles26.tar.zst")
        ArchiveCodecEngine.packDirectoryToTarZst(src, archive).getOrThrow()

        val dst = tempFolder.newFolder("dot_dst26")
        ArchiveCodecEngine.extractTarZst(archive, dst).getOrThrow()

        assertTrue(".config/app.conf must preserve leading dot", File(dst, ".config/app.conf").exists())
        assertEquals("theme=dark", File(dst, ".config/app.conf").readText())
        assertTrue(".env must preserve leading dot", File(dst, ".env").exists())
        assertFalse("Must NOT strip dot into config/app.conf", File(dst, "config/app.conf").exists())
    }

    @Test
    fun item29_incrementalRelocatedStoreSameSizeEditRealJsonAndShaVerify() {
        val src = tempFolder.newFolder("inc_src29")
        val backupsRoot = tempFolder.newFolder("inc_store29")
        val f1 = File(src, "alpha.txt").apply { writeText("AAAA") }
        val tricky = File(src, "weird [1] {ok}.txt").apply { writeText("hello") }
        val toDelete = File(src, "remove_me.txt").apply { writeText("bye") }

        val base = RevFolderIncrementalEngine.createIncrementalBackup(src, backupsRoot, "docs")
        assertFalse(base.isDelta)

        // Same-size edit with identical second timestamp must STILL be detected
        val origMtime = f1.lastModified()
        f1.writeText("BBBB")
        f1.setLastModified(origMtime)
        toDelete.delete()

        val delta = RevFolderIncrementalEngine.createIncrementalBackup(src, backupsRoot, "docs")
        assertTrue(delta.isDelta)
        assertEquals(1, delta.changedFiles)
        assertTrue("remove_me.txt" in delta.deletedPaths)

        // Relocate the ENTIRE backup store to a new directory (invalidating old absolute paths!)
        val movedRoot = File(tempFolder.root, "inc_store29_MOVED")
        assertTrue(backupsRoot.renameTo(movedRoot))
        val movedDelta = File(movedRoot, delta.outDir.name)

        val validation = RevFolderIncrementalEngine.validateChain(movedDelta)
        assertTrue("Relocated chain must remain valid via sibling backup ID: ${validation.message}", validation.valid)
        assertEquals(2, validation.chain.size)

        val restored = tempFolder.newFolder("inc_restored29")
        RevFolderIncrementalEngine.restoreIncrementalChain(movedDelta.absolutePath, restored)
        assertEquals("BBBB", File(restored, "alpha.txt").readText())
        assertEquals("hello", File(restored, tricky.name).readText())
        assertFalse(File(restored, "remove_me.txt").exists())

        // Corrupting the delta archive must fail SHA-256 verification during chain restore
        val deltaArc = File(movedDelta, delta.archiveFile!!.name)
        val bytes = deltaArc.readBytes()
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
        deltaArc.writeBytes(bytes)

        var shaMismatch = false
        try {
            RevFolderIncrementalEngine.restoreIncrementalChain(movedDelta.absolutePath, tempFolder.newFolder("inc_bad29"))
        } catch (_: SecurityException) {
            shaMismatch = true
        }
        assertTrue("Chain restore must reject archive with SHA-256 mismatch", shaMismatch)
    }

    @Test
    fun sparseSingleEntryExtractReconstructsHolesAccurately() {
        val tarFile = File(tempFolder.root, "sparse_single.tar")
        val realSize = 128L * 1024L
        val extentOffset = 65536L
        val extentPayload = "SPARSE_PAYLOAD_AT_64K".toByteArray(Charsets.UTF_8)

        FileOutputStream(tarFile).use { fos ->
            val pax = linkedMapOf(
                RevTarWire.PAX_GNU_SPARSE_MAJOR to "0".toByteArray(),
                RevTarWire.PAX_GNU_SPARSE_MINOR to "1".toByteArray(),
                RevTarWire.PAX_GNU_SPARSE_NAME to "disk.img".toByteArray(),
                RevTarWire.PAX_GNU_SPARSE_REALSIZE to realSize.toString().toByteArray(),
                RevTarWire.PAX_GNU_SPARSE_SIZE to realSize.toString().toByteArray(),
                RevTarWire.PAX_GNU_SPARSE_MAP to "$extentOffset,${extentPayload.size}".toByteArray()
            )
            val paxPayload = RevTarWire.buildPaxPayloadBinary(pax)
            fos.write(RevTarWire.buildUstarHeader("PaxHeaders.0/disk.img", 0b110100100, 0, 0, paxPayload.size.toLong(), 1_700_000_000L, 'x'.code.toByte(), ""))
            fos.write(paxPayload)
            val paxRem = paxPayload.size % RevTarWire.TAR_BLOCK
            if (paxRem != 0) fos.write(ByteArray(RevTarWire.TAR_BLOCK - paxRem))

            fos.write(RevTarWire.buildUstarHeader("disk.img", 0b110100100, 0, 0, extentPayload.size.toLong(), 1_700_000_000L, '0'.code.toByte(), ""))
            fos.write(extentPayload)
            val dataRem = extentPayload.size % RevTarWire.TAR_BLOCK
            if (dataRem != 0) fos.write(ByteArray(RevTarWire.TAR_BLOCK - dataRem))
            RevTarWire.writeTarTrailer(fos)
        }

        val outFile = File(tempFolder.root, "extracted_disk.img")
        assertTrue(RevArchiveEngine.extractSingleEntry(tarFile, "disk.img", outFile))
        assertEquals(realSize, outFile.length())
        RandomAccessFile(outFile, "r").use { raf ->
            // Hole at start must be zeros
            val head = ByteArray(16)
            raf.readFully(head)
            assertTrue(head.all { it == 0.toByte() })

            // Data at 64 KiB must match exactly
            raf.seek(extentOffset)
            val got = ByteArray(extentPayload.size)
            raf.readFully(got)
            assertArrayEquals(extentPayload, got)
        }
    }

    @Test
    fun inlineExpectedSha256VerifiesPlainAndEncryptedSinglePassAndProtectsCleanTargetOnMismatch() {
        val src = tempFolder.newFolder("inline_sha_src")
        File(src, "nested/config.json").apply {
            parentFile?.mkdirs()
            writeText("{\"fast\":true}")
        }
        val readOnlyDir = File(src, "readonly_dir").apply {
            mkdirs()
            File(this, "secret.txt").writeText("inside-readonly")
            setWritable(false, false)
        }
        try {
            val plainArchive = File(tempFolder.root, "inline_plain.tar.zst")
            val plainPacked = RevArchiveEngine.packTreesToArchive(
                sources = listOf(RevArchiveEngine.TreeSource(src, "")),
                outArchiveFile = plainArchive
            )

            val encArchive = File(tempFolder.root, "inline_enc.tar.zst.rvb2")
            val encPacked = RevArchiveEngine.packTreesToArchive(
                sources = listOf(RevArchiveEngine.TreeSource(src, "")),
                outArchiveFile = encArchive,
                passphrase = "fast-restore-pass"
            )

            // 1. Wrong expectedSha256 with cleanRestore=true must throw ERR_VERIFY BEFORE touching targetDir
            val protectedTarget = tempFolder.newFolder("inline_protected_target")
            val precious = File(protectedTarget, "precious.db").apply { writeText("keep-me-safe") }
            var mismatchErr: SecurityException? = null
            try {
                RevArchiveEngine.unpackArchiveToTargets(
                    archiveFile = plainArchive,
                    targets = listOf(RevArchiveEngine.RestoreTarget("", protectedTarget, restoreSelinux = false)),
                    cleanRestore = true,
                    expectedSha256 = "f".repeat(64)
                )
            } catch (e: SecurityException) {
                mismatchErr = e
            }
            assertTrue("Mismatched expectedSha256 must throw ERR_VERIFY", mismatchErr?.message?.contains("ERR_VERIFY") == true)
            assertTrue("Existing target file must survive pre-commit SHA mismatch", precious.exists())
            assertEquals("keep-me-safe", precious.readText())
            assertFalse("Staged files must not be merged on SHA mismatch", File(protectedTarget, "nested/config.json").exists())

            // 2. Matching expectedSha256 succeeds in single pass for plain .tar.zst (with skippable index footer + read-only dir)
            val plainTarget = tempFolder.newFolder("inline_plain_target")
            RevArchiveEngine.unpackArchiveToTargets(
                archiveFile = plainArchive,
                targets = listOf(RevArchiveEngine.RestoreTarget("", plainTarget, restoreSelinux = false)),
                cleanRestore = true,
                expectedSha256 = plainPacked.archiveSha256
            )
            assertEquals("{\"fast\":true}", File(plainTarget, "nested/config.json").readText())
            assertEquals("inside-readonly", File(plainTarget, "readonly_dir/secret.txt").readText())

            // 3. Matching expectedSha256 succeeds in single pass for encrypted .tar.zst.rvb2
            val encTarget = tempFolder.newFolder("inline_enc_target")
            RevArchiveEngine.unpackArchiveToTargets(
                archiveFile = encArchive,
                targets = listOf(RevArchiveEngine.RestoreTarget("", encTarget, restoreSelinux = false)),
                passphrase = "fast-restore-pass",
                cleanRestore = true,
                expectedSha256 = encPacked.archiveSha256
            )
            assertEquals("{\"fast\":true}", File(encTarget, "nested/config.json").readText())
            assertEquals("inside-readonly", File(encTarget, "readonly_dir/secret.txt").readText())
        } finally {
            readOnlyDir.setWritable(true, false)
        }
    }

    @Test
    fun auditMicroBugs_privateDataLibPreservationCacheGidSnapshotWrongPassAndWrappedAead() {
        // 1. Private app data root matcher & cacheGid formula
        assertTrue(RevPosixFs.isPrivateAppDataRoot(File("/data/user/0/com.whatsapp")))
        assertTrue(RevPosixFs.isPrivateAppDataRoot(File("/data/user_de/10/com.whatsapp")))
        assertTrue(RevPosixFs.isPrivateAppDataRoot(File("/data/data/com.whatsapp")))
        assertFalse(RevPosixFs.isPrivateAppDataRoot(File("/data/user/0/com.whatsapp/files")))
        assertFalse(RevPosixFs.isPrivateAppDataRoot(File("/storage/emulated/0/Android/data/com.whatsapp")))
        assertTrue(RevPosixFs.isDirectMediaBackingPath(File("/data/media/0/Android/data/com.whatsapp")))
        assertEquals(20245, RevPosixFs.computeCacheGidForUid(10245))

        // 2. Preserving top-level installd `lib` symlink during wipeDirectoryContents
        val fakeAppDir = tempFolder.newFolder("fake_app_data")
        val fakeApkLibDir = tempFolder.newFolder("fake_apk_arm64").apply {
            File(this, "libnative.so").writeText("ELF")
        }
        val libLink = File(fakeAppDir, "lib")
        assertTrue(RevPosixFs.createSymlink(fakeApkLibDir.absolutePath, libLink))
        val staleDb = File(fakeAppDir, "databases/old.db").apply {
            parentFile?.mkdirs()
            writeText("old")
        }
        RevPosixFs.wipeDirectoryContents(fakeAppDir, preserveTopLevelNames = setOf("lib"))
        assertFalse("Stale data must be wiped", staleDb.exists())
        assertTrue("installd native lib symlink must survive clean wipe", RevPosixFs.isSymlink(libLink))
        assertTrue("Underlying native .so inside APK dir must remain untouched", File(fakeApkLibDir, "libnative.so").exists())

        // 3. Nested IOException wrapping AEADBadTagException must be detected as wrong password
        val wrappedAead = IOException("Decompression failed", javax.crypto.AEADBadTagException("mac check in GCM failed"))
        assertTrue(com.revbackup.core.crypto.RevPasswordKeyring.isWrongPasswordError(wrappedAead))
        assertFalse(com.revbackup.core.crypto.RevPasswordKeyring.isWrongPasswordError(IOException("Disk full")))

        // 4. Encrypted snapshot wrong passphrase must emit ERR_WRONG_PASSWORD so keyring fallback triggers
        val snapSrc = tempFolder.newFolder("snap_wrong_pass_src").apply { File(this, "a.txt").writeText("ok") }
        val snapRepo = tempFolder.newFolder("snap_wrong_pass_repo")
        val snap = RevSnapshotEngine.createSnapshot(snapSrc, snapRepo, passphrase = "old-rotated-key")
        var snapErrMsg = ""
        try {
            RevSnapshotEngine.restoreSnapshot(
                repoDir = snapRepo,
                snapshotId = snap.snapshotId,
                targetDir = tempFolder.newFolder("snap_wrong_pass_dst"),
                passphrase = "new-current-key",
                cleanRestore = true
            )
        } catch (e: SecurityException) {
            snapErrMsg = e.message.orEmpty()
        }
        assertTrue("Snapshot wrong password must carry ERR_WRONG_PASSWORD: got $snapErrMsg", snapErrMsg.contains("ERR_WRONG_PASSWORD"))
    }
}
