// 🖥 VB Desk, the Windows app (docs/DESK.md). Its own Gradle build, apart from the Android one:
// the root settings.gradle.kts doesn't include it, so nothing here can break the phone's build.
// Run it with the repository's wrapper: ./gradlew -p desk run (or test, packageMsi).
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        google()
    }
}
rootProject.name = "vb-desk"
