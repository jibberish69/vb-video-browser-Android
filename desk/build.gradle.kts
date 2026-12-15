import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// 🖥 VB Desk: Compose Desktop on the JVM, libVLC (through vlcj) for playback. It compiles a few of
// the phone's own files as they are (see `shared` below), so both sides agree byte for byte.
plugins {
    kotlin("jvm") version "2.0.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21"
    id("org.jetbrains.compose") version "1.7.3"
}

group = "app.videobrowser.desk"
version = "1.0.0"

/**
 * The phone's plain files the PC shares (no Android in them, apart from Parcelable and
 * Parcelize in Models.kt, which src/stubs stands in for). Paths are under app/src/main/java.
 */
val shared = listOf(
    "app/videobrowser/player/data/Models.kt",
    "app/videobrowser/player/player/Logic.kt",
    "app/videobrowser/player/util/Format.kt",
    "app/videobrowser/player/net/HttpCore.kt",
    "app/videobrowser/player/net/Bridge.kt", // for BridgeMath (range, type)
    "app/videobrowser/player/desk/core/DeskMath.kt",
    "app/videobrowser/player/desk/core/DerCert.kt",
)

sourceSets {
    main {
        kotlin {
            srcDir("src/main/kotlin")
            srcDir("src/stubs/kotlin")
            srcDir("../app/src/main/java")
            // Only the shared files from the app's tree; everything of the desk's own and the stubs.
            include(shared)
            include("app/videobrowser/desk/**", "android/**", "kotlinx/**")
        }
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    // libVLC from Java (VLC 3.x installed on the PC). Brings JNA, whose Crypt32Util seals with DPAPI.
    implementation("uk.co.caprica:vlcj:4.8.3")
    // JSON trees only (no compiler plugin): the phone's library answer is read field by field.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.8.1")

    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    useJUnit()
    // Headless: the tests never open a window or load libVLC.
    systemProperty("java.awt.headless", "true")
}

compose.desktop {
    application {
        mainClass = "app.videobrowser.desk.MainKt"
        // libVLC logs URLs; keep it quiet (docs/DESK.md §10). The app adds --quiet itself too.
        jvmArgs += listOf("-Dvlcj.log=OFF")
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "VB Desk"
            packageVersion = "1.0.0"
            description = "Watch your phone's VB Player library on your PC"
            vendor = "VB Player"
            // The modules the app needs from the JDK (HttpClient, EC keys, PKCS12).
            modules("java.net.http", "jdk.crypto.ec", "java.naming", "jdk.unsupported")
            windows {
                menu = true
                menuGroup = "VB Desk"
                perUserInstall = true
                dirChooser = true
                shortcut = true
                // Fixed for good: lets a newer MSI replace an older one.
                upgradeUuid = "6f1b6d64-2a4e-4c47-9b3e-3c1d5a0e8b21"
            }
        }
    }
}
