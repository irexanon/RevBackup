# RevBackup (Android)

Native Kotlin + Jetpack Compose Android backup & restore vault powered by the self-contained **RevCore (`:revcore`)** engine across **Standard**, **Shizuku**, and **Root** modes.

## Architecture & Highlights

- **Three-Mode Privilege Layer (`PrivilegeProvider` & `:revcore` AIDL Daemon)**:
  - **Standard (Mode A):** APK & split APK export/install (`PackageInstaller`), SMS/MMS/Call Logs/Contacts/Calendar/Wallpapers, shared folders, WebDAV, SAF Cloud Folders, and Telegram Bot API Vault.
  - **Shizuku (Mode B):** Binder IPC via `RevShizukuService` + `IRevDaemon` AIDL for silent split-APK installation, user-scoped privileged ops, and permission/AppOps management.
  - **Root (Mode C):** Privileged root daemon (`RevRootService` via Magisk / KernelSU / APatch `libsu`) supporting full `/data/data`, DE data, AppOps, per-app SSAID (`settings_ssaid.xml`), UID network policy, install-source spoofing, system-app mounting, root phone categories (Wi-Fi, Bluetooth, Messaging/RCS, Private DNS, System Settings), and external `rclone` CLI remotes.
- **RevCore Archive & Streaming Crypto (`RVB2`)**:
  - **Streaming Chunked AEAD (`RVB2`):** AES-256-GCM in 1 MiB streaming chunks (zero whole-file memory buffering), **600,000 PBKDF2-HMAC-SHA256** iterations, random salt + nonce prefix + per-chunk AAD binding, atomic `.tmp` rename, plus read-only legacy `VDB2`/`VDB1` decryption.
  - **Posix FS & Tar+Zstd (`RevArchiveEngine`):** Pure-Kotlin POSIX `tar` + `zstd-jni` streaming archives preserving permissions/symlinks, gated by `RevSecurityGuards` canonical path containment and traversal/symlink-escape checks.
- **Cloud Transports**:
  - **WebDAV & SAF Cloud Folder (`WebDavCloudClient`):** Pure-Kotlin HTTP/WebDAV and Android DocumentProvider tree sync.
  - **Telegram Cloud (`TelegramCloudClient`):** Pure-Kotlin Bot API vault (works root & non-root) with auto chat detection, 45 MiB multi-part splitting, and a pinned channel catalog (`revbackup_index.json`).
  - **Rclone CLI (`RevSystemManager`):** INI remote management, probing, push/pull, and deletion using an external `rclone` binary when installed.

## Testing

```bash
./gradlew :revcore:testDebugUnitTest :app:testDebugUnitTest --tests "com.revbackup.app.SecurityAndCryptoTest" --tests "com.revbackup.app.RevPhase3Test"
```
