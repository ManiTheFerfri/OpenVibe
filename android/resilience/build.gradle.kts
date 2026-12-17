plugins {
    id("opencode.android.library")
}

android {
    namespace = "ai.openvibe.android.resilience"
}

dependencies {
    api(project(":core"))
    api(project(":server"))
    implementation(libs.okhttp)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.androidx.datastore.preferences)
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
