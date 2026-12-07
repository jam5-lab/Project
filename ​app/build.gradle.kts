plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.purevideo.offline"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    buildFeatures {
        // Generate BuildConfig.VERSION_CODE for the in-app updater.
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.purevideo.offline"
        minSdk = 29
        targetSdk = 35
        versionCode = (project.findProperty("VERSION_CODE") as String?)?.toInt() ?: 5
        versionName = "2.3"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DSDENGINE_JNI=ON",
                    "-DSDENGINE_JNI_CLASS=com/purevideo/offline/NativeEngine",
                    "-DSDENGINE_TOOLS=OFF"
                )
                cppFlags += listOf("-std=c++17")
            }
        }
    }

    signingConfigs {
        create("release") {
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
            val keystorePath = System.getenv("PV_KEYSTORE_PATH")
                ?: throw GradleException("PV_KEYSTORE_PATH is missing")
            storeFile = file(keystorePath)
            storePassword = System.getenv("PV_KEYSTORE_PASSWORD")
                ?: throw GradleException("PV_KEYSTORE_PASSWORD is missing")
            keyAlias = System.getenv("PV_KEY_ALIAS")
                ?: throw GradleException("PV_KEY_ALIAS is missing")
            keyPassword = System.getenv("PV_KEY_PASSWORD")
                ?: throw GradleException("PV_KEY_PASSWORD is missing")
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isJniDebuggable = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("dev.ffmpegkit-maintained:ffmpeg-kit-full:8.1.9")
    // On-device yt-dlp runtime and compatibility aliases for the existing Kotlin call sites.
    implementation("dev.ffmpegkit-maintained:yt-dlp-android:2.0.2")
    implementation("dev.ffmpegkit-maintained:yt-dlp-android-compat:2.0.2")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.31.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}