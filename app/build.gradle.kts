plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.hubbub0.blabla"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.hubbub0.blabla"
        minSdk = 30
        targetSdk = 35
        // GitHub builds number themselves from the run number so each one installs over the last (0.3.0 was 3).
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0) + 3
        versionName = "0.3.0"
        ndk { abiFilters += "arm64-v8a" }
    }

    // The shared key that signed 0.3, so new builds install over it without losing settings.
    // It is never committed (the repo is public): GitHub builds write it from a secret, a local build
    // can drop it in signing/. Without it the build falls back to the normal debug key.
    val sharedKey = rootProject.file(System.getenv("BLABLA_KEYSTORE") ?: "signing/blabla.jks")
    val keyPass = System.getenv("BLABLA_KEYSTORE_PASSWORD") ?: "blabla"
    if (sharedKey.exists()) {
        signingConfigs {
            create("shared") {
                storeFile = sharedKey
                storePassword = keyPass
                keyAlias = "blabla"
                keyPassword = keyPass
            }
        }
    }
    buildTypes {
        if (sharedKey.exists()) debug { signingConfig = signingConfigs.getByName("shared") }
        release {
            isMinifyEnabled = false
            if (sharedKey.exists()) signingConfig = signingConfigs.getByName("shared")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isReturnDefaultValues = true }
    androidResources { noCompress += "onnx" }
    packaging { jniLibs { useLegacyPackaging = false } }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
