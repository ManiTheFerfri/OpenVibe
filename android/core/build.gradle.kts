import java.io.File
import javax.inject.Inject
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RelativePath
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

plugins {
    id("opencode.android.library")
    alias(libs.plugins.ksp)
}

android {
    namespace = "ai.opencode.core"
    buildFeatures {
        buildConfig = true
    }
    // Shared test support (TestIsolationGuard, eventually) for every module's unit tests.
    testFixtures { enable = true }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.generateKotlin", "true")
}

val hostSqliteNatives = configurations.create("hostSqliteNatives") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

dependencies {
    api(platform(libs.compose.bom))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.collections.immutable)
    api(libs.compose.ui)
    api(libs.compose.foundation)
    api(libs.compose.animation)
    api(libs.compose.material3)
    api(libs.compose.ui.tooling.preview)
    debugApi(libs.compose.ui.tooling)
    api(libs.androidx.core.ktx)
    api(libs.androidx.lifecycle.runtime.compose)
    api(libs.androidx.room.runtime)
    api(libs.androidx.room.ktx)
    api(libs.androidx.sqlite.bundled)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.datastore.preferences)
    // ProviderIcon/TemplateAssetImage draw the bundled provider and MCP SVG marks (assets/).
    implementation(libs.coil.compose)
    implementation(libs.coil.svg)
    testFixturesApi(libs.junit)
    testFixturesApi(libs.kotlinx.coroutines.test)
    // ProcessLifecycleOwner + Vibrator (LiveHaptics' foreground gate) in the ported LiveHapticsTests.
    testImplementation(libs.robolectric)
    hostSqliteNatives("androidx.sqlite:sqlite-bundled-jvm:${libs.androidx.sqlite.bundled.get().version}")
}

val hostSqliteNativeSubdir = run {
    val osName = System.getProperty("os.name").lowercase()
    val archName = System.getProperty("os.arch").lowercase()
    val os = when {
        osName.contains("win") -> "windows"
        osName.contains("mac") || osName.contains("darwin") -> "osx"
        else -> "linux"
    }
    val arch = if (archName == "aarch64" || archName == "arm64") "arm64" else "x64"
    "natives/${os}_${arch}"
}

abstract class ExtractHostSqliteNativesTask : DefaultTask() {
    @get:InputFiles
    abstract val nativeJars: ConfigurableFileCollection

    @get:Input
    abstract val nativeSubdir: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val archiveOperations: ArchiveOperations

    @get:Inject
    abstract val fileSystemOperations: FileSystemOperations

    @TaskAction
    fun extract() {
        val subdir = nativeSubdir.get()
        fileSystemOperations.sync {
            from(nativeJars.files.map { archiveOperations.zipTree(it) }) {
                include("$subdir/*")
                eachFile { relativePath = RelativePath(true, relativePath.lastName) }
                includeEmptyDirs = false
            }
            into(outputDir)
        }
    }
}

val extractHostSqliteNatives = tasks.register<ExtractHostSqliteNativesTask>("extractHostSqliteNatives") {
    nativeJars.from(hostSqliteNatives)
    nativeSubdir.set(hostSqliteNativeSubdir)
    outputDir.set(layout.buildDirectory.dir("host-sqlite-natives"))
}

tasks.withType<Test>().configureEach {
    forkEvery = 1
    dependsOn(extractHostSqliteNatives)
    val nativeDir = extractHostSqliteNatives.flatMap { it.outputDir }
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            val dir = nativeDir.get().asFile.absolutePath
            val current = System.getProperty("java.library.path").orEmpty()
            listOf("-Djava.library.path=$dir${File.pathSeparator}$current")
        },
    )
}
