plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python")
}

// The single Omni Node version (repo VERSION): the APK, the desktop zips and the core's version line
// all read it, so every platform shows the same number.
val nodeVersion = rootProject.file("VERSION").readText().trim()
val nodeVersionParts = nodeVersion.substringBefore('-').split('.').map { it.toInt() }

// One stable signing key, so a new Omni Node installs over the old one (the in-app update needs that).
// CI writes the keystore from repo secrets and sets these; without them (local builds, or before the
// secrets exist) the APK falls back to Gradle's per-machine debug key, which Android treats as another app.
// ABIs this APK carries. Default = the released app-debug.apk (arm64-v8a + x86_64), unchanged.
// CI's apk-armeabi-v7a job builds a separate 32-bit APK for older phones with -PomniAbis=armeabi-v7a
// (same code, same daemon, same features). Chaquopy only ships 32-bit Python up to 3.11, so moving
// chaquopy's version past 3.11 would end the 32-bit APK.
val omniAbis = (findProperty("omniAbis") as String?)?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
    ?.takeIf { it.isNotEmpty() } ?: listOf("arm64-v8a", "x86_64")

val omniKeystore = System.getenv("OMNI_SIGNING_KEYSTORE")?.takeIf { it.isNotBlank() }?.let { file(it) }?.takeIf { it.isFile }

android {
    namespace = "com.omniverse.node"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.omniverse.node"
        minSdk = 26
        targetSdk = 35
        // 0.5.0 -> 500 (0.4.0 was versionCode 6, so this keeps increasing)
        versionCode = nodeVersionParts[0] * 10000 + nodeVersionParts[1] * 100 + nodeVersionParts[2]
        versionName = nodeVersion
        ndk { abiFilters += omniAbis }
        // Which APK this is, so the in-app update picks the release asset for the same ABIs
        // (omni_node_entry.pick_apk_release): "armeabi-v7a" for the 32-bit APK, else "arm64-v8a,x86_64".
        buildConfigField("String", "OMNI_ABIS", "\"${omniAbis.joinToString(",")}\"")
    }

    buildFeatures { buildConfig = true }   // BuildConfig.VERSION_NAME: the installed version the updater compares

    signingConfigs {
        if (omniKeystore != null) {
            create("omni") {
                storeFile = omniKeystore
                storePassword = System.getenv("OMNI_SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("OMNI_SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("OMNI_SIGNING_KEY_PASSWORD")?.takeIf { it.isNotEmpty() }
                    ?: System.getenv("OMNI_SIGNING_STORE_PASSWORD")
            }
        }
    }

    buildTypes {
        // The released APK is still the debug build type (app-debug.apk), now signed with the stable key.
        debug {
            if (omniKeystore != null) signingConfig = signingConfigs.getByName("omni")
        }
        release {
            isMinifyEnabled = false
            if (omniKeystore != null) signingConfig = signingConfigs.getByName("omni")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // FileProvider only: hands the downloaded update APK to Android's installer.
    implementation("androidx.core:core:1.13.1")
    // QR pairing (0.6.0): ZXing embedded scanner, no Google Play services. 4.3.0 = newest stable (minSdk 24).
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}

chaquopy {
    defaultConfig {
        version = "3.11"
        pip {
            // The daemon's only third-party dependency (Ed25519 via omni_signing).
            install("cryptography")
        }
        // Keep the APK and cold start small: compile to .pyc, no source.
        pyc { src = true }
    }
}
