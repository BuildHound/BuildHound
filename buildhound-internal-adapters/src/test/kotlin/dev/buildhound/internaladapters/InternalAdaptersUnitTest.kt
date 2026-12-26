package dev.buildhound.internaladapters

import dev.buildhound.commons.payload.BuildHoundJson
import dev.buildhound.commons.payload.BuildMode
import dev.buildhound.commons.payload.ExtensionContributionContext
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonElement
import org.gradle.api.logging.LogLevel
import org.gradle.internal.logging.events.LogEvent
import org.junit.jupiter.api.io.TempDir

/** Gradle-free logic of the internal-adapters module (plan 038): classifier, gate, caps, salt, model. */
class InternalAdaptersUnitTest {

    @field:TempDir
    lateinit var projects: File

    @Test
    fun `origin classification follows local greater than remote greater than store greater than miss`() {
        assertEquals(CacheOrigin.LOCAL_HIT, OriginClassifier.classify(localLoadHit = true, remoteLoadHit = true, stored = true, executed = true))
        assertEquals(CacheOrigin.REMOTE_HIT, OriginClassifier.classify(localLoadHit = false, remoteLoadHit = true, stored = true, executed = true))
        assertEquals(CacheOrigin.STORED, OriginClassifier.classify(localLoadHit = false, remoteLoadHit = false, stored = true, executed = true))
        assertEquals(CacheOrigin.MISS, OriginClassifier.classify(localLoadHit = false, remoteLoadHit = false, stored = false, executed = true))
        assertEquals(CacheOrigin.UNKNOWN, OriginClassifier.classify(localLoadHit = false, remoteLoadHit = false, stored = false, executed = false))
    }

    @Test
    fun `version gate buckets 8 and 9 and degrades everything else to unknown`() {
        assertEquals(GradleBucket.V8, VersionGate.bucket("8.14.3"))
        assertEquals(GradleBucket.V9, VersionGate.bucket("9.0"))
        assertEquals(GradleBucket.UNKNOWN, VersionGate.bucket("10.0"))
        assertEquals(GradleBucket.UNKNOWN, VersionGate.bucket("weird"))
    }

    @Test
    fun `caps drop the overflow and count it`() {
        val map = (1..250).associate { "k$it" to it }
        val (kept, dropped) = Caps.capMap(map, Caps.MAX_PROPERTY_HASHES)
        assertEquals(200, kept.size)
        assertEquals(50, dropped)
        val (list, listDropped) = Caps.capList((1..10).toList(), 4)
        assertEquals(listOf(1, 2, 3, 4), list)
        assertEquals(6, listDropped)
    }

    @Test
    fun `salt hashing is deterministic, salted, and null-safe`() {
        val dir = createTempDirectory("bh-salt").toFile()
        val salt = SaltHasher.readOrCreateSalt(File(dir, ".gradle/buildhound/internal-adapters.salt"))
        assertNotNull(salt)
        val value = byteArrayOf(1, 2, 3, 4)
        val h1 = SaltHasher.hash(salt, value)
        val h2 = SaltHasher.hash(salt, value)
        assertEquals(h1, h2, "same salt + value → same hash")
        assertTrue(h1!!.endsWith("…") && h1.length == 17, "16 hex + ellipsis: $h1")
        // A different salt yields a different digest — proves it is actually salted.
        val otherSalt = ByteArray(32) { 7 }
        assertNotEquals(h1, SaltHasher.hash(otherSalt, value))
        // No salt / no value ⇒ null (never a raw key).
        assertNull(SaltHasher.hash(null, value))
        assertNull(SaltHasher.hash(salt, null))
    }

    @Test
    fun `salt file is reused across reads`() {
        val dir = createTempDirectory("bh-salt2").toFile()
        val file = File(dir, ".gradle/buildhound/internal-adapters.salt")
        val a = SaltHasher.readOrCreateSalt(file)
        val b = SaltHasher.readOrCreateSalt(file)
        assertNotNull(a)
        assertTrue(a.contentEquals(b), "the salt file is stable across builds")
    }

