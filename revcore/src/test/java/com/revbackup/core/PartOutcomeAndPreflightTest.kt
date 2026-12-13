package com.revbackup.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.engine.FriendlyErrorTranslator
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.model.OperationRunStatus
import com.revbackup.core.model.PartOutcomeStatus
import com.revbackup.core.store.BackupKind
import com.revbackup.core.store.PartStatus
import com.revbackup.core.store.UnifiedBackupPart
import com.revbackup.core.store.UnifiedManifest
import com.revbackup.core.store.UnifiedManifestCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PartOutcomeAndPreflightTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun unifiedManifestRoundTripsTimingSpansAndPartialOutcomes() {
        val manifest = UnifiedManifest(
            backupId = "bk-test-1",
            ref = "/tmp/vault/apps/com.example/bk-test-1",
            kind = BackupKind.APP,
            scopeId = "com.example",
            title = "Example App",
            createdAt = "2026-12-13T00:00:00Z",
            createdAtMs = 1797120000000L,
            mode = "full",
            compression = "zstd",
            encrypted = false,
            sizeBytes = 4096L,
            parts = listOf(
                UnifiedBackupPart(
                    partId = "apk",
                    archiveFile = "apk.tar.zst",
                    sizeBytes = 3072L,
                    status = PartStatus.SUCCESS,
                    durationMs = 120L
                ),
                UnifiedBackupPart(
                    partId = "ssaid",
                    sizeBytes = 0L,
                    status = PartStatus.FAILED,
                    errorCode = "ERR_SSAID",
                    errorMessage = "SSAID unavailable",
                    durationMs = 15L
                ),
                UnifiedBackupPart(
                    partId = "obb",
                    sizeBytes = 0L,
                    status = PartStatus.SKIPPED,
                    errorMessage = "No OBB directory"
                )
            ),
            timingSpans = mapOf("apk" to 120L, "ssaid" to 15L, "total" to 145L)
        )

        val json = UnifiedManifestCodec.toJson(manifest)
        val decoded = UnifiedManifestCodec.fromJson(json)

        assertEquals(mapOf("apk" to 120L, "ssaid" to 15L, "total" to 145L), decoded.timingSpans)
        assertEquals(OperationRunStatus.COMPLETED_WITH_ISSUES, decoded.toOperationRunStatus())

        val outcomes = decoded.toPartOutcomes()
        assertEquals(3, outcomes.size)
        assertEquals(PartOutcomeStatus.SUCCESS, outcomes[0].status)
        assertEquals(PartOutcomeStatus.FAILED, outcomes[1].status)
        assertEquals("ERR_SSAID", outcomes[1].errorCode)
        assertEquals(PartOutcomeStatus.SKIPPED, outcomes[2].status)

        val record = decoded.toBackupRecord()
        assertEquals(OperationRunStatus.COMPLETED_WITH_ISSUES, record.runStatus)
        assertEquals(3, record.partResults.size)
        assertEquals(145L, record.timingSpans["total"])
    }

    @Test
    fun statFsPreflightChecksFreeSpaceAndTranslatesError() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = RevVaultStore(
            EngineEnvironment(
                appContext = ctx,
                stateDir = tempFolder.newFolder("state"),
                defaultBackupRoot = tempFolder.newFolder("backups")
            )
        )
        val okRes = store.checkFreeSpaceBytes(1024L, minReserveBytes = 0L)
        assertTrue("Small free-space check should pass or skip cleanly", okRes.isSuccess)

        val lowSpace = FriendlyErrorTranslator.humanize(
            "ERR_BACKUP",
            "ERR_LOW_SPACE: Need 2.5 GB free space, only 400 MB available"
        )
        assertTrue(lowSpace.contains("free", ignoreCase = true) || lowSpace.contains("space", ignoreCase = true))

        val smsRole = FriendlyErrorTranslator.humanize(
            "ERR_SPECIAL_RESTORE",
            "ERR_DEFAULT_SMS_ROLE: Set RevBackup as default SMS app first"
        )
        assertTrue(smsRole.contains("SMS", ignoreCase = true))
    }
}
