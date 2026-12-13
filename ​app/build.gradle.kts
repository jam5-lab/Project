plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.purevideo.offline"
    compileSdk = 35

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
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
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
    implementation(files("libs/ffmpeg-kit-full-universal.aar"))
    implementation("com.arthenica:smart-exception-java:0.2.1")
    // Official Maven Central yt-dlp runtime. The ffmpeg module supplies the
    // libffmpeg.so runtime expected by YoutubeDL.execute; FFmpegKit remains the
    // separate local media-processing engine used by PureVideo.
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
    implementation(files("libs/onnxruntime-android-universal.aar"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}