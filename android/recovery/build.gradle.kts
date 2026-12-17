plugins {
    id("opencode.android.library")
}

android {
    namespace = "ai.openvibe.android.recovery"
}

dependencies {
    api(project(":core"))
    api(project(":server"))
}
