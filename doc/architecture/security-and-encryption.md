# Security, Encryption & Recovery Architecture

RevBackup is designed around authenticated, streaming encryption with zero cloud trust and zero vendor lock-in.

## RVB2 v3 Wire Format (`RevVaultCrypto`)

Every encrypted backup artifact (`.rvb2`) uses a self-describing binary header followed by authenticated 64 KiB chunks:

- **Magic Header**: `RVB2` + version byte (`3`)
- **Key Derivation (`Argon2id`)**:
  - Pure-Kotlin Argon2id implementation (`com.revbackup.core.crypto.Argon2id`) with per-file random salt and stored cost parameters (memory KiB, iterations, parallelism) in the header.
  - Derives a 256-bit master key from the user's passphrase (per-app passphrase, global vault password, or prompt passphrase).
- **Chunked Authenticated Encryption (`AES-256-GCM`)**:
  - Plaintext stream is split into fixed **64 KiB chunks**.
  - Each chunk is encrypted with AES-256-GCM using a unique nonce derived from the base IV + chunk index, bound via Additional Authenticated Data (AAD) containing the header parameters, chunk sequence number, and final-chunk flag.
  - Prevents truncation, chunk reordering, silent bit-flipping, and OOM errors on multi-gigabyte game backups.

## Sealed Metadata (`RevSealedMetadata`)

When a backup is encrypted:

- Sensitive manifest fields (`note`, `tags`, `granted_permissions`, `ssaid`, `netpolicy`, `items_meta` internal hashes, and restore metadata) are encrypted using the same RVB2 v3 AEAD envelope into `meta.rvb2`.
- `manifest.json` retains only safe non-sensitive display metadata (`format_version`, `package`, `label`, `versionName`, `created_at`, `encrypted: true`, `sealed_metadata: "meta.rvb2"`) so local lists render quickly without exposing private metadata on shared storage or cloud remotes.
- During inspection or restore, `RevSealedMetadata.unsealManifest()` transparently decrypts `meta.rvb2` once the passphrase is provided.

## Safety & Integrity Guards

| Guard | Location | Purpose |
| --- | --- | --- |
| **Path Traversal Validator** | `SecurityValidators.requirePathUnderTarget` | Blocks Zip-Slip / Tar-Slip (`..`, symlink escapes, absolute paths) during extraction. |
| **Skip Package Rules** | `RevSecurityGuards.skipReasonForPackage` | Prevents self-corruption or breaking active root managers / Shizuku during batch operations. |
| **Snapshot Protection Lock** | `.protectedBackup` / `.pinned` markers | Protects locked or pinned snapshots from accidental deletion or automatic retention pruning. |
| **Merge-Over Staging Default** | `RevPrivilegedAppEngine` | Restores safely without wiping target data unless `cleanRestore` is explicitly requested, and verifies package presence before restoring private data. |
| **SHA-256 Verification** | `VerifyBackupUseCase` / `BackupHealthScanner` | Audits every stored archive part against recorded SHA-256 digests and flags missing or corrupted artifacts. |

## Open PC Recovery Kit (`RevRecoveryKit`)

Encrypted and standalone backup folders include:
- `recover_backup.py` — A zero-dependency Python 3 script (using standard library / `cryptography` for AES-GCM + Argon2id) that can decrypt `.rvb2` payloads and unpack TAR/ZIP archives on Linux, macOS, or Windows without requiring an Android phone or the RevBackup app.
- `RECOVERY_README.txt` — Concise offline recovery instructions.
