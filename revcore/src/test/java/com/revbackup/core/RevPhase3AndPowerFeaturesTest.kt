package com.revbackup.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.daemon.RevDaemonSystemOps
import com.revbackup.core.engine.RevAppBackupEngine
import com.revbackup.core.engine.RevVaultBrowserEngine
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.model.BackupConfigProfile
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RevPhase3AndPowerFeaturesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun lockedSnapshotBlocksDeleteAndSurvivesPrune() = runBlocking {
        val stateDir = tempFolder.newFolder("state")
        val backupsRoot = tempFolder.newFolder("backups")
        val store = RevVaultStore(
            EngineEnvironment(
                appContext = context,
                stateDir = stateDir,
                defaultBackupRoot = backupsRoot
            )
        )
        val browser = RevVaultBrowserEngine(store)
        val engine = RevAppBackupEngine(store, browser)

        fun createFakeSnap(ts: String, createdAtIso: String): File {
            val dir = File(store.backupsRoot, "com.demo.app/$ts").apply { mkdirs() }
            File(dir, "manifest.json").writeText(
                JSONObject()
                    .put("package_name", "com.demo.app")
                    .put("label", "Demo")
                    .put("version_name", "1.0")
                    .put("version_code", 1L)
                    .put("created_at", createdAtIso)
                    .put("size_bytes", 128L)
                    .put("items", JSONArray(listOf("apk")))
                    .toString()
            )
            return dir
        }

        val snap1 = createFakeSnap("20260501_010000", "2026-05-01T01:00:00Z")
        val snap2 = createFakeSnap("20260502_010000", "2026-05-02T01:00:00Z")
        val snap3 = createFakeSnap("20260503_010000", "2026-05-03T01:00:00Z")

        assertTrue(browser.setBackupLocked(snap1.absolutePath, true))
        assertTrue(File(snap1, ".protectedBackup").exists())
        assertTrue(browser.listLocalBackups().first { it.ref == snap1.absolutePath }.locked)

        assertFalse(engine.deleteBackup(snap1.absolutePath))
        assertTrue(snap1.exists())

        val pruned = engine.prunePackageBackups("com.demo.app", keep = 1)
        assertEquals(1, pruned)
        assertTrue(snap1.exists())
        assertFalse(snap2.exists())
        assertTrue(snap3.exists())

        assertTrue(browser.setBackupLocked(snap1.absolutePath, false))
        assertTrue(engine.deleteBackup(snap1.absolutePath))
        assertFalse(snap1.exists())
    }

    @Test
    fun backupConfigProfileRoundTripsThroughVaultStore() = runBlocking {
        val stateDir = tempFolder.newFolder("prof_state")
        val backupsRoot = tempFolder.newFolder("prof_backups")
        val store = RevVaultStore(
            EngineEnvironment(appContext = context, stateDir = stateDir, defaultBackupRoot = backupsRoot)
        )
        val profile = BackupConfigProfile(
            id = "p-gaming",
            name = "Gaming Full",
            mode = "snapshot",
            items = listOf("apk", "data", "obb", "media"),
            encryptData = true,
            includeGlobs = listOf("saves/**"),
            excludeGlobs = listOf("cache/**"),
            maxSizeMb = 500
        )
        store.writeConfig(store.readConfig().copy(backupProfiles = listOf(profile)))
        val reloaded = store.readConfig()
        assertEquals(1, reloaded.backupProfiles.size)
        assertEquals(profile, reloaded.backupProfiles.first())
    }

    @Test
    fun daemonAdbSubtreeRejectsNonAdbPaths() {
        val outFile = File(tempFolder.root, "out.tar.zst")
        val resBackup = RevDaemonSystemOps.backupAdbSubtree("/data/system", outFile.absolutePath, "", null)
        assertFalse(resBackup.optBoolean("ok", true))
        assertEquals("ERR_PATH_REJECTED", resBackup.optString("code"))

        val resRestore = RevDaemonSystemOps.restoreAdbSubtree(outFile.absolutePath, "/data/system/foo", "", null)
        assertFalse(resRestore.optBoolean("ok", true))
        assertEquals("ERR_PATH_REJECTED", resRestore.optString("code"))
    }
}
