package dev.buildhound.gradle

import java.io.File
import java.nio.file.Files
import org.gradle.testkit.runner.GradleRunner
import org.junit.platform.launcher.LauncherSession
import org.junit.platform.launcher.LauncherSessionListener

/**
 * Points the runner at a per-call-unique TestKit dir that lives **outside** the JUnit
 * `@TempDir` project dir (plan 049).
 *
 * The TestKit daemon lingers after `.build()` and keeps files open under its working dir. When
 * that dir sat inside `projectDir` (the `@TempDir`), JUnit's post-test `@TempDir` deletion hit
 * the daemon's open handles and threw `TempDirDeletionStrategy$DeletionException` on macOS and
 * Windows (Linux's POSIX unlink is immune). Relocating the dir keeps `projectDir` free of
 * daemon-held files, so its deletion always succeeds.
 *
 * A **fresh** (unique-every-call) dir is deliberate: these tests inject env via
 * `withEnvironment`, and TestKit daemon selection ignores env differences — a reused daemon
 * would serve a stale environment (or, across a rebuild, a stale plugin classpath). A unique dir
 * forces a new daemon that re-reads the test's injected env.
 */
internal fun GradleRunner.freshDaemon(): GradleRunner = withTestKitDir(newTestKitDir())

/**
 * A per-class TestKit dir under `buildhound.testkit.root` for suites that reuse one warm daemon
 * across test methods (held in a `companion object`) without colliding with other classes or
 * parallel worker forks (plan 114).
 */
internal fun newClassTestKitDir(): File = newRootedDir("testkit-class-")

/**
 * A single warm Gradle User Home shared across pure env-varying `freshDaemon()` calls within one
 * test worker JVM (plan 114). Each call still starts a fresh daemon (so `withEnvironment` is read
 * by a new JVM), while avoiding the ~11 s cold-GUH initialization cost on every invocation. Do NOT
 * use in tests that assert GUH property precedence or resolve local SNAPSHOT publications.
 */
private val warmEnvGuh: File by lazy { newRootedDir("guh-warm-") }

internal fun warmEnvGradleUserHome(): File = warmEnvGuh

/**
 * Isolates Gradle TestKit's default `org.gradle.testkit.dir` per parallel test worker fork
 * (plan 114). Without this, all forks share `build/tmp/functionalTest/work/.gradle-test-kit`,
 * allowing another fork's daemon or shutdown hook to interfere with daemon-reusing fixtures.
 * Each test JVM creates a fresh directory under `buildhound.testkit.root` (reclaimed by `clean`).
 */
class TestKitWorkerDirListener : LauncherSessionListener {
    override fun launcherSessionOpened(session: LauncherSession) {
        if (System.getProperty("org.gradle.testkit.dir").isNullOrBlank()) {
            val worker = System.getProperty("org.gradle.test.worker", "1")
            val dir = newRootedDir("testkit-worker-$worker-")
            System.setProperty("org.gradle.testkit.dir", dir.absolutePath)
        }
    }
}

/**
 * A fresh TestKit dir under `buildhound.testkit.root` (set by the `functionalTest` task to the
 * module `build/` dir so `clean` reclaims the lingering daemons), falling back to the JVM temp
 * dir when the property is absent.
 */
private fun newTestKitDir(): File = newRootedDir("testkit-")

/**
 * A fresh per-test Gradle User Home for `-g`, living under the same reclaimed-by-`clean` root as
 * the TestKit dirs (plan 092) — never under a JUnit `@TempDir`.
 *
 * The lingering TestKit daemon keeps GUH cache files (journal, file hashes, Kotlin DSL caches)
 * open after `.build()` returns, and TestKit has no daemon-stop API — daemons die with the test
 * JVM's shutdown hook, long after JUnit's per-test `@TempDir` deletion runs. On Windows those
 * open handles made that deletion throw `TempDirDeletionStrategy$DeletionException` for every
 * test in the four `-g` classes. Same hazard, same cure as plan 049's TestKit-dir relocation.
 *
 * Initialize as an instance field (`private val guhDir = newGradleUserHome()`): the default
 * per-method test lifecycle then yields a GUH fresh per test but stable across the runs *within*
 * one test, which store→hit configuration-cache pairs rely on.
 */
internal fun newGradleUserHome(): File = newRootedDir("guh-")

private fun newRootedDir(prefix: String): File {
    val root = File(System.getProperty("buildhound.testkit.root") ?: System.getProperty("java.io.tmpdir"))
    root.mkdirs()
    return Files.createTempDirectory(root.toPath(), prefix).toFile()
}

/**
 * The CI + AI-agent environment markers stripped by [neutralCiEnv] so an inner TestKit build's
 * BuildHound CI/agent detection is steered only by what the test injects — never by the *outer*
 * CI runner the suite happens to execute on. Mirrors the marker set proven in
 * `CiEnvironmentBreadthFunctionalTest`; kept here so any test needing a CI-neutral inner build can
 * share one authoritative list.
 */
internal val CI_ENV_MARKERS: Set<String> = setOf(
    "CI", "GITHUB_ACTIONS", "TF_BUILD", "GITLAB_CI", "JENKINS_URL", "TEAMCITY_VERSION", "CIRCLECI",
    "CIRCLE_BUILD_URL", "bamboo_resultsUrl", "TRAVIS_JOB_ID", "BITRISE_BUILD_URL", "GO_SERVER_URL",
    "BUILDKITE", "CLAUDECODE", "CODEX_THREAD_ID", "CODEX_SANDBOX_NETWORK_DISABLED", "CURSOR_AGENT",
    "OPENCODE", "GEMINI_CLI", "ANDROID_STUDIO_AGENT",
)

/**
 * A copy of the current process environment with every CI/agent marker (and `BUILDHOUND_*` override)
 * removed, for `GradleRunner.withEnvironment(...)`. Without this an inner TestKit build inherits the
 * outer runner's `GITHUB_ACTIONS`/`GITHUB_BASE_REF`, which makes BuildHound's CI detection fire (e.g.
 * `ci.targetBranch`), diverging inner-build behaviour between a local run and a CI run — a
 * portability trap, not a real signal. Combine with [freshDaemon] when env vars vary across calls
 * (TestKit daemon selection ignores env differences, so a reused daemon could otherwise serve the
 * outer CI env); suites where every run passes the identical neutral env (`LostBuildFunctionalTest`,
 * `ChangedModulesFunctionalTest`) may use a dedicated [newClassTestKitDir] instead (plan 114).
 */
internal fun neutralCiEnv(): Map<String, String> =
    System.getenv().filterKeys { it !in CI_ENV_MARKERS && !it.startsWith("BUILDHOUND_") }
