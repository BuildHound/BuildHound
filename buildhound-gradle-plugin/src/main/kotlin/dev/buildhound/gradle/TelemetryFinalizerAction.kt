package dev.buildhound.gradle

import dev.buildhound.commons.payload.ArtifactSize
import dev.buildhound.commons.payload.BuildHoundCollectorRegistry
import dev.buildhound.commons.payload.BuildHoundExtensionContributor
import dev.buildhound.commons.payload.BuildHoundJson
import dev.buildhound.commons.payload.BuildMode
import dev.buildhound.commons.payload.BuildOutcome
import dev.buildhound.commons.payload.BuildPayload
import dev.buildhound.commons.payload.ConfigurationCacheState
import dev.buildhound.commons.payload.ExtensionContributionContext
import dev.buildhound.commons.payload.FingerprintInfo
import dev.buildhound.commons.payload.JvmArtifactSize
import dev.buildhound.commons.payload.PayloadScrubber
import dev.buildhound.commons.payload.ProjectEvaluation
import dev.buildhound.commons.payload.StartMarker
import dev.buildhound.commons.payload.TaskExecution
import dev.buildhound.commons.payload.TaskOutcome
import dev.buildhound.commons.payload.TestTelemetryInfo
import dev.buildhound.report.ReportAssets
import dev.buildhound.internaladapters.InternalAdaptersState
import java.io.File
import java.util.ServiceLoader
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.gradle.api.flow.FlowAction
import org.gradle.api.flow.FlowParameters
import org.gradle.api.logging.Logging
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.services.ServiceReference
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional

/**
 * Runs once, after the build finished (spec §3.2): assembles the schema-v1 payload and writes it to
 * `build/buildhound/build-payload.json` (HTML artifact + upload build on it in later chunks). Hard
 * rule: never fails the build — every error is logged at warn and swallowed.
 */
@Suppress("UnstableApiUsage")
class TelemetryFinalizerAction : FlowAction<TelemetryFinalizerAction.Parameters> {

    interface Parameters : FlowParameters {
        @get:Input val enabled: Property<Boolean>

        @get:Input val mode: Property<TelemetryMode>

        @get:Input val tags: MapProperty<String, String>

        /**
         * This build's effective `internalAdapters {}` toggles, already combined with the master
         * switch (plan 075). Flow-action parameters because these replay from the CC entry on a hit,
         * where the `whenReady` wiring that normally sets the toggles does not run.
         */
        @get:Input val collectCacheOrigins: Property<Boolean>

        @get:Input val collectDeprecations: Property<Boolean>

        @get:Input val collectLogWarnings: Property<Boolean>

        @get:ServiceReference val collector: Property<TaskEventCollector>

        /**
         * Detected AGP/KGP/KSP versions (plan 046). A finalizer parameter — not a [collector]
         * service parameter — because the value is only known after `whenReady` runs, and in a
         * composite build an included build's task can instantiate the collector service (freezing
         * its parameters) during the root's configuration, before `whenReady`. The finalizer's
         * parameters are resolved after configuration, so the mailbox is populated by then; the
         * value is replayed on a CC hit. Always set, like
         * [environment]/[invocation]/[buildStructure]/[wrapper]: the mailbox is seeded with an
         * empty `DetectedToolchain()` and the provider always returns it (or the detected values),
         * so this is never actually optional — no `@get:Optional`.
         */
        @get:Input val toolchain: Property<DetectedToolchain>

        /**
         * JVM archive-task output locations (plan 072, research F22), delivered on the same
         * after-configuration Flow-action channel as [toolchain] — resolved after `whenReady` fills
         * the mailbox, immune to the composite-build service-param freeze, replayed on a CC hit.
         * Locations only; the finalizer reads `File.length()` at execution time, gated on the
         * task's produced-output outcome + `File.exists()` (only-what-ran). Empty when no archive
         * task ran.
         */
        @get:Input @get:Optional val jvmArtifacts: ListProperty<JvmArtifactLocation>

        /**
         * Task path → static type/cacheable/nonCacheableReason dictionary (plan 016), delivered as
         * a finalizer parameter rather than a collector-service parameter (plan 056, closes plan
         * 045). The finalizer is the dictionary's sole reader, so — exactly like [toolchain]
         * (plan 046) — it rides a Flow-action parameter, resolved after configuration, immune to
         * the composite-build hazard where an included build's task-finish event instantiates the
         * collector *service* (freezing its params) before the root's `whenReady` fills the mailbox
         * (plan 044). Missing keys (isolated projects, a capture failure) join to null — a total
         * lookup, never a partial one.
         */
        @get:Input val taskMetadata: MapProperty<String, TaskMetadata>

        /**
         * Test-task path → JUnit XML output location (plan 024), on the same after-configuration
         * Flow-action channel as [taskMetadata]: immune to the composite-build service-param freeze
         * (plan 044), and baked into each CC entry so a hit replays that entry's own locations.
         * Empty under isolated projects or when test collection is off.
         */
        @get:Input val testResultLocations: MapProperty<String, TestResultLocations>

        @get:Input @get:Optional val fingerprints: Property<CollectedFingerprints>

        @get:Input val buildFailed: Property<Boolean>

        /** Build-failure detail (plan 044); absent on a successful build. */
        @get:Input @get:Optional val failure: Property<CollectedFailure>

        @get:Input val environment: Property<CollectedEnvironment>

        /**
         * Invocation-switch & performance-flag posture (plan 051). Always set, like [environment]/
         * [vcs]: [InvocationValueSource.obtain] returns an empty (not absent) [CollectedInvocation]
         * when disabled, so this is never actually optional.
         */
        @get:Input val invocation: Property<CollectedInvocation>

        @get:Input val vcs: Property<CollectedVcs>

        /**
         * Change blast-radius attribution (plan 063, research F13); optional/absent when no diff
         * base resolved (no CI target branch and no `last-built-sha` file, git
         * absent/timeout/detached HEAD).
         */
        @get:Input @get:Optional val changedModules: Property<CollectedChangedModules>

        @get:Input @get:Optional val ci: Property<CollectedCi>

        /** Benchmark activation context (plan 030); optional/absent on non-benchmark builds. */
        @get:Input @get:Optional val benchmark: Property<CollectedBenchmark>

