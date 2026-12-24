package dev.buildhound.gradle

import dev.buildhound.commons.payload.ProcessRole
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * One probed JVM. [stats] uses `jstat` column names and units, whichever source produced it, so
 * [ProcessParsing]'s heap and GC math has a single input shape.
 */
internal data class ProbedJvm(
    val pid: Long,
    val role: ProcessRole,
    val stats: Map<String, Double>,
    /** VM creation time; with the pid it identifies a JVM across pid reuse. Null from the tools. */
    val startedAt: Long? = null,
)

/** Lists the current user's Gradle and Kotlin JVMs from their perf-data files (plan 118). */
internal class PerfDataJvms(
    private val directory: Path = defaultDirectory(),
    private val ownPid: Long = ProcessHandle.current().pid(),
    private val isAlive: (Long) -> Boolean = { ProcessHandle.of(it).map(ProcessHandle::isAlive).orElse(false) },
) {
    /**
     * Null when this JVM's own file is missing or unreadable: then the directory is not where HotSpot
     * writes on this machine (or perf data is off), and an empty answer would be wrong rather than empty.
     */
    fun list(): List<ProbedJvm>? = runCatching {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return null
        if (HsPerfData.read(directory.resolve(ownPid.toString())) == null) return null
        val pids = Files.list(directory).use { files ->
            files.map { it.fileName.toString().toLongOrNull() }.toList().filterNotNull()
        }
        // A killed JVM leaves its file behind, so liveness is checked separately.
        pids.sorted().filter(isAlive).mapNotNull { pid ->
            val counters = HsPerfData.read(directory.resolve(pid.toString()))
            val role = counters?.let { probedJvmRole(it.mainClass) }
            role?.let {
                ProbedJvm(pid, it, jstatColumns(counters.longs), counters.longs[HsPerfData.VM_BEGIN_TIME])
            }
        }
    }.getOrNull()

    companion object {
        private const val BYTES_PER_KB = 1024.0

        private fun defaultDirectory(): Path =
            Path.of(System.getProperty("java.io.tmpdir"), "hsperfdata_" + System.getProperty("user.name"))

        /** Sizes in KB and `GCT` in seconds, as `jstat -gc` and `-gccapacity` print them. */
        fun jstatColumns(counters: Map<String, Long>): Map<String, Double> = buildMap {
            HsPerfData.KB_COLUMNS.forEach { (column, counter) ->
                counters[counter]?.let { put(column, it / BYTES_PER_KB) }
            }
            val gcTicks = HsPerfData.GC_TIMES.mapNotNull(counters::get)
            val frequency = counters[HsPerfData.HRT_FREQUENCY]?.takeIf { it > 0 }
            if (gcTicks.isNotEmpty() && frequency != null) put("GCT", gcTicks.sum() / frequency.toDouble())
        }
    }
}
