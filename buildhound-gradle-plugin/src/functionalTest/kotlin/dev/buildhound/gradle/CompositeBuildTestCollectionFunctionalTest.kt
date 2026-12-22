package dev.buildhound.gradle

import dev.buildhound.commons.payload.BuildHoundJson
import dev.buildhound.commons.payload.BuildOutcome
import dev.buildhound.commons.payload.BuildPayload
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.io.TempDir

/**
 * Regression gate for plan 044: in a **composite** build the collector `BuildService` is instantiated
 * by an included build's task events (here a `build-logic` convention plugin the root applies, exactly
 * as the nowinandroid dev harness is structured) *before* the root's `taskGraph.whenReady` fills the
 * plan-016/024 mailbox — freezing the service param empty, so test telemetry was silently dropped
 * (`tests: []`). The locations therefore ride a finalizer Flow-action parameter, which resolves after
 * configuration.
 *
 * Also the regression gate for plan 056 (closes plan 045): the *same* composite freeze left every
 * `tasks[].type`/`cacheable` null and `derived.cacheableHitRate` null, because the type/cacheable
 * dictionary was joined on the collector's hot `onFinish` path — reading the same frozen service
 * param. Moving the join to a finalizer Flow-action parameter (the plan-046 channel) fixes this on
 * both the store and the CC-reuse run; the assertions below were confirmed **red on `main`**.
 */
class CompositeBuildTestCollectionFunctionalTest {

    @field:TempDir
    lateinit var projectDir: File

