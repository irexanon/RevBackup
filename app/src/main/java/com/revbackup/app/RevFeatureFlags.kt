package com.revbackup.app

object RevFeatureFlags {
    val isCloudEnabled: Boolean
        get() = BuildConfig.ENABLE_CLOUD

    val channelName: String
        get() = BuildConfig.RELEASE_CHANNEL

    val channelDisplayLabel: String
        get() = if (isCloudEnabled) "Beta · Cloud Enabled" else "Stable · Local Only"
}
