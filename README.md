# RevBackup

**Fast, private, and complete Android backup & restore — with or without root.**

RevBackup protects your apps, app data, messages, call logs, contacts, Wi-Fi networks, wallpapers, and custom folders on-device or in your own cloud, with zero subscriptions and zero vendor lock-in.

---

## Highlights

- **Complete App Backups** — Back up base & split APKs, private app data (CE & DE), external data, OBB, media, runtime permissions, AppOps, battery whitelist, and install source.
- **Flexible Access Modes** — Works seamlessly in **Root mode** (Magisk, KernelSU, APatch), **Shizuku mode** (silent installs & batch APK backups without root), or **Standard mode** (no root required).
- **Personal Data & Folders** — Back up and restore SMS/MMS messages, call logs, contacts, calendars, wallpapers, saved Wi-Fi networks, and any custom device folder.
- **Smart Storage Modes** — Choose between **Full archives** (`None`, `GZIP`, `LZ4`, `ZSTD`), **Deduplicated Snapshots**, or **1:1 Delta Mirrors** to save time and storage space.
- **Zero-Trust Encryption & Open PC Recovery** — Protect sensitive backups with **Argon2id + AES-256-GCM** encryption and sealed metadata. Every encrypted backup includes a standalone **PC Recovery Kit** so you can recover your data on Linux, macOS, or Windows anytime — even without a phone.
- **Your Cloud, Your Rules** — Connect **Google Drive**, **WebDAV / Nextcloud**, **SMB / SFTP / NAS**, **rclone remotes**, or **Telegram** for encrypted off-device copies.
- **Hands-Free Schedules** — Automate recurring backups (and scheduled restores) with Wi-Fi, charging, and battery-level rules, plus automatic retention pruning and snapshot locking.
- **Easy Migration** — Import existing **Swift Backup** archives, **APK / APKS / XAPK / APKM** bundles, and legacy backups right into RevBackup.

---

## Access Modes at a Glance

| Feature | Standard Mode | Shizuku Mode | Root Mode |
| --- | :---: | :---: | :---: |
| Installed & Split APKs | Yes | Yes | Yes |
| Silent Batch App Restore | Guided | Yes | Yes |
| Private App Data (CE / DE), Permissions & AppOps | — | — | Yes |
| Messages, Call Logs, Contacts, Calendar & Wallpapers | Yes | Yes | Yes |
| Custom Folders & Cloud Sync | Yes | Yes | Yes |
| Saved Wi-Fi Networks, Bluetooth & System Tools | — | — | Yes |

---

## Getting Started

1. Download the latest release APK from [**GitHub Releases**](https://github.com/irexanon/RevBackup/releases/latest).
2. Install RevBackup and complete the quick 2-step setup:
   - **Step 1:** Grant Storage and Notification permissions.
   - **Step 2:** Choose **Root**, **Shizuku**, or **Standard** mode — RevBackup automatically verifies your selected mode.
3. Start backing up individual apps with custom options, run a one-tap batch backup, or connect a cloud vault and schedule automatic backups.

---

## For Developers & Contributors

Technical documentation covering module boundaries, streaming archive pipelines, encryption wire specs, and UI state architecture lives in [`doc/architecture/`](doc/architecture/README.md).
