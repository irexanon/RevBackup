package com.revbackup.core.daemon

import android.app.AppOpsManager
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.IBinder
import com.revbackup.core.security.RevSecurityGuards
import org.json.JSONObject
import java.io.File
import java.lang.reflect.Method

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
            val appInfo: ApplicationInfo? = if (Build.VERSION.SDK_INT >= 33) {
                val m = cachedPmGetAppInfoLong ?: runCatching {
                    pm.javaClass.getMethod(
                        "getApplicationInfo",
                        String::class.java,
                        Long::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    ).also { cachedPmGetAppInfoLong = it }
                }.getOrNull()
                if (m != null) {
                    m.invoke(pm, packageName, matchUninstalled.toLong(), userId) as? ApplicationInfo
                } else {
                    val mInt = cachedPmGetAppInfoInt ?: pm.javaClass.getMethod(
                        "getApplicationInfo",
                        String::class.java,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    ).also { cachedPmGetAppInfoInt = it }
                    mInt.invoke(pm, packageName, matchUninstalled, userId) as? ApplicationInfo
                }
            } else {
                val mInt = cachedPmGetAppInfoInt ?: pm.javaClass.getMethod(
                    "getApplicationInfo",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                ).also { cachedPmGetAppInfoInt = it }
                mInt.invoke(pm, packageName, matchUninstalled, userId) as? ApplicationInfo
            }

            if (appInfo == null) {
                JSONObject()
                    .put("ok", true)
                    .put("installed", false)
                    .put("hidden", false)
                    .put("uid", -1)
            } else {
                val isInstalled = (appInfo.flags and FLAG_INSTALLED) != 0 && File(appInfo.sourceDir.orEmpty()).exists()
                JSONObject()
                    .put("ok", true)
                    .put("installed", isInstalled)
                    .put("hidden", !isInstalled && appInfo.uid > 0)
                    .put("enabled", appInfo.enabled)
                    .put("uid", appInfo.uid)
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
        return runCatching {
            val pm = getPackageManager() ?: return false
            val m = cachedPmSetAppEnabled ?: pm.javaClass.getMethod(
                "setApplicationEnabledSetting",
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                String::class.java
            ).also { cachedPmSetAppEnabled = it }
            m.invoke(pm, packageName, enabledState, 0, userId, "com.android.shell")
            true
        }.getOrDefault(false)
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
