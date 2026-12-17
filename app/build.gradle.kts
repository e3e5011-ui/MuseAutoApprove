plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.jinping.museauto"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    lint { checkReleaseBuilds = false; abortOnError = false }
    buildFeatures { buildConfig = true }
    defaultConfig {
        applicationId = "com.jinping.museauto"
        minSdk = 26
        targetSdk = 35
        versionCode = 12
        versionName = "1.6.2"
    }
    // 仓库根目录有 release.jks 时用正式签名，否则回退 debug 签名（保证 CI / 干净检出能直接出包）
    val releaseJks = rootProject.file("release.jks")
    signingConfigs {
        if (releaseJks.exists()) {
            create("rel") {
                storeFile = releaseJks
                storePassword = System.getenv("KS_PASS") ?: "museauto"
                keyAlias = "museauto"
                keyPassword = System.getenv("KS_PASS") ?: "museauto"
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (releaseJks.exists()) signingConfigs.getByName("rel") else signingConfigs.getByName("debug")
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
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