        /**
         * JVM process snapshot (plan 029); optional/empty when disabled or JDK tools are absent.
         */
        @get:Input @get:Optional val processes: ListProperty<CollectedProcess>

        /**
         * Declared build-structure inventory (plan 069, research F19). Always set, like
         * [environment]/[invocation]: [BuildStructureValueSource.obtain] returns an empty (not
         * absent) [CollectedBuildStructure] when disabled or uncaptured (master switch off at apply
         * time, or a guarded walk/probe failure), so this is never actually optional.
         */
        @get:Input val buildStructure: Property<CollectedBuildStructure>

        /**
         * Isolated-projects activation flag (plan 069): the plugin already computes this at
         * `whenReady` but had never shipped it. A plain scalar baked at apply() time — parallel to
         * [configurationCacheRequested] — so it stays accurate on both a CC store and a replayed
         * hit.
         */
        @get:Input val isolatedProjectsActive: Property<Boolean>

        /**
         * Wrapper & startup-phase telemetry (plan 066, research F16). Always set, like
         * [environment]/[invocation]: [WrapperValueSource.obtain] returns an empty (not absent)
         * [CollectedWrapper] when disabled or every probe degraded, so this is never actually
         * optional.
         */
        @get:Input val wrapper: Property<CollectedWrapper>

        /**
         * Committed build-cache config snapshot (plan 067, research F17), delivered on the same
         * after-configuration Flow-action channel as [toolchain] — resolved after
         * `settingsEvaluated` fills the mailbox, baked into the CC entry, replayed on a hit (cache
         * config is stable across builds). Always set, like [toolchain]: the mailbox is seeded with
         * an empty `BuildCacheConfigSnapshot()` and the provider always returns it (or the
         * snapshotted values, or the still-empty default when a guarded `settingsEvaluated` read
         * failed) — never actually optional, so no `@get:Optional`.
         */
        @get:Input val buildCache: Property<BuildCacheConfigSnapshot>

        @get:Input val configurationCacheRequested: Property<Boolean>

        /**
         * The `org.gradle.configuration-cache.parallel` flag (plan 064, research F14), wired from
         * `settings.providers.gradleProperty(...)` — a **provider read** (a tracked CC input
         * resolved after configuration, baked into the CC entry, replayed on a hit), never
         * `System.getProperty`. Optional/absent when the property is unset (Gradle's own default is
         * off). Deliberately the plan's `providers.gradleProperty` source, not
         * `BuildFeatures.configurationCache` — that public feature surfaces only
         * `.requested`/`.active`, never the parallel flag (plan-064 divergence note).
         */
        @get:Input @get:Optional val configurationCacheParallel: Property<Boolean>

        @get:Input val projectKey: Property<String>

        @get:Input val requestedTasks: ListProperty<String>

        /**
         * `-x`/`--exclude-task` names, sorted (plan 054); part of the CC key like [requestedTasks].
         */
        @get:Input val excludedTaskNames: ListProperty<String>

        @get:Input val outputDir: Property<String>

        @get:Input val htmlReportEnabled: Property<Boolean>

        @get:Input val testsCollect: Property<Boolean>

        /**
         * Internal failure-injection seam (`buildhound.internal.failTestCollection`); default off.
         */
        @get:Input val failTestCollection: Property<Boolean>

        @get:Input val kotlinBundle: Property<Boolean>

        @get:Input @get:Optional val kotlinReportOutput: Property<String>

        @get:Input @get:Optional val kotlinJsonDirectory: Property<String>

        @get:Input val rootDir: Property<String>

        @get:Input @get:Optional val serverUrl: Property<String>

        @get:Input @get:Optional val serverToken: Property<String>

        @get:Input val jobSummary: Property<Boolean>

        @get:Input @get:Optional val dashboardUrl: Property<String>

        @get:Input val localBuildsEnabled: Property<Boolean>

        @get:Input val requireOptInFile: Property<Boolean>

        /**
         * uploadInBackground (plan 027): a local build spools instead of an inline upload attempt.
         */
        @get:Input val uploadInBackground: Property<Boolean>

        /**
         * Override for the opt-in marker path (`buildhound.optin.file`); default
         * ~/.buildhound/optin.
         */
        @get:Input @get:Optional val optInFile: Property<String>
    }

