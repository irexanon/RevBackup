# RevBackup (Android)

Native Kotlin + Jetpack Compose Android backup & restore app supporting three privilege modes (**Standard**, **Shizuku**, and **Root**) with the bundled **[VD-Backup](https://github.com/VD171/VD-Backup) v1.25** shell engine adapter.

## Highlights

- **Three-Mode Privilege Layer (`PrivilegeProvider`)**:
  - **Standard (Mode A):** APK & split APK backup/restore, SMS/MMS/Call Logs/Contacts/Calendar/Wallpapers, shared folders, WebDAV & SAF cloud sync.
  - **Shizuku (Mode B):** Live binder lifecycle listeners (`ShizukuBridge`), capability gating for ADB shell (`uid 2000`), and root-started Shizuku (`uid 0`) treated as Mode C.
  - **Root (Mode C):** Full app + private `/data/data`, DE data, SSAID, Wi-Fi networks, `/data/adb` root tree, `vdsysmount`, and rclone/restic/Telegram engine verbs via Magisk / KernelSU / APatch.
- **Security & Reliability Hardening**:
  - **Streaming Chunked AEAD (`VDB2`):** AES-256-GCM in 1 MiB streaming chunks (zero whole-file `readBytes()`), **600,000 PBKDF2-HMAC-SHA256** iterations, random salt + nonce prefix + chunk counter, per-chunk AAD binding, atomic `.tmp` rename, and read-only legacy `VDB1` decryption.
  - **Strict Input & Archive Guards (`SecurityValidators`):** Package-name regex validation, POSIX positional `execRootArgs` (no shell string interpolation), canonical path containment, symlink escape / device-node / hard-link / empty-archive rejection, and SHA-256 script verification without `/data/local/tmp` fallback.
  - **Android 8+ & 15+ Compliance:** `BootSweepReceiver` locked strictly to `BOOT_COMPLETED`, installed-package version diffing in `ScheduleWorker` for auto-backup-on-install, Android 15 `onTimeout` checkpointing in `BackupForegroundService`, and `RoleManager.ROLE_SMS` components + batched deduplicated SMS restore.
- **Bundled Engine Provenance**:
  - Upstream **VD-Backup v1.25** (`versionCode=102500`, commit `02de0c6`) scripts & docs are pinned with SHA-256 hashes in `app/src/main/assets/vdbackup_engine/UPSTREAM_PROVENANCE.txt`.
  - Prebuilt CLI binaries (`jq`, `age`, `zstd`, `rclone`, `restic`) are **not** bundled in the APK/git repository (upstream git keeps `bin/<abi>/` empty; binaries ship in upstream GitHub Release ZIPs or installed VD module).

## Testing

```bash
./gradlew :app:testDebugUnitTest --tests "com.example.SecurityAndCryptoTest"
```

## License & Attribution

See top-level [`LICENSE`](LICENSE). Core bundled engine scripts under `app/src/main/assets/vdbackup_engine/` © 2026 **VD171** ([VD-Backup](https://github.com/VD171/VD-Backup)), licensed under **GNU AGPL-3.0-or-later** (`app/src/main/assets/vdbackup_engine/LICENSE`).
