# Keep libadb-android & native SPAKE2 JNI
-keep class io.github.muntashirakon.adb.** { *; }
-keep class io.github.muntashirakon.spake2.** { *; }
-dontwarn io.github.muntashirakon.**

# Keep Conscrypt JNI & reflection-loaded OpenSSLProvider
-keep class org.conscrypt.** { *; }
-dontwarn org.conscrypt.**

# Keep only the BouncyCastle provider & RSA/SHA256/X509 classes needed by self-signed ADB cert generation
-keep class org.bouncycastle.jce.provider.BouncyCastleProvider { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.RSA$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.rsa.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.X509$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.x509.** { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA256$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA256** { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA1$Mappings { *; }
-keep class org.bouncycastle.jcajce.provider.digest.SHA1** { *; }
-keep class org.bouncycastle.crypto.digests.SHA256Digest { *; }
-keep class org.bouncycastle.crypto.engines.AESEngine { *; }
-keep class org.bouncycastle.crypto.generators.HKDFBytesGenerator { *; }
-keep class org.bouncycastle.crypto.modes.GCMBlockCipher { *; }
-dontwarn org.bouncycastle.**

# Keep ML Kit Chinese Text Recognition reflection & JNI
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.libraries.vision.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn javax.annotation.**
-dontwarn sun.misc.Unsafe
