plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ru.pairfiles.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "ru.pairfiles.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 2
        versionName = "1.1"
    }

        signingConfigs {
        create("release") {
            storeFile = file("pairfiles.keystore")
            storePassword = System.getenv("STORE_PASSWORD") ?: "7Xh#Nd52Kp-ws8YqMz"
            keyAlias = "pairfiles"
            keyPassword = System.getenv("KEY_PASSWORD") ?: "7Xh#Nd52Kp-ws8YqMz"
        }
    }


    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
}
