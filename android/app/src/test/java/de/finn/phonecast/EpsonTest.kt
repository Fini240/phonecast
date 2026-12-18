package de.finn.phonecast

import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class EpsonTest {
    @Test fun supportedUsbProducts() {
        for (pid in listOf(0x0195, 0x02aa, 0x0134)) assertTrue(IrUsb.supports(0x045c, pid))
        assertFalse(IrUsb.supports(0x045d, 0x0195))
        assertFalse(IrUsb.supports(0x045c, 0xffff))
    }

    @Test fun stableUpdateAfterPreview() {
        assertTrue(Updates.newer("0.19.1", "0.18.1"))
        assertTrue(Updates.newer("0.19.1", "0.19.0"))
        assertFalse(Updates.newer("0.19.1", "0.19.1"))
    }

    @Test fun necPower() {
        val raw = Epson.pulses("power")
        assertEquals(listOf(35,106,35,35,255,255,255,168,70,148,35), raw.take(11))
        assertEquals(listOf(35,192,184,2), raw.takeLast(4))
        val bytes = raw.drop(11).dropLast(4).chunked(8).map { bits ->
            bits.mapIndexed { i, bit -> bit shl i }.sum()
        }
        assertEquals(listOf(0x83,0x55,0x90,0x6f), bytes)
        assertEquals(listOf(255,255,255,255,214,239,9,255,11) + raw,
            Epson.frames("power", false).single().map { it.toInt() and 255 })
    }

    @Test fun framing() {
        assertEquals(16, Epson.commands.values.distinct().size)
        // Independent reference vectors from deadboy18/Ocrustar-USB-IR encode_ir.
        fun packet(key: String) = Epson.frames(key, true).single().joinToString("") { "%02x".format(it) }
        val prefix = "ffffffffd6ef09ff33000b00001101000f0200012300054600016a0001940001" +
            "a80001b80001c00001ff000300fcfff777ae71f40a49"
        assertEquals(prefix + "022aa53f2ef8", packet("power"))
        assertEquals(prefix + "128a453f2ef8", packet("menu"))
        assertEquals(16, Epson.commands.keys.map(::packet).distinct().size)
    }

    @Test fun privateCommandsOnly() {
        val sent = mutableListOf<String>()
        val api = IrHttp("host:8794", "secret", "page") { sent.add(it); "sent" }
        fun call(request: String, key: String = "secret", origin: String = "http://host:8794") =
            ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { listener ->
                val worker = thread { listener.accept().use { api.serve(it) } }
                Socket("127.0.0.1", listener.localPort).use { client ->
                    client.soTimeout = 3000
                    client.getOutputStream().write(("$request HTTP/1.1\r\nHost: host:8794\r\n" +
                        "Origin: $origin\r\nX-PhoneCast: $key\r\n\r\n").toByteArray())
                    client.getInputStream().bufferedReader().readText().also { worker.join() }
                }
            }
        assertTrue(call("GET /").endsWith("page"))
        assertTrue(call("POST /power", "expired").contains("403 Forbidden"))
        assertTrue(call("POST /power", origin = "http://elsewhere").contains("403 Forbidden"))
        assertTrue(call("GET /power").contains("404 Not Found"))
        assertTrue(call("POST /unknown").contains("404 Not Found"))
        assertTrue(call("POST /menu").endsWith("sent"))
        assertEquals(listOf("menu"), sent)
    }
}
