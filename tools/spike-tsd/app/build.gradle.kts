plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

val composeBom = providers.gradleProperty("composeBom").get()
val agpVersion = providers.gradleProperty("agpVersion").get()
val kotlinVersion = providers.gradleProperty("kotlinVersion").get()

android {
    namespace = "uz.signa.spike"
    compileSdk = 36
    buildToolsVersion = "36.1.0"

    defaultConfig {
        applicationId = "uz.signa.spike"
        minSdk = 26 // Urovo DT40 — Android 9 (API 28); 26 — с запасом
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "COMPOSE_BOM", "\"$composeBom\"")
        buildConfigField("String", "AGP", "\"$agpVersion\"")
        buildConfigField("String", "KOTLIN", "\"$kotlinVersion\"")
    }

    buildTypes {
        // Замеры делать на release: Compose в отладочной сборке в разы медленнее (debuggable, без R8).
        // Подпись — отладочным ключом, чтобы APK ставился без своего хранилища ключей.
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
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

    androidResources {
        localeFilters += listOf("ru", "uz", "en")
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:$composeBom"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.room:room-runtime:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    testImplementation("junit:junit:4.13.2")
}
