package dev.buildhound.gradle

import dev.buildhound.commons.payload.GcCollector
import dev.buildhound.commons.payload.ProcessRole
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Timeout short-circuit + per-field degradation of the process-probe collector, sans real execs. */
class ProcessProbeCollectorTest {

    /** Records every probe invocation; jps lists two JVMs, jstat -gc is caller-controlled. */
    private class FakeTools(
        private val jstatGcFn: (Long) -> BoundedExec.Result = { ok(GC_ROW) },
        private val jpsResult: BoundedExec.Result = ok(
            "1 org.gradle.launcher.daemon.bootstrap.GradleDaemon\n2 org.jetbrains.kotlin.daemon.KotlinCompileDaemon\n",
        ),
        private val jinfoResult: BoundedExec.Result =
            ok("-XX:MaxHeapSize=4294967296 -XX:+UseG1GC -XX:-UseCompactObjectHeaders"),
    ) : ProcessTools {
        val calls = mutableListOf<String>()

        override fun jpsListing(): BoundedExec.Result { calls.add("jps"); return jpsResult }
        override fun jstatGc(pid: Long): BoundedExec.Result { calls.add("jstatGc($pid)"); return jstatGcFn(pid) }
        override fun jstatCapacity(pid: Long): BoundedExec.Result { calls.add("jstatCapacity($pid)"); return ok(CAP_ROW) }
        override fun jinfoFlags(pid: Long): BoundedExec.Result {
            calls.add("jinfoFlags($pid)")
            return jinfoResult
        }
        // One `ps` for every pid (plan 118): pid, rss KB, etime, cumulative CPU time.
        override fun psSnapshots(pids: List<Long>): BoundedExec.Result {
            calls.add("psSnapshots($pids)")
            return ok(pids.joinToString("") { "    $it 1048576 01:00 00:02:30\n" })
        }
    }

    private val ownFlags = JvmFlags(configuredXmxMb = 512, gcCollector = GcCollector.PARALLEL, compactObjectHeaders = null)

    /** Without [perfData] this is the tool fallback; [ownPid] matches none of the fake pids by default. */
    private fun collector(
        tools: ProcessTools,
        perfData: List<ProbedJvm>? = null,
        cache: JvmFlagCache = JvmFlagCache(),
        ownPid: Long = 99,
    ) = ProcessProbeCollector(tools, { perfData }, cache, ownPid) { ownFlags }

    private fun jvm(pid: Long, startedAt: Long? = pid * 100) =
        ProbedJvm(pid, ProcessRole.GRADLE_DAEMON, mapOf("NGCMX" to 1024.0, "OGCMX" to 1024.0), startedAt)

    @Test
    fun `a timeout short-circuits the rest of the PID and every further PID`() {
        val tools = FakeTools(jstatGcFn = { BoundedExec.Result.TimedOut })
        var timedOutTool: String? = null

        val result = collector(tools).collect(onTimeout = { timedOutTool = it })

        // Only jps + the first PID's jstatGc ran — no jstatCapacity/jinfo/ps for PID 1, no PID 2 at all.
        assertEquals(listOf("jps", "jstatGc(1)"), tools.calls)
        assertEquals("jstat", timedOutTool)
        // The first PID keeps its role-only partial row; the second is dropped.
        assertEquals(1, result.size)
        assertEquals(ProcessRole.GRADLE_DAEMON, result[0].role)
        assertNull(result[0].heapUsedMb)
    }

    @Test
    fun `a full pass probes every field for every PID`() {
        val tools = FakeTools()
        val result = collector(tools).collect()

        assertEquals(2, result.size)
        // jps + jstat twice and jinfo per PID + one `ps`; pinned so a new field can't add an exec.
        assertEquals(1 + 2 * 3 + 1, tools.calls.size)
        val daemon = result.first { it.role == ProcessRole.GRADLE_DAEMON }
        assertEquals(4096, daemon.configuredXmxMb)
        assertNotNull(daemon.heapUsedMb)
        assertEquals(1024, daemon.rssMb) // 1048576 KB → 1024 MB
        assertEquals(60, daemon.uptimeS) // 01:00 is mm:ss → 1 min
        assertEquals(150_000, daemon.cpuTimeMs) // 00:02:30 → 150 s
        // Plan 065: the jps pid is carried, and the SAME jinfo line yields the typed tuning flags.
        assertEquals(1L, daemon.pid)
        assertEquals(GcCollector.G1, daemon.gcCollector)
        assertEquals(false, daemon.compactObjectHeaders)
        assertEquals(2L, result.first { it.role == ProcessRole.KOTLIN_DAEMON }.pid)
    }

