package com.revbackup.core.sba

import android.content.Context
import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.revbackup.core.daemon.RevDaemonClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Hosts native SBA1/SBA2 fd-passing operations against the privileged ROOT/Shizuku daemon:
 * - App opens output/input file descriptor and passes ParcelFileDescriptor to daemon (no large Binder payloads).
 * - Retries ONCE if the daemon disconnects mid-run (DeadObjectException / RemoteException).
 * - Writes to atomic sibling temp file `.<name>.root-<nanoTime>` and renames on success.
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
        archiveMetaJson: String = "{}",
        onProgress: (percent: Int, bytes: Long, entries: Long) -> Unit = { _, _, _ -> }
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        val tmpFile = SbaLayoutManager.tempSiblingFile(outputArchiveFile)
        outputArchiveFile.parentFile?.mkdirs()

        var lastErr: Throwable? = null
        repeat(2) { attempt ->
            try {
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
                    return@withContext Result.failure(IllegalStateException(res.optString("message", "Native SBA pack failed")))
                }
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
        tmpFile.delete()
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
        restoreSelinux: Boolean = true,
        onProgress: (percent: Int, bytes: Long, entries: Long) -> Unit = { _, _, _ -> }
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        var lastErr: Throwable? = null
        repeat(2) { attempt ->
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
                    return@withContext Result.failure(IllegalStateException(res.optString("message", "Native SBA unpack failed")))
                }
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
