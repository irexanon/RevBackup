package com.revbackup.app

import com.revbackup.app.data.engine.ArchiveCodecEngine
import com.revbackup.app.data.engine.ChunkedAeadCrypto
import com.revbackup.app.data.privilege.SecurityValidators
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class SecurityAndCryptoTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun packageNameValidationBlocksInjection() {
        assertTrue(SecurityValidators.isValidPackageName("com.example.revbackup"))
        assertTrue(SecurityValidators.isValidPackageName("org.mozilla.firefox_beta"))
        assertFalse(SecurityValidators.isValidPackageName("com.example; rm -rf /"))
        assertFalse(SecurityValidators.isValidPackageName("com.example/../../etc"))
        assertFalse(SecurityValidators.isValidPackageName("$(id)"))
        assertFalse(SecurityValidators.isValidPackageName("singleword"))
        assertFalse(SecurityValidators.isValidPackageName(""))
    }

    @Test
    fun archiveEntrySanitizationRejectsTraversalAndAbsolutePaths() {
        assertEquals("data/prefs.xml", SecurityValidators.sanitizeArchiveEntry("data/prefs.xml"))
        assertEquals("data/prefs.xml", SecurityValidators.sanitizeArchiveEntry("./data/prefs.xml"))
        assertNull(SecurityValidators.sanitizeArchiveEntry("/etc/passwd"))
        assertNull(SecurityValidators.sanitizeArchiveEntry("../escape.txt"))
        assertNull(SecurityValidators.sanitizeArchiveEntry("a/../../escape.txt"))
        assertNull(SecurityValidators.sanitizeArchiveEntry("C:\\windows\\system32\\cmd.exe"))
        assertNull(SecurityValidators.sanitizeArchiveEntry("bad\u0000name"))
    }

    @Test
    fun symlinkEscapeCheckBlocksOutsideTargets() {
        val root = tempFolder.newFolder("extract_root")
        val nestedLink = File(root, "sub/link")
        assertTrue(SecurityValidators.isSafeSymlinkTarget(root, nestedLink, "../inside.txt"))
        assertFalse(SecurityValidators.isSafeSymlinkTarget(root, nestedLink, "../../outside.txt"))
        assertFalse(SecurityValidators.isSafeSymlinkTarget(root, nestedLink, "/system/bin/sh"))
    }

    @Test
    fun chunkedAeadRoundTripMultiChunk() {
        val plain = tempFolder.newFile("plain.bin")
        val enc = tempFolder.newFile("enc.rvb2")
        val dec = tempFolder.newFile("dec.bin")
        val payload = ByteArray(1024 * 25 + 317) { (it * 31 % 251).toByte() }
        plain.writeBytes(payload)

        ChunkedAeadCrypto.encryptFile(
            inputFile = plain,
            outputFile = enc,
            passphrase = "correct horse battery staple",
            chunkSize = ChunkedAeadCrypto.MIN_CHUNK_SIZE
        )
        ChunkedAeadCrypto.decryptFile(
            inputFile = enc,
            outputFile = dec,
            passphrase = "correct horse battery staple"
        )
        assertArrayEquals(payload, dec.readBytes())
    }

    @Test
    fun chunkedAeadRoundTripEmptyFile() {
        val plain = tempFolder.newFile("empty.bin").apply { writeBytes(ByteArray(0)) }
        val enc = tempFolder.newFile("empty.rvb2")
        val dec = tempFolder.newFile("empty.dec")

        ChunkedAeadCrypto.encryptFile(plain, enc, "secret-pass")
        ChunkedAeadCrypto.decryptFile(enc, dec, "secret-pass")
        assertEquals(0L, dec.length())
    }

    @Test(expected = IllegalStateException::class)
    fun chunkedAeadRejectsWrongPassphrase() {
        val plain = tempFolder.newFile("secret.bin").apply { writeText("sensitive data") }
        val enc = tempFolder.newFile("secret.rvb2")
        val dec = tempFolder.newFile("secret.dec")
        ChunkedAeadCrypto.encryptFile(plain, enc, "right-password")
        ChunkedAeadCrypto.decryptFile(enc, dec, "wrong-password")
    }

    @Test(expected = IllegalStateException::class)
    fun chunkedAeadRejectsTruncatedStream() {
        val plain = tempFolder.newFile("trunc.bin").apply { writeBytes(ByteArray(12_000) { 7 }) }
        val enc = tempFolder.newFile("trunc.rvb2")
        val dec = tempFolder.newFile("trunc.dec")
        ChunkedAeadCrypto.encryptFile(plain, enc, "pass", chunkSize = ChunkedAeadCrypto.MIN_CHUNK_SIZE)
        val bytes = enc.readBytes()
        enc.writeBytes(bytes.copyOf(bytes.size - 20))
        ChunkedAeadCrypto.decryptFile(enc, dec, "pass")
    }

    @Test(expected = IllegalStateException::class)
    fun chunkedAeadRejectsRoleMismatch() {
        val plain = tempFolder.newFile("role.bin").apply { writeText("config") }
        val enc = tempFolder.newFile("role.rvb2")
        val dec = tempFolder.newFile("role.dec")
        ChunkedAeadCrypto.encryptFile(plain, enc, "pass", role = ChunkedAeadCrypto.ROLE_CONFIG)
        ChunkedAeadCrypto.decryptFile(enc, dec, "pass", expectedRole = ChunkedAeadCrypto.ROLE_ARCHIVE)
    }

    @Test
    fun chunkedAeadDecryptsLegacyV1Archive() {
        val legacy = tempFolder.newFile("legacy.vdbenc")
        val dec = tempFolder.newFile("legacy.dec")
        val msg = "legacy v1 backup payload".toByteArray(Charsets.UTF_8)
        val random = SecureRandom()
        val salt = ByteArray(16).also { random.nextBytes(it) }
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val keySpec = PBEKeySpec("legacy-pass".toCharArray(), salt, ChunkedAeadCrypto.LEGACY_PBKDF2_ITERATIONS, 256)
        val key = SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(keySpec).encoded, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(msg)
        FileOutputStream(legacy).use { fos ->
            fos.write("VDB1".toByteArray(Charsets.US_ASCII))
            fos.write(salt)
            fos.write(iv)
            fos.write(ct)
        }

        ChunkedAeadCrypto.decryptFile(legacy, dec, "legacy-pass")
        assertArrayEquals(msg, dec.readBytes())
    }

    @Test(expected = IllegalStateException::class)
    fun tarValidatorRejectsEmptyArchive() {
        val target = tempFolder.newFolder("tar_empty")
        ArchiveCodecEngine.validateTarStream(ByteArrayInputStream(ByteArray(1024)), target)
    }

    @Test(expected = IllegalStateException::class)
    fun tarValidatorRejectsTraversalEntry() {
        val target = tempFolder.newFolder("tar_bad")
        val tar = buildMinimalTarEntry("../evil.txt", '0', "boom".toByteArray())
        ArchiveCodecEngine.validateTarStream(ByteArrayInputStream(tar), target)
    }

    @Test(expected = IllegalStateException::class)
    fun tarValidatorRejectsDeviceNode() {
        val target = tempFolder.newFolder("tar_dev")
        val tar = buildMinimalTarEntry("dev/null", '3', ByteArray(0))
        ArchiveCodecEngine.validateTarStream(ByteArrayInputStream(tar), target)
    }

    @Test
    fun tarValidatorAcceptsValidRegularFile() {
        val target = tempFolder.newFolder("tar_ok")
        val tar = buildMinimalTarEntry("shared_prefs/app.xml", '0', "<map/>".toByteArray())
        assertEquals(1, ArchiveCodecEngine.validateTarStream(ByteArrayInputStream(tar), target))
    }

    @Test
    fun backupPlannerGatesCapabilitiesByProvider() {
        val app = com.revbackup.app.data.model.AppEntry(
            packageName = "org.example.demo",
            label = "Demo",
            versionName = "1.0",
            versionCode = 10L,
            isSystem = false,
            isSplitApk = false,
            isInstalled = true
        )
        val requested = setOf(
            com.revbackup.app.data.model.BackupItemType.APK,
            com.revbackup.app.data.model.BackupItemType.DATA,
            com.revbackup.app.data.model.BackupItemType.PERMISSIONS,
            com.revbackup.app.data.model.BackupItemType.SSAID
        )

        val stdPlan = com.revbackup.app.data.engine.BackupPlanner.planAppBackup(
            app, requested, com.revbackup.app.data.privilege.StandardPrivilegeProvider()
        )
        assertEquals(setOf(com.revbackup.app.data.model.BackupItemType.APK), stdPlan.includedItems)

        val shizukuPlan = com.revbackup.app.data.engine.BackupPlanner.planAppBackup(
            app, requested, com.revbackup.app.data.privilege.ShizukuPrivilegeProvider()
        )
        assertEquals(
            setOf(com.revbackup.app.data.model.BackupItemType.APK, com.revbackup.app.data.model.BackupItemType.PERMISSIONS),
            shizukuPlan.includedItems
        )

        val rootPlan = com.revbackup.app.data.engine.BackupPlanner.planAppBackup(
            app, requested, com.revbackup.app.data.privilege.RootPrivilegeProvider()
        )
        assertEquals(requested, rootPlan.includedItems)
    }

    @Test
    fun backupPlannerSkipsUnchangedApkByVersionCode() {
        val app = com.revbackup.app.data.model.AppEntry(
            packageName = "org.example.demo",
            label = "Demo",
            versionName = "2.0",
            versionCode = 20L,
            isSystem = false,
            isSplitApk = false,
            isInstalled = true
        )
        val latest = com.revbackup.app.data.model.BackupRecord(
            ref = "/sdcard/RevBackup/org.example.demo/latest",
            packageName = "org.example.demo",
            label = "Demo",
            versionName = "2.0",
            versionCode = 20L,
            createdAt = "2026-12-12T00:00:00Z"
        )
        val plan = com.revbackup.app.data.engine.BackupPlanner.planAppBackup(
            app = app,
            requestedItems = setOf(com.revbackup.app.data.model.BackupItemType.APK),
            provider = com.revbackup.app.data.privilege.StandardPrivilegeProvider(),
            latestBackup = latest,
            skipIfUnchanged = true
        )
        assertFalse(plan.allowed)
        assertEquals(
            com.revbackup.app.data.engine.PlanPartStatus.SKIPPED_UNCHANGED,
            plan.parts.first().status
        )
    }

    @Test
    fun backupPlannerRejectsInvalidPackageName() {
        val app = com.revbackup.app.data.model.AppEntry(
            packageName = "bad;pkg",
            label = "Bad",
            versionName = "1.0",
            versionCode = 1L,
            isSystem = false,
            isSplitApk = false,
            isInstalled = true
        )
        val plan = com.revbackup.app.data.engine.BackupPlanner.planAppBackup(
            app,
            setOf(com.revbackup.app.data.model.BackupItemType.APK),
            com.revbackup.app.data.privilege.RootPrivilegeProvider()
        )
        assertFalse(plan.allowed)
    }

    private fun buildMinimalTarEntry(name: String, typeFlag: Char, data: ByteArray): ByteArray {
        val h = ByteArray(512)
        name.toByteArray(Charsets.UTF_8).copyInto(h, 0)
        "0000644\u0000".toByteArray(Charsets.US_ASCII).copyInto(h, 100)
        "0000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(h, 108)
        "0000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(h, 116)
        String.format("%011o\u0000", data.size).toByteArray(Charsets.US_ASCII).copyInto(h, 124)
        "00000000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(h, 136)
        for (i in 148 until 156) h[i] = ' '.code.toByte()
        h[156] = typeFlag.code.toByte()
        "ustar\u0000".toByteArray(Charsets.US_ASCII).copyInto(h, 257)
        "00".toByteArray(Charsets.US_ASCII).copyInto(h, 263)
        val sum = h.sumOf { it.toInt() and 0xFF }
        String.format("%06o\u0000 ", sum).toByteArray(Charsets.US_ASCII).copyInto(h, 148)
        return ByteArrayOutputStream().apply {
            write(h)
            if (data.isNotEmpty()) {
                write(data)
                val rem = data.size % 512
                if (rem != 0) write(ByteArray(512 - rem))
            }
            write(ByteArray(1024))
        }.toByteArray()
    }
}
