// FaceTag Android — dibuat oleh hayuatma
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val runNo = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "com.hayuatma.facetag"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.hayuatma.facetag"
        minSdk = 24
        targetSdk = 34
        versionCode = runNo
        versionName = "1.0.$runNo"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    signingConfigs {
        create("hayuatma") {
            storeFile = file("facetag.keystore")
            storePassword = "facetag"
            keyAlias = "facetag"
            keyPassword = "facetag"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("hayuatma")
        }
        debug { signingConfig = signingConfigs.getByName("hayuatma") }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    androidResources { noCompress += "onnx" }
}

dependencies {
    val camerax = "1.4.1"
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
}
