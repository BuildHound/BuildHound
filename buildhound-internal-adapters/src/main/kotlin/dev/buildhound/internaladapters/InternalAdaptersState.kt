package dev.buildhound.internaladapters

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Daemon-static bridge (plan 038) between the execution-time [BuildOperationAdapter] and the
 * ServiceLoader-discovered [InternalAdaptersCollector] (which core instantiates fresh, with no way to
 * reach a build service). Same classloader (both on the settings classpath), written and read only at
 * **execution time** — no config-phase capture, so it is CC-safe (the `DaemonState` precedent).
 *
 * The `BuildOperationListenerManager` is daemon-scoped: a registered listener persists across builds
 * in a warm daemon (this is why capture survives a CC hit — spike result), and it also sees builds of
 * other projects, including ones that never applied this plugin. Registration therefore happens **once
 * per daemon** ([claimRegistration]), and rows are kept only **inside one build** (plan 075): capture
 * opens at Gradle's root "Run build" operation ([buildStarted]) and closes when core's Flow finalizer
 * settles the build ([settleBuild]), or at the end of the root operation if it never did ([buildFinished]).
 * While closed, [capturing] is null and the listeners drop what they see.
 *
 * The Gradle version and per-file opt-in are daemon-static and persist into a CC hit. The project root
 * travels with the settled rows (plan 119): one daemon serves several projects.
 * The dependency edges belong to one build, so a CC hit has none.
 */
@Suppress("TooManyFunctions") // Cohesive daemon-state facade; splitting it would fragment invariants.
object InternalAdaptersState {
    private val registered = AtomicBoolean(false)
    private val logListenerRegistered = AtomicBoolean(false)

    /** The running build's capture; null between builds. */
    private val current = AtomicReference<Accumulator?>(null)

    /** The settled build's consented rows, waiting for the collector. */
    private val settled = AtomicReference<Accumulator?>(null)
    private val settledThisBuild = AtomicBoolean(false)
    private val perFileHashes = AtomicBoolean(false)
    private val collectCacheOrigins = AtomicBoolean(false)
    private val collectDeprecations = AtomicBoolean(false)
    private val collectLogWarnings = AtomicBoolean(false)
    private val gradleVersion = AtomicReference("unknown")

    /** True exactly once per daemon — the caller then registers the build-operation listener. */
    fun claimRegistration(): Boolean = registered.compareAndSet(false, true)

    /** Undo a claim whose `addListener` failed, so a later build in the daemon can retry (review finding). */
    fun releaseRegistration() = registered.set(false)

    /** True exactly once per daemon — the caller then registers the WARN-level logging listener (plan 044). */
    fun claimLogListenerRegistration(): Boolean = logListenerRegistered.compareAndSet(false, true)

    fun releaseLogListenerRegistration() = logListenerRegistered.set(false)

    /**
     * Cache-origin/key + critical-path capture toggle (plan 038/051), set via [configure] at config
     * time. Gates the [BuildOperationAdapter] cache data paths, so enabling *only* a warning catcher
     * never accumulates cache telemetry.
     */
    fun collectCacheOrigins(): Boolean = collectCacheOrigins.get()

    /** Warning-catcher toggles (plan 044), set via [configure] at config time — see its KDoc for why. */
    fun collectDeprecations(): Boolean = collectDeprecations.get()

    fun collectLogWarnings(): Boolean = collectLogWarnings.get()

    /**
     * Config-time facts. `perFile`/`gradle` are stable per daemon, so they persist
     * across CC hits (they don't change). The **dependency edges are build-specific**, so they are
     * written into the *current build's accumulator*, not a daemon-static field: on a CC hit the
     * `whenReady` walk does not run, so the accumulator's edges stay empty and `criticalPathMs`
     * degrades to null — never a stale graph from a different task invocation (review finding).
     */
    fun configure(
        perFile: Boolean,
        gradle: String,
        edges: Map<String, List<String>>,
        collectCacheOrigins: Boolean = false,
        collectDeprecations: Boolean = false,
        collectLogWarnings: Boolean = false,
    ) {
        perFileHashes.set(perFile)
        // Toggles are read here (config time) not at apply(): the `buildhound { internalAdapters {} }`
        // DSL block runs after apply() returns, so the user's value isn't set at apply. Daemon-static,
        // so they persist into a CC-hit build, which corrects them in [settleBuild] (plan 075).
        this.collectCacheOrigins.set(collectCacheOrigins)
        this.collectDeprecations.set(collectDeprecations)
        this.collectLogWarnings.set(collectLogWarnings)
        gradleVersion.set(gradle)
        // Already open when the listener saw this build start. The build that registers the listener
        // is past that point, so it opens here.
        current.updateAndGet { it ?: Accumulator() }?.edges = edges
    }

