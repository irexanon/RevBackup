package com.revbackup.core.daemon

import android.app.AppOpsManager
import android.content.Intent
import android.content.IntentSender
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.LocaleList
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import com.revbackup.core.security.RevSecurityGuards
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * High-speed in-process Android Binder reflection fast-paths executed inside the privileged
 * `RevDaemon` process (`uid 0` root or `uid 2000` Shizuku).
 *
 * Spawning `ProcessBuilder("am"/"pm"/"appops")` costs ~200–400ms per invocation due to app_process
 * ART VM startup. Calling `ServiceManager.getService(...)` stubs directly inside the already-warm
 * daemon VM executes in ~0.5–2ms with automatic fallback to CLI when an OEM ROM alters a hidden
 * method signature.
 */
internal object RevDaemonBinderFastOps {

    private const val FLAG_INSTALLED = 1 shl 23 // ApplicationInfo.FLAG_INSTALLED (0x00800000)
    private const val OP_ACCESS_RESTRICTED_SETTINGS = 119 // Android 13+ ECM restricted settings AppOp

    private val smsAndCallLogPermissions = listOf(
        "android.permission.READ_SMS",
        "android.permission.SEND_SMS",
        "android.permission.RECEIVE_SMS",
        "android.permission.RECEIVE_MMS",
        "android.permission.RECEIVE_WAP_PUSH",
        "android.permission.READ_CALL_LOG",
        "android.permission.WRITE_CALL_LOG"
    )

    private val smsAndCallLogAppOps = listOf(
        "READ_SMS",
        "WRITE_SMS",
        "SEND_SMS",
        "RECEIVE_SMS",
        "RECEIVE_MMS",
        "RECEIVE_WAP_PUSH",
        "READ_CALL_LOG",
        "WRITE_CALL_LOG"
    )

    @Volatile private var serviceManagerGetService: Method? = null
    @Volatile private var cachedAm: Any? = null
    @Volatile private var cachedAmForceStop: Method? = null

    @Volatile private var cachedPm: Any? = null
    @Volatile private var cachedPmGetAppInfoLong: Method? = null
    @Volatile private var cachedPmGetAppInfoInt: Method? = null
    @Volatile private var cachedPmGetPkgInfoLong: Method? = null
    @Volatile private var cachedPmGetPkgInfoInt: Method? = null
    @Volatile private var cachedPmSetInstaller: Method? = null
    @Volatile private var cachedPmGrantPerm: Method? = null
    @Volatile private var cachedPmRevokePerm: Method? = null

    @Volatile private var cachedPermMgr: Any? = null
    @Volatile private var cachedPermMgrGrant: Method? = null
    @Volatile private var cachedPermMgrRevoke: Method? = null

    @Volatile private var cachedAppOps: Any? = null
    @Volatile private var cachedAppOpsSetMode: Method? = null
    @Volatile private var cachedAppOpsSetUidMode: Method? = null

    @Volatile private var cachedNetPolicy: Any? = null
    @Volatile private var cachedNetPolicyGetUid: Method? = null
    @Volatile private var cachedNetPolicySetUid: Method? = null

    @Volatile private var cachedPmSetAppEnabled: Method? = null

    @Volatile private var cachedNotifMgr: Any? = null
    @Volatile private var cachedNotifGetBackupPayload: Method? = null
    @Volatile private var cachedNotifApplyRestore: Method? = null
    @Volatile private var cachedNotifAreEnabled: Method? = null

    @Volatile private var cachedDeviceIdle: Any? = null
    @Volatile private var cachedLocaleMgr: Any? = null
    @Volatile private var cachedPkgInstaller: Any? = null
    @Volatile private var cachedAppOpsGetForPkg: Method? = null
    @Volatile private var cachedAppOpsGetUidOps: Method? = null
    @Volatile private var cachedOpToName: Method? = null

    private fun getServiceBinder(name: String): IBinder? = runCatching {
        val m = serviceManagerGetService ?: Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .also { serviceManagerGetService = it }
        m.invoke(null, name) as? IBinder
    }.getOrNull()

    private fun getActivityManager(): Any? {
        cachedAm?.let { return it }
        return runCatching {
            val binder = getServiceBinder("activity") ?: return null
            val stubCls = Class.forName("android.app.IActivityManager\$Stub")
            stubCls.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                ?.also { cachedAm = it }
        }.getOrNull()
    }

    private fun getPackageManager(): Any? {
        cachedPm?.let { return it }
        return runCatching {
            val binder = getServiceBinder("package") ?: return null
            val stubCls = Class.forName("android.content.pm.IPackageManager\$Stub")
            stubCls.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                ?.also { cachedPm = it }
        }.getOrNull()
    }

    private fun getPermissionManager(): Any? {
        cachedPermMgr?.let { return it }
        return runCatching {
            val binder = getServiceBinder("permissionmgr") ?: return null
            val stubCls = Class.forName("android.permission.IPermissionManager\$Stub")
            stubCls.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                ?.also { cachedPermMgr = it }
        }.getOrNull()
    }

    private fun getAppOpsService(): Any? {
        cachedAppOps?.let { return it }
        return runCatching {
            val binder = getServiceBinder("appops") ?: return null
            val stubCls = Class.forName("com.android.internal.app.IAppOpsService\$Stub")
            stubCls.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                ?.also { cachedAppOps = it }
        }.getOrNull()
    }

    private fun getNetworkPolicyManager(): Any? {
        cachedNetPolicy?.let { return it }
        return runCatching {
            val binder = getServiceBinder("netpolicy") ?: return null
            val stubCls = Class.forName("android.net.INetworkPolicyManager\$Stub")
            stubCls.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                ?.also { cachedNetPolicy = it }
        }.getOrNull()
    }

    private fun getNotificationManager(): Any? {
        cachedNotifMgr?.let { return it }
        return runCatching {
            val binder = getServiceBinder("notification") ?: return null
            val stubCls = Class.forName("android.app.INotificationManager\$Stub")
            stubCls.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                ?.also { cachedNotifMgr = it }
        }.getOrNull()
    }

