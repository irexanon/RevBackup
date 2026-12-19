package com.revbackup.core.privilege

import android.content.Context
import android.os.Build
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.model.RootBackend
import com.revbackup.core.model.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * User-selected privilege preference stored in DataStore.
 */
enum class PrivilegeAccessPreference(val prefKey: String, val displayName: String) {
    AUTO("auto", "Auto (Recommended)"),
    ROOT("root", "Root"),
    SHIZUKU("shizuku", "Shizuku"),
    LOCAL("local", "Local (No Root)");

    companion object {
        fun fromKey(raw: String?): PrivilegeAccessPreference {
            return when (raw?.trim()?.lowercase()) {
                "local", "standard" -> LOCAL
                "root" -> ROOT
                "shizuku" -> SHIZUKU
                "auto", null, "" -> AUTO
                else -> AUTO
            }
        }
    }
}

data class PrivilegeState(
    val preferredMode: PrivilegeAccessPreference = PrivilegeAccessPreference.AUTO,
    val activeMode: PrivilegeMode = PrivilegeMode.STANDARD,
    val rootBackend: RootBackend = RootBackend.NONE,
    val shizukuStatus: ShizukuStatus = ShizukuStatus(),
    val activeDaemonBackend: RevDaemonClient.Backend? = null,
    val rootBinaryDenied: Boolean = false,
    val resolvedSuPath: String = "",
    val lastProbedAtMs: Long = 0L
) {
    val isRootActive: Boolean get() = activeMode == PrivilegeMode.ROOT
    val isShizukuActive: Boolean get() = activeMode == PrivilegeMode.SHIZUKU
}

/**
 * Single authoritative privilege & daemon coordinator.
 *
 * Keeps a warm cached state (with 15s TTL unless force-refreshed or preference changes)
 * so operations do not re-spawn `su -c id` on every backup/restore call.
 */
object PrivilegeManager {
    private const val PROBE_CACHE_TTL_MS = 15_000L

    private val probeMutex = Mutex()
    private val _state = MutableStateFlow(PrivilegeState())
    val state: StateFlow<PrivilegeState> = _state.asStateFlow()

    @Volatile
    private var preferredMode: PrivilegeAccessPreference = PrivilegeAccessPreference.AUTO

    fun getPreferredMode(): PrivilegeAccessPreference = preferredMode

    fun setPreferredMode(rawKey: String?) {
        setPreferredMode(PrivilegeAccessPreference.fromKey(rawKey))
    }

    fun setPreferredMode(mode: PrivilegeAccessPreference) {
        if (preferredMode != mode) {
            preferredMode = mode
            _state.value = _state.value.copy(
                preferredMode = mode,
                lastProbedAtMs = 0L // invalidate probe cache on mode switch
            )
        }
    }

    fun currentState(): PrivilegeState = _state.value

