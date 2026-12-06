plugins {
    id("com.android.application")
    kotlin("android")
}

android {
    namespace = "com.qq12cvhj.demo"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.qq12cvhj.demo"
        // the demo runs on a real arm64 phone; dropping x86 saves ~100 MB of native libs
        ndk { abiFilters += listOf("arm64-v8a") }
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        // memory-map the model straight out of the APK
        noCompress += "tflite"
    }
}

dependencies {
    implementation(project(":zhiyin"))

    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
