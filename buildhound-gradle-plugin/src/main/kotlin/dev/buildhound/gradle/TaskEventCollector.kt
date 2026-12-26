package dev.buildhound.gradle

import dev.buildhound.commons.payload.BuildHoundJson
import dev.buildhound.commons.payload.BuildMode
import dev.buildhound.commons.payload.StartMarker
import dev.buildhound.commons.payload.TaskExecution
import dev.buildhound.commons.payload.TaskOutcome
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Property
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationCompletionListener
import org.gradle.tooling.events.task.TaskExecutionResult
import org.gradle.tooling.events.task.TaskFailureResult
import org.gradle.tooling.events.task.TaskFinishEvent
import org.gradle.tooling.events.task.TaskSkippedResult
import org.gradle.tooling.events.task.TaskSuccessResult

/**
 * The CC-safe fields a [StartMarker] needs that the collector cannot observe itself (plan 033),
 * resolved at configuration time and carried into the service. Deliberately excludes ci/vcs: a
 * build-service parameter bakes into the config-cache entry and replays stale on a hit, so a value
 * source here would be unreliable on the CC-enabled CI builds that matter (see [StartMarker]).
 * [mode] is resolved with no CI context. `null` context (from a disabled build) means "write no
 * marker".
 *
 * [localBuildsEnabled], [requireOptInFile] and [optInFile] let the collector record the build's consent
 * in the marker; whether the opt-in file exists is checked when the marker is written (plan 110).
 */
data class MarkerContext(
    val startedDir: String,
    val projectKey: String?,
    val requestedTasks: List<String>,
    val mode: BuildMode,
    val localBuildsEnabled: Boolean,
    val requireOptInFile: Boolean,
    val optInFile: String?,
) : java.io.Serializable {
    private companion object {
        private const val serialVersionUID: Long = 1L
    }
}

/**
 * Build service receiving [TaskFinishEvent]s for every task in the build (spec §3.2).
 * Registered from settings via `BuildEventsListenerRegistry.onTaskCompletion`, which is
 * configuration-cache safe and replays on cache hits.
 *
 * Config-time data the finalizer alone reads must not travel on this service's params: in a composite
 * build, included-build task-finish events instantiate the service and freeze its params *before* the
 * root's `whenReady` fills the mailboxes (plan 044). The task type/cacheable dictionary (plan 056) and
 * the test-result locations (plan 024) therefore ride [TelemetryFinalizerAction.Parameters], which
 * resolve after configuration. [Params.markerContext] stays here because [onFinish] itself needs it.
 */
abstract class TaskEventCollector : BuildService<TaskEventCollector.Params>, OperationCompletionListener {

    interface Params : BuildServiceParameters {
        /** Start-marker context (plan 033); absent → no marker (build disabled). Optional. */
        val markerContext: Property<MarkerContext>
    }

    init {
        // CC entry-load proxy anchor (plan 064): the build service is instantiated once per build at
        // the start of the execution phase — the first plugin-controlled instant on a CC hit, right
        // after the CC entry is deserialized (configuration is skipped, so nothing plugin-side runs
        // earlier). The finalizer measures ccLoadMs from here to the earliest task start. Guarded so a
        // stamping failure can never fail service construction (never-fail, architecture §2 rule 3).
        runCatching { DaemonState.executionStarted() }
    }

    private val tasks = ConcurrentLinkedQueue<TaskExecution>()

    /**
     * The build id, minted once per build and shared with the finalizer (plan 033): the collector's
     * start-marker and the eventual finalized payload must carry the same id so the finalizer can
     * delete its own marker. The finalizer reads this via its `@ServiceReference` to this same
     * service instance. `by lazy` is `SYNCHRONIZED`, so a race between the first task event and the
     * finalizer still mints exactly one id.
     */
    val buildId: String by lazy { UUID.randomUUID().toString() }

    private val markerWritten = AtomicBoolean(false)

    override fun onFinish(event: FinishEvent) {
        if (event !is TaskFinishEvent) return
        val result = event.result
        // Start-marker (plan 033): write once, on the first observed task, so a build that never
        // finalizes (OOM kill, agent eviction) leaves a trace the next build reconciles into an
        // INTERRUPTED payload. Best-effort, execution-time IO only (arch §2 rule 9) — a failure is
        // logged at info and never propagates.
        if (markerWritten.compareAndSet(false, true)) {
            runCatching { writeStartMarker(result.startTime) }
                .onFailure { logger.info("[buildhound] start-marker not written (build unaffected): {}", it.message) }
        }
        val path = event.descriptor.taskPath
        // type/cacheable/nonCacheableReason are left null here (plan 056): the dictionary join
        // moved to the finalizer, the mechanism's sole reader, via a Flow-action parameter — see
        // TelemetryFinalizerAction.execute. This hot path no longer does the per-event lookup.
        tasks += TaskExecution(
            path = path,
            module = path.substringBeforeLast(':').ifEmpty { ":" },
            startMs = result.startTime,
            durationMs = result.endTime - result.startTime,
            outcome = result.toOutcome(),
            incremental = (result as? TaskExecutionResult)?.isIncremental ?: false,
            executionReasons = (result as? TaskExecutionResult)?.executionReasons.orEmpty(),
        )
    }

    /** Serialize the [StartMarker] to `<startedDir>/<buildId>.json`; caller guards against throwing. */
    private fun writeStartMarker(startedAtMs: Long) {
        val context = parameters.markerContext.orNull ?: return // disabled/unresolved → no marker
        val marker = StartMarker(
            buildId = buildId,
            startedAtMs = startedAtMs,
            mode = context.mode,
            projectKey = context.projectKey,
            requestedTasks = context.requestedTasks,
            localUploadAllowed =
                context.localBuildsEnabled && (!context.requireOptInFile || optInMarkerExists(context.optInFile)),
        )
        val dir = File(context.startedDir).apply { mkdirs() }
        File(dir, "$buildId.json").writeText(BuildHoundJson.payload.encodeToString(StartMarker.serializer(), marker))
    }

    fun snapshot(): List<TaskExecution> = tasks.toList()

    private fun org.gradle.tooling.events.OperationResult.toOutcome(): TaskOutcome = when (this) {
        is TaskSuccessResult -> when {
            isFromCache -> TaskOutcome.FROM_CACHE
            isUpToDate -> TaskOutcome.UP_TO_DATE
            else -> TaskOutcome.EXECUTED
        }
        is TaskFailureResult -> TaskOutcome.FAILED
        is TaskSkippedResult -> TaskOutcome.SKIPPED
        else -> TaskOutcome.EXECUTED
    }

    companion object {
        const val SERVICE_NAME: String = "buildhoundTaskEventCollector"
        private val logger = Logging.getLogger(TaskEventCollector::class.java)
    }
}
