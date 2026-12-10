plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.dark.browser"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.dark.browser"
        minSdk = 24
        targetSdk = 34
        versionCode = 8
        versionName = "1.0.7"
    }
    signingConfigs {
        create("release") {
            val storePath = System.getenv("ANDROID_SIGNING_STORE_FILE")
            if (!storePath.isNullOrBlank()) storeFile = file(storePath)
            storePassword = System.getenv("ANDROID_SIGNING_STORE_PASSWORD")
            keyAlias = System.getenv("ANDROID_SIGNING_KEY_ALIAS")
            keyPassword = System.getenv("ANDROID_SIGNING_KEY_PASSWORD")
        }
    }
    dependencies {\n        implementation("androidx.biometric:biometric:1.1.0")\n    }\n    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
