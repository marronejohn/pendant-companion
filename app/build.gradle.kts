plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.protobuf")
}

android {
    namespace = "com.pendantcompanion"
    compileSdk = 35
    ndkVersion = "27.2.12479018"
    defaultConfig {
        applicationId = "com.pendantcompanion"
        minSdk = 26
        targetSdk = 35
        versionCode = 46
        versionName = "0.17.6"
        ndk { abiFilters += "arm64-v8a" }
    }
    // v0.17.3: native libs are the ones already shipped in v0.17.1 (unchanged
    // code), supplied from PC_JNILIBS so a release build needs no NDK.
    sourceSets["main"].jniLibs.srcDirs(System.getenv("PC_JNILIBS") ?: "/tmp/pc-libs")
    signingConfigs {
        create("pendant") {
            storeFile = file(System.getenv("PC_KS") ?: "pendant.keystore")
            storePassword = System.getenv("PC_KS_PASS")
            keyAlias = System.getenv("PC_KS_ALIAS") ?: "pendant"
            keyPassword = System.getenv("PC_KS_PASS")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("pendant")
        }
    }
    packaging {
        jniLibs {
            // compress native libs in the APK so the whole APK stays under 20 MB for Drive delivery
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.google.protobuf:protobuf-javalite:4.28.3")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
    testImplementation("junit:junit:4.13.2")
    // real org.json for unit tests: android.jar stubs return null and every
    // catalogue-picker test would fail against them
    testImplementation("org.json:json:20240303")
}

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:4.28.3" }
    generateProtoTasks {
        all().forEach { task ->
            task.builtins { create("java") { option("lite") } }
        }
    }
}
