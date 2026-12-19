import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

plugins {
    id("opencode.android.application")
}

// Keep only English and Persian resources packaged in the APK (OpenVibe UI is en + fa; OpenChamber web UI bundles its own locales).
val appLanguages = listOf("en", "fa")

android {
    namespace = "ai.opencode.app"
    defaultConfig {
        applicationId = "ai.openvibe.android"
        // CI stamps builds so testers can tell them apart: the version code (each build installs
        // over the last), the release's version (OC_VERSION_NAME) for releases, else the short
        // commit SHA in the name.
        versionCode = providers.environmentVariable("OC_VERSION_CODE").orNull?.toIntOrNull()
            ?: providers.gradleProperty("OPENVIBE_VERSION_CODE").orNull?.toIntOrNull()
            ?: 2
        versionName = providers.environmentVariable("OC_VERSION_NAME").orNull
            ?: ((providers.gradleProperty("OPENVIBE_VERSION_NAME").orNull ?: "0.1.1") +
                (providers.environmentVariable("OC_VERSION_SUFFIX").orNull?.let { "-$it" } ?: ""))
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        val updatePubkey = providers.environmentVariable("OPENVIBE_UPDATE_PUBKEY_B64").orNull
            ?: "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEruiMbZ1Z0Rar8ty3+85krZlO3DfzN8VDxCXNjwbbzdb7E9HBMv96fn/nvuRXqqmu++GTcZF4H5TNN/orr26T3w=="
        require(updatePubkey.matches(Regex("^[A-Za-z0-9+/=]+$"))) {
            "OPENVIBE_UPDATE_PUBKEY_B64 must be strict Base64 (^[A-Za-z0-9+/=]+$)"
        }
        buildConfigField("String", "OPENVIBE_UPDATE_PUBKEY_B64", "\"$updatePubkey\"")
        buildConfigField("String", "OPENVIBE_REPO_SLUG", "\"ManiTheFerfri/OpenVibe\"")
    }
    flavorDimensions += "abi"
    productFlavors {
        create("arm64") {
            dimension = "abi"
            isDefault = true
            ndk.abiFilters += "arm64-v8a"
        }
        create("emulatorDev") {
            dimension = "abi"
            ndk.abiFilters += "x86_64"
        }
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += setOf("**/libproot_loader.so", "**/libproot_loader32.so")
            // VoiceAvailability = false disables LiveRTC/WebRTC at runtime and VoiceCallService is removed from the manifest.
            excludes += "**/libjingle_peerconnection_so.so"
        }
        dex {
            // Compress classes.dex in the APK (~7-8 MiB download reduction).
            useLegacyPackaging = true
        }
    }
    // Release builds are signed cleanly when OPENVIBE_KEYSTORE_PATH is configured (CI / phone release signing).
    signingConfigs {
        create("release") {
            val keystorePath = providers.environmentVariable("OPENVIBE_KEYSTORE_PATH").orNull
                ?: providers.gradleProperty("OPENVIBE_KEYSTORE_PATH").orNull
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                storePassword = providers.environmentVariable("OPENVIBE_KEYSTORE_PASSWORD").orNull
                    ?: providers.gradleProperty("OPENVIBE_KEYSTORE_PASSWORD").orNull
                keyAlias = providers.environmentVariable("OPENVIBE_KEY_ALIAS").orNull
                    ?: providers.gradleProperty("OPENVIBE_KEY_ALIAS").orNull
                keyPassword = providers.environmentVariable("OPENVIBE_KEY_PASSWORD").orNull
                    ?: providers.gradleProperty("OPENVIBE_KEY_PASSWORD").orNull
            }
        }
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            // R8 is what makes Compose fast in release: it strips the debug-only paths, inlines
            // and devirtualises the runtime. Libraries ship their own keep rules;
            // proguard-rules.pro holds workarounds.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            val keystorePath = providers.environmentVariable("OPENVIBE_KEYSTORE_PATH").orNull
                ?: providers.gradleProperty("OPENVIBE_KEYSTORE_PATH").orNull
            if (!keystorePath.isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        create("benchmark") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            applicationIdSuffix = ".benchmark"
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
            isProfileable = true
        }
    }
    buildFeatures {
        buildConfig = true
    }
    androidResources {
        // Library (Material, AndroidX) translations are kept only for the app's own languages, so
        // their labels, e.g. a sheet's "Drag handle", never read in a language the app isn't in.
        localeFilters += appLanguages
        // Android's per-app language setting lists the languages that have a values-xx folder.
        generateLocaleConfig = true
        noCompress += listOf("zst", "meta", "sig")
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":server"))
    implementation(project(":feature:session"))
    implementation(project(":feature:transcript"))
    implementation(project(":feature:composer"))
    implementation(project(":feature:drawer"))
    implementation(project(":feature:settings"))
    implementation(project(":feature:voice"))
    implementation(project(":feature:media"))
    implementation(project(":feature:system"))
    implementation(project(":devtools"))
    implementation(project(":engine"))
    implementation(project(":workspace"))
    implementation(project(":resilience"))
    implementation(project(":recovery"))
    implementation(project(":updater"))
    implementation(libs.compose.material3)
    implementation(libs.compose.material3.adaptive)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.webkit)
    debugImplementation(libs.compose.ui.tooling)
    // TestIsolationGuard, WireFixture and the network block (see AGENTS.md "Tests").
    testImplementation(testFixtures(project(":server")))
    // AppWideWorkTests: real window stores, whose sends need Android's main looper.
    testImplementation(libs.robolectric)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.androidx.datastore.preferences)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
    constraints {
        implementation(libs.androidx.fragment) {
            because("Pin AndroidX Fragment to a current release across transitive dependencies")
        }
        implementation(libs.androidx.navigationevent) {
            because("1.1.x throws when a popup closes during a predictive back gesture")
        }
    }
}

