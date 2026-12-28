import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.eazaz.ezplayer"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.eazaz.ezplayer"
        minSdk = 30
        targetSdk = 35
        versionCode = 4
        versionName = "1.3"
        ndk { abiFilters += "arm64-v8a" }
    }

    // One fixed key, so every new build installs over the old one and keeps your data
    signingConfigs {
        create("fixed") {
            storeFile = file("ezplayer.keystore")
            storePassword = "ezplayer"
            keyAlias = "ezplayer"
            keyPassword = "ezplayer"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("fixed")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs { pickFirsts += "**/libc++_shared.so" }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    val media3 = "1.9.0"
    implementation("androidx.media3:media3-common:$media3")
    implementation("androidx.media3:media3-datasource:$media3")
    implementation("androidx.media3:media3-extractor:$media3")
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("com.google.guava:guava:33.3.1-android")
    // VLC's engine, the main player
    implementation("org.videolan.android:libvlc-all:3.7.6")
    // FFmpeg sound decoders: Dolby Digital, Dolby Digital Plus, TrueHD, DTS
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:$media3+1")
}
