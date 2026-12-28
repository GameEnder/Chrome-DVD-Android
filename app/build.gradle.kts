plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseStoreFile = providers.environmentVariable("DVD_UPLOAD_KEYSTORE").orNull
val releaseStorePassword = providers.environmentVariable("DVD_UPLOAD_STORE_PASSWORD").orNull
val releaseKeyAlias = providers.environmentVariable("DVD_UPLOAD_KEY_ALIAS").orNull
val releaseKeyPassword = providers.environmentVariable("DVD_UPLOAD_KEY_PASSWORD").orNull
val hasAnyReleaseCredential = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
).any { it != null }
val hasAllReleaseCredentials = listOf(
    releaseStoreFile,
    releaseStorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
).all { !it.isNullOrBlank() }
if (hasAnyReleaseCredential && !hasAllReleaseCredentials) {
    throw GradleException("Set all DVD_UPLOAD_* variables to sign a release APK.")
}

android {
    namespace = "dev.chromedvd.player"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    defaultConfig {
        applicationId = "dev.chromedvd.player"
        minSdk = 26
        targetSdk = 35
        versionCode = 113
        versionName = "0.113.0"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        externalNativeBuild {
            cmake { cppFlags += "-std=c++17" }
        }
    }

    buildTypes {
        getByName("release") {
            isDebuggable = false
            isMinifyEnabled = false
            if (hasAllReleaseCredentials) {
                signingConfig = signingConfigs.create("externalRelease") {
                    storeFile = file(releaseStoreFile!!)
                    storePassword = releaseStorePassword
                    keyAlias = releaseKeyAlias
                    keyPassword = releaseKeyPassword
                }
            }
        }
    }

    externalNativeBuild {
        cmake { path = file("src/main/cpp/CMakeLists.txt") }
    }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.10.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.fragment:fragment:1.8.5")
    // Bundles VLC's native demuxers and software codecs, including MPEG-2/VOB.
    implementation("org.videolan.android:libvlc-all:3.7.8") {
        // This Java API does not need VLC's newer Kotlin standard-library override.
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    }
}
