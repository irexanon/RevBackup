package com.revbackup.core.privilege

import android.os.Build
import com.revbackup.core.model.RootBackend
import com.revbackup.core.model.ToolBinaryStatus
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String
) {
    val ok: Boolean get() = exitCode == 0
}

object RootShell {
    init {
        runCatching {
            Shell.setDefaultBuilder(
                Shell.Builder.create()
                    .setFlags(Shell.FLAG_MOUNT_MASTER)
                    .setTimeout(15)
            )
        }
    }
    private val candidateBinDirs: List<String>
        get() = listOf(
            "/data/adb/revbackup/bin",
            "/data/data/com.termux/files/usr/bin",
            "/data/adb/ksu/bin",
            "/data/adb/ap/bin",
            "/data/adb/magisk",
            "/data/local/tmp/revbackup/bin",
            "/system/bin",
            "/system/xbin",
            "/vendor/bin",
            "/sbin"
        )

    fun primaryAbi(): String =
        Build.SUPPORTED_ABIS.firstOrNull()?.takeIf { it.isNotBlank() } ?: "arm64-v8a"

    @Volatile
    var lastProbeSawDenied: Boolean = false
        private set

    @Volatile
    var resolvedSuPath: String = ""
        private set

    suspend fun probeRootBackend(): RootBackend = withContext(Dispatchers.IO) {
        lastProbeSawDenied = false
        resolvedSuPath = ""

        val libsuShell = runCatching { Shell.getShell() }.getOrNull()
        val isRoot = libsuShell?.isRoot == true
        if (!isRoot) {
            val probe = runProcess(listOf("su", "-c", "id"), timeoutSec = 5)
            if (probe.exitCode != 0 || !probe.stdout.contains("uid=0")) {
                val errLower = (probe.stderr + " " + probe.stdout).lowercase()
                if (probe.exitCode in listOf(1, 13, 126, 255) ||
                    errLower.contains("denied") ||
                    errLower.contains("permission") ||
                    errLower.contains("not allowed") ||
                    errLower.contains("refused")
                ) {
                    lastProbeSawDenied = true
                }
                return@withContext RootBackend.NONE
            }
        }

        val suPathRes = execRoot("command -v su 2>/dev/null || echo su", timeoutSec = 3)
        resolvedSuPath = suPathRes.stdout.trim().ifBlank { "su" }

        val detect = execRoot(
            "if [ -x /data/adb/ksud ] || [ -d /data/adb/ksu ] || command -v ksud >/dev/null 2>&1; then echo KSU; " +
                "elif [ -x /data/adb/apd ] || [ -d /data/adb/ap ] || command -v apd >/dev/null 2>&1; then echo APATCH; " +
                "elif command -v magisk >/dev/null 2>&1 || [ -d /data/adb/magisk ]; then echo MAGISK; " +
                "else echo UNKNOWN; fi",
            timeoutSec = 5
        )
        when (detect.stdout.trim().lineSequence().firstOrNull()?.trim()) {
            "KSU" -> RootBackend.KERNEL_SU
            "APATCH" -> RootBackend.APATCH
            "MAGISK" -> RootBackend.MAGISK
            else -> RootBackend.GENERIC_SU
        }
    }

    suspend fun discoverTools(rooted: Boolean): List<ToolBinaryStatus> = withContext(Dispatchers.IO) {
        val tools = listOf("tar", "gzip", "rclone", "restic", "restorecon", "pm", "appops")
        val pathDirs = (candidateBinDirs + (System.getenv("PATH")?.split(":").orEmpty())).distinct()
        tools.map { tool ->
            val foundPath = if (rooted) {
                val res = execRoot("PATH=${buildSearchPath()}:\$PATH command -v $tool 2>/dev/null || true", 4)
                res.stdout.trim().lineSequence().firstOrNull()?.takeIf { it.startsWith("/") }.orEmpty()
            } else {
                pathDirs.map { File(it, tool) }.firstOrNull { it.exists() && it.canExecute() }?.absolutePath.orEmpty()
            }
            val purpose = when (tool) {
                "tar" -> "Archive packaging & extraction"
                "gzip" -> "Gzip compression stream"
                "rclone" -> "External remote cloud sync CLI"
                "restic" -> "External deduplicated repo CLI"
                "restorecon" -> "SELinux context restoration"
                "pm" -> "Package manager install & queries"
                "appops" -> "AppOps permission state control"
                else -> "System utility"
            }
            ToolBinaryStatus(
                name = tool,
                available = foundPath.isNotEmpty(),
                resolvedPath = foundPath,
                purpose = purpose,
                hasKotlinFallback = tool in setOf("tar", "gzip", "pm")
            )
        }
    }

