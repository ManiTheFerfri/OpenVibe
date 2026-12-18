plugins {
    id("opencode.android.feature")
}

android {
    namespace = "ai.opencode.feature.settings"
    // Robolectric resolves the Material Symbol drawables (WhatsNewDotSymbolTests).
    testOptions.unitTests.isIncludeAndroidResources = true
}

tasks.withType<Test>().configureEach {
    // Isolate Robolectric's Android Keystore provider mutations from plain JUnit4 SunJCE / TLS tests.
    forkEvery = 1
}

// The graph is acyclic: media, voice, system < transcript, composer, settings < session < drawer <
// app.
dependencies {
    api(project(":feature:voice"))
    api(project(":feature:system"))
    // Settings › Advanced › Developer shows the devtools screen (devtools depends only on core and server).
    implementation(project(":devtools"))
    implementation(project(":resilience"))
    implementation(project(":engine"))
    implementation(project(":updater"))
}

dependencies {
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
}

// Pairing scanner (servers/): CameraX frames decoded by ZXing; the camera permission launcher.
dependencies {
    implementation(libs.androidx.activity.compose)
    implementation(libs.camerax.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.compose)
    implementation(libs.zxing.core)
}

// What's New's dot symbol (vector drawable on a Canvas) in the ported WhatsNewDotSymbolTests.
dependencies {
    testImplementation(libs.robolectric)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.androidx.datastore.preferences)
}
