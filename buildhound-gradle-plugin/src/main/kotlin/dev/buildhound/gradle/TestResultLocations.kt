package dev.buildhound.gradle

import java.io.Serializable

/**
 * Where one `Test` task writes its JUnit XML, captured at configuration time (plan 024).
 * Serializable so it rides the finalizer's Flow-action parameter
 * ([TelemetryFinalizerAction.Parameters.testResultLocations]), which is stored in the
 * configuration-cache entry and replayed on a hit, when the `whenReady` callback that built it
 * never runs.
 *
 * [junitXmlRequired] (plan 053, research F3) mirrors the public `Report.getRequired()` read on the
 * same `DirectoryReport`: `false` means an executed task's XML is flag-authoritative-absent, not
 * silently unparseable — [TestResultCollector] short-circuits before touching disk for such a task.
 */
data class TestResultLocations(
    val junitXmlDir: String,
    val module: String?,
    val junitXmlRequired: Boolean = true,
) : Serializable
