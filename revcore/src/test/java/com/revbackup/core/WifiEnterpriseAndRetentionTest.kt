package com.revbackup.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.model.BulkDeleteOptions
import com.revbackup.core.phonedata.RevContactsCalendarWallpaperStore
import com.revbackup.core.store.BackupKind
import com.revbackup.core.store.PartStatus
import com.revbackup.core.store.RevMultipleBackupEngine
import com.revbackup.core.store.UnifiedAppMeta
import com.revbackup.core.store.UnifiedBackupPart
import com.revbackup.core.store.UnifiedManifest
import com.revbackup.core.store.UnifiedManifestCodec
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WifiEnterpriseAndRetentionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parseWifiConfigStoreXml_parsesPskAndEnterpriseEap() {
        val xml = """
            <WifiConfigStoreData>
              <NetworkList>
                <Network>
                  <WifiConfiguration>
                    <string name="SSID">&quot;HomeNet&quot;</string>
                    <string name="PreSharedKey">&quot;supersecret123&quot;</string>
                    <boolean name="HiddenSSID" value="false" />
                    <byte-array name="AllowedKeyMgmt" num="1">02</byte-array>
                  </WifiConfiguration>
                </Network>
                <Network>
                  <WifiConfiguration>
                    <string name="SSID">&quot;CorpWifi&quot;</string>
                    <boolean name="HiddenSSID" value="true" />
                    <byte-array name="AllowedKeyMgmt" num="1">04</byte-array>
                  </WifiConfiguration>
                  <WifiEnterpriseConfiguration>
                    <string name="EapMethod">PEAP</string>
                    <string name="Phase2Method">MSCHAPV2</string>
                    <string name="Identity">alice@corp.example</string>
                    <string name="DomainSuffixMatch">corp.example</string>
                    <string name="CaCertificateAlias">CorpRootCA</string>
                  </WifiEnterpriseConfiguration>
                </Network>
              </NetworkList>
            </WifiConfigStoreData>
        """.trimIndent()

        val parsed = RevContactsCalendarWallpaperStore.parseWifiConfigStoreXml(xml)
        assertEquals(2, parsed.size)

        val home = parsed.first { it.ssid == "HomeNet" }
        assertFalse(home.isEnterprise)
        assertEquals("supersecret123", home.preSharedKey)

        val corp = parsed.first { it.ssid == "CorpWifi" }
        assertTrue(corp.isEnterprise)
        assertTrue(corp.hidden)
        assertEquals("PEAP", corp.eapMethod)
        assertEquals("MSCHAPV2", corp.phase2Method)
        assertEquals("alice@corp.example", corp.identity)
        assertEquals("corp.example", corp.domainSuffixMatch)
        assertEquals("CorpRootCA", corp.caCertAlias)
    }

    @Test
    fun bulkDeleteBackups_keepMaxPerApp_retainsNewestSnapshotsPerPackage() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val stateDir = tempFolder.newFolder("state")
        val rootDir = tempFolder.newFolder("vault_root")
        val vault = RevVaultStore(
            EngineEnvironment(
                appContext = ctx,
                stateDir = stateDir,
                defaultBackupRoot = rootDir
            )
        )
        val unified = vault.unifiedStore

        suspend fun writeSnap(pkg: String, versionCode: Long, createdAtMs: Long): File {
            val dir = unified.allocateBackupDir(BackupKind.APP, pkg, versionCode.toString())
            val apkFile = File(dir, "apk.zip").apply { writeBytes(ByteArray(128) { 1 }) }
            unified.commitBackup(
                dir = dir,
                manifest = UnifiedManifest(
                    backupId = dir.name,
                    ref = dir.absolutePath,
                    kind = BackupKind.APP,
                    scopeId = pkg,
                    title = pkg,
                    createdAt = UnifiedManifestCodec.formatMsToIso(createdAtMs),
                    createdAtMs = createdAtMs,
                    parts = listOf(UnifiedBackupPart("apk", apkFile.name, "abc", apkFile.length(), PartStatus.SUCCESS)),
                    appMeta = UnifiedAppMeta(pkg, "1.$versionCode", versionCode)
                )
            )
            return dir
        }

        val a1 = writeSnap("com.a", 1L, 1_700_000_001_000L)
        val a2 = writeSnap("com.a", 2L, 1_700_000_002_000L)
        val a3 = writeSnap("com.a", 3L, 1_700_000_003_000L)
        val a4 = writeSnap("com.a", 4L, 1_700_000_004_000L)
        val b1 = writeSnap("com.b", 1L, 1_700_000_001_000L)
        val b2 = writeSnap("com.b", 2L, 1_700_000_002_000L)

        val result = RevMultipleBackupEngine.bulkDeleteBackups(
            unified = unified,
            options = BulkDeleteOptions(keepMaxPerApp = 2)
        )

        assertEquals(2, result.deletedCount)
        assertEquals(4, result.keptLatestCount)
        assertFalse(a1.exists())
        assertFalse(a2.exists())
        assertTrue(a3.exists())
        assertTrue(a4.exists())
        assertTrue(b1.exists())
        assertTrue(b2.exists())
    }
}
