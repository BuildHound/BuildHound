package dev.buildhound.gradle

import dev.buildhound.commons.payload.ProcessRole
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Reads the counters a HotSpot JVM publishes in `<tmp>/hsperfdata_<user>/<pid>` (plan 118), the file
 * behind `jps` and `jstat`. Reading it in-process avoids starting a JVM for each of those tools.
 *
 * The file also holds JVM arguments and system properties, which can contain secrets. Only [COUNTERS]
 * and a role derived from the main class leave the parser; no text from the file does.
 *
 * The layout (version 2.0) is a HotSpot detail, not a specification: every entry must lie inside the
 * used part of the file and its name and value inside the entry, or the result is null. That also keeps
 * parsing linear in the file size.
 */
internal object HsPerfData {

    /** The subset of one JVM's counters the process probe uses. */
    data class Counters(val role: ProcessRole?, val longs: Map<String, Long>)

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
        val used = buffer.getInt(USED_OFFSET)
        val entries = buffer.getInt(ENTRY_COUNT_OFFSET)
        var offset = buffer.getInt(ENTRY_OFFSET_OFFSET)
        require(used <= bytes.size && offset >= PROLOGUE_BYTES && entries > 0)
        val longs = HashMap<String, Long>()
        var role: ProcessRole? = null
        repeat(entries) {
            val entry = Entry(buffer, offset, used)
            val name = entry.text(ENTRY_NAME)
            when {
                // The first word is the main class or a JAR path; its arguments are never decoded.
                name == JAVA_COMMAND -> role = probedJvmRole(entry.text(ENTRY_DATA, delimiter = ' '))
                name in COUNTERS && entry.isLong -> longs[name] = entry.long()
            }
            offset += entry.length
        }
        Counters(role, longs)
    }.getOrNull()

    /** One entry; creating it or reading from it throws when a range leaves the entry. */
    private class Entry(private val buffer: ByteBuffer, private val start: Int, used: Int) {
        val length: Int = buffer.getInt(start)

        init {
            // Subtracting, so a huge length cannot overflow past the check.
            require(length >= ENTRY_HEADER_BYTES && length <= used - start)
            relative(ENTRY_DATA, 1) // checked for counters that are not kept, too
        }

        val isLong: Boolean
            get() = buffer.getInt(start + ENTRY_VECTOR_LENGTH) == 0 && buffer.get(start + ENTRY_TYPE) == TYPE_LONG

        fun long(): Long = buffer.getLong(start + relative(ENTRY_DATA, Long.SIZE_BYTES))

        fun text(field: Int, delimiter: Char = NUL): String {
            val from = start + relative(field, 1)
            var end = from
            while (end < start + length && buffer.get(end) != NUL.code.toByte() &&
                buffer.get(end) != delimiter.code.toByte()
            ) {
                end++
            }
            return String(buffer.array(), from, end - from, Charsets.UTF_8)
        }

        /** The entry-relative offset stored in [field], with [size] bytes after it inside this entry. */
        private fun relative(field: Int, size: Int): Int =
            buffer.getInt(start + field).also { require(it >= ENTRY_HEADER_BYTES && it <= length - size) }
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
    private const val USED_OFFSET = 8
    private const val ENTRY_OFFSET_OFFSET = 24
    private const val ENTRY_COUNT_OFFSET = 28
    private const val PROLOGUE_BYTES = 32
    private const val SUPPORTED_MAJOR: Byte = 2
    private const val ENTRY_HEADER_BYTES = 20
    private const val ENTRY_NAME = 4
    private const val ENTRY_VECTOR_LENGTH = 8
    private const val ENTRY_TYPE = 12
    private const val ENTRY_DATA = 16
    private const val TYPE_LONG = 'J'.code.toByte()
    private const val NUL = '\u0000'
}
