// Kululu IPTV 2.x: the Kstream TV player (a copy of kululuplay/KstreamTV-Android, package tv.kstream.app) shipped as
// the in-place update of the old Kululu IPTV app. Same application id and release key as v1.6.5, so the installed
// app's own updater accepts it and the app keeps its data folder (see Migration.kt). GitHub Releases only: this build
// is tied to one provider and must never be uploaded to a store.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    // The code keeps the package of the app it is copied from, so a newer copy can be laid over it.
    namespace = "tv.kstream.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.iptv.player"
        minSdk = 23
        targetSdk = 34
        // v1.6.5 is 151 and the unreleased 1.6.6 used 152: the updater of the installed app only takes a higher code.
        versionCode = 205
        versionName = "2.0.5"
        manifestPlaceholders["leanbackRequired"] = "false"
    }

    signingConfigs {
        // The release key lives in the CI secrets only (KEYSTORE_BASE64 decoded to KEYSTORE_FILE). Without it a
        // release build stays unsigned: it must not fall back to the debug key, the installed app would refuse it.
        create("release") {
            val storePath = System.getenv("KEYSTORE_FILE")
            if (!storePath.isNullOrBlank()) {
                storeFile = file(storePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (!System.getenv("KEYSTORE_FILE").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true; buildConfig = true }

    lint {
        // The copied player was never run through lint; what it reports there today is recorded in the baseline, so
        // lint still fails the build on anything new.
        baseline = file("lint-baseline.xml")
    }

    testOptions {
        // org.json and android.util.Log stubs return defaults instead of throwing in JVM unit tests
        unitTests { isReturnDefaultValues = true }
    }
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("io.coil-kt:coil-compose:2.7.0")

    // Kululu edition: media3 1.11.1, the line app 1.6.5 plays the MediaTek Fire TV sticks with (see buildPlayer). The
    // literal versions are read by scripts/ffmpeg/verify_media3_ffmpeg.py and must equal MEDIA3_VERSION in versions.env.
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    // Software audio decoders (MP2, AC3, E-AC3, DTS, AAC...) for devices without them: Media3's FFmpeg extension, built
    // from the same media3 tag by CI (scripts/ffmpeg, job ffmpeg-extension) and dropped into libs/. Not on Maven for
    // 1.11; the release job refuses an APK without it.
    val ffmpegAar = file("libs/media3-decoder-ffmpeg-release.aar")
    if (ffmpegAar.isFile) implementation(files(ffmpegAar))

    // Kululu edition only (not in the app this is copied from):
    // the old app's account lives in a preferences DataStore file, read once by Migration.kt
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    // FileProvider hands the downloaded update to the system installer
    implementation("androidx.core:core-ktx:1.13.1")
    // the updater (kululu/Update.kt) and the support desk client (kululu/SupportClient.kt). Kept at the version Coil 2.7
    // already brings into the APK, so nothing is added to it: 5.x is another library generation.
    //noinspection NewerVersionAvailable
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
