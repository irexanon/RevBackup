package com.revbackup.core.system

import com.revbackup.core.security.RevSecurityGuards
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Structural XML slicer & atomic merger for Android's `/data/system/notification_policy.xml`.
 *
 * Improvements over raw regex splicing:
 * - Inserts newly added `<package>` blocks inside `<ranking>...</ranking>` when present (required
 *   by Android's `RankingHelper.readXml`), falling back to `</notification-policy>`.
 * - Rewrites `uid="..."` on the `<package>` tag to match the newly installed target UID so
 *   `NotificationManagerService` does not discard restored channels after UID changes across ROMs.
 * - Validates structural XML well-formedness (with XXE completely disabled) before allowing writes
 *   to `/data/system/notification_policy.xml`.
 */
object NotificationPolicySlicer {
    const val MAX_PACKAGE_BLOCK_CHARS = 512 * 1024

    fun extractPackageBlock(fullXml: String, packageName: String): String? {
        if (fullXml.isBlank() || !RevSecurityGuards.isValidPackageName(packageName)) return null
        val esc = Regex.escape(packageName)
        val fullTag = Regex("""<package\b[^>]*\bname="$esc"[^>]*>.*?</package>""", setOf(RegexOption.DOT_MATCHES_ALL))
        fullTag.find(fullXml)?.value?.let { return it }
        val selfTag = Regex("""<package\b[^>]*\bname="$esc"[^>]*/>""")
        return selfTag.find(fullXml)?.value
    }

    fun rewritePackageUid(packageBlockXml: String, targetUid: Int): String {
        if (targetUid <= 0 || packageBlockXml.isBlank()) return packageBlockXml
        val openTagMatch = Regex("""^(\s*<package\b[^>]*?)(\buid="\d+")([^>]*/?>)""").find(packageBlockXml)
        return if (openTagMatch != null) {
            val prefix = openTagMatch.groupValues[1]
            val suffix = openTagMatch.groupValues[3]
            packageBlockXml.replaceRange(openTagMatch.range, "${prefix}uid=\"$targetUid\"$suffix")
        } else {
            packageBlockXml
        }
    }

    fun isWellFormedPackageBlock(packageBlockXml: String, expectedPackage: String): Boolean {
        val trimmed = packageBlockXml.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_PACKAGE_BLOCK_CHARS || trimmed.indexOf('\u0000') >= 0) {
            return false
        }
        if (!trimmed.startsWith("<package")) return false
        return runCatching {
            val dbf = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                isValidating = false
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            }
            val doc = dbf.newDocumentBuilder().parse(InputSource(StringReader(trimmed)))
            val root = doc.documentElement
            root != null &&
                root.tagName == "package" &&
                root.getAttribute("name") == expectedPackage
        }.getOrDefault(false)
    }

    fun isWellFormedPolicyDocument(fullXml: String): Boolean {
        val trimmed = fullXml.trim()
        if (trimmed.isEmpty() || !trimmed.contains("<notification-policy")) return false
        return runCatching {
            val dbf = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = false
                isValidating = false
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            }
            val doc = dbf.newDocumentBuilder().parse(InputSource(StringReader(trimmed)))
            doc.documentElement?.tagName == "notification-policy"
        }.getOrDefault(false)
    }

    fun mergePackageBlock(
        fullXml: String,
        packageName: String,
        packageBlockXml: String,
        targetUid: Int = -1
    ): String? {
        if (fullXml.isBlank() || packageBlockXml.isBlank() || !RevSecurityGuards.isValidPackageName(packageName)) {
            return null
        }
        val normalizedBlock = rewritePackageUid(packageBlockXml.trim(), targetUid)
        if (!isWellFormedPackageBlock(normalizedBlock, packageName)) {
            return null
        }

        val esc = Regex.escape(packageName)
        val fullTag = Regex("""<package\b[^>]*\bname="$esc"[^>]*>.*?</package>""", setOf(RegexOption.DOT_MATCHES_ALL))
        val mergedCandidate = fullTag.find(fullXml)?.let { m ->
            fullXml.replaceRange(m.range, normalizedBlock)
        } ?: run {
            val selfTag = Regex("""<package\b[^>]*\bname="$esc"[^>]*/>""")
            selfTag.find(fullXml)?.let { m ->
                fullXml.replaceRange(m.range, normalizedBlock)
            }
        } ?: run {
            val rankingCloseIdx = fullXml.lastIndexOf("</ranking>")
            val insertIdx = if (rankingCloseIdx > 0) rankingCloseIdx else fullXml.lastIndexOf("</notification-policy>")
            if (insertIdx <= 0) return null
            buildString(fullXml.length + normalizedBlock.length + 16) {
                append(fullXml, 0, insertIdx)
                append("    ").append(normalizedBlock).append('\n')
                append(fullXml, insertIdx, fullXml.length)
            }
        }

        return mergedCandidate.takeIf { isWellFormedPolicyDocument(it) }
    }

    /**
     * Ported from Swift Backup's `NotificationPolicyProxy.soundForBackup`:
     * strips app-private `content://` channel sound URIs (keeping only `media` and `settings`
     * authorities) so restored notification channels never reference unreadable or cross-ROM
     * content URIs.
     */
    fun sanitizeNotificationSounds(xml: String): String {
        if (xml.isBlank() || !xml.contains("sound=\"content://")) return xml
        val soundAttrRegex = Regex("""\bsound="(content://([^/"\s]+)[^"]*)"""")
        return soundAttrRegex.replace(xml) { m ->
            val authority = m.groupValues[2]
            if (authority == "media" || authority == "settings") {
                m.value
            } else {
                """sound="content://settings/system/notification_sound""""
            }
        }
    }

    /**
     * Wraps a single `<package ...>...</package>` slice into a full `<notification-policy version="1">`
     * payload ready for live `INotificationManager.applyRestore(xmlBytes, userId)`.
     * Also accepts an already-wrapped `<notification-policy>` document.
     */
    fun wrapAsNotificationPolicyPayload(
        packageBlockXml: String,
        packageName: String,
        targetUid: Int = -1
    ): String? {
        val trimmed = packageBlockXml.trim()
        if (trimmed.isEmpty() || !RevSecurityGuards.isValidPackageName(packageName)) return null
        val sanitized = sanitizeNotificationSounds(trimmed)
        if (sanitized.contains("<notification-policy")) {
            val extracted = extractPackageBlock(sanitized, packageName) ?: return null
            val normalized = rewritePackageUid(extracted, targetUid)
            if (!isWellFormedPackageBlock(normalized, packageName)) return null
            return """<?xml version="1.0" encoding="utf-8"?><notification-policy version="1"><ranking>$normalized</ranking></notification-policy>"""
        }
        val normalized = rewritePackageUid(sanitized, targetUid)
        if (!isWellFormedPackageBlock(normalized, packageName)) return null
        return """<?xml version="1.0" encoding="utf-8"?><notification-policy version="1"><ranking>$normalized</ranking></notification-policy>"""
    }
}
