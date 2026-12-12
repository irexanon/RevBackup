package com.revbackup.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.index.RevIndexDatabase
import com.revbackup.core.index.RevIndexRepository
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupRecord
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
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
class RevRoomIndexTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var db: RevIndexDatabase
    private lateinit var repo: RevIndexRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = RevIndexDatabase.createInMemory(context)
        repo = RevIndexRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun repositorySyncsAppsSnapshotsAndPrunesNotices() = runBlocking {
        val apps = listOf(
            AppEntry(
                packageName = "org.example.alpha",
                label = "Alpha",
                versionName = "1.2.3",
                versionCode = 123L,
                isSystem = false,
                isSplitApk = true,
                splitCount = 2,
                apkSizeBytes = 2048L,
                userId = 0,
                splitSourceDirs = listOf("/data/app/split1.apk", "/data/app/split2.apk")
            )
        )
        repo.syncApps(0, apps)
        val cachedApps = repo.cachedAppsFlow.first()
        assertEquals(1, cachedApps.size)
        assertEquals("org.example.alpha", cachedApps[0].packageName)
        assertEquals(2, cachedApps[0].splitSourceDirs.size)

        val snap = BackupRecord(
            ref = "/sdcard/RevBackup/org.example.alpha/20261212_120000_123",
            packageName = "org.example.alpha",
            label = "Alpha",
            versionName = "1.2.3",
            versionCode = 123L,
            createdAt = "2026-12-12T12:00:00Z",
            sizeBytes = 4096L,
            encrypted = true,
            locked = true,
            pinned = true,
            items = listOf("apk", "data")
        )
        repo.upsertSnapshot(snap)
        val cachedSnaps = repo.snapshotsFlow.first()
        assertEquals(1, cachedSnaps.size)
        assertTrue(cachedSnaps[0].locked)
        assertTrue(cachedSnaps[0].pinned)
        assertEquals(listOf("apk", "data"), cachedSnaps[0].items)

        repo.deleteSnapshotByRef(snap.ref)
        assertTrue(repo.getCachedSnapshots().isEmpty())

        repeat(60) { i ->
            repo.recordScheduleNotice(
                scheduleId = "sched-1",
                title = "Nightly #$i",
                status = if (i % 2 == 0) "ok" else "blocked",
                blockReason = if (i % 2 == 0) "" else "BlockedLowBattery",
                detail = "Run $i"
            )
        }
        val notices = repo.noticesFlow.first()
        assertEquals(50, notices.size)
    }

    @Test
    fun vaultStoreCreatesNoMediaInBackupRoots() {
        val stateDir = tempFolder.newFolder("state")
        val defaultRoot = tempFolder.newFolder("survivable_root")
        val store = RevVaultStore(
            EngineEnvironment(
                appContext = context,
                stateDir = stateDir,
                defaultBackupRoot = defaultRoot
            )
        )
        val activeRoot = store.backupsRoot
        assertEquals(defaultRoot.canonicalPath, activeRoot.canonicalPath)
        assertTrue(File(activeRoot, ".nomedia").exists())
        assertTrue(File(store.pathBackupsRoot, ".nomedia").exists())
        assertTrue(store.allBackupRoots().any { it.canonicalPath == activeRoot.canonicalPath })
    }
}
