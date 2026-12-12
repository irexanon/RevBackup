# State Management, Navigation & UI Flow

## Unidirectional MVVM State Architecture

`RevBackupViewModel` (`com.revbackup.app.ui.viewmodel`) owns immutable `StateFlow` slices consumed via `collectAsStateWithLifecycle()` in `MainActivity.kt`:

| StateFlow | Responsibility |
| --- | --- |
| `overview: StateFlow<EnvironmentOverview>` | Root backend, storage stats, Android users, installed helper tools, engine version |
| `appsState: StateFlow<AppsUiState>` | Installed apps, local backups, search/filter/sort, batch selection, active `inspectedApp` |
| `systemState: StateFlow<SystemToolsUiState>` | Special phone-data categories & backups, folder browser & path backups, `/data/adb` tree, mounts, volumes |
| `cloudState: StateFlow<CloudUiState>` | Configured remotes, rclone/Google Drive/Telegram backup listings, binary status, cloud diagnostics & orphans |
| `automateState: StateFlow<AutomateUiState>` | Schedules, schedule notices, `AppEngineConfig`, audit logs, config exports, verifier health |
| `activeOps: StateFlow<List<OperationProgress>>` | Live foreground/background backup, restore, verify, and sync jobs |
| `uiPreferences: StateFlow<UiPreferences>` | Onboarding completion, theme style/mode, AMOLED black, dynamic color, presets, app tags, folder bookmarks |

### Reactive Post-Operation Refresh

- Local app snapshots are cached in Room (`RevIndexDatabase`) and observed continuously via `engine.vault.observeCachedBackups()`, keeping `appsState.backups`, per-app `backupCount`, `latestBackupAt`, and `inspectedApp` in sync automatically.
- `RevBackupViewModel` also observes `engine.observeProgress()`: whenever any operation transitions to `done == true` (backup, restore, special phone-data backup, folder backup, import, or verification), the ViewModel automatically refreshes `appsState`, `systemState`, `cloudState`, `automateState`, and `overview` so every count across the app updates immediately without manual pull-to-refresh.

## Adaptive Shell & Layer Hierarchy

`MainActivity.kt` organizes the app into four exclusive presentation layers (`ShellLayer`) with predictive back support (`BackHandler`):

1. **`OP_PROGRESS`** — Full-screen live operation progress & batch summary overlay (with retry-failed support).
2. **`APP_DETAIL`** — Dedicated per-app detail screen (`AppDetailSheet`) where tapping **Backup** opens the Swift-style Backup Options sheet (part toggles, location, compression, encryption, note) before starting.
3. **`SUB_SCREEN`** — Focused destination screens (`APPS`, `APPS_QUICK_ACTIONS`, `SPECIAL`, `PATHS`, `ADB`, `SYS_MOUNT`, `MIGRATE`, `RESTORE`, `GLOBAL_SEARCH`, `ACTIVITY_LOG`, `TELEGRAM`, `STORAGE_LOCATION`, `UPDATES_ABOUT`).
4. **`MAIN_TABS`** — Primary 4-tab shell (`Home`, `Cloud`, `Schedules`, `Settings`) rendered with `FloatingPillBottomBar` on compact screens and `NavigationRail` on expanded/tablet screens (`maxWidth >= 680.dp`).

## Simplified User Flows

- **2-Step Onboarding (`OnboardingScreens.kt`)**:
  - **Step 1**: Clean welcome + essential permissions (Storage / All Files, Notifications, optional Unrestricted Background).
  - **Step 2**: Simple mode chooser (**Root**, **Shizuku**, or **Standard**) that triggers clean on-demand detection and verification for the chosen mode.
- **Calm Home + Advanced Settings Split**:
  - `HomeScreen` surfaces storage overview, backup categories, and quick backup/restore actions for everyday users.
  - Power-user & diagnostic tools (Backup Health Check, Verify Saved Snapshots, Import & Migrate, Settings Export/Import, Activity Log, and root-only Device/Bluetooth, System App Stealth, and `/data/adb` tools) live cleanly under **Settings → Advanced**.
- **Clean Empty States**:
  - Both `CloudScreen` and `SchedulesScreen` present concise empty-state cards (`Not connected` / `No schedules yet`) with a single clear Add CTA opening the provider gallery or schedule builder.

## Scheduling Architecture

- **Exact & Gated Execution**: `ExactScheduleAlarmScheduler` schedules exact wakeups while `ScheduleWorker` (WorkManager) provides periodic heartbeat catch-up and constraint enforcement (charging, Wi-Fi-only, minimum battery %, idle window).
- **Scheduled Backup & Scheduled Restore**: Each `ScheduleJob` can run either automated backups (apps, phone data, folders, with optional cloud sync and retention pruning) or automated restores for selected targets.
