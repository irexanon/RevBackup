package com.revbackup.app.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import com.revbackup.core.model.BackupPreset
import com.revbackup.app.ui.theme.AppThemeStyle
import com.revbackup.app.ui.theme.ThemePreference
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.revBackupDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "rev_backup_ui_prefs",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

enum class AppSwipeAction(val label: String) {
    NONE("None"),
    LAUNCH("Launch"),
    ENABLE_DISABLE("Enable/Disable apps"),
    UNINSTALL("Uninstall"),
    FORCE_STOP("Force stop"),
    PLAY_STORE("Play store"),
    CLEAR_DATA("Clear data"),
    APP_INFO("App info"),
    SHARE_APK("Share APK"),
    BACKUP("Backup"),
    RESTORE("Restore"),
    LABELS("Labels"),
    FAVORITE("Favorite"),
    DETAILS("Details");

    companion object {
        fun fromNameOrDefault(name: String, fallback: AppSwipeAction): AppSwipeAction =
            entries.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) } ?: fallback
    }
}

data class CustomAppLabel(
    val id: String,
    val name: String,
    val colorHex: Long = 0xFF1F9A58L
)

data class UiPreferences(
    val theme: ThemePreference = ThemePreference.DARK,
    val themeStyle: AppThemeStyle = AppThemeStyle.REVWIND,
    val dynamicColor: Boolean = false,
    val amoledBlack: Boolean = false,
    val notificationSounds: Boolean = true,
    val onboardingCompleted: Boolean = false,
    val preferredAccessMode: String = "auto", // "auto" | "local" | "root" | "shizuku"
    val showSystemAppsByDefault: Boolean = false,
    val customSafTreeUri: String = "",
    val susfsHintDismissed: Boolean = false,
    val backupPresets: List<BackupPreset> = defaultBackupPresets(),
    val appTags: Map<String, List<String>> = emptyMap(),
    val customLabels: List<CustomAppLabel> = emptyList(),
    // Per-category backup settings (Messages, Call logs, Folders)
    val messagesIncludeMms: Boolean = true,
    val messagesIncludeRcs: Boolean = true,
    val messagesPortableJson: Boolean = true,
    val messagesMaxCount: Int = 0, // 0 = all
    val messagesMaxBackups: Int = 0, // 0 = no limit
    val messagesEncrypt: Boolean = false,
    val callLogsMaxCount: Int = 0, // 0 = all
    val callLogsMaxBackups: Int = 0, // 0 = no limit
    val callLogsIncludeBlocked: Boolean = true,
    val callLogsEncrypt: Boolean = false,
    val foldersIncludeHidden: Boolean = false,
    val foldersSkipCache: Boolean = true,
    val foldersPreserveTimestamps: Boolean = true,
    val foldersEncrypt: Boolean = false,
    val autoCloudUpload: Boolean = false,
    val autoCloudWifiOnly: Boolean = true,
    val folderBookmarks: List<com.revbackup.core.model.FolderBookmark> = emptyList(),
    // v2.6.0 UX preferences
    val compactStorageInfo: Boolean = false,
    val wifiBatchNoticeDismissed: Boolean = false,
    val suppressIncompleteMessagesReminder: Boolean = false,
    val leftSwipeActions: List<AppSwipeAction> = listOf(AppSwipeAction.BACKUP, AppSwipeAction.LABELS),
    val rightSwipeActions: List<AppSwipeAction> = listOf(AppSwipeAction.RESTORE, AppSwipeAction.FAVORITE),
    val reduceMotion: Boolean = false,
    val hapticsEnabled: Boolean = true,
    val pinnedQuickActions: Set<String> = emptySet(),
    val loaded: Boolean = false
)

fun defaultBackupPresets(): List<BackupPreset> = listOf(
    BackupPreset(
        id = "preset_full",
        name = "Full App + Data",
        items = listOf("apk", "data", "data_de", "permissions")
    ),
    BackupPreset(
        id = "preset_game",
        name = "Game (APK + Data + OBB)",
        items = listOf("apk", "data", "external", "obb", "media", "permissions")
    ),
    BackupPreset(
        id = "preset_apk",
        name = "APK Installer Only",
        items = listOf("apk")
    )
)

