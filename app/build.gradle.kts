plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Calendar versions: versionName YYYY.MM.N, versionCode YYYYMMNN (e.g. 2026.11.1 -> 20261101).
// Both are literals so F-Droid can read them from the tagged source; the release workflow
// checks they match the tag and each other.

android {
    namespace = "com.targettriangle.airplaytv"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.targettriangle.airplaytv"
        minSdk = 24
        targetSdk = 36
        versionCode = 20261102
        versionName = "2026.11.2"
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
        externalNativeBuild {
            cmake {
                // 16 KB page support (required by Google Play for apps targeting Android 15+).
                arguments += listOf("-DANDROID_STL=none", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
            }
        }
    }

    signingConfigs {
        // Debug builds: a key committed to this repo, so any machine's debug APK installs over
        // another's. It is public; never use it for anything distributed.
        // F-Droid's build deletes it; debug builds are then signed with the SDK's debug key.
        if (rootProject.file("keystore/sideload.keystore").exists()) create("sideload") {
            storeFile = rootProject.file("keystore/sideload.keystore")
            storePassword = "android"
            keyAlias = "sideload"
            keyPassword = "android"
        }
        // Release builds: the private key, provided by CI (GitHub secrets) through env vars.
        System.getenv("RELEASE_KEYSTORE")?.let { path ->
            create("release") {
                storeFile = file(path)
                storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug { signingConfigs.findByName("sideload")?.let { signingConfig = it } }
        release {
            isMinifyEnabled = false
            // Without the release key the release APK is left unsigned (F-Droid and
            // reproducible-build checks sign or compare it themselves).
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures { buildConfig = true }

    // No Google-encrypted dependency report in the APK/AAB signing block (F-Droid and
    // IzzyOnDroid flag it as an opaque blob).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging { jniLibs { useLegacyPackaging = false } }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    val media3 = "1.8.0"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-ui:$media3")
}
