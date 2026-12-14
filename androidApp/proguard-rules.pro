# Reproducible builds: F-Droid documents that some R8 optimizations
# are non-deterministic between build runs, and classes.dex still
# differed after serial R8 and the ServiceLoader keeps below.
# Disable the two order-sensitive R8 phases, optimization and
# renaming, while keeping shrinking and resource shrinking on.
-dontoptimize
-dontobfuscate

# Keeping these classes also disables the ServiceLoader
# optimization for them, per F-Droid guidance.
-keep class kotlinx.coroutines.CoroutineExceptionHandler
-keep class kotlinx.coroutines.internal.MainDispatcherFactory
