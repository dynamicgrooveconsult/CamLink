import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.camlink"
    compileSdk = 36

    packaging { jniLibs { pickFirsts += "**/libc++_shared.so" } }      // two libraries ship the same C++ runtime

    defaultConfig {
        applicationId = "com.dynamicgroove.camlink"
        minSdk = 26
        // Play Store builds (-Pplay) must target Android 16 (API 36); the sideload APK keeps 34 so its behaviour never changes.
        targetSdk = if (project.hasProperty("play")) 36 else 34
        versionCode = 46
        versionName = "0.18.2"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    signingConfigs {
        create("groove") {
            storeFile = file("groove.keystore")
            storePassword = "groovecam"
            keyAlias = "groove"
            keyPassword = "groovecam"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Fixed key: every new build installs over the old one (after a one-time uninstall of builds made before 0.3.0).
            signingConfig = signingConfigs.getByName("groove")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    lint { checkReleaseBuilds = false; abortOnError = false }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("io.github.thibaultbee.srtdroid:srtdroid-core:1.10.1")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")   // AI background removal (runs on the phone)
    implementation("com.herohan:UVCAndroid:1.0.13")      // USB / HDMI-capture cameras (UVC)
}

// Some libraries declare a newer compileSdk than AGP supports; skip that metadata check.
tasks.matching { it.name.contains("AarMetadata") }.configureEach {
    enabled = false
}
