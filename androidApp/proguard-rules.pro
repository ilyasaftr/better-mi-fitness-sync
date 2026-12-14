# Reproducible builds: R8 ServiceLoader optimization can emit the
# service list in a different order between build runs. Keeping these
# classes disables that optimization for them, per F-Droid guidance.
-keep class kotlinx.coroutines.CoroutineExceptionHandler
-keep class kotlinx.coroutines.internal.MainDispatcherFactory
