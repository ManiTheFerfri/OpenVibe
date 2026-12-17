plugins {
    id("opencode.android.library")
}

android {
    namespace = "ai.openvibe.android.resilience"
}

dependencies {
    api(project(":core"))
    api(project(":server"))
}
