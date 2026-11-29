plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release version comes from the git tag in CI (YYYY.MM.N, see scripts/version.sh);
// local builds use the fallback.
val versionNameProp = (findProperty("appVersionName") as String?) ?: "2026.11.1"
val versionParts = versionNameProp.split(".").map { it.toIntOrNull() ?: 0 }
val versionCodeComputed = versionParts.getOrElse(0) { 0 } * 10000 +
        versionParts.getOrElse(1) { 0 } * 100 + versionParts.getOrElse(2) { 0 }

android {
    namespace = "com.targettriangle.airplaytv"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.targettriangle.airplaytv"
        minSdk = 24
        targetSdk = 36
        versionCode = versionCodeComputed
        versionName = versionNameProp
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
        create("sideload") {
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
        debug { signingConfig = signingConfigs.getByName("sideload") }
        release {
            isMinifyEnabled = false
            // Without the release key (local builds) the release APK is signed with the debug key.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("sideload")
        }
    }

    buildFeatures { buildConfig = true }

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