class AppPreferencesRepository(private val context: Context) {

    private object Keys {
        val THEME = stringPreferencesKey("theme_preference")
        val THEME_STYLE = stringPreferencesKey("theme_style")
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val AMOLED_BLACK = booleanPreferencesKey("amoled_black")
        val NOTIFICATION_SOUNDS = booleanPreferencesKey("notification_sounds")
        val ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        val PREFERRED_ACCESS_MODE = stringPreferencesKey("preferred_access_mode")
        val SHOW_SYSTEM_APPS = booleanPreferencesKey("show_system_apps")
        val SAF_TREE_URI = stringPreferencesKey("saf_tree_uri")
        val SUSFS_HINT_DISMISSED = booleanPreferencesKey("susfs_hint_dismissed")
        val BACKUP_PRESETS_JSON = stringPreferencesKey("backup_presets_json")
        val APP_TAGS_JSON = stringPreferencesKey("app_tags_json")
        val CUSTOM_APP_LABELS_JSON = stringPreferencesKey("custom_app_labels_json")
        val MSG_INCLUDE_MMS = booleanPreferencesKey("msg_include_mms")
        val MSG_INCLUDE_RCS = booleanPreferencesKey("msg_include_rcs")
        val MSG_PORTABLE_JSON = booleanPreferencesKey("msg_portable_json")
        val MSG_MAX_COUNT = intPreferencesKey("msg_max_count")
        val MSG_MAX_BACKUPS = intPreferencesKey("msg_max_backups")
        val MSG_ENCRYPT = booleanPreferencesKey("msg_encrypt")
        val CALL_MAX_COUNT = intPreferencesKey("call_max_count")
        val CALL_MAX_BACKUPS = intPreferencesKey("call_max_backups")
        val CALL_INCLUDE_BLOCKED = booleanPreferencesKey("call_include_blocked")
        val CALL_ENCRYPT = booleanPreferencesKey("call_encrypt")
        val FOLDER_INCLUDE_HIDDEN = booleanPreferencesKey("folder_include_hidden")
        val FOLDER_SKIP_CACHE = booleanPreferencesKey("folder_skip_cache")
        val FOLDER_PRESERVE_TS = booleanPreferencesKey("folder_preserve_ts")
        val FOLDER_ENCRYPT = booleanPreferencesKey("folder_encrypt")
        val AUTO_CLOUD_UPLOAD = booleanPreferencesKey("auto_cloud_upload")
        val AUTO_CLOUD_WIFI_ONLY = booleanPreferencesKey("auto_cloud_wifi_only")
        val FOLDER_BOOKMARKS_JSON = stringPreferencesKey("folder_bookmarks_json")
        val COMPACT_STORAGE_INFO = booleanPreferencesKey("compact_storage_info")
        val WIFI_BATCH_NOTICE_DISMISSED = booleanPreferencesKey("wifi_batch_notice_dismissed")
        val SUPPRESS_INCOMPLETE_MSG_REMINDER = booleanPreferencesKey("suppress_incomplete_msg_reminder")
        val LEFT_SWIPE_ACTIONS = stringPreferencesKey("left_swipe_actions")
        val RIGHT_SWIPE_ACTIONS = stringPreferencesKey("right_swipe_actions")
        val REDUCE_MOTION = booleanPreferencesKey("reduce_motion")
        val HAPTICS_ENABLED = booleanPreferencesKey("haptics_enabled")
        val PINNED_QUICK_ACTIONS = stringPreferencesKey("pinned_quick_actions")
    }

