import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val signing = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use(::load)
}

android {
    namespace = "app.twining"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "app.twining"
        minSdk = 29
        // Staying below 37 avoids the local network runtime permission.
        targetSdk = 36
        versionCode = (findProperty("testCode") as String?)?.toInt() ?: 7
        versionName = "1.4.1"
        // -PupdateUrl points a test build at a local copy of the update feed.
        buildConfigField("String", "UPDATE_URL", "\"${findProperty("updateUrl") ?: "https://github.com/parth-kp/twining/releases/latest/download/update.json"}\"")
        // How long the app must be left alone before it updates itself.
        buildConfigField("int", "REST_SECONDS", if (hasProperty("updateUrl")) "3" else "300")
        manifestPlaceholders["cleartext"] = hasProperty("updateUrl").toString()
    }

    signingConfigs {
        if (signing.isNotEmpty()) create("release") {
            storeFile = file(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("storePassword")
        }
    }

    buildTypes {
        debug { buildConfigField("boolean", "ADB_PAIRING", "true") }
        release {
            // -PadbPairing lets the live test pair a shrunk build. Never ship an APK built with it.
            buildConfigField("boolean", "ADB_PAIRING", project.hasProperty("adbPairing").toString())
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":core"))
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    implementation("com.google.zxing:core:3.6.0")
    // The scanner drags in a Fragment release that breaks permission results.
    constraints { implementation("androidx.fragment:fragment:1.8.9") }
}