    @Test
    fun `payload round-trips losslessly through the shared json`() {
        val payload = InternalAdaptersPayload(
            gradleVersion = "8.14.3",
            tasks = listOf(InternalTaskDetail(path = ":a:compileJava", cacheKey = "abcd…", origin = CacheOrigin.LOCAL_HIT)),
            avoidedMs = 1234,
            dependencyEdges = mapOf(":a:test" to listOf(":a:compileJava")),
        )
        val element: JsonElement = BuildHoundJson.payload.encodeToJsonElement(InternalAdaptersPayload.serializer(), payload)
        val decoded = BuildHoundJson.payload.decodeFromJsonElement(InternalAdaptersPayload.serializer(), element)
        assertEquals(payload, decoded)
        // Core (buildhound-gradle-plugin) reads avoidedMs + dependencyEdges out of this shape; that
        // extractor is unit-tested there (InternalAdaptersDerivedTest) against these exact field names.
    }

    @Test
    fun `payload round-trips the additive cache-transfer fields`() {
        val payload = InternalAdaptersPayload(
            gradleVersion = "9.0.0",
            tasks = listOf(
                InternalTaskDetail(
                    path = ":a:compileJava",
                    origin = CacheOrigin.REMOTE_HIT,
                    transferBytes = 4096,
                    loadMs = 12,
                    storeMs = null,
                ),
            ),
        )
        val element: JsonElement = BuildHoundJson.payload.encodeToJsonElement(InternalAdaptersPayload.serializer(), payload)
        val decoded = BuildHoundJson.payload.decodeFromJsonElement(InternalAdaptersPayload.serializer(), element)
        assertEquals(payload, decoded)
        val task = decoded.tasks.single()
        assertEquals(4096, task.transferBytes)
        assertEquals(12, task.loadMs)
        assertNull(task.storeMs, "an unmeasured store stays an honest null, never a fabricated 0")
    }

    @Test
    fun `TaskAccum transfer accumulation sums non-nulls and leaves an all-null field null`() {
        val t = TaskAccum()
        assertNull(t.transferBytes)
        assertNull(t.loadMs)
        // A load then a store on the same task accumulate bytes; each duration lands in its own field.
        t.addLoadMs(10); t.addTransferBytes(2048)
        t.addStoreMs(7); t.addTransferBytes(2048)
        assertEquals(4096, t.transferBytes, "bytes sum across the load + store ops")
        assertEquals(10, t.loadMs)
        assertEquals(7, t.storeMs)
        // A null read (getter unavailable / no bytes) never fabricates a zero.
        val untouched = TaskAccum()
        untouched.addTransferBytes(null); untouched.addLoadMs(null); untouched.addStoreMs(null)
        assertNull(untouched.transferBytes)
        assertNull(untouched.loadMs)
        assertNull(untouched.storeMs)
    }

    @Test
    fun `TaskAccum drops a negative transfer-bytes sentinel rather than corrupting the total`() {
        // Gradle's own local-load-miss result returns getArchiveSize() == -1 (a sentinel, not a thrown
        // exception — verified via javap), so a plain += would silently subtract 1 byte per miss.
        val t = TaskAccum()
        t.addTransferBytes(2048)
        t.addTransferBytes(-1)
        assertEquals(2048, t.transferBytes, "a negative reading must be dropped, not accumulated")
        // A negative-only history stays an honest null, never a fabricated/negative total.
        val negativeOnly = TaskAccum()
        negativeOnly.addTransferBytes(-1)
        assertNull(negativeOnly.transferBytes)
    }

