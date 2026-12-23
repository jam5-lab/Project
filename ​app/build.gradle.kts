plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val cloudApiBaseUrl = providers.gradleProperty("CLOUD_API_BASE_URL").orElse("").get()

android {
    namespace = "com.purevideo.offline"
    compileSdk = 35

    buildFeatures {
        // Generate BuildConfig.VERSION_CODE for the in-app updater.
        buildConfig = true
    }

    defaultConfig {
        // Cloud endpoint is injected at build time after Cloud Run deployment.
        buildConfigField("String", "CLOUD_API_BASE_URL", "\"${cloudApiBaseUrl}\"")
        // Cloud endpoint is injected at build time after Cloud Run deployment.
        // AdMob identifiers are public application configuration, not secrets.
        buildConfigField("String", "ADMOB_APP_ID", "\"ca-app-pub-5788795477427268~5648279312\"")
        buildConfigField("String", "ADMOB_REWARDED_AD_UNIT_ID", "\"ca-app-pub-5788795477427268/6159928558\"")
        buildConfigField("String", "ADMOB_TEST_REWARDED_AD_UNIT_ID", "\"/21775744923/example/rewarded\"")
        applicationId = "com.purevideo.offline"
        minSdk = 29
        targetSdk = 35
        // CI supplies a monotonically increasing code for every build.
        versionCode = (project.findProperty("VERSION_CODE") as String?)?.toInt() ?: 1220
        // PureVideo 3.0: selected as the official release line from successful build #244.
        versionName = "3.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    val hasReleaseKeystore = !System.getenv("PV_KEYSTORE_PATH").isNullOrBlank() &&
        !System.getenv("PV_KEY_ALIAS").isNullOrBlank()

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
                storeFile = file(System.getenv("PV_KEYSTORE_PATH"))
                storePassword = System.getenv("PV_KEYSTORE_PASSWORD") ?: ""
                keyAlias = System.getenv("PV_KEY_ALIAS")
                keyPassword = System.getenv("PV_KEY_PASSWORD")
                    ?: System.getenv("PV_KEYSTORE_PASSWORD") ?: ""
            }
        }
    }

    buildTypes {
        release {
            signingConfig = if (hasReleaseKeystore) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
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
            useLegacyPackaging = true
        }
    }
}

dependencies {
    // Google Mobile Ads Next-Gen SDK (Rewarded Ads).
    implementation("com.google.android.libraries.ads.mobile.sdk:ads-mobile-sdk:1.7.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("dev.ffmpegkit-maintained:ffmpeg-kit-full:8.1.9")
    // Official Maven Central yt-dlp runtime. The ffmpeg module supplies the
    // libffmpeg.so runtime expected by YoutubeDL.execute; FFmpegKit remains the
    // separate local media-processing engine used by PureVideo.
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.31.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}