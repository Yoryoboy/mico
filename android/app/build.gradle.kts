plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.mico"
    compileSdk = 36
    // RNNoise (noise suppression) is native: sdkmanager "ndk;27.2.12479018" "cmake;3.22.1"
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "dev.mico"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk {
            // 32- and 64-bit ARM phones and tablets; no x86 emulators, to keep the APK small.
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                // 16 KB page-size devices (Android 15+) need 16 KB-aligned segments.
                arguments += "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    androidResources {
        // RNNoise's model is read with AssetManager.openFd, which needs it uncompressed.
        // Deflating it would save only ~100 KB: the weights are mostly high-entropy int8.
        noCompress += "rnn"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
