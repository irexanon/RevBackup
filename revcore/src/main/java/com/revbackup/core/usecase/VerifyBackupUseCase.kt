package com.revbackup.core.usecase

import com.revbackup.core.api.RevError
import com.revbackup.core.api.RevResult
import com.revbackup.core.engine.RevAppInspectorEngine

/**
 * Use-case for verifying backup manifest integrity, SHA-256 digests, and streaming AEAD decryption
 * (returning [RevError.CryptoError] with code `ERR_WRONG_PASSWORD` when the passphrase is wrong).
 */
class VerifyBackupUseCase(
    private val inspector: RevAppInspectorEngine
) {
    suspend operator fun invoke(
        ref: String,
        passphrase: String = "",
        onProgress: (percent: Int, phase: String, item: String) -> Unit = { _, _, _ -> }
    ): RevResult<String> = inspector.verifyOrTestRestore(ref, passphrase, onProgress).fold(
        onSuccess = { RevResult.Ok(it) },
        onFailure = { RevResult.Err(RevError.fromThrowable(it, "ERR_VERIFY")) }
    )

    suspend fun verifyAll(
        onProgress: (percent: Int, phase: String, item: String) -> Unit = { _, _, _ -> }
    ): RevResult<Triple<Int, Int, List<String>>> = RevResult.catching("ERR_VERIFY") {
        inspector.verifyAllLocalBackups(onProgress)
    }
}
