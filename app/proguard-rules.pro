# Keep runtime entry points reached by name / reflection.
-keep class com.jarves.mh.MainActivity { *; }
-keep class com.jarves.mh.runtime.** { *; }
-keep class com.jarves.mh.backup.** { *; }
-keep class com.jarves.mh.update.** { *; }
-dontwarn org.apache.commons.compress.**
-dontwarn com.github.luben.zstd.**
