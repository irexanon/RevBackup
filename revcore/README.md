# `:revcore` — Standalone Backup & Restore Engine

`:revcore` is the UI-free Android library module containing **all** RevBackup engine logic: planning, backup, restore, verification, schedules, privilege providers, package installation, phone-data export/restore, SSAID/AppOps/permissions/battery/notification/netpolicy management, retention, cloud transports, and audit logging.

`:revcore` has **zero** dependency on `:app`, Jetpack Compose, ViewModels, or Android UI resources. Dependency direction is strictly `:app -> :revcore`.

## Public API

Create an engine instance by passing an `EngineEnvironment` from the host app:

```kotlin
val engine: RevEngine = RevEngineFactory.create(environment)
```

Primary entry points on `RevEngine`:
- `listApps(userId, includeSystem)` -> `RevResult<List<AppEntry>>`
- `plan(app, requestedItems)` / `planRestore(record, requestedItems)` -> `RevResult<BackupPlan>`
- `startBackup(app, request, ...)` / `startBatchBackup(...)` -> `RevResult<String>`
- `startRestore(request)` / `startBatchRestore(...)` -> `RevResult<String>`
- `verify(ref, passphrase)` / `startVerifyAll()` -> `RevResult<String>`
- `cancel(operationId)` -> `RevResult<Boolean>`
- `observeProgress(): StateFlow<List<OperationProgress>>`
- `capabilities(): CapabilitiesSnapshot`
- Facades: `vault`, `cloud`, `system`, `schedules` (including `loadScheduleRuns`)

Core use-cases under `com.revbackup.core.usecase` (all running behind `PrivilegeProvider`):
- `PlanBackupUseCase`
- `RunBackupUseCase`
- `RunRestoreUseCase`
- `VerifyBackupUseCase`

All synchronous/suspending methods return `RevResult<T>` (`RevResult.Ok` / `RevResult.Err(RevError)`) so exceptions never cross the module boundary.

## Engine Guarantees

- **Zero plaintext temp files**: `RevArchiveEngine` streams `TAR -> multi-threaded Zstd (2–4 workers) -> Chunked AES-256-GCM (RVB2)` directly on pack and `RVB2/VDB2/VDB1 -> Zstd/GZIP -> TAR` directly on unpack using 256 KiB I/O buffers. Partial outputs are deleted on failure or cancellation.
- **Strong encryption**: Chunked AES-256-GCM with 600,000-iteration PBKDF2-HMAC-SHA256 (and pluggable Argon2id hook), backward compatible with `RVB2`, `VDB2`, and legacy `VDB1`.
- **Safe archive handling**: Path traversal guards, symlink-escape rejection, and clean warning-only skipping of sockets, FIFOs, devices, and hardlinks on both pack and unpack.
- **Strict restore ownership & policy**: Verifies the target package is installed (cross-checking elevated `pm list packages -U --user N` for hidden packages), resolves the app's CURRENT UID/GID (failing with `ERR_UID_NOT_FOUND` rather than falling back to `-1` or archive UID), restores via merge-over staging by default or optional `cleanRestore = true`, and runs `chown` + `restorecon`.
- **Locked-down privileged daemon**: `IRevDaemon` exposes only fixed, parameterized operations (no generic `execArgs`), enforces `Binder.getCallingUid()` against the host app UID on every call, and excludes `/data/adb`, `/data/system`, and `/data/misc` from generic writable/deletable roots.
- **Backup modes**: `FULL` (streaming `.tar.zst`/`.rvb2`), `SNAPSHOT` (`RevSnapshotEngine` content-addressed chunk deduplication + retention & GC prune), and `MIRROR` (`RevMirrorEngine` 1:1 incremental delta sync), with per-app include/exclude globs and dry-run support.
- **Optional legacy adapter**: `VdLegacyScriptAdapter` is opt-in only; the native Kotlin engine is primary.

## What `:revcore` Needs From the Host App (`EngineEnvironment`)

- Application `Context`, `PackageManager`, `ContentResolver`, `cacheDir`, and default vault directory
- `HostPreferencesProvider` (to read/write host settings & app tags)
- `ForegroundHostBridge` (to start/stop the host's `dataSync` foreground service notification)
- `InstallResultReceiver` & `ScheduleWorker` / `ExactScheduleAlarmScheduler` / `BootSweepReceiver` thin wrappers

## Running Engine Tests (UI-free)

```bash
./gradlew :revcore:testDebugUnitTest
```
