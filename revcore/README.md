# `:revcore` — Standalone RevBackup Engine Module

`:revcore` contains **all** backup, restore, verification, planning, privilege, archive/crypto, phone-data, cloud-sync, installer, system-tools, retention, audit-log, and scheduling logic for RevBackup.

It has **zero** dependency on `:app`, Jetpack Compose, ViewModels, Android UI classes, or Android app resources (`:app -> :revcore` only).

---

## Public API

Create an engine instance via `RevEngineFactory.create(environment: EngineEnvironment)`:

```kotlin
val engine: RevEngine = RevEngineFactory.create(environment)
```

All suspend operations return a sealed `RevResult<T>` (`RevResult.Ok<T>` / `RevResult.Err(error: RevError)`) — no unchecked exceptions cross the API boundary.

### Core `RevEngine` Methods
| Method / Property | Purpose |
|---|---|
| `listApps(userId: Int)` | Lists installed and backed-up apps (`Pair<List<AppEntry>, List<BackupRecord>>`). |
| `plan(request: BackupPlanRequest)` | Computes a capability-gated `BackupPlan` (APK/data/external/permissions/SSAID). |
| `startBackup(request: EngineBackupRequest)` | Starts a single-app, batch-app, phone-data, local-path, SAF-tree, or `/data/adb` backup. |
| `startRestore(request: EngineRestoreRequest)` | Starts a single-app, batch-app, phone-data, local-path, SAF-tree, `/data/adb`, or Swift Backup import restore. |
| `verify(packageName: String?)` | Verifies all local backups or test-restores the latest backup of a package. |
| `cancel(opId: String?)` | Cancels one active operation or all running operations. |
| `observeProgress(): StateFlow<List<OperationProgress>>` | Streams real-time progress for every active/completed operation. |
| `capabilities(): RevResult<EngineCapabilities>` | Reports active privilege mode (`ROOT`, `SHIZUKU`, `STANDARD`), root backend, and capability flags. |
| `probeEnvironment(reattachOps: Boolean)` | Probes root/Shizuku, CLI tools, storage stats, users, and vault totals. |

### Domain Sub-Facades on `RevEngine`
- `engine.vault: RevVaultFacade` — local backup inspection, notes/pinning, deletion, retention pruning, size estimation, passphrases, health scan, phone-data previews, directory browsing, APK bundle installation.
- `engine.cloud: RevCloudFacade` — destinations, WebDAV/SAF/rclone/Google Drive/Telegram Bot API cloud sync, Swift Backup importer.
- `engine.system: RevSystemFacade` — Shizuku probe, `/data/adb` tree, SysMount, install-source spoofing, config export/import, audit log, verifier health, maintenance verbs, boot sweep.
- `engine.schedules: RevScheduleFacade` — schedule CRUD, manual trigger, and `runScheduledTick(...)` called by the host's WorkManager trigger.

### Sealed Error Type (`RevError`)
`PrivilegeRequired`, `NotFound`, `CryptoError`, `NetworkError`, `IoError`, `InvalidInput`, `Cancelled`, `OperationFailed`.

---

## What `:revcore` Needs from the Host App (`EngineEnvironment`)

`:revcore` never accesses global Android state, Notifications, Services, or WorkManager directly. The host passes everything explicitly via `EngineEnvironment`:

| Field | Required / Optional | Description |
|---|---|---|
| `appContext: Context` | Required | Application `Context` for `ContentResolver`, storage dirs, and daemon binding. |
| `packageManager: PackageManager` | Defaulted | Used to inspect installed APKs, splits, versions, and icons. |
| `stateDir: File` | Defaulted | Directory for vault metadata (`config.json`, `dests.json`, `schedules.json`, audit log). |
| `defaultBackupRoot: File?` | Optional | Override root directory for backup snapshots. |
| `installResultReceiverClass: Class<*>?` | Optional | Host `BroadcastReceiver` class that forwards `PackageInstaller` callbacks to `InstallResultBus.post(...)`. |
| `installResultActionPrefix: String` | Defaulted | Broadcast action prefix for package installer session intents. |
| `isDefaultSmsApp: () -> Boolean` | Optional | Host check for whether the app holds `RoleManager.ROLE_SMS` (required for non-root SMS restore). |
| `foregroundBridge: ForegroundOperationBridge` | Optional | Callbacks (`onOperationStarted`, `onOperationProgress`, `onOperationFinished`, `onOperationsIdle`) so the host can manage its Foreground Service & notifications. |
| `readHostPrefs: suspend () -> PhoneDataEnginePrefs` | Optional | Reads host preferences (SMS/call-log/folder options, auto-cloud toggle, app tags, notification sound flag). |

### Host Manifest & Background Wrappers
The host app is responsible for:
1. Declaring permissions in `AndroidManifest.xml` (`INTERNET`, `REQUEST_INSTALL_PACKAGES`, contacts/SMS/call-log/calendar/wallpaper permissions, Shizuku provider).
2. Hosting a `BroadcastReceiver` that forwards `PackageInstaller` intents to `com.revbackup.core.installer.InstallResultBus.post(...)`.
3. Hosting any Foreground Service / Notification UI wired through `ForegroundOperationBridge`.
4. Hosting a thin WorkManager `CoroutineWorker` that reads device battery/charging/Wi-Fi state and calls `engine.schedules.runScheduledTick(...)`.

---

## Running Engine Tests Without UI

```bash
./gradlew :revcore:testDebugUnitTest
```
