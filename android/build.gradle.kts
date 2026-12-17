import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

// Plugins come from build-logic (convention plugins: opencode.android.library,
// opencode.android.feature, opencode.android.application).

abstract class VerifyNoDeclaredStubsTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val mainSourceDirectories: ConfigurableFileCollection

    @TaskAction
    fun verify() {
        val violations = mutableListOf<String>()
        val stubRegex = Regex("""(?:^|[^A-Za-z0-9_])@DeclaredStub\b""")
        for (dir in mainSourceDirectories.files) {
            if (!dir.exists()) continue
            dir.walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                .forEach { file ->
                    if (file.name == "DeclaredStub.kt") return@forEach
                    val text = file.readText(Charsets.UTF_8)
                    text.lineSequence().forEachIndexed { idx, line ->
                        if (stubRegex.containsMatchIn(line)) {
                            violations += "${file.absolutePath}:${idx + 1}: ${line.trim()}"
                        }
                    }
                }
        }
        if (violations.isNotEmpty()) {
            throw GradleException(
                "CI-STUB-01 FAILED: @DeclaredStub annotation(s) remain in main sources:\n" +
                    violations.joinToString("\n"),
            )
        }
        logger.lifecycle("CI-STUB-01 PASSED: 0 @DeclaredStub annotations in main sources across ${mainSourceDirectories.files.size} module source trees.")
    }
}

val verifyNoDeclaredStubs = tasks.register<VerifyNoDeclaredStubsTask>("verifyNoDeclaredStubs") {
    group = "verification"
    description = "CI-STUB-01 gate: fails release builds if any @DeclaredStub remains in main sources."
    mainSourceDirectories.from(
        subprojects.map { sub ->
            listOf(
                sub.layout.projectDirectory.dir("src/main/kotlin"),
                sub.layout.projectDirectory.dir("src/main/java"),
            )
        }.flatten(),
    )
}

val robolectricSdkDir = layout.buildDirectory.dir("robolectric-sdks")
val prepareRobolectricSdks = tasks.register<Sync>("prepareRobolectricSdks") {
    // Resolve each SDK separately: Gradle would select just one version in a shared configuration.
    for (sdk in listOf(libs.android.all.api34, libs.android.all.api35)) {
        from(configurations.detachedConfiguration(sdk.get()).apply { isTransitive = false })
    }
    into(robolectricSdkDir)
}

subprojects {
    tasks.withType<Test>().configureEach {
        // Local runs enforce wall-clock budgets; don't reuse CI results for those runs.
        inputs.property("ci", providers.environmentVariable("CI").orElse("false"))
        if (configurations.getByName("testImplementation").dependencies.any { it.group == "org.robolectric" && it.name == "robolectric" }) {
            inputs.files(prepareRobolectricSdks).withPathSensitivity(PathSensitivity.RELATIVE)
            systemProperty("robolectric.offline", "true")
            systemProperty("robolectric.dependency.dir", robolectricSdkDir.get().asFile.relativeTo(workingDir).path)
        }
    }
}
