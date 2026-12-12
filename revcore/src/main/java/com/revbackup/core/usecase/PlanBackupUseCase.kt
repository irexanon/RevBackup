package com.revbackup.core.usecase

import com.revbackup.core.engine.BackupPlan
import com.revbackup.core.engine.BackupPlanner
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupItemType
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.privilege.PrivilegeProvider

/**
 * Use-case for constructing an honest, privilege-aware [BackupPlan] for backup or restore.
 * Enforces self/root-manager/active-Shizuku skip rules, incremental change detection,
 * and capability checks behind [PrivilegeProvider].
 */
class PlanBackupUseCase {
    operator fun invoke(
        app: AppEntry,
        requestedItems: Set<BackupItemType>,
        privilege: PrivilegeProvider,
        latestBackup: BackupRecord? = null,
        skipIfUnchanged: Boolean = false
    ): BackupPlan = BackupPlanner.planAppBackup(
        app = app,
        requestedItems = requestedItems,
        provider = privilege,
        latestBackup = latestBackup,
        skipIfUnchanged = skipIfUnchanged
    )

    fun planRestore(
        record: BackupRecord,
        requestedItems: Set<BackupItemType>,
        privilege: PrivilegeProvider
    ): BackupPlan = BackupPlanner.planAppRestore(
        record = record,
        requestedItems = requestedItems,
        provider = privilege
    )
}
