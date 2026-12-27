import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Signing key of a local release build; only in local.properties, never in the repo.
val local = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "de.mcdax.opentodowear"
    // The current AndroidX libraries require at least 37.1.
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "de.mcdax.opentodowear"
        minSdk = 30
        targetSdk = 36
        // Raise versionCode for every release.
        versionCode = 4
        versionName = "0.4.0"
    }

    // Release key, from local.properties (signing.storeFile, signing.storePassword, signing.keyAlias,
    // signing.keyPassword) or the environment (SIGNING_STORE_FILE, ...). Never in the repo.
    fun signing(key: String) = local.getProperty("signing.$key")
        ?: System.getenv("SIGNING_" + key.replace(Regex("([A-Z])"), "_$1").uppercase())
    val signingStore = signing("storeFile")?.let { file(it) }
    if (signingStore != null) {
        signingConfigs.create("release") {
            storeFile = signingStore
            storePassword = signing("storePassword")
            keyAlias = signing("keyAlias")
            keyPassword = signing("keyPassword")
        }
    }

    buildTypes {
        release {
            // R8 removes unused code and optimizes; on a weak watch the biggest lever for startup and jank.
            // It also translates src/main/baselineProfiles/baseline-prof.txt, which tells Android what to compile at
            // installation, to the names it assigns.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // With the release key if one is configured, otherwise with the debug key, so that a locally built
            // release can still update a debug install.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    // Generate the language list for the system's per-app language picker (Android 13+) from the values-* folders.
    androidResources {
        generateLocaleConfig = true
    }

    lint {
        // Calls to APIs newer than minSdk crash on old watches. Release builds only stop for fatal lint issues
        // (lintVitalRelease), so this one is fatal. The Tests workflow runs the whole lint (lintDebug).
        fatal += "NewApi"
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
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("androidx.wear.compose:compose-material3:1.7.2")
    implementation("androidx.wear.compose:compose-foundation:1.7.2")
    implementation("androidx.wear.compose:compose-navigation:1.7.2")
    // Typing and dictating with the watch's own input screen.
    implementation("androidx.wear:wear-input:1.2.0")
    // Tiles and watch face complications.
    implementation("androidx.wear.tiles:tiles:1.6.2")
    implementation("androidx.wear.protolayout:protolayout-material3:1.4.2")
    implementation("androidx.concurrent:concurrent-futures:1.3.0")
    implementation("androidx.wear.watchface:watchface-complications-data-source-ktx:1.3.0")
    // The running timer on the watch face.
    implementation("androidx.wear:wear-ongoing:1.1.1")
    // Background sync.
    implementation("androidx.work:work-runtime:2.12.0")
    // Server API.
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    // "Sign in on phone": the QR code (MIT, no dependencies).
    implementation("io.nayuki:qrcodegen:1.8.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
}
