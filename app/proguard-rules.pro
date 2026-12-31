# Self-contained Android R8 optimization rules (inlined from AGP proguard-android-optimize.txt
# WITHOUT the blanket `-keepclassmembers enum *` rule, freeing R8 EnumUnboxing on ~90 unpersisted enums
# to reclaim single-DEX headroom while keeping all 17 persisted domain enums explicitly below).
-allowaccessmodification
-repackageclasses ''

-keepattributes AnnotationDefault,
                EnclosingMethod,
                InnerClasses,
                RuntimeVisibleAnnotations,
                RuntimeVisibleParameterAnnotations,
                RuntimeVisibleTypeAnnotations,
                Signature

-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

-keepclassmembers public class * extends android.view.View {
    void set*(***);
    *** get*();
}

-keepclassmembers class * extends android.app.Activity {
    public void *(android.view.View);
}

-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}

-dontnote android.support.**
-dontnote androidx.**
-dontwarn android.support.**
-dontwarn androidx.**

-keep class android.support.annotation.Keep
-keep @android.support.annotation.Keep class * {*;}
-keepclasseswithmembers class * {
    @android.support.annotation.Keep <methods>;
}
-keepclasseswithmembers class * {
    @android.support.annotation.Keep <fields>;
}
-keepclasseswithmembers class * {
    @android.support.annotation.Keep <init>(...);
}

-dontnote org.apache.http.**
-dontnote android.net.http.**
-dontnote java.lang.invoke.**

# Keep Android manifest components & Compose runtime classes clean
-keep public class tools.hulauncher.MainActivity { public <init>(); }
-keep public class tools.hulauncher.LacettiApp { public <init>(); }
-keep public class tools.hulauncher.service.TelemetryService { public <init>(); }
-keep public class tools.hulauncher.service.MediaNotificationListener { public <init>(); }

# Preserve persisted enum classes used by PrefsStore, WidgetLayoutEngine, and SettingsBackupCodec (valueOf/values)
-keep enum tools.hulauncher.domain.LauncherSkin { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep enum tools.hulauncher.domain.TextTintMode { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep enum tools.hulauncher.domain.ThemeOverrideMode { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep enum tools.hulauncher.domain.WidgetType { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep enum tools.hulauncher.domain.WidgetSize { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep enum tools.hulauncher.domain.SpeedLimitPreset { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep enum tools.hulauncher.domain.AutoLaunchTarget { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep enum tools.hulauncher.domain.TripCardMode { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep enum tools.hulauncher.domain.ObdPid { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep enum tools.hulauncher.domain.ObdMetricKind { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep enum tools.hulauncher.domain.ObdGaugePreset { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep enum tools.hulauncher.domain.TripCellKind { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep enum tools.hulauncher.domain.SpeedSource { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep enum tools.hulauncher.domain.SpeedoSubMetric { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep enum tools.hulauncher.domain.QuickActionKind { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep enum tools.hulauncher.domain.WeatherDetailMode { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }
-keep enum tools.hulauncher.domain.SavedPlaceIcon { <fields>; public static **[] values(); public static ** valueOf(java.lang.String); }

# Strip verbose, debug, and info logging calls in release builds
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int) return false;
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# Convert Kotlin runtime null-checks into compact fail-fast getClass() null checks without parameter string tables
-convertchecknotnull class kotlin.jvm.internal.Intrinsics {
    public static void checkNotNull(java.lang.Object, java.lang.String);
    public static void checkNotNullParameter(java.lang.Object, java.lang.String);
    public static void checkParameterIsNotNull(java.lang.Object, java.lang.String);
    public static void checkNotNullExpressionValue(java.lang.Object, java.lang.String);
    public static void checkExpressionValueIsNotNull(java.lang.Object, java.lang.String);
    public static void checkReturnedValueIsNotNull(java.lang.Object, java.lang.String);
}

# startup-runtime is excluded (InitializationProvider removed; ProfileInstaller runs post-Frame-1)
-dontwarn androidx.startup.**
# androidx.graphics:graphics-path is excluded (0 callers in app; avoids orphaned System.loadLibrary with 0 .so)
-dontwarn androidx.graphics.path.**
-assumenosideeffects class androidx.emoji2.text.EmojiCompat {
    public static boolean isConfigured() return false;
}

# Preserve Frame-1 ART startup audio controller from R8 horizontal merging (still obfuscated)
-keep,allowobfuscation class tools.hulauncher.persistence.AudioVolumeController { <init>(android.content.Context, int); }

# Preserve Kotlin coroutines & Compose stability metadata
-dontwarn kotlinx.coroutines.**
-dontwarn org.jetbrains.annotations.**
