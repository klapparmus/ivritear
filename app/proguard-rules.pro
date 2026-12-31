# Preserve ML Kit GenAI / AICore classes & Kotlin metadata for runtime reflection
-keep class com.google.mlkit.genai.** { *; }
-keep class com.google.android.gms.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**

# Keep Kotlin coroutines & Compose runtime classes
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Strip debug/verbose Logcat calls in release builds
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
}
