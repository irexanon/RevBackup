package com.revbackup.core.crypto

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.system.Os
import com.revbackup.core.archive.RevPosixFs
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyFactory
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Hardware-backed local credential & token sealer using AndroidKeyStore AES-256-GCM
 * (`revbackup_secret_box_v1`), with an automatic owner-only (`0600`) local key fallback
 * when running inside JVM/Robolectric unit tests where AndroidKeyStore is unavailable.
 *
 * Envelope format:
 *   `REVSBOX1:AKS:<ivHex>:<cipherAndTagHex>`
 *   `REVSBOX1:LOCAL:<ivHex>:<cipherAndTagHex>`
 *
 * Legacy plaintext files lacking the `REVSBOX1:` prefix are transparently read and
 * upgraded in-place on first read/write.
 */
object RevSecretBox {
    const val ENVELOPE_PREFIX = "REVSBOX1:"
    private const val MODE_AKS = "AKS"
    private const val MODE_LOCAL = "LOCAL"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "revbackup_secret_box_v1"
    private const val LOCAL_FALLBACK_DIR_NAME = ".keystore_fallback"
    private const val LOCAL_FALLBACK_KEY_FILE = "sbox_master.key"
    private const val GCM_TAG_BITS = 128
    private const val GCM_IV_BYTES = 12
    private val lock = Any()

    fun isSealedText(raw: String): Boolean = raw.startsWith(ENVELOPE_PREFIX)

    /**
     * Encrypts [plaintext] UTF-8 string into a `REVSBOX1:...` envelope.
     */
    fun wrapText(plaintext: String, fallbackRootDir: File, aad: String = ""): String {
        val plainBytes = plaintext.toByteArray(Charsets.UTF_8)
        val aadBytes = aad.toByteArray(Charsets.UTF_8)
        val aksKey = obtainAndroidKeyStoreKeyOrNull()
        if (aksKey != null) {
            val sealedAks = runCatching {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, aksKey)
                if (aadBytes.isNotEmpty()) cipher.updateAAD(aadBytes)
                val ct = cipher.doFinal(plainBytes)
                val iv = cipher.iv ?: error("Missing KeyStore GCM IV")
                "$ENVELOPE_PREFIX$MODE_AKS:${toHex(iv)}:${toHex(ct)}"
            }.getOrNull()
            if (sealedAks != null) return sealedAks
        }

