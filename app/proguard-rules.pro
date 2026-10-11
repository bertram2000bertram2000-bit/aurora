# Aurora release build: R8 shrinks and optimizes the code (Compose in particular runs much faster optimized), but
# nothing is renamed (-dontobfuscate), so stack traces in Settings → Debug log stay readable.
-dontobfuscate

# The Shizuku bridge runs in another process, loaded by class name from this APK, and talks over AIDL.
-keep class com.aurora.agent.service.SystemBridgeService { *; }
-keep class com.aurora.agent.service.ISystemBridge { *; }
-keep class com.aurora.agent.service.ISystemBridge$** { *; }
-keep class com.aurora.agent.service.VirtualDisplayHost { *; }
-keep class com.aurora.agent.service.ShellTaskRunner { *; }
-keep class com.aurora.agent.service.ShellTaskRunner$** { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }

# Receivers and services named in the manifest are kept by AGP; these are reached through PendingIntents too.
-keep class com.aurora.agent.service.** extends android.content.BroadcastReceiver { *; }

# Enum names are stored in saved chats and settings (valueOf by name).
-keepclassmembers enum com.aurora.agent.** { *; }

-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*, SourceFile, LineNumberTable

# Libraries compiled against hidden Android APIs or optional dependencies: never fail the build on a missing class.
-dontwarn rikka.**
-dontwarn moe.shizuku.**
-dontwarn org.jetbrains.annotations.**
-dontwarn javax.annotation.**
-dontwarn kotlinx.coroutines.debug.**
# -dontwarn matches the *missing* class (e.g. hidden android.* APIs Shizuku compiles against), so cover them all:
# a reference that can't be resolved here behaves exactly as it does without R8.
-dontwarn android.**
-dontwarn com.android.**
-dontwarn dalvik.**
-dontwarn **
