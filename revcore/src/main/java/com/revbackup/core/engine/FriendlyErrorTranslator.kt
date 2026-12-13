package com.revbackup.core.engine

/**
 * Translates raw shell, HTTP, I/O, and Android PackageInstaller error codes into
 * calm, plain-English messages with clear next steps for everyday users.
 */
object FriendlyErrorTranslator {

    fun humanize(code: String = "", rawMessage: String = ""): String {
        val combined = "$code $rawMessage".trim()
        if (combined.isBlank()) return "Something went wrong. Please try again."
        val lower = combined.lowercase()

        return when {
            "enospc" in lower || "err_no_space" in lower || "no space left" in lower ->
                "Not enough free storage on this phone. Free up some space and try again."

            "err_bad_passphrase" in lower || "wrong passphrase" in lower || "bad_decrypt" in lower || "aeadbadtag" in lower ->
                "That backup password didn't match. Check the password and try again."

            "err_passphrase_required" in lower || "passphrase required" in lower || "enter passphrase" in lower ->
                "This backup is locked with a password. Enter your backup password to unlock it."

            "err_verify" in lower || "checksum mismatch" in lower || "sha-256 mismatch" in lower ->
                "The backup file looks damaged (integrity check failed). Try another snapshot."

            "err_no_apk" in lower || "cannot read apk" in lower ->
                "Couldn't read this app's installer files. Make sure the app is still installed."

            "err_missing_archive" in lower || "err_bad_ref" in lower || "manifest.json missing" in lower ->
                "This backup folder is incomplete or was moved from storage."

            "err_cancelled" in lower || "cancelled" in lower ->
                "Stopped at your request."

            "install_failed_version_downgrade" in lower ->
                "A newer version of this app is already installed. Uninstall it first to restore an older version."

            "install_failed_update_incompatible" in lower || "signatures do not match" in lower ->
                "The installed app was signed differently. Uninstall it first, then restore this backup."

            "install_failed_insufficient_storage" in lower ->
                "Not enough space on your phone to install this app."

            "install_failed_aborted" in lower || "user_cancelled" in lower ->
                "Installation was cancelled on screen."

            "canrequestpackageinstalls" in lower || "unknown sources" in lower ->
                "Allow RevBackup to install apps in Settings, then try restoring again."

            "err_permission_contacts" in lower ->
                "Allow Contacts access to back up or restore your contacts."

            "err_permission_calendar" in lower ->
                "Allow Calendar access to back up or restore your calendar events."

            "err_default_sms_role" in lower ->
                "Set RevBackup temporarily as your Default SMS app to restore text messages into your inbox."
            "err_permission_sms" in lower ->
                "Allow SMS access to back up your text messages."

            "err_permission_call_log" in lower ->
                "Allow Call Logs access to back up or restore your call history."

            "err_wallpaper_locked" in lower ->
                "Android restricts reading the live wallpaper without root. Tap 'Pick from gallery' to save a wallpaper image."

            "eacces" in lower || "permission denied" in lower || "err_permission" in lower ->
                "Android blocked access to this folder. Grant file access (or root) and try again."

            "unknownhostexception" in lower || "unable to resolve host" in lower || "network is unreachable" in lower ->
                "No internet connection or the server address couldn't be reached. Check your Wi-Fi or URL."

            "sockettimeoutexception" in lower || "timed out" in lower || "timeout" in lower ->
                "The server took too long to respond. Check your connection and try again."

            "http 401" in lower || "unauthorized" in lower ->
                "Cloud sign-in failed. Check your username and password for this server."

            "http 403" in lower || "forbidden" in lower ->
                "This cloud server refused write access to that folder. Check folder permissions."

            "http 404" in lower ->
                "The folder wasn't found on your cloud server. Check the path in your cloud settings."

            "sslhandshakeexception" in lower || "certpathvalidatorexception" in lower ->
                "Couldn't verify the server's security certificate. Check your HTTPS address."

            "2fa_required" in lower ->
                "Your Telegram account needs your 2-step verification password."

            "requires root" in lower ->
                rawMessage.ifBlank { "This feature needs root access (Magisk, KernelSU, or APatch)." }

            rawMessage.isNotBlank() ->
                rawMessage
                    .removePrefix("ERR_BACKUP:")
                    .removePrefix("ERR_RESTORE:")
                    .removePrefix("ERR_VERIFY:")
                    .trim()

            else -> "Couldn't finish the task ($code). Check Activity History for details."
        }
    }

    fun nextStepHint(code: String = "", rawMessage: String = ""): String? {
        val lower = "$code $rawMessage".lowercase()
        return when {
            "enospc" in lower || "err_no_space" in lower || "err_low_space" in lower || "no space" in lower ->
                "Tip: Clear downloads or prune older backups to free up space."
            "err_bad_passphrase" in lower || "passphrase" in lower ->
                "Tip: Check your saved app password or global password in Settings."
            "install_failed_version_downgrade" in lower || "update_incompatible" in lower ->
                "Tip: Uninstall the app first, then tap Restore again."
            "eacces" in lower || "permission denied" in lower ->
                "Tip: Open Android Settings and enable All Files Access for RevBackup."
            "http 401" in lower || "http 403" in lower || "http 404" in lower || "unknownhost" in lower ->
                "Tip: Open the Cloud tab and tap Test to verify your server connection."
            else -> null
        }
    }
}