        val localKey = obtainOrCreateLocalFallbackKey(fallbackRootDir)
        val iv = ByteArray(GCM_IV_BYTES).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, localKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        if (aadBytes.isNotEmpty()) cipher.updateAAD(aadBytes)
        val ct = cipher.doFinal(plainBytes)
        return "$ENVELOPE_PREFIX$MODE_LOCAL:${toHex(iv)}:${toHex(ct)}"
    }

    /**
     * Decrypts a `REVSBOX1:...` envelope back into UTF-8 plaintext.
     * If [stored] does not start with `REVSBOX1:`, returns [stored] as legacy plaintext.
     */
    fun unwrapText(stored: String, fallbackRootDir: File, aad: String = ""): String {
        if (!stored.startsWith(ENVELOPE_PREFIX)) return stored
        val body = stored.removePrefix(ENVELOPE_PREFIX).trim()
        val parts = body.split(':', limit = 3)
        require(parts.size == 3) { "ERR_SECRET_BOX: Malformed secret box envelope" }
        val mode = parts[0]
        val iv = fromHex(parts[1])
        val ct = fromHex(parts[2])
        require(iv.isNotEmpty() && ct.size >= 16) { "ERR_SECRET_BOX: Truncated secret box payload" }

        val key: SecretKey = when (mode) {
            MODE_AKS -> obtainAndroidKeyStoreKeyOrNull()
                ?: throw SecurityException("ERR_SECRET_BOX: AndroidKeyStore key unavailable")
            MODE_LOCAL -> obtainOrCreateLocalFallbackKey(fallbackRootDir)
            else -> throw SecurityException("ERR_SECRET_BOX: Unsupported secret box mode '$mode'")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val aadBytes = aad.toByteArray(Charsets.UTF_8)
        if (aadBytes.isNotEmpty()) cipher.updateAAD(aadBytes)
        val plain = cipher.doFinal(ct)
        return String(plain, Charsets.UTF_8)
    }

    /**
     * Writes [plaintext] encrypted with [wrapText] atomically to [target] with strict `0600`
     * owner-only file permissions and `0700` directory permissions.
     */
    fun writeSecretFile(target: File, plaintext: String, fallbackRootDir: File, aad: String = "") {
        synchronized(lock) {
            val parent = target.parentFile
            if (parent != null) {
                parent.mkdirs()
                enforceOwnerOnlyDir(parent)
            }
            val sealed = wrapText(plaintext, fallbackRootDir, aad)
            val tmp = File(parent ?: fallbackRootDir, ".${target.name}.${System.nanoTime()}.sbox.tmp")
            try {
                tmp.writeText(sealed, Charsets.UTF_8)
                enforceOwnerOnlyFile(tmp)
                RevPosixFs.atomicReplaceFile(tmp, target, fsyncFile = true)
                enforceOwnerOnlyFile(target)
            } finally {
                if (tmp.exists()) {
                    secureZeroAndDelete(tmp)
                }
            }
        }
    }

    /**
     * Reads and unwraps [target]. If [target] contains legacy unsealed plaintext and
     * [autoMigratePlaintext] is true, transparently upgrades [target] to an encrypted envelope.
     */
    fun readSecretFile(
        target: File,
        fallbackRootDir: File,
        aad: String = "",
        autoMigratePlaintext: Boolean = true
    ): String {
        synchronized(lock) {
            if (!target.exists() || !target.isFile) return ""
            val raw = runCatching { target.readText(Charsets.UTF_8) }.getOrDefault("")
            if (raw.isEmpty()) return ""
            if (!raw.startsWith(ENVELOPE_PREFIX)) {
                if (autoMigratePlaintext && target.canWrite()) {
                    runCatching { writeSecretFile(target, raw, fallbackRootDir, aad) }
                }
                return raw
            }
            return unwrapText(raw, fallbackRootDir, aad)
        }
    }

    /**
     * Overwrites [file] with zero bytes (up to 16 MiB cap) and deletes it.
     */
    fun secureZeroAndDelete(file: File): Boolean {
        if (!file.exists()) return true
        runCatching {
            if (file.isFile) {
                val len = file.length().coerceIn(0L, 16L * 1024L * 1024L)
                if (len > 0L) {
                    RandomAccessFile(file, "rw").use { raf ->
                        val zeros = ByteArray(minOf(len, 16_384L).toInt())
                        var remaining = len
                        raf.seek(0L)
                        while (remaining > 0L) {
                            val chunk = minOf(remaining, zeros.size.toLong()).toInt()
                            raf.write(zeros, 0, chunk)
                            remaining -= chunk
                        }
                        runCatching { raf.fd.sync() }
                    }
                }
            }
        }
        return runCatching { Files.deleteIfExists(file.toPath()) }.getOrElse { file.delete() }
    }

    fun enforceOwnerOnlyFile(file: File) {
        val osOk = runCatching {
            Os.chmod(file.absolutePath, 0b110_000_000) // 0600
            true
        }.getOrDefault(false)
        if (!osOk) {
            val nioOk = runCatching {
                Files.setPosixFilePermissions(
                    file.toPath(),
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
                )
                true
            }.getOrDefault(false)
            if (!nioOk) {
                runCatching {
                    file.setReadable(false, false)
                    file.setWritable(false, false)
                    file.setExecutable(false, false)
                    file.setReadable(true, true)
                    file.setWritable(true, true)
                }
            }
        }
    }

    fun enforceOwnerOnlyDir(dir: File) {
        val osOk = runCatching {
            Os.chmod(dir.absolutePath, 0b111_000_000) // 0700
            true
        }.getOrDefault(false)
        if (!osOk) {
            runCatching {
                Files.setPosixFilePermissions(
                    dir.toPath(),
                    setOf(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE,
                        PosixFilePermission.OWNER_EXECUTE
                    )
                )
            }
        }
    }

    /**
     * Ensures the vault protection key exists and returns a human-readable backend descriptor
     * (`AndroidKeyStore Hardware/TEE` or `AndroidKeyStore Software` or `Local Owner-Only Keystore`).
     */
    fun ensureVaultKeyDescriptor(fallbackRootDir: File): Pair<String, String> {
        val aks = obtainAndroidKeyStoreKeyOrNull()
        if (aks != null) {
            val hw = runCatching {
                val factory = KeyFactory.getInstance(aks.algorithm, KEYSTORE_PROVIDER)
                val info = factory.getKeySpec(aks, KeyInfo::class.java) as KeyInfo
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    info.securityLevel >= KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT
                } else {
                    @Suppress("DEPRECATION")
                    info.isInsideSecureHardware
                }
            }.getOrDefault(false)
            val backendLabel = if (hw) "AndroidKeyStore (TEE/StrongBox)" else "AndroidKeyStore"
            return KEY_ALIAS to backendLabel
        }
        obtainOrCreateLocalFallbackKey(fallbackRootDir)
        return KEY_ALIAS to "Local Vault Keybox (0600)"
    }

    private fun obtainAndroidKeyStoreKeyOrNull(): SecretKey? = synchronized(lock) {
        runCatching {
            val ks = KeyStore.getInstance(KEYSTORE_PROVIDER)
            ks.load(null)
            val existing = (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
            if (existing != null) return@runCatching existing

            val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            keyGen.init(spec)
            keyGen.generateKey()
        }.getOrNull()
    }

    private fun obtainOrCreateLocalFallbackKey(fallbackRootDir: File): SecretKey = synchronized(lock) {
        val dir = File(fallbackRootDir, LOCAL_FALLBACK_DIR_NAME).apply {
            mkdirs()
            enforceOwnerOnlyDir(this)
        }
        val keyFile = File(dir, LOCAL_FALLBACK_KEY_FILE)
        if (keyFile.exists() && keyFile.isFile) {
            val hex = runCatching { keyFile.readText(Charsets.UTF_8).trim() }.getOrDefault("")
            val decoded = runCatching { fromHex(hex) }.getOrNull()
            if (decoded != null && decoded.size == 32) {
                return@synchronized SecretKeySpec(decoded, "AES")
            }
        }
        val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val tmp = File(dir, ".$LOCAL_FALLBACK_KEY_FILE.${System.nanoTime()}.tmp")
        try {
            tmp.writeText(toHex(raw), Charsets.UTF_8)
            enforceOwnerOnlyFile(tmp)
            RevPosixFs.atomicReplaceFile(tmp, keyFile, fsyncFile = true)
            enforceOwnerOnlyFile(keyFile)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
        SecretKeySpec(raw, "AES")
    }

    private fun toHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val hexDigits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hexDigits[v ushr 4]
            chars[i * 2 + 1] = hexDigits[v and 0x0F]
        }
        return String(chars)
    }

    private fun fromHex(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "Invalid hex length" }
        return ByteArray(clean.length / 2) { idx ->
            val hi = Character.digit(clean[idx * 2], 16)
            val lo = Character.digit(clean[idx * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex character" }
            ((hi shl 4) or lo).toByte()
        }
    }
}
