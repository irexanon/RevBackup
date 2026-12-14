package com.revbackup.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.revbackup.app.data.preferences.CustomAppLabel
import com.revbackup.app.ui.components.*
import com.revbackup.core.model.AppEntry
import java.util.UUID

data class AppLanguageOption(
    val tag: String,
    val upperName: String,
    val nativeName: String
)

val REV_LANGUAGE_OPTIONS = listOf(
    AppLanguageOption("", "SYSTEM DEFAULT", "Follow system language"),
    AppLanguageOption("en", "ENGLISH", "English"),
    AppLanguageOption("zh-CN", "CHINESE SIMPLIFIED", "简体中文"),
    AppLanguageOption("zh-TW", "CHINESE TRADITIONAL", "繁體中文"),
    AppLanguageOption("fr", "FRENCH", "français"),
    AppLanguageOption("de", "GERMAN", "Deutsch"),
    AppLanguageOption("el", "GREEK", "Ελληνικά"),
    AppLanguageOption("id", "INDONESIAN", "Indonesia"),
    AppLanguageOption("it", "ITALIAN", "italiano"),
    AppLanguageOption("ja", "JAPANESE", "日本語"),
    AppLanguageOption("ko", "KOREAN", "한국어"),
    AppLanguageOption("es", "SPANISH", "Español"),
    AppLanguageOption("pt", "PORTUGUESE", "Português"),
    AppLanguageOption("ru", "RUSSIAN", "Русский"),
    AppLanguageOption("hi", "HINDI", "हिन्दी"),
    AppLanguageOption("ur", "URDU", "اردو"),
    AppLanguageOption("ar", "ARABIC", "العربية"),
    AppLanguageOption("tr", "TURKISH", "Türkçe")
)

fun displayLanguageName(tag: String): String {
    val clean = tag.trim()
    if (clean.isBlank()) return "English (System)"
    return REV_LANGUAGE_OPTIONS.firstOrNull { it.tag.equals(clean, ignoreCase = true) }?.nativeName ?: clean
}

@Composable
fun LanguageSettingsScreen(
    currentLanguageTag: String,
    onSelectLanguage: (String) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    var showCreditsDialog by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Language",
                onBack = onBack,
                actions = {
                    TextButton(onClick = { showCreditsDialog = true }) {
                        Text(
                            text = "CREDITS",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = cs.primary
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .testTag("language_settings_screen"),
            contentPadding = PaddingValues(bottom = 32.dp)
        ) {
            items(REV_LANGUAGE_OPTIONS, key = { it.tag.ifBlank { "sys" } }) { opt ->
                val selected = currentLanguageTag.equals(opt.tag, ignoreCase = true) ||
                    (currentLanguageTag.isBlank() && opt.tag.isBlank())
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelectLanguage(opt.tag) }
                        .padding(horizontal = 20.dp, vertical = 14.dp)
                        .testTag("language_row_${opt.tag.ifBlank { "system" }}"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    RadioButton(
                        selected = selected,
                        onClick = { onSelectLanguage(opt.tag) },
                        colors = RadioButtonDefaults.colors(
                            selectedColor = cs.primary,
                            unselectedColor = cs.onSurfaceVariant
                        )
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = opt.upperName,
                            style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.6.sp),
                            color = if (selected) cs.primary else cs.onSurfaceVariant,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = opt.nativeName,
                            style = MaterialTheme.typography.titleMedium,
                            color = if (selected) cs.primary else cs.onSurface,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                        )
                    }
                }
                HorizontalDivider(
                    color = cs.outlineVariant.copy(alpha = 0.3f),
                    thickness = 0.5.dp,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }
        }
    }

    if (showCreditsDialog) {
        AlertDialog(
            onDismissRequest = { showCreditsDialog = false },
            title = { Text("Translation credits") },
            text = {
                Text(
                    "RevBackup localization is powered by the Android per-app language engine and community contributors. Select a language to apply immediately.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(onClick = { showCreditsDialog = false }) { Text("Close") }
            }
        )
    }
}

