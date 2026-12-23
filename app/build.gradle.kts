import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.example.screenreader"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.judymark.ocrscreenreader"
        minSdk = 30
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1) + 100
        versionName = "5.3"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17"; freeCompilerArgs += "-Xskip-metadata-version-check" }
    lint { checkReleaseBuilds = false; abortOnError = false }
    signingConfigs {
        create("fixed") {
            val ks = System.getenv("KEYSTORE_PATH")
            if (ks != null) {
                storeFile = file(ks)
                storeType = "pkcs12"
                storePassword = System.getenv("KEY_PASS")
                keyAlias = "ocr"
                keyPassword = System.getenv("KEY_PASS")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (System.getenv("KEYSTORE_PATH") != null)
                signingConfigs.getByName("fixed") else signingConfigs.getByName("debug")
        }
    }
}
// the offline voice engine is not on Maven Central: fetch its release file once
val sherpa = file("libs/sherpa-onnx-1.13.8.aar")
if (!sherpa.exists()) {
    sherpa.parentFile.mkdirs()
    val part = file("libs/sherpa.part")
    URI("https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.8/sherpa-onnx-1.13.8.aar")
        .toURL().openStream().use { input -> part.outputStream().use { input.copyTo(it) } }
    part.renameTo(sherpa)
}
dependencies {
    implementation(files(sherpa))
    implementation("org.apache.commons:commons-compress:1.26.2")
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
