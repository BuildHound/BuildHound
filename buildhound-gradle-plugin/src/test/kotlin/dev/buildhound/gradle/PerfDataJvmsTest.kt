package dev.buildhound.gradle

import dev.buildhound.commons.payload.ProcessRole
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

class PerfDataJvmsTest {

    @field:TempDir
    lateinit var dir: Path

    private val ownPid = ProcessHandle.current().pid()

    /** A version-2.0 perf-data file; string entries are byte vectors, numbers are longs. */
    private fun perfData(vararg entries: Pair<String, Any>, order: ByteOrder = ByteOrder.LITTLE_ENDIAN): ByteArray {
        val buffer = ByteBuffer.allocate(8192)
        buffer.putInt(0, 0xcafec0c0.toInt())
        buffer.put(4, if (order == ByteOrder.BIG_ENDIAN) 0 else 1).put(5, 2).put(7, 1)
        buffer.order(order).putInt(24, 32).putInt(28, entries.size)
        var offset = 32
        for ((name, value) in entries) {
            val text = (value as? String)?.encodeToByteArray()
            val dataAt = (20 + name.length + 1 + 7) / 8 * 8
            val length = (dataAt + (text?.let { it.size + 1 } ?: 8) + 7) / 8 * 8
            buffer.putInt(offset, length).putInt(offset + 4, 20).putInt(offset + 8, text?.let { it.size + 1 } ?: 0)
            buffer.put(offset + 12, (if (text != null) 'B' else 'J').code.toByte()).putInt(offset + 16, dataAt)
            buffer.put(offset + 20, name.encodeToByteArray())
            if (text != null) buffer.put(offset + dataAt, text) else buffer.putLong(offset + dataAt, value as Long)
            offset += length
        }
        return buffer.putInt(8, offset).array().copyOf(offset)
    }

    private fun write(pid: Long, bytes: ByteArray): Path = Files.write(dir.resolve(pid.toString()), bytes)

    private fun daemonFile(vararg extra: Pair<String, Any>, vmStart: Long = 1_000) = perfData(
        "sun.rt.javaCommand" to "org.gradle.launcher.daemon.bootstrap.GradleDaemon 9.6.1",
        "sun.rt.createVmBeginTime" to vmStart,
        *extra,
    )

    private fun jvms(startedAt: (Long) -> Long? = { 1_000 }) =
        PerfDataJvms(dir, ownPid = 1, processStartMillis = startedAt)