private val LABEL_COLOR_PALETTES: List<List<Long>> = listOf(
    // Red
    listOf(0xFFE53935L, 0xFFFFCDD2L, 0xFFEF9A9AL, 0xFFE57373L, 0xFFEF5350L, 0xFFC62828L, 0xFFB71C1CL),
    // Pink
    listOf(0xFFD81B60L, 0xFFF8BBD0L, 0xFFF48FB1L, 0xFFF06292L, 0xFFEC407AL, 0xFFAD1457L, 0xFF880E4FL),
    // Purple
    listOf(0xFF8E24AAL, 0xFFE1BEE7L, 0xFFCE93D8L, 0xFFBA68C8L, 0xFFAB47BCL, 0xFF6A1B9AL, 0xFF4A148CL),
    // Deep Purple
    listOf(0xFF5E35B1L, 0xFFD1C4E9L, 0xFFB39DDBL, 0xFF9575CDL, 0xFF7E57C2L, 0xFF4527A0L, 0xFF311B92L),
    // Indigo
    listOf(0xFF3949ABL, 0xFFC5CAE9L, 0xFF9FA8DAL, 0xFF7986CBL, 0xFF5C6BC0L, 0xFF283593L, 0xFF1A237EL),
    // Blue
    listOf(0xFF1E88E5L, 0xFFBBDEFBL, 0xFF90CAF9L, 0xFF64B5F6L, 0xFF42A5F5L, 0xFF1565C0L, 0xFF0D47A1L),
    // Teal / Green
    listOf(0xFF1F9A58L, 0xFFC8E6C9L, 0xFFA5D6A7L, 0xFF81C784L, 0xFF66BB6AL, 0xFF2E7D32L, 0xFF1B5E20L),
    // Amber / Orange
    listOf(0xFFFB8C00L, 0xFFFFE0B2L, 0xFFFFCC80L, 0xFFFFB74DL, 0xFFFFA726L, 0xFFEF6C00L, 0xFFE65100L),
    // Brown / Slate
    listOf(0xFF546E7AL, 0xFFCFD8DCL, 0xFFB0BEC5L, 0xFF90A4AEL, 0xFF78909CL, 0xFF37474FL, 0xFF263238L)
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ManageAppLabelsScreen(
    customLabels: List<CustomAppLabel>,
    appTags: Map<String, List<String>>,
    onSaveLabel: (CustomAppLabel, String?) -> Unit,
    onDeleteLabel: (String) -> Unit,
    onDeleteAllLabels: () -> Unit,
    onBack: () -> Unit
) {
    // Merge any ad-hoc tags into display list if not yet registered as CustomAppLabel
    val mergedLabels = remember(customLabels, appTags) {
        val byLower = linkedMapOf<String, CustomAppLabel>()
        customLabels.forEach { byLower[it.name.lowercase()] = it }
        appTags.values.flatten().forEach { tag ->
            val key = tag.trim().lowercase()
            if (key.isNotBlank() && !byLower.containsKey(key)) {
                byLower[key] = CustomAppLabel(id = "tag_$key", name = tag.trim(), colorHex = 0xFF1F9A58L)
            }
        }
        byLower.values.toList()
    }

    var editingLabel by remember { mutableStateOf<CustomAppLabel?>(null) }
    var creatingNew by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var confirmDeleteAll by remember { mutableStateOf(false) }

    if (creatingNew || editingLabel != null) {
        CreateEditLabelScreen(
            initialLabel = editingLabel,
            existingNames = mergedLabels.map { it.name },
            onSave = { saved, oldName ->
                onSaveLabel(saved, oldName)
                creatingNew = false
                editingLabel = null
            },
            onDelete = editingLabel?.let { target ->
                {
                    onDeleteLabel(target.id)
                    editingLabel = null
                }
            },
            onCancel = {
                creatingNew = false
                editingLabel = null
            }
        )
        return
    }

    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Manage app labels",
                subtitle = "${mergedLabels.size} / 100",
                onBack = onBack,
                actions = {
                    IconButton(
                        onClick = { creatingNew = true },
                        enabled = mergedLabels.size < 100
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = "Create new label")
                    }
                    Box {
                        IconButton(onClick = { showOverflowMenu = true }) {
                            Icon(Icons.Rounded.MoreVert, contentDescription = "More options")
                        }
                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Delete all", color = cs.error) },
                                leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, tint = cs.error) },
                                enabled = mergedLabels.isNotEmpty(),
                                onClick = {
                                    showOverflowMenu = false
                                    confirmDeleteAll = true
                                }
                            )
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        if (mergedLabels.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(horizontal = 32.dp)
                    .testTag("manage_labels_empty"),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = cs.primaryContainer.copy(alpha = 0.55f),
                        modifier = Modifier.size(84.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.Label,
                                contentDescription = null,
                                tint = cs.primary,
                                modifier = Modifier.size(38.dp)
                            )
                        }
                    }
                    Text(
                        text = "Create labels and use them to categorize your apps the way you want!",
                        style = MaterialTheme.typography.bodyLarge,
                        color = cs.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Button(
                        onClick = { creatingNew = true },
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(containerColor = cs.primary),
                        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp),
                        modifier = Modifier.testTag("create_new_label_empty_button")
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Create new label", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .testTag("manage_labels_list"),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    mergedLabels.forEach { lbl ->
                        val bg = Color(lbl.colorHex)
                        val contentColor = if (isLightColor(bg)) Color(0xFF121417) else Color.White
                        val count = appTags.values.count { list -> list.any { it.equals(lbl.name, ignoreCase = true) } }
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = bg,
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { editingLabel = lbl }
                                .testTag("label_chip_${lbl.name}")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = if (count > 0) "${lbl.name} ($count)" else lbl.name,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = contentColor
                                )
                                Icon(
                                    imageVector = Icons.Rounded.Edit,
                                    contentDescription = "Edit ${lbl.name}",
                                    tint = contentColor.copy(alpha = 0.9f),
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmDeleteAll) {
        AlertDialog(
            onDismissRequest = { confirmDeleteAll = false },
            title = { Text("Delete all labels?") },
            text = { Text("This removes all custom labels and unassigns them from your apps.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteAllLabels()
                        confirmDeleteAll = false
                    }
                ) { Text("Delete all", color = cs.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteAll = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun CreateEditLabelScreen(
    initialLabel: CustomAppLabel?,
    existingNames: List<String>,
    onSave: (CustomAppLabel, String?) -> Unit,
    onDelete: (() -> Unit)?,
    onCancel: () -> Unit
) {
    BackHandler(onBack = onCancel)
    val cs = MaterialTheme.colorScheme
    var name by remember(initialLabel) { mutableStateOf(initialLabel?.name.orEmpty()) }
    var touched by remember { mutableStateOf(false) }
    val initialColor = initialLabel?.colorHex ?: 0xFFE53935L
    val initialFamilyIndex = remember(initialColor) {
        LABEL_COLOR_PALETTES.indexOfFirst { fam -> fam.any { it == initialColor } }.coerceAtLeast(0)
    }
    var selectedFamilyIdx by remember { mutableIntStateOf(initialFamilyIndex) }
    var selectedColorHex by remember(initialLabel) { mutableLongStateOf(initialColor) }

    val trimmed = name.trim()
    val duplicate = trimmed.isNotBlank() && existingNames.any {
        it.equals(trimmed, ignoreCase = true) && !it.equals(initialLabel?.name, ignoreCase = true)
    }
    val invalid = (touched && trimmed.isBlank()) || trimmed.length > 20 || duplicate
    val previewColor = Color(selectedColorHex)
    val previewContentColor = if (isLightColor(previewColor)) Color(0xFF121417) else Color.White

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = if (initialLabel == null) "Create new label" else "Edit label",
                onBack = onCancel,
                actions = {
                    if (onDelete != null) {
                        IconButton(onClick = onDelete) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete label", tint = cs.error)
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // Centered LABEL PREVIEW
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "LABEL PREVIEW",
                    style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp),
                    color = cs.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold
                )
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = previewColor
                ) {
                    Text(
                        text = trimmed.ifBlank { "---" },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = previewContentColor,
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)
                    )
                }
            }

            // Label name input
            OutlinedTextField(
                value = name,
                onValueChange = {
                    touched = true
                    if (it.length <= 20) name = it
                },
                leadingIcon = { Icon(Icons.Rounded.Label, contentDescription = null) },
                placeholder = { Text("Enter label name") },
                singleLine = true,
                isError = invalid,
                supportingText = {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = when {
                                duplicate -> "Label already exists"
                                invalid -> "Invalid label name"
                                else -> ""
                            },
                            color = if (invalid) cs.error else cs.onSurfaceVariant
                        )
                        Text("${name.length}/20", color = cs.onSurfaceVariant)
                    }
                },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().testTag("label_name_input")
            )

            // Label color 2-row selector
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = cs.surfaceContainerLow,
                border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text(
                        text = "Label color",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    // Row 1: Primary hues
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        LABEL_COLOR_PALETTES.forEachIndexed { idx, shades ->
                            val base = shades.first()
                            val active = idx == selectedFamilyIdx
                            ColorCircleSwatch(
                                colorHex = base,
                                selected = active,
                                onClick = {
                                    selectedFamilyIdx = idx
                                    selectedColorHex = base
                                }
                            )
                        }
                    }
                    // Row 2: Shades of selected hue
                    val shades = LABEL_COLOR_PALETTES.getOrElse(selectedFamilyIdx) { LABEL_COLOR_PALETTES.first() }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        shades.forEach { shadeHex ->
                            ColorCircleSwatch(
                                colorHex = shadeHex,
                                selected = selectedColorHex == shadeHex,
                                onClick = { selectedColorHex = shadeHex }
                            )
                        }
                    }
                }
            }

            // Cancel & Save buttons
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = onCancel,
                    shape = CircleShape,
                    modifier = Modifier.weight(1f).height(48.dp)
                ) {
                    Text("Cancel")
                }
                Button(
                    onClick = {
                        touched = true
                        if (trimmed.isNotBlank() && !duplicate) {
                            val id = initialLabel?.id ?: "lbl_${UUID.randomUUID().toString().take(8)}"
                            onSave(CustomAppLabel(id = id, name = trimmed, colorHex = selectedColorHex), initialLabel?.name)
                        }
                    },
                    enabled = trimmed.isNotBlank() && !duplicate,
                    shape = CircleShape,
                    modifier = Modifier.weight(1f).height(48.dp).testTag("save_label_button")
                ) {
                    Text("Save", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun ColorCircleSwatch(
    colorHex: Long,
    selected: Boolean,
    onClick: () -> Unit
) {
    val color = Color(colorHex)
    val checkTint = if (isLightColor(color)) Color(0xFF121417) else Color.White
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(color)
            .then(
                if (selected) Modifier.border(2.5.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                else Modifier
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (selected) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = "Selected color",
                tint = checkTint,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

fun isLightColor(color: Color): Boolean {
    val luminance = 0.299f * color.red + 0.587f * color.green + 0.114f * color.blue
    return luminance > 0.62f
}

@Composable
fun BlacklistSettingsScreen(
    apps: List<AppEntry>,
    excludedPackages: Set<String>,
    onToggleExcluded: (String) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    var query by remember { mutableStateOf("") }
    val filtered = remember(apps, excludedPackages, query) {
        val q = query.trim()
        apps
            .filter {
                q.isEmpty() ||
                    it.label.contains(q, ignoreCase = true) ||
                    it.packageName.contains(q, ignoreCase = true)
            }
            .sortedWith(
                compareByDescending<AppEntry> { excludedPackages.contains(it.packageName) }
                    .thenBy { it.label.lowercase() }
            )
    }

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Blacklist",
                subtitle = "${excludedPackages.size} excluded from batch backups",
                onBack = onBack
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .testTag("blacklist_settings_screen")
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search apps to hide or exclude") },
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Rounded.Close, "Clear search")
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            )
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(filtered, key = { it.packageName }) { app ->
                    val excluded = excludedPackages.contains(app.packageName)
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (excluded) cs.errorContainer.copy(alpha = 0.25f) else cs.surfaceContainerLow,
                        border = BorderStroke(
                            1.dp,
                            if (excluded) cs.error.copy(alpha = 0.45f) else cs.outlineVariant.copy(alpha = 0.35f)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { onToggleExcluded(app.packageName) }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = app.label,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = app.packageName,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            RevBackupSwitch(
                                checked = excluded,
                                onCheckedChange = { onToggleExcluded(app.packageName) }
                            )
                        }
                    }
                }
            }
        }
    }
}
