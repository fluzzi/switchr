# ProGuard / R8 rules for Switchr (com.switchr.app)
-keepattributes *Annotation*

# Shizuku SDK & reflective Shizuku.newProcess / ShizukuProvider integration
-keep class rikka.shizuku.** { *; }
-keep interface rikka.shizuku.** { *; }
