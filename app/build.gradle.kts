plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "de.epm.aussendienst"
    compileSdk = 34

    defaultConfig {
        applicationId = "de.epm.aussendienst"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "0.1-druckertest"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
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
    // Hintergrund-Uebertragung und stuendliche Erinnerung (auch bei geschlossener App)
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    // GiroCode (QR) fuer das Offline-Ticket
    implementation("com.google.zxing:core:3.5.3")
}
