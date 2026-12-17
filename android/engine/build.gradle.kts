plugins {
    id("opencode.android.library")
}

android {
    namespace = "ai.openvibe.android.engine"
    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    api(project(":core"))
    api(project(":server"))
    implementation("com.github.luben:zstd-jni:${libs.zstd.jni.get().version}@aar")
    implementation(libs.commons.compress)
    testImplementation(libs.zstd.jni)
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
