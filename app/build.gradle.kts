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
        // Im GitHub-Build zaehlt die Laufnummer hoch, damit jede neue APK sich als Update ueber
        // die alte installiert (Android verweigert niedrigere versionCodes).
        val buildNr = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
        versionCode = if (buildNr != null) 100 + buildNr else 3
        versionName = "1.2-offline" + (if (buildNr != null) " (Build $buildNr)" else "")
    }

    // Fester Signaturschluessel aus der CI (Secret). Ohne ihn signiert Gradle mit einem
    // zufaelligen Debug-Schluessel – dann klappt kein Update ueber die installierte App.
    signingConfigs {
        getByName("debug") {
            System.getenv("PARKGUARD_KEYSTORE")?.takeIf { file(it).exists() }?.let {
                storeFile = file(it)
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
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
    // Lokale Erfassungsseiten ueber https://appassets.androidplatform.net (sicherer Ursprung fuer Kamera/GPS)
    implementation("androidx.webkit:webkit:1.11.0")
    // GiroCode (QR) fuer das Offline-Ticket
    implementation("com.google.zxing:core:3.5.3")
}
