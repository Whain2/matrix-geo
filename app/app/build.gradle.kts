plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "org.matrixgeo"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "org.matrixgeo"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    buildFeatures {
        compose = true
    }

    // Список ABI через запятую: ./gradlew assembleDebug -Pabi=arm64-v8a,x86_64.
    val abis = providers.gradleProperty("abi").getOrElse("arm64-v8a")
        .split(',').map { it.trim() }.filter { it.isNotEmpty() }
    splits {
        abi {
            isEnable = true
            reset()
            include(*abis.toTypedArray())
            isUniversalApk = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.matrix.sdk.android)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.microg.location)
    implementation(libs.unifiedpush.connector)
    implementation(libs.maplibre.android)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
}
