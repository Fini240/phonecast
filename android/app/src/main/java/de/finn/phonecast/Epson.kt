package de.finn.phonecast

import java.util.PriorityQueue

/** Epson EB series NECext. See README for code and USB protocol references. */
internal object Epson {
    val commands = mapOf(
        "power" to 0x90, "source" to 0x8c, "hdmi" to 0x70,
        "up" to 0xb0, "right" to 0xb1, "down" to 0xb2, "left" to 0xb3,
        "ok" to 0x85, "menu" to 0x9a, "esc" to 0x84,
        "volUp" to 0x98, "volDown" to 0x99, "mute" to 0x93,
        "zoomIn" to 0x88, "zoomOut" to 0x89, "freeze" to 0x92
    )

    // NEC has a fixed two-entry pulse dictionary. Short durations use 16 µs
    // ticks, long durations use raw µs in little-endian base 128.
    fun pulses(key: String) = buildList {
        fun duration(us: Int) {
            var n = if (us <= 2032) (us + 8) / 16 else us
            while (n >= 128) {
                add(((n and 127) or 128).coerceAtMost(254))
                n = n ushr 7
            }
            add(n)
        }
        duration(560); duration(1690)
        duration(560); duration(560)
        repeat(3) { add(255) }
        duration(9000); duration(4500)
        val cmd = commands.getValue(key)
        for (byte in listOf(0x83, 0x55, cmd, cmd xor 255))
            repeat(8) { add((byte ushr it) and 1) }
        duration(560); duration(40000)
    }

    private class Node(val count: Int, val symbols: List<Int>)

    private fun huffman(data: List<Int>) = buildList {
        val counts = data.groupingBy { it }.eachCount().toSortedMap()
        val queue = PriorityQueue(compareBy<Node> { it.count })
        val codes = Array(256) { "" }
        // Firmware reconstructs the tree using Java heap tie ordering.
        add(counts.size ushr 8); add(counts.size and 255)
        counts.forEach { (symbol, weight) ->
            add(symbol); add(weight ushr 8); add(weight and 255)
            queue.add(Node(weight, listOf(symbol)))
        }
        while (queue.size > 1) {
            val a = queue.remove()
            val b = queue.remove()
            a.symbols.forEach { codes[it] = "0" + codes[it] }
            b.symbols.forEach { codes[it] = "1" + codes[it] }
            queue.add(Node(a.count + b.count, a.symbols + b.symbols))
        }
        val bits = data.joinToString("") { codes[it] }
        add((8 - bits.length % 8) % 8)
        bits.chunked(8).forEach { add(it.padEnd(8, '0').toInt(2)) }
    }

    fun frames(key: String, d226: Boolean) = frames(pulses(key), 38000, d226)

    fun frames(raw: List<Int>, hz: Int, d226: Boolean): List<ByteArray> {
        val data = if (d226) huffman(raw) else raw
        fun field(n: Int) = Integer.reverse(n.inv()) ushr 24
        val f = hz + 0x7ffff
        val header = listOf(255,255,255,255, field(f ushr 8), field(f ushr 16),
            field(f), field(data.size ushr 8), field(data.size))
        return (header + data).chunked(62).map { part ->
            val sum = part.sum()
            val check = field((sum and 240) or ((sum ushr 8) and 15))
            ByteArray(if (part.size == 62) 63 else part.size) { part.getOrElse(it) { check }.toByte() }
        }
    }
}
