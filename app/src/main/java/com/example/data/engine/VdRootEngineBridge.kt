package com.example.data.engine

import android.util.Base64
import com.example.data.model.EngineResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Typed bridge for every VD-Backup JSON API verb documented in docs/AI-AGENTS.md.
 * Executes `sh <MODDIR>/scripts/helper.sh <verb> <base64(arg)>` as root and returns
 * the parsed JSON envelope `{ok, code, message, ...}`.
 */
class VdRootEngineBridge(private val extractor: VdEngineExtractor) {

    @Volatile
    private var cachedModDir: String? = null

    suspend fun resolveModDir(): String {
        cachedModDir?.let { return it }
        return extractor.resolveRootModDir().also { cachedModDir = it }
    }

    fun invalidateModDirCache() {
        cachedModDir = null
    }

    suspend fun callJsonVerb(
        verb: String,
        args: JSONObject = JSONObject(),
        timeoutSec: Long = 45
    ): EngineResponse = callRawArgVerb(verb, args.toString(), timeoutSec)

    suspend fun callRawArgVerb(
        verb: String,
        rawArg: String,
        timeoutSec: Long = 45
    ): EngineResponse = withContext(Dispatchers.IO) {
        val modDir = resolveModDir()
        val safeVerb = verb.replace(Regex("[^a-zA-Z0-9_-]"), "")
        val b64Arg = Base64.encodeToString(rawArg.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val searchPath = RootShell.buildSearchPath()
        val cmd = buildString {
            append("export MODDIR=\"$modDir\"; ")
            append("export PATH=\"$searchPath:\$PATH\"; ")
            append("sh \"$modDir/scripts/helper.sh\" \"$safeVerb\" \"$b64Arg\"")
        }

        val res = RootShell.execRoot(cmd, timeoutSec = timeoutSec)
        val stdout = res.stdout.trim()
        val jsonLine = extractLastJsonObject(stdout)
        if (jsonLine != null) {
            runCatching {
                val obj = JSONObject(jsonLine)
                val ok = obj.optBoolean("ok", false)
                EngineResponse(
                    ok = ok,
                    json = jsonLine,
                    code = obj.optString("code", if (ok) "ERR_NONE" else "ERR_ENGINE"),
                    message = obj.optString("message", res.stderr.trim())
                )
            }.getOrElse { parseErr ->
                EngineResponse(
                    ok = false,
                    code = "ERR_PARSE",
                    message = parseErr.message ?: "Failed to parse engine JSON"
                )
            }
        } else {
            val detail = res.stderr.trim().ifEmpty { stdout.take(300) }.ifEmpty { "Empty root response (exit ${res.exitCode})" }
            EngineResponse(
                ok = false,
                code = if (res.exitCode == -1) "ERR_TIMEOUT" else "ERR_ENGINE",
                message = detail
            )
        }
    }

    private fun extractLastJsonObject(output: String): String? {
        if (output.isEmpty()) return null
        if (output.startsWith("{") && output.endsWith("}")) return output
        val lines = output.lines().map { it.trim() }.filter { it.startsWith("{") && it.endsWith("}") }
        return lines.lastOrNull()
    }
}
