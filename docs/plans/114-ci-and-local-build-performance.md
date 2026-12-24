# 114 — Optimize CI pipeline and local build performance

## 1. Source

Owner request: optimize CI pipeline and local build performance without removing functionality or
reliability. Derived from BuildHound's own CI telemetry payloads (runs `51579030626` and
`51584088685`, where `:buildhound-gradle-plugin:functionalTest` accounts for 98.7% of `Build & test`
wall time at 750–917 s and `:buildhound-server:test` takes ~76 s with 43.5 s spent in retry sleeps),
independently reviewed and validated by Claude Opus 5.6 and Codex GPT-6.3 Astra.

## 2. Scope

In scope:
1. **Mocked connector retry sleeps (`buildhound-server`)**: inject Ktor's suspending `delay { }` hook
   in `ConnectorHttpClient.create` (keeping production `exponentialDelay()` unchanged), record
   backoff delays without sleeping in `GitHubActionsConnectorTest`, `GitLabConnectorTest`, and
   `AzureDevOpsConnectorTest`, and assert exact retry counts and backoff ranges.
2. **Warm Gradle User Home & selective TestKit daemon reuse (`buildhound-gradle-plugin`)**:
   - Pass a per-fork warm Gradle User Home (`-g`) to pure env-varying `freshDaemon()` tests
     (`CiEnvironmentBreadthFunctionalTest`, `SampleBenchmarkInitScriptFunctionalTest`,
     `BenchmarkFunctionalTest`, and the three env-varying tests in
     `BuildHoundSettingsPluginFunctionalTest`), excluding `PortalPublicationFunctionalTest` and
     `DogfoodInitScriptFunctionalTest` (which require isolated SNAPSHOT caches).
   - Reuse a per-class `testKitDir` (companion object, under `buildhound.testkit.root`) in
     `InvocationFunctionalTest`, `BuildCacheConfigFunctionalTest`, `MachineSpecsFunctionalTest`,
     `ChangedModulesFunctionalTest`, and the non-warmth tests in `WrapperFunctionalTest`, while
     keeping per-test `guhDir` isolation and keeping `freshDaemon()` on `WrapperFunctionalTest`'s
     COLD/WARM tests and on every configuration-cache store→hit test in those five classes.
3. **Parallel `functionalTest` execution with concurrency safeguards (`buildhound-gradle-plugin`)**:
   - Fix four concurrency hazards first:
     1. Per-fork default TestKit dir (`org.gradle.testkit.dir` via JUnit `LauncherSessionListener`
        keyed on `org.gradle.test.worker` under `buildhound.testkit.root`).
     2. `ProcessProbeFunctionalTest` race when another fork's daemon exits between `jps` and `jinfo`.
     3. `UploadFunctionalTest` released-port race (`deadPort` closed before Gradle runs).
     4. `LostBuildFunctionalTest` using `withEnvironment(neutralCiEnv())` without a dedicated daemon.
   - Configure `maxParallelForks` via `-Pbuildhound.test.maxParallelForks` (default `1` to protect
     8 GB local machines and 4-vCPU runners; `forkEvery = 0`; `isolatedProjectsTest` stays serial),
     set to `2` on 8-vCPU Linux CI legs (including `build-floor`), with macOS/Windows validated
     before promotion.
4. **CI toolchain & runner sizing (`.github/actions/setup-build`, `.github/workflows/ci.yml`)**:
   - Pre-install JDK `21` alongside `26` (`21` first, `26` last so `JAVA_HOME` stays 26) in
     `setup-build`; preserve `build-floor`'s `26` then `21` order.
   - Upgrade `build-floor` from `blacksmith-4vcpu-ubuntu-2404` to `blacksmith-8vcpu-ubuntu-2404`
     so 2-fork `functionalTest` takes it off the CI critical path.

Explicitly out of scope:
- Shared `PostgreSQLContainer` across the 20 server integration tests (low ROI, zero CI wall-time
  gain, Hikari pool / `pg_indexes` schema hazards).
- Removing dogfood `publishToMavenLocal`, `detekt`, or Gradle 8.14.4 floor checks.
- Global `gradle.properties` heap or worker bumps.

## 3. Design

- `buildhound-server/src/main/kotlin/dev/buildhound/server/connector/ConnectorHttpClient.kt`:
  add `retrySleep: suspend (Long) -> Unit = { delay(it) }` parameter wired to Ktor's `delay(block = retrySleep)` inside `install(HttpRequestRetry)`.
- `buildhound-gradle-plugin/src/functionalTest/kotlin/dev/buildhound/gradle/TestKitDirs.kt`:
  add `newClassTestKitDir()`, `warmEnvGradleUserHome()` (one per worker fork under
  `buildhound.testkit.root`), and a `TestKitWorkerDirListener` (`LauncherSessionListener`) registered
  via `META-INF/services/org.junit.platform.launcher.LauncherSessionListener` to isolate the default
  `org.gradle.testkit.dir` per Gradle test worker.
- `buildhound-gradle-plugin/build.gradle.kts`: wire `maxParallelForks` from
  `providers.gradleProperty("buildhound.test.maxParallelForks")` (default `1`, coerced to
  `1..Runtime.getRuntime().availableProcessors()`).
- `.github/actions/setup-build/action.yml` & `.github/workflows/ci.yml`: default `java-version` to
  `21\n26`, upgrade `build-floor` to `blacksmith-8vcpu-ubuntu-2404`, pass
  `-Pbuildhound.test.maxParallelForks=2` on the 8-vCPU Linux jobs (`build`, `build-floor`).

## 4. Test strategy

- Unit tests: `./gradlew :buildhound-server:test --rerun` verifying connector retry counts (4
  attempts = 1 + 3 retries), recorded exponential backoff ranges, and faster execution.
- Functional tests: `./gradlew :buildhound-gradle-plugin:functionalTest --rerun` with both default
  (`1` fork) and `-Pbuildhound.test.maxParallelForks=2`, confirming all tests pass with
  configuration cache enabled.
- Workflow validation: `actionlint` (if available) + CI matrix verification across Linux, macOS,
  Windows, and Gradle 8.14.4 floor.

## 5. Risks

- **Daemon memory pressure**: TestKit daemons linger 120 s (420–720 MB each). Defaulting
  `maxParallelForks` to `1` locally and capping CI at `2` (after reducing cold GUHs and fresh
  daemons in #2) avoids swap exhaustion.
- **CC-hit false confidence**: `freshDaemon()` is explicitly retained on CC store→hit tests so
  static-state bugs in `DaemonState` / internal adapters remain covered.
- **Warmth-window sensitivity**: `WrapperFunctionalTest` COLD/WARM tests stay on `freshDaemon()`.

## 6. Exit criteria

1. `./gradlew :buildhound-server:test --rerun` passes with retry-count and backoff assertions and
   runs ~40 s faster than baseline.
2. `./gradlew :buildhound-gradle-plugin:functionalTest --rerun` passes at both `1` and `2` forks
   with configuration cache enabled.
3. `./gradlew build` passes locally with zero detekt or CC violations.
4. Fresh-context code & architecture review and security & privacy review pass with findings fixed.