    @Test
    fun `the collector maps accumulated transfer timings onto the task detail`() {
        startCapture()
        capturing().forPath(":app:compileJava").apply {
            remoteLoadHit = true
            addLoadMs(15)
            addTransferBytes(8192)
        }
        InternalAdaptersState.configure(perFile = false, gradle = "9.0.0", edges = emptyMap())
        settle(cacheOrigins = true)

        val ctx = ExtensionContributionContext(projectKey = "p", mode = BuildMode.CI, tasks = emptyList())
        val json = InternalAdaptersCollector().contribute(ctx) ?: error("expected a contribution")
        val payload = BuildHoundJson.payload.decodeFromJsonElement(InternalAdaptersPayload.serializer(), json)

        val compile = payload.tasks.single { it.path == ":app:compileJava" }
        assertEquals(CacheOrigin.REMOTE_HIT, compile.origin)
        assertEquals(8192, compile.transferBytes)
        assertEquals(15, compile.loadMs)
        assertNull(compile.storeMs, "no store op ran → an honest null")
    }

    @Test
    fun `the collector assembles the extension from captured state and then clears it`() {
        startCapture()
        capturing().forPath(":app:compileJava").apply {
            cacheKeyRaw = byteArrayOf(1, 2, 3, 4)
            localLoadHit = true
            originExecutionTimeMs = 500
        }
        capturing().forPath(":app:test").apply { executed = true }
        InternalAdaptersState.configure(perFile = false, gradle = "8.14.3", edges = mapOf(":app:test" to listOf(":app:compileJava")))
        settle(cacheOrigins = true, root = projects)

        val ctx = ExtensionContributionContext(projectKey = "p", mode = BuildMode.CI, tasks = emptyList())
        val json = InternalAdaptersCollector().contribute(ctx) ?: error("expected a contribution")
        val payload = BuildHoundJson.payload.decodeFromJsonElement(InternalAdaptersPayload.serializer(), json)

        assertEquals("8.14.3", payload.gradleVersion)
        val compile = payload.tasks.single { it.path == ":app:compileJava" }
        assertEquals(CacheOrigin.LOCAL_HIT, compile.origin)
        assertNotNull(compile.cacheKey, "the raw cache key was salted into the payload")
        assertEquals(CacheOrigin.MISS, payload.tasks.single { it.path == ":app:test" }.origin)
        assertEquals(500, payload.avoidedMs, "avoidedMs = origin execution time of the cache-hit task")
        assertEquals(mapOf(":app:test" to listOf(":app:compileJava")), payload.dependencyEdges)

        // Read once: neither per-task capture nor edges reach another build.
        assertNull(InternalAdaptersCollector().contribute(ctx))
    }

    @Test
    fun `a CC-hit build (tasks captured but no whenReady) emits empty edges so criticalPath degrades to null`() {
        startCapture()
        // Simulate a config-cache hit: the listener captured this build's tasks, but the whenReady
        // edge walk never ran (config skipped) — so the accumulator's edges stay empty.
        capturing().forPath(":app:compileJava").apply { executed = true }
        settle(cacheOrigins = true)

        val ctx = ExtensionContributionContext(projectKey = "p", mode = BuildMode.CI, tasks = emptyList())
        val json = InternalAdaptersCollector().contribute(ctx) ?: error("expected a contribution")
        val payload = BuildHoundJson.payload.decodeFromJsonElement(InternalAdaptersPayload.serializer(), json)

        // No stale graph from a prior invocation — edges empty ⇒ core computes null criticalPath.
        assertTrue(payload.dependencyEdges.isEmpty(), "a CC-hit build must not emit another invocation's edges")
        assertTrue(payload.tasks.isNotEmpty(), "task capture still works on a CC hit (listener is daemon-scoped)")
    }

    @Test
    fun `collectCacheOrigins toggle is set by configure and cleared by reset`() {
        InternalAdaptersState.resetForTest()
        assertFalse(InternalAdaptersState.collectCacheOrigins(), "off by default")
        InternalAdaptersState.configure(
            perFile = false, gradle = "9.6.1", edges = emptyMap(),
            collectCacheOrigins = true,
        )
        assertTrue(InternalAdaptersState.collectCacheOrigins(), "configure() turns it on")
        // Independent of the warning toggles — this gates only the cache data paths (plan 074).
        assertFalse(InternalAdaptersState.collectDeprecations())
        assertFalse(InternalAdaptersState.collectLogWarnings())
        InternalAdaptersState.resetForTest()
        assertFalse(InternalAdaptersState.collectCacheOrigins(), "reset clears it")
    }

