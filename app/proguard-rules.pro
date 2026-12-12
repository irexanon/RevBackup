# RevBackup R8 / ProGuard keep rules

# Keep line numbers for crash diagnostics
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Shizuku binder API & provider
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }

# Zstandard JNI native bridge
-keep class com.github.luben.zstd.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# Android manifest components
-keep class com.revbackup.app.service.** { *; }

# RevCore daemon, AIDL IPC, & crypto models
-keep class com.revbackup.core.** { *; }

# Data models & preferences serialization
-keep class com.revbackup.app.data.model.** { *; }
-keep class com.revbackup.app.data.privilege.** { *; }

# Ignore missing optional javax/annotation refs from transitive deps
-dontwarn org.jetbrains.annotations.**
-dontwarn javax.annotation.**
