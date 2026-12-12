plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.ahmsayed.litevlc"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.ahmsayed.litevlc"
        minSdk = 24
        targetSdk = 35
        versionCode = 120
        versionName = "1.2.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            val ks = rootProject.file("keystore/litevlc-release.jks")
            if (ks.exists()) {
                storeFile = ks
                storePassword = System.getenv("LITEVLC_KS_PASS") ?: "litevlc2026"
                keyAlias = System.getenv("LITEVLC_KEY_ALIAS") ?: "litevlc"
                keyPassword = System.getenv("LITEVLC_KEY_PASS") ?: "litevlc2026"
            }
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            val relSign = signingConfigs.findByName("release")
            signingConfig = if (relSign?.storeFile?.exists() == true) relSign else signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ""
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // Native libmpv Android engine (full FFmpeg lavfi acompressor/alimiter/highpass + HarfBuzz/FriBidi Arabic subtitles + AAudio/AudioTrack)
    implementation("io.github.abdallahmehiz:mpv-android-lib-android:0.2.2")

    // Lean AndroidX & Material (no heavy runtime frameworks -> ultra-fast startup & low RAM)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.media:media:1.7.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
