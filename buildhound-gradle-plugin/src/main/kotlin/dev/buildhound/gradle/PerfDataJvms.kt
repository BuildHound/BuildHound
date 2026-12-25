package dev.buildhound.gradle

import dev.buildhound.commons.payload.ProcessRole
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission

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
    private val user: String = System.getProperty("user.name"),
    private val processStartMillis: (Long) -> Long? = ::startOfLiveProcess,
) {
    /**
     * Null when this JVM's own file is missing or unreadable: then the directory is not where HotSpot
     * writes on this machine (or perf data is off), and an empty answer would be wrong rather than empty.
     * Also null when another user could have put files there. Any other JVM's unreadable file only leaves
     * that JVM out.
     */
    fun list(): List<ProbedJvm>? = runCatching {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || !onlyWritableByUser()) return null
        if (HsPerfData.read(directory.resolve(ownPid.toString())) == null) return null
        val pids = Files.list(directory).use { files ->
            // HotSpot's own names only: "007" would be a second row for pid 7.
            files.map { file -> file.fileName.toString().let { name -> name.toLongOrNull()?.takeIf { "$it" == name } } }
                .toList().filterNotNull()
        }
        pids.sorted().mapNotNull(::probed)
    }.getOrNull()

    /**
     * A killed JVM leaves its file behind and its pid can be reused. The file belongs to the live
     * process only if that process is no younger than the VM the file describes.
     */
    private fun probed(pid: Long): ProbedJvm? {
        val processStart = processStartMillis(pid) ?: return null
        val counters = HsPerfData.read(directory.resolve(pid.toString())) ?: return null
        val role = counters.role ?: return null
        val vmStart = counters.longs[HsPerfData.VM_BEGIN_TIME] ?: return null
        if (pid != ownPid && processStart > vmStart + CLOCK_TOLERANCE_MS) return null
        return ProbedJvm(pid, role, jstatColumns(counters.longs), vmStart)
    }

    /**
     * The checks HotSpot makes before it uses the directory: in a shared `/tmp` another user can create
     * it first. Without POSIX attributes (Windows) the temp directory is already per user.
     */
    private fun onlyWritableByUser(): Boolean {
        val view = Files.getFileAttributeView(
            directory, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS,
        ) ?: return true
        val attributes = view.readAttributes()
        return attributes.owner().name == user &&
            attributes.permissions().none {
                it == PosixFilePermission.GROUP_WRITE || it == PosixFilePermission.OTHERS_WRITE
            }
    }

    companion object {
        private const val BYTES_PER_KB = 1024.0

        /**
         * The OS derives a process's start from boot time, which moves when the clock is adjusted. A pid reused
         * within this window is not noticed.
         */
        private const val CLOCK_TOLERANCE_MS = 60_000L

        /** On Linux HotSpot always uses `/tmp`, whatever `java.io.tmpdir` says. */
        fun defaultDirectory(
            os: String = System.getProperty("os.name"),
            tmpDir: String = System.getProperty("java.io.tmpdir"),
        ): Path = Path.of(if (os == "Linux") "/tmp" else tmpDir, "hsperfdata_" + System.getProperty("user.name"))

        /** Null when the process is gone or its start is unknown. */
        private fun startOfLiveProcess(pid: Long): Long? =
            ProcessHandle.of(pid).filter(ProcessHandle::isAlive)
                .flatMap { it.info().startInstant() }.map { it.toEpochMilli() }.orElse(null)

        /** Sizes in KB and `GCT` in seconds, as `jstat -gc` and `-gccapacity` print them. */
        fun jstatColumns(counters: Map<String, Long>): Map<String, Double> = buildMap {
            HsPerfData.KB_COLUMNS.forEach { (column, counter) ->
                counters[counter]?.let { put(column, it / BYTES_PER_KB) }
            }
            // A collector that never collects (Epsilon) has no time counters; `jstat` prints 0 for it.
            val gcTicks = HsPerfData.GC_TIMES.sumOf { counters[it] ?: 0L }
            val frequency = counters[HsPerfData.HRT_FREQUENCY]?.takeIf { it > 0 }
            if (frequency != null) put("GCT", gcTicks / frequency.toDouble())
        }
    }
}
