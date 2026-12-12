package com.revbackup.core.api

/**
 * Sealed result type returned by the [RevEngine] public API so exceptions never
 * cross the `:revcore` module boundary.
 */
sealed interface RevResult<out T> {
    data class Ok<out T>(val value: T) : RevResult<T>
    data class Err(val error: RevError) : RevResult<Nothing>

    val isOk: Boolean get() = this is Ok
    val isErr: Boolean get() = this is Err

    fun getOrNull(): T? = (this as? Ok)?.value
    fun errorOrNull(): RevError? = (this as? Err)?.error

    companion object {
        inline fun <T> catching(
            defaultCode: String = "ERR_ENGINE",
            block: () -> T
        ): RevResult<T> = try {
            Ok(block())
        } catch (t: Throwable) {
            Err(RevError.fromThrowable(t, defaultCode))
        }
    }
}

inline fun <T, R> RevResult<T>.map(transform: (T) -> R): RevResult<R> = when (this) {
    is RevResult.Ok -> RevResult.Ok(transform(value))
    is RevResult.Err -> this
}

inline fun <T> RevResult<T>.onOk(action: (T) -> Unit): RevResult<T> {
    if (this is RevResult.Ok) action(value)
    return this
}

inline fun <T> RevResult<T>.onErr(action: (RevError) -> Unit): RevResult<T> {
    if (this is RevResult.Err) action(error)
    return this
}

fun <T> RevResult<T>.getOrDefault(defaultValue: T): T = when (this) {
    is RevResult.Ok -> value
    is RevResult.Err -> defaultValue
}

/**
 * Structured error hierarchy exposed by [RevEngine].
 */
sealed class RevError(
    open val code: String,
    open val message: String
) {
    data class PrivilegeRequired(
        override val message: String,
        override val code: String = "ERR_PRIVILEGE"
    ) : RevError(code, message)

    data class InvalidInput(
        override val message: String,
        override val code: String = "ERR_INVALID_INPUT"
    ) : RevError(code, message)

    data class NotFound(
        override val message: String,
        override val code: String = "ERR_NOT_FOUND"
    ) : RevError(code, message)

    data class CryptoError(
        override val message: String,
        override val code: String = "ERR_CRYPTO"
    ) : RevError(code, message)

    data class IoError(
        override val message: String,
        override val code: String = "ERR_IO"
    ) : RevError(code, message)

    data class NetworkError(
        override val message: String,
        override val code: String = "ERR_NETWORK"
    ) : RevError(code, message)

    data class Cancelled(
        override val message: String = "Operation cancelled",
        override val code: String = "ERR_CANCELLED"
    ) : RevError(code, message)

    data class OperationFailed(
        override val message: String,
        override val code: String = "ERR_OPERATION_FAILED"
    ) : RevError(code, message)

    companion object {
        fun fromThrowable(t: Throwable, fallbackCode: String = "ERR_ENGINE"): RevError {
            val raw = t.message?.trim().orEmpty().ifBlank { t::class.simpleName ?: "Unknown error" }
            return when {
                t is kotlinx.coroutines.CancellationException -> Cancelled(raw)
                t is IllegalArgumentException || raw.contains("ERR_INVALID", true) -> InvalidInput(raw)
                t is javax.crypto.AEADBadTagException ||
                    raw.contains("ERR_WRONG_PASSWORD", true) ||
                    raw.contains("ERR_CRYPTO", true) ||
                    raw.contains("ERR_DECRYPT", true) ||
                    raw.contains("ERR_PASSPHRASE", true) ||
                    raw.contains("passphrase", true) -> CryptoError(
                        message = if (t is javax.crypto.AEADBadTagException || raw.contains("ERR_WRONG_PASSWORD", true)) {
                            "Wrong password or corrupted encrypted archive"
                        } else raw,
                        code = if (t is javax.crypto.AEADBadTagException || raw.contains("ERR_WRONG_PASSWORD", true)) {
                            "ERR_WRONG_PASSWORD"
                        } else "ERR_CRYPTO"
                    )
                t is SecurityException || (raw.contains("root", true) && raw.contains("require", true)) -> PrivilegeRequired(raw)
                t is java.io.FileNotFoundException || raw.contains("not found", true) -> NotFound(raw)
                t is java.net.UnknownHostException || t is java.net.SocketTimeoutException || raw.contains("HTTP ", true) -> NetworkError(raw)
                t is java.io.IOException -> IoError(raw)
                else -> OperationFailed(raw, fallbackCode)
            }
        }
    }
}
