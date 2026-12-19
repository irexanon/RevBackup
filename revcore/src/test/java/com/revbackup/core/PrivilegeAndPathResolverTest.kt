package com.revbackup.core

import android.os.Build
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.model.RootBackend
import com.revbackup.core.model.ShizukuStatus
import com.revbackup.core.privilege.PrivilegeAccessPreference
import com.revbackup.core.privilege.PrivilegeManager
import com.revbackup.core.privilege.PrivilegeMode
import com.revbackup.core.privilege.RevPathResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivilegeAndPathResolverTest {

    @Test
    fun privilegeManagerComputeStateRespectsAutoLocalRootShizuku() {
        val shizukuShell = ShizukuStatus(
            installed = true,
            running = true,
            permissionGranted = true,
            uid = 2000,
            privilegeMode = "ADB"
        )
        val shizukuRoot = ShizukuStatus(
            installed = true,
            running = true,
            permissionGranted = true,
            uid = 0,
            privilegeMode = "Root"
        )

        // LOCAL forces STANDARD even when Root & Shizuku exist
        val local = PrivilegeManager.computeState(
            preferred = PrivilegeAccessPreference.LOCAL,
            rootBackend = RootBackend.MAGISK,
            shizukuStatus = shizukuShell
        )
        assertEquals(PrivilegeMode.STANDARD, local.activeMode)
        assertNull(local.activeDaemonBackend)
        assertFalse(local.isRootActive)

        // AUTO prefers Root when available
        val autoRoot = PrivilegeManager.computeState(
            preferred = PrivilegeAccessPreference.AUTO,
            rootBackend = RootBackend.KERNEL_SU,
            shizukuStatus = shizukuShell
        )
        assertEquals(PrivilegeMode.ROOT, autoRoot.activeMode)
        assertEquals(RevDaemonClient.Backend.ROOT, autoRoot.activeDaemonBackend)
        assertTrue(autoRoot.isRootActive)

        // AUTO promotes Shizuku running as UID 0 to ROOT
        val autoShizukuRoot = PrivilegeManager.computeState(
            preferred = PrivilegeAccessPreference.AUTO,
            rootBackend = RootBackend.NONE,
            shizukuStatus = shizukuRoot
        )
        assertEquals(PrivilegeMode.ROOT, autoShizukuRoot.activeMode)
        assertEquals(RevDaemonClient.Backend.SHIZUKU, autoShizukuRoot.activeDaemonBackend)

        // SHIZUKU uses Shizuku daemon when ADB UID 2000
        val shizuku = PrivilegeManager.computeState(
            preferred = PrivilegeAccessPreference.SHIZUKU,
            rootBackend = RootBackend.MAGISK,
            shizukuStatus = shizukuShell
        )
        assertEquals(PrivilegeMode.SHIZUKU, shizuku.activeMode)
        assertEquals(RevDaemonClient.Backend.SHIZUKU, shizuku.activeDaemonBackend)

        // ROOT falls back to STANDARD if neither su nor UID-0 Shizuku exists
        val rootMissing = PrivilegeManager.computeState(
            preferred = PrivilegeAccessPreference.ROOT,
            rootBackend = RootBackend.NONE,
            shizukuStatus = shizukuShell
        )
        assertEquals(PrivilegeMode.STANDARD, rootMissing.activeMode)
        assertNull(rootMissing.activeDaemonBackend)
    }

    @Test
    fun fuseBypassResolvesAndroid11PlusStoragePathsWhenRooted() {
        val existing = setOf("/data/media/0", "/data/media/10", "/mnt/expand/AB12-CD34/media/0")
        val check: (String) -> Boolean = { it in existing }

        assertEquals(
            "/data/media/0/DCIM/Camera",
            RevPathResolver.resolvePrivilegedPath("/sdcard/DCIM/Camera", 0, isRooted = true, sdkInt = Build.VERSION_CODES.R, existsCheck = check)
        )
        assertEquals(
            "/data/media/10/Android/data/com.foo",
            RevPathResolver.resolvePrivilegedPath("/storage/emulated/10/Android/data/com.foo", 0, isRooted = true, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE, existsCheck = check)
        )
        assertEquals(
            "/mnt/expand/AB12-CD34/media/0/Movies",
            RevPathResolver.resolvePrivilegedPath("/storage/AB12-CD34/Movies", 0, isRooted = true, sdkInt = Build.VERSION_CODES.R, existsCheck = check)
        )

        // Does not rewrite on unrooted or pre-Android 11
        assertEquals(
            "/sdcard/DCIM/Camera",
            RevPathResolver.resolvePrivilegedPath("/sdcard/DCIM/Camera", 0, isRooted = false, sdkInt = Build.VERSION_CODES.R, existsCheck = check)
        )
        assertEquals(
            "/sdcard/DCIM/Camera",
            RevPathResolver.resolvePrivilegedPath("/sdcard/DCIM/Camera", 0, isRooted = true, sdkInt = Build.VERSION_CODES.Q, existsCheck = check)
        )
    }
}