    // This is the build-finalization orchestration boundary; keeping the ordered fallback pipeline
    // together makes its never-fail behavior and telemetry dependencies auditable.
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    override fun execute(parameters: Parameters) {
        runCatching {
            // Consume the heuristic mark first, unconditionally: a stale mark would make
            // the next build in this daemon misreport its CC state.
            val execution = DaemonState.executionRan()
            // Settle the internal-adapters toggles before any short-circuit (plan 075): a disabled
            // build must also discard what a listener left by an earlier opted-in build captured, or
            // a later enabled build would emit it. Module state only; links no internal Gradle type.
            InternalAdaptersState.settleBuild(
                projectRoot = parameters.rootDir.orNull,
                collectCacheOrigins = parameters.collectCacheOrigins.getOrElse(false),
                collectDeprecations = parameters.collectDeprecations.getOrElse(false),
                collectLogWarnings = parameters.collectLogWarnings.getOrElse(false),
            )
            // Drain (read-then-clear) the per-project config-timings sidecar next, also
            // unconditionally — before the enabled/mode short-circuits and regardless of CC state
            // (052 review fix). The beforeProject/afterProject writer is gated only by the
            // apply-time master switch, so a DSL-disabled (enabled=false / mode=DISABLED) build
            // still writes timing files; if this finalizer skipped the clear, a LATER enabled build
            // would read them and misattribute the previous build's timings to itself. Clearing and
            // *reporting* are separate decisions: whether the drained records enter the payload is
            // decided below (null on a CC hit; moot on the early returns). Own guard — not the
            // outer one — so a corrupt/locked dir degrades to "no block" without aborting the rest
            // of finalization or writing a failure marker for a disabled build.
            val drainedEvaluations = runCatching {
                parameters.rootDir.orNull?.let { readProjectEvaluations(File(it)) }
            }
                .getOrElse {
                    logger.info(
                        "[buildhound] config-timings sidecar drain failed (build unaffected): {}",
                        it.message,
                    )
                    null
                }
            // Master switch (spec §3.4): nothing is probed, assembled, or logged when off —
            // the value-source providers are never queried, so no salt is created either.
            if (!parameters.enabled.getOrElse(true)) return@runCatching
            val configuredMode = parameters.mode.getOrElse(TelemetryMode.AUTO)
            // disabled behaves like enabled=false: nothing is probed (spec §3.4).
            if (configuredMode == TelemetryMode.DISABLED) return@runCatching

            val ci = parameters.ci.orNull
            val benchmark = parameters.benchmark.orNull
            val mode =
                PayloadAssembler.resolveMode(configuredMode, ci, benchmark) ?: return@runCatching

            val collector = parameters.collector.get()
            // Task type/cacheable/nonCacheableReason dictionary (plan 016) joined here, not in the
            // collector's onFinish (plan 056, closes plan 045): the finalizer is now the
            // dictionary's
            // sole reader, so it rides the same after-configuration Flow-action channel as
            // toolchain
            // (plan 046) and is immune to the composite-build service-param freeze (plan 044). A
            // total lookup — a task with no dictionary entry (isolated projects, capture failure)
            // simply keeps its already-null fields, never a partial join.
            val taskMetadata = parameters.taskMetadata.getOrElse(emptyMap())
            val tasks = joinTaskMetadata(collector.snapshot(), taskMetadata)
            // AGP/KGP/KSP versions detected at config time (plan 046); replayed on a CC hit.
            val toolchain = parameters.toolchain.getOrElse(DetectedToolchain())
            // Lost-build reconciliation (plan 033): before this build's own payload, delete this
            // build's marker (it finalized → not interrupted) and synthesize+route an INTERRUPTED
            // build for any *other* stale marker in `started/`. Best-effort; never fails the build.
            val serverReachable = reconcileStartMarkers(parameters, ownBuildId = collector.buildId)
            val ccState =
                configurationCacheState(
                    parameters.configurationCacheRequested.getOrElse(false),
                    execution,
                )
            // Config-cache hit skips configuration entirely; entry-load time is not
            // measured, so report 0 rather than the (absent) marks. Otherwise the marked
            // duration, or null when unmeasurable (plan 016).
            val configurationMs =
                if (ccState == ConfigurationCacheState.HIT) 0L else execution.configurationMs
            // CC entry byte size (plan 064, research F14): measured only when CC is actually on
            // this
            // build (HIT/MISS_STORED), so a stale sibling entry left by an earlier CC run is never
            // reported for a DISABLED build. Finalizer/execution-time read (the finalizer has
            // rootDir)
            // — never at config time, which would make the dir a CC fingerprint input (arch §2 rule
            // 9).
            // Degrades to null on any unrecognized layout / guarded probe failure.
            val ccEntrySizeBytes =
                if (
                    ccState == ConfigurationCacheState.HIT ||
                        ccState == ConfigurationCacheState.MISS_STORED
                ) {
                    parameters.rootDir.orNull?.let { CcEntrySize.newestEntryBytes(File(it)) }
                } else {
                    null
                }
            // CC entry-load proxy (plan 064): only on a HIT (configuration was skipped, so this
            // measures
            // entry-load + task-graph readiness), from the service-instantiation anchor to the
            // earliest
            // task start. Null on every non-HIT build and when unmeasurable (no anchor / no task /
            // a
            // non-positive interval) — a labelled best-effort proxy, distinct from configurationMs.
            val ccLoadMs =
                if (ccState == ConfigurationCacheState.HIT) {
                    ccLoadMs(execution.executionStartedMs, tasks.minOfOrNull { it.startMs })
                } else {
                    null
                }
            // Per-project configuration-time attribution (plan 052): beforeProject/afterProject
            // write
            // directly at configuration time, so on a CC hit configuration never ran this build and
            // whatever the unconditional drain above collected can only be a prior build's
            // leftovers —
            // mirror the configurationMs HIT branch above and report null rather than
            // misattributing
            // stale data to this build. On a non-HIT build the drained records are this build's own
            // afterProject writes: every finalizer pass — enabled or not, HIT or not — clears the
            // dir,
            // so a narrower next invocation never inherits a wider build's leftover per-project
            // files
            // (the plan's stale-file-correctness risk).
            val projectEvaluations =
                if (ccState == ConfigurationCacheState.HIT) null else drainedEvaluations
            // Build-level input fingerprints (plan 022). Per-task capture is deferred (see the
            // plan §8 divergence); the schema's `tasks` map stays reserved for it.
            val fingerprints =
                FingerprintInfo(build = parameters.fingerprints.orNull?.build.orEmpty())

            // Kotlin build-report bundling (plan 023): warn once if misconfigured on a Kotlin
            // build, then bundle whatever the wired json directory holds in this build's window.
            val startedAtMs = tasks.minOfOrNull { it.startMs } ?: System.currentTimeMillis()
            val bundleKotlin = parameters.kotlinBundle.getOrElse(true)
            val hasKotlinCompilations = tasks.any { task ->
                task.type?.contains("KotlinCompile") == true ||
                    task.path.substringAfterLast(':').let {
                        it.startsWith("compile") && it.contains("Kotlin")
                    }
            }
            KotlinReportBundler.warnIfMisconfigured(
                enabled = bundleKotlin,
                reportOutput = parameters.kotlinReportOutput.orNull,
                jsonDirectory = parameters.kotlinJsonDirectory.orNull,
                hasKotlinCompilations = hasKotlinCompilations,
                warn = { logger.warn(it) },
            )
            val kotlin =
                if (bundleKotlin) {
                    // rootDir so a relative kotlin.build.report.json.directory resolves like KGP
                    // does
                    // (against the root project), not against the daemon's working directory.
                    KotlinReportBundler.bundle(
                        parameters.kotlinJsonDirectory.orNull,
                        startedAtMs,
                        parameters.rootDir.orNull,
                        { logger.warn(it) },
                    )
                } else {
                    null
                }

            // Test results (plan 024): parse each executed Test task's JUnit XML. Locations are
            // captured at config time and delivered as a finalizer parameter. The widened
            // TestCollectionResult (plan 053, research F3) also carries the flag-authoritative
            // degraded state for tasks whose JUnit XML was disabled — mutually exclusive per task
            // with an entry in `results`, only reachable inside this same testsCollect guard so
            // `collect = false` never produces a note.
            val testCollection =
                if (parameters.testsCollect.getOrElse(true)) {
                    TestResultCollector.collect(
                        locations = parameters.testResultLocations.getOrElse(emptyMap()),
                        taskOutcomes = tasks.associate { it.path to it.outcome },
                        warn = { logger.warn(it) },
                        failInjection = parameters.failTestCollection.getOrElse(false),
                    )
                } else {
                    TestResultCollector.TestCollectionResult(emptyList(), emptyList())
                }
            val tests = testCollection.results
            val testTelemetry =
                TestTelemetryInfo(testCollection.xmlDisabledTasks).takeIf {
                    it.xmlDisabledTasks.isNotEmpty()
                }

            // Android artifact sizes (plan 031): read the JSON-line files the AGP size tasks wrote.
            // A genuine read failure (corrupt/locked dir) propagates to the finalizer's outer
            // runCatching → warn + marker, never a failed build (§3 finalizer read).
            val artifacts = parameters.rootDir.orNull?.let { readArtifacts(File(it)) }.orEmpty()

            // JVM archive sizes (plan 072, research F22): cross-reference each config-time archive
            // location against this build's task outcomes and measure File.length() only for
            // archive
            // tasks that actually produced output. Boot builds both `jar` (plain classifier) and
            // `bootJar` by default (Boot 2.5+), so a default Boot module contributes two rows here;
            // the
            // produced-output-outcome + File.exists() filter also correctly handles a user-disabled
            // `jar`, whose declared path would otherwise report a stale/absent artifact.
            // Runs inside the finalizer's outer runCatching → warn + marker, never a failed build.
            val jvmArtifacts =
                readJvmArtifacts(
                    parameters.jvmArtifacts.getOrElse(emptyList()),
                    tasks.associate { it.path to it.outcome },
                )

            // Addon extensions (plan 039): ServiceLoader-discover contributors on the settings
            // classpath and merge their JSON sections. Execution-time only (adds no CC input — the
            // functional test asserts CC reuse); every failure degrades to no extensions. Each
            // contributor is individually guarded inside the registry so one bad addon can't
            // suppress
            // another, and the whole block is wrapped so discovery itself can never fail the build.
            val extensions = runCatching {
                val contributors =
                    ServiceLoader.load(
                            BuildHoundExtensionContributor::class.java,
                            javaClass.classLoader,
                        )
                        .toList()
                if (contributors.isEmpty()) {
                    emptyMap()
                } else {
                    BuildHoundCollectorRegistry.collect(
                        contributors,
                        ExtensionContributionContext(
                            projectKey = parameters.projectKey.orNull,
                            mode = mode,
                            tasks = tasks,
                            ci = PayloadAssembler.ciInfo(ci),
                        ),
                        onWarn = { logger.warn("[buildhound] {}", it) },
                    )
                }
            }
                .getOrElse {
                    logger.warn(
                        "[buildhound] addon extension discovery skipped (build unaffected): {}",
                        it.message,
                    )
                    emptyMap()
                }

            // avoidedMs + criticalPath edges are core `derived` inputs sourced from the opt-in
            // internal-adapters module (plan 038). Core stays internal-API-free: it reads two
            // well-known optional fields out of the addon's opaque JSON, never a Gradle-internal
            // type.
            val (avoidedMs, dependencyEdges) = internalAdaptersDerivedInputs(extensions)

            val payload =
                PayloadAssembler.assemble(
                    // Shared with the collector's start-marker (plan 033): same id both places so
                    // this
                    // build's own marker is the one deleted during reconciliation above.
                    buildId = collector.buildId,
                    projectKey = parameters.projectKey.orNull,
                    mode = mode,
                    buildFailed = parameters.buildFailed.get(),
                    failure = parameters.failure.orNull,
                    requestedTasks = parameters.requestedTasks.getOrElse(emptyList()),
                    excludedTaskNames = parameters.excludedTaskNames.getOrElse(emptyList()),
                    tasks = tasks,
                    environment = parameters.environment.orNull,
                    invocation = parameters.invocation.orNull,
                    vcs = parameters.vcs.orNull,
                    ci = ci,
                    configurationCache = ccState,
                    // org.gradle.configuration-cache.parallel posture (plan 064); null when
                    // unset/uncaptured.
                    configurationCacheParallel = parameters.configurationCacheParallel.orNull,
                    daemonReused = execution.daemonReused,
                    tags = parameters.tags.getOrElse(emptyMap()),
                    nowMs = System.currentTimeMillis(),
                    projectRoots = scrubRoots(parameters.rootDir.orNull),
                    configurationMs = configurationMs,
                    ccEntrySizeBytes = ccEntrySizeBytes,
                    ccLoadMs = ccLoadMs,
                    fingerprints = fingerprints,
                    kotlin = kotlin,
                    tests = tests,
                    testTelemetry = testTelemetry,
                    processes = parameters.processes.getOrElse(emptyList()),
                    // Execution-window resource usage (plan 104): the end sample is taken here — the
                    // finalizer is the last plugin-controlled instant, pairing with the baseline the
                    // collector service stamped at execution start. Guarded like every other probe:
                    // an unreadable management bean degrades the block to null, never the build.
                    resourceUsage = runCatching { ResourceUsageProbe.collect(execution.resourceBaseline) }
                        .getOrNull(),
                    benchmark = benchmark,
                    artifacts = artifacts,
                    jvmArtifacts = jvmArtifacts,
                    // Declared build-structure inventory + isolated-projects flag (plan 069); the
                    // former
                    // is a plugin-side DTO the assembler maps to the wire BuildStructureInfo (null
                    // when
                    // unknown), the latter rides in environment.isolatedProjects.
                    buildStructure = parameters.buildStructure.orNull,
                    isolatedProjects = parameters.isolatedProjectsActive.getOrElse(false),
                    wrapper = parameters.wrapper.orNull,
                    // Committed build-cache config snapshot (plan 067): the assembler maps this
                    // plugin-side
                    // DTO into environment.buildCache (null when uncaptured / every field null).
                    buildCache = parameters.buildCache.orNull,
                    // Change blast-radius attribution (plan 063): plugin-side DTO → wire
                    // ChangedModulesInfo;
                    // null when no diff base resolved.
                    changedModules = parameters.changedModules.orNull,
                    projectEvaluations = projectEvaluations.orEmpty(),
                    extensions = extensions,
                    avoidedMs = avoidedMs,
                    dependencyEdges = dependencyEdges,
                    agp = toolchain.agp,
                    kgp = toolchain.kgp,
                    ksp = toolchain.ksp,
                    springBoot = toolchain.springBoot,
                )

            // Record this build's HEAD sha as the diff base for the NEXT local iterative build
            // (plan
            // 063): under `.gradle` (not `build/`) so it survives `clean`, like the identity salt.
            // Best-effort — a write failure degrades the *next* build's LAST_BUILT_SHA base to
            // absent,
            // never this build's outcome.
            writeLastBuiltSha(parameters.rootDir.orNull, parameters.vcs.orNull?.sha)

            // Counts only — a misconfigured build could put a secret in a tag/reason, so
            // keys and values never reach the log (plan 019).
            payload.caps?.let { caps ->
                logger.warn(
                    "[buildhound] payload capped to budget: {} tag(s), {} value(s), {} reason(s) dropped; " +
                        "{} task(s) dropped; {} addon extension(s) dropped",
                    caps.droppedTags,
                    caps.droppedValues,
                    caps.droppedExecutionReasons,
                    caps.droppedTasks,
                    caps.droppedExtensions,
                )
            }

            val payloadFile = writePayload(payload, parameters.outputDir.get())
            if (parameters.jobSummary.getOrElse(true)) {
                runCatching {
                    CiJobSummary.write(
                        payload = payload,
                        provider = ci?.provider,
                        env = System.getenv(),
                        dashboardBaseUrl =
                            parameters.dashboardUrl.orNull ?: parameters.serverUrl.orNull,
                        outputDir = payloadFile.parentFile,
                        warn = {
                            logger.info(
                                "[buildhound] job summary skipped (build unaffected): {}",
                                it,
                            )
                        },
                    )
                }
                    .onFailure {
                        logger.info(
                            "[buildhound] job summary failed (build unaffected): {}",
                            it.message,
                        )
                    }
            }
            if (parameters.htmlReportEnabled.getOrElse(true)) {
                // Wire-format JSON (not the pretty file) — the artifact doubles as an
                // offline payload copy (spec §3.8); render() escapes for the HTML context.
                // The payload is already scrubbed at assembly (§3.7, plan 007). The local artifact
                // may carry a fuller (still-scrubbed) failure stacktrace than the wire payload
                // (plan 044).
                val reportPayload =
                    reportPayload(
                        payload,
                        parameters.failure.orNull,
                        scrubRoots(parameters.rootDir.orNull),
                    )
                val html =
                    ReportAssets.render(
                        BuildHoundJson.payload.encodeToString(
                            BuildPayload.serializer(),
                            reportPayload,
                        )
                    )
                val htmlFile = File(payloadFile.parentFile, "buildhound-report.html")
                htmlFile.writeText(html)
                logger.lifecycle("[buildhound] report written: {}", htmlFile)
            }
            val byOutcome = tasks.groupingBy { it.outcome }.eachCount()
            val testCount = tests.sumOf { task ->
                task.classes.sumOf { it.passed + it.failed + it.skipped }
            }
            logger.lifecycle(
                "[buildhound] build {}: {} task(s) {}, {} test(s), mode={}, cc={}, hitRate={}",
                payload.outcome,
                tasks.size,
                byOutcome,
                testCount,
                mode,
                ccState,
                payload.derived?.cacheableHitRate?.let { "%.2f".format(java.util.Locale.ROOT, it) }
                    ?: "n/a",
            )
            logger.lifecycle(
                "[buildhound] payload written: {} (buildId={})",
                payloadFile,
                payload.buildId,
            )

            val decision =
                UploadGate.decide(
                    enabled = true, // enabled/disabled already short-circuited above
                    serverUrl = parameters.serverUrl.orNull,
                    mode = mode,
                    localBuildsEnabled = parameters.localBuildsEnabled.getOrElse(false),
                    requireOptInFile = parameters.requireOptInFile.getOrElse(true),
                    optInFileExists = optInMarkerExists(parameters.optInFile.orNull),
                )
            when (decision) {
                is UploadGate.Decision.Upload -> {
                    val json =
                        BuildHoundJson.payload.encodeToString(BuildPayload.serializer(), payload)
                    // uploadInBackground opts a LOCAL build out of blocking on the send (plan 027):
                    // spool directly, no inline attempt and no drain (a later CI/foreground build
                    // drains).
                    // CI/benchmark always upload inline — short-lived agents can't defer to a next
                    // build.
                    val deferLocal =
                        parameters.uploadInBackground.getOrElse(false) && mode == BuildMode.LOCAL
                    PayloadUploader(
                            baseUrl = decision.url,
                            token = parameters.serverToken.orNull,
                            spoolDir = File(parameters.outputDir.get(), "spool"),
                        )
                        .use { uploader ->
                            if (deferLocal) {
                                uploader.spoolDirectly(payload.buildId, json)
                                logger.lifecycle(
                                    "[buildhound] upload deferred (uploadInBackground): spooled for the next build"
                                )
                            } else {
                                // A lost build's upload just failed, and it is now in the spool: do not
                                // spend a second timeout on it.
                                if (serverReachable) uploader.drainSpool()
                                uploader.uploadOrSpool(payload.buildId, json)
                            }
                        }
                }
                is UploadGate.Decision.Skip ->
                    logger.info("[buildhound] upload skipped: {}", decision.reason)
            }
        }
            .onFailure { failure ->
                logger.warn(
                    "[buildhound] telemetry finalization failed (build unaffected): {}",
                    failure.message,
                )
                parameters.writeFailureMarker(failure)
            }
    }