    /** The root build operation started: drop whatever is left of an earlier build and start clean. */
    fun buildStarted() {
        settledThisBuild.set(false)
        current.set(Accumulator())
    }

    /**
     * The root build operation finished. Without a [settleBuild] this build's finalizer did not run:
     * it does not apply the plugin, uses another classloader's copy of it, or failed early. Nothing
     * vouches for the toggles then, so capture turns off until a build enables it again.
     */
    fun buildFinished() {
        current.set(null)
        settled.set(null) // still here only if the finalizer failed before the collector ran
        if (!settledThisBuild.get()) {
            collectCacheOrigins.set(false)
            collectDeprecations.set(false)
            collectLogWarnings.set(false)
        }
    }

    /**
     * Applies the finishing build's own toggles at build end (plan 075). The Flow finalizer calls this
     * on every build, before its `enabled`/`mode` short-circuits, with toggles replayed from the
     * configuration-cache entry. On a CC hit [configure] did not run, so what was captured up to now
     * followed the *previous* build's toggles.
     *
     * Closes capture and hands the collector a new accumulator holding only the streams this build
     * enabled. A listener callback still in flight can finish updating a task row this build already
     * has; it cannot add a row, reach a stream this build did not enable, or reach the next build.
     */
    fun settleBuild(
        projectRoot: String?,
        collectCacheOrigins: Boolean,
        collectDeprecations: Boolean,
        collectLogWarnings: Boolean,
    ) {
        this.collectCacheOrigins.set(collectCacheOrigins)
        this.collectDeprecations.set(collectDeprecations)
        this.collectLogWarnings.set(collectLogWarnings)
        settledThisBuild.set(true)
        val captured = current.getAndSet(null)
        val anyEnabled = collectCacheOrigins || collectDeprecations || collectLogWarnings
        // With everything off there is nothing to hand over, and on a daemon that never registered the
        // listener no [buildFinished] would clear it.
        settled.set(
            captured?.takeIf { anyEnabled }?.consented(
                projectRoot = projectRoot,
                cacheOrigins = collectCacheOrigins,
                deprecations = collectDeprecations,
                logWarnings = collectLogWarnings,
            )
        )
    }

    fun perFileHashes(): Boolean = perFileHashes.get()

    fun gradleVersion(): String = gradleVersion.get()

    /**
     * The accumulator of the running build, or null between builds. Listeners must read this **before**
     * checking a toggle: a callback that outlives its build then holds that build's discarded
     * accumulator instead of the next one's.
     */
    fun capturing(): Accumulator? = current.get()

    /** The settled build's rows, once; null when nothing was captured or [settleBuild] did not run. */
    fun takeSettled(): Accumulator? = settled.getAndSet(null)

    /** Test-only: full reset of the daemon-static state. */
    fun resetForTest() {
        registered.set(false)
        logListenerRegistered.set(false)
        current.set(null)
        settled.set(null)
        settledThisBuild.set(false)
        perFileHashes.set(false)
        collectCacheOrigins.set(false)
        collectDeprecations.set(false)
        collectLogWarnings.set(false)
        gradleVersion.set("unknown")
    }
}

private const val MAX_PARENT_HOPS = 256

/**
 * One build's capture, populated concurrently from the build-operation listener (build ops run in
 * parallel). `parentOf`/`taskPathOf` correlate a cache/snapshot op back to its enclosing task; the
 * per-task partials are merged as the ops arrive in any order.
 */
class Accumulator {
    val parentOf: ConcurrentHashMap<Long, Long> = ConcurrentHashMap()
    val taskPathOf: ConcurrentHashMap<Long, String> = ConcurrentHashMap()
    val byPath: ConcurrentHashMap<String, TaskAccum> = ConcurrentHashMap()

    /** This build's dependency graph (set by the config-time `whenReady` walk); empty on a CC hit. */
    @Volatile var edges: Map<String, List<String>> = emptyMap()

    /** Set when the build settles: its root scrubs the free text and locates the salt (plan 119). */
    @Volatile var projectRoot: String? = null

    /**
     * Captured warnings (plan 044), each a **deduped set** — the same deprecation fires once per call
     * site, and a repeated `logger.warn` is one signal, so uniqueness collapses the flood and bounds
     * memory on its own. Separate namespaces so a deprecation surfacing in both streams stays visible.
     * Both are populated only when the matching toggle is on. Scrubbed downstream by the collector.
     */
    val deprecations: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val logWarnings: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Distinct warnings seen past the cap (plan 019 "truncate + count"), counted per stream so that
     * discarding one stream discards its drops too (plan 075).
     */
    val droppedDeprecations: AtomicInteger = AtomicInteger(0)
    val droppedLogWarnings: AtomicInteger = AtomicInteger(0)

