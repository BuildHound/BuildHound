package dev.buildhound.gradle

import com.sun.management.HotSpotDiagnosticMXBean
import com.sun.management.VMOption
import dev.buildhound.commons.payload.GcCollector
import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentHashMap

/** The typed flag values the probe reports. Never holds a flag line, which can contain paths or secrets. */
internal data class JvmFlags(
    val configuredXmxMb: Long?,
    val gcCollector: GcCollector?,
    val compactObjectHeaders: Boolean?,
) {
    companion object {
        fun parse(jinfoFlags: String) = JvmFlags(
            configuredXmxMb = ProcessParsing.configuredXmxMb(jinfoFlags),
            gcCollector = ProcessParsing.parseGcCollector(jinfoFlags),
            compactObjectHeaders = ProcessParsing.parseCompactObjectHeaders(jinfoFlags),
        )
    }
}

/**
 * Flags of other JVMs, kept for the daemon's life (plan 118). They cannot change while a JVM runs, so
 * each JVM costs one `jinfo` in total instead of one per build.
 */
internal class JvmFlagCache {
    private val flags = ConcurrentHashMap<Pair<Long, Long>, JvmFlags>()

    /** [read] returning null (the tool failed) is not cached. Without a start time nothing is. */
    fun get(jvm: ProbedJvm, read: () -> JvmFlags?): JvmFlags? {
        val key = jvm.pid to (jvm.startedAt ?: return read())
        return flags[key] ?: read()?.also { flags[key] = it }
    }

    /** Forgets JVMs that are gone, which bounds the cache by the number of live ones. */
    fun retain(jvms: List<ProbedJvm>) {
        flags.keys.retainAll(jvms.mapNotNull { jvm -> jvm.startedAt?.let { jvm.pid to it } }.toSet())
    }

    companion object {
        /** One per plugin classloader per daemon, like [DaemonState]. */
        val daemon = JvmFlagCache()
    }
}

/**
 * This JVM's flags from the platform's diagnostic bean, without a subprocess. Rendered in `jinfo`'s
 * syntax so both sources share the [ProcessParsing] allowlist; like `jinfo -flags`, it leaves out
 * options still at their default. The bean can only be asked for known names, so a collector missing from
 * [ProcessParsing.GC_COLLECTOR_FLAG_NAMES] is null here and `UNKNOWN` through `jinfo`.
 */
internal fun ownJvmFlags(): JvmFlags? = runCatching {
    val bean = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean::class.java) ?: return null
    // getVMOption throws for an option this JVM does not have.
    fun option(name: String): VMOption? = runCatching { bean.getVMOption(name) }.getOrNull()
        ?.takeIf { it.origin != VMOption.Origin.DEFAULT }
    val switches = ProcessParsing.GC_COLLECTOR_FLAG_NAMES + ProcessParsing.COMPACT_OBJECT_HEADERS_FLAG
    val line = switches.mapNotNull { name ->
        option(name)?.let { if (it.value.toBoolean()) "-XX:+$name" else "-XX:-$name" }
    } + listOfNotNull(option("MaxHeapSize")?.let { "-XX:MaxHeapSize=${it.value}" })
    JvmFlags.parse(line.joinToString(" "))
}.getOrNull()
