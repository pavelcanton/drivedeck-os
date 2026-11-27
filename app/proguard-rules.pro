# Keep Android manifest components & Compose runtime classes clean
-keep public class tools.hulauncher.MainActivity
-keep public class tools.hulauncher.LacettiApp
-keep public class tools.hulauncher.service.TelemetryService
-keep public class tools.hulauncher.service.MediaNotificationListener

# Preserve persisted enum classes used by PrefsStore, WidgetLayoutEngine, and SettingsBackupCodec (valueOf/values)
-keep enum tools.hulauncher.domain.LauncherSkin { *; }
-keep enum tools.hulauncher.domain.TextTintMode { *; }
-keep enum tools.hulauncher.domain.ThemeOverrideMode { *; }
-keep enum tools.hulauncher.domain.WidgetType { *; }
-keep enum tools.hulauncher.domain.WidgetSize { *; }
-keep enum tools.hulauncher.domain.SpeedLimitPreset { *; }
-keep enum tools.hulauncher.domain.AutoLaunchTarget { *; }
-keep enum tools.hulauncher.domain.TripCardMode { *; }
-keep enum tools.hulauncher.domain.ObdPid { *; }
-keep enum tools.hulauncher.domain.ObdMetricKind { *; }
-keep enum tools.hulauncher.domain.ObdGaugePreset { *; }
-keep enum tools.hulauncher.domain.TripCellKind { *; }
-keep enum tools.hulauncher.domain.SpeedSource { *; }
-keep enum tools.hulauncher.domain.SpeedoSubMetric { *; }
-keep enum tools.hulauncher.domain.QuickActionKind { *; }
-keep enum tools.hulauncher.domain.WeatherDetailMode { *; }
-keepclassmembers enum tools.hulauncher.domain.LauncherSkin {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum tools.hulauncher.domain.TextTintMode {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum tools.hulauncher.domain.ThemeOverrideMode {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum tools.hulauncher.domain.WidgetType {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum tools.hulauncher.domain.WidgetSize {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum tools.hulauncher.domain.SpeedLimitPreset {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum tools.hulauncher.domain.AutoLaunchTarget {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum tools.hulauncher.domain.TripCardMode {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum tools.hulauncher.domain.ObdPid {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum tools.hulauncher.domain.ObdMetricKind {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum tools.hulauncher.domain.ObdGaugePreset {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum tools.hulauncher.domain.TripCellKind {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum tools.hulauncher.domain.SpeedSource {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum tools.hulauncher.domain.SpeedoSubMetric {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum tools.hulauncher.domain.QuickActionKind {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclassmembers enum tools.hulauncher.domain.WeatherDetailMode {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Strip verbose, debug, and info logging calls in release builds
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# Strip Kotlin runtime null-check parameter/expression string tables in release builds
-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
    public static void checkNotNullParameter(java.lang.Object, java.lang.String);
    public static void checkExpressionValueIsNotNull(java.lang.Object, java.lang.String);
    public static void checkReturnedValueIsNotNull(java.lang.Object, java.lang.String);
}

# Preserve Kotlin coroutines & Compose stability metadata
-dontwarn kotlinx.coroutines.**
-dontwarn org.jetbrains.annotations.**
