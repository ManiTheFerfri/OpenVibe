plugins {
    id("opencode.android.library")
}

android {
    namespace = "ai.openvibe.android.engine"
}

dependencies {
    api(project(":core"))
    api(project(":server"))
}
