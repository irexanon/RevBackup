package com.revbackup.app

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.revbackup.app.data.preferences.AppPreferencesRepository
import com.revbackup.app.service.AppEngineEnvironmentFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Trampoline activity (`excludeFromRecents="true"`) invoked by pinned Home-screen shortcuts
 * for one-tap execution of Schedules, App Label Configs, Quick Actions, or Messages backup.
 */
class ShortcutsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val kind = intent?.getStringExtra(EXTRA_KIND).orEmpty()
        val targetId = intent?.getStringExtra(EXTRA_TARGET_ID).orEmpty()
        val label = intent?.getStringExtra(EXTRA_LABEL).orEmpty().ifBlank { "RevBackup Shortcut" }

        when (kind) {
            KIND_SCHEDULE, KIND_APP_CONFIG, KIND_MESSAGES_BACKUP -> {
                Toast.makeText(applicationContext, "Starting $label…", Toast.LENGTH_SHORT).show()
                val appCtx = applicationContext
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    val prefsRepo = AppPreferencesRepository(appCtx)
                    val engine = AppEngineEnvironmentFactory.getSharedEngine(appCtx, prefsRepo)
                    engine.probeEnvironment(reattachOps = false)
                    val appTags = runCatching { prefsRepo.preferencesFlow.first().appTags }.getOrDefault(emptyMap())
                    when (kind) {
                        KIND_SCHEDULE -> {
                            val jobs = engine.schedules.loadSchedules().getOrNull().orEmpty()
                            val job = jobs.firstOrNull { it.id == targetId }
                            if (job != null) {
                                engine.schedules.runScheduleNow(job, appTags = appTags)
                            }
                        }
                        KIND_APP_CONFIG -> {
                            val cfg = engine.system.loadConfig().getOrNull()
                            val appCfg = cfg?.appLabelConfigs?.firstOrNull { it.id == targetId }
                            if (appCfg != null) {
                                engine.system.runAppLabelConfig(appCfg, appTags = appTags)
                            }
                        }
                        KIND_MESSAGES_BACKUP -> {
                            engine.startBackup(
                                com.revbackup.core.api.EngineBackupRequest.SpecialPhoneData(
                                    categories = listOf("messages")
                                )
                            )
                        }
                    }
                }
                // Bring MainActivity to front so user can watch live operation progress
                startActivity(
                    Intent(this, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        putExtra(EXTRA_OPEN_PROGRESS, true)
                    }
                )
            }
            KIND_QUICK_ACTION -> {
                val isExecutableQuickAction =
                    com.revbackup.core.engine.RevQuickActionsEngine.resolveAppQuickActionId(targetId) != null ||
                        targetId.trim().uppercase().startsWith("ID_")
                if (isExecutableQuickAction) {
                    Toast.makeText(applicationContext, "Starting $label…", Toast.LENGTH_SHORT).show()
                    val appCtx = applicationContext
                    val allowedRaw = intent?.getStringArrayExtra(EXTRA_ALLOWED_APP_TYPES)
                        ?.toSet()
                        ?.takeIf { it.isNotEmpty() }
                        ?: setOf("user")
                    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                        val prefsRepo = AppPreferencesRepository(appCtx)
                        val engine = AppEngineEnvironmentFactory.getSharedEngine(appCtx, prefsRepo)
                        engine.probeEnvironment(reattachOps = false)
                        engine.schedules.runQuickAction(
                            actionKeyOrId = targetId,
                            allowedAppTypes = allowedRaw
                        )
                    }
                    startActivity(
                        Intent(this, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                            putExtra(EXTRA_OPEN_PROGRESS, true)
                        }
                    )
                } else {
                    startActivity(
                        Intent(this, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                            putExtra(EXTRA_SHORTCUT_ACTION, targetId)
                        }
                    )
                }
            }
            else -> {
                startActivity(
                    Intent(this, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    }
                )
            }
        }
        finish()
    }

    companion object {
        const val EXTRA_KIND = "rev_shortcut_kind"
        const val EXTRA_TARGET_ID = "rev_shortcut_target_id"
        const val EXTRA_LABEL = "rev_shortcut_label"
        const val EXTRA_OPEN_PROGRESS = "rev_open_progress"
        const val EXTRA_SHORTCUT_ACTION = "rev_shortcut_action"
        const val EXTRA_ALLOWED_APP_TYPES = "rev_shortcut_allowed_app_types"

        const val KIND_SCHEDULE = "schedule"
        const val KIND_APP_CONFIG = "app_config"
        const val KIND_QUICK_ACTION = "quick_action"
        const val KIND_MESSAGES_BACKUP = "messages_backup"

        fun requestPinShortcut(
            context: Context,
            shortcutId: String,
            shortLabel: String,
            kind: String,
            targetId: String
        ): Boolean {
            if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) return false
            val launchIntent = Intent(context, ShortcutsActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                putExtra(EXTRA_KIND, kind)
                putExtra(EXTRA_TARGET_ID, targetId)
                putExtra(EXTRA_LABEL, shortLabel)
            }
            val info = ShortcutInfoCompat.Builder(context, "rev_${kind}_$shortcutId")
                .setShortLabel(shortLabel.take(25))
                .setLongLabel(shortLabel.take(40))
                .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
                .setIntent(launchIntent)
                .build()
            return ShortcutManagerCompat.requestPinShortcut(context, info, null)
        }
    }
}
