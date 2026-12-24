package dev.buildhound.gradle

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Reads the counters a HotSpot JVM publishes in `<tmp>/hsperfdata_<user>/<pid>` (plan 118), the file
 * behind `jps` and `jstat`. Reading it in-process avoids starting a JVM for each of those tools.
 *
 * Only [COUNTERS] are kept. The file also holds JVM arguments and system properties, which can contain
 * secrets, so nothing else leaves the parser and `sun.rt.javaCommand` is cut to its main class here.
 *
 * The layout (version 2.0) is a HotSpot detail, not a specification: every offset is bounds-checked,
 * and anything unexpected yields null so the caller can fall back to the tools.
 */
internal object HsPerfData {

    /** The subset of one JVM's counters the process probe uses. */
    data class Counters(val mainClass: String, val longs: Map<String, Long>)

    fun read(file: Path): Counters? = runCatching {
        // Regular files only: opening a FIFO could block, and a symlink could point anywhere.
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_FILE_BYTES) {
            return null
        }
        parse(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(MAX_FILE_BYTES) })
    }.getOrNull()

    fun parse(bytes: ByteArray): Counters? = runCatching {
        val buffer = ByteBuffer.wrap(bytes)
        if (buffer.getInt(0) != MAGIC || buffer.get(MAJOR_VERSION_OFFSET) != SUPPORTED_MAJOR) return null
        // Zero while the JVM is still starting and the entries are incomplete.
        if (buffer.get(ACCESSIBLE_OFFSET) == 0.toByte()) return null
        buffer.order(
            if (buffer.get(BYTE_ORDER_OFFSET) == 0.toByte()) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        )
        var offset = buffer.getInt(ENTRY_OFFSET_OFFSET)
        val longs = HashMap<String, Long>()
        var mainClass: String? = null
        repeat(buffer.getInt(ENTRY_COUNT_OFFSET)) {
            val length = buffer.getInt(offset)
            if (length <= 0) return null
            val name = bytes.cString(offset + buffer.getInt(offset + ENTRY_NAME), offset + length)
            val vectorLength = buffer.getInt(offset + ENTRY_VECTOR_LENGTH)
            val data = offset + buffer.getInt(offset + ENTRY_DATA)
            when {
                name == JAVA_COMMAND ->
                    mainClass = bytes.cString(data, data + vectorLength).substringBefore(' ')
                name in COUNTERS && vectorLength == 0 && buffer.get(offset + ENTRY_TYPE) == TYPE_LONG ->
                    longs[name] = buffer.getLong(data)
            }
            offset += length
        }
        mainClass?.let { Counters(it, longs) }
    }.getOrNull()

    private fun ByteArray.cString(start: Int, limit: Int): String {
        var end = start
        while (end < limit && this[end] != 0.toByte()) end++
        return String(this, start, end - start, Charsets.UTF_8)
    }

    const val HRT_FREQUENCY = "sun.os.hrt.frequency"
    const val VM_BEGIN_TIME = "sun.rt.createVmBeginTime"

    /** `jstat` size columns and their counters; like `jstat`, a missing counter means no column. */
    val KB_COLUMNS: Map<String, String> = mapOf(
        "EC" to "sun.gc.generation.0.space.0.capacity",
        "EU" to "sun.gc.generation.0.space.0.used",
        "S0C" to "sun.gc.generation.0.space.1.capacity",
        "S0U" to "sun.gc.generation.0.space.1.used",
        "S1C" to "sun.gc.generation.0.space.2.capacity",
        "S1U" to "sun.gc.generation.0.space.2.used",
        "OC" to "sun.gc.generation.1.space.0.capacity",
        "OU" to "sun.gc.generation.1.space.0.used",
        "NGCMX" to "sun.gc.generation.0.maxCapacity",
        "OGCMX" to "sun.gc.generation.1.maxCapacity",
    )

    /** Young, full and concurrent collector time in ticks; `jstat`'s `GCT` is the sum of those present. */
    val GC_TIMES: List<String> = (0..2).map { "sun.gc.collector.$it.time" }

    private const val JAVA_COMMAND = "sun.rt.javaCommand"
    private val COUNTERS: Set<String> = KB_COLUMNS.values.toSet() + GC_TIMES + HRT_FREQUENCY + VM_BEGIN_TIME

    /** HotSpot's default is 32 KB; `-XX:PerfDataMemorySize` can raise it. */
    private const val MAX_FILE_BYTES = 1 shl 20

    // Prologue and entry layout, from HotSpot's perfMemory.hpp.
    private const val MAGIC = 0xcafec0c0.toInt()
    private const val BYTE_ORDER_OFFSET = 4
    private const val MAJOR_VERSION_OFFSET = 5
    private const val ACCESSIBLE_OFFSET = 7
    private const val ENTRY_OFFSET_OFFSET = 24
    private const val ENTRY_COUNT_OFFSET = 28
    private const val SUPPORTED_MAJOR: Byte = 2
    private const val ENTRY_NAME = 4
    private const val ENTRY_VECTOR_LENGTH = 8
    private const val ENTRY_TYPE = 12
    private const val ENTRY_DATA = 16
    private const val TYPE_LONG = 'J'.code.toByte()
}
