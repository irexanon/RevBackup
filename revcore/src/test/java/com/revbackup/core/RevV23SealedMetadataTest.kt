package com.revbackup.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.api.SchedulePlannerMath
import com.revbackup.core.crypto.RevSealedMetadata
import com.revbackup.core.engine.RevVaultBrowserEngine
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.model.ScheduleJob
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RevV23SealedMetadataTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun sealedMetadata_scrubsSensitiveFieldsAndUnsealsWithPassphrase() {
        val dir = tempFolder.newFolder("sealed_snap")
        val full = JSONObject().apply {
            put("package", "com.secret.messenger")
            put("label", "Secret Messenger")
            put("versionName", "3.1.0")
            put("versionCode", 310L)
            put("created_at", "2026-12-12T10:00:00Z")
            put("encrypted", true)
            put("archive_file", "apk.zip.rvb2")
            put("granted_permissions", JSONArray(listOf("android.permission.CAMERA", "android.permission.RECORD_AUDIO")))
            put("ssaid", "deadbeefcafebabe")
            put("accessibility_services", JSONArray(listOf("com.secret.messenger/.AccService")))
            put("notification_listeners", JSONArray(listOf("com.secret.messenger/.NotifListener")))
            put("notification_policy_xml", "<package name=\"com.secret.messenger\"/>")
            put("shared_libs", JSONArray(listOf("/system/framework/org.apache.http.legacy.jar")))
            put("items_meta", JSONArray().put(JSONObject().put("type", "data").put("archive", "data.tar.lz4.rvb2").put("size", 1024L)))
        }

        val pass = "SuperSecretVaultPass#99"
        val pub = RevSealedMetadata.sealManifest(dir, full, pass)

        assertTrue(File(dir, RevSealedMetadata.SEALED_META_FILE).exists())
        assertTrue(pub.optBoolean("metadata_sealed", false))
        assertEquals("com.secret.messenger", pub.optString("package"))
        assertFalse("label must be scrubbed", pub.has("label"))
        assertFalse("permissions must be scrubbed", pub.has("granted_permissions"))
        assertFalse("ssaid must be scrubbed", pub.has("ssaid"))
        assertFalse("items_meta must be scrubbed", pub.has("items_meta"))
        assertFalse("notification_policy_xml must be scrubbed", pub.has("notification_policy_xml"))

        // Without password -> locked, no secret fields leaked
        val (lockedJson, unlockedNoPass) = RevSealedMetadata.unsealManifest(dir, pub, "", strict = false)
        assertFalse(unlockedNoPass)
        assertFalse(lockedJson.has("ssaid"))

        // Wrong password -> locked (non-strict) / throws (strict)
        val (_, unlockedWrong) = RevSealedMetadata.unsealManifest(dir, pub, "WrongPass", strict = false)
        assertFalse(unlockedWrong)
        try {
            RevSealedMetadata.unsealManifest(dir, pub, "WrongPass", strict = true)
            fail("Expected SecurityException for wrong password in strict mode")
        } catch (_: javax.crypto.AEADBadTagException) {
            // expected
        }

        // Correct password -> full metadata restored
        val (unsealed, unlockedOk) = RevSealedMetadata.unsealManifest(dir, pub, pass, strict = true)
        assertTrue(unlockedOk)
        assertEquals("Secret Messenger", unsealed.optString("label"))
        assertEquals("deadbeefcafebabe", unsealed.optString("ssaid"))
        assertEquals(2, unsealed.optJSONArray("granted_permissions")?.length())
        assertEquals(1, unsealed.optJSONArray("items_meta")?.length())
    }

    @Test
    fun browserEngine_getLocalBackupDetailInfo_reportsLockedUntilPassphraseProvided() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val root = tempFolder.newFolder("vault_root")
        val env = EngineEnvironment(
            appContext = ctx,
            defaultBackupRoot = root
        )
        val store = RevVaultStore(env)
        val browser = RevVaultBrowserEngine(store)

        val snapDir = File(root, "com.example.sealed/20261212_100000").apply { mkdirs() }
        val pass = "DetailUnlockPass!77"
        val raw = JSONObject().apply {
            put("package", "com.example.sealed")
            put("label", "Sealed Vault App")
            put("versionName", "1.4.2")
            put("versionCode", 142L)
            put("created_at", "2026-12-12T10:00:00Z")
            put("encrypted", true)
            put("archive_file", "apk.zip.rvb2")
            put("granted_permissions", JSONArray(listOf("android.permission.POST_NOTIFICATIONS")))
            put("accessibility_services", JSONArray(listOf("com.example.sealed/.Svc")))
            put("notification_listeners", JSONArray(listOf("com.example.sealed/.Nl")))
            put("notification_policy_xml", "<pkg/>")
            put("shared_libs", JSONArray(listOf("libtest.so")))
            put("items_meta", JSONArray().put(JSONObject().put("type", "data").put("archive", "data.tar.zst.rvb2").put("size", 2048L)))
        }
        val publicManifest = RevSealedMetadata.sealManifest(snapDir, raw, pass)
        File(snapDir, "manifest.json").writeText(publicManifest.toString(2))

        val lockedDetail = browser.getLocalBackupDetailInfo(snapDir.absolutePath, "")
        assertNotNull(lockedDetail)
        assertFalse(lockedDetail!!.unlocked)
        assertEquals(0, lockedDetail.grantedPermsCount)
        assertFalse(lockedDetail.hasAccessibilityService)

        val unlockedDetail = browser.getLocalBackupDetailInfo(snapDir.absolutePath, pass)
        assertNotNull(unlockedDetail)
        assertTrue(unlockedDetail!!.unlocked)
        assertEquals("Sealed Vault App", unlockedDetail.label)
        assertEquals(1, unlockedDetail.grantedPermsCount)
        assertTrue(unlockedDetail.hasAccessibilityService)
        assertTrue(unlockedDetail.hasNotificationListener)
        assertTrue(unlockedDetail.hasNotificationPolicyXml)
        assertEquals(listOf("libtest.so"), unlockedDetail.sharedLibs)
    }

    @Test
    fun schedulePlannerMath_computesNextTriggerForRestoreAction() {
        val restoreJob = ScheduleJob(
            id = "sched-restore-1",
            name = "Nightly Test Restore",
            action = "restore",
            enabled = true,
            cron = "daily",
            atTime = "03:30"
        )
        val now = 1_765_500_000_000L
        val next = SchedulePlannerMath.nextTriggerTimeMillis(restoreJob, now)
        assertNotNull(next)
        assertTrue(next!! > now)
    }
}
