# RevBackup Architecture Documentation

This directory documents the internal engineering architecture, data pipelines, security model, and UI state management of **RevBackup**.

## Documents

| Document | Scope |
| --- | --- |
| [Project Structure](project-structure.md) | Gradle module boundaries (`:app` vs `:revcore`), package ownership, and AIDL privileged service boundaries. |
| [Engine & Pipelines](engine-and-pipelines.md) | Streaming archive pipelines, compression codecs, POSIX/SELinux/xattr preservation, deduplicated snapshots, mirrors, and privilege tiers. |
| [Security & Encryption](security-and-encryption.md) | RVB2 v3 Argon2id + chunked AES-256-GCM wire format, sealed metadata (`meta.rvb2`), safety guards, and open PC Recovery Kit. |
| [State & UI Flow](state-and-ui-flow.md) | Unidirectional MVVM state slices, Room snapshot index cache, reactive post-operation refresh, adaptive navigation shell, and scheduling. |

## Architectural Principles

1. **Strict UI/Core Separation** — `:revcore` is a headless Android library exposing typed facades (`RevEngine`, `RevVaultFacade`, `RevCloudFacade`, `RevSystemFacade`, `RevScheduleFacade`) with zero Jetpack Compose dependencies.
2. **Process-Isolated Privilege Escalation** — Privileged file I/O runs inside an isolated AIDL service (`RevDaemonImpl`) hosted either by `libsu` `RootService` (Magisk / KernelSU / APatch) or Shizuku `UserService`, never by concatenating untrusted paths into raw shell strings.
3. **Zero Vendor Lock-In** — Archives use standard TAR/ZIP framing wrapped in a documented RVB2 v3 AEAD envelope and ship with a self-contained PC recovery script (`recover_backup.py`).
4. **Offline-First & Reactive State** — Every local snapshot is indexed in Room (`RevIndexDatabase`) and reconciled automatically whenever any backup, restore, delete, or import operation completes.
