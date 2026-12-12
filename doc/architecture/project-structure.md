# Project Structure & Module Boundaries

RevBackup is organized as a two-module Android Gradle project targeting Android SDK 36 (minSdk 26) with Kotlin 2.x and Jetpack Compose.

## Gradle Modules

```text
RevBackup/
├── app/                     # Jetpack Compose UI, ViewModel, Services, Receivers, Themes
│   └── src/main/java/com/revbackup/app/
│       ├── MainActivity.kt              # Edge-to-edge host, adaptive shell, navigation layers
│       ├── data/                        # UI DataStore preferences & theme/preset persistence
│       ├── service/                     # Foreground op service, exact alarms, WorkManager worker, SMS role helpers
│       └── ui/
│           ├── components/              # Shared M3 components, cards, progress bars, pills
│           ├── screens/                 # Feature screens & modal sheets (Home, Apps, Detail, Cloud, Schedules, Settings, Onboarding)
│           ├── theme/                   # Material 3 color palettes (5 styles + Dynamic Color + AMOLED) & typography
│           └── viewmodel/               # RevBackupViewModel & immutable UI state slices
│
├── revcore/                 # Headless backup, crypto, archive, privilege, cloud, and Room index library
│   └── src/main/java/com/revbackup/core/
│       ├── api/                         # Public engine interfaces (RevEngine, facades, RevResult, formatters)
│       ├── adapter/                     # Legacy VD-Backup script/manifest compatibility adapter
│       ├── archive/                     # Streaming TAR wire, codecs (NONE/GZIP/LZ4/ZSTD), POSIX fs/xattr/caps, Snapshot/Mirror/Incremental engines
│       ├── cloud/                       # WebDAV, Telegram Bot API, Swift Backup importer
│       ├── crypto/                      # Argon2id KDF, RVB2 v3 chunked AES-256-GCM, RevSealedMetadata, RevRecoveryKit
│       ├── daemon/                      # AIDL binder client/server (RevRootService, RevShizukuService, RevDaemonImpl)
│       ├── engine/                      # Engine orchestrator & domain coordinators (Backup/Restore, Cloud, Special/Paths, System, Schedules, Health)
│       ├── index/                       # Room database (RevIndexDatabase), DAOs, entities, reactive repository
│       ├── installer/                   # Split APK/APKS/XAPK/APKM bundle importer & PackageInstaller session bus
│       ├── model/                       # Shared immutable data models & request/config contracts
│       ├── phonedata/                   # SMS/MMS, Call Logs, Contacts, Calendar, Wallpaper, and SAF tree engines
│       ├── privilege/                   # PrivilegeResolver, RootShell, ShizukuBridge, SecurityValidators
│       ├── security/                    # RevSecurityGuards (self/root-manager/Shizuku skip rules & safety guards)
│       ├── system/                      # Root system ops, users, Wi-Fi/Bluetooth/Private DNS, rclone/restic helpers
│       └── usecase/                     # Clean use-case entry points (Plan, RunBackup, RunRestore, Verify)
│
└── doc/architecture/        # Engineering documentation
```

## Module Dependency Rules

- `:app` depends on `:revcore` via `implementation(project(":revcore"))`.
- `:revcore` **never** imports Jetpack Compose, Activity UI classes, or `:app` symbols. All host-app integration (foreground service lifecycle, notification preferences, custom backup roots) is injected via `EngineEnvironment`.
- All public calls from `:app` into `:revcore` flow through `RevEngine` and its domain facades (`vault`, `cloud`, `system`, `schedules`), returning typed `RevResult<T>` values or Kotlin `StateFlow` / `Flow` streams.

## Privileged AIDL Service Boundary

When root or Shizuku is available, `:revcore` binds a remote `IRevDaemon` AIDL interface:

| Backend | Host Service | Access Scope |
| --- | --- | --- |
| **Root** | `RevRootService` (`libsu` `RootService`) | Full `/data/user/*`, `/data/user_de/*`, `/data/app`, SELinux `restorecon`, POSIX xattrs/capabilities, SSAID, netpolicy, AppOps, `/data/adb`, Magisk/KernelSU/APatch |
| **Shizuku** | `RevShizukuService` (Shizuku `UserService`) | Shell UID (2000) or Root UID (0) silent `pm install-create`, package metadata, and external storage access |
| **Standard** | In-process (`LocalPackageInstaller`, `RevAppBackupEngine`, `RevPhoneDataEngine`) | Installed base/split APKs, SMS/MMS/Call Logs, Contacts, Calendar, Wallpapers, SAF/local folders |
