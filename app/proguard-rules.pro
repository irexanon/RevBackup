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
-keep class com.example.service.** { *; }

# Data models & preferences serialization
-keep class com.example.data.model.** { *; }
-keep class com.example.data.privilege.** { *; }

# Ignore missing optional javax/annotation refs from transitive deps
-dontwarn org.jetbrains.annotations.**
-dontwarn javax.annotation.**
