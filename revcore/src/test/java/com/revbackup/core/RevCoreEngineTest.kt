package com.revbackup.core

import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.security.RevSecurityGuards
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RevCoreEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun securityGuardsValidatePackagesAndPaths() {
        assertTrue(RevSecurityGuards.isValidPackageName("com.revbackup.app"))
        assertFalse(RevSecurityGuards.isValidPackageName("com.bad;rm -rf /"))
        assertEquals("ce/prefs/app.xml", RevSecurityGuards.sanitizeArchiveEntry("./ce/prefs/app.xml"))
        assertNull(RevSecurityGuards.sanitizeArchiveEntry("../outside"))
        assertNull(RevSecurityGuards.sanitizeArchiveEntry("/etc/passwd"))
    }

    @Test
    fun revVaultCryptoRoundtripAndTamperCheck() {
        val src = tempFolder.newFile("plain.bin")
        val enc = File(tempFolder.root, "vault.rvb2")
        val dec = File(tempFolder.root, "dec.bin")
        val payload = ByteArray(150_000) { (it % 251).toByte() }
        src.writeBytes(payload)

        RevVaultCrypto.encryptFile(
            inputFile = src,
            outputFile = enc,
            passphrase = "correct-horse-battery-staple",
            iterations = 600_000,
            chunkSize = 32 * 1024
        )
        assertTrue(RevVaultCrypto.isEncryptedVaultFile(enc))

        RevVaultCrypto.decryptFile(enc, dec, "correct-horse-battery-staple")
        assertArrayEquals(payload, dec.readBytes())

        // Wrong passphrase must fail authentication
        val wrongOut = File(tempFolder.root, "wrong.bin")
        val wrongFailed = runCatching {
            RevVaultCrypto.decryptFile(enc, wrongOut, "wrong-passphrase")
        }.isFailure
        assertTrue(wrongFailed)
        assertFalse(wrongOut.exists())
    }

    @Test
    fun revVaultCryptoReadsLegacyVdb2Format() {
        val src = tempFolder.newFile("legacy.bin")
        val enc = File(tempFolder.root, "legacy.vdb2")
        val dec = File(tempFolder.root, "legacy_dec.bin")
        val payload = "hello-revcore-migration".toByteArray()
        src.writeBytes(payload)

        RevVaultCrypto.encryptFile(
            inputFile = src,
            outputFile = enc,
            passphrase = "legacy-pass",
            magic = RevVaultCrypto.LEGACY_MAGIC_VDB2,
            chunkSize = 8 * 1024
        )
        RevVaultCrypto.decryptFile(enc, dec, "legacy-pass")
        assertArrayEquals(payload, dec.readBytes())
    }

    @Test
    fun revArchiveEnginePacksAndUnpacksLongPathsSymlinksAndEncryption() {
        val srcRoot = tempFolder.newFolder("app_data")
        val deepDir = File(
            srcRoot,
            "app_webview/Default/Service_Worker/CacheStorage/very_long_nested_directory_name_to_exceed_100_bytes_limit"
        ).apply { mkdirs() }
        val deepFile = File(deepDir, "session_state_payload_with_a_long_filename.json")
        deepFile.writeText("{\"session\":\"active\",\"count\":42}")

        // Cache dir should be excluded when excludeCache = true
        val cacheDir = File(srcRoot, "cache").apply { mkdirs() }
        File(cacheDir, "temp.bin").writeText("skip-me")

        // Relative safe symlink
        val linkFile = File(srcRoot, "latest_session.link")
        val symlinkCreated = RevPosixFs.createSymlink(
            "app_webview/Default/Service_Worker/CacheStorage/very_long_nested_directory_name_to_exceed_100_bytes_limit/session_state_payload_with_a_long_filename.json",
            linkFile
        )

        val archiveFile = File(tempFolder.root, "data.rvb2")
        val packStats = RevArchiveEngine.packTreesToArchive(
            sources = listOf(RevArchiveEngine.TreeSource(srcRoot, "ce", excludeCache = true)),
            outArchiveFile = archiveFile,
            passphrase = "archive-secret-pass"
        )
        assertTrue(packStats.encrypted)
        assertTrue(packStats.entriesProcessed >= 5)

        val restoreRoot = tempFolder.newFolder("restored_data")
        val unpackStats = RevArchiveEngine.unpackArchiveToTargets(
            archiveFile = archiveFile,
            targets = listOf(
                RevArchiveEngine.RestoreTarget(
                    archivePrefix = "ce",
                    targetDir = restoreRoot,
                    restoreSelinux = false
                )
            ),
            passphrase = "archive-secret-pass"
        )
        assertTrue(unpackStats.entriesProcessed >= 5)

        val restoredDeep = File(
            restoreRoot,
            "app_webview/Default/Service_Worker/CacheStorage/very_long_nested_directory_name_to_exceed_100_bytes_limit/session_state_payload_with_a_long_filename.json"
        )
        assertTrue(restoredDeep.exists())
        assertEquals("{\"session\":\"active\",\"count\":42}", restoredDeep.readText())
        assertFalse(File(restoreRoot, "cache/temp.bin").exists())
        if (symlinkCreated) {
            assertTrue(RevPosixFs.isSymlink(File(restoreRoot, "latest_session.link")))
        }
    }
}
