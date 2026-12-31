# Keep runtime entry points reached by name / reflection.
-keep class com.jarves.mh.MainActivity { *; }
-keep class com.jarves.mh.runtime.** { *; }
-keep class com.jarves.mh.backup.** { *; }
-keep class com.jarves.mh.update.** { *; }
-dontwarn org.apache.commons.compress.**
-dontwarn com.github.luben.zstd.**

# Core bundle extraction: commons-compress loads its zstandard codec and the
# zstd-jni native bindings by name, so R8 must not strip or rename them.
-keep class com.github.luben.zstd.** { *; }
-keep class org.apache.commons.compress.compressors.zstandard.** { *; }
-keep class org.apache.commons.compress.archivers.tar.** { *; }
-keep class org.yaml.snakeyaml.** { *; }
-dontwarn java.beans.**
