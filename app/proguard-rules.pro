# Preserve ML Kit GenAI / AICore classes
-keep class com.google.mlkit.genai.** { *; }

# Strip debug/verbose Logcat calls in release builds
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
