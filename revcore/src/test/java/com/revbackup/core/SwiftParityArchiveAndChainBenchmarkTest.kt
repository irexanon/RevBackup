package com.revbackup.core

import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.archive.RevFolderIncrementalEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream

/**
 * Plain-JVM (native zstd-jni) acceptance tests covering:
 * - Criterion 2 (Zstd): App APK + DATA archive pack, verify & unpack preserving layout.
 * - Criterion 3 (Zstd): Folder BASE -> edit + add + delete -> INCREMENTAL -> chain validation & exact restore.
 * - Criterion 8 (Zstd): 20,000-file tree benchmark + 64 MB multi-frame streaming archive + O(1) random-access tail seek.
 */
class SwiftParityArchiveAndChainBenchmarkTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun c2_zstdAppApkAndDataArchivePackVerifyUnpackRoundtrip() {
        val apkSrc = tempFolder.newFolder("zstd_apk_src")
        File(apkSrc, "base.apk").writeBytes(ByteArray(32 * 1024) { (it and 0xFF).toByte() })

        val dataSrc = tempFolder.newFolder("zstd_data_src")
        File(dataSrc, "shared_prefs").apply { mkdirs() }
        File(dataSrc, "shared_prefs/prefs.xml").writeText("<map><string name=\"k\">v-250</string></map>")
        File(dataSrc, "databases").apply { mkdirs() }
        File(dataSrc, "databases/main.db").writeBytes("SQLite format 3\u0000data".repeat(300).toByteArray())

        val apkArc = File(tempFolder.root, "apk.tar.zst")
        val dataArc = File(tempFolder.root, "data.tar.zst")

