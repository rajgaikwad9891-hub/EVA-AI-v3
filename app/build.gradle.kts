import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

// Optional personal-prototype seed: put GEMINI_API_KEY=... in local.properties (git-ignored).
// It is only used to pre-fill the encrypted on-device store on first launch.
// Anyone who has an APK built with it can extract it, so never share such an APK.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val seedKey: String = localProps.getProperty("GEMINI_API_KEY", "")

android {
    namespace = "com.eva.ai"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.eva.ai"
        minSdk = 26
        targetSdk = 35
        versionCode = 11
        versionName = "3.9.0"
        buildConfigField("String", "SEED_API_KEY", "\"${seedKey.replace("\\", "\\\\").replace("\"", "\\\"")}\"")
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        getByName("debug") {
            val fixedDebug = file("eva-debug.keystore")
            if (fixedDebug.exists()) {
                storeFile = fixedDebug
                storePassword = "eva_debug_pass"
                keyAlias = "eva_debug"
                keyPassword = "eva_debug_pass"
            }
        }
        create("release") {
            // Provide these via local.properties or environment variables (see README).
            val ks = localProps.getProperty("RELEASE_STORE_FILE") ?: System.getenv("RELEASE_STORE_FILE")
            if (ks != null) {
                storeFile = file(ks)
                storePassword = localProps.getProperty("RELEASE_STORE_PASSWORD") ?: System.getenv("RELEASE_STORE_PASSWORD")
                keyAlias = localProps.getProperty("RELEASE_KEY_ALIAS") ?: System.getenv("RELEASE_KEY_ALIAS")
                keyPassword = localProps.getProperty("RELEASE_KEY_PASSWORD") ?: System.getenv("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            val rel = signingConfigs.getByName("release")
            if (rel.storeFile != null) signingConfig = rel
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.8.3")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Offline wake-word & speech engine (16 KB page-size aligned for Android 15/16)
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    implementation("com.alphacephei:vosk-android:0.3.75@aar")

    // On-device MediaPipe Tasks (Smart Memory, Hand Gestures, Offline Gemma) + CameraX
    implementation("com.google.mediapipe:tasks-text:0.10.35")
    implementation("com.google.mediapipe:tasks-vision:0.10.35")
    implementation("com.google.mediapipe:tasks-genai:0.10.35")
    implementation("androidx.camera:camera-core:1.4.2")
    implementation("androidx.camera:camera-camera2:1.4.2")
    implementation("androidx.camera:camera-lifecycle:1.4.2")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
