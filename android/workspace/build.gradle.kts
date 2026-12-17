plugins {
    id("opencode.android.library")
}

android {
    namespace = "ai.openvibe.android.workspace"
}

dependencies {
    api(project(":core"))
}
