plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.scanresi.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.scanresi.app"
        minSdk = 24
        targetSdk = 34
        // Naikkan KEDUANYA tiap rilis. versionName harus sama dengan tag GitHub (tanpa huruf v).
        versionCode = 13
        versionName = "2.0.0"

        // Hanya prosesor HP modern, supaya APK jauh lebih kecil (update lebih cepat diunduh)
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // Kunci tanda tangan tetap, diisi lewat variabel lingkungan (GitHub Actions secrets).
    // Tanpa variabel ini (build lokal biasa) dipakai kunci debug.
    val releaseKeystore: String? = System.getenv("KEYSTORE_FILE")
    signingConfigs {
        create("release") {
            if (releaseKeystore != null) {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // Build dari Android Studio memakai ID paket berbeda, jadi terpasang berdampingan
            // dengan versi GitHub dan tidak pernah bentrok tanda tangan.
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = false
            signingConfig = if (releaseKeystore != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    val cameraX = "1.3.4"
    implementation("androidx.camera:camera-core:$cameraX")
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")

    // ML Kit (model ikut di dalam APK, jadi jalan offline)
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")

    // Pembaca barcode cadangan (Java murni, tidak butuh Google Play Services)
    implementation("com.google.zxing:core:3.5.3")
}