    @Test
    fun `the collector scrubs and emits captured warnings`() {
        startCapture()
        val root = "/home/ci/agent/work/project"
        capturing().addDeprecation("The foo API is deprecated at $root/src/Build.kt token=abc123XYZ456")
        capturing().addLogWarning("something odd at /home/secret/creds.txt")
        InternalAdaptersState.configure(perFile = false, gradle = "9.6.1", edges = emptyMap())
        InternalAdaptersState.settleBuild(
            projectRoot = root, collectCacheOrigins = false, collectDeprecations = true, collectLogWarnings = true,
        )

        val ctx = ExtensionContributionContext(projectKey = "p", mode = BuildMode.CI, tasks = emptyList())
        val json = InternalAdaptersCollector().contribute(ctx) ?: error("expected a contribution")
        val payload = BuildHoundJson.payload.decodeFromJsonElement(InternalAdaptersPayload.serializer(), json)

        val dep = payload.deprecations.single()
        assertTrue(dep.contains("src/Build.kt"), "in-project path relativized: $dep")
        assertFalse(dep.contains("/home/ci/agent"), "absolute root stripped: $dep")
        assertFalse(dep.contains("abc123XYZ456"), "secret-shaped token redacted: $dep")
        assertFalse(payload.logWarnings.single().contains("/home/secret"), "out-of-project path redacted")

        assertNull(InternalAdaptersCollector().contribute(ctx), "read once")
    }

    @Test
    fun `warning toggles are daemon-static and survive a CC-hit build (no re-configure)`() {
        InternalAdaptersState.resetForTest()
        // Store build: whenReady runs, configure() sets the toggles.
        InternalAdaptersState.configure(
            perFile = false, gradle = "9.6.1", edges = emptyMap(),
            collectDeprecations = true, collectLogWarnings = true,
        )
        val settle = {
            settle(cacheOrigins = false, deprecations = true, logWarnings = true)
        }
        settle()
        InternalAdaptersState.buildFinished()
        InternalAdaptersState.buildStarted()
        // CC-hit build: whenReady does NOT run (no configure()) — the daemon-static toggles persist,
        // so the listeners stay gated ON and capture continues (the perFileHashes precedent).
        assertTrue(InternalAdaptersState.collectDeprecations(), "deprecation toggle persists across the build boundary")
        assertTrue(InternalAdaptersState.collectLogWarnings(), "log-warning toggle persists across the build boundary")
        capturing().addLogWarning("captured on the CC-hit build")
        settle()
        val ctx = ExtensionContributionContext(projectKey = "p", mode = BuildMode.CI, tasks = emptyList())
        val json = InternalAdaptersCollector().contribute(ctx) ?: error("expected a contribution")
        val payload = BuildHoundJson.payload.decodeFromJsonElement(InternalAdaptersPayload.serializer(), json)
        assertEquals(listOf("captured on the CC-hit build"), payload.logWarnings)
    }

    @Test
    fun `the accumulator dedups warnings and bounds each stream, counting overflow`() {
        val acc = Accumulator()
        acc.addDeprecation("same")
        acc.addDeprecation("same") // dedup: not a new distinct warning, not an overflow
        assertEquals(1, acc.deprecations.size)
        assertEquals(0, acc.droppedDeprecations.get())
        // Fill the log-warning stream past its cap with distinct messages.
        for (i in 1..Caps.MAX_WARNINGS + 5) acc.addLogWarning("w$i")
        assertEquals(Caps.MAX_WARNINGS, acc.logWarnings.size)
        assertEquals(5, acc.droppedLogWarnings.get(), "distinct warnings past the cap are dropped and counted")
    }

    private fun startCapture() {
        InternalAdaptersState.resetForTest()
        InternalAdaptersState.buildStarted()
    }

    private fun capturing(): Accumulator = InternalAdaptersState.capturing() ?: error("capture is closed")

