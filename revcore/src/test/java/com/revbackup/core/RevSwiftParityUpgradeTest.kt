package com.revbackup.core

import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.cloud.SegmentedCloudDownloader
import com.revbackup.core.crypto.Argon2id
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.model.BackupItemType
import com.revbackup.core.model.FolderRestoreStrategy
import com.revbackup.core.system.NotificationPolicySlicer
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException

class RevSwiftParityUpgradeTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun rvb2V4SessionSubkeyDerivesArgon2OnceAcrossBatchAndSupportsRandomAccess() {
        val originalDeriver = RevVaultCrypto.argon2idDeriver
        val deriveCalls = AtomicInteger(0)
        try {
            RevVaultCrypto.clearSessionCache()
            RevVaultCrypto.argon2idDeriver = { pass, salt ->
                deriveCalls.incrementAndGet()
                // Fast deterministic Argon2id (low memory for unit test speed, full 32B output)
                Argon2id.derive(pass, salt, memoryKiB = 1024, iterations = 1, parallelism = 1, outputLength = 32)
            }

            val pass = "batch-master-secret-2026"
            val encryptedFiles = (1..5).map { idx ->
                val out = File(tempFolder.root, "part_$idx.rvb2")
                val payload = "app-archive-payload-$idx-${"x".repeat(4096)}".toByteArray(Charsets.UTF_8)
                out.outputStream().use { fos ->
                    RevVaultCrypto.openEncryptingStream(
                        rawOut = fos,
                        passphrase = pass,
                        role = RevVaultCrypto.ROLE_APP_ARCHIVE,
                        chunkSize = 4096,
                        useSessionSubkey = true
                    ).use { enc ->
                        enc.write(payload)
                    }
                }
                out to payload
            }

            // All 5 encrypted archives in the batch derived Argon2id only ONCE!
            assertEquals(1, deriveCalls.get())

            // Clear cache before reading so decryption exercises the KDF read cache too
            RevVaultCrypto.clearSessionCache()
            deriveCalls.set(0)

            encryptedFiles.forEachIndexed { index, (encFile, expectedPayload) ->
                val header = encFile.readBytes().take(6).toByteArray()
                assertEquals(RevVaultCrypto.FORMAT_VERSION_4, header[4])

                val decrypted = encFile.inputStream().use { fis ->
                    RevVaultCrypto.openDecryptingStream(fis, pass).use { it.readBytes() }
                }
                assertArrayEquals("Mismatch on file $index", expectedPayload, decrypted)

                // Verify random-access reader also works on v4 containers
                RevVaultCrypto.openRandomAccessReader(encFile, pass).use { reader ->
                    val slice = ByteArray(64)
                    reader.openStreamAtPlainOffset(10L).use { s ->
                        var off = 0
                        while (off < slice.size) {
                            val r = s.read(slice, off, slice.size - off)
                            if (r <= 0) break
                            off += r
                        }
                    }
                    assertArrayEquals(expectedPayload.copyOfRange(10, 74), slice)
                }
            }

            // Reading all 5 files with the shared session master salt hit the read cache after 1 Argon2id call!
            assertEquals(1, deriveCalls.get())

            // Wrong password must fail authentication
            var rejected = false
            try {
                encryptedFiles.first().first.inputStream().use { fis ->
                    RevVaultCrypto.openDecryptingStream(fis, "wrong-password").use { it.readBytes() }
                }
            } catch (_: AEADBadTagException) {
                rejected = true
            }
            assertTrue("Expected AEADBadTagException for wrong password", rejected)
        } finally {
            RevVaultCrypto.clearSessionCache()
            RevVaultCrypto.argon2idDeriver = originalDeriver
        }
    }

    @Test
    fun streamArchiveRoundtripSkipExistingAndPaginatedListingWork() {
        val srcDir = tempFolder.newFolder("src_stream")
        File(srcDir, "alpha.txt").writeText("original-alpha")
        File(srcDir, "nested/beta.txt").apply {
            parentFile!!.mkdirs()
            writeText("original-beta")
        }
        File(srcDir, "nested/gamma.txt").writeText("original-gamma")

        // 1. Stream-based packTreesToStream -> unpackStreamToTargets (simulating ParcelFileDescriptor pipe)
        val buffer = ByteArrayOutputStream()
        val packStats = RevArchiveEngine.packTreesToStream(
            sources = listOf(RevArchiveEngine.TreeSource(srcDir, "data")),
            rawOutputStream = buffer,
            passphrase = "stream-fd-passphrase"
        )
        assertTrue(packStats.entriesProcessed >= 3)
        assertTrue(packStats.encrypted)

        // Prepare target dir with an already-modified alpha.txt and missing beta/gamma
        val dstMissingOnly = tempFolder.newFolder("dst_missing_only")
        File(dstMissingOnly, "alpha.txt").writeText("user-modified-alpha-keep-me")

        RevArchiveEngine.unpackStreamToTargets(
            rawInputStream = ByteArrayInputStream(buffer.toByteArray()),
            targets = listOf(RevArchiveEngine.RestoreTarget("data", dstMissingOnly, restoreSelinux = false)),
            passphrase = "stream-fd-passphrase",
            cleanRestore = false,
            skipExisting = true
        )

        // skipExisting = true (MISSING_ONLY) preserved modified alpha.txt while restoring missing beta & gamma!
        assertEquals("user-modified-alpha-keep-me", File(dstMissingOnly, "alpha.txt").readText())
        assertEquals("original-beta", File(dstMissingOnly, "nested/beta.txt").readText())
        assertEquals("original-gamma", File(dstMissingOnly, "nested/gamma.txt").readText())

        // 2. Paginated archive entry listing
        val archiveFile = File(tempFolder.root, "paged.tar.zst.rvb2")
        archiveFile.writeBytes(buffer.toByteArray())

        val page1 = RevArchiveEngine.listArchiveEntriesPage(
            archiveFile = archiveFile,
            passphrase = "stream-fd-passphrase",
            offset = 0,
            limit = 2
        )
        assertTrue(page1.totalCount >= 3)
        assertEquals(2, page1.entries.size)
        assertTrue(page1.hasMore)

        val page2 = RevArchiveEngine.listArchiveEntriesPage(
            archiveFile = archiveFile,
            passphrase = "stream-fd-passphrase",
            offset = 2,
            limit = 10
        )
        assertEquals(page1.totalCount, page2.totalCount)
        assertEquals(page1.totalCount - 2, page2.entries.size)
        assertFalse(page2.hasMore)
    }

    @Test
    fun notificationPolicySlicerInsertsIntoRankingRewritesUidAndBlocksInvalidXml() {
        val basePolicy = """
            <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
            <notification-policy version="1">
            <zen mode="0" />
            <ranking version="1">
                <package name="com.existing.app" show_badge="true" app_user_locked_fields="0" uid="10200">
                    <channel id="general" name="General" importance="3" />
                </package>
            </ranking>
            </notification-policy>
        """.trimIndent()

        val backedUpBlock = """
            <package name="org.telegram.messenger" show_badge="true" uid="10111">
                <channel id="direct_msgs" name="Direct Messages" importance="4" />
            </package>
        """.trimIndent()

        val merged = NotificationPolicySlicer.mergePackageBlock(
            fullXml = basePolicy,
            packageName = "org.telegram.messenger",
            packageBlockXml = backedUpBlock,
            targetUid = 10455
        )
        assertNotNull(merged)
        val nonNullMerged = merged!!

        // Inserted inside <ranking>...</ranking> with rewritten target UID 10455, preserving sibling package
        val telegramIdx = nonNullMerged.indexOf("""name="org.telegram.messenger"""")
        val rankingCloseIdx = nonNullMerged.indexOf("</ranking>")
        assertTrue(telegramIdx in 1 until rankingCloseIdx)
        assertTrue(nonNullMerged.contains("""uid="10455""""))
        assertFalse(nonNullMerged.contains("""uid="10111""""))
        assertNotNull(NotificationPolicySlicer.extractPackageBlock(nonNullMerged, "com.existing.app"))

        // Malformed or XXE-Attempting XML must be rejected
        val malformed = """<package name="org.telegram.messenger"><channel id="broken"></package>"""
        assertNull(NotificationPolicySlicer.mergePackageBlock(basePolicy, "org.telegram.messenger", malformed, 10455))

        val xxe = """<!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><package name="org.telegram.messenger">&xxe;</package>"""
        assertNull(NotificationPolicySlicer.mergePackageBlock(basePolicy, "org.telegram.messenger", xxe, 10455))

        // Verify BackupItemType.PROFILES and FolderRestoreStrategy roundtrip
        assertEquals(BackupItemType.PROFILES, BackupItemType.entries.first { it.apiKey == "profiles" })
        assertEquals(FolderRestoreStrategy.MISSING_ONLY, FolderRestoreStrategy.fromKey("missing_only"))
    }

    @Test
    fun segmentedCloudDownloaderReassemblesParallelRangesAndFallsBackCleanly() = runBlocking {
        val payload = ByteArray(3 * 1024 * 1024 + 321) { idx -> ((idx * 37 + 13) and 0xFF).toByte() }
        val rangeHits = AtomicInteger(0)
        val httpPool = java.util.concurrent.Executors.newCachedThreadPool()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = httpPool
        server.createContext("/range/archive.tar.zst") { exchange ->
            val method = exchange.requestMethod
            val rangeHeader = exchange.requestHeaders.getFirst("Range")
            exchange.responseHeaders.set("Accept-Ranges", "bytes")
            exchange.responseHeaders.set("Connection", "close")
            if (method == "HEAD") {
                exchange.responseHeaders.set("Content-Length", payload.size.toString())
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
                return@createContext
            }
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                rangeHits.incrementAndGet()
                val spec = rangeHeader.removePrefix("bytes=").split('-')
                val start = spec[0].toInt()
                val end = spec[1].toInt().coerceAtMost(payload.size - 1)
                val len = (end - start) + 1
                exchange.responseHeaders.set("Content-Range", "bytes $start-$end/${payload.size}")
                exchange.sendResponseHeaders(206, len.toLong())
                exchange.responseBody.use { out ->
                    out.write(payload, start, len)
                }
            } else {
                exchange.sendResponseHeaders(200, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            }
        }
        server.createContext("/norange/small.bin") { exchange ->
            exchange.responseHeaders.set("Connection", "close")
            if (exchange.requestMethod == "HEAD") {
                exchange.responseHeaders.set("Content-Length", "4096")
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
                return@createContext
            }
            exchange.sendResponseHeaders(200, 4096L)
            exchange.responseBody.use { it.write(payload, 0, 4096) }
        }
        server.start()
        try {
            val port = server.address.port
            val outSegmented = File(tempFolder.root, "downloaded_segmented.tar.zst")
            val segStats = SegmentedCloudDownloader.downloadToFile(
                urlStr = "http://127.0.0.1:$port/range/archive.tar.zst",
                outFile = outSegmented,
                maxSegments = 4,
                minParallelBytes = 512 * 1024L,
                timeoutMs = 5_000
            )
            assertTrue(segStats.rangeSupported)
            assertEquals(4, segStats.segmentsUsed)
            assertTrue(rangeHits.get() >= 4)
            assertArrayEquals(payload, outSegmented.readBytes())

            val outFallback = File(tempFolder.root, "downloaded_single.bin")
            val singleStats = SegmentedCloudDownloader.downloadToFile(
                urlStr = "http://127.0.0.1:$port/norange/small.bin",
                outFile = outFallback,
                maxSegments = 4,
                timeoutMs = 5_000
            )
            assertEquals(1, singleStats.segmentsUsed)
            assertArrayEquals(payload.copyOfRange(0, 4096), outFallback.readBytes())
        } finally {
            server.stop(0)
            httpPool.shutdownNow()
        }
    }
}
