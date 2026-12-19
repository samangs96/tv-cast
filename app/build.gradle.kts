plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.saman.tvcast"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.saman.tvcast"
        minSdk = 21
        targetSdk = 34
        versionCode = 6
        versionName = "1.4.1"
    }

    // One fixed debug-style key (like Android's own debug.keystore, not a secret), so that
    // every build - on GitHub or in Android Studio - installs over the previous version.
    signingConfigs {
        create("fixed") {
            storeFile = file("tvcast-debug.jks")
            storePassword = "android"
            keyAlias = "tvcast"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("fixed")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fixed")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
}
