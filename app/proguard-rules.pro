# ProGuard / R8 rules for Switchr (com.switchr.app)

# 1. Preserve annotations, generic signatures, enclosing metadata, and sanitized stacktrace lines
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# 2. Shizuku SDK & reflective Shizuku.newProcess / AIDL Binder wrappers (TKT-007)
-keep class rikka.shizuku.** { *; }
-keep interface rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep interface moe.shizuku.** { *; }

# 3. Explicit AndroidManifest entry points (defense-in-depth alongside AAPT2 generated keeps)
-keep class com.switchr.app.ui.MainActivity { public <init>(); }
-keep class com.switchr.app.service.SwitchrAccessibilityService { public <init>(); }
-keep class com.switchr.app.service.SwitchrNotificationListenerService { public <init>(); }

# 4. Preserve enum constant names & lookup methods used by DataStore codecs and .icache keys
-keepclassmembers enum com.switchr.app.** {
    <fields>;
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# 5. Keep readable simpleNames (allowshrinking) for diagnostic telemetry & error classification
-keepnames class com.switchr.app.privileged.*Exception
-keepnames interface com.switchr.app.privileged.CloseAppResult
-keepnames class * implements com.switchr.app.privileged.CloseAppResult
-keepnames interface com.switchr.app.mru.SystemActionResult
-keepnames class * implements com.switchr.app.mru.SystemActionResult
