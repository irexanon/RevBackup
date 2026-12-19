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
    private val isAndroidRuntime: Boolean =
        System.getProperty("java.vm.name").orEmpty().contains("Dalvik", ignoreCase = true)

    init {
        if (isAndroidRuntime) {
            runCatching {
                Shell.setDefaultBuilder(
                    Shell.Builder.create()
                        .setFlags(Shell.FLAG_MOUNT_MASTER)
                        .setTimeout(15)
                )
            }
        }
    }
    /**
     * Strictly root-owned executable search paths for uid 0 commands.
     * App-writable or world/shell-writable directories (`/data/local/tmp`, `/data/data/com.termux`,
     * `/sdcard`) are intentionally excluded to prevent root binary hijacking.
     */
    internal val trustedRootBinDirs: List<String> = listOf(
        "/data/adb/revbackup/bin",
        "/data/adb/ksu/bin",
        "/data/adb/ap/bin",
        "/data/adb/magisk",
        "/system/bin",
        "/system/xbin",
        "/vendor/bin",
        "/sbin"
    )

    private val unprivilegedBinDirs: List<String> = listOf(
        "/system/bin",
        "/system/xbin",
        "/vendor/bin"
    )

    fun primaryAbi(): String =
        Build.SUPPORTED_ABIS.firstOrNull()?.takeIf { it.isNotBlank() } ?: "arm64-v8a"

    @Volatile
    var lastProbeSawDenied: Boolean = false
        private set

    @Volatile
    var resolvedSuPath: String = ""
        private set

    @Volatile
    private var cachedRootBackend: RootBackend? = null
    @Volatile
    private var cachedRootBackendAtMs: Long = 0L

    @Volatile
    private var cachedToolsKey: Boolean? = null
    @Volatile
    private var cachedToolsList: List<ToolBinaryStatus>? = null
    @Volatile
    private var cachedToolsAtMs: Long = 0L

    private val shellJobExecutor = java.util.concurrent.Executors.newCachedThreadPool { r ->
        Thread(r, "RevRootShellPool").apply { isDaemon = true }
    }

    fun invalidateCaches() {
        cachedRootBackend = null
        cachedRootBackendAtMs = 0L
        cachedToolsKey = null
        cachedToolsList = null
        cachedToolsAtMs = 0L
    }

    private fun obtainWarmLibsuShell(): Shell? {
        if (!isAndroidRuntime) return null
        runCatching { Shell.getCachedShell() }.getOrNull()?.let { cached ->
            if (cached.isAlive) return cached
        }
        val fut = shellJobExecutor.submit<Shell?> {
            runCatching { Shell.getShell() }.getOrNull()
        }
        return try {
            fut.get(3L, TimeUnit.SECONDS)
        } catch (_: Exception) {
            fut.cancel(true)
            null
        }
    }

    suspend fun probeRootBackend(forceRefresh: Boolean = false): RootBackend = withContext(Dispatchers.IO) {
        if (!isAndroidRuntime) return@withContext RootBackend.NONE
        val now = System.currentTimeMillis()
        val prev = cachedRootBackend
        val ttlMs = if (prev == RootBackend.NONE) 15_000L else 60_000L
        if (!forceRefresh && prev != null && (now - cachedRootBackendAtMs) < ttlMs) {
            return@withContext prev
        }
        val libsuShell = obtainWarmLibsuShell()
        val isRoot = libsuShell?.isRoot == true
        if (!forceRefresh && isRoot && prev != null && prev != RootBackend.NONE) {
            return@withContext prev
        }

        lastProbeSawDenied = false
        resolvedSuPath = ""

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
                cachedRootBackend = RootBackend.NONE
                cachedRootBackendAtMs = now
                return@withContext RootBackend.NONE
            }
        }

        // Single combined root probe for both su path and root manager type (1 shell call instead of 2)
        val combined = execRoot(
            "su_p=\$(command -v su 2>/dev/null || echo su); " +
                "if [ -x /data/adb/ksud ] || [ -d /data/adb/ksu ] || command -v ksud >/dev/null 2>&1; then mgr=KSU; " +
                "elif [ -x /data/adb/apd ] || [ -d /data/adb/ap ] || command -v apd >/dev/null 2>&1; then mgr=APATCH; " +
                "elif command -v magisk >/dev/null 2>&1 || [ -d /data/adb/magisk ]; then mgr=MAGISK; " +
                "else mgr=UNKNOWN; fi; " +
                "printf '%s|%s\\n' \"\$su_p\" \"\$mgr\"",
            timeoutSec = 5
        )
        val line = combined.stdout.trim().lineSequence().firstOrNull().orEmpty()
        val parts = line.split('|', limit = 2)
        resolvedSuPath = parts.getOrNull(0)?.trim()?.ifBlank { "su" } ?: "su"
        val backend = when (parts.getOrNull(1)?.trim()) {
            "KSU" -> RootBackend.KERNEL_SU
            "APATCH" -> RootBackend.APATCH
            "MAGISK" -> RootBackend.MAGISK
            else -> RootBackend.GENERIC_SU
        }
        cachedRootBackend = backend
        cachedRootBackendAtMs = System.currentTimeMillis()
        backend
    }

    suspend fun discoverTools(rooted: Boolean, forceRefresh: Boolean = false): List<ToolBinaryStatus> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val existing = cachedToolsList
        if (!forceRefresh && existing != null && cachedToolsKey == rooted && (now - cachedToolsAtMs) < 300_000L) {
            return@withContext existing
        }

        val tools = listOf("tar", "gzip", "rclone", "restic", "restorecon", "pm", "appops")
        val resolvedByTool = HashMap<String, String>(tools.size)

        if (rooted) {
            // Resolve all 7 tools in ONE shell roundtrip strictly from root-owned directories
            val searchPath = shellSingleQuote(buildRootSearchPath())
            val res = execRoot(
                "SP=$searchPath; for t in tar gzip rclone restic restorecon pm appops; do " +
                    "p=\$(PATH=\"\$SP\" command -v \"\$t\" 2>/dev/null || true); " +
                    "printf '%s|%s\\n' \"\$t\" \"\$p\"; done",
                timeoutSec = 6
            )
            res.stdout.lineSequence().forEach { raw ->
                val idx = raw.indexOf('|')
                if (idx > 0) {
                    val t = raw.substring(0, idx).trim()
                    val p = raw.substring(idx + 1).trim()
                    if (p.startsWith("/") && isTrustedRootBinaryPath(p)) {
                        resolvedByTool[t] = p
                    }
                }
            }
        } else {
            val pathDirs = (unprivilegedBinDirs + (System.getenv("PATH")?.split(":").orEmpty())).distinct()
            for (tool in tools) {
                val p = pathDirs.map { File(it, tool) }.firstOrNull { it.exists() && it.canExecute() }?.absolutePath.orEmpty()
                if (p.isNotEmpty()) resolvedByTool[tool] = p
            }
        }

        val discovered = tools.map { tool ->
            val foundPath = resolvedByTool[tool].orEmpty()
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
        cachedToolsKey = rooted
        cachedToolsList = discovered
        cachedToolsAtMs = System.currentTimeMillis()
        discovered
    }

    /**
     * Checks multiple `(packageName -> Pair(dataDirPath, markerFilePath))` entries in a SINGLE
     * batched root shell script instead of spawning N separate `find` shell jobs.
     */
    suspend fun detectChangedDataDirsBatch(
        entries: List<Triple<String, String, String>>,
        timeoutSec: Long = 25
    ): Set<String> = withContext(Dispatchers.IO) {
        if (entries.isEmpty()) return@withContext emptySet()
        val changed = LinkedHashSet<String>()
        // Chunk in groups of 64 to keep command-line length well below ARG_MAX
        for (chunk in entries.chunked(64)) {
            val args = ArrayList<String>(chunk.size * 3)
            for ((pkg, dataDir, markerPath) in chunk) {
                args.add(pkg)
                args.add(dataDir)
                args.add(markerPath)
            }
            val script = """
                while [ "$#" -ge 3 ]; do
                    pkg="$1"; dir="$2"; mrk="$3"; shift 3
                    if [ -d "${'$'}dir" ] && [ -f "${'$'}mrk" ]; then
                        hit=$(find "${'$'}dir" -mindepth 1 -maxdepth 3 \
                            -not -path '*/cache*' -not -path '*/code_cache*' \
                            -newer "${'$'}mrk" -print -quit 2>/dev/null)
                        if [ -n "${'$'}hit" ]; then printf '%s\n' "${'$'}pkg"; fi
                    fi
                done
            """.trimIndent()
            val res = execRootArgs(script, args, timeoutSec = timeoutSec)
            if (res.ok || res.stdout.isNotBlank()) {
                res.stdout.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { changed.add(it) }
            }
        }
        changed
    }

    fun buildRootSearchPath(): String =
        trustedRootBinDirs.joinToString(":")

    fun buildSearchPath(): String = buildRootSearchPath()

    fun isTrustedRootBinaryPath(path: String): Boolean {
        val clean = path.trim()
        if (!clean.startsWith("/") || clean.contains("..")) return false
        if (clean.startsWith("/data/local/tmp") || clean.startsWith("/data/data/") || clean.startsWith("/sdcard") || clean.startsWith("/storage")) {
            return false
        }
        return trustedRootBinDirs.any { dir ->
            clean == dir || clean.startsWith("$dir/")
        } || clean.startsWith("/data/adb/modules/")
    }

    suspend fun execRoot(command: String, timeoutSec: Long = 30): ShellResult = withContext(Dispatchers.IO) {
        if (!isAndroidRuntime) return@withContext ShellResult(-1, "", "Non-Android JVM test runtime")
        val boundedSec = timeoutSec.coerceIn(1L, 600L)
        val shell = obtainWarmLibsuShell()
        if (shell != null && shell.isRoot) {
            val future = shellJobExecutor.submit<ShellResult> {
                val out = mutableListOf<String>()
                val err = mutableListOf<String>()
                val res = shell.newJob().add(command).to(out, err).exec()
                ShellResult(res.code, out.joinToString("\n"), err.joinToString("\n"))
            }
            try {
                return@withContext future.get(boundedSec, TimeUnit.SECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                // Close the wedged root shell so subsequent invocations spawn a clean su process
                runCatching { shell.close() }
                future.cancel(true)
                return@withContext ShellResult(124, "", "Timed out after ${boundedSec}s")
            } catch (ie: InterruptedException) {
                future.cancel(true)
                Thread.currentThread().interrupt()
                throw kotlinx.coroutines.CancellationException("Root shell execution interrupted", ie)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                future.cancel(true)
                throw ce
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
            runCatching { proc.outputStream.close() }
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
