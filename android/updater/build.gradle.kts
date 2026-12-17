import java.io.File
import javax.inject.Inject
import org.gradle.api.DefaultTask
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
}

android {
    namespace = "ai.openvibe.android.updater"
}

val hostSqliteNatives = configurations.create("hostSqliteNatives") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

dependencies {
    api(project(":core"))
    api(project(":server"))
    implementation(project(":engine"))
    implementation(project(":workspace"))
    implementation(libs.okhttp)
    implementation("com.github.luben:zstd-jni:${libs.zstd.jni.get().version}@aar")
    implementation(libs.commons.compress)
    testImplementation(libs.zstd.jni)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.androidx.datastore.preferences)
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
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

abstract class ExtractUpdaterHostSqliteNativesTask : DefaultTask() {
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

val extractHostSqliteNatives = tasks.register<ExtractUpdaterHostSqliteNativesTask>("extractHostSqliteNatives") {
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