    val preferencesFlow: Flow<UiPreferences> = context.revBackupDataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
        val themeName = prefs[Keys.THEME] ?: ThemePreference.DARK.name
        val styleName = prefs[Keys.THEME_STYLE] ?: AppThemeStyle.REVWIND.name
        val presets = prefs[Keys.BACKUP_PRESETS_JSON]?.let(::decodePresets) ?: defaultBackupPresets()
        val tags = prefs[Keys.APP_TAGS_JSON]?.let(::decodeAppTags) ?: emptyMap()
        val customLabels = prefs[Keys.CUSTOM_APP_LABELS_JSON]?.let(::decodeCustomLabels) ?: emptyList()
        val bookmarks = prefs[Keys.FOLDER_BOOKMARKS_JSON]?.let(::decodeFolderBookmarks) ?: emptyList()
        val leftSwipes = prefs[Keys.LEFT_SWIPE_ACTIONS]?.let { decodeSwipeActions(it, listOf(AppSwipeAction.BACKUP, AppSwipeAction.LABELS)) }
            ?: listOf(AppSwipeAction.BACKUP, AppSwipeAction.LABELS)
        val rightSwipes = prefs[Keys.RIGHT_SWIPE_ACTIONS]?.let { decodeSwipeActions(it, listOf(AppSwipeAction.RESTORE, AppSwipeAction.FAVORITE)) }
            ?: listOf(AppSwipeAction.RESTORE, AppSwipeAction.FAVORITE)
        UiPreferences(
            theme = runCatching { ThemePreference.valueOf(themeName) }.getOrDefault(ThemePreference.DARK),
            themeStyle = runCatching { AppThemeStyle.valueOf(styleName) }.getOrDefault(AppThemeStyle.REVWIND),
            dynamicColor = prefs[Keys.DYNAMIC_COLOR] ?: false,
            amoledBlack = prefs[Keys.AMOLED_BLACK] ?: false,
            notificationSounds = prefs[Keys.NOTIFICATION_SOUNDS] ?: true,
            onboardingCompleted = prefs[Keys.ONBOARDING_COMPLETED] ?: false,
            preferredAccessMode = normalizeAccessMode(prefs[Keys.PREFERRED_ACCESS_MODE]),
            showSystemAppsByDefault = prefs[Keys.SHOW_SYSTEM_APPS] ?: false,
            customSafTreeUri = prefs[Keys.SAF_TREE_URI] ?: "",
            susfsHintDismissed = prefs[Keys.SUSFS_HINT_DISMISSED] ?: false,
            backupPresets = presets,
            appTags = tags,
            customLabels = customLabels,
            messagesIncludeMms = prefs[Keys.MSG_INCLUDE_MMS] ?: true,
            messagesIncludeRcs = prefs[Keys.MSG_INCLUDE_RCS] ?: true,
            messagesPortableJson = prefs[Keys.MSG_PORTABLE_JSON] ?: true,
            messagesMaxCount = prefs[Keys.MSG_MAX_COUNT] ?: 0,
            messagesMaxBackups = prefs[Keys.MSG_MAX_BACKUPS] ?: 0,
            messagesEncrypt = prefs[Keys.MSG_ENCRYPT] ?: false,
            callLogsMaxCount = prefs[Keys.CALL_MAX_COUNT] ?: 0,
            callLogsMaxBackups = prefs[Keys.CALL_MAX_BACKUPS] ?: 0,
            callLogsIncludeBlocked = prefs[Keys.CALL_INCLUDE_BLOCKED] ?: true,
            callLogsEncrypt = prefs[Keys.CALL_ENCRYPT] ?: false,
            foldersIncludeHidden = prefs[Keys.FOLDER_INCLUDE_HIDDEN] ?: false,
            foldersSkipCache = prefs[Keys.FOLDER_SKIP_CACHE] ?: true,
            foldersPreserveTimestamps = prefs[Keys.FOLDER_PRESERVE_TS] ?: true,
            foldersEncrypt = prefs[Keys.FOLDER_ENCRYPT] ?: false,
            autoCloudUpload = prefs[Keys.AUTO_CLOUD_UPLOAD] ?: false,
            autoCloudWifiOnly = prefs[Keys.AUTO_CLOUD_WIFI_ONLY] ?: true,
            folderBookmarks = bookmarks,
            compactStorageInfo = prefs[Keys.COMPACT_STORAGE_INFO] ?: false,
            wifiBatchNoticeDismissed = prefs[Keys.WIFI_BATCH_NOTICE_DISMISSED] ?: false,
            suppressIncompleteMessagesReminder = prefs[Keys.SUPPRESS_INCOMPLETE_MSG_REMINDER] ?: false,
            leftSwipeActions = leftSwipes,
            rightSwipeActions = rightSwipes,
            reduceMotion = prefs[Keys.REDUCE_MOTION] ?: false,
            hapticsEnabled = prefs[Keys.HAPTICS_ENABLED] ?: true,
            pinnedQuickActions = prefs[Keys.PINNED_QUICK_ACTIONS]
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotBlank() }
                ?.toSet()
                ?: emptySet(),
            loaded = true
        )
    }

    suspend fun setTheme(theme: ThemePreference) {
        context.revBackupDataStore.edit { it[Keys.THEME] = theme.name }
    }

    suspend fun setThemeStyle(style: AppThemeStyle) {
        context.revBackupDataStore.edit {
            it[Keys.THEME_STYLE] = style.name
            it[Keys.DYNAMIC_COLOR] = false
        }
    }

    suspend fun setDynamicColor(enabled: Boolean) {
        context.revBackupDataStore.edit { it[Keys.DYNAMIC_COLOR] = enabled }
    }

    suspend fun setAmoledBlack(enabled: Boolean) {
        context.revBackupDataStore.edit { it[Keys.AMOLED_BLACK] = enabled }
    }

    suspend fun setNotificationSounds(enabled: Boolean) {
        context.revBackupDataStore.edit { it[Keys.NOTIFICATION_SOUNDS] = enabled }
    }

    private fun normalizeAccessMode(raw: String?): String = when (raw?.trim()?.lowercase()) {
        "standard", "local" -> "local"
        "root" -> "root"
        "shizuku" -> "shizuku"
        "auto", null, "" -> "auto"
        else -> "auto"
    }

    suspend fun completeOnboarding(accessMode: String) {
        val norm = normalizeAccessMode(accessMode)
        context.revBackupDataStore.edit {
            it[Keys.ONBOARDING_COMPLETED] = true
            it[Keys.PREFERRED_ACCESS_MODE] = norm
        }
    }

    suspend fun setSusfsHintDismissed(dismissed: Boolean) {
        context.revBackupDataStore.edit { it[Keys.SUSFS_HINT_DISMISSED] = dismissed }
    }

    suspend fun setCompactStorageInfo(compact: Boolean) {
        context.revBackupDataStore.edit { it[Keys.COMPACT_STORAGE_INFO] = compact }
    }

    suspend fun setWifiBatchNoticeDismissed(dismissed: Boolean) {
        context.revBackupDataStore.edit { it[Keys.WIFI_BATCH_NOTICE_DISMISSED] = dismissed }
    }

    suspend fun setSuppressIncompleteMessagesReminder(suppressed: Boolean) {
        context.revBackupDataStore.edit { it[Keys.SUPPRESS_INCOMPLETE_MSG_REMINDER] = suppressed }
    }

    suspend fun setSwipeActions(left: List<AppSwipeAction>, right: List<AppSwipeAction>) {
        context.revBackupDataStore.edit {
            it[Keys.LEFT_SWIPE_ACTIONS] = left.take(2).joinToString(",") { a -> a.name }
            it[Keys.RIGHT_SWIPE_ACTIONS] = right.take(2).joinToString(",") { a -> a.name }
        }
    }

    suspend fun setReduceMotion(enabled: Boolean) {
        context.revBackupDataStore.edit { it[Keys.REDUCE_MOTION] = enabled }
    }

    suspend fun setHapticsEnabled(enabled: Boolean) {
        context.revBackupDataStore.edit { it[Keys.HAPTICS_ENABLED] = enabled }
    }

    suspend fun togglePinnedQuickAction(key: String): Boolean {
        var nowPinned = false
        context.revBackupDataStore.edit { prefs ->
            val current = prefs[Keys.PINNED_QUICK_ACTIONS]
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotBlank() }
                ?.toMutableSet()
                ?: mutableSetOf()
            nowPinned = if (current.contains(key)) {
                current.remove(key)
                false
            } else {
                current.add(key)
                true
            }
            prefs[Keys.PINNED_QUICK_ACTIONS] = current.joinToString(",")
        }
        return nowPinned
    }

    private fun decodeSwipeActions(raw: String, fallback: List<AppSwipeAction>): List<AppSwipeAction> {
        val parsed = raw.split(",").mapNotNull { token ->
            val t = token.trim()
            if (t.isBlank()) null else AppSwipeAction.fromNameOrDefault(t, AppSwipeAction.NONE)
        }.take(2)
        return parsed.ifEmpty { fallback }
    }

    suspend fun saveBackupPresets(presets: List<BackupPreset>) {
        context.revBackupDataStore.edit { it[Keys.BACKUP_PRESETS_JSON] = encodePresets(presets) }
    }

    suspend fun saveAppTags(tags: Map<String, List<String>>) {
        context.revBackupDataStore.edit { it[Keys.APP_TAGS_JSON] = encodeAppTags(tags) }
    }

    suspend fun setShowSystemAppsByDefault(enabled: Boolean) {
        context.revBackupDataStore.edit { it[Keys.SHOW_SYSTEM_APPS] = enabled }
    }

    suspend fun saveCustomLabels(labels: List<CustomAppLabel>) {
        context.revBackupDataStore.edit { it[Keys.CUSTOM_APP_LABELS_JSON] = encodeCustomLabels(labels) }
    }

    suspend fun upsertCustomLabel(label: CustomAppLabel, previousName: String? = null) {
        context.revBackupDataStore.edit { prefs ->
            val current = prefs[Keys.CUSTOM_APP_LABELS_JSON]?.let(::decodeCustomLabels)?.toMutableList() ?: mutableListOf()
            val idx = current.indexOfFirst { it.id == label.id }
            if (idx >= 0) current[idx] = label else current.add(label)
            prefs[Keys.CUSTOM_APP_LABELS_JSON] = encodeCustomLabels(current.take(100))
            if (!previousName.isNullOrBlank() && !previousName.equals(label.name, ignoreCase = false)) {
                val tags = prefs[Keys.APP_TAGS_JSON]?.let(::decodeAppTags)?.toMutableMap() ?: mutableMapOf()
                var changed = false
                tags.keys.toList().forEach { pkg ->
                    val list = tags[pkg].orEmpty()
                    if (list.any { it.equals(previousName, ignoreCase = true) }) {
                        tags[pkg] = list.map { if (it.equals(previousName, ignoreCase = true)) label.name else it }.distinct()
                        changed = true
                    }
                }
                if (changed) prefs[Keys.APP_TAGS_JSON] = encodeAppTags(tags)
            }
        }
    }

    suspend fun deleteCustomLabel(labelId: String, fallbackName: String? = null) {
        context.revBackupDataStore.edit { prefs ->
            val current = prefs[Keys.CUSTOM_APP_LABELS_JSON]?.let(::decodeCustomLabels) ?: emptyList()
            val target = current.firstOrNull { it.id == labelId }
                ?: fallbackName?.let { fn -> current.firstOrNull { it.name.equals(fn, ignoreCase = true) } }
            val targetName = target?.name ?: fallbackName?.trim()?.takeIf { it.isNotBlank() }
                ?: labelId.removePrefix("tag_").takeIf { labelId.startsWith("tag_") }
            val next = current.filterNot {
                it.id == labelId || (targetName != null && it.name.equals(targetName, ignoreCase = true))
            }
            prefs[Keys.CUSTOM_APP_LABELS_JSON] = encodeCustomLabels(next)
            if (!targetName.isNullOrBlank()) {
                val tags = prefs[Keys.APP_TAGS_JSON]?.let(::decodeAppTags)?.toMutableMap() ?: mutableMapOf()
                var changed = false
                tags.keys.toList().forEach { pkg ->
                    val filtered = tags[pkg].orEmpty().filterNot { it.equals(targetName, ignoreCase = true) }
                    if (filtered.size != tags[pkg].orEmpty().size) {
                        if (filtered.isEmpty()) tags.remove(pkg) else tags[pkg] = filtered
                        changed = true
                    }
                }
                if (changed) prefs[Keys.APP_TAGS_JSON] = encodeAppTags(tags)
            }
        }
    }

    suspend fun assignAppsToLabel(labelName: String, selectedPackages: Set<String>) {
        val clean = labelName.trim()
        if (clean.isBlank()) return
        context.revBackupDataStore.edit { prefs ->
            val tags = prefs[Keys.APP_TAGS_JSON]?.let(::decodeAppTags)?.toMutableMap() ?: mutableMapOf()
            // Remove label from previously tagged apps not in selectedPackages
            tags.keys.toList().forEach { pkg ->
                if (pkg !in selectedPackages) {
                    val filtered = tags[pkg].orEmpty().filterNot { it.equals(clean, ignoreCase = true) }
                    if (filtered.isEmpty()) tags.remove(pkg) else tags[pkg] = filtered
                }
            }
            // Ensure label exists on all selectedPackages
            selectedPackages.forEach { pkg ->
                val list = tags[pkg].orEmpty().toMutableList()
                if (list.none { it.equals(clean, ignoreCase = true) }) {
                    list.add(clean)
                    tags[pkg] = list
                }
            }
            prefs[Keys.APP_TAGS_JSON] = encodeAppTags(tags)
        }
    }

    suspend fun resetAllPreferences() {
        context.revBackupDataStore.edit { it.clear() }
    }

    suspend fun clearAllCustomLabels() {
        context.revBackupDataStore.edit { prefs ->
            prefs[Keys.CUSTOM_APP_LABELS_JSON] = "[]"
            prefs[Keys.APP_TAGS_JSON] = "{}"
        }
    }

    suspend fun setSafTreeUri(uri: String) {
        context.revBackupDataStore.edit { it[Keys.SAF_TREE_URI] = uri }
    }

    suspend fun setAutoCloudUpload(enabled: Boolean) {
        context.revBackupDataStore.edit { it[Keys.AUTO_CLOUD_UPLOAD] = enabled }
    }

    suspend fun setAutoCloudWifiOnly(enabled: Boolean) {
        context.revBackupDataStore.edit { it[Keys.AUTO_CLOUD_WIFI_ONLY] = enabled }
    }

    suspend fun saveFolderBookmarks(bookmarks: List<com.revbackup.core.model.FolderBookmark>) {
        context.revBackupDataStore.edit { it[Keys.FOLDER_BOOKMARKS_JSON] = encodeFolderBookmarks(bookmarks) }
    }

    suspend fun updateMessagesBackupSettings(
        includeMms: Boolean,
        includeRcs: Boolean,
        portableJson: Boolean,
        maxBackups: Int,
        encrypt: Boolean
    ) {
        context.revBackupDataStore.edit {
            it[Keys.MSG_INCLUDE_MMS] = includeMms
            it[Keys.MSG_INCLUDE_RCS] = includeRcs
            it[Keys.MSG_PORTABLE_JSON] = portableJson
            it[Keys.MSG_MAX_BACKUPS] = maxBackups
            it[Keys.MSG_ENCRYPT] = encrypt
        }
    }

    suspend fun updateCallLogsBackupSettings(
        maxBackups: Int,
        includeBlocked: Boolean,
        encrypt: Boolean
    ) {
        context.revBackupDataStore.edit {
            it[Keys.CALL_MAX_BACKUPS] = maxBackups
            it[Keys.CALL_INCLUDE_BLOCKED] = includeBlocked
            it[Keys.CALL_ENCRYPT] = encrypt
        }
    }

    suspend fun updateFolderBackupSettings(
        includeHidden: Boolean,
        skipCache: Boolean,
        preserveTimestamps: Boolean,
        encrypt: Boolean
    ) {
        context.revBackupDataStore.edit {
            it[Keys.FOLDER_INCLUDE_HIDDEN] = includeHidden
            it[Keys.FOLDER_SKIP_CACHE] = skipCache
            it[Keys.FOLDER_PRESERVE_TS] = preserveTimestamps
            it[Keys.FOLDER_ENCRYPT] = encrypt
        }
    }

    private fun encodePresets(presets: List<BackupPreset>): String {
        val arr = JSONArray()
        presets.forEach { p ->
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("items", JSONArray(p.items))
            )
        }
        return arr.toString()
    }

    private fun decodePresets(raw: String): List<BackupPreset> {
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("name").trim()
                if (name.isBlank()) return@mapNotNull null
                val items = mutableListOf<String>()
                o.optJSONArray("items")?.let { a ->
                    for (j in 0 until a.length()) {
                        val s = a.optString(j).trim()
                        if (s.isNotBlank()) items.add(s)
                    }
                }
                BackupPreset(
                    id = o.optString("id", "preset_$i"),
                    name = name,
                    items = items.ifEmpty { listOf("apk", "data") }
                )
            }
        }.getOrDefault(defaultBackupPresets())
    }

    private fun encodeAppTags(tags: Map<String, List<String>>): String {
        val obj = JSONObject()
        tags.forEach { (pkg, list) ->
            if (list.isNotEmpty()) obj.put(pkg, JSONArray(list))
        }
        return obj.toString()
    }

    private fun decodeAppTags(raw: String): Map<String, List<String>> {
        return runCatching {
            val obj = JSONObject(raw)
            val map = mutableMapOf<String, List<String>>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val pkg = keys.next()
                val arr = obj.optJSONArray(pkg) ?: continue
                val list = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i).trim()
                    if (t.isNotBlank()) list.add(t)
                }
                if (list.isNotEmpty()) map[pkg] = list
            }
            map.toMap()
        }.getOrDefault(emptyMap())
    }

    private fun encodeFolderBookmarks(bookmarks: List<com.revbackup.core.model.FolderBookmark>): String {
        val arr = JSONArray()
        bookmarks.forEach { b ->
            arr.put(
                JSONObject()
                    .put("id", b.id)
                    .put("name", b.name)
                    .put("uriOrPath", b.uriOrPath)
                    .put("isSafUri", b.isSafUri)
                    .put("addedAt", b.addedAt)
            )
        }
        return arr.toString()
    }

    private fun decodeFolderBookmarks(raw: String): List<com.revbackup.core.model.FolderBookmark> {
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val uriOrPath = o.optString("uriOrPath").trim()
                if (uriOrPath.isBlank()) return@mapNotNull null
                com.revbackup.core.model.FolderBookmark(
                    id = o.optString("id", "fb_$i"),
                    name = o.optString("name").ifBlank { uriOrPath.substringAfterLast('/') },
                    uriOrPath = uriOrPath,
                    isSafUri = o.optBoolean("isSafUri", false),
                    addedAt = o.optString("addedAt", "")
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeCustomLabels(labels: List<CustomAppLabel>): String {
        val arr = JSONArray()
        labels.forEach { l ->
            arr.put(
                JSONObject()
                    .put("id", l.id)
                    .put("name", l.name)
                    .put("colorHex", l.colorHex)
            )
        }
        return arr.toString()
    }

    private fun decodeCustomLabels(raw: String): List<CustomAppLabel> {
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("name").trim()
                if (name.isBlank()) return@mapNotNull null
                CustomAppLabel(
                    id = o.optString("id", "lbl_$i"),
                    name = name,
                    colorHex = o.optLong("colorHex", 0xFF1F9A58L)
                )
            }
        }.getOrDefault(emptyList())
    }
}
