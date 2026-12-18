// Module list is fixed in Phase 0 so parallel area agents never edit this file.
pluginManagement {
    includeBuild("build-logic")
    repositories {
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2") }
        mavenCentral()
    }
}

rootProject.name = "opencode-android"

include(
    ":app",
    ":core",
    ":server",
    ":feature:session",
    ":feature:transcript",
    ":feature:composer",
    ":feature:drawer",
    ":feature:settings",
    ":feature:voice",
    ":feature:media",
    ":feature:system",
    ":devtools",
    ":engine",
    ":workspace",
    ":resilience",
    ":recovery",
    ":updater",
)
