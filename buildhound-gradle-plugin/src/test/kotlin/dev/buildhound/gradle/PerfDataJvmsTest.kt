package dev.buildhound.gradle

import dev.buildhound.commons.payload.ProcessRole
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.condition.DisabledOnOs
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
        return buffer.array().copyOf(offset)
    }

    private fun write(pid: Long, bytes: ByteArray): Path = Files.write(dir.resolve(pid.toString()), bytes)

    private fun daemonFile(vararg extra: Pair<String, Any>) =
        perfData("sun.rt.javaCommand" to "org.gradle.launcher.daemon.bootstrap.GradleDaemon 9.6.1", *extra)

    @Test
    fun `reads allowlisted counters in either byte order`() {
        for (order in listOf(ByteOrder.LITTLE_ENDIAN, ByteOrder.BIG_ENDIAN)) {
            val counters = HsPerfData.parse(
                perfData("sun.rt.javaCommand" to "a.B", "sun.gc.generation.1.space.0.used" to 2048L, order = order),
            )
            assertEquals(HsPerfData.Counters("a.B", mapOf("sun.gc.generation.1.space.0.used" to 2048L)), counters)
        }
    }

    @Test
    fun `never keeps command arguments, JVM arguments or unknown counters`() {
        val counters = HsPerfData.parse(
            perfData(
                "sun.rt.javaCommand" to "org.example.Main --token=hunter2 /home/someone/x",
                "java.rt.vmArgs" to "-Dpassword=hunter2",
                "sun.example.other" to 1L,
            ),
        )
        assertEquals(HsPerfData.Counters("org.example.Main", emptyMap()), counters)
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
        write(2, daemonFile("sun.rt.createVmBeginTime" to 77L, "sun.gc.generation.1.maxCapacity" to 4096L))
        write(3, perfData("sun.rt.javaCommand" to "org.jetbrains.kotlin.daemon.KotlinCompileDaemon --x"))
        write(4, daemonFile()) // left behind by a killed daemon
        write(5, ByteArray(10))
        Files.createFile(dir.resolve("notes.txt"))

        val jvms = PerfDataJvms(dir, ownPid = 1, isAlive = { it != 4L }).list()

        assertEquals(
            listOf(
                ProbedJvm(2, ProcessRole.GRADLE_DAEMON, mapOf("OGCMX" to 4.0), startedAt = 77),
                ProbedJvm(3, ProcessRole.KOTLIN_DAEMON, emptyMap()),
            ),
            jvms,
        )
    }

    @Test
    fun `reports unavailable, not empty, when this JVM has no file`() {
        write(2, daemonFile())
        assertNull(PerfDataJvms(dir, ownPid = 1, isAlive = { true }).list())
        assertNull(PerfDataJvms(dir.resolve("missing"), ownPid = 1).list())
    }

    @Test
    fun `GCT sums the collectors present and needs a clock frequency`() {
        val times = mapOf("sun.gc.collector.0.time" to 1_500L, "sun.gc.collector.2.time" to 500L)
        assertEquals(mapOf("GCT" to 2.0), PerfDataJvms.jstatColumns(times + ("sun.os.hrt.frequency" to 1_000L)))
        assertEquals(emptyMap(), PerfDataJvms.jstatColumns(times))
    }

    /** The equivalence plan 118 rests on, checked against the real tool on whatever JDK runs the tests. */
    @Test
    fun `matches jstat for this JVM`() {
        val bin = File(System.getProperty("java.io.tmpdir"), "hsperfdata_" + System.getProperty("user.name"))
        val counters = HsPerfData.read(File(bin, ownPid.toString()).toPath())
        assumeTrue(counters != null, "no perf data at $bin")
        val jstat = File(System.getProperty("java.home"), if (OS.WINDOWS.isCurrentOs) "bin/jstat.exe" else "bin/jstat")
        assumeTrue(jstat.canExecute(), "no jstat in this runtime")
        fun run(option: String) =
            BoundedExec.run(listOf(jstat.path, option, ownPid.toString()), 20_000).let { result ->
                ProcessParsing.parseJstat((result as BoundedExec.Result.Success).stdout)
            }
        val expected = run("-gc") + run("-gccapacity")
        val actual = PerfDataJvms.jstatColumns(counters!!.longs)

        assertEquals(expected.keys.intersect(HsPerfData.KB_COLUMNS.keys + "GCT"), actual.keys)
        // Only the fixed capacities are compared by value; this JVM keeps allocating between the reads.
        for (column in listOf("NGCMX", "OGCMX").filter(expected::containsKey)) {
            assertTrue(abs(expected.getValue(column) - actual.getValue(column)) < 1, column)
        }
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