    /**
     * Lost-build reconciliation (plan 033): delete this build's own start-marker (it reached
     * finalization, so it is not interrupted), then for every *other* stale marker in `started/`
     * synthesize an `INTERRUPTED` payload and route it through the same gate/uploader as a normal
     * build. Bounded + TTL-pruned via [MarkerReconciler] so a dead server can't grow the dir.
     * Wholly best-effort: the outer body and each marker are guarded, so nothing here can fail or
     * hang the build. A corrupt marker is deleted (it can never parse) rather than retried forever.
     *
     * @return false when an upload attempt found the server unreachable.
     */
    private fun reconcileStartMarkers(parameters: Parameters, ownBuildId: String): Boolean {
        // Each attempt on a server that does not answer costs a full timeout, so after the first
        // one the remaining markers wait for the next build.
        var reachable = true
        runCatching {
            val startedDir = File(parameters.outputDir.get(), "started")
            // Own marker first, unconditionally — even if the scan below finds nothing.
            runCatching { File(startedDir, "$ownBuildId.json").delete() }
            val files =
                startedDir.listFiles { file -> file.isFile && file.name.endsWith(".json") }
                    ?: return@runCatching
            val found = files.mapNotNull { file ->
                if (file.name == "$ownBuildId.json") return@mapNotNull null
                runCatching {
                    require(file.length() <= MAX_MARKER_FILE_BYTES) { "too large" }
                    val marker =
                        BuildHoundJson.payload.decodeFromString(
                            StartMarker.serializer(),
                            file.readText(),
                        )
                    // The id names the mirror and spool files, so it must be a plain file name.
                    require("${marker.buildId}.json" == file.name) { "id does not match" }
                    file to marker
                }
                    .getOrElse {
                        runCatching {
                            file.delete()
                        } // corrupt/partial marker → drop, never retry or throw
                        null
                    }
            }
            val byId = found.associate { (file, marker) -> marker.buildId to file }
            val plan =
                MarkerReconciler.plan(found.map { it.second }, nowMs = System.currentTimeMillis())
            for (buildId in plan.prune) runCatching { byId[buildId]?.delete() }
            for (marker in plan.reconcile) {
                if (!reachable) break
                runCatching {
                    // Delete only once the lost build is durably handled (plan 110). A skip for a
                    // *server-configuration* gap leaves the marker in place so a later build that
                    // does have a server can publish it; the TTL prune above bounds how long that
                    // can go on. A consent or standing-choice skip still deletes — see
                    // routeInterruptedBuild.
                    val handled =
                        routeInterruptedBuild(parameters, marker, onUnreachable = { reachable = false })
                    if (handled) byId[marker.buildId]?.delete()
                }
                    .onFailure {
                        // Genuine error (e.g. disk) → leave the marker for a later build (TTL
                        // bounds it);
                        // an upload failure already spooled+retries. Never stop the other markers.
                        logger.info(
                            "[buildhound] interrupted-build reconcile deferred for {}: {}",
                            marker.buildId,
                            it.message,
                        )
                    }
            }
            // Bound the local interrupted/ mirror the same way markers + the spool are bounded
            // (plan 033 reviews): drop copies older than the marker TTL, by mtime. Best-effort.
            val cutoff = System.currentTimeMillis() - MarkerReconciler.TTL_MS
            File(parameters.outputDir.get(), "interrupted")
                .listFiles { file ->
                    file.isFile && file.name.endsWith(".json") && file.lastModified() < cutoff
                }
                ?.forEach { file -> runCatching { file.delete() } }
        }
            .onFailure {
                logger.info(
                    "[buildhound] start-marker reconciliation skipped (build unaffected): {}",
                    it.message,
                )
            }
        return reachable
    }

