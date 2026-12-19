package com.revbackup.core.sba

import android.content.Context
import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.revbackup.core.daemon.RevDaemonClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Hosts native SBA1/SBA2 fd-passing operations against the privileged ROOT/Shizuku daemon:
 * - App opens output/input file descriptor and passes ParcelFileDescriptor to daemon (no large Binder payloads).
 * - Retries ONCE if the daemon disconnects mid-run (DeadObjectException / RemoteException).
 * - Writes to atomic sibling temp file `.<name>.root-<nanoTime>`, fsyncs, and renames on success.
 */
object SbaDaemonBridge {
    suspend fun packTreesViaFd(
        context: Context,
        backend: RevDaemonClient.Backend,
        sourceDirs: List<Pair<String, String>>, // entryName -> sourceDir
        outputArchiveFile: File,
        excludeCache: Boolean = true,
        zstdLevel: Int = SbaContainerFormat.CompressionPreset.FASTEST.zstdLevel,
        passphrase: String = "",
        argon2Iterations: Int = SbaContainerFormat.DEFAULT_ARGON2_ITERS,
        argon2MemoryKiB: Int = SbaContainerFormat.DEFAULT_ARGON2_MEM_KIB,
        argon2Parallelism: Int = SbaContainerFormat.DEFAULT_ARGON2_PAR,
        chunkSize: Int = SbaContainerFormat.DEFAULT_CHUNK_SIZE,
        archiveMetaJson: String = "{}",
        onProgress: (percent: Int, bytes: Long, entries: Long) -> Unit = { _, _, _ -> }
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        outputArchiveFile.parentFile?.mkdirs()

        var lastErr: Throwable? = null
        repeat(2) { attempt ->
            coroutineContext.ensureActive()
            val tmpFile = SbaLayoutManager.tempSiblingFile(outputArchiveFile)
            try {
                var packRes: JSONObject? = null
                val pfd = ParcelFileDescriptor.open(
                    tmpFile,
                    ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE or
                        ParcelFileDescriptor.MODE_READ_WRITE
                )
                pfd.use { fd ->
                    val req = JSONObject().apply {
                        put("format", "sba1")
                        put("excludeCache", excludeCache)
                        put("zstdLevel", zstdLevel)
                        put("encMethod", if (passphrase.isNotEmpty()) SbaContainerFormat.ENC_AEGIS_256 else SbaContainerFormat.ENC_NONE)
                        put("passphrase", passphrase)
                        put("argon2Iters", argon2Iterations)
                        put("argon2MemKib", argon2MemoryKiB)
                        put("argon2Par", argon2Parallelism)
                        put("chunkSize", chunkSize)
                        put("archiveMetaJson", archiveMetaJson)
                        put("roots", JSONArray().apply {
                            sourceDirs.forEach { (entry, dir) ->
                                put(JSONObject().apply {
                                    put("entry", entry)
                                    put("dir", dir)
                                })
                            }
                        })
                    }.toString()
                    val res = RevDaemonClient.packArchiveToFd(
                        context = context,
                        backend = backend,
                        requestJson = req,
                        outFd = fd
                    ) { pct, _, _, done, total ->
                        onProgress(pct, done, total)
                    }
                    if (res.optBoolean("ok", false) && !res.optBoolean("empty", false)) {
                        runCatching { fd.fileDescriptor.sync() }
                    }
                    packRes = res
                }
                val res = checkNotNull(packRes)
                if (res.optBoolean("ok", false)) {
                    if (res.optBoolean("empty", false)) {
                        tmpFile.delete()
                        return@withContext Result.success(res)
                    }
                    if (!tmpFile.renameTo(outputArchiveFile)) {
                        tmpFile.copyTo(outputArchiveFile, overwrite = true)
                        tmpFile.delete()
                    }
                    return@withContext Result.success(res)
                }
                tmpFile.delete()
                val errCode = res.optString("code", "ERR_SBA_PACK")
                val errMsg = res.optString("message", "Native SBA pack failed")
                val fullMsg = if (errCode.isNotBlank() && !errMsg.contains(errCode)) "$errCode: $errMsg" else errMsg
                if (errCode == "ERR_DAEMON_DEAD" && attempt == 0) {
                    lastErr = DeadObjectException(fullMsg)
                    coroutineContext.ensureActive()
                    return@repeat
                }
                return@withContext Result.failure(IllegalStateException(fullMsg))
            } catch (ce: CancellationException) {
                tmpFile.delete()
                throw ce
            } catch (e: DeadObjectException) {
                lastErr = e
                tmpFile.delete()
                if (attempt == 1) return@withContext Result.failure(e)
            } catch (e: RemoteException) {
                lastErr = e
                tmpFile.delete()
                if (attempt == 1) return@withContext Result.failure(e)
            } catch (t: Throwable) {
                tmpFile.delete()
                return@withContext Result.failure(t)
            }
        }
        Result.failure(lastErr ?: IllegalStateException("SBA pack failed after retry"))
    }

    suspend fun unpackTreesViaFd(
        context: Context,
        backend: RevDaemonClient.Backend,
        inputArchiveFile: File,
        targets: List<Pair<String, String>>, // entryName -> targetDir
        passphrase: String = "",
        targetUid: Int = -1,
        targetGid: Int = -1,
        cacheGid: Int = -1,
        restoreSelinux: Boolean = false,
        onProgress: (percent: Int, bytes: Long, entries: Long) -> Unit = { _, _, _ -> }
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        var lastErr: Throwable? = null
        repeat(2) { attempt ->
            coroutineContext.ensureActive()
            try {
                val pfd = ParcelFileDescriptor.open(inputArchiveFile, ParcelFileDescriptor.MODE_READ_ONLY)
                pfd.use { fd ->
                    val req = JSONObject().apply {
                        put("format", "sba1")
                        put("passphrase", passphrase)
                        put("targetUid", targetUid)
                        put("targetGid", targetGid)
                        put("cacheGid", cacheGid)
                        put("restoreSelinux", restoreSelinux)
                        put("roots", JSONArray().apply {
                            targets.forEach { (entry, dir) ->
                                put(JSONObject().apply {
                                    put("entry", entry)
                                    put("dir", dir)
                                })
                            }
                        })
                    }.toString()
                    val res = RevDaemonClient.unpackArchiveFromFd(
                        context = context,
                        backend = backend,
                        inFd = fd,
                        requestJson = req
                    ) { pct, _, _, done, total ->
                        onProgress(pct, done, total)
                    }
                    if (res.optBoolean("ok", false)) {
                        return@withContext Result.success(res)
                    }
                    val errCode = res.optString("code", "ERR_SBA_UNPACK")
                    val errMsg = res.optString("message", "Native SBA unpack failed")
                    val fullMsg = if (errCode.isNotBlank() && !errMsg.contains(errCode)) "$errCode: $errMsg" else errMsg
                    if (errCode == "ERR_DAEMON_DEAD" && attempt == 0) {
                        lastErr = DeadObjectException(fullMsg)
                        coroutineContext.ensureActive()
                        return@repeat
                    }
                    return@withContext Result.failure(
                        if (errCode == "ERR_WRONG_PASSWORD") SecurityException(fullMsg) else IllegalStateException(fullMsg)
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: DeadObjectException) {
                lastErr = e
                if (attempt == 1) return@withContext Result.failure(e)
            } catch (e: RemoteException) {
                lastErr = e
                if (attempt == 1) return@withContext Result.failure(e)
            } catch (t: Throwable) {
                return@withContext Result.failure(t)
            }
        }
        Result.failure(lastErr ?: IllegalStateException("SBA unpack failed after retry"))
    }
}