    suspend fun resolveState(
        context: Context,
        forceRefresh: Boolean = false,
        verifyDaemonPing: Boolean = false
    ): PrivilegeState = probeMutex.withLock {
        val now = System.currentTimeMillis()
        val cached = _state.value
        val modePref = preferredMode
        val liveBound = cached.activeDaemonBackend?.let { RevDaemonClient.isBoundAndAlive(it) } == true
        if (!forceRefresh &&
            cached.lastProbedAtMs > 0L &&
            cached.preferredMode == modePref &&
            (liveBound || (now - cached.lastProbedAtMs) < PROBE_CACHE_TTL_MS) &&
            (!verifyDaemonPing || liveBound || cached.activeDaemonBackend != null || cached.activeMode == PrivilegeMode.STANDARD)
        ) {
            return@withLock cached
        }

        return@withLock withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            val shizukuStatus = ShizukuBridge.probeStatus(appCtx)
            val rootBackend = if (modePref == PrivilegeAccessPreference.LOCAL) {
                RootBackend.NONE
            } else {
                RootShell.probeRootBackend()
            }

            val next = computeState(
                preferred = modePref,
                rootBackend = rootBackend,
                shizukuStatus = shizukuStatus,
                rootDenied = RootShell.lastProbeSawDenied,
                suPath = RootShell.resolvedSuPath,
                nowMs = System.currentTimeMillis()
            )

            // Optionally verify binder daemon is reachable when privilege is active
            val verifiedDaemon = if (verifyDaemonPing && next.activeDaemonBackend != null) {
                if (RevDaemonClient.ping(appCtx, next.activeDaemonBackend) != null) {
                    next.activeDaemonBackend
                } else if (next.activeDaemonBackend == RevDaemonClient.Backend.ROOT &&
                    shizukuStatus.running && shizukuStatus.permissionGranted &&
                    (modePref == PrivilegeAccessPreference.AUTO ||
                        (modePref == PrivilegeAccessPreference.ROOT && (shizukuStatus.uid == 0 || shizukuStatus.privilegeMode.equals("Root", ignoreCase = true))))
                ) {
                    val fb = RevDaemonClient.Backend.SHIZUKU
                    if (RevDaemonClient.ping(appCtx, fb) != null) fb else null
                } else {
                    null
                }
            } else {
                next.activeDaemonBackend
            }

            val finalState = next.copy(activeDaemonBackend = verifiedDaemon)
            _state.value = finalState
            finalState
        }
    }

    fun computeState(
        preferred: PrivilegeAccessPreference,
        rootBackend: RootBackend,
        shizukuStatus: ShizukuStatus,
        rootDenied: Boolean = false,
        suPath: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): PrivilegeState {
        val shizukuReady = shizukuStatus.running && shizukuStatus.permissionGranted
        val shizukuIsRoot = shizukuStatus.uid == 0 ||
            shizukuStatus.privilegeMode.equals("Root", ignoreCase = true)

        val (activeMode, daemonBackend) = when (preferred) {
            PrivilegeAccessPreference.LOCAL -> PrivilegeMode.STANDARD to null
            PrivilegeAccessPreference.ROOT -> {
                when {
                    rootBackend != RootBackend.NONE -> PrivilegeMode.ROOT to RevDaemonClient.Backend.ROOT
                    shizukuReady && shizukuIsRoot -> PrivilegeMode.ROOT to RevDaemonClient.Backend.SHIZUKU
                    else -> PrivilegeMode.STANDARD to null
                }
            }
            PrivilegeAccessPreference.SHIZUKU -> {
                when {
                    shizukuReady && shizukuIsRoot -> PrivilegeMode.ROOT to RevDaemonClient.Backend.SHIZUKU
                    shizukuReady -> PrivilegeMode.SHIZUKU to RevDaemonClient.Backend.SHIZUKU
                    else -> PrivilegeMode.STANDARD to null
                }
            }
            PrivilegeAccessPreference.AUTO -> {
                when {
                    rootBackend != RootBackend.NONE -> PrivilegeMode.ROOT to RevDaemonClient.Backend.ROOT
                    shizukuReady && shizukuIsRoot -> PrivilegeMode.ROOT to RevDaemonClient.Backend.SHIZUKU
                    shizukuReady -> PrivilegeMode.SHIZUKU to RevDaemonClient.Backend.SHIZUKU
                    else -> PrivilegeMode.STANDARD to null
                }
            }
        }

        return PrivilegeState(
            preferredMode = preferred,
            activeMode = activeMode,
            rootBackend = rootBackend,
            shizukuStatus = shizukuStatus,
            activeDaemonBackend = daemonBackend,
            rootBinaryDenied = rootDenied,
            resolvedSuPath = suPath,
            lastProbedAtMs = nowMs
        )
    }

    fun providerForState(
        context: Context,
        state: PrivilegeState = _state.value,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): PrivilegeProvider = when (state.activeMode) {
        PrivilegeMode.ROOT -> RootPrivilegeProvider(context)
        PrivilegeMode.SHIZUKU -> ShizukuPrivilegeProvider(context)
        PrivilegeMode.STANDARD -> StandardPrivilegeProvider(sdkInt)
    }

    suspend fun resolveProviderAndBackend(
        context: Context,
        forceRefresh: Boolean = false,
        verifyDaemonPing: Boolean = true
    ): Pair<PrivilegeProvider, RevDaemonClient.Backend?> {
        val st = resolveState(context, forceRefresh = forceRefresh, verifyDaemonPing = verifyDaemonPing)
        return providerForState(context, st) to st.activeDaemonBackend
    }

    suspend fun resolveDaemonBackend(
        context: Context,
        forceRefresh: Boolean = false
    ): RevDaemonClient.Backend? {
        val st = resolveState(context, forceRefresh = forceRefresh, verifyDaemonPing = true)
        return st.activeDaemonBackend
    }
}