abstract class Verify16KbElfAlignmentTask : DefaultTask() {
    @get:InputFiles
    abstract val apkDirectories: ConfigurableFileCollection

    @get:InputDirectory
    abstract val srcRootDir: DirectoryProperty

    @get:InputFile
    abstract val guardrailsFile: RegularFileProperty

    @get:InputFile
    abstract val verifierScript: RegularFileProperty

    @get:Inject
    abstract val execOperations: ExecOperations

    @TaskAction
    fun verify() {
        val apks = apkDirectories.files.flatMap { dir ->
            dir.walkTopDown().filter { it.isFile && it.extension == "apk" }.toList()
        }.distinct().sortedBy { it.name }
        require(apks.isNotEmpty()) { "No built APKs found to verify 16-KB ELF alignment." }
        val pythonExe = if (System.getProperty("os.name").lowercase().contains("win")) "python" else "python3"
        val cmd = mutableListOf(
            pythonExe,
            verifierScript.get().asFile.absolutePath,
            "--rootfs-dir",
            srcRootDir.get().asFile.absolutePath,
            "--guardrails",
            guardrailsFile.get().asFile.absolutePath,
            "--require-arm64-rootfs",
        )
        apks.forEach { apk ->
            cmd += "--apk"
            cmd += apk.absolutePath
        }
        execOperations.exec {
            commandLine(cmd)
        }
    }
}

tasks.register<Verify16KbElfAlignmentTask>("verify16KbElfAlignment") {
    dependsOn(":verifyNoDeclaredStubs", "assembleEmulatorDevDebug", "assembleArm64Release", "assembleEmulatorDevRelease")
    apkDirectories.from(
        layout.buildDirectory.dir("outputs/apk/emulatorDev/debug"),
        layout.buildDirectory.dir("outputs/apk/arm64/release"),
        layout.buildDirectory.dir("outputs/apk/emulatorDev/release"),
    )
    srcRootDir.set(layout.projectDirectory.dir("src"))
    guardrailsFile.set(layout.projectDirectory.file("src/main/assets/guardrails/OPENVIBE_RUNTIME_RULES.md"))
    verifierScript.set(layout.projectDirectory.file("../../rootfs-builder/verify_elf_and_doc01.py"))
}

tasks.configureEach {
    if (
        name == "assembleArm64Release" ||
        name == "assembleEmulatorDevRelease" ||
        name == "bundleArm64Release" ||
        name == "bundleEmulatorDevRelease" ||
        name == "lintArm64Release" ||
        name == "lintEmulatorDevRelease"
    ) {
        dependsOn(":verifyNoDeclaredStubs")
    }
}

tasks.withType<Test>().configureEach {
    // Isolate Robolectric SecurityProvider initialization from plain JUnit4 SunJCE / ECDSA tests.
    forkEvery = 1
}