    private fun runner(vararg arguments: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(*arguments)

    private fun readPayload(): BuildPayload {
        val file = File(projectDir, "build/buildhound/build-payload.json")
        assertTrue(file.isFile, "expected payload at $file")
        return BuildHoundJson.payload.decodeFromString(BuildPayload.serializer(), file.readText())
    }

    /**
     * A root build that applies a convention plugin from an included `build-logic` build. Building that
     * plugin runs its `:jar` (etc.) during the root's *configuration*, so the collector sees task-finish
     * events and is instantiated before `whenReady` — the freeze this plan fixes. The root module has one
     * passing and one failing JUnit 5 test so we also assert a failed test is captured (never fails the
     * build via the plugin).
     */
    private fun setUpComposite() {
        // --- included build: a trivial project convention plugin ---
        val buildLogic = File(projectDir, "build-logic").apply { mkdirs() }
        File(buildLogic, "settings.gradle.kts").writeText("""rootProject.name = "build-logic"""")
        File(buildLogic, "build.gradle.kts").writeText(
            """
            plugins { `java-gradle-plugin` }
            repositories { mavenCentral() }
            gradlePlugin {
                plugins.create("conv") {
                    id = "my.conv"
                    implementationClass = "conv.ConvPlugin"
                }
            }
            """.trimIndent(),
        )
        File(buildLogic, "src/main/java/conv").apply { mkdirs() }
            .let { dir ->
                File(dir, "ConvPlugin.java").writeText(
                    """
                    package conv;
                    import org.gradle.api.Plugin;
                    import org.gradle.api.Project;
                    public class ConvPlugin implements Plugin<Project> {
                        public void apply(Project project) { }
                    }
                    """.trimIndent(),
                )
            }

        // --- root build: applies dev.buildhound (settings) + my.conv (project, from build-logic) ---
        File(projectDir, "settings.gradle.kts").writeText(
            """
            pluginManagement {
                includeBuild("build-logic")
                repositories { gradlePluginPortal(); mavenCentral() }
            }
            plugins { id("dev.buildhound") }
            rootProject.name = "composite-fixture"
            """.trimIndent(),
        )
        File(projectDir, "build.gradle.kts").writeText(
            """
            plugins { java; id("my.conv") }
            repositories { mavenCentral() }
            dependencies {
                testImplementation("org.junit.jupiter:junit-jupiter:6.1.1")
                testRuntimeOnly("org.junit.platform:junit-platform-launcher:6.1.1")
            }
            tasks.withType<Test>().configureEach { useJUnitPlatform() }
            """.trimIndent(),
        )
        File(projectDir, "src/test/java/com/example").apply { mkdirs() }
            .let { dir ->
                File(dir, "SampleTest.java").writeText(
                    """
                    package com.example;
                    import org.junit.jupiter.api.Test;
                    import static org.junit.jupiter.api.Assertions.*;
                    class SampleTest {
                        @Test void passes() { assertTrue(true); }
                        @Test void fails() { assertEquals(1, 2, "one is not two"); }
                    }
                    """.trimIndent(),
                )
            }
    }

    @Test
    fun `test telemetry is captured in a composite build (fails on main - frozen service param)`() {
        setUpComposite()

        // The build fails (a test fails); the plugin still assembles + writes telemetry.
        val result = runner("test", "--configuration-cache").buildAndFail()

        val payload = readPayload()
        assertEquals(BuildOutcome.FAILED, payload.outcome)
        val testTask = payload.tests.single { it.taskPath.endsWith(":test") }
        val sample = testTask.classes.single { it.className == "com.example.SampleTest" }
        assertEquals(1, sample.passed, "the passing case is captured")
        assertEquals(1, sample.failed, "the failing case is captured")
        assertTrue(
            testTask.failedOrRetried.any { it.name.startsWith("fails") },
            "the failed test rides the payload: ${testTask.failedOrRetried}",
        )
        assertTrue(result.output.contains("[buildhound] build"), "the summary line still prints")

        // Plan 056 (closes plan 045): the type/cacheable dictionary must join on the classpath path
        // even though a build-logic composite is applied — the same freeze plan 044 fixed for test
        // telemetry also hit this dictionary, since both used to read the same frozen service param.
        val compileJava = payload.tasks.single { it.path == ":compileJava" }
        assertNotNull(compileJava.type, "task type must be captured in a composite build (plan 056)")
        assertNotNull(compileJava.cacheable, "cacheable must be captured in a composite build (plan 056)")
        assertNotNull(
            payload.derived?.cacheableHitRate,
            "cacheableHitRate must be non-null (a fresh all-EXECUTED run may legitimately be 0.0)",
        )
    }

    @Test
    fun `composite test telemetry survives configuration cache store then reuse`() {
        setUpComposite()

        runner("test", "--configuration-cache").buildAndFail()
        val stored = readPayload()
        assertTrue(stored.tests.isNotEmpty(), "populated on the store run")
        // Plan 056 (closes plan 045): the dictionary join now rides the finalizer's Flow-action
        // parameter, so it is populated on the store run exactly like the test locations above.
        val storedCompileJava = stored.tasks.single { it.path == ":compileJava" }
        assertNotNull(storedCompileJava.type, "task type must be captured on the store run (plan 056)")
        assertNotNull(storedCompileJava.cacheable, "cacheable must be captured on the store run (plan 056)")
        assertNotNull(stored.derived?.cacheableHitRate, "cacheableHitRate must be non-null on the store run")

        // Reuse run: whenReady never fires, so the mailbox holder is empty — the locations
        // replay from the CC entry through the finalizer parameter.
        val reuse = runner("test", "--configuration-cache").buildAndFail()
        assertTrue(reuse.output.contains("Reusing configuration cache"), reuse.output)
        val reusedPayload = readPayload()
        assertNotEquals(stored.buildId, reusedPayload.buildId, "the reuse run must write its own payload")
        assertTrue(reusedPayload.tests.single().classes.isNotEmpty(), "populated again on the reuse run")
        // Plan 056: the Flow-action parameter is baked into the CC entry at store time and replays
        // on the hit (the same argument plan 046 validated for the toolchain channel) — proving the
        // dictionary rides the CC entry, not just the store build.
        val reusedCompileJava = reusedPayload.tasks.single { it.path == ":compileJava" }
        assertNotNull(reusedCompileJava.type, "task type must replay from the CC entry on reuse (plan 056)")
        assertNotNull(reusedCompileJava.cacheable, "cacheable must replay from the CC entry on reuse (plan 056)")
        assertNotNull(reusedPayload.derived?.cacheableHitRate, "cacheableHitRate must be non-null on the reuse run")
    }

    @Test
    fun `composite test telemetry is captured with configuration cache off`() {
        // The service-param freeze is instantiation timing, independent of the configuration cache.
        setUpComposite()

        runner("test", "--no-configuration-cache").buildAndFail()

        assertTrue(readPayload().tests.single().classes.isNotEmpty(), "populated without a cache entry")
    }
}
