import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val signingPropsFile = rootProject.file("keystore/signing.properties")
val signingProps = Properties().apply {
    if (signingPropsFile.exists()) {
        signingPropsFile.inputStream().use { load(it) }
    }
}

fun resolveSigning(propKey: String, envKey: String, defaultVal: String = ""): String {
    return System.getenv(envKey)?.takeIf { it.isNotBlank() }
        ?: signingProps.getProperty(propKey)?.takeIf { it.isNotBlank() }
        ?: defaultVal
}

val resolvedVersionName = (findProperty("appVersionName") as String?)?.removePrefix("v")?.takeIf { it.isNotBlank() } ?: "1.2.3"
val resolvedVersionCode = (findProperty("appVersionCode") as String?)?.toIntOrNull() ?: 10203

android {
    namespace = "com.realcheck.wechat"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.realcheck.wechat"
        minSdk = 26
        targetSdk = 34
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName

        // 仅保留 64 位 arm64-v8a（所有支持无线调试配对的 Android 11+ 主流机型均为 64 位）
        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        // 仅保留中英文资源，移除多国冗余字符串
        resourceConfigurations += listOf("zh", "zh-rCN", "en")
    }

    signingConfigs {
        create("release") {
            val ksPath = resolveSigning("storeFile", "KEYSTORE_FILE", "../keystore/wechat_checker_release.jks")
            val ksFile = file(ksPath)
            if (ksFile.exists()) {
                storeFile = ksFile
                storePassword = resolveSigning("storePassword", "KEYSTORE_PASSWORD")
                keyAlias = resolveSigning("keyAlias", "KEY_ALIAS", "wechat_checker")
                keyPassword = resolveSigning("keyPassword", "KEY_PASSWORD")
            }
            enableV1Signing = false
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            val relSigning = signingConfigs.getByName("release")
            if (relSigning.storeFile?.exists() == true) {
                signingConfig = relSigning
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    buildFeatures {
        aidl = false
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            // 启用 APK 内 so 压缩，大幅缩减 ML Kit 与 Conscrypt 原生库体积
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/*.kotlin_module",
                "kotlin/**",
                "org/bouncycastle/pqc/**",
                "org/bouncycastle/x509/CertPathReviewerMessages*.properties"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // 本机无线调试 ADB TLS 配对（SPAKE2）与本机 ADB Shell 通信（自签证书改用纯 JDK DER，零 BouncyCastle 依赖）
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")

    // 离线中文文本识别（Google ML Kit）
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    testImplementation("org.json:json:20240303")
}
