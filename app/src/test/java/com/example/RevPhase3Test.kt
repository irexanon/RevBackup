package com.example

import com.example.data.engine.RevSystemManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RevPhase3Test {

    @Test
    fun appOpsParserExtractsNonDefaultModes() {
        val raw = """
            Uid mode: COARSE_LOCATION: ignore
            READ_EXTERNAL_STORAGE: allow; time=+5m ago
            SYSTEM_ALERT_WINDOW: deny
            RUN_IN_BACKGROUND: ignore
        """.trimIndent()
        val pairs = RevSystemManager.parseAppOpsPairs(raw)
        assertEquals(3, pairs.size)
        assertEquals("READ_EXTERNAL_STORAGE" to "allow", pairs[0])
        assertEquals("SYSTEM_ALERT_WINDOW" to "deny", pairs[1])
        assertEquals("RUN_IN_BACKGROUND" to "ignore", pairs[2])
    }

    @Test
    fun ssaidXmlRoundtripExtractsAndPatchesSafely() {
        val xml = """
            <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
            <settings version="-1">
              <setting id="1" name="userkey" value="0011223344556677" package="android" defaultValue="0011223344556677" />
              <setting id="2" name="10245" value="deadbeef12345678" package="com.demo.app" defaultValue="deadbeef12345678" />
            </settings>
        """.trimIndent()

        assertEquals("deadbeef12345678", RevSystemManager.extractSsaidFromXml(xml, "com.demo.app"))
        assertNull(RevSystemManager.extractSsaidFromXml(xml, "com.missing.app"))

        val patched = RevSystemManager.patchSsaidInXml(xml, "com.demo.app", "cafe001122334455")!!
        assertEquals("cafe001122334455", RevSystemManager.extractSsaidFromXml(patched, "com.demo.app"))
        assertTrue(patched.contains("defaultValue=\"cafe001122334455\""))
        assertTrue(patched.contains("value=\"0011223344556677\""))
        assertNull(RevSystemManager.patchSsaidInXml(xml, "com.demo.app", "not-hex!"))
    }

    @Test
    fun netpolicyAndSystemSettingsFilteringWork() {
        val (blacklisted, whitelisted) = RevSystemManager.parseNetpolicyFlags(
            uid = 10250,
            blacklistRaw = "Restrict background blacklisted UIDs: 10112 10250 10301",
            whitelistRaw = "Restrict background whitelisted UIDs: 10001"
        )
        assertTrue(blacklisted)
        assertFalse(whitelisted)

        val rawSettings = mapOf(
            "screen_brightness" to "140",
            "android_id" to "should_not_copy",
            "boot_count" to "42",
            "adb_enabled" to "1",
            "notification_sound" to "content://settings/system/notification_sound"
        )
        val filtered = RevSystemManager.filterSafeSystemSettings(rawSettings)
        assertEquals(2, filtered.size)
        assertEquals("140", filtered["screen_brightness"])
        assertFalse(filtered.containsKey("android_id"))
        assertFalse(filtered.containsKey("boot_count"))
    }

    @Test
    fun rcloneIniBuilderAndSectionRemovalSanitizeInput() {
        val ini = RevSystemManager.buildRcloneIniSection(
            remoteSlug = "my_drive",
            backend = "drive",
            params = mapOf("scope" to "drive", "token" to "{\"access_token\":\"abc\"}\n[injected]")
        )
        assertTrue(ini.startsWith("[my_drive]"))
        assertTrue(ini.contains("type = drive"))
        assertFalse(ini.contains("\n[injected]"))

        val combined = "[other]\ntype = sftp\n\n$ini"
        val removed = RevSystemManager.removeRcloneIniSection(combined, "my_drive")
        assertTrue(removed.contains("[other]"))
        assertFalse(removed.contains("[my_drive]"))
    }
}
