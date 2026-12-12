package com.revbackup.core.archive

import com.revbackup.core.security.RevSecurityGuards
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Incremental BaseBackup + Delta IncrementalBackup chain engine for local folders.
 * Zero Android framework dependency — emits standard `manifest.json` and `file_index.json`
 * compatible with [com.revbackup.core.engine.RevVaultBrowserEngine].
 */
object RevFolderIncrementalEngine {
    private const val INDEX_FILE = "file_index.json"
    private const val MANIFEST_FILE = "manifest.json"

    data class TrackedFile(
        val relPath: String,
        val size: Long,
        val mtimeSec: Long,
        val sha256: String
    )

    data class IncrementalCreateResult(
        val outDir: File,
        val isDelta: Boolean,
        val baseRef: String,
        val changedFiles: Int,
        val unchangedSkipped: Int,
        val deletedPaths: List<String>,
        val archiveFile: File?
    )

    private data class IncManifest(
        val sourcePath: String = "",
        val createdAt: String = "",
        val createdAtMs: Long = 0L,
        val engine: String = "",
        val kind: String = "",
        val baseRef: String = "",
        val parentRef: String = "",
        val archiveFile: String = "",
        val deletedPaths: List<String> = emptyList()
    )

    fun createIncrementalBackup(
        sourceDir: File,
        pathBackupsRoot: File,
        slug: String,
        passphrase: String = "",
        includeHidden: Boolean = true,
        excludeCache: Boolean = true,
        includeGlobs: List<String> = emptyList(),
        excludeGlobs: List<String> = emptyList(),
        forceBase: Boolean = false,
        onProgress: (percent: Int, currentItem: String) -> Unit = { _, _ -> }
    ): IncrementalCreateResult {
        require(sourceDir.exists() && sourceDir.isDirectory) {
            "ERR_NOT_FOUND: Folder not found: ${sourceDir.absolutePath}"
        }
        val latest = if (forceBase) null else findLatestForSource(pathBackupsRoot, sourceDir.absolutePath)
        val prevIndex = latest?.let { readIndex(File(it, INDEX_FILE)) } ?: emptyMap()
        val prevBaseRef = latest?.let { dir ->
            val mf = readManifest(File(dir, MANIFEST_FILE))
            mf?.baseRef?.ifBlank { dir.absolutePath } ?: dir.absolutePath
        } ?: ""

        val currentFiles = mutableMapOf<String, TrackedFile>()
        val changedRelPaths = mutableSetOf<String>()

        fun walk(dir: File, relBase: String) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                if (!includeHidden && child.name.startsWith(".")) continue
                if (excludeCache && relBase.isEmpty() && child.name in setOf("cache", "code_cache", "no_backup")) continue
                val relPath = if (relBase.isEmpty()) child.name else "$relBase/${child.name}"
                if (excludeGlobs.any { RevSecurityGuards.matchesGlob(relPath, it) }) continue
                val st = RevPosixFs.stat(child)
                if (st.isSpecial || st.isSymlink) continue
                if (st.isDir) {
                    walk(child, relPath)
                } else {
                    if (includeGlobs.isNotEmpty() && includeGlobs.none { RevSecurityGuards.matchesGlob(relPath, it) }) continue
                    val prev = prevIndex[relPath]
                    val sha = if (prev != null && prev.size == st.size && prev.mtimeSec == st.mtimeSec) {
                        prev.sha256
                    } else {
                        RevSecurityGuards.computeSha256(child)
                    }
                    currentFiles[relPath] = TrackedFile(relPath, st.size, st.mtimeSec, sha)
                    if (prev == null || prev.sha256 != sha) {
                        changedRelPaths.add(relPath)
                    }
                }
            }
        }
        walk(sourceDir, "")

        val deletedPaths = prevIndex.keys.filter { it !in currentFiles }.sorted()
        val isDelta = prevIndex.isNotEmpty() && prevBaseRef.isNotBlank() && File(prevBaseRef).exists()

        val nowMs = System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(nowMs))
        var candidate = File(pathBackupsRoot, "${slug}_$stamp")
        var suffix = 1
        while (candidate.exists()) {
            candidate = File(pathBackupsRoot, "${slug}_${stamp}_$suffix")
            suffix++
        }
        val outDir = candidate.apply { mkdirs() }
        val baseRef = if (isDelta) prevBaseRef else outDir.absolutePath

        var archiveFile: File? = null
        if (!isDelta || changedRelPaths.isNotEmpty()) {
            val encrypted = passphrase.isNotBlank()
            val arcName = if (encrypted) "path.tar.zst.rvb2" else "path.tar.zst"
            val targetArc = File(outDir, arcName)
            val globs = if (isDelta) changedRelPaths.toList() else includeGlobs
            RevArchiveEngine.packTreesToArchive(
                sources = listOf(
                    RevArchiveEngine.TreeSource(
                        rootDir = sourceDir,
                        archivePrefix = "",
                        excludeCache = excludeCache,
                        includeGlobs = globs,
                        excludeGlobs = excludeGlobs
                    )
                ),
                outArchiveFile = targetArc,
                passphrase = passphrase,
                onProgress = { pct, item, _, _ -> onProgress(pct, item) }
            )
            archiveFile = targetArc
        }

        writeIndex(File(outDir, INDEX_FILE), currentFiles.values.sortedBy { it.relPath })
        val createdAtIso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(nowMs))
        val deletedJson = deletedPaths.joinToString(",") { jsonStr(it) }
        val manifestJson = buildString {
            append("{\n")
            append("  \"source_path\": ").append(jsonStr(sourceDir.absolutePath)).append(",\n")
            append("  \"created_at\": ").append(jsonStr(createdAtIso)).append(",\n")
            append("  \"created_at_ms\": ").append(nowMs).append(",\n")
            append("  \"engine\": \"revcore-incremental\",\n")
            append("  \"kind\": ").append(jsonStr(if (isDelta) "IncrementalBackup" else "BaseBackup")).append(",\n")
            append("  \"base_ref\": ").append(jsonStr(baseRef)).append(",\n")
            append("  \"parent_ref\": ").append(jsonStr(latest?.absolutePath.orEmpty())).append(",\n")
            append("  \"encrypted\": ").append(passphrase.isNotBlank()).append(",\n")
            append("  \"compression\": \"zstd\",\n")
            append("  \"archive_file\": ").append(jsonStr(archiveFile?.name.orEmpty())).append(",\n")
            append("  \"size_bytes\": ").append(archiveFile?.length() ?: 0L).append(",\n")
            append("  \"changed_count\": ").append(changedRelPaths.size).append(",\n")
            append("  \"unchanged_skipped\": ").append((currentFiles.size - changedRelPaths.size).coerceAtLeast(0)).append(",\n")
            append("  \"deleted_paths\": [").append(deletedJson).append("]\n")
            append("}\n")
        }
        File(outDir, MANIFEST_FILE).writeText(manifestJson)

        onProgress(100, outDir.name)
        return IncrementalCreateResult(
            outDir = outDir,
            isDelta = isDelta,
            baseRef = baseRef,
            changedFiles = changedRelPaths.size,
            unchangedSkipped = (currentFiles.size - changedRelPaths.size).coerceAtLeast(0),
            deletedPaths = deletedPaths,
            archiveFile = archiveFile
        )
    }

    /**
     * Replays BaseBackup -> ... -> target IncrementalBackup in chronological order,
     * applying deltas and removing files recorded in `deleted_paths`.
     */
    fun restoreIncrementalChain(
        ref: String,
        targetDir: File,
        passphrase: String = "",
        onProgress: (percent: Int, currentItem: String) -> Unit = { _, _ -> }
    ): Int {
        val chain = resolveChain(File(ref))
        require(chain.isNotEmpty()) { "ERR_NOT_FOUND: Incremental backup chain empty or invalid for $ref" }
        targetDir.mkdirs()
        var totalEntries = 0
        chain.forEachIndexed { idx, stepDir ->
            val mf = readManifest(File(stepDir, MANIFEST_FILE)) ?: return@forEachIndexed
            if (mf.archiveFile.isNotBlank()) {
                val arcFile = File(stepDir, mf.archiveFile)
                if (arcFile.exists()) {
                    val stats = RevArchiveEngine.unpackArchiveToTargets(
                        archiveFile = arcFile,
                        targets = listOf(
                            RevArchiveEngine.RestoreTarget(
                                archivePrefix = "",
                                targetDir = targetDir,
                                restoreSelinux = false,
                                requireExplicitOwnership = false
                            )
                        ),
                        passphrase = passphrase,
                        cleanRestore = false,
                        onProgress = { pct, item, _, _ ->
                            val overall = ((idx * 100) + pct) / chain.size.coerceAtLeast(1)
                            onProgress(overall, item)
                        }
                    )
                    totalEntries += stats.entriesProcessed
                }
            }
            mf.deletedPaths.forEach { rel ->
                if (rel.isNotBlank()) {
                    runCatching {
                        val dead = RevSecurityGuards.requirePathUnderTarget(targetDir, rel)
                        if (dead.exists()) RevPosixFs.deleteRecursivelyNoFollow(dead)
                    }
                }
            }
        }
        onProgress(100, targetDir.name)
        return totalEntries
    }

    fun resolveChain(leafDir: File): List<File> {
        val chain = mutableListOf<File>()
        val seen = mutableSetOf<String>()
        var cursor: File? = leafDir
        while (cursor != null && cursor.exists()) {
            val canonical = cursor.absolutePath
            if (!seen.add(canonical)) break
            val mf = readManifest(File(cursor, MANIFEST_FILE)) ?: break
            chain.add(cursor)
            if (mf.kind == "BaseBackup") break
            cursor = if (mf.parentRef.isNotBlank()) File(mf.parentRef) else null
        }
        return chain.reversed()
    }

    private fun findLatestForSource(pathBackupsRoot: File, sourcePath: String): File? {
        val normSrc = runCatching { File(sourcePath).canonicalPath }.getOrDefault(sourcePath)
        return pathBackupsRoot.listFiles()
            ?.filter { it.isDirectory && File(it, MANIFEST_FILE).exists() && File(it, INDEX_FILE).exists() }
            ?.mapNotNull { dir ->
                val mf = readManifest(File(dir, MANIFEST_FILE)) ?: return@mapNotNull null
                if (mf.engine != "revcore-incremental") return@mapNotNull null
                val src = runCatching { File(mf.sourcePath).canonicalPath }.getOrDefault(mf.sourcePath)
                if (src != normSrc) return@mapNotNull null
                Triple(dir, mf.createdAtMs, "${mf.createdAt}|${dir.name}")
            }
            ?.maxWithOrNull(compareBy<Triple<File, Long, String>> { it.second }.thenBy { it.third })
            ?.first
    }

    private fun readManifest(file: File): IncManifest? {
        if (!file.exists()) return null
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        return IncManifest(
            sourcePath = extractJsonString(text, "source_path"),
            createdAt = extractJsonString(text, "created_at"),
            createdAtMs = extractJsonLong(text, "created_at_ms"),
            engine = extractJsonString(text, "engine"),
            kind = extractJsonString(text, "kind"),
            baseRef = extractJsonString(text, "base_ref"),
            parentRef = extractJsonString(text, "parent_ref"),
            archiveFile = extractJsonString(text, "archive_file"),
            deletedPaths = extractJsonStringArray(text, "deleted_paths")
        )
    }

    private fun readIndex(file: File): Map<String, TrackedFile> {
        if (!file.exists()) return emptyMap()
        val text = runCatching { file.readText() }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, TrackedFile>()
        val objRegex = Regex("""\{[^{}]*\}""")
        for (m in objRegex.findAll(text)) {
            val block = m.value
            val p = extractJsonString(block, "path")
            if (p.isNotBlank()) {
                out[p] = TrackedFile(
                    relPath = p,
                    size = extractJsonLong(block, "size"),
                    mtimeSec = extractJsonLong(block, "mtime"),
                    sha256 = extractJsonString(block, "sha256")
                )
            }
        }
        return out
    }

    private fun writeIndex(file: File, items: List<TrackedFile>) {
        val body = items.joinToString(",\n") { t ->
            """  {"path":${jsonStr(t.relPath)},"size":${t.size},"mtime":${t.mtimeSec},"sha256":${jsonStr(t.sha256)}}"""
        }
        file.writeText("[\n$body\n]\n")
    }

    private fun jsonStr(s: String): String = buildString(s.length + 2) {
        append('"')
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        append('"')
    }

    private fun unescapeJson(raw: String): String = buildString(raw.length) {
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (val n = raw[i + 1]) {
                    '\\' -> append('\\')
                    '"' -> append('"')
                    'n' -> append('\n')
                    'r' -> append('\r')
                    't' -> append('\t')
                    '/' -> append('/')
                    else -> append(n)
                }
                i += 2
            } else {
                append(c)
                i++
            }
        }
    }

    private fun extractJsonString(json: String, key: String): String {
        val rx = Regex(""""${Regex.escape(key)}"\s*:\s*"((?:[^"\\]|\\.)*)"""")
        val m = rx.find(json) ?: return ""
        return unescapeJson(m.groupValues[1])
    }

    private fun extractJsonLong(json: String, key: String): Long {
        val rx = Regex(""""${Regex.escape(key)}"\s*:\s*(-?\d+)""")
        return rx.find(json)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
    }

    private fun extractJsonStringArray(json: String, key: String): List<String> {
        val rx = Regex(""""${Regex.escape(key)}"\s*:\s*\[(.*?)\]""", RegexOption.DOT_MATCHES_ALL)
        val inner = rx.find(json)?.groupValues?.get(1) ?: return emptyList()
        val strRx = Regex(""""((?:[^"\\]|\\.)*)"""")
        return strRx.findAll(inner).map { unescapeJson(it.groupValues[1]) }.toList()
    }
}
