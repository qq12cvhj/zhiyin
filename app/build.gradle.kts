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
        // benchmark runs need the non-debuggable build: ART only inlines
        // Math.sqrt when it may optimise, and the DSP is dominated by it
        testBuildType = if (project.hasProperty("benchRelease")) "release" else "debug"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // signed with the debug key so `tools/run-bench.sh --release` can
            // install it; benchmark numbers from a debuggable build are useless
            // (ART does not inline sqrt, and the DSP is full of it).
            signingConfig = signingConfigs.getByName("debug")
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
    // demo UI only; the library itself has no UI dependency
    implementation("com.google.android.material:material:1.12.0")

    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")

    // GPU delegate experiment (ML Drift) — only on the instrumentation classpath for now
    androidTestImplementation("com.github.wendykierp:JTransforms:3.1")
    androidTestImplementation("com.google.ai.edge.litert:litert:2.4.1")
    androidTestImplementation("com.google.ai.edge.litert:litert-gpu:2.4.1")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
