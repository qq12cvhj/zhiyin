plugins {
    id("com.android.library")
    kotlin("android")
}

android {
    namespace = "com.qq12cvhj.zhiyin"
    compileSdk = 34

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        noCompress += "tflite"
    }

    testOptions {
        unitTests.all {
            // golden reference tensors produced by export/dump_golden.py
            it.systemProperty("golden.dir", file("../../out/golden/ref12").absolutePath)
            it.testLogging {
                events("passed", "failed")
                showStandardStreams = true
            }
        }
    }
}

dependencies {
    implementation("com.github.wendykierp:JTransforms:3.1")
    testImplementation("junit:junit:4.13.2")

    // Spleeter backend. LiteRT (not org.tensorflow:tensorflow-lite) because the
    // GPU accelerator only ships there: 60 ms/segment instead of 374 ms.
    implementation("com.google.ai.edge.litert:litert:2.4.1")
    implementation("com.google.ai.edge.litert:litert-gpu:2.4.1")

    // Demucs backend
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")

    // FFmpeg decoding; ffmpeg-kit is retired, this fork is still on JitPack
    implementation("com.github.microshow:RxFFmpeg:4.3.0")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
