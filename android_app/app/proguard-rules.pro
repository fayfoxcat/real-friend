# Keep libadb-android & native SPAKE2 JNI
-keep class io.github.muntashirakon.adb.** { *; }
-keep class io.github.muntashirakon.spake2.** { *; }
-dontwarn io.github.muntashirakon.**

# Keep Conscrypt JNI & reflection-loaded OpenSSLProvider
-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**

# Keep ML Kit Chinese Text Recognition reflection & JNI
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.libraries.vision.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn javax.annotation.**
-dontwarn sun.misc.Unsafe
