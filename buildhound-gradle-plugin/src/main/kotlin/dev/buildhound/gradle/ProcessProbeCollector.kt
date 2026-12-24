package dev.buildhound.gradle

/**
 * Gradle-free process-probe collection (plan 029): find the Gradle and Kotlin JVMs, read their
 * statistics and flags, and normalize via [ProcessParsing]. Kept off the Gradle classpath (log sinks
 * injected) so the timeout short-circuit and per-field degradation are unit-testable against a fake
 * `ProcessTools`.
 *
 * JVMs and heap/GC statistics come from [PerfDataJvms] without a subprocess (plan 118), or from
 * `jps`/`jstat` when that is unavailable. In a warm daemon the usual cost is a single `ps`.
 *
 * Timeout contract: a hung tool will hang again, so the FIRST timeout latches and **skips** every
 * later exec — within the same PID and for all further PIDs — bounding the whole collection at one
 * timeout budget, not one per exec. (The exec is behind a lambda so a timed-out probe is never even
 * invoked, not merely discarded after running.) In the fallback it also ends the walk, so later JVMs
 * are dropped; with perf data every JVM keeps the statistics already read.
 */
internal class ProcessProbeCollector(
    private val tools: ProcessTools,
    private val perfData: () -> List<ProbedJvm>?,
    private val flagCache: JvmFlagCache,
    private val ownPid: Long = ProcessHandle.current().pid(),
    private val ownFlags: () -> JvmFlags? = ::ownJvmFlags,
) {

    fun collect(
        onTimeout: (tool: String) -> Unit = {},
        onFailure: (exceptionClass: String) -> Unit = {},
    ): List<CollectedProcess> {
        val probe = Probe(onTimeout, onFailure)
        val jvms = perfData()?.also(flagCache::retain) ?: jvmsFromTools(probe)
        if (jvms.isEmpty()) return emptyList()
        // `ps` first: it covers every JVM, while a `jinfo` can hang on one unresponsive peer.
        val ps = probe.stdout("ps") { tools.psSnapshots(jvms.map(ProbedJvm::pid)) }
            ?.let(ProcessParsing::parsePsSnapshots)
            .orEmpty()
        val flags = jvms.associate { it.pid to flagsOf(it, probe) }
        return jvms.map { jvm -> collected(jvm, flags[jvm.pid], ps[jvm.pid]) }
    }

    /** This JVM's flags need no subprocess; another JVM's are read once and cached. */
    private fun flagsOf(jvm: ProbedJvm, probe: Probe): JvmFlags? {
        if (jvm.pid == ownPid) ownFlags()?.let { return it }
        return flagCache.get(jvm) { probe.stdout("jinfo") { tools.jinfoFlags(jvm.pid) }?.let(JvmFlags::parse) }
    }

    /** No `jps` (JRE-only agent) or a `jps` timeout means nothing observable: an empty list, no error. */
    private fun jvmsFromTools(probe: Probe): List<ProbedJvm> {
        val listing = probe.stdout("jps") { tools.jpsListing() } ?: return emptyList()
        val jvms = ArrayList<ProbedJvm>()
        for ((pid, role) in ProcessParsing.parseJpsLines(listing)) {
            val gc = probe.stdout("jstat") { tools.jstatGc(pid) }?.let(ProcessParsing::parseJstat).orEmpty()
            val capacity = probe.stdout("jstat") { tools.jstatCapacity(pid) }?.let(ProcessParsing::parseJstat).orEmpty()
            jvms.add(ProbedJvm(pid, role, gc + capacity))
            if (probe.timedOut) break
        }
        return jvms
    }

    private fun collected(jvm: ProbedJvm, flags: JvmFlags?, ps: ProcessParsing.PsSnapshot?) = CollectedProcess(
        role = jvm.role,
        // Carried since plan 065 (within-host correlation key).
        pid = jvm.pid,
        heapUsedMb = ProcessParsing.heapUsedMb(jvm.stats),
        heapCommittedMb = ProcessParsing.heapCommittedMb(jvm.stats),
        heapMaxMb = ProcessParsing.heapMaxMb(jvm.stats),
        configuredXmxMb = flags?.configuredXmxMb,
        gcTimeMs = ProcessParsing.gcTimeMs(jvm.stats),
        rssMb = ps?.rss?.let(ProcessParsing::rssMb),
        uptimeS = ps?.etime?.let(ProcessParsing::uptimeSeconds),
        cpuTimeMs = ps?.cpuTime?.let(ProcessParsing::cpuTimeMs),
        gcCollector = flags?.gcCollector,
        compactObjectHeaders = flags?.compactObjectHeaders,
    )

    /**
     * Runs an exec only while no earlier exec has timed out; interprets the result. Success → stdout,
     * non-zero/failure → null (drop one field), timeout → null plus a latch that short-circuits every
     * later probe. Tool labels are static — process output (which can embed paths/args) is never logged.
     */
    private class Probe(
        private val onTimeout: (tool: String) -> Unit,
        private val onFailure: (exceptionClass: String) -> Unit,
    ) {
        var timedOut = false
            private set

        fun stdout(tool: String, exec: () -> BoundedExec.Result): String? {
            if (timedOut) return null
            return interpret(tool, exec())
        }

        private fun interpret(tool: String, result: BoundedExec.Result): String? = when (result) {
            is BoundedExec.Result.Success -> result.stdout
            is BoundedExec.Result.NonZeroExit -> null
            is BoundedExec.Result.TimedOut -> {
                timedOut = true
                onTimeout(tool)
                null
            }
            is BoundedExec.Result.Failed -> {
                onFailure(result.exceptionClass)
                null
            }
        }
    }
}
