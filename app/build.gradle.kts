import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Tests liegen bewusst NICHT im Repo (privat, mit lokalen Aufzeichnungen). Ordner mit java/ und resources/
// in local.properties (dalang.testsDir=...) oder Umgebungsvariable DALANG_TESTS_DIR; fehlt er, gibt es keine Tests.
val dalangTestsDir: File? = run {
    val props = Properties()
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { props.load(it) }
    (props.getProperty("dalang.testsDir") ?: System.getenv("DALANG_TESTS_DIR"))
        ?.let { file(it) }?.takeIf { it.isDirectory }
}

android {
    namespace = "de.dalang.nav"
    compileSdk = 34

    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    defaultConfig {
        applicationId = "de.dalang.nav"
        minSdk = 29
        targetSdk = 34
        versionCode = 154
        versionName = "1.9.11"
        // Upload-Link aus Env/CI-Secret, steht nicht im Repo; leer = Upload aus
        buildConfigField("String", "DALANG_DEBUG_UPLOAD_URL", "\"${System.getenv("DALANG_DEBUG_UPLOAD_URL") ?: ""}\"")
        ndk { abiFilters += "arm64-v8a" }  // nur aktuelle 64-Bit-Geräte → APK deutlich kleiner
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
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


    buildFeatures {
        compose = true
        buildConfig = true
    }

    // JVM-Unit-Tests: android.util.Log & Co. liefern Defaults statt zu werfen
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.all { test -> dalangTestsDir?.let { test.systemProperty("dalang.testsDir", it.absolutePath) } }
    }

    sourceSets {
        getByName("test") {
            dalangTestsDir?.let {
                java.srcDir(File(it, "java"))
                kotlin.srcDir(File(it, "java"))
                resources.srcDir(File(it, "resources"))
            }
        }
    }

    // AGP 8.2.2 richtet unkomprimierte .so nur auf 4 KB im APK aus; komprimiert + beim Install entpackt
    // ist 16-KB-tauglich (developer.android.com/guide/practices/page-sizes, "AGP version 8.5 or lower").
    // ponytail: kostet ~37 MB Installgröße; mit AGP >= 8.5.1 wieder entfernen (dann 16-KB-zipalign nativ).
    packaging {
        jniLibs { useLegacyPackaging = true }
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    // Compose
    val composeBom = platform("androidx.compose:compose-bom:2024.02.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.7.7")

    // MapLibre for OpenStreetMap
    implementation("org.maplibre.gl:android-sdk:13.8.0")

    // Location Services (without Google Play)
    implementation("androidx.core:core-ktx:1.12.0")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // OkHttp for API calls
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // DataStore for preferences
    implementation("androidx.datastore:datastore-preferences:1.0.0")

    testImplementation("junit:junit:4.13.2")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("org.json:json:20231013")  // echtes org.json statt Android-Stub
}
