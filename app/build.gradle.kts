import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.dmitry.obd2prolink"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.dmitry.obd2prolink"
        minSdk = 26
        targetSdk = 36
        // CI passes -PciVersionCode / -PciVersionName so every build installs as an update.
        versionCode = (project.findProperty("ciVersionCode") as String?)?.toIntOrNull() ?: 7
        versionName = (project.findProperty("ciVersionName") as String?) ?: "3.3.0"
        // Build date/time (Eastern) shown in the app's About popup.
        val builtAt = ZonedDateTime.now(ZoneId.of("America/New_York"))
        buildConfigField("String", "BUILD_DATE",
            "\"" + builtAt.format(DateTimeFormatter.ofPattern("yyyy-MM-dd")) + "\"")
        buildConfigField("String", "BUILD_TIME",
            "\"" + builtAt.format(DateTimeFormatter.ofPattern("h:mm a 'ET'", Locale.US)) + "\"")
    }

    buildFeatures {
        buildConfig = true
    }

    // Permanent signing key, supplied only by GitHub Actions secrets (never stored in the repo).
    // Without the secrets the build falls back to the throwaway debug key, as before.
    val keystorePath = System.getenv("ANDROID_KEYSTORE_FILE")
    val hasPermanentKey = !keystorePath.isNullOrBlank() && file(keystorePath).exists()
    signingConfigs {
        if (hasPermanentKey) {
            create("permanent") {
                storeFile = file(keystorePath!!)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS") ?: System.getenv("ANDROID_KEYSTORE_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            if (hasPermanentKey) signingConfig = signingConfigs.getByName("permanent")
        }
        release {
            if (hasPermanentKey) signingConfig = signingConfigs.getByName("permanent")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }


}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.android.billingclient:billing-ktx:8.3.0")
    implementation("androidx.car.app:app:1.7.0")
    implementation("androidx.car.app:app-projected:1.7.0")
}
