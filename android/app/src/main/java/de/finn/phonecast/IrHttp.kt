package de.finn.phonecast

import java.io.InputStream
import java.net.Socket
import java.security.MessageDigest

internal class IrHttp(private val host: String, private val secret: String,
                      private val page: String, private val transmit: (String) -> String) {
    private fun line(input: InputStream): String {
        val text = StringBuilder()
        while (text.length < 2048) {
            val b = input.read()
            if (b == 13 && input.read() == 10) return text.toString()
            require(b in 32..126)
            text.append(b.toChar())
        }
        error("Header too long")
    }

    fun serve(socket: Socket) {
        socket.soTimeout = 2000
        val input = socket.getInputStream().buffered()
        val request = line(input)
        val headers = mutableMapOf<String, String>()
        while (true) {
            val row = line(input)
            if (row.isEmpty()) break
            val name = row.substringBefore(':').lowercase()
            require(headers.size < 48 && name !in headers)
            headers[name] = row.substringAfter(':').trim()
        }
        fun reply(code: String, body: String, type: String = "text/plain") {
            val data = body.toByteArray()
            val head = "HTTP/1.1 $code\r\nConnection: close\r\nCache-Control: no-store\r\n" +
                "Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'\r\n" +
                "Referrer-Policy: no-referrer\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${data.size}\r\n\r\n"
            socket.getOutputStream().write(head.toByteArray() + data)
        }
        if (headers["host"] != host) return reply("403 Forbidden", "Wrong host")
        if (request == "GET / HTTP/1.1") return reply("200 OK", page, "text/html")
        if (headers["origin"] != "http://$host" || !MessageDigest.isEqual(
                headers["x-phonecast"].orEmpty().toByteArray(), secret.toByteArray()))
            return reply("403 Forbidden", "Open the current private link")
        val key = Regex("POST /([A-Za-z]+) HTTP/1[.]1").matchEntire(request)?.groupValues?.get(1)
        if (key == null || key !in Epson.commands) return reply("404 Not Found", "Unknown command")
        val result = try { transmit(key) } catch (e: Exception) {
            return reply("503 Unavailable", e.message ?: "Check USB")
        }
        reply("200 OK", result)
    }
}