    @Test
    fun `no jps output yields an empty list without probing any PID`() {
        val tools = FakeTools(jpsResult = BoundedExec.Result.Failed("IOException"))
        var failure: String? = null

        val result = collector(tools).collect(onFailure = { failure = it })

        assertTrue(result.isEmpty())
        assertEquals(listOf("jps"), tools.calls)
        assertEquals("IOException", failure)
    }

    @Test
    fun `a non-zero exit on one field drops only that field, not the process`() {
        // jstat -gc fails (non-zero), but capacity/jinfo/ps still run: heap-used null, Xmx present.
        val tools = FakeTools(jstatGcFn = { BoundedExec.Result.NonZeroExit })
        val result = collector(tools).collect()

        assertEquals(2, result.size)
        val daemon = result.first { it.role == ProcessRole.GRADLE_DAEMON }
        assertNull(daemon.heapUsedMb) // dropped
        assertEquals(4096, daemon.configuredXmxMb) // still collected
    }

    @Test
    fun `with perf data, a build starts jinfo once per other JVM and then only ps`() {
        val tools = FakeTools()
        val cache = JvmFlagCache()
        val jvms = listOf(jvm(1), jvm(2))

        val first = collector(tools, jvms, cache, ownPid = 1).collect()
        assertEquals(listOf("psSnapshots([1, 2])", "jinfoFlags(2)"), tools.calls)
        assertEquals(listOf<Long?>(512, 4096), first.map { it.configuredXmxMb }, "own flags come from the bean")
        assertEquals(listOf<Long?>(2, 2), first.map { it.heapMaxMb })
        assertEquals(listOf<Long?>(1024, 1024), first.map { it.rssMb })

        tools.calls.clear()
        assertEquals(first, collector(tools, jvms, cache, ownPid = 1).collect())
        assertEquals(listOf("psSnapshots([1, 2])"), tools.calls)
    }

    @Test
    fun `a reused pid, or a JVM seen again after it was forgotten, reads its flags again`() {
        val tools = FakeTools()
        val cache = JvmFlagCache()
        collector(tools, listOf(jvm(1, startedAt = 100)), cache).collect()
        collector(tools, listOf(jvm(1, startedAt = 200)), cache).collect()
        collector(tools, listOf(jvm(1, startedAt = 100)), cache).collect()
        assertEquals(3, tools.calls.count { it == "jinfoFlags(1)" })
    }

    @Test
    fun `a failed jinfo is retried on the next build`() {
        val cache = JvmFlagCache()
        val failing = FakeTools(jinfoResult = BoundedExec.Result.NonZeroExit)
        assertNull(collector(failing, listOf(jvm(1)), cache).collect().single().configuredXmxMb)
        assertEquals(4096, collector(FakeTools(), listOf(jvm(1)), cache).collect().single().configuredXmxMb)
    }

    @Test
    fun `a jinfo timeout skips every later jinfo but keeps what was already read for every JVM`() {
        val tools = FakeTools(jinfoResult = BoundedExec.Result.TimedOut)
        val result = collector(tools, listOf(jvm(1), jvm(2))).collect()

        assertEquals(listOf("psSnapshots([1, 2])", "jinfoFlags(1)"), tools.calls)
        assertEquals(listOf<Long?>(2, 2), result.map { it.heapMaxMb })
        assertTrue(result.all { it.rssMb == 1024L && it.configuredXmxMb == null })
    }

    @Test
    fun `no JVM to probe starts nothing`() {
        val tools = FakeTools()
        assertTrue(collector(tools, emptyList()).collect().isEmpty())
        assertTrue(tools.calls.isEmpty())
    }

    private companion object {
        fun ok(stdout: String): BoundedExec.Result = BoundedExec.Result.Success(stdout)
        const val GC_ROW = "EU OU S0U S1U EC OC S0C S1C GCT\n409600.0 1024000.0 30720.0 2048.0 300000.0 900000.0 600.0 700.0 4.2"
        const val CAP_ROW = "NGCMX OGCMX\n1398144.0 2796288.0"
    }
}