    fun addDeprecation(message: String) = addBounded(deprecations, droppedDeprecations, message)

    fun addLogWarning(message: String) = addBounded(logWarnings, droppedLogWarnings, message)

    /**
     * A new accumulator with only the streams whose flag is true; the per-task rows themselves are
     * shared. See [InternalAdaptersState.settleBuild]. The op-correlation maps are left out because
     * only the listener needs them.
     */
    fun consented(
        projectRoot: String?,
        cacheOrigins: Boolean,
        deprecations: Boolean,
        logWarnings: Boolean,
    ): Accumulator {
        val source = this
        return Accumulator().apply {
            this.projectRoot = projectRoot
            if (cacheOrigins) {
                byPath.putAll(source.byPath)
                edges = source.edges
            }
            if (deprecations) {
                this.deprecations.addAll(source.deprecations)
                droppedDeprecations.set(source.droppedDeprecations.get())
            }
            if (logWarnings) {
                this.logWarnings.addAll(source.logWarnings)
                droppedLogWarnings.set(source.droppedLogWarnings.get())
            }
        }
    }

    // A **soft** cap: contains/size/add are not one atomic step, so concurrent build-op threads may
    // overshoot MAX_WARNINGS by a few or double-count a drop near the boundary. Deliberate — the set is
    // idempotent, the overshoot is small and bounded, and a warning count is diagnostic, not a hard
    // invariant; a lock on every WARN event would cost more than it is worth.
    private fun addBounded(target: MutableSet<String>, dropped: AtomicInteger, message: String) {
        if (target.contains(message)) return // dedup: a repeat is not a new distinct warning
        if (target.size >= Caps.MAX_WARNINGS) { dropped.incrementAndGet(); return }
        target.add(message)
    }

    fun forPath(path: String): TaskAccum = byPath.computeIfAbsent(path) { TaskAccum() }

    /** Walk the op-parent chain from [opId] to the nearest enclosing task path, or null. */
    fun taskPathFor(opId: Long?): String? {
        var current = opId
        var hops = 0
        while (current != null && hops < MAX_PARENT_HOPS) {
            taskPathOf[current]?.let { return it }
            current = parentOf[current]
            hops++
        }
        return null
    }
}

/** Per-task partial capture; volatile fields since ops for one task can land on different threads. */
class TaskAccum {
    @Volatile var cacheKeyRaw: ByteArray? = null
    @Volatile var localLoadHit: Boolean = false
    @Volatile var remoteLoadHit: Boolean = false
    @Volatile var stored: Boolean = false
    @Volatile var executed: Boolean = false
    @Volatile var originBuildInvocationId: String? = null
    @Volatile var originCacheKeyRaw: ByteArray? = null
    @Volatile var originExecutionTimeMs: Long? = null
    @Volatile var cachingDisabledReason: String? = null
    @Volatile var cachingDisabledCategory: String? = null

    /** Whether the payload will carry a salted hash for this task. */
    fun hasHashable(): Boolean =
        cacheKeyRaw != null || originCacheKeyRaw != null || originBuildInvocationId != null

    /**
     * Cache-transfer accumulation (plan 067): bytes moved + load/store op wall time, summed across this
     * task's `BuildCache{Local,Remote}{Load,Store}` ops. A task has at most one load and one store, run
     * sequentially, so the plain `+=` accumulation carries no meaningful cross-op race (same soft-cap
     * rationale as the warning set); a null stays null (the getter was unavailable / no bytes moved).
     */
    @Volatile var transferBytes: Long? = null
    @Volatile var loadMs: Long? = null
    @Volatile var storeMs: Long? = null

    /**
     * Accumulate a nullable Long into a running total, treating null-plus-value as value (never
     * fabricating 0). A negative reading is dropped rather than corrupting the total: Gradle's own
     * cache-load-result implementations return a sentinel, not a thrown exception, when a load misses
     * (`-1` on a local miss, `0` on a remote miss — verified via javap against Gradle 8.14.5/9.4.0/
     * 9.4.1/9.6.1), so a plain unconditional `+=` would silently subtract from the total on every miss.
     */
    fun addTransferBytes(bytes: Long?) {
        if (bytes != null && bytes >= 0) transferBytes = (transferBytes ?: 0L) + bytes
    }

    fun addLoadMs(ms: Long?) { if (ms != null) loadMs = (loadMs ?: 0L) + ms }

    fun addStoreMs(ms: Long?) { if (ms != null) storeMs = (storeMs ?: 0L) + ms }
}
