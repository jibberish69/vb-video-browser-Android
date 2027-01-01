plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 📺 VB TV: a lite viewer for Fire TV and Android TV. It is a client of the phone's desk server
// (docs/DESK.md), as the Windows app is, and keeps no video, picture or library data on the TV.
// Its own app id, so it never touches VB Player's package, version, signing or data.
android {
    namespace = "app.videobrowser.tv"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.videobrowser.tv"
        // Fire OS 7 is Android 9 (API 28) and Fire OS 8 is Android 11; 26 as the phone app.
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "1.2.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // No signing set here: a release build is signed the way you sign it (docs/TV.md).
        }
    }

    // 🤝 The phone's plain desk rules (DeskMath, DerCert), compiled from the phone's own files so
    // both sides agree byte for byte. Only that directory: nothing else of the phone app comes in.
    sourceSets["main"].java.srcDir("../app/src/main/java/app/videobrowser/player/desk/core")

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { it.maxHeapSize = "2g" }
    }
    lint {
        abortOnError = true
        checkReleaseBuilds = false
        disable += listOf("SetTextI18n", "GradleDependency", "NotifyDataSetChanged")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // ▶ Playback only (no Media3 cache, no UI module: the controls are the remote's keys).
    implementation("androidx.media3:media3-exoplayer:1.9.4")
    // The version the phone app ends up with (core asks for 1.3.0): builds from the same cache.
    constraints { implementation("androidx.profileinstaller:profileinstaller:1.3.1") }

    // Test libraries' old Kotlin asks (1.8.0/1.8.20): the versions the phone app's tests resolve to.
    constraints {
        testImplementation("org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.8.22")
        testImplementation("org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.22")
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
}