    private fun getDeviceIdleController(): Any? {
        cachedDeviceIdle?.let { return it }
        return runCatching {
            val binder = getServiceBinder("deviceidle") ?: return null
            val stubCls = Class.forName("android.os.IDeviceIdleController\$Stub")
            stubCls.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                ?.also { cachedDeviceIdle = it }
        }.getOrNull()
    }

    private fun getLocaleManager(): Any? {
        if (Build.VERSION.SDK_INT < 33) return null
        cachedLocaleMgr?.let { return it }
        return runCatching {
            val binder = getServiceBinder("locale") ?: return null
            val stubCls = Class.forName("android.app.ILocaleManager\$Stub")
            stubCls.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                ?.also { cachedLocaleMgr = it }
        }.getOrNull()
    }

    private fun getPackageInstallerService(): Any? {
        cachedPkgInstaller?.let { return it }
        return runCatching {
            val pm = getPackageManager() ?: return null
            pm.javaClass.getMethod("getPackageInstaller").invoke(pm)
                ?.also { cachedPkgInstaller = it }
        }.getOrNull()
    }

    /**
     * Swift Backup v5.1.1 parity: installs base + split APKs directly through `IPackageInstaller`
     * over Binder inside the already-warm privileged daemon VM — ZERO `pm` / `app_process` spawns
     * and ZERO subprocess stdin pipes!
     *
     * Returns:
     * - `Pair(true, msg)` on `PackageInstaller.STATUS_SUCCESS`
     * - `Pair(false, msg)` on a definitive PackageInstaller failure (e.g. signature mismatch / downgrade)
     * - `null` if Binder reflection is unsupported on this OEM ROM (caller should fall back to `cmd package`)
     */
    fun installApksViaBinderFast(
        packageName: String,
        apkFiles: List<File>,
        installerPackage: String,
        userId: Int,
        allowDowngrade: Boolean,
        grantRuntimePermissions: Boolean,
        timingsOut: MutableMap<String, Long>? = null
    ): Pair<Boolean, String>? {
        if (apkFiles.isEmpty()) return false to "No APK files supplied"
        val installerSvc = getPackageInstallerService() ?: return null
        val totalSize = apkFiles.sumOf { it.length() }
        val createStartNs = System.nanoTime()

        // Build SessionParams with exact same flags as Swift Backup / pm install-create
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setSize(totalSize)
            setAppPackageName(packageName)
            if (Build.VERSION.SDK_INT >= 31) {
                runCatching { setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED) }
                runCatching { setInstallReason(4) } // PackageManager.INSTALL_REASON_USER
            }
            if (Build.VERSION.SDK_INT >= 33) {
                runCatching { setPackageSource(2) } // PackageInstaller.PACKAGE_SOURCE_STORE
            }
            if (Build.VERSION.SDK_INT >= 34 && installerPackage.isNotBlank() && RevSecurityGuards.isValidPackageName(installerPackage)) {
                runCatching { setInstallerPackageName(installerPackage) }
            }
        }
        // Apply hidden installFlags (INSTALL_REPLACE_EXISTING | INSTALL_ALLOW_TEST | optional downgrade/grant/low-sdk)
        val flagsApplied = runCatching {
            val field = PackageInstaller.SessionParams::class.java.getDeclaredField("installFlags")
            field.isAccessible = true
            var flags = field.getInt(params)
            flags = flags or 0x00000002 // INSTALL_REPLACE_EXISTING
            flags = flags or 0x00000004 // INSTALL_ALLOW_TEST
            if (allowDowngrade) {
                flags = flags or 0x00000080 // INSTALL_ALLOW_DOWNGRADE
                flags = flags or 0x00100000 // INSTALL_REQUEST_DOWNGRADE
            }
            if (grantRuntimePermissions) {
                flags = flags or 0x00000100 // INSTALL_GRANT_ALL_REQUESTED_PERMISSIONS
            }
            if (Build.VERSION.SDK_INT >= 34) {
                flags = flags or 0x01000000 // INSTALL_BYPASS_LOW_TARGET_SDK_BLOCK
            }
            field.setInt(params, flags)
            true
        }.getOrDefault(false)
        if (!flagsApplied) return null

        val hasValidTargetInstaller =
            installerPackage.isNotBlank() && RevSecurityGuards.isValidPackageName(installerPackage)
        val preferredInstaller = if (hasValidTargetInstaller) installerPackage else "com.android.shell"
        // Under ADB Shizuku (uid 2000), createSession's callingPackage argument MUST belong to uid 2000 ("com.android.shell"),
        // while SessionParams.setInstallerPackageName(installerPackage) on Android 14+ sets the target install source.
        val initialSessionCaller = if (Process.myUid() == 2000) "com.android.shell" else preferredInstaller

        fun invokeCreateSession(installerPkg: String): Int? = runCatching {
            val cls = installerSvc.javaClass
            val m4 = cls.methods.firstOrNull {
                it.name == "createSession" &&
                    it.parameterTypes.size == 4 &&
                    it.parameterTypes[0] == PackageInstaller.SessionParams::class.java &&
                    it.parameterTypes[1] == String::class.java &&
                    it.parameterTypes[2] == String::class.java &&
                    it.parameterTypes[3] == Int::class.javaPrimitiveType
            }
            if (m4 != null) {
                return@runCatching (m4.invoke(installerSvc, params, installerPkg, null, userId) as? Int)
            }
            val m3 = cls.methods.firstOrNull {
                it.name == "createSession" &&
                    it.parameterTypes.size == 3 &&
                    it.parameterTypes[0] == PackageInstaller.SessionParams::class.java &&
                    it.parameterTypes[1] == String::class.java &&
                    it.parameterTypes[2] == Int::class.javaPrimitiveType
            }
            if (m3 != null) {
                return@runCatching (m3.invoke(installerSvc, params, installerPkg, userId) as? Int)
            }
            null
        }.getOrNull()

        var usedFallbackShellInstaller = (initialSessionCaller == "com.android.shell" && preferredInstaller != "com.android.shell")
        val sessionId = invokeCreateSession(initialSessionCaller) ?: run {
            var retryId: Int? = null
            if (initialSessionCaller != "com.android.shell") {
                usedFallbackShellInstaller = true
                retryId = invokeCreateSession("com.android.shell")
            }
            // On Android 14+ de-Googled / MicroG ROMs where Play Store is absent, SessionParams.setInstallerPackageName
            // can cause createSession to reject the unknown target installer package; clear and retry cleanly.
            if (retryId == null && Build.VERSION.SDK_INT >= 34 && hasValidTargetInstaller) {
                runCatching { params.setInstallerPackageName(null) }
                usedFallbackShellInstaller = true
                retryId = invokeCreateSession("com.android.shell")
            }
            retryId
        } ?: return null

        fun abandonQuietly() {
            runCatching {
                installerSvc.javaClass.getMethod("abandonSession", Int::class.javaPrimitiveType)
                    .invoke(installerSvc, sessionId)
            }
        }

        // Open session and stream every APK directly over kernel ParcelFileDescriptor pipe (256 KiB buffer)
        val session = runCatching {
            installerSvc.javaClass.getMethod("openSession", Int::class.javaPrimitiveType)
                .invoke(installerSvc, sessionId)
        }.getOrNull()
        if (session == null) {
            abandonQuietly()
            return null
        }

        val openWriteMethod = runCatching {
            session.javaClass.getMethod(
                "openWrite",
                String::class.java,
                Long::class.javaPrimitiveType,
                Long::class.javaPrimitiveType
            )
        }.getOrNull()
        if (openWriteMethod == null) {
            runCatching { session.javaClass.getMethod("close").invoke(session) }
            abandonQuietly()
            return null
        }

        timingsOut?.put("session_create", (System.nanoTime() - createStartNs) / 1_000_000L)
        val writeStartNs = System.nanoTime()
        var writtenBytes = 0L
        val copyBuf = ByteArray(256 * 1024)
        for ((idx, apk) in apkFiles.withIndex()) {
            val writeOk = runCatching {
                val pfd = openWriteMethod.invoke(session, "${idx}_${apk.name}", 0L, apk.length()) as? ParcelFileDescriptor
                    ?: return@runCatching false
                ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { out ->
                    FileInputStream(apk).use { inp ->
                        while (true) {
                            val n = inp.read(copyBuf)
                            if (n <= 0) break
                            out.write(copyBuf, 0, n)
                            writtenBytes += n
                        }
                    }
                    out.flush()
                    runCatching { pfd.fileDescriptor.sync() }
                }
                true
            }.getOrDefault(false)
            if (!writeOk) {
                runCatching { session.javaClass.getMethod("close").invoke(session) }
                abandonQuietly()
                return null
            }
        }
        timingsOut?.put("session_write", (System.nanoTime() - writeStartNs) / 1_000_000L)
        timingsOut?.put("bytes", writtenBytes)

        // Build synchronous IntentSender backed by an in-process IIntentSender Binder
        val latch = CountDownLatch(1)
        val resultHolder = AtomicReference<Pair<Int, String>?>(null)
        val iIntentSenderBinder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == INTERFACE_TRANSACTION) {
                    reply?.writeString("android.content.IIntentSender")
                    return true
                }
                if (code == FIRST_CALL_TRANSACTION) {
                    runCatching {
                        data.enforceInterface("android.content.IIntentSender")
                        data.readInt() // resultCode
                        if (data.readInt() != 0) {
                            val intent = Intent.CREATOR.createFromParcel(data)
                            val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)
                            val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                            resultHolder.set(status to msg)
                        }
                    }
                    latch.countDown()
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }

        val intentSender: IntentSender = runCatching {
            // Prefer Parcel.writeStrongBinder + IntentSender.readIntentSenderOrNullFromParcel (Swift InstallerSourceProxy parity)
            val parcel = Parcel.obtain()
            try {
                parcel.writeStrongBinder(iIntentSenderBinder)
                parcel.setDataPosition(0)
                IntentSender.readIntentSenderOrNullFromParcel(parcel)
            } finally {
                parcel.recycle()
            }
        }.getOrNull() ?: runCatching {
            val iisCls = Class.forName("android.content.IIntentSender")
            val stubCls = Class.forName("android.content.IIntentSender\$Stub")
            val iisProxy = stubCls.getMethod("asInterface", IBinder::class.java).invoke(null, iIntentSenderBinder)
            runCatching {
                IntentSender::class.java.getDeclaredConstructor(iisCls).apply { isAccessible = true }.newInstance(iisProxy)
            }.getOrElse {
                IntentSender::class.java.getDeclaredConstructor(IBinder::class.java).apply { isAccessible = true }.newInstance(iIntentSenderBinder)
            }
        }.getOrNull() ?: run {
            runCatching { session.javaClass.getMethod("close").invoke(session) }
            abandonQuietly()
            return null
        }

        val commitStartNs = System.nanoTime()
        val committed = runCatching {
            val m2 = session.javaClass.methods.firstOrNull {
                it.name == "commit" &&
                    it.parameterTypes.size == 2 &&
                    it.parameterTypes[0] == IntentSender::class.java &&
                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType
            }
            if (m2 != null) {
                m2.invoke(session, intentSender, false)
            } else {
                session.javaClass.getMethod("commit", IntentSender::class.java).invoke(session, intentSender)
            }
            true
        }.getOrDefault(false)
        runCatching { session.javaClass.getMethod("close").invoke(session) }
        if (!committed) {
            abandonQuietly()
            return null
        }

        val received = runCatching { latch.await(180, TimeUnit.SECONDS) }.getOrDefault(false)
        timingsOut?.put("session_commit", (System.nanoTime() - commitStartNs) / 1_000_000L)
        if (!received) {
            abandonQuietly()
            return false to "PackageInstaller commit timed out after 180s"
        }
        val (status, msg) = resultHolder.get() ?: return null
        if (status == PackageInstaller.STATUS_SUCCESS) {
            if (usedFallbackShellInstaller && preferredInstaller.isNotBlank()) {
                runCatching { setInstallerPackageNameFast(packageName, preferredInstaller) }
            }
            return true to "Success"
        }
        return false to (msg.ifBlank { "PackageInstaller status=$status" })
    }

    /**
     * In-process `IAppOpsService.getOpsForPackage` + `getUidOps` (~0.5ms vs 2x `appops get` JVMs ~600ms).
     * Returns `(pkgOpsText, uidOpsText)` formatted identically to `appops get` for [RevSystemManager.parseAppOpsOutput].
     */
    fun getAppOpsForPackageFast(packageName: String, userId: Int = 0): Pair<String, String>? {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) return null
        val uid = resolvePackageUidFast(packageName, userId)
        if (uid <= 0) return null
        val svc = getAppOpsService() ?: return null

        fun opCodeToName(opCode: Int): String? = runCatching {
            val m = cachedOpToName ?: runCatching {
                AppOpsManager::class.java.getMethod("opToName", Int::class.javaPrimitiveType)
            }.getOrElse {
                AppOpsManager::class.java.getMethod("opToPublicName", Int::class.javaPrimitiveType)
            }.also { cachedOpToName = it }
            (m.invoke(null, opCode) as? String)?.takeIf { it.isNotBlank() }
        }.getOrNull()

        fun formatPackageOpsList(listObj: Any?): String {
            val pkgOpsList = listObj as? List<*> ?: return ""
            if (pkgOpsList.isEmpty()) return ""
            val sb = StringBuilder()
            for (pkgOps in pkgOpsList) {
                if (pkgOps == null) continue
                val ops = runCatching { pkgOps.javaClass.getMethod("getOps").invoke(pkgOps) as? List<*> }.getOrNull() ?: continue
                for (entry in ops) {
                    if (entry == null) continue
                    val modeInt = runCatching { entry.javaClass.getMethod("getMode").invoke(entry) as? Int }.getOrNull() ?: continue
                    val modeStr = when (modeInt) {
                        AppOpsManager.MODE_ALLOWED -> "allow"
                        AppOpsManager.MODE_IGNORED -> "ignore"
                        AppOpsManager.MODE_ERRORED -> "deny"
                        4 -> "foreground"
                        else -> continue // skip MODE_DEFAULT
                    }
                    val opCode = runCatching { entry.javaClass.getMethod("getOp").invoke(entry) as? Int }.getOrNull() ?: -1
                    val opName = if (opCode >= 0) opCodeToName(opCode) else null
                    val finalName = opName ?: runCatching {
                        entry.javaClass.getMethod("getOpStr").invoke(entry) as? String
                    }.getOrNull()?.substringAfterLast('.')?.uppercase()
                    if (!finalName.isNullOrBlank()) {
                        sb.append(finalName).append(": ").append(modeStr).append('\n')
                    }
                }
            }
            return sb.toString()
        }

        return runCatching {
            val mPkg = cachedAppOpsGetForPkg ?: svc.javaClass.getMethod(
                "getOpsForPackage",
                Int::class.javaPrimitiveType,
                String::class.java,
                IntArray::class.java
            ).also { cachedAppOpsGetForPkg = it }
            val pkgRaw = mPkg.invoke(svc, uid, packageName, null)
            val pkgText = formatPackageOpsList(pkgRaw)

            val uidText = runCatching {
                val mUid = cachedAppOpsGetUidOps ?: svc.javaClass.getMethod(
                    "getUidOps",
                    Int::class.javaPrimitiveType,
                    IntArray::class.java
                ).also { cachedAppOpsGetUidOps = it }
                formatPackageOpsList(mUid.invoke(svc, uid, null))
            }.getOrDefault("")
            pkgText to uidText
        }.getOrNull()
    }

    /**
     * In-process `IDeviceIdleController.isPowerSaveWhitelistApp(packageName)` (~0.3ms vs `dumpsys deviceidle whitelist` ~250ms).
     */
    fun isBatteryWhitelistedFast(packageName: String): Boolean? {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return null
        return runCatching {
            val idle = getDeviceIdleController() ?: return null
            idle.javaClass.getMethod("isPowerSaveWhitelistApp", String::class.java)
                .invoke(idle, packageName) as? Boolean
        }.getOrNull()
    }

    fun setBatteryWhitelistFast(packageName: String, whitelisted: Boolean): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return false
        return runCatching {
            val idle = getDeviceIdleController() ?: return false
            val methodName = if (whitelisted) "addPowerSaveWhitelistApp" else "removePowerSaveWhitelistApp"
            idle.javaClass.getMethod(methodName, String::class.java).invoke(idle, packageName)
            true
        }.getOrDefault(false)
    }

    /**
     * In-process `INotificationManager.areNotificationsEnabledForPackage(packageName, uid)` (~0.4ms vs `appops get` ~300ms).
     */
    fun areNotificationsEnabledFast(packageName: String, userId: Int = 0): Boolean? {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return null
        val uid = resolvePackageUidFast(packageName, userId)
        if (uid <= 0) return null
        return runCatching {
            val nm = getNotificationManager() ?: return null
            val m = cachedNotifAreEnabled ?: nm.javaClass.getMethod(
                "areNotificationsEnabledForPackage",
                String::class.java,
                Int::class.javaPrimitiveType
            ).also { cachedNotifAreEnabled = it }
            m.invoke(nm, packageName, uid) as? Boolean
        }.getOrNull()
    }

    /**
     * In-process `ILocaleManager.getApplicationLocales(packageName, userId)` on Android 13+ (~0.3ms vs `cmd locale`).
     */
    fun getAppLocalesFast(packageName: String, userId: Int = 0): String? {
        if (Build.VERSION.SDK_INT < 33) return ""
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) return null
        return runCatching {
            val lm = getLocaleManager() ?: return null
            val m = lm.javaClass.getMethod("getApplicationLocales", String::class.java, Int::class.javaPrimitiveType)
            val list = m.invoke(lm, packageName, userId) as? LocaleList ?: return ""
            list.toLanguageTags()
        }.getOrNull()
    }

    /**
     * Ported from Swift Backup's `NotificationPolicyProxy`:
     * reads live in-memory notification channels/ranking XML directly from `NotificationManagerService`
     * via `INotificationManager.getBackupPayload(userId)`.
     */
    fun getNotificationBackupPayloadFast(userId: Int = 0): String? {
        if (userId < 0 || userId > 9999) return null
        return runCatching {
            val nm = getNotificationManager() ?: return null
            val m = cachedNotifGetBackupPayload ?: nm.javaClass.getMethod(
                "getBackupPayload",
                Int::class.javaPrimitiveType
            ).also { cachedNotifGetBackupPayload = it }
            val bytes = m.invoke(nm, userId) as? ByteArray ?: return null
            if (bytes.isEmpty()) return null
            val xml = String(bytes, Charsets.UTF_8)
            xml.takeIf { it.contains("<notification-policy") }
        }.getOrNull()
    }

    /**
     * Ported from Swift Backup's `NotificationPolicyProxy`:
     * applies restored notification channels LIVE in RAM via `INotificationManager.applyRestore(bytes, userId)`
     * so channels take effect immediately without a reboot and are not overwritten by `system_server`.
     */
    fun applyNotificationRestoreFast(payloadXml: String, userId: Int = 0): Boolean {
        if (payloadXml.isBlank() || userId < 0 || userId > 9999) return false
        return runCatching {
            val nm = getNotificationManager() ?: return false
            val m = cachedNotifApplyRestore ?: nm.javaClass.getMethod(
                "applyRestore",
                ByteArray::class.java,
                Int::class.javaPrimitiveType
            ).also { cachedNotifApplyRestore = it }
            m.invoke(nm, payloadXml.toByteArray(Charsets.UTF_8), userId)
            true
        }.getOrDefault(false)
    }

    /**
     * In-process `IActivityManager.forceStopPackage(packageName, userId)`.
     * Returns true if succeeded in-process (~1ms), false if caller should fall back to `am force-stop`.
     */
    fun forceStopPackageFast(packageName: String, userId: Int = 0): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) return false
        return runCatching {
            val am = getActivityManager() ?: return false
            val method = cachedAmForceStop ?: am.javaClass
                .getMethod("forceStopPackage", String::class.java, Int::class.javaPrimitiveType)
                .also { cachedAmForceStop = it }
            method.invoke(am, packageName, userId)
            true
        }.getOrDefault(false)
    }

    /**
     * Fast in-process `IPackageManager.getApplicationInfo(packageName, MATCH_UNINSTALLED_PACKAGES, userId)`.
     * Eliminates TWO `pm list packages` CLI spawns (~600ms -> <1ms).
     */
    fun queryPackageStateFast(packageName: String, userId: Int): JSONObject? {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) return null
        return runCatching {
            val pm = getPackageManager() ?: return null
            val matchUninstalled = 0x00002000 // PackageManager.MATCH_UNINSTALLED_PACKAGES
            val getSharedLibs = 0x00000400 // PackageManager.GET_SHARED_LIBRARY_FILES
            val flags = matchUninstalled or getSharedLibs
            val pkgInfo: android.content.pm.PackageInfo? = runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    val m = cachedPmGetPkgInfoLong ?: runCatching {
                        pm.javaClass.getMethod(
                            "getPackageInfo",
                            String::class.java,
                            Long::class.javaPrimitiveType,
                            Int::class.javaPrimitiveType
                        ).also { cachedPmGetPkgInfoLong = it }
                    }.getOrNull()
                    if (m != null) {
                        m.invoke(pm, packageName, flags.toLong(), userId) as? android.content.pm.PackageInfo
                    } else {
                        val mInt = cachedPmGetPkgInfoInt ?: pm.javaClass.getMethod(
                            "getPackageInfo",
                            String::class.java,
                            Int::class.javaPrimitiveType,
                            Int::class.javaPrimitiveType
                        ).also { cachedPmGetPkgInfoInt = it }
                        mInt.invoke(pm, packageName, flags, userId) as? android.content.pm.PackageInfo
                    }
                } else {
                    val mInt = cachedPmGetPkgInfoInt ?: pm.javaClass.getMethod(
                        "getPackageInfo",
                        String::class.java,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    ).also { cachedPmGetPkgInfoInt = it }
                    mInt.invoke(pm, packageName, flags, userId) as? android.content.pm.PackageInfo
                }
            }.getOrNull()

            val appInfo: ApplicationInfo? = pkgInfo?.applicationInfo ?: if (Build.VERSION.SDK_INT >= 33) {
                val m = cachedPmGetAppInfoLong ?: runCatching {
                    pm.javaClass.getMethod(
                        "getApplicationInfo",
                        String::class.java,
                        Long::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    ).also { cachedPmGetAppInfoLong = it }
                }.getOrNull()
                if (m != null) {
                    m.invoke(pm, packageName, flags.toLong(), userId) as? ApplicationInfo
                } else {
                    val mInt = cachedPmGetAppInfoInt ?: pm.javaClass.getMethod(
                        "getApplicationInfo",
                        String::class.java,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    ).also { cachedPmGetAppInfoInt = it }
                    mInt.invoke(pm, packageName, flags, userId) as? ApplicationInfo
                }
            } else {
                val mInt = cachedPmGetAppInfoInt ?: pm.javaClass.getMethod(
                    "getApplicationInfo",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                ).also { cachedPmGetAppInfoInt = it }
                mInt.invoke(pm, packageName, flags, userId) as? ApplicationInfo
            }

            if (appInfo == null) {
                JSONObject()
                    .put("ok", true)
                    .put("installed", false)
                    .put("hidden", false)
                    .put("uid", -1)
            } else {
                val srcFile = File(appInfo.sourceDir.orEmpty())
                val isInstalled = (appInfo.flags and FLAG_INSTALLED) != 0 && srcFile.exists()
                val vc = if (pkgInfo == null) {
                    0L
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    pkgInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    pkgInfo.versionCode.toLong()
                }
                val splits = appInfo.splitSourceDirs?.filter { it.isNotBlank() }.orEmpty()
                val sharedApkLibs = appInfo.sharedLibraryFiles
                    ?.filter { it.endsWith(".apk", ignoreCase = true) }
                    .orEmpty()
                JSONObject()
                    .put("ok", true)
                    .put("installed", isInstalled)
                    .put("hidden", !isInstalled && appInfo.uid > 0)
                    .put("enabled", appInfo.enabled)
                    .put("isSystem", (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
                    .put("uid", appInfo.uid)
                    .put("versionCode", vc)
                    .put("versionName", pkgInfo?.versionName.orEmpty())
                    .put("apkSize", if (srcFile.isFile) srcFile.length() else 0L)
                    .put("sourceDir", appInfo.sourceDir.orEmpty())
                    .put("splitSourceDirs", org.json.JSONArray(splits))
                    .put("sharedLibraryFiles", org.json.JSONArray(sharedApkLibs))
                    .put("hasSplits", splits.isNotEmpty())
                    .put("hasSharedLibs", sharedApkLibs.isNotEmpty())
            }
        }.getOrNull()
    }

    fun resolvePackageUidFast(packageName: String, userId: Int = 0): Int {
        queryPackageStateFast(packageName, userId)?.let { json ->
            val uid = json.optInt("uid", -1)
            if (uid > 0) return uid
        }
        if (userId == 0) {
            runCatching {
                File("/data/system/packages.list").useLines { lines ->
                    lines.firstNotNullOfOrNull { line ->
                        val parts = line.split(' ')
                        if (parts.size >= 2 && parts[0] == packageName) parts[1].toIntOrNull() else null
                    }
                }
            }.getOrNull()?.let { if (it > 0) return it }
        }
        return -1
    }

    fun setInstallerPackageNameFast(targetPackage: String, installerPackage: String): Boolean {
        if (!RevSecurityGuards.isValidPackageName(targetPackage) ||
            !RevSecurityGuards.isValidPackageName(installerPackage)
        ) return false
        return runCatching {
            val pm = getPackageManager() ?: return false
            val m = cachedPmSetInstaller ?: pm.javaClass.getMethod(
                "setInstallerPackageName",
                String::class.java,
                String::class.java
            ).also { cachedPmSetInstaller = it }
            m.invoke(pm, targetPackage, installerPackage)
            true
        }.getOrDefault(false)
    }

    fun grantRuntimePermissionFast(packageName: String, permission: String, userId: Int = 0): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return false
        // Android 11+ moved grantRuntimePermission onto IPermissionManager ("permissionmgr")
        val viaPermMgr = runCatching {
            val pmgr = getPermissionManager() ?: return@runCatching false
            val m = cachedPermMgrGrant ?: pmgr.javaClass.methods.firstOrNull {
                it.name == "grantRuntimePermission" &&
                    it.parameterTypes.size in 3..4 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == String::class.java
            }?.also { cachedPermMgrGrant = it } ?: return@runCatching false
            if (m.parameterTypes.size == 3 && m.parameterTypes[2] == Int::class.javaPrimitiveType) {
                m.invoke(pmgr, packageName, permission, userId)
                true
            } else if (m.parameterTypes.size == 4 && m.parameterTypes[3] == Int::class.javaPrimitiveType) {
                // Android 14+ (packageName, permissionName, persistentDeviceId="default:0", userId)
                m.invoke(pmgr, packageName, permission, "default:0", userId)
                true
            } else {
                false
            }
        }.getOrDefault(false)
        if (viaPermMgr) return true

        return runCatching {
            val pm = getPackageManager() ?: return false
            val m = cachedPmGrantPerm ?: pm.javaClass.getMethod(
                "grantRuntimePermission",
                String::class.java,
                String::class.java,
                Int::class.javaPrimitiveType
            ).also { cachedPmGrantPerm = it }
            m.invoke(pm, packageName, permission, userId)
            true
        }.getOrDefault(false)
    }

    fun revokeRuntimePermissionFast(packageName: String, permission: String, userId: Int = 0): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return false
        val viaPermMgr = runCatching {
            val pmgr = getPermissionManager() ?: return@runCatching false
            val m = cachedPermMgrRevoke ?: pmgr.javaClass.methods.firstOrNull {
                it.name == "revokeRuntimePermission" &&
                    it.parameterTypes.size in 3..5 &&
                    it.parameterTypes[0] == String::class.java &&
                    it.parameterTypes[1] == String::class.java
            }?.also { cachedPermMgrRevoke = it } ?: return@runCatching false
            when (m.parameterTypes.size) {
                3 -> {
                    m.invoke(pmgr, packageName, permission, userId)
                    true
                }
                4 -> {
                    if (m.parameterTypes[2] == Int::class.javaPrimitiveType) {
                        m.invoke(pmgr, packageName, permission, userId, null)
                    } else {
                        m.invoke(pmgr, packageName, permission, "default:0", userId)
                    }
                    true
                }
                5 -> {
                    m.invoke(pmgr, packageName, permission, "default:0", userId, null)
                    true
                }
                else -> false
            }
        }.getOrDefault(false)
        if (viaPermMgr) return true

        return runCatching {
            val pm = getPackageManager() ?: return false
            val m = cachedPmRevokePerm ?: pm.javaClass.getMethod(
                "revokeRuntimePermission",
                String::class.java,
                String::class.java,
                Int::class.javaPrimitiveType
            ).also { cachedPmRevokePerm = it }
            m.invoke(pm, packageName, permission, userId)
            true
        }.getOrDefault(false)
    }

    fun appOpModeToInt(mode: String): Int = when (mode.lowercase()) {
        "allow" -> AppOpsManager.MODE_ALLOWED
        "ignore" -> AppOpsManager.MODE_IGNORED
        "deny", "errored" -> AppOpsManager.MODE_ERRORED
        "default" -> AppOpsManager.MODE_DEFAULT
        "foreground" -> 4 // AppOpsManager.MODE_FOREGROUND
        else -> -1
    }

    fun resolveAppOpCode(op: String): Int {
        op.toIntOrNull()?.let { return it }
        if (op.equals("ACCESS_RESTRICTED_SETTINGS", ignoreCase = true)) {
            return OP_ACCESS_RESTRICTED_SETTINGS
        }
        return runCatching {
            val m = AppOpsManager::class.java.getMethod("strOpToOp", String::class.java)
            (m.invoke(null, op) as? Int) ?: -1
        }.getOrDefault(-1)
    }

    fun setAppOpModeFast(packageName: String, op: String, mode: String, userId: Int = 0, uidModeOnly: Boolean = false): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName)) return false
        val uid = resolvePackageUidFast(packageName, userId)
        if (uid <= 0) return false
        return setAppOpModeWithUidFast(packageName, uid, op, mode, uidModeOnly)
    }

    fun setAppOpModeWithUidFast(
        packageName: String,
        uid: Int,
        op: String,
        mode: String,
        uidModeOnly: Boolean = false
    ): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName) || uid <= 0) return false
        val modeInt = appOpModeToInt(mode)
        if (modeInt < 0) return false
        val opCode = resolveAppOpCode(op)
        if (opCode < 0) return false
        return setAppOpCodeFast(packageName, uid, opCode, modeInt, uidModeOnly)
    }

    private fun setAppOpCodeFast(packageName: String, uid: Int, opCode: Int, modeInt: Int, uidModeOnly: Boolean = false): Boolean {
        return runCatching {
            val svc = getAppOpsService() ?: return false
            if (!uidModeOnly) {
                val setMode = cachedAppOpsSetMode ?: svc.javaClass.getMethod(
                    "setMode",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    String::class.java,
                    Int::class.javaPrimitiveType
                ).also { cachedAppOpsSetMode = it }
                setMode.invoke(svc, opCode, uid, packageName, modeInt)
            }
            val uidApplied = runCatching {
                val setUidMode = cachedAppOpsSetUidMode ?: svc.javaClass.getMethod(
                    "setUidMode",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                ).also { cachedAppOpsSetUidMode = it }
                setUidMode.invoke(svc, opCode, uid, modeInt)
                true
            }.getOrDefault(false)
            !uidModeOnly || uidApplied
        }.getOrDefault(false)
    }

    /**
     * Reads the live per-UID `INetworkPolicyManager.getUidPolicy(uid)` bitmask (e.g. `POLICY_NONE=0`,
     * `POLICY_REJECT_METERED_BACKGROUND=1`, `POLICY_ALLOW_METERED_BACKGROUND=4`, OEM Wi-Fi/cellular
     * firewall flags). Returns `-1` if unavailable.
     */
    fun getUidNetPolicyMaskFast(uid: Int): Int {
        if (uid <= 0) return -1
        return runCatching {
            val np = getNetworkPolicyManager() ?: return -1
            val m = cachedNetPolicyGetUid ?: np.javaClass.getMethod(
                "getUidPolicy",
                Int::class.javaPrimitiveType
            ).also { cachedNetPolicyGetUid = it }
            (m.invoke(np, uid) as? Int) ?: -1
        }.getOrDefault(-1)
    }

    /**
     * Applies and verifies the live per-UID `INetworkPolicyManager.setUidPolicy(uid, policyMask)` bitmask.
     */
    fun setUidNetPolicyMaskFast(uid: Int, policyMask: Int): Boolean {
        if (uid <= 0 || policyMask < 0) return false
        return runCatching {
            val np = getNetworkPolicyManager() ?: return false
            val m = cachedNetPolicySetUid ?: np.javaClass.getMethod(
                "setUidPolicy",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            ).also { cachedNetPolicySetUid = it }
            m.invoke(np, uid, policyMask)
            val verify = getUidNetPolicyMaskFast(uid)
            verify < 0 || verify == policyMask
        }.getOrDefault(false)
    }

    /**
     * In-process `IPackageManager.setApplicationEnabledSetting(packageName, newState, flags, userId, callingPackage)`.
     */
    fun setApplicationEnabledSettingFast(packageName: String, userId: Int, enabledState: Int): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) return false
        if (enabledState !in 0..4) return false
        val pm = getPackageManager() ?: return false
        val m = runCatching {
            cachedPmSetAppEnabled ?: pm.javaClass.getMethod(
                "setApplicationEnabledSetting",
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java
            ).also { cachedPmSetAppEnabled = it }
        }.getOrNull() ?: return false
        // Android 14/15 PackageManagerService validates callingPackage against Binder.getCallingUid():
        // uid 2000 owns "com.android.shell", whereas uid 0 must pass null / "root" (passing "com.android.shell" as uid 0 throws SecurityException).
        val callerCandidates = if (Process.myUid() == 2000) {
            listOf<String?>("com.android.shell")
        } else {
            listOf<String?>(null, "root", "com.android.shell")
        }
        for (caller in callerCandidates) {
            val ok = runCatching {
                m.invoke(pm, packageName, enabledState, 0, userId, caller)
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    /**
     * Ported from Swift Backup's Android 13–15 SMS/MMS/CallLog restricted-settings allowlister:
     * Unlocks Enhanced Confirmation Mode (`ACCESS_RESTRICTED_SETTINGS` / op 119) and grants
     * SMS + CallLog runtime permissions and `WRITE_SMS` AppOps so telephony restores never fail
     * silently on Android 13, 14, or 15.
     */
    fun ensureSmsPermissionAllowlisted(packageName: String, userId: Int = 0): Boolean {
        if (!RevSecurityGuards.isValidPackageName(packageName) || userId < 0 || userId > 9999) return false
        val uid = resolvePackageUidFast(packageName, userId).let { fastUid ->
            if (fastUid > 0) fastUid else RevDaemonSystemOps.queryPackageState(packageName, userId).optInt("uid", -1)
        }
        var anyApplied = false

        // 1. Allowlist Android 13+ Restricted Settings (ECM) first
        if (Build.VERSION.SDK_INT >= 33) {
            val ecmOk = if (uid > 0) {
                setAppOpCodeFast(packageName, uid, OP_ACCESS_RESTRICTED_SETTINGS, AppOpsManager.MODE_ALLOWED)
            } else false
            if (!ecmOk) {
                val r = RevDaemonSystemOps.runFixedProcess(
                    listOf("appops", "set", "--user", userId.toString(), packageName, "ACCESS_RESTRICTED_SETTINGS", "allow"),
                    6
                )
                if (r.first == 0) anyApplied = true
            } else {
                anyApplied = true
            }
        }

        // 2. Grant SMS & CallLog runtime permissions
        for (perm in smsAndCallLogPermissions) {
            if (grantRuntimePermissionFast(packageName, perm, userId)) {
                anyApplied = true
            } else {
                val r = RevDaemonSystemOps.runFixedProcess(
                    listOf("pm", "grant", "--user", userId.toString(), packageName, perm),
                    6
                )
                if (r.first == 0) anyApplied = true
            }
        }

        // 3. Set SMS & CallLog AppOps (especially WRITE_SMS, which has no runtime permission!) to allow
        for (op in smsAndCallLogAppOps) {
            val opCode = resolveAppOpCode(op)
            val fastOk = if (uid > 0 && opCode >= 0) {
                setAppOpCodeFast(packageName, uid, opCode, AppOpsManager.MODE_ALLOWED)
            } else false
            if (fastOk) {
                anyApplied = true
            } else {
                val r = RevDaemonSystemOps.runFixedProcess(
                    listOf("appops", "set", "--user", userId.toString(), packageName, op, "allow"),
                    6
                )
                if (r.first == 0) anyApplied = true
            }
        }
        // 4. Android 15+ READ_RESTRICTED_MESSAGES (--uid mode, matching Swift uw6.java)
        // Ensures OTP & restricted SMS rows are not silently hidden by TelephonyProvider.
        if (Build.VERSION.SDK_INT >= 35) {
            val rrmCode = resolveAppOpCode("READ_RESTRICTED_MESSAGES")
            val rrmFastOk = if (uid > 0 && rrmCode >= 0) {
                setAppOpCodeFast(packageName, uid, rrmCode, AppOpsManager.MODE_ALLOWED, uidModeOnly = true)
            } else false
            if (rrmFastOk) {
                anyApplied = true
            } else {
                val r = RevDaemonSystemOps.runFixedProcess(
                    listOf("cmd", "appops", "set", "--user", userId.toString(), "--uid", packageName, "READ_RESTRICTED_MESSAGES", "allow"),
                    6
                )
                if (r.first == 0) anyApplied = true
            }
        }
        return anyApplied
    }

    /**
     * Checks whether Google Play Protect / Package Verifier is configured to block or stall
     * silent ADB/Shizuku session installs (`verifier_verify_adb_installs=1` & `package_verifier_enable=1`).
     */
    fun inspectInstallVerifierState(): JSONObject {
        val settingsGlobal = File("/data/system/users/0/settings_global.xml")
        var verifierEnable = -1
        var verifyAdb = -1
        if (settingsGlobal.exists() && settingsGlobal.canRead()) {
            // Fast direct check when plain XML; fallback to `settings get global` when ABX binary XML
            val headBytes = runCatching {
                settingsGlobal.inputStream().use { inp ->
                    val b = ByteArray(16)
                    val n = inp.read(b)
                    if (n > 0) b.copyOf(n) else ByteArray(0)
                }
            }.getOrDefault(ByteArray(0))
            val isAbx = headBytes.size >= 4 &&
                headBytes[0] == 'A'.code.toByte() &&
                headBytes[1] == 'B'.code.toByte() &&
                headBytes[2] == 'X'.code.toByte()
            if (!isAbx) {
                val text = runCatching { settingsGlobal.readText() }.getOrDefault("")
                Regex("""name="package_verifier_enable"[^>]*value="(\d+)"""").find(text)?.groupValues?.get(1)?.toIntOrNull()?.let {
                    verifierEnable = it
                }
                Regex("""name="verifier_verify_adb_installs"[^>]*value="(\d+)"""").find(text)?.groupValues?.get(1)?.toIntOrNull()?.let {
                    verifyAdb = it
                }
            }
        }
        if (verifierEnable < 0) {
            verifierEnable = RevDaemonSystemOps.getSystemSetting("global", "package_verifier_enable")
                .optString("value", "1").trim().toIntOrNull() ?: 1
        }
        if (verifyAdb < 0) {
            verifyAdb = RevDaemonSystemOps.getSystemSetting("global", "verifier_verify_adb_installs")
                .optString("value", "0").trim().toIntOrNull() ?: 0
        }
        val mayStall = verifierEnable == 1 && verifyAdb == 1
        return JSONObject()
            .put("ok", true)
            .put("package_verifier_enable", verifierEnable)
            .put("verifier_verify_adb_installs", verifyAdb)
            .put("may_stall_batch_installs", mayStall)
    }
}