    /** The lost build's payload: its local mirror if there is one, otherwise made from [marker] and written. */
    private fun interruptedPayload(parameters: Parameters, marker: StartMarker): BuildPayload {
        val roots = scrubRoots(parameters.rootDir.orNull)
        val localDir = File(parameters.outputDir.get(), "interrupted").apply { mkdirs() }
        val mirror = File(localDir, "${marker.buildId}.json")
        // A retained marker is re-visited by every later build, so do not pay assembly twice. The
        // mirror is written with `prettyJson`, which is `BuildHoundJson.payload` plus prettyPrint —
        // an encoding-only setting — so it decodes with the wire configuration and re-encodes to
        // the compact wire form. Missing mirror (its own mtime TTL pruned it while the marker
        // survived) falls back to synthesizing.
        return mirror
            .takeIf { it.isFile && it.length() <= MAX_MARKER_FILE_BYTES }
            ?.let {
                runCatching {
                    BuildHoundJson.payload.decodeFromString(
                        BuildPayload.serializer(),
                        it.readText(),
                    )
                }
                    .getOrNull()
            }
            ?.takeIf { it.isMirrorOf(marker) }
            ?.let { PayloadScrubber.scrub(it, roots) }
            ?: PayloadAssembler.assembleInterrupted(marker, roots)
                .also {
                    mirror.writeText(
                        prettyJson.encodeToString(BuildPayload.serializer(), it),
                    )
                }
    }