    fun buildSearchPath(): String =
        (candidateBinDirs + (System.getenv("PATH")?.split(":").orEmpty()))
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(":")

    suspend fun execRoot(command: String, timeoutSec: Long = 30): ShellResult = withContext(Dispatchers.IO) {
        val boundedSec = timeoutSec.coerceIn(1L, 600L)
        val shell = runCatching { Shell.getShell() }.getOrNull()
        if (shell != null && shell.isRoot) {
            val future = java.util.concurrent.CompletableFuture<ShellResult>()
            val worker = Thread({
                try {
                    val out = mutableListOf<String>()
                    val err = mutableListOf<String>()
                    val res = shell.newJob().add(command).to(out, err).exec()
                    future.complete(ShellResult(res.code, out.joinToString("\n"), err.joinToString("\n")))
                } catch (t: Throwable) {
                    future.completeExceptionally(t)
                }
            }, "RevRootShellJob").apply {
                isDaemon = true
                start()
            }
            try {
                return@withContext future.get(boundedSec, TimeUnit.SECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                // Close the wedged root shell so subsequent invocations spawn a clean su process
                runCatching { shell.close() }
                worker.interrupt()
                return@withContext ShellResult(124, "", "Timed out after ${boundedSec}s")
            } catch (_: Exception) {
                // Fall back to direct su process below
            }
        }

        val suBin = resolvedSuPath.ifBlank { "su" }
        runProcess(listOf(suBin, "-c", command), boundedSec)
    }

    suspend fun execRootArgs(
        scriptBody: String,
        args: List<String>,
        timeoutSec: Long = 30
    ): ShellResult = withContext(Dispatchers.IO) {
        val quotedArgs = args.joinToString(" ") { shellSingleQuote(it) }
        val command = "sh -c ${shellSingleQuote(scriptBody)} _ $quotedArgs"
        execRoot(command, timeoutSec)
    }

    fun shellSingleQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    private fun runProcess(argv: List<String>, timeoutSec: Long): ShellResult {
        return try {
            val proc = ProcessBuilder(argv).start()
            val stdoutRef = java.util.concurrent.atomic.AtomicReference("")
            val stderrRef = java.util.concurrent.atomic.AtomicReference("")
            val outReader = Thread({
                stdoutRef.set(runCatching { proc.inputStream.bufferedReader().use { it.readText() } }.getOrDefault(""))
            }, "RevRootProcStdout").apply { isDaemon = true; start() }
            val errReader = Thread({
                stderrRef.set(runCatching { proc.errorStream.bufferedReader().use { it.readText() } }.getOrDefault(""))
            }, "RevRootProcStderr").apply { isDaemon = true; start() }

            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                runCatching { proc.inputStream.close() }
                runCatching { proc.errorStream.close() }
                runCatching { outReader.join(1_000L) }
                runCatching { errReader.join(1_000L) }
                return ShellResult(124, stdoutRef.get(), "Timed out after ${timeoutSec}s")
            }
            runCatching { outReader.join(2_000L) }
            runCatching { errReader.join(2_000L) }
            ShellResult(proc.exitValue(), stdoutRef.get(), stderrRef.get())
        } catch (e: Exception) {
            ShellResult(-1, "", e.message ?: "Execution failed")
        }
    }
}
