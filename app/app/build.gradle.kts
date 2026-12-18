import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Ключ выпускной сборки в репозитории не лежит: путь к нему и пароли берутся из
// keystore.properties в каталоге app. Без этого файла release собирается без подписи.
val keystoreProps = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.reader()?.use { load(it) }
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
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        compose = true
        buildConfig = true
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

    signingConfigs {
        if (!keystoreProps.isEmpty) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }
}

// Чтобы принимать и GmsCore от ReVanced, MultiConnectionKeeper из play-services-base
// заменён своей копией (src/main/java/org/microg/gms/common), а исходный класс
// вырезается из AAR: два класса с одним именем сборка не пропустит. Зависимости
// play-services-base приходят и через play-services-basement.
val microgBase: Configuration by configurations.creating { isTransitive = false }
val microgBaseVersion = libs.versions.microgLocation.get()
val microgBaseAar = layout.buildDirectory.dir("microg-base")

val microgBaseClasses = tasks.register<Zip>("microgBaseClasses") {
    from(provider { zipTree(zipTree(microgBase.singleFile).matching { include("classes.jar") }.singleFile) }) {
        exclude("org/microg/gms/common/MultiConnectionKeeper.class", "org/microg/gms/common/MultiConnectionKeeper$*.class")
    }
    archiveFileName = "classes.jar"
    destinationDirectory = microgBaseAar.map { it.dir("classes") }
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

val microgBaseStripped = tasks.register<Zip>("microgBaseStripped") {
    from(provider { zipTree(microgBase.singleFile) }) { exclude("classes.jar") }
    from(microgBaseClasses)
    archiveFileName = "play-services-base-$microgBaseVersion-stripped.aar"
    destinationDirectory = microgBaseAar
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

dependencies {
    microgBase("org.microg.gms:play-services-base:$microgBaseVersion@aar")

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.matrix.sdk.android)
    implementation(libs.rustls.platform.verifier)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.microg.location) {
        exclude(group = "org.microg.gms", module = "play-services-base")
    }
    implementation(files(microgBaseStripped))
    implementation(libs.unifiedpush.connector)
    implementation(libs.maplibre.android)
    implementation(libs.zxing.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.view)

    testImplementation(libs.junit)
    testImplementation(libs.org.json)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