    /**
     * Persist a reconciled `INTERRUPTED` build locally (a distinct per-buildId file — never
     * clobbering the current build's `build-payload.json`) so a lost build is visible even with no
     * server, then upload/spool it through the same [UploadGate]/[PayloadUploader] as a normal
     * build of the dead build's own mode.
     *
     * @return whether the caller may delete the start marker. False when the payload was neither sent
     *   nor spooled, and when a server-configuration gap was the *sole* blocker
     *   ([UploadGate.Decision.Skip.retryWhenServerConfigured]) for a build whose own consent is on
     *   record ([StartMarker.localUploadAllowed]) — the
     *   machine could not publish and a later build may be able to, so the marker survives to drive
     *   that retry (plan 110). A consent or standing-choice skip returns true and the marker is
     *   dropped as before: re-offering those on a later build would publish something the user
     *   declined, and a `~/.buildhound/optin` created *after* the fact must not retroactively
     *   consent to a build recorded before it (spec §3.7).
     */
    private fun routeInterruptedBuild(
        parameters: Parameters,
        marker: StartMarker,
        onUnreachable: () -> Unit,
    ): Boolean {
        val payload = interruptedPayload(parameters, marker)
        // Consent is judged twice: as it was when the build ran and as it is now. Without the first, a
        // later opt-in would publish a build recorded before it.
        if (marker.mode == BuildMode.LOCAL && marker.localUploadAllowed == false) {
            logger.info(
                "[buildhound] interrupted build {} kept local: not allowed when it ran",
                marker.buildId,
            )
            return true
        }
        val decision =
            UploadGate.decide(
                enabled = true,
                serverUrl = parameters.serverUrl.orNull,
                mode = marker.mode,
                localBuildsEnabled = parameters.localBuildsEnabled.getOrElse(false),
                requireOptInFile = parameters.requireOptInFile.getOrElse(true),
                optInFileExists = optInMarkerExists(parameters.optInFile.orNull),
            )
        return when (decision) {
            is UploadGate.Decision.Upload -> {
                val json = BuildHoundJson.payload.encodeToString(BuildPayload.serializer(), payload)
                val result =
                    PayloadUploader(
                            baseUrl = decision.url,
                            token = parameters.serverToken.orNull,
                            spoolDir = File(parameters.outputDir.get(), "spool"),
                        )
                        .use { uploader -> uploader.uploadOrSpool(payload.buildId, json) }
                if (result == PayloadUploader.Result.SPOOLED || result == PayloadUploader.Result.LOST) {
                    onUnreachable()
                }
                // Sent, spooled or rejected for good: the marker's job is done, and the spool has its
                // own retry. A payload that could not be spooled exists only as this marker.
                result != PayloadUploader.Result.LOST
            }
            is UploadGate.Decision.Skip ->
                // A local marker without recorded consent comes from an older plugin version. It cannot
                // show that the build was allowed to publish, so it is not kept.
                if (
                    decision.retryWhenServerConfigured &&
                        (marker.mode != BuildMode.LOCAL || marker.localUploadAllowed == true)
                ) {
                    logger.info(
                        "[buildhound] interrupted build {} kept for a later build to publish: {}",
                        payload.buildId,
                        decision.reason,
                    )
                    false
                } else {
                    logger.info(
                        "[buildhound] interrupted build {} kept local: {}",
                        payload.buildId,
                        decision.reason,
                    )
                    true
                }
        }
    }

