# Reproducible builds: F-Droid documents that some R8 optimizations
# are non-deterministic between build runs, and classes.dex still
# differed after serial R8 and the ServiceLoader keeps below.
# Disable R8 optimization, the phase F-Droid flags as
# non-deterministic, while keeping shrinking, renaming, and
# resource shrinking on to limit size growth.

# Keeping these classes also disables the ServiceLoader
# optimization for them, per F-Droid guidance.
-keep class kotlinx.coroutines.CoroutineExceptionHandler
-keep class kotlinx.coroutines.internal.MainDispatcherFactory

# Logging hardening: strip debug/info logcat calls in release builds.
# AppLog still captures redacted info lines in its buffer/persisted
# ring for diagnostics; warn/error logcat calls stay.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
