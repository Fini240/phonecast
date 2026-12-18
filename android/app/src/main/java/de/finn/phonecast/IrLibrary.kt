package de.finn.phonecast

import java.io.DataInputStream
import java.io.InputStream
import java.util.zip.InflaterInputStream

internal class IrSignal(val hz: Int, val pulses: ByteArray)

/** Read only one model's compressed button table at a time. Client requests
 * select a packaged command by ID, never a file path or a raw waveform. */
internal class IrLibrary(private val open: (String) -> InputStream) {
    private class Entry(val count: Int, val offset: Long, val length: Int)
    private class Key(val name: String, val variants: List<IrSignal>)

    private val entries by lazy {
        open("library.tsv").bufferedReader().useLines { rows ->
            rows.associate { line ->
                val f = line.split('\t')
                f[0] to Entry(f[3].toInt(), f[4].toLong(), f[5].toInt())
            }
        }
    }
    val index by lazy {
        open("library.tsv").bufferedReader().useLines { rows ->
            rows.joinToString("\n") { it.substringBeforeLast('\t').substringBeforeLast('\t') }
        }
    }

    private var cachedId: String? = null
    private var cached = emptyList<Key>()
    private val toggles = mutableSetOf<String>()

    @Synchronized private fun keys(id: String): List<Key> {
        if (cachedId == id) return cached
        val entry = entries[id] ?: return emptyList()
        val block = ByteArray(entry.length)
        DataInputStream(open("library.irpack")).use { stream ->
            var remaining = entry.offset
            while (remaining > 0) {
                val n = stream.skip(remaining)
                check(n > 0)
                remaining -= n
            }
            stream.readFully(block)
        }
        cached = DataInputStream(InflaterInputStream(block.inputStream())).use { input ->
            fun bytes() = ByteArray(input.readUnsignedShort()).also { input.readFully(it) }
            List(entry.count) {
                val name = String(bytes(), Charsets.UTF_8)
                Key(name, List(input.readUnsignedByte()) { IrSignal(input.readUnsignedShort(), bytes()) })
            }
        }
        cachedId = id
        return cached
    }

    fun labels(id: String): String? = keys(id).takeIf { it.isNotEmpty() }?.joinToString("\n") { it.name }

    @Synchronized fun signal(path: String): IrSignal? {
        val id = path.substringBefore('/')
        val number = path.substringAfter('/', "").toIntOrNull() ?: return null
        val variants = keys(id).getOrNull(number)?.variants ?: return null
        if (variants.size == 1 || toggles.add(id)) return variants.first()
        toggles.remove(id)
        return variants.last()
    }
}