    @Test
    fun `reads allowlisted counters in either byte order`() {
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val counters = HsPerfData.parse(
                perfData(
                    "sun.rt.javaCommand" to "a.GradleWorkerMain",
                    "sun.gc.generation.1.space.0.used" to 2048L,
                    order = order,
                ),
            )
            assertEquals(
                HsPerfData.Counters(ProcessRole.GRADLE_WORKER, mapOf("sun.gc.generation.1.space.0.used" to 2048L)),
                counters,
            )
        }
    }

    @Test
    fun `never keeps the command, JVM arguments or unknown counters`() {
        val counters = HsPerfData.parse(
            perfData(
                "sun.rt.javaCommand" to "/home/someone/app.jar --token=hunter2 GradleDaemon",
                "java.rt.vmArgs" to "-Dpassword=hunter2",
                "sun.example.other" to 1L,
            ),
        )
        assertEquals(HsPerfData.Counters(null, emptyMap()), counters)
    }

    @Test
    fun `rejects malformed files instead of throwing`() {
        val valid = daemonFile("sun.gc.generation.1.space.0.used" to 1L)
        assertNull(HsPerfData.parse(ByteArray(0)))
        assertNull(HsPerfData.parse(ByteArray(64)), "wrong magic")
        assertNull(HsPerfData.parse(valid.copyOf(valid.size - 4)), "truncated value")
        assertNull(HsPerfData.parse(valid.copyOf().also { it[5] = 3 }), "unknown layout version")
        assertNull(HsPerfData.parse(valid.copyOf().also { it[7] = 0 }), "JVM still starting")
        assertNull(HsPerfData.parse(valid.copyOf().also { it.fill(0, 32, 36) }), "zero-length entry would never advance")
        assertNull(HsPerfData.parse(valid.copyOf().also { it.fill(-1, 28, 31) }), "entry count past the end")
        assertNull(HsPerfData.parse(valid.copyOf().also { it.fill(0, 28, 32) }), "no entries")
        val endsInUnknown = daemonFile("sun.example.other" to "text")
        assertNotNull(HsPerfData.parse(endsInUnknown))
        assertNull(HsPerfData.parse(endsInUnknown.copyOf(endsInUnknown.size - 1)), "truncated unknown entry")
    }

    /** An offset outside its entry lets many entries share one long string, which made parsing quadratic. */
    @Test
    fun `rejects offsets that leave their entry`() {
        val valid = perfData("sun.rt.javaCommand" to "GradleDaemon", "sun.example.other" to 1L)
        val secondEntry = 32 + ByteBuffer.wrap(valid).order(ByteOrder.LITTLE_ENDIAN).getInt(32)
        for (field in listOf(4, 16)) { // name and data offsets
            for (bad in listOf(32 - secondEntry, 0, 19, 1 shl 20, Int.MAX_VALUE, Int.MIN_VALUE)) {
                val bytes = valid.copyOf()
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(secondEntry + field, bad)
                assertNull(HsPerfData.parse(bytes), "field $field = $bad")
            }
        }
    }

    @Test
    fun `reads only regular files of a sane size`() {
        assertNull(HsPerfData.read(dir.resolve("missing")))
        assertNull(HsPerfData.read(dir), "a directory")
        assertNull(HsPerfData.read(write(1, daemonFile().copyOf((1 shl 20) + 1))), "oversized")
    }

    @DisabledOnOs(OS.WINDOWS) // creating symlinks needs a privilege there
    @Test
    fun `does not follow symlinks`() {
        val target = write(1, daemonFile())
        assertNotNull(HsPerfData.read(target))
        assertNull(HsPerfData.read(Files.createSymbolicLink(dir.resolve("2"), target)))
    }

    @Test
    fun `lists live Gradle and Kotlin JVMs only`() {
        write(1, perfData("sun.rt.javaCommand" to "org.junit.Main"))
        write(2, daemonFile("sun.gc.generation.1.maxCapacity" to 4096L))
        write(
            3,
            perfData(
                "sun.rt.javaCommand" to "org.jetbrains.kotlin.daemon.KotlinCompileDaemon --x",
                "sun.rt.createVmBeginTime" to 1_000L,
            ),
        )
        write(4, daemonFile()) // left behind by a killed daemon
        write(5, ByteArray(10))
        Files.createFile(dir.resolve("notes.txt"))
        Files.write(dir.resolve("002"), daemonFile()) // not a name HotSpot writes

        assertEquals(
            listOf(
                ProbedJvm(2, ProcessRole.GRADLE_DAEMON, mapOf("OGCMX" to 4.0), startedAt = 1_000),
                ProbedJvm(3, ProcessRole.KOTLIN_DAEMON, emptyMap(), startedAt = 1_000),
            ),
            jvms { pid -> if (pid == 4L) null else 1_000 }.list(),
        )
    }

    @Test
    fun `leaves out a file whose pid now belongs to a younger process`() {
        write(1, daemonFile())
        write(2, daemonFile())
        write(3, perfData("sun.rt.javaCommand" to "GradleDaemon")) // no start time to compare
        val later = 1_000L + 3_600_000
        // The reader's own file is never stale, whatever the clock did since.
        assertEquals(listOf(1L), jvms { later }.list()?.map(ProbedJvm::pid))
        assertEquals(listOf(1L, 2L), jvms { 1_500 }.list()?.map(ProbedJvm::pid), "within clock error")
    }

    @DisabledOnOs(OS.WINDOWS) // no POSIX permissions
    @Test
    fun `does not trust a directory another user can write to`() {
        write(1, daemonFile())
        assertNotNull(jvms().list())
        for (writable in listOf("rwxrwx---", "rwx----w-")) {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString(writable))
            assertNull(jvms().list(), writable)
        }
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
        assertNull(PerfDataJvms(dir, ownPid = 1, user = "someone-else") { 1_000 }.list(), "another owner")
    }

    @Test
    fun `looks where HotSpot writes`() {
        val name = "hsperfdata_" + System.getProperty("user.name")
        assertEquals(Path.of("/tmp", name), PerfDataJvms.defaultDirectory(os = "Linux", tmpDir = "/elsewhere"))
        assertEquals(Path.of("/elsewhere", name), PerfDataJvms.defaultDirectory(os = "Mac OS X", tmpDir = "/elsewhere"))
    }

    @Test
    fun `reports unavailable, not empty, when this JVM has no file`() {
        write(2, daemonFile())
        assertNull(jvms().list())
        assertNull(PerfDataJvms(dir.resolve("missing"), ownPid = 1).list())
    }

    @Test
    fun `maps every counter to its jstat column`() {
        val counters = HsPerfData.KB_COLUMNS.values.withIndex().associate { (i, counter) -> counter to (i + 1) * 1024L }
        assertEquals(
            mapOf(
                "EC" to 1.0, "EU" to 2.0, "S0C" to 3.0, "S0U" to 4.0, "S1C" to 5.0,
                "S1U" to 6.0, "OC" to 7.0, "OU" to 8.0, "NGCMX" to 9.0, "OGCMX" to 10.0,
            ),
            PerfDataJvms.jstatColumns(counters),
        )
    }

    @Test
    fun `GCT sums the collectors present and needs a clock frequency`() {
        val times = mapOf("sun.gc.collector.0.time" to 1_500L, "sun.gc.collector.2.time" to 500L)
        assertEquals(mapOf("GCT" to 2.0), PerfDataJvms.jstatColumns(times + ("sun.os.hrt.frequency" to 1_000L)))
        assertEquals(emptyMap(), PerfDataJvms.jstatColumns(times))
        assertEquals(mapOf("GCT" to 0.0), PerfDataJvms.jstatColumns(mapOf("sun.os.hrt.frequency" to 1_000L)), "Epsilon")
    }

    /**
     * The equivalence plan 118 rests on, checked against the real tool on whatever JDK runs the tests. The
     * JVM is an idle child, so every column holds still between the two reads.
     */
    @Test
    fun `matches jstat for an idle JVM`() {
        listOf("-XX:+UseG1GC", "-XX:+UseSerialGC", "-XX:+UseParallelGC", "-XX:+UseEpsilonGC").forEach(::assertMatchesJstat)
    }

    private fun assertMatchesJstat(gcFlag: String) {
        val exe = if (OS.WINDOWS.isCurrentOs) ".exe" else ""
        val bin = File(System.getProperty("java.home"), "bin")
        val jstat = File(bin, "jstat$exe")
        assumeTrue(jstat.canExecute(), "no jstat in this runtime")
        val child = ProcessBuilder(
            File(bin, "java$exe").path, "-Xmx64m", "-XX:+UnlockExperimentalVMOptions", gcFlag, IdleJvm::class.java.name,
        ).apply { environment()["CLASSPATH"] = System.getProperty("java.class.path") }.start()
        try {
            assertEquals(IdleJvm.READY, child.inputStream.bufferedReader().readLine(), "the child JVM started")
            fun run(option: String) =
                BoundedExec.run(listOf(jstat.path, option, child.pid().toString()), 20_000).let { result ->
                    ProcessParsing.parseJstat((result as BoundedExec.Result.Success).stdout)
                }
            val expected = (run("-gc") + run("-gccapacity")).filterKeys { it in HsPerfData.KB_COLUMNS || it == "GCT" }
            // Read last: HotSpot samples some counters periodically, so right after startup they are still 0.
            val counters = HsPerfData.read(PerfDataJvms.defaultDirectory().resolve(child.pid().toString()))
            assertNotNull(counters, "perf data of the child JVM")
            val actual = PerfDataJvms.jstatColumns(counters.longs)

            assertEquals(expected.keys, actual.keys)
            for ((column, value) in expected) {
                assertTrue(abs(value - actual.getValue(column)) < 0.1, "$gcFlag $column: jstat $value, ours ${actual[column]}")
            }
        } finally {
            child.destroy()
        }
    }

    /** Fails if the default directory is wrong, which would otherwise only restore the slow tool path. */
    @EnabledOnOs(OS.LINUX)
    @Test
    fun `perf data is available with the defaults`() {
        assertNotNull(PerfDataJvms().list())
    }

    @Test
    fun `own flags match jinfo for this JVM`() {
        val jinfo = File(System.getProperty("java.home"), if (OS.WINDOWS.isCurrentOs) "bin/jinfo.exe" else "bin/jinfo")
        assumeTrue(jinfo.canExecute(), "no jinfo in this runtime")
        val result = BoundedExec.run(listOf(jinfo.path, "-flags", ownPid.toString()), 20_000)
        assumeTrue(result is BoundedExec.Result.Success, "jinfo cannot attach here")
        assertEquals(JvmFlags.parse((result as BoundedExec.Result.Success).stdout), ownJvmFlags())
    }
}

/** The child JVM's main class: reports ready, then idles until it is destroyed or its parent exits. */
internal object IdleJvm {
    const val READY = "ready"

    @JvmStatic
    fun main(args: Array<String>) {
        println(READY)
        System.`in`.read()
    }
}