    private fun captureEveryStream() {
        InternalAdaptersState.resetForTest()
        InternalAdaptersState.configure(
            perFile = false,
            gradle = "9.6.1",
            edges = mapOf(":a" to listOf(":b")),
            collectCacheOrigins = true,
            collectDeprecations = true,
            collectLogWarnings = true,
        )
        with(capturing()) {
            forPath(":a").stored = true
            for (i in 1..Caps.MAX_WARNINGS + 2) addDeprecation("d$i")
            for (i in 1..Caps.MAX_WARNINGS + 3) addLogWarning("w$i")
        }
    }

    private fun contributed(): InternalAdaptersPayload? =
        InternalAdaptersCollector()
            .contribute(ExtensionContributionContext(projectKey = "p", mode = BuildMode.LOCAL, tasks = emptyList()))
            ?.let { BuildHoundJson.payload.decodeFromJsonElement(InternalAdaptersPayload.serializer(), it) }

    @Test
    fun `settling an all-off build discards every stream and turns capture off`() {
        captureEveryStream()

        settle(cacheOrigins = false, deprecations = false, logWarnings = false)

        // Also covers a daemon without the listener, where nothing would clear it at the build's end.
        assertNull(InternalAdaptersState.takeSettled(), "nothing is handed over or kept")
        assertEquals(null, contributed(), "an all-off build emits no extension")
        assertEquals(false, InternalAdaptersState.collectCacheOrigins())
        assertEquals(false, InternalAdaptersState.collectDeprecations())
        assertEquals(false, InternalAdaptersState.collectLogWarnings())
    }

    @Test
    fun `settling keeps only the enabled stream and its own drop count`() {
        captureEveryStream()
        settle(cacheOrigins = false, deprecations = true, logWarnings = false)
        val deprecationsOnly = contributed() ?: error("expected a contribution")
        assertEquals(Caps.MAX_WARNINGS, deprecationsOnly.deprecations.size)
        assertEquals(2, deprecationsOnly.droppedWarnings, "drops of the discarded stream are not reported")
        assertTrue(deprecationsOnly.logWarnings.isEmpty())
        assertTrue(deprecationsOnly.tasks.isEmpty() && deprecationsOnly.dependencyEdges.isEmpty())

        captureEveryStream()
        settle(cacheOrigins = true, deprecations = false, logWarnings = false)
        val originsOnly = contributed() ?: error("expected a contribution")
        assertEquals(1, originsOnly.tasks.size)
        assertEquals(mapOf(":a" to listOf(":b")), originsOnly.dependencyEdges)
        assertTrue(originsOnly.deprecations.isEmpty() && originsOnly.logWarnings.isEmpty())
        assertEquals(0, originsOnly.droppedWarnings)
    }

    private fun settle(on: Boolean, root: File? = null) =
        settle(cacheOrigins = on, deprecations = on, logWarnings = on, root = root)

    private fun settle(
        cacheOrigins: Boolean = false,
        deprecations: Boolean = false,
        logWarnings: Boolean = false,
        root: File? = null,
    ) = InternalAdaptersState.settleBuild(root?.path, cacheOrigins, deprecations, logWarnings)

    /** One daemon serves several projects; `configure` does not run on a CC hit (plan 119). */
    @Test
    fun `each build is hashed and scrubbed with its own project root`() {
        captureEveryStream()
        val key = byteArrayOf(1, 2, 3)
        val hashes = listOf("one", "two", "one").map { name ->
            val root = File(projects, name).apply { mkdirs() }
            InternalAdaptersState.buildStarted()
            capturing().forPath(":a").apply {
                cacheKeyRaw = key
                cachingDisabledReason = "input $root/a.txt"
            }
            capturing().addLogWarning("see $root/b.txt")
            settle(cacheOrigins = true, logWarnings = true, root = root)
            val payload = contributed() ?: error("expected a contribution")
            InternalAdaptersState.buildFinished()

            assertEquals("input a.txt", payload.tasks.single().cachingDisabledReason)
            assertEquals(listOf("see b.txt"), payload.logWarnings)
            val ownSalt = File(root, SaltHasher.SALT_PATH).readBytes()
            payload.tasks.single().cacheKey.also { assertEquals(SaltHasher.hash(ownSalt, key), it) }
        }
        assertEquals(hashes[0], hashes[2], "stable within a project")
        assertNotEquals(hashes[0], hashes[1], "not comparable across projects")
    }

