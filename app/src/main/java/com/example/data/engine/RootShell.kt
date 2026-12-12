package com.example.data.engine

import android.os.Build
import com.example.data.model.RootBackend
import com.example.data.model.ToolBinaryStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String
)

object RootShell {

    private val candidateBinDirs: List<String>
        get() {
            val abi = primaryAbi()
            return listOf(
                "/data/adb/modules/vdbackup/bin/$abi",
                "/data/adb/vdbackup/bin/$abi",
                "/data/data/com.termux/files/usr/bin",
                "/data/adb/ksu/bin",
                "/data/adb/ap/bin",
                "/data/adb/magisk",
                "/system/bin",
                "/system/xbin",
                "/vendor/bin",
                "/sbin"
            )
        }

    fun primaryAbi(): String =
        Build.SUPPORTED_ABIS.firstOrNull()?.takeIf { it.isNotBlank() } ?: "arm64-v8a"

    private data class SuInvocation(
        val binary: String,
        val useUidZeroSh: Boolean = false
    ) {
        fun buildArgs(command: String): List<String> = if (useUidZeroSh) {
            listOf(binary, "0", "sh", "-c", command)
        } else {
            listOf(binary, "-c", command)
        }
    }

    @Volatile
    private var cachedSuInvocation: SuInvocation? = null

    @Volatile
    var lastProbeSawDenied: Boolean = false
        private set

    @Volatile
    var resolvedSuPath: String = ""
        private set

    private val probeCandidates: List<SuInvocation> = listOf(
        SuInvocation("su", false),
        SuInvocation("/debug_ramdisk/su", false),
        SuInvocation("/sbin/su", false),
        SuInvocation("/data/adb/ksu/bin/su", false),
        SuInvocation("/data/adb/ap/bin/su", false),
        SuInvocation("/data/adb/magisk/su", false),
        SuInvocation("/system/xbin/su", false),
        SuInvocation("/system/bin/su", false),
        SuInvocation("/vendor/bin/su", false),
        SuInvocation("/su/bin/su", false),
        SuInvocation("su", true),
        SuInvocation("/system/xbin/su", true),
        SuInvocation("/system/bin/su", true)
    )

    suspend fun probeRootBackend(): RootBackend = withContext(Dispatchers.IO) {
        cachedSuInvocation = null
        lastProbeSawDenied = false
        resolvedSuPath = ""

        var working: SuInvocation? = null
        for (candidate in probeCandidates) {
            val res = runProcess(candidate.buildArgs("id"), timeoutSec = 15)
            if (res.exitCode == 0 && res.stdout.contains("uid=0")) {
                working = candidate
                cachedSuInvocation = candidate
                resolvedSuPath = candidate.binary
                break
            }
            val errLower = (res.stderr + " " + res.stdout).lowercase()
            if (res.exitCode in listOf(1, 13, 126, 255) ||
                errLower.contains("denied") ||
                errLower.contains("permission") ||
                errLower.contains("not allowed") ||
                errLower.contains("refused")
            ) {
                lastProbeSawDenied = true
            }
        }

        // Fallback: some ROMs expose KernelSU/Magisk su only via sh PATH lookup
        if (working == null) {
            val shProbe = runProcess(listOf("sh", "-c", "su -c id"), timeoutSec = 12)
            if (shProbe.exitCode == 0 && shProbe.stdout.contains("uid=0")) {
                val suPath = runProcess(listOf("sh", "-c", "command -v su"), 3)
                    .stdout.trim().ifBlank { "su" }
                working = SuInvocation(suPath, false)
                cachedSuInvocation = working
                resolvedSuPath = suPath
            }
        }

        if (working == null) {
            return@withContext RootBackend.NONE
        }

        lastProbeSawDenied = false
        val detect = execRoot(
            "if [ -x /data/adb/ksud ] || [ -d /data/adb/ksu ] || command -v ksud >/dev/null 2>&1; then echo KSU; " +
                "elif [ -x /data/adb/apd ] || [ -d /data/adb/ap ] || command -v apd >/dev/null 2>&1; then echo APATCH; " +
                "elif command -v magisk >/dev/null 2>&1 || [ -d /data/adb/magisk ]; then echo MAGISK; " +
                "else echo SU; fi",
            timeoutSec = 6
        )
        when (detect.stdout.trim()) {
            "KSU" -> RootBackend.KERNEL_SU
            "APATCH" -> RootBackend.APATCH
            "MAGISK" -> RootBackend.MAGISK
            else -> RootBackend.GENERIC_SU
        }
    }

    suspend fun hasVdBackupModule(): Boolean = withContext(Dispatchers.IO) {
        val res = execRoot("[ -f /data/adb/modules/vdbackup/scripts/helper.sh ] && echo YES || echo NO", 3)
        res.exitCode == 0 && res.stdout.trim() == "YES"
    }

    fun buildSearchPath(): String {
        val existing = candidateBinDirs.filter { dir ->
            try {
                File(dir).exists()
            } catch (_: SecurityException) {
                true
            }
        }
        val combined = (candidateBinDirs + existing).distinct()
        return combined.joinToString(":")
    }

