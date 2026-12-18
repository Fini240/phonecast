package de.finn.phonecast

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class IrLibraryTest {
    private val catalog = IrLibrary { File("src/main/assets", it).inputStream() }

    @Test fun everyProfileLoads() {
        val categories = mutableSetOf<String>()
        val ids = mutableSetOf<String>()
        for (row in catalog.index.lines()) {
            val (id, category, name, size) = row.split('\t')
            assertTrue(ids.add(id))
            assertTrue(name.isNotBlank())
            categories.add(category)
            val labels = catalog.labels(id)!!.lines()
            assertEquals(size.toInt(), labels.size)
            for (i in labels.indices) {
                val signal = catalog.signal("$id/$i")!!
                assertTrue(signal.hz in 25000..60000)
                assertTrue(signal.pulses.isNotEmpty())
            }
            assertNull(catalog.signal("$id/${labels.size}"))
        }
        assertTrue(ids.size >= 8800)
        assertTrue(categories.containsAll(listOf("TV", "Air conditioners", "Projectors", "Set-top boxes",
            "Streaming boxes", "DVD", "Receivers & amps", "Fans", "Soundbars", "LED lights")))
        assertNull(catalog.signal("../0"))
        assertNull(catalog.labels("unknown"))
    }

    @Test fun samsungPowerMatchesDesktopEncoder() {
        val signal = catalog.signal("0fb3b3db985a/0")!!
        fun packet(d226: Boolean) = Epson.frames(signal.pulses.map { it.toInt() and 255 }, signal.hz, d226)
            .flatMap { it.toList() }.joinToString("") { "%02x".format(it) }
        assertEquals("ffffffffd6ef09ff0b22672222ffffff94239423010101000000000001010100000000000001000000000000010001010101010122b0e702", packet(false))
        assertEquals("ffffffffd6ef09fff3000a00001201000e020001220004230002670001940002b00001e70001ff000302ed7bb3337edfaa0540404aaaeff4f8", packet(true))
    }
}