    /**
     * Spec §3.2: failures leave a marker so CI can surface "telemetry was lost" without the build
     * ever failing. Sibling of the output dir so it works when the output dir itself is the
     * problem; best effort, never throws.
     */
    private fun Parameters.writeFailureMarker(failure: Throwable) {
        runCatching {
            val marker = File(outputDir.get() + "-failure.marker")
            marker.parentFile?.mkdirs()
            marker.writeText("telemetry finalization failed: ${failure::class.java.name}\n")
        }
    }

    /**
     * The payload rendered into the local HTML artifact (plan 044): identical to the wire payload,
     * except the failure stacktrace is a fuller, still-scrubbed copy. The written/uploaded JSON
     * keeps the ~8 KiB cap the scrubber applied; the local, zero-network artifact can show more
     * frames for debugging. Scrub stays non-negotiable even locally — the raw trace is re-scrubbed
     * here so no absolute path or secret ever reaches the file. Returns [payload] unchanged when
     * there is no failure trace to expand.
     */
    private fun reportPayload(
        payload: BuildPayload,
        failure: CollectedFailure?,
        roots: List<String>,
    ): BuildPayload {
        val rawTrace = failure?.stackTrace ?: return payload
        val existing = payload.failure ?: return payload
        return payload.copy(
            failure = existing.copy(stackTrace = PayloadScrubber.scrubText(rawTrace, roots))
        )
    }

    /** Plain and canonical forms: reason text may carry either on symlinked checkouts. */
    private fun scrubRoots(rootDir: String?): List<String> {
        if (rootDir == null) return emptyList()
        val canonical = runCatching { File(rootDir).canonicalPath }.getOrNull()
        return listOfNotNull(rootDir, canonical).distinct()
    }

    /**
     * Reads the Android size tasks' JSON-line files (plan 031) under
     * `<root>/build/buildhound/artifacts`. Missing dir → empty. `readText` is intentionally
     * unguarded so a genuinely corrupt/locked file propagates to the finalizer's outer runCatching
     * (→ warn + marker); per-line parse errors are swallowed by [ArtifactRecordIo].
     */
    private fun readArtifacts(root: File): List<ArtifactSize> {
        val files =
            File(root, "build/buildhound/artifacts").listFiles { file ->
                file.name.endsWith(".jsonl")
            } ?: return emptyList()
        return ArtifactRecordIo.parseAll(files.sortedBy { it.name }.map { it.readText() })
    }

    /**
     * Reads (then clears) the `beforeProject`/`afterProject` sidecar under
     * `<root>/.gradle/buildhound/config-timings` (plan 052). Called unconditionally at the top of
     * [execute] — the drain must run even on a DSL-disabled or CC-hit build (052 review fix), so
     * the call site guards it with its own `runCatching` (a corrupt/locked directory degrades to no
     * block, never an aborted finalization or a failure marker for a disabled build); malformed
     * per-project files are skipped defensively inside [ProjectEvalRecordIo].
     */
    private fun readProjectEvaluations(root: File): List<ProjectEvaluation> =
        ProjectEvalRecordIo.readAndClear(File(root, ".gradle/buildhound/config-timings"))

    /**
     * Records this build's HEAD [sha] as the diff base for the next iterative build (plan 063), at
     * `<rootDir>/.gradle/buildhound/last-built-sha` — under `.gradle` (survives `clean`), the salt
     * / config-timings precedent. Fully guarded: a null [rootDir]/[sha] (git absent, detached HEAD)
     * or a write failure is swallowed — the base for the *next* build just degrades to absent,
     * never a failed build. The sha is already-shipped `vcs` data — no new PII surface.
     */
    private fun writeLastBuiltSha(rootDir: String?, sha: String?) {
        if (rootDir == null || sha == null) return
        runCatching {
            val file = File(rootDir, ".gradle/buildhound/last-built-sha")
            file.parentFile?.mkdirs()
            file.writeText(sha)
        }
            .onFailure {
                logger.info(
                    "[buildhound] last-built-sha write skipped (build unaffected): {}",
                    it.message,
                )
            }
    }

