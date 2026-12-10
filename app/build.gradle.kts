plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.mangatranslator"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.mangatranslator"
        minSdk = 26
        targetSdk = 34
        val build = System.getenv("VERSION_CODE")?.toInt() ?: 0
        versionCode = 100 + build
        versionName = "1.3.$build"
    }

    signingConfigs {
        create("release") {
            System.getenv("KEYSTORE_FILE")?.let {
                storeFile = file(it)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (System.getenv("KEYSTORE_FILE") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    // OCR tiếng Nhật (hỗ trợ cả chữ dọc và ngang)
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
    // OCR tiếng Trung giản thể/phồn thể (chữ dọc và ngang)
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    // Dịch offline bằng mô hình Google Translate
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")
}