import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.parcelize")
}

// Release signing: the key never goes in the repository. Point VBPLAYER_SIGNING at a
// keystore.properties file (storeFile, storePassword, keyAlias, keyPassword), or put one
// next to settings.gradle.kts (it is git-ignored). Without one, release builds use the debug key.
val signingProps = Properties().apply {
    val path = System.getenv("VBPLAYER_SIGNING") ?: rootProject.file("keystore.properties").path
    val f = file(path)
    if (f.isFile) f.inputStream().use { load(it) }
}

// VB Player 2 ("second" below) has a key of its own, named by VBPLAYER2_SIGNING in the same way.
// Without it that build comes out unsigned, never signed with another key.
val secondSigningProps = Properties().apply {
    System.getenv("VBPLAYER2_SIGNING")?.let { path -> file(path).inputStream().use { load(it) } }
}

android {
    namespace = "app.videobrowser.player"
    compileSdk = 35
    buildFeatures.buildConfig = true
    // 🗂 Shared folders' sign-in (jcifs-ng) needs BouncyCastle's hashes, not its post-quantum tables.
    packaging.resources.excludes += "org/bouncycastle/pqc/**"

    defaultConfig {
        applicationId = "app.videobrowser.player"
        minSdk = 26
        targetSdk = 35
        versionCode = 89
        versionName = "4.24.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (signingProps.getProperty("storeFile") != null) {
            create("release") {
                storeFile = file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
        if (secondSigningProps.getProperty("storeFile") != null) {
            create("second") {
                storeFile = file(secondSigningProps.getProperty("storeFile"))
                storePassword = secondSigningProps.getProperty("storePassword")
                keyAlias = secondSigningProps.getProperty("keyAlias")
                keyPassword = secondSigningProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        create("preview") {
            applicationIdSuffix = ".captionpreview412"
            // Coexists with the signed release and earlier previews, whose debug keys may differ.
            // Each package has its own vault, UID, and key.
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            matchingFallbacks += "release"
        }
        release {
            isMinifyEnabled = false
            // Phones are ARM: the detector's native library for those two only (the emulators the tests use take the debug build).
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
        // VB Player 2: the release as an app of its own, beside VB Player, with its own key, storage
        // and private area. For when VB Player itself can't be updated: its key is needed for that.
        create("second") {
            initWith(getByName("release"))
            applicationIdSuffix = ".second"
            signingConfig = signingConfigs.findByName("second")
            matchingFallbacks += "release"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Robolectric's screen tests (native graphics, several Android versions) need more than
        // Gradle's default 512 MB; with less, the test process can abort while they start up.
        unitTests.all { it.maxHeapSize = "2g" }
    }
    lint {
        abortOnError = true
        checkReleaseBuilds = false
        // English-only app with text built in code; dependency versions are pinned on purpose.
        disable += listOf("SetTextI18n", "GradleDependency", "NotifyDataSetChanged")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.media3:media3-exoplayer:1.9.4")
    // ⬇ Saving edits as video files.
    implementation("androidx.media3:media3-transformer:1.9.4")
    // 💬 Showing subtitles (its subtitle view; the player's controls are VB Player's own).
    implementation("androidx.media3:media3-ui:1.9.4")
    // 🎧 Sound in the background, with notification, lock-screen and headset controls.
    implementation("androidx.media3:media3-session:1.9.4")
    implementation("androidx.biometric:biometric:1.1.0")
    // 📱 Side by side: the library and the player share a wide screen (activity embedding).
    implementation("androidx.window:window:1.4.0")
    // 🗂 Shared folders on the home network (SMB 2/3: a NAS or a Windows PC's shared folder).
    implementation("eu.agno3.jcifs:jcifs-ng:2.1.10")
    // 🔎 Scene catalog: the body-region detector runs on the phone (ONNX Runtime). Its model is fetched on first use.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
