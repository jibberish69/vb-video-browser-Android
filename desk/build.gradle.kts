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
version = "1.4.0"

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
    // ROADMAP-5 §1.5: the PC checks and stores what the phone sends with the phone's own maths.
    "app/videobrowser/player/transfer/core/TransferMath.kt",
    "app/videobrowser/player/transfer/core/PackMath.kt",
    // The file-key forms (seal and open with one file's key) for renders the phone keys (§9.3).
    "app/videobrowser/player/pcvault/VaultCrypto.kt",
    "app/videobrowser/player/pcvault/Words.kt", // VaultCrypto's key words
    // ROADMAP-5 §9.3: a render on the PC keeps the phone's own timeline (parts, blends, caption times).
    // Both are plain Kotlin; CaptionLayout and TimelineText draw with Android and stay on the phone.
    "app/videobrowser/player/edits/EditRenderPlan.kt",
    "app/videobrowser/player/edits/CaptionResolver.kt",
    "app/videobrowser/player/player/JobOptions.kt", // how a save is asked for, the same on both sides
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
    test {
        kotlin {
            srcDir("src/test/kotlin")
            srcDir("../app/src/test/java")
            // The phone's own tests of the shared transfer maths run here too (plain JVM, JDK only).
            include("app/videobrowser/desk/**")
            include("app/videobrowser/player/TransferMathTest.kt", "app/videobrowser/player/PackMathTest.kt")
            include("app/videobrowser/player/JobOptionsTest.kt")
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
    // -Pvbdesk.windows builds the Windows x64 parts on any machine (for a Windows jar built here).
    implementation(if (project.hasProperty("vbdesk.windows")) compose.desktop.windows_x64 else compose.desktop.currentOs)
    implementation(compose.material3)
    // libVLC from Java (VLC 3.x installed on the PC). Brings JNA, whose Crypt32Util seals with DPAPI.
    implementation("uk.co.caprica:vlcj:4.8.3")
    // JSON trees only (no compiler plugin): the phone's library answer is read field by field.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.8.1")

    testImplementation("junit:junit:4.13.2")
    // Presses the screens' own buttons, without a window.
    @OptIn(org.jetbrains.compose.ExperimentalComposeLibrary::class)
    testImplementation(compose.desktop.uiTestJUnit4)
}

tasks.test {
    useJUnit()
    // Headless: the tests never open a window, or load libVLC unless asked to.
    systemProperty("java.awt.headless", "true")
    // -Pvbdesk.realvlc: also plays a real file with the VLC installed here (RealVlcTest), off by default.
    if (project.hasProperty("vbdesk.realvlc")) systemProperty("vbdesk.realvlc", "1")
    // A temp folder of the tests' own, so PrivateMirrorTest can list it (nothing private may
    // appear there) without other programs' files coming and going.
    val testTmp = layout.buildDirectory.dir("tmp/vbdesk-test-tmp").get().asFile
    systemProperty("java.io.tmpdir", testTmp.absolutePath)
    doFirst { testTmp.mkdirs() }
}

compose.desktop {
    application {
        mainClass = "app.videobrowser.desk.MainKt"
        // libVLC runs native code in this process. If it ever crashes, no memory dump and no
        // hs_err file (they would hold keys and names, docs/DESK.md §10). libVLC's own logging is
        // off through its arguments (Vlc.ARGS). Idle connections to the phone end soon.
        val nowhere = if (System.getProperty("os.name").startsWith("Windows")) "NUL" else "/dev/null"
        jvmArgs += listOf(
            "-XX:-CreateCoredumpOnCrash", "-XX:ErrorFile=$nowhere", "-XX:-HeapDumpOnOutOfMemoryError", "-XX:+DisableAttachMechanism",
            "-Djdk.httpclient.keepalive.timeout=20",
        )
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "VB Desk"
            packageVersion = "1.4.0"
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
