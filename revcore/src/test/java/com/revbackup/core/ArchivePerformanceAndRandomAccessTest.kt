package com.revbackup.core

import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.engine.RevWorkerPool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class ArchivePerformanceAndRandomAccessTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun multiFrameZstdSkipsIncompressibleAndSupportsRandomAccessSingleEntry() {
        val src = tempFolder.newFolder("src_perf")
        val textA = File(src, "config.json")
        textA.writeText("{\"hello\":\"world\",\"repeat\":\"${"abc123".repeat(400)}\"}")

        val jpg = File(src, "photo.jpg")
        val jpgBytes = ByteArray(40 * 1024) { ((it * 31 + 7) and 0xFF).toByte() }
        jpg.writeBytes(jpgBytes)

        val apk = File(src, "base.apk")
        val apkBytes = ByteArray(64 * 1024) { ((it * 17 + 3) and 0xFF).toByte() }
        apk.writeBytes(apkBytes)

        val textB = File(src, "deep/sub/notes.txt")
        textB.parentFile!!.mkdirs()
        textB.writeText("target-payload-${"z".repeat(2000)}")

        // 1. Unencrypted multi-frame .tar.zst
        val plainArchive = File(tempFolder.root, "bundle.tar.zst")
        val packStats = RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(src, "ce")),
            outArchiveFile = plainArchive
        )
        assertEquals(2, packStats.incompressibleStoredCount)
        assertTrue(packStats.archiveSha256.isNotBlank())
        assertEquals(sha256(plainArchive), packStats.archiveSha256)

        val verifyStats = RevArchiveEngine.verifyArchive(plainArchive)
        assertTrue(verifyStats.entriesProcessed >= 4)

        val fullDst = tempFolder.newFolder("full_dst")
        RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = plainArchive,
            targets = listOf(RevArchiveEngine.RestoreTarget("ce", fullDst, restoreSelinux = false))
        )
        assertTrue(File(fullDst, "photo.jpg").readBytes().contentEquals(jpgBytes))
        assertTrue(File(fullDst, "base.apk").readBytes().contentEquals(apkBytes))
        assertEquals(textB.readText(), File(fullDst, "deep/sub/notes.txt").readText())

        // Random-access single-entry extraction (both incompressible & normal entries)
        val singleJpg = File(tempFolder.root, "single.jpg")
        assertTrue(RevArchiveEngine.extractSingleEntry(plainArchive, "ce/photo.jpg", singleJpg))
        assertTrue(singleJpg.readBytes().contentEquals(jpgBytes))

        val singleTxt = File(tempFolder.root, "single.txt")
        assertTrue(RevArchiveEngine.extractSingleEntry(plainArchive, "ce/deep/sub/notes.txt", singleTxt))
        assertEquals(textB.readText(), singleTxt.readText())

        // 2. Encrypted multi-frame .rvb2 + random-access single-entry extraction
        val encArchive = File(tempFolder.root, "bundle.tar.zst.rvb2")
        val encStats = RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(src, "ce")),
            outArchiveFile = encArchive,
            passphrase = "perf-secret-passphrase"
        )
        assertTrue(encStats.encrypted)
        assertEquals(2, encStats.incompressibleStoredCount)
        assertEquals(sha256(encArchive), encStats.archiveSha256)

        val singleEncApk = File(tempFolder.root, "single_enc.apk")
        assertTrue(
            RevArchiveEngine.extractSingleEntry(
                archiveFile = encArchive,
                entryPath = "ce/base.apk",
                outFile = singleEncApk,
                passphrase = "perf-secret-passphrase"
            )
        )
        assertTrue(singleEncApk.readBytes().contentEquals(apkBytes))

        val singleEncTxt = File(tempFolder.root, "single_enc.txt")
        assertTrue(
            RevArchiveEngine.extractSingleEntry(
                archiveFile = encArchive,
                entryPath = "ce/deep/sub/notes.txt",
                outFile = singleEncTxt,
                passphrase = "perf-secret-passphrase"
            )
        )
        assertEquals(textB.readText(), singleEncTxt.readText())
    }

    @Test
    fun workerPoolRespectsCpuBounds() {
        assertEquals(1, RevWorkerPool.baseWorkerCount(1))
        assertEquals(1, RevWorkerPool.baseWorkerCount(2))
        assertEquals(2, RevWorkerPool.baseWorkerCount(4))
        assertEquals(4, RevWorkerPool.baseWorkerCount(8))
        assertEquals(4, RevWorkerPool.baseWorkerCount(16))
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