    private fun writePayload(payload: BuildPayload, outputDir: String): File {
        val dir = File(outputDir).apply { mkdirs() }
        val file = File(dir, "build-payload.json")
        file.writeText(prettyJson.encodeToString(BuildPayload.serializer(), payload))
        return file
    }

    private fun configurationCacheState(
        requested: Boolean,
        execution: DaemonState.Execution,
    ): ConfigurationCacheState =
        when {
            !requested -> ConfigurationCacheState.DISABLED
            execution.configuredThisBuild -> ConfigurationCacheState.MISS_STORED
            else -> ConfigurationCacheState.HIT
        }

    private companion object {
        val logger = Logging.getLogger(TelemetryFinalizerAction::class.java)

        /**
         * Wire format stays [BuildHoundJson.payload]; pretty printing is for the local file only.
         */
        val prettyJson = Json(from = BuildHoundJson.payload) { prettyPrint = true }
    }
}

/**
 * Outcomes for which a JVM archive task actually produced its output (plan 072) — the only-what-ran
 * gate. SKIPPED/NO_SOURCE/FAILED (and an absent join) leave the artifact unmeasured.
 */
private val PRODUCED_OUTPUT_OUTCOMES =
    setOf(TaskOutcome.EXECUTED, TaskOutcome.UP_TO_DATE, TaskOutcome.FROM_CACHE)

/**
 * Measures each config-time JVM archive [location] (plan 072, research F22): the size is read only
 * when the location's [JvmArtifactLocation.taskPath] resolved to a produced-output outcome
 * (EXECUTED/UP_TO_DATE/FROM_CACHE — never SKIPPED/NO_SOURCE/FAILED, nor an absent join) **and** the
 * archive file exists on disk. This is the load-bearing "measure-only-what-ran": Boot builds both
 * `jar` (plain classifier) and `bootJar` by default (Boot 2.5+), so a default Boot module yields
 * two rows out of this function; the gate also correctly handles a user-disabled `jar`, whose
 * declared path would otherwise report a stale/absent artifact. `File.length()` runs here at
 * execution time (no config-phase read → no CC fingerprint input); the absolute
 * [JvmArtifactLocation.archivePath] never enters the returned [JvmArtifactSize] (spec §3.7 — only
 * size + module + kind ship).
 */
internal fun readJvmArtifacts(
    locations: List<JvmArtifactLocation>,
    taskOutcomes: Map<String, TaskOutcome>,
): List<JvmArtifactSize> = locations.mapNotNull { location ->
    if (taskOutcomes[location.taskPath] !in PRODUCED_OUTPUT_OUTCOMES) return@mapNotNull null
    val file = File(location.archivePath)
    if (!file.exists()) return@mapNotNull null
    JvmArtifactSize(module = location.module, kind = location.kind, sizeBytes = file.length())
}

/** A marker or its mirror is far below this; anything larger is not ours, so never load it (plan 110). */
private const val MAX_MARKER_FILE_BYTES = 1024L * 1024

/** Execution-time check for the local opt-in file (spec §3.7); [overridePath] is a test seam. */
internal fun optInMarkerExists(overridePath: String?): Boolean =
    runCatching {
        val marker =
            overridePath?.let(::File) ?: File(System.getProperty("user.home"), ".buildhound/optin")
        marker.exists()
    }
        .getOrDefault(false)

/** Whether this payload is the interrupted build of [marker], and not a file of some other build. */
private fun BuildPayload.isMirrorOf(marker: StartMarker): Boolean =
    buildId == marker.buildId &&
        outcome == BuildOutcome.INTERRUPTED &&
        mode == marker.mode &&
        startedAt == marker.startedAtMs &&
        tasks.isEmpty()

/**
 * The CC entry-load proxy (plan 064, research F14): the milliseconds from the [anchorMs] service-
 * instantiation instant to the [earliestTaskStartMs] first task start — a labelled best-effort
 * proxy for entry-load + task-graph readiness on a CC hit, not a raw deserialize timer. Returns
 * null when either endpoint is absent (no anchor stamped, or the build ran no task) or the interval
 * is negative (honest-null, plan 005 — an out-of-order anchor is degraded, never emitted as a
 * nonsense value; a same-instant, zero-length interval is kept — it is a valid reading, not a
 * degraded one). Pure so it unit-tests without Gradle types.
 */
internal fun ccLoadMs(anchorMs: Long?, earliestTaskStartMs: Long?): Long? {
    if (anchorMs == null || earliestTaskStartMs == null) return null
    val delta = earliestTaskStartMs - anchorMs
    return delta.takeIf { it >= 0 }
}

/**
 * Joins the task path → static type/cacheable/nonCacheableReason dictionary (plan 016) onto the
 * collector's task snapshot (plan 056, closes plan 045): a total lookup — a task with no
 * [dictionary] entry (isolated projects, a capture failure) simply keeps its already-null fields,
 * never a partial join.
 */
internal fun joinTaskMetadata(
    tasks: List<TaskExecution>,
    dictionary: Map<String, TaskMetadata>,
): List<TaskExecution> = tasks.map { task ->
    val meta = dictionary[task.path] ?: return@map task
    task.copy(
        type = meta.type,
        cacheable = meta.cacheable,
        nonCacheableReason = meta.nonCacheableReason,
    )
}

/**
 * Reads the two `derived` inputs (`avoidedMs`, `dependencyEdges`) out of the internal-adapters
 * module's opaque `extensions["internalAdapters"]` block (plan 038), defensively — a
 * missing/malformed shape degrades to `(null, null)`, never a throw. Core stays internal-API-free:
 * this touches only JSON, and only two well-known optional keys of a reserved extension.
 */
internal fun internalAdaptersDerivedInputs(
    extensions: Map<String, JsonElement>
): Pair<Long?, Map<String, List<String>>?> {
    val block = extensions["internalAdapters"] ?: return null to null
    return runCatching {
        val obj = block.jsonObject
        val avoidedMs = obj["avoidedMs"]?.jsonPrimitive?.longOrNull
        val edges =
            obj["dependencyEdges"]?.jsonObject?.mapValues { (_, v) ->
                v.jsonArray.mapNotNull { it.jsonPrimitive.contentOrNull }
            }
        avoidedMs to edges
    }
        .getOrElse { null to null }
}
