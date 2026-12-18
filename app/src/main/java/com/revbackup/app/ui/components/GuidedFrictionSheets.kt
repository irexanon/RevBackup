package com.revbackup.app.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.revbackup.core.model.BackupHealthReport

/**
 * M3 Expressive Guided Friction Bottom Sheets & Contextual Safety Banners:
 * - Default SMS Role Stepper Sheet
 * - Encrypted RCS "Why is this needed?" Explainer Sheet (with 1-tap Root/Shizuku AppOp grant)
 * - Backup Scan Guided Fix Sheet (for incomplete PC/USB copies, missing vault, storage mismatch)
 * - Custom-Location Full Restore Destructive Warning Banner
 * - Android 10+ Wi-Fi Batch Restore Dismissible Notice Card
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DefaultSmsRoleStepperSheet(
    isCurrentlyDefault: Boolean,
    onRequestRole: () -> Unit,
    onContinueRestore: () -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = { BottomSheetDefaults.DragHandle() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.Sms, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text("Guided SMS Restore Handoff", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
            Text(
                "Android only allows the active Default SMS app to write restored messages into the Telephony database.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            StepperRow(1, "Temporarily set RevBackup as Default SMS app", completed = isCurrentlyDefault)
            StepperRow(2, "Restore your backed-up SMS/MMS conversations", completed = false)
            StepperRow(3, "Switch back to your regular messaging app when prompted", completed = false)

            Spacer(Modifier.height(4.dp))
            if (!isCurrentlyDefault) {
                Button(
                    onClick = onRequestRole,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("sms_stepper_set_default")
                ) {
                    Text("Step 1: Set RevBackup as Default SMS")
                }
            } else {
                Button(
                    onClick = onContinueRestore,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("sms_stepper_continue_restore")
                ) {
                    Text("Step 2: Start SMS Restore Now")
                }
            }
            TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                Text("Cancel")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EncryptedRcsExplainerSheet(
    canGrantPrivilegedAppOp: Boolean,
    onGrantAppOp: () -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = { BottomSheetDefaults.DragHandle() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text("Why is this needed for RCS?", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
            Text(
                "Android 13+ restricts access to encrypted RCS chat threads behind the privileged READ_RESTRICTED_MESSAGES AppOp and Google Messages private storage.",
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                "Standard SMS/MMS backups work without root. To include restricted or RCS messages on rooted or Shizuku-enabled devices, RevBackup can grant the restricted AppOp automatically.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (canGrantPrivilegedAppOp) {
                Button(
                    onClick = {
                        onGrantAppOp()
                        onDismiss()
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("rcs_explainer_grant_appop")
                ) {
                    Icon(Icons.Rounded.VerifiedUser, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Grant Restricted Messages AppOp")
                }
            }
            TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                Text("Got it")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupScanGuidedFixSheet(
    report: BackupHealthReport,
    onOpenStorageLocation: () -> Unit,
    onCopyReport: () -> Unit,
    onShareReport: () -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        dragHandle = { BottomSheetDefaults.DragHandle() }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.BuildCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text("Guided Backup Recovery", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
            Text(
                "RevBackup found folder or integrity warnings (Health Score ${report.score}/100). Follow these quick steps:",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            StepperRow(1, "If you copied backups from a PC or USB drive, verify the entire RevBackup folder finished copying (including manifest.json files).", completed = false)
            StepperRow(2, "Check Backup Storage Location and ensure All Files Access is granted.", completed = false)
            StepperRow(3, "Remove incomplete snapshot folders or re-run backup for affected apps.", completed = false)

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = {
                        onDismiss()
                        onOpenStorageLocation()
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                ) {
                    Text("Check Folder")
                }
                OutlinedButton(
                    onClick = onCopyReport,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                ) {
                    Text("Copy Report")
                }
            }
            FilledTonalButton(
                onClick = onShareReport,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("guided_fix_share_report")
            ) {
                Icon(Icons.Rounded.Share, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Share Diagnostic Report")
            }
        }
    }
}

@Composable
fun CustomLocationDestructiveWarningBanner(
    targetPath: String,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.Top
        ) {
            Icon(Icons.Rounded.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "Destructive Full Restore to Custom Folder",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
                Text(
                    "Restoring into $targetPath will overwrite matching files inside that destination. Double-check the path before continuing.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
    }
}

@Composable
fun WifiBatchRestoreNoticeCard(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(Icons.Rounded.Wifi, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "Android 10+ Wi-Fi Batch Restore",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
                Text(
                    "Android 10+ requires a reboot after restoring Wi-Fi configs with Root, or system confirmation when adding networks without Root.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("wifi_notice_dismiss")) {
                Text("Dismiss")
            }
        }
    }
}

@Composable
private fun StepperRow(step: Int, text: String, completed: Boolean) {
    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = if (completed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier.size(26.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (completed) {
                    Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onPrimary)
                } else {
                    Text("$step", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                }
            }
        }
        Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
    }
}
