package com.revbackup.app.data.engine

import com.revbackup.core.crypto.RevVaultCrypto
import java.io.File

/**
 * App-layer facade over RevCore's [RevVaultCrypto] streaming chunked AEAD (RVB2) engine.
 * Writes native RVB2 archives and transparently decrypts legacy VDB2/VDB1 archives.
 */
object ChunkedAeadCrypto {
    const val FORMAT_MAGIC = RevVaultCrypto.FORMAT_MAGIC_RVB2
    const val FORMAT_VERSION: Byte = RevVaultCrypto.FORMAT_VERSION_2
    const val DEFAULT_PBKDF2_ITERATIONS = RevVaultCrypto.DEFAULT_PBKDF2_ITERATIONS
    const val LEGACY_PBKDF2_ITERATIONS = RevVaultCrypto.LEGACY_PBKDF2_ITERATIONS
    const val DEFAULT_CHUNK_SIZE = RevVaultCrypto.DEFAULT_CHUNK_SIZE
    const val MIN_CHUNK_SIZE = RevVaultCrypto.MIN_CHUNK_SIZE
    const val MAX_CHUNK_SIZE = RevVaultCrypto.MAX_CHUNK_SIZE

    const val ROLE_ARCHIVE: Byte = RevVaultCrypto.ROLE_ARCHIVE
    const val ROLE_CONFIG: Byte = RevVaultCrypto.ROLE_CONFIG

    fun encryptFile(
        inputFile: File,
        outputFile: File,
        passphrase: String,
        role: Byte = ROLE_ARCHIVE,
        iterations: Int = DEFAULT_PBKDF2_ITERATIONS,
        chunkSize: Int = DEFAULT_CHUNK_SIZE
    ) {
        RevVaultCrypto.encryptFile(
            inputFile = inputFile,
            outputFile = outputFile,
            passphrase = passphrase,
            role = role,
            iterations = iterations,
            chunkSize = chunkSize
        )
    }

    fun decryptFile(
        inputFile: File,
        outputFile: File,
        passphrase: String,
        expectedRole: Byte = ROLE_ARCHIVE
    ) {
        try {
            RevVaultCrypto.decryptFile(
                inputFile = inputFile,
                outputFile = outputFile,
                passphrase = passphrase,
                expectedRole = expectedRole
            )
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException("ERR_DECRYPT: ${e.message ?: e::class.simpleName}", e)
        }
    }

    fun isEncryptedVaultFile(file: File): Boolean = RevVaultCrypto.isEncryptedVaultFile(file)
}
