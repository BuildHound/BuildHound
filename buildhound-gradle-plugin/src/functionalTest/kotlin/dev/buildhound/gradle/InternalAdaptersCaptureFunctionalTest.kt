package dev.buildhound.gradle

import dev.buildhound.commons.payload.BuildHoundJson
import dev.buildhound.commons.payload.BuildPayload
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.io.TempDir

/**
 * Internal-adapters capture, driven from the **single** core plugin + the **single** config block
 * (plan 074). Since the module is bundled onto the core plugin's classpath (`implementation`), a real
 * `logger.warn`, a real Gradle deprecation, and real cache operations flow through the actual daemon
 * listeners when a `buildhound { internalAdapters { } }` toggle is on — and through **nothing** when the
 * block is absent. The test JVM only reads the resulting payload JSON (parsed generically), so it
 * couples to no Gradle-internal or plugin class.
 *
 * The keystone case is [`applying the plugin with no internalAdapters block captures nothing`]: it is
 * the proof that *applying the plugin is not consent to use internal Gradle APIs* — the reversal this
 * plan makes defensible.
 */
class InternalAdaptersCaptureFunctionalTest {

    @field:TempDir
    lateinit var projectDir: File

    private fun runner(vararg args: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(*args)
    // No freshDaemon(): a warm daemon is safe for most cases because the wiring resets the daemon-static
    // toggles on every CC-miss build and capture is bounded to one build (plan 075).

    /**
     * A runner pinned to [dir] so the builds of one test share a daemon. Each test's first build is a
     * configuration-cache miss, which resets the toggles, so tests may share the daemon too.
     */
    private fun runnerIn(dir: File, vararg args: String): GradleRunner =
        GradleRunner.create()
            .withProjectDir(projectDir)
            .withPluginClasspath()
            .withArguments(*args)
            .withTestKitDir(dir)

    /**
     * @param internalAdapters the body of the `internalAdapters { }` block, or null to omit the block
     *   entirely (the default no-opt-in shape).
     * @param enabled the master switch; false exercises the "telemetry off ⇒ no capture, no stale leak" path.
     */
    private fun setUp(internalAdapters: String?, enabled: Boolean = true) {
        val block = internalAdapters?.let { "internalAdapters {\n$it\n}" } ?: ""
        val enabledLine = if (!enabled) "enabled = false" else ""
        File(projectDir, "settings.gradle.kts").writeText(
            """
            plugins { id("dev.buildhound") }
            rootProject.name = "ia-fixture"
            buildhound {
                $enabledLine
                $block
            }
            """.trimIndent(),
        )
        // Fixture tasks: `warn` emits a real WARN log line (with a secret + out-of-project path, to
        // prove scrubbing) and is configuration-cache-safe (only touches its own `logger`); `deprecate`
        // triggers a real Gradle deprecation by reading project state at execution time — which is itself
        // a CC violation, so it is a separate task the CC cases never invoke. `compileJava` (the java
        // plugin) is the cacheable task for cache-origin capture under --build-cache.
        File(projectDir, "build.gradle.kts").writeText(
            """
            plugins { java }
            tasks.register("warn") {
                doLast {
                    logger.warn("custom build warning secret=abc123XYZ456 outside /home/secret/creds.txt")
                }
            }
            tasks.register("deprecate") {
                doLast {
                    @Suppress("DEPRECATION")
                    logger.lifecycle("buildDir=" + project.buildDir)
                }
            }
            """.trimIndent(),
        )
        File(projectDir, "src/main/java/com/example/Foo.java").apply {
            parentFile.mkdirs()
            writeText("package com.example; public class Foo { public int x() { return 1; } }")
        }
    }

    private data class Block(val logWarnings: List<String>, val deprecations: List<String>, val cacheKeys: Map<String, String?>) {
        val tasks: Int get() = cacheKeys.size
    }

    /** Reads `extensions.internalAdapters` generically, or null when the key is absent. */
    private fun block(): Block? {
        val file = File(projectDir, "build/buildhound/build-payload.json")
        assertTrue(file.isFile, "expected a BuildHound payload at $file")
        val payload = BuildHoundJson.payload.decodeFromString(BuildPayload.serializer(), file.readText())
        val obj = payload.extensions["internalAdapters"]?.jsonObject ?: return null
        fun arr(key: String) = obj[key]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
        return Block(
            logWarnings = arr("logWarnings"),
            deprecations = arr("deprecations"),
            cacheKeys = obj["tasks"]?.jsonArray.orEmpty().associate { task ->
                task.jsonObject.getValue("path").jsonPrimitive.content to
                    task.jsonObject["cacheKey"]?.jsonPrimitive?.content
            },
        )
    }

    @Test
    fun `applying the plugin with no internalAdapters block captures nothing and touches no internal API`() {
        setUp(internalAdapters = null)
        val result = runner("warn", "compileJava", "--build-cache", "--warning-mode=all").build()

        // No extensions.internalAdapters key at all — the collector's accumulator stayed empty.
        assertTrue(block() == null, "no internalAdapters block must be produced without an opt-in")
        // And no internal-API risk notice was printed — nothing consented, nothing warned.
        assertTrue(
            !result.output.contains("reads internal Gradle APIs"),
            "no internal-API risk notice without an opt-in: ${result.output}",
        )
    }

    @Test
    fun `both warning catchers capture scrubbed entries and print the internal-API notice`() {
        setUp(
            internalAdapters = """
                collectDeprecations = true
                collectLogWarnings = true
            """.trimIndent(),
        )
        val result = runner("warn", "deprecate", "--warning-mode=all").build()

        assertTrue(
            result.output.contains("reads internal Gradle APIs") && result.output.contains("collectLogWarnings"),
            "expected the internal-API risk notice: ${result.output}",
        )
        val b = block() ?: error("expected an internalAdapters block")
        // logger.warn captured (proves the LoggingOutputInternal listener is wired) and scrubbed.
        assertTrue(b.logWarnings.any { it.contains("custom build warning") }, "logger.warn captured: ${b.logWarnings}")
        assertTrue(b.logWarnings.none { it.contains("abc123XYZ456") }, "secret scrubbed: ${b.logWarnings}")
        assertTrue(b.logWarnings.none { it.contains("/home/secret") }, "out-of-project path scrubbed: ${b.logWarnings}")
        // A real Gradle deprecation on its own stream (proves progress() extraction works).
        assertTrue(b.deprecations.isNotEmpty(), "a real deprecation was captured: ${b.deprecations}")
    }

    @Test
    fun `a disabled build captures nothing and leaves no stale rows for a later enabled build`() {
        // Build 1: master switch OFF but a toggle ON in the DSL. Telemetry off ⇒ the finalizer
        // short-circuits before the read-and-clear collector, so if the wiring captured here the rows
        // would survive in the daemon-static accumulator. The master gate must force the toggle off so
        // nothing is registered or captured. Disabled builds write no payload, so nothing to read yet.
        setUp(internalAdapters = "collectCacheOrigins = true", enabled = false)
        runnerIn(sharedTestKitDir, "compileJava", "--build-cache").build()

        // Build 2 (same daemon, same projectDir): master ON, every toggle OFF. Must not emit an
        // internalAdapters block from build 1's would-be capture (the master-switch stale-leak guard).
        setUp(internalAdapters = null)
        runnerIn(sharedTestKitDir, "compileJava", "--build-cache").build()
        assertTrue(block() == null, "a disabled prior build must leave no stale internalAdapters rows")
    }

    @Test
    fun `collectCacheOrigins captures task cache rows`() {
        setUp(internalAdapters = "collectCacheOrigins = true")
        runner("compileJava", "--build-cache").build()

        val b = block() ?: error("expected an internalAdapters block with cache origins on")
        assertTrue(b.tasks >= 1, "a cacheable task's cache row is captured: ${b.tasks}")
    }

    @Test
    fun `enabling only a warning catcher captures no cache telemetry`() {
        setUp(internalAdapters = "collectDeprecations = true")
        runner("deprecate", "compileJava", "--build-cache", "--warning-mode=all").build()

        val b = block() ?: error("expected an internalAdapters block with deprecations on")
        assertTrue(b.deprecations.isNotEmpty(), "the deprecation is captured: ${b.deprecations}")
        // Trap-2 guard: the cache data paths must stay gated on collectCacheOrigins, so no task rows leak.
        assertTrue(b.tasks == 0, "no cache rows when only a warning catcher is on: ${b.tasks}")
    }

    /**
     * A configuration-cache build in the class's shared daemon. Gradle keeps one entry per set of
     * requested tasks and replaces it when a `-P` value changes, so the tests below vary the tasks
     * along with the toggle; otherwise the later build could never hit.
     */
    private fun ccBuild(vararg args: String): BuildResult =
        runnerIn(sharedTestKitDir, *args, "--configuration-cache", "--warning-mode=all").build()

    private fun assertCacheHit(result: BuildResult) =
        assertTrue(result.output.contains("Reusing configuration cache"), result.output)

    @Test
    fun `an all-off CC-hit build after a toggle-on build in the same daemon must not capture (plan 075)`() {
        setUp(internalAdapters = null)
        ccBuild("warn")
        assertTrue(block() == null, "build 1 (all off) captures nothing")
        // Registers the daemon-static WARN listener, which stays for the daemon's life.
        ccBuild("warn", "compileJava", CAPTURE_LOG_WARNINGS)
        assertTrue(block()?.logWarnings?.isNotEmpty() == true, "build 2 (toggle on) captures")
        // Hits build 1's entry, so `whenReady` does not reset the toggle; the finalizer must.
        assertCacheHit(ccBuild("warn"))
        assertTrue(block() == null, "an all-off CC-hit build must not capture from a prior toggle-on build")
    }

    @Test
    fun `a disabled CC-hit build leaves no rows for a later enabled build (plan 075)`() {
        setUp(internalAdapters = null)
        ccBuild("warn", "-Pbuildhound.enabled=false")
        ccBuild("warn", "compileJava", CAPTURE_LOG_WARNINGS)
        assertTrue(block()?.logWarnings?.isNotEmpty() == true, "the toggle-on build captures")
        assertCacheHit(ccBuild("warn", "-Pbuildhound.enabled=false"))

        // Does not run `warn`, so any such line here was captured from the disabled build.
        ccBuild("compileJava", CAPTURE_LOG_WARNINGS)
        val leaked = block()?.logWarnings.orEmpty().filter { it.contains("custom build warning") }
        assertTrue(leaked.isEmpty(), "rows captured during a disabled build must be discarded: $leaked")
    }

    @Test
    fun `a toggle-on CC-hit build after an all-off build re-arms capture for the next one (plan 075)`() {
        setUp(internalAdapters = null)
        ccBuild("warn", CAPTURE_LOG_WARNINGS)
        ccBuild("warn", "compileJava")

        // Nothing can re-arm the listener before this build's only task, so it may capture nothing.
        assertCacheHit(ccBuild("warn", CAPTURE_LOG_WARNINGS))
        assertCacheHit(ccBuild("warn", CAPTURE_LOG_WARNINGS))
        assertTrue(
            block()?.logWarnings.orEmpty().any { it.contains("custom build warning") },
            "capture resumes on the following build: ${block()}",
        )
    }

    @Test
    fun `an opted-in build never emits what another build in the daemon logged (plan 075)`() {
        setUp(internalAdapters = null)
        // Logs once more after the finalizer, when the build's services are closed.
        File(projectDir, "build.gradle.kts").appendText(
            """

            abstract class LateWarning : BuildService<BuildServiceParameters.None>, AutoCloseable {
                override fun close() = Logging.getLogger("late").warn("warning at service close")
            }
            tasks.register("closeLate") {
                val late = gradle.sharedServices.registerIfAbsent("late", LateWarning::class) {}
                usesService(late)
                doLast { late.get() }
            }
            """.trimIndent(),
        )
        val optedIn = arrayOf("closeLate", "warn", CAPTURE_LOG_WARNINGS)
        ccBuild(*optedIn)
        assertTrue(block()?.logWarnings.orEmpty().any { it.contains("custom build warning") }, "${block()}")

        fun assertNothingForeign() {
            val leaked = block()?.logWarnings.orEmpty().filter { "service close" in it || "another project" in it }
            assertTrue(leaked.isEmpty(), "rows of another build: $leaked")
        }
        // Directly after it: a cache miss (which logs late again) and then a hit.
        ccBuild("closeLate", "compileJava", CAPTURE_LOG_WARNINGS)
        assertNothingForeign()
        assertCacheHit(ccBuild(*optedIn))
        assertNothingForeign()

        // After a project without the plugin, in the same daemon.
        val other = File(projectDir, "other").apply { mkdirs() }
        File(other, "settings.gradle.kts").writeText("rootProject.name = \"other\"")
        File(other, "build.gradle.kts").writeText(
            """tasks.register("foreign") { doLast { logger.warn("warning from another project") } }""",
        )
        runnerIn(sharedTestKitDir, "foreign").withProjectDir(other).build()
        assertCacheHit(ccBuild(*optedIn))
        assertNothingForeign()
    }

    @Test
    fun `two projects in one daemon each use their own salt and root, on a CC hit too (plan 119)`() {
        val toggles = "collectCacheOrigins = true\ncollectLogWarnings = true"
        val own = projectDir
        fun build(dir: File): BuildResult {
            projectDir = dir
            return ccBuild("compileJava", "warnInside", "--build-cache", "--rerun-tasks")
        }
        fun create(dir: File) {
            projectDir = dir.apply { mkdirs() }
            setUp(toggles)
            File(dir, "build.gradle.kts").appendText(
                """

                tasks.register("warnInside") {
                    val inside = file("inside.txt").path
                    doLast { logger.warn("see " + inside) }
                }
                """.trimIndent(),
            )
        }
        fun cacheKey(): String {
            assertTrue(block()?.logWarnings.orEmpty().contains("see inside.txt"), "own root: ${block()}")
            return block()?.cacheKeys?.get(":compileJava") ?: error("no cache key: ${block()}")
        }
        val other = File(own, "other")
        create(own)
        create(other)

        build(own)
        val first = cacheKey()
        build(other)
        // Same sources, so Gradle's own key is the same; only the salt separates the two projects.
        assertNotEquals(first, cacheKey(), "another project's keys are not comparable")
        assertCacheHit(build(own))
        assertEquals(first, cacheKey(), "a project's keys stay comparable between its builds")
    }

    @Test
    fun `a toggle wired to an absent or throwing provider counts as off and keeps the payload (plan 075)`() {
        setUp(
            internalAdapters =
                """collectLogWarnings = providers.gradleProperty("flag").map { it.toBooleanStrict() }""",
        )
        for (args in listOf(arrayOf("warn"), arrayOf("warn", "-Pflag=yes"))) {
            File(projectDir, "build/buildhound").deleteRecursively()
            ccBuild(*args)
            assertTrue(block() == null, "the payload is written, without the extension")
        }
    }

    @Test
    fun `capture survives a configuration-cache store then reuse (same toggle state)`() {
        setUp(internalAdapters = "collectLogWarnings = true")
        val store = runner("warn", "--configuration-cache", "--warning-mode=all").build()
        assertTrue(block()?.logWarnings?.isNotEmpty() == true, "captured on the store run")

        // The reuse run is a CC hit (whenReady skipped) with the SAME toggle state — capture rides the
        // daemon-static listener registered on the store run (the plan-044 "survives a CC hit" design).
        val reuse = runner("warn", "--configuration-cache", "--warning-mode=all").build()
        assertTrue(reuse.output.contains("Reusing configuration cache"), reuse.output)
        assertTrue(block()?.logWarnings?.isNotEmpty() == true, "capture continues on the CC-hit reuse run")
    }

    private companion object {
        val sharedTestKitDir: File by lazy { newClassTestKitDir() }
        const val CAPTURE_LOG_WARNINGS = "-Pbuildhound.internalAdapters.collectLogWarnings=true"
    }
}
