plugins {
    id("opencode.android.library")
}

android {
    namespace = "ai.openvibe.android.updater"
}

dependencies {
    api(project(":core"))
}
