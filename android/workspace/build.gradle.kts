plugins {
    id("opencode.android.library")
}

android {
    namespace = "ai.openvibe.android.workspace"
}

dependencies {
    api(project(":core"))
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