    @Test
    fun `without a project root no key is hashed and no path survives`() {
        captureEveryStream()
        capturing().forPath(":a").apply {
            cacheKeyRaw = byteArrayOf(1)
            cachingDisabledReason = "input /home/ci/project/a.txt"
        }
        settle(cacheOrigins = true)
        val task = contributed()?.tasks?.single() ?: error("expected a contribution")
        assertNull(task.cacheKey)
        assertEquals("input <path>", task.cachingDisabledReason)
    }

    @Test
    fun `a build with nothing to hash creates no salt file`() {
        captureEveryStream()
        settle(on = true, root = projects)
        assertNotNull(contributed())
        assertFalse(File(projects, SaltHasher.SALT_PATH).exists())
    }

    @Test
    fun `a callback still in flight when the build settles reaches no payload`() {
        for (consent in listOf(false, true)) {
            captureEveryStream()
            val inFlight = capturing() // read by the listener before it checked its toggle
            settle(on = consent)
            inFlight.addDeprecation("late")
            inFlight.forPath(":late").executed = true
            val payload = contributed()
            assertEquals(consent, payload != null)
            assertTrue(payload?.deprecations.orEmpty().none { it == "late" })
            assertTrue(payload?.tasks.orEmpty().none { it.path == ":late" })

            InternalAdaptersState.buildStarted()
            settle(on = true)
            assertNull(contributed(), "nor the next build's")
        }
    }

    /** The real listener, paused after its toggle check: it must already hold the accumulator it writes to. */
    @Test
    fun `a paused log listener does not write into the next build`() {
        captureEveryStream()
        val checked = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val event = object : LogEvent(0, "test", LogLevel.WARN, "late", null, null) {
            override fun getMessage(): String {
                checked.countDown()
                resume.await()
                return "late"
            }
        }
        val callback = thread { WarningLogListener().onOutput(event) }
        assertTrue(checked.await(10, TimeUnit.SECONDS), "the listener passed its toggle check")
        settle(on = false)
        InternalAdaptersState.buildFinished()
        InternalAdaptersState.buildStarted()
        resume.countDown()
        callback.join(10_000)

        settle(on = true)
        assertNull(contributed())
    }

    @Test
    fun `nothing is captured between builds and an unsettled build turns capture off`() {
        captureEveryStream()
        settle(on = true)
        assertNull(InternalAdaptersState.capturing(), "closed once settled")
        InternalAdaptersState.buildFinished()
        assertTrue(InternalAdaptersState.collectLogWarnings(), "a settled build keeps its toggles for a CC hit")

        InternalAdaptersState.buildStarted() // a build whose finalizer never runs, such as one without the plugin
        capturing().addLogWarning("someone else's warning")
        InternalAdaptersState.buildFinished()
        assertNull(InternalAdaptersState.capturing())
        assertFalse(InternalAdaptersState.collectLogWarnings())
        assertFalse(InternalAdaptersState.collectDeprecations())
        assertFalse(InternalAdaptersState.collectCacheOrigins())

        InternalAdaptersState.buildStarted()
        settle(on = true)
        assertNull(contributed(), "its rows are gone")
    }

    @Test
    fun `accumulator correlates an op to its enclosing task via the parent chain`() {
        val acc = Accumulator()
        acc.taskPathOf[10L] = ":app:compileJava"
        acc.parentOf[20L] = 10L // snapshot op under the task op
        acc.parentOf[30L] = 20L // cache-load op under the snapshot op
        assertEquals(":app:compileJava", acc.taskPathFor(30L))
        assertNull(acc.taskPathFor(999L), "an unparented op resolves to no task")
    }
}
