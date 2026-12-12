# Engine Architecture & Data Pipelines

`RevEngineImpl` coordinates all backup, restore, cloud sync, verification, and scheduling workflows across specialized coordinators inside `com.revbackup.core.engine`.

## Coordinator Topology

```text
RevBackupViewModel (:app)
        │
        ▼
  RevEngineImpl (:revcore)
   ├── RevBackupRestoreCoordinator   → App single/batch backup, restore, verify, dry-run
   ├── RevSpecialAndPathCoordinator  → Messages, Call Logs, Contacts, Calendar, Wi-Fi, Wallpapers, Folders, /data/adb
   ├── RevCloudCoordinator           → WebDAV, Google Drive, rclone/restic remotes, Telegram cloud, orphan cleanup
   ├── RevSystemCoordinator          → Multi-user, system mounts, stealth tools, storage volumes, config export
   ├── RevScheduleRunner             → Automated scheduled backups AND scheduled restores
   └── RevOperationTracker           → Live OperationProgress StateFlow, job cancellation, retry queue, foreground service hooks
```

## App Backup Pipeline

1. **Pre-flight Validation (`RevSecurityGuards`)**:
   - Checks skip rules: self-package, active root managers (Magisk, KernelSU, APatch), and active Shizuku cannot be overwritten during restore or disrupted during backup.
   - Enforces optional per-app `maxSizeMb` limit and include/exclude glob patterns.
2. **APK & Split Extraction (`RevAppBackupEngine`)**:
   - Captures base APK plus all split APKs (`split_config.*.apk`), package metadata, installer package name, and runtime permissions.
3. **Privileged Data Streaming (`RevPrivilegedAppEngine` + `RevDaemonImpl`)**:
   - Supports three storage modes:
     - **Full Archive**: Streams files through `RevTarWire` -> `ArchiveCodecEngine` -> optional `RevVaultCrypto` (RVB2 v3) without materializing huge temporary plaintext archives.
     - **Snapshot (Deduplicated)**: Content-defined chunk repository under `.snapshot_repos/<pkg>/` reusing identical chunks across runs.
     - **Mirror (1:1 Delta)**: Incremental directory mirror skipping unchanged files by size + mtime and optionally pruning extraneous entries.
   - Captures CE data (`/data/user/<uId>/<pkg>`), DE data (`/data/user_de/<uId>/<pkg>`), External Data, OBB, Media, Permissions, AppOps, Battery Whitelist, Netpolicy, Notification Policy, Accessibility Services, Notification Listeners, and optional SSAID.
4. **POSIX & SELinux Fidelity (`RevPosixFs` + `RevTarWire`)**:
   - Preserves POSIX UID/GID, file mode bits, nanosecond/second timestamps, symlinks, hardlinks, POSIX extended attributes (`xattrs`), and Linux file capabilities (`security.capability`).
   - On restore, resolves the target app's **current** UID/GID on the destination device, applies `chown` + `chmod` + xattrs/capabilities, and runs `restorecon -RF` so SELinux contexts match the installed package.
5. **Manifest Sealing & Indexing**:
   - Computes SHA-256 checksums for every archive part (`items_meta`).
   - When encryption is active, seals sensitive manifest fields (note, tags, permissions, SSAID, internal file hashes) into `meta.rvb2` via `RevSealedMetadata` while keeping only safe non-sensitive display metadata in `manifest.json`.
   - Generates `recover_backup.py` + `RECOVERY_README.txt` via `RevRecoveryKit`.
   - Syncs the new snapshot into Room (`RevIndexRepository.syncSnapshots`) and emits completion on `RevOperationTracker`.

## Compression Codecs (`ArchiveCodecEngine`)

| Codec | Extension | Engine | Use Case |
| --- | --- | --- | --- |
| `NONE` | `.tar` | Raw passthrough | Fastest speed for pre-compressed media / games |
| `GZIP` | `.tar.gz` | Standard Deflate | Universal compatibility |
| `LZ4` | `.tar.lz4` | `RevLz4Frame` (standard LZ4 frame format) | Ultra-fast compression & restore throughput |
| `ZSTD` | `.tar.zst` | Zstandard (`zstd-jni`) | Best size-to-speed ratio (default for large app data) |

## Phone Data & Folder Engines

- **Messages & Call Logs (`RevMessagingCallLogStore`)**: Supports SMS/MMS and call history with portable JSON export, configurable message limits, and default-SMS role coordination on non-root devices.
- **Contacts, Calendar & Wallpapers (`RevContactsCalendarWallpaperStore`)**: Exports/restores vCard/structured contact & calendar records and home/lock wallpapers.
- **Custom Folders (`RevVaultBrowserEngine` & `RevSafTreeEngine` & `RevFolderIncrementalEngine`)**: Supports both direct filesystem paths (with All Files / Root access) and Android SAF `DocumentFile` trees, plus incremental delta folder snapshots.
