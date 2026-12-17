package com.revbackup.core.crypto

import java.io.File

/**
 * Writes a portable desktop recovery kit (`RECOVERY.md` + standalone `revbackup_decrypt.py`)
 * alongside encrypted backups so backups can always be decrypted and extracted on Linux,
 * macOS, or Windows without requiring Android or RevBackup.
 */
object RevRecoveryKit {
    const val RECOVERY_MD_NAME = "RECOVERY.md"
    const val DECRYPT_SCRIPT_NAME = "revbackup_decrypt.py"

    fun writeRecoveryKit(
        targetDir: File,
        packageName: String = "",
        compression: String = "zstd",
        encrypted: Boolean = true
    ) {
        if (!targetDir.exists() && !targetDir.mkdirs()) return
        runCatching {
            File(targetDir, RECOVERY_MD_NAME).writeText(
                buildRecoveryMarkdown(packageName, compression, encrypted)
            )
            if (encrypted) {
                File(targetDir, DECRYPT_SCRIPT_NAME).writeText(PYTHON_DECRYPTOR_SCRIPT)
            }
        }
    }

    fun buildRecoveryMarkdown(
        packageName: String = "",
        compression: String = "zstd",
        encrypted: Boolean = true
    ): String {
        val codec = compression.lowercase().substringBefore(':')
        val unpackCmd = when (codec) {
            "gzip", "gz" -> "tar -xzf data.tar.gz"
            "lz4" -> "lz4 -dc data.tar.lz4 | tar -xf -"
            "none", "tar" -> "tar -xf data.tar"
            else -> "zstd -dc data.tar.zst | tar -xf -"
        }
        val pkgNote = if (packageName.isNotBlank()) " for `$packageName`" else ""
        return buildString {
            appendLine("# RevBackup Portable Recovery Guide")
            appendLine()
            appendLine("This backup$pkgNote uses standard, open formats so you can inspect or restore it on **Linux, macOS, or Windows** without RevBackup.")
            appendLine()
            appendLine("## Container Format")
            appendLine("- **Archive:** POSIX USTAR + PAX TAR (preserves symlinks, modes, SELinux labels & POSIX xattrs)")
            appendLine("- **Compression:** `$codec` (`zstd`, `lz4`, `gzip`, or raw `tar`)")
            if (encrypted) {
                appendLine("- **Encryption:** `RVB2` v3 (RFC 9106 Argon2id + chunked AES-256-GCM) or `RVB2`/`VDB2` v2 (PBKDF2-HMAC-SHA256 600k + AES-256-GCM)")
                appendLine("- **Sealed Metadata:** `meta.rvb2` holds encrypted permissions, labels, AppOps, and file list.")
                appendLine()
                appendLine("## Decrypt on PC (Linux / macOS / Windows)")
                appendLine("Install Python 3 + `cryptography` (and `argon2-cffi` for RVB2 v3 Argon2id backups):")
                appendLine("```bash")
                appendLine("pip install cryptography argon2-cffi")
                appendLine("python3 revbackup_decrypt.py data.tar.${if (codec == "none") "" else if (codec == "gzip") "gz." else if (codec == "lz4") "lz4." else "zst."}rvb2 data.decrypted")
                appendLine("# Decrypt sealed metadata (optional):")
                appendLine("python3 revbackup_decrypt.py meta.rvb2 meta.json")
                appendLine("```")
                appendLine()
            }
            appendLine("## Extract Archive")
            appendLine("```bash")
            appendLine(unpackCmd)
            appendLine("```")
        }
    }

    val PYTHON_DECRYPTOR_SCRIPT: String = """#!/usr/bin/env python3
# Standalone PC decryptor for RevBackup RVB2 (v3 Argon2id / v2 PBKDF2) and legacy VDB2 files.
# Requires: pip install cryptography argon2-cffi
# Usage:    python3 revbackup_decrypt.py <input.rvb2> <output_file> [--passphrase PASS]
import argparse
import getpass
import hashlib
import struct
import sys
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
import hmac


def hkdf_sha256_subkey(master_key: bytes, nonce_prefix: bytes, role: int) -> bytes:
    prk = hmac.new(nonce_prefix, master_key, hashlib.sha256).digest()
    return hmac.new(prk, b"RVB2-v4-subkey" + bytes([role, 1]), hashlib.sha256).digest()


def derive_argon2id(password: bytes, salt: bytes, mem_kib: int, iterations: int, parallelism: int) -> bytes:
    try:
        from argon2.low_level import Type, hash_secret_raw
    except ImportError as exc:
        raise SystemExit("RVB2 v3/v4 requires argon2-cffi: pip install argon2-cffi") from exc
    return hash_secret_raw(
        secret=password,
        salt=salt,
        time_cost=iterations,
        memory_cost=mem_kib,
        parallelism=parallelism,
        hash_len=32,
        type=Type.ID,
    )


def decrypt_file(in_path: str, out_path: str, passphrase: str) -> None:
    pwd = passphrase.encode("utf-8")
    with open(in_path, "rb") as fin:
        magic = fin.read(4)
        if magic not in (b"RVB2", b"VDB2"):
            raise SystemExit(f"Unsupported magic header: {magic!r}")
        ver_role = fin.read(2)
        if len(ver_role) < 2:
            raise SystemExit("Truncated header")
        version, role = ver_role[0], ver_role[1]

        if version in (3, 4):
            mem_kib, par_iter, _chunk_size = struct.unpack(">III", fin.read(12))
            parallelism = (par_iter >> 16) & 0xFFFF
            iterations = par_iter & 0xFFFF
            salt = fin.read(16)
            nonce_prefix = fin.read(8)
            master = derive_argon2id(pwd, salt, mem_kib, iterations, parallelism)
            key = hkdf_sha256_subkey(master, nonce_prefix, role) if version == 4 else master
        elif version == 2:
            iterations, _chunk_size = struct.unpack(">II", fin.read(8))
            salt = fin.read(16)
            nonce_prefix = fin.read(8)
            key = hashlib.pbkdf2_hmac("sha256", pwd, salt, iterations, dklen=32)
        else:
            raise SystemExit(f"Unsupported RVB2 version: {version}")

        aesgcm = AESGCM(key)
        chunk_index = 0
        with open(out_path, "wb") as fout:
            while True:
                hdr = fin.read(5)
                if not hdr:
                    raise SystemExit("Unexpected EOF before final chunk")
                ct_len, final_flag = struct.unpack(">IB", hdr)
                ct = fin.read(ct_len)
                if len(ct) != ct_len:
                    raise SystemExit(f"Truncated chunk {chunk_index}")
                iv = nonce_prefix + struct.pack(">I", chunk_index)
                aad = magic + bytes([version, role]) + struct.pack(">I", chunk_index) + bytes([final_flag])
                plain = aesgcm.decrypt(iv, ct, aad)
                fout.write(plain)
                chunk_index += 1
                if final_flag == 1:
                    break


def main() -> None:
    parser = argparse.ArgumentParser(description="Decrypt RevBackup RVB2/VDB2 containers on PC")
    parser.add_argument("input", help="Path to .rvb2 or .vdb2 file")
    parser.add_argument("output", help="Path to write decrypted output")
    parser.add_argument("--passphrase", default=None, help="Passphrase (prompts interactively if omitted)")
    args = parser.parse_args()
    pw = args.passphrase if args.passphrase is not None else getpass.getpass("Passphrase: ")
    decrypt_file(args.input, args.output, pw)
    print(f"Decrypted {args.input} -> {args.output}")


if __name__ == "__main__":
    main()
"""
}
