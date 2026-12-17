plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.jinping.museauto"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    lint { checkReleaseBuilds = false; abortOnError = false }
    defaultConfig {
        applicationId = "com.jinping.museauto"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "1.3.0"
    }
    signingConfigs {
        create("rel") {
            storeFile = file("../release.jks")
            storePassword = System.getenv("KS_PASS") ?: "museauto"
            keyAlias = "museauto"
            keyPassword = System.getenv("KS_PASS") ?: "museauto"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            val ks = file("../release.jks")
            signingConfig = if (ks.exists()) signingConfigs.getByName("rel") else signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}
dependencies {
    compileOnly("de.robv.android.xposed:api:82")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.8.1")
}
