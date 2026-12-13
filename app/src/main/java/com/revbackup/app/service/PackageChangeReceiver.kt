package com.revbackup.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Listens for package install, update, and removal events to trigger incremental app-cache refreshes.
 */
class PackageChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_PACKAGE_ADDED ||
            action == Intent.ACTION_PACKAGE_CHANGED ||
            action == Intent.ACTION_PACKAGE_REMOVED
        ) {
            _lastPackageEventMs.value = System.currentTimeMillis()
        }
    }

    companion object {
        private val _lastPackageEventMs = MutableStateFlow(0L)
        val lastPackageEventMs: StateFlow<Long> = _lastPackageEventMs.asStateFlow()

        fun register(context: Context): PackageChangeReceiver {
            val rx = PackageChangeReceiver()
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED)
                addAction(Intent.ACTION_PACKAGE_CHANGED)
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addDataScheme("package")
            }
            ContextCompat.registerReceiver(context.applicationContext, rx, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            return rx
        }
    }
}
