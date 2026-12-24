package dev.buildhound.gradle

/**
 * The JDK-tool/`ps` probes the collector drives (plan 029). An interface so [ProcessProbeCollector]
 * can be unit-tested against a fake that records invocations, without spawning real processes.
 *
 * Every method except [psSnapshots] starts a JVM. Since plan 118 the collector normally reads perf data
 * instead ([PerfDataJvms]) and uses [jinfoFlags] once per JVM; [jpsListing], [jstatGc] and
 * [jstatCapacity] remain as the fallback when perf data is unavailable.
 */
internal interface ProcessTools {
    fun jpsListing(): BoundedExec.Result
    fun jstatGc(pid: Long): BoundedExec.Result
    fun jstatCapacity(pid: Long): BoundedExec.Result
    fun jinfoFlags(pid: Long): BoundedExec.Result
    fun psSnapshots(pids: List<Long>): BoundedExec.Result
}

/**
 * Bounded-exec wrappers over the JDK tools + `ps` for the process probe (plan 029). Each call is one
 * timeout-bounded [BoundedExec] run, so a hung `jstat`/`jinfo` cannot stall the build. Returns the
 * raw [BoundedExec.Result] so the collector can tell a timeout (stop probing further PIDs) from a
 * non-zero exit (skip one field) from success (parse via [ProcessParsing]).
 *
 * Executable names are injectable so the unit `test` source set can point them at fake POSIX scripts
 * (the [GitExec] fake-binary pattern); production uses the tools on PATH.
 */
internal class ProcessMetrics(
    private val timeoutMillis: Long,
    private val jps: String = "jps",
    private val jstat: String = "jstat",
    private val jinfo: String = "jinfo",
    private val ps: String = "ps",
) : ProcessTools {
    override fun jpsListing(): BoundedExec.Result = run(jps, listOf("-l"))

    override fun jstatGc(pid: Long): BoundedExec.Result = run(jstat, listOf("-gc", pid.toString()))

    override fun jstatCapacity(pid: Long): BoundedExec.Result = run(jstat, listOf("-gccapacity", pid.toString()))

    override fun jinfoFlags(pid: Long): BoundedExec.Result = run(jinfo, listOf("-flags", pid.toString()))

    /**
     * One `ps` for all processes and all three numbers (plans 104/118). `pid`, `rss`, `etime` and `time` are POSIX
     * standard format keywords, so the merged format string is as portable as the two it replaced;
     * a platform that rejects it loses three best-effort-nullable fields instead of two, and Windows
     * (no `ps`) reported null before and after.
     *
     * Each keyword carries an empty `=` header override, and POSIX suppresses the header line only
     * when **every** header is null — hence the `=` on all four. [ProcessParsing.parsePsSnapshots]
     * still tolerates a stray header line rather than trusting that.
     */
    override fun psSnapshots(pids: List<Long>): BoundedExec.Result =
        run(ps, listOf("-o", "pid=,rss=,etime=,time=", "-p", pids.joinToString(",")))

    private fun run(executable: String, args: List<String>): BoundedExec.Result =
        BoundedExec.run(listOf(executable) + args, timeoutMillis)
}