    suspend fun discoverTools(isRooted: Boolean): List<ToolBinaryStatus> = withContext(Dispatchers.IO) {
        val toolSpecs = listOf(
            Triple("tar", "External CLI (app uses built-in Kotlin tar fallback)", true),
            Triple("gzip", "External CLI (app uses built-in GZIP fallback)", true),
            Triple("zstd", "External CLI (app uses bundled zstd-jni fallback)", true),
            Triple("lz4", "External CLI (not bundled; falls back to zstd/gzip)", true),
            Triple("age", "External CLI (app uses built-in VDB2 AES-256-GCM fallback)", true),
            Triple("jq", "External CLI required for VD scripts (not bundled in APK)", true),
            Triple("sqlite3", "External CLI (Android ContentResolver used natively)", true),
            Triple("rclone", "Optional external CLI (not bundled in APK)", false),
            Triple("restic", "Optional external CLI (not bundled in APK)", false),
            Triple("rsync", "Optional external CLI (not bundled in APK)", false),
            Triple("ssh", "Optional external CLI (not bundled in APK)", false),
            Triple("abx2xml", "Optional external CLI for Android 12+ ABX XML", false)
        )

        val searchPath = buildSearchPath()
        if (isRooted) {
            val probeCmd = buildString {
                append("export PATH=\"$searchPath:\$PATH\"; ")
                for ((name, _, _) in toolSpecs) {
                    append("p=\$(command -v $name 2>/dev/null || true); echo \"$name|\$p\"; ")
                }
            }
            val result = execRoot(probeCmd, timeoutSec = 6)
            val resolvedMap = result.stdout.lines()
                .mapNotNull { line ->
                    val idx = line.indexOf('|')
                    if (idx > 0) line.substring(0, idx) to line.substring(idx + 1).trim() else null
                }
                .toMap()

            toolSpecs.map { (name, purpose, kotlinFallback) ->
                val p = resolvedMap[name].orEmpty()
                ToolBinaryStatus(
                    name = name,
                    available = p.isNotEmpty(),
                    resolvedPath = p,
                    purpose = purpose,
                    hasKotlinFallback = kotlinFallback
                )
            }
        } else {
            val publicDirs = listOf("/system/bin", "/system/xbin", "/vendor/bin")
            toolSpecs.map { (name, purpose, kotlinFallback) ->
                val found = publicDirs.firstOrNull { dir ->
                    val f = File(dir, name)
                    f.exists() && f.canExecute()
                }
                ToolBinaryStatus(
                    name = name,
                    available = found != null,
                    resolvedPath = found?.let { "$it/$name" } ?: "",
                    purpose = purpose,
                    hasKotlinFallback = kotlinFallback
                )
            }
        }
    }

    suspend fun execRoot(command: String, timeoutSec: Long = 30): ShellResult =
        withContext(Dispatchers.IO) {
            val cached = cachedSuInvocation
            if (cached != null) {
                val res = runProcess(cached.buildArgs(command), timeoutSec)
                if (res.exitCode >= 0) return@withContext res
            }

            var lastResult = ShellResult(-1, "", "No working su binary found")
            for (candidate in probeCandidates) {
                if (candidate == cached) continue
                val idCheck = runProcess(candidate.buildArgs("id"), timeoutSec = 10)
                if (idCheck.exitCode == 0 && idCheck.stdout.contains("uid=0")) {
                    cachedSuInvocation = candidate
                    resolvedSuPath = candidate.binary
                    return@withContext runProcess(candidate.buildArgs(command), timeoutSec)
                }
                lastResult = idCheck
            }
            lastResult
        }

    /**
     * Executes a fixed root shell [script] with untrusted values passed as POSIX positional
     * parameters (`$1`, `$2`, ...) using strict single-quote escaping instead of direct
     * string interpolation.
     */
    suspend fun execRootArgs(
        script: String,
        args: List<String>,
        timeoutSec: Long = 30
    ): ShellResult {
        val quotedScript = com.example.data.privilege.SecurityValidators.shellSingleQuote(script)
        val quotedArgs = args.joinToString(" ") {
            com.example.data.privilege.SecurityValidators.shellSingleQuote(it)
        }
        val invocation = if (quotedArgs.isEmpty()) {
            "sh -c $quotedScript"
        } else {
            "sh -c $quotedScript -- $quotedArgs"
        }
        return execRoot(invocation, timeoutSec)
    }

    suspend fun execLocal(command: String, timeoutSec: Long = 15): ShellResult =
        withContext(Dispatchers.IO) {
            runProcess(listOf("sh", "-c", command), timeoutSec)
        }

    private fun runProcess(cmd: List<String>, timeoutSec: Long): ShellResult {
        return try {
            val pb = ProcessBuilder(cmd)
            pb.redirectErrorStream(false)
            val process = pb.start()
            val stdoutBuilder = StringBuilder()
            val stderrBuilder = StringBuilder()

            val outThread = Thread {
                runCatching {
                    process.inputStream.bufferedReader().use { reader ->
                        stdoutBuilder.append(reader.readText())
                    }
                }
            }
            val errThread = Thread {
                runCatching {
                    process.errorStream.bufferedReader().use { reader ->
                        stderrBuilder.append(reader.readText())
                    }
                }
            }
            outThread.start()
            errThread.start()

            val completed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                process.waitFor(timeoutSec, TimeUnit.SECONDS)
            } else {
                val deadlineMs = System.currentTimeMillis() + (timeoutSec.coerceAtLeast(1L) * 1000L)
                var finished = false
                while (System.currentTimeMillis() < deadlineMs) {
                    try {
                        process.exitValue()
                        finished = true
                        break
                    } catch (_: IllegalThreadStateException) {
                        Thread.sleep(40L)
                    }
                }
                finished
            }
            if (!completed) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    process.destroyForcibly()
                } else {
                    process.destroy()
                }
                outThread.join(300)
                errThread.join(300)
                ShellResult(-1, stdoutBuilder.toString(), "Command timed out after ${timeoutSec}s")
            } else {
                outThread.join(1000)
                errThread.join(1000)
                ShellResult(process.exitValue(), stdoutBuilder.toString(), stderrBuilder.toString())
            }
        } catch (e: Exception) {
            ShellResult(-1, "", e.message ?: "Process execution failed")
        }
    }
}
