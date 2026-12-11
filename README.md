# VD Backup (Android)

Native Kotlin + Jetpack Compose Android frontend and dual-mode execution engine built for **[VD-Backup](https://github.com/VD171/VD-Backup)**.

## Highlights

- **Dual-Mode Engine**: Automatically uses Magisk / KernelSU / APatch root (`su`) with the bundled `VD-Backup` scripts (`common.sh`, `helper.sh`, `worker.sh`) when rooted, and falls back to native Kotlin APK, split APK, and folder archiving with AES-256-GCM encryption & SHA-256 verification on non-rooted devices.
- **Apps Backup & Restore**: Batch multi-select, one-tap Quick Backup, Backup Modes (`Full`, `Incremental`, `Differential`, `Clone`), ZSTD/GZIP/XZ/LZ4 compression, per-backup notes & tags, Keep-N pruning, APK/Data/DE/Ext-Data/OBB/Media/Permissions/SSAID support, and Play Store install-source spoofing.
- **System Data Providers**: SMS/MMS/RCS, Contacts, Call Logs, Calendar, Wi-Fi, Bluetooth, Private DNS, Wallpapers, and opt-in System Settings with clean provider replacement.
- **Root & Portability Tools**: Interactive Folders & Paths explorer, `/data/adb` Root Tree backup/restore with exact SELinux contexts & xattrs, `vdsysmount` / NoMount system-app mounter with HMA-OSS checks, and Neo-Backup / Android-DataBackup migration.
- **Cloud & Automation**: SFTP, SMB, WebDAV, S3, Rclone (70+ backends with on-device OAuth), Restic, Rsync, FTP, Telegram Private Channel vault, WorkManager cron schedules with battery/Wi-Fi/charging/thermal guards, encrypted config export/import, and shareable audit logs.

## License & Attribution

Core engine scripts and protocol specifications © 2026 **VD171** ([VD-Backup](https://github.com/VD171/VD-Backup)), licensed under **GNU AGPL-3.0-or-later** (`app/src/main/assets/vdbackup_engine/LICENSE`).
