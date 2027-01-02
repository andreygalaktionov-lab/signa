// Приложение ТСД Signa (продукт). Версии инструментов — как в пробнике: AGP 9.5.3 (встроенный Kotlin 2.5.0), KSP 2.3.16,
// Gradle 9.9.4. Экраны — классические View (замер пробника на iData K3S: скан → экран p95 51 мс против 88–90 мс Compose).
plugins {
    id("com.android.application") version "9.5.3"
    id("com.google.devtools.ksp") version "2.3.16"
}

val cameraxVersion = providers.gradleProperty("cameraxVersion").get()
val mlkitVersion = providers.gradleProperty("mlkitBarcodeVersion").get()
val roomVersion = providers.gradleProperty("roomVersion").get()

android {
    namespace = "uz.signa.tsd"
    compileSdk = 36
    buildToolsVersion = "36.1.0"

    defaultConfig {
        // Отличается от пробника (uz.signa.spike): оба ставятся рядом.
        applicationId = "uz.signa.tsd"
        minSdk = 26 // Urovo DT40 — Android 9 (API 28); 26 — с запасом
        targetSdk = 36
        versionCode = 10
        versionName = "0.9.0"
        buildConfigField("String", "MLKIT_VERSION", "\"$mlkitVersion\"")
        // ML Kit — нативная библиотека: только ARM (ТСД и телефоны), x86 удвоил бы APK.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        // Подпись — отладочным ключом этой машины (как пробник), пока нет ключа Вианта (ADR-0005 п. 3).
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
        buildConfig = true
    }

    androidResources {
        localeFilters += listOf("ru", "uz", "en")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// Схемы Room в git (app/schemas): по ним Room сам строит и проверяет миграции (AutoMigration) — в базе ТСД неотправленные сканы.
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation("androidx.activity:activity:1.13.1")
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    // Обмен со службой в фоне (приложение свёрнуто). HTTP — HttpsURLConnection с закреплённым сертификатом, без OkHttp.
    implementation("androidx.work:work-runtime:2.12.0")
    implementation("androidx.room:room-runtime:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")
    // ML Kit с моделью внутри APK — без Google Play Services (на многих ТСД их нет).
    implementation("com.google.mlkit:barcode-scanning:$mlkitVersion")

    testImplementation("junit:junit:4.13.2")
    // Только для теста корпуса кодов VTcloud (тот же JSON, что у службы).
    testImplementation("org.json:json:20250517")
}
