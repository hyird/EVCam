# WorkManager uses Room generated implementation names reflectively.
# Keep them stable when R8 is enabled for release APK shrinking.
-keep class androidx.work.impl.WorkDatabase { *; }
-keep class androidx.work.impl.WorkDatabase_Impl { *; }
-keep class androidx.work.impl.model.** { *; }

# Flyme Auto SystemUI discovers plugins by manifest service class and
# runtime interface/annotation names. Keep this ABI stable in release builds.
-keep class com.flyme.** { *; }
-keep class io.github.hyird.evcam.plugin.** { *; }
-keepattributes RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,AnnotationDefault