        val apkStats = RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(apkSrc, "apk")),
            outArchiveFile = apkArc
        )
        val dataStats = RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(dataSrc, "ce")),
            outArchiveFile = dataArc
        )

        assertEquals(1, apkStats.incompressibleStoredCount)
        assertTrue(apkStats.archiveSha256.length == 64)
        assertTrue(dataStats.archiveSha256.length == 64)
        assertTrue(RevArchiveEngine.verifyArchive(apkArc).entriesProcessed >= 1)
        assertTrue(RevArchiveEngine.verifyArchive(dataArc).entriesProcessed >= 2)

        val restoreApk = tempFolder.newFolder("zstd_restore_apk")
        val restoreData = tempFolder.newFolder("zstd_restore_data")
        RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = apkArc,
            targets = listOf(RevArchiveEngine.RestoreTarget("apk", restoreApk, targetUid = -1, targetGid = -1, restoreSelinux = false))
        )
        RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = dataArc,
            targets = listOf(RevArchiveEngine.RestoreTarget("ce", restoreData, targetUid = -1, targetGid = -1, restoreSelinux = false))
        )

        assertTrue(File(restoreApk, "base.apk").exists())
        assertEquals("<map><string name=\"k\">v-250</string></map>", File(restoreData, "shared_prefs/prefs.xml").readText())
        assertTrue(File(restoreData, "databases/main.db").length() > 1000L)
    }

    @Test
    fun c3_folderBaseToIncrementalChainValidatesAndRestoresExactState() {
        val srcDir = tempFolder.newFolder("folder_chain_src")
        val repoRoot = tempFolder.newFolder("folder_chain_repo")
        val fKeep = File(srcDir, "keep.txt").apply { writeText("unchanged-content-v1") }
        val fEdit = File(srcDir, "sub/edit.txt").apply {
            parentFile!!.mkdirs()
            writeText("original-version")
        }
        val fDelete = File(srcDir, "obsolete.txt").apply { writeText("to-be-deleted") }

        // 1. BASE backup
        val baseRes = RevFolderIncrementalEngine.createIncrementalBackup(
            sourceDir = srcDir,
            pathBackupsRoot = repoRoot,
            slug = "docs"
        )
        assertFalse("First backup in chain must be BASE", baseRes.isDelta)
        assertEquals(3, baseRes.changedFiles)

        // 2. Edit 1 file, add 1 file, delete 1 file
        fEdit.writeText("updated-version-2-with-more-bytes")
        fEdit.setLastModified(System.currentTimeMillis() + 2000L)
        File(srcDir, "sub/added.txt").writeText("brand-new-file")
        assertTrue(fDelete.delete())

        // 3. INCREMENTAL backup
        val incRes = RevFolderIncrementalEngine.createIncrementalBackup(
            sourceDir = srcDir,
            pathBackupsRoot = repoRoot,
            slug = "docs"
        )
        assertTrue("Second backup in chain must be INCREMENTAL", incRes.isDelta)
        assertEquals(baseRes.outDir.absolutePath, incRes.baseRef)
        assertEquals(2, incRes.changedFiles)
        assertEquals(1, incRes.unchangedSkipped)
        assertTrue(incRes.deletedPaths.contains("obsolete.txt"))

        // 4. Validate chain integrity
        val validation = RevFolderIncrementalEngine.validateChain(incRes.outDir)
        assertTrue("Chain must validate cleanly: ${validation.message}", validation.valid)
        assertEquals(2, validation.chain.size)

        // 5. Restore exact post-incremental state to a clean directory
        val restoreDir = tempFolder.newFolder("folder_chain_restore")
        val restoredEntries = RevFolderIncrementalEngine.restoreIncrementalChain(
            ref = incRes.outDir.absolutePath,
            targetDir = restoreDir
        )
        assertTrue("Expected restored entries >= 3, got $restoredEntries", restoredEntries >= 3)
        assertEquals("unchanged-content-v1", File(restoreDir, "keep.txt").readText())
        assertEquals("updated-version-2-with-more-bytes", File(restoreDir, "sub/edit.txt").readText())
        assertEquals("brand-new-file", File(restoreDir, "sub/added.txt").readText())
        assertFalse("Deleted file must not be resurrected by incremental restore", File(restoreDir, "obsolete.txt").exists())

        // 6. Verify broken chain detection when BASE is deleted
        assertTrue(baseRes.outDir.deleteRecursively())
        val broken = RevFolderIncrementalEngine.validateChain(incRes.outDir)
        assertFalse("Chain missing BASE must fail validation", broken.valid)
        assertTrue(fKeep.exists())
    }

    @Test
    fun c8_twentyThousandFileTreeAndLargeMultiFrameBenchmarkWithRandomAccess() {
        // Part A: 20,000-file directory tree
        val treeDir = tempFolder.newFolder("bench_20k_tree")
        val totalFiles = 20_000
        val buckets = 100
        val payload = "revbackup-20k-entry-benchmark-data-0123456789\n".toByteArray()
        for (b in 0 until buckets) {
            val sub = File(treeDir, "dir_%03d".format(b)).apply { mkdirs() }
            for (j in 0 until (totalFiles / buckets)) {
                val idx = b * (totalFiles / buckets) + j
                File(sub, "f_%05d.txt".format(idx)).writeBytes(payload)
            }
        }
        val tailFile = File(treeDir, "dir_099/f_19999.txt")
        tailFile.writeText("TAIL_RANDOM_ACCESS_SENTINEL_19999")

        val archiveDir = tempFolder.newFolder("bench_out")
        val archive20k = File(archiveDir, "tree20k.tar.zst")

        val tPack0 = System.nanoTime()
        val packStats = RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(treeDir, "data")),
            outArchiveFile = archive20k
        )
        val packMs = (System.nanoTime() - tPack0) / 1_000_000L

        assertTrue("Expected >= 20,000 entries processed, got ${packStats.entriesProcessed}", packStats.entriesProcessed >= totalFiles)
        assertEquals("Single-file archive container invariant", 1, archiveDir.listFiles()?.size ?: 0)
        assertTrue("Inline SHA-256 must be populated", packStats.archiveSha256.length == 64)

        val tSeek0 = System.nanoTime()
        val extractedTail = File(tempFolder.root, "tail_out.txt")
        val found = RevArchiveEngine.extractSingleEntry(archive20k, "data/dir_099/f_19999.txt", extractedTail)
        val seekMs = (System.nanoTime() - tSeek0) / 1_000_000L

        assertTrue("Random-access extraction of tail entry must succeed", found)
        assertEquals("TAIL_RANDOM_ACCESS_SENTINEL_19999", extractedTail.readText())
        assertTrue("O(1) random-access extraction should be fast (< 2000ms), was ${seekMs}ms", seekMs < 2000L)

        // Part B: 64 MB mixed compressible + incompressible multi-frame archive throughput + tail seek
        val bigDir = tempFolder.newFolder("bench_big")
        val chunk1Mb = ByteArray(1024 * 1024) { i -> ((i * 13 + 5) and 0xFF).toByte() }
        FileOutputStream(File(bigDir, "large_game.apk")).use { out ->
            repeat(32) { out.write(chunk1Mb) }
        }
        val text1Mb = "RevBackup streaming zstd benchmark line 0123456789abcdef\n".repeat(18_500).toByteArray()
        FileOutputStream(File(bigDir, "app_database.dat")).use { out ->
            repeat(32) { out.write(text1Mb) }
        }
        File(bigDir, "zz_manifest_tail.json").writeText("{\"tail\":true,\"version\":\"2.5.0\"}")

        val bigArchive = File(tempFolder.root, "big_multi.tar.zst")
        val tBig0 = System.nanoTime()
        val bigStats = RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(bigDir, "ce")),
            outArchiveFile = bigArchive
        )
        val bigPackMs = ((System.nanoTime() - tBig0) / 1_000_000L).coerceAtLeast(1L)

        assertEquals(1, bigStats.incompressibleStoredCount)
        assertTrue("64 MB mixed archive must compress well (< 45 MB), was ${bigArchive.length()}", bigArchive.length() < 45L * 1024 * 1024)

        val tBigSeek0 = System.nanoTime()
        val tailJsonOut = File(tempFolder.root, "zz_tail.json")
        assertTrue(RevArchiveEngine.extractSingleEntry(bigArchive, "ce/zz_manifest_tail.json", tailJsonOut))
        val bigSeekMs = (System.nanoTime() - tBigSeek0) / 1_000_000L

        assertEquals("{\"tail\":true,\"version\":\"2.5.0\"}", tailJsonOut.readText())
        assertTrue("Tail seek on 64 MB multi-frame archive must be fast (< 1000ms), was ${bigSeekMs}ms", bigSeekMs < 1000L)

        val throughputMbSec = (bigStats.bytesProcessed / (1024.0 * 1024.0)) / (bigPackMs / 1000.0)
        println(
            "BENCHMARK: 20k-files pack=${packMs}ms tailSeek=${seekMs}ms | " +
                "64MB-mixed pack=${bigPackMs}ms (${"%.1f".format(throughputMbSec)} MB/s) tailSeek=${bigSeekMs}ms " +
                "archiveSize=${bigArchive.length() / (1024 * 1024)}MB"
        )
    }
}
