pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "VB Player"
include(":app")
// 📺 VB TV: the lite viewer for Fire TV and Android TV (docs/TV.md). Its own app, apart from VB Player.
include(":tv")
