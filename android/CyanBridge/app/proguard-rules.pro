# Release shrinking, conservative: R8 only removes unreachable code and resources.
# No renaming and no optimization, so enum lookups (AssistantMode.valueOf,
# TranslateLanguage.valueOf), Compose reflection, TTS/BLE callbacks and Play stack traces behave
# exactly as in the unminified builds this app was verified with on the M89-S.
# The debug APK we hand out is not minified at all (see build.gradle.kts).
-dontobfuscate
-dontoptimize
-keepattributes Signature,InnerClasses,EnclosingMethod,Exceptions,SourceFile,LineNumberTable
-keepattributes *Annotation*,RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,AnnotationDefault

# The app itself: BLE protocol, Live wire format, controllers, prefs and Compose screens.
-keep class com.parkjunuk.m89assistant.** { *; }

# Enums are read back by name from SharedPreferences ("GENERAL", "JAPANESE") and by the
# serialization of UiState defaults.
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Native methods anywhere keep their names (vendor-free here, kept for safety).
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }

# OkHttp / Okio: optional platform integrations the app never ships.
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
