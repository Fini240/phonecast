package de.finn.phonecast.quest

import android.os.Build
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.cert.X509Certificate
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * The phone's link (HubService, TLS 1.3 on 27185). Login like the Windows app's HubLink: HELLO json
 * {name, os: "quest", pin}. The phone's certificate is remembered on the first login and from then on
 * only that phone is accepted (the PIN alone can't be used by a fake phone to read ours).
 */
class HubLink(private val host: String, private val port: Int, private val pin: String, private val pinnedFp: String?) {
    var onPacket: ((Int, ByteArray) -> Unit)? = null
    /** ok, reason ("pin", "locked", "key" = another phone, or an error); fingerprint, HELLO_OK json */
    var onLogin: ((Boolean, String, String?, JSONObject?) -> Unit)? = null
    var onClosed: ((String) -> Unit)? = null

    @Volatile private var closed = false
    private var socket: SSLSocket? = null
    private var out: OutputStream? = null
    private val ctrl = LinkedBlockingQueue<ByteArray>()
    private val bulkQ = ArrayBlockingQueue<ByteArray>(6)
    @Volatile var rtt = -1; private set
    @Volatile private var seenFp: String? = null

    fun start() = Thread({ run() }, "hub").start()

    private fun run() {
        try {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>, a: String?) {
                    val fp = Crypto.sha256Hex(chain[0].encoded)
                    seenFp = fp
                    if (pinnedFp != null && pinnedFp != fp) throw java.security.cert.CertificateException("not the paired phone")
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
            val raw = Socket().apply { tcpNoDelay = true; connect(InetSocketAddress(host, this@HubLink.port), 5000) }
            val s = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
            socket = s
            try { s.startHandshake() } catch (e: Exception) {
                if (pinnedFp != null && seenFp != null && seenFp != pinnedFp) { onLogin?.invoke(false, "key", seenFp, null); finish("another phone"); return }
                throw e
            }
            out = s.outputStream.buffered(256 * 1024)
            Thread({ writeLoop() }, "hub-write").start()
            val input = DataInputStream(s.inputStream.buffered(64 * 1024))
            s.soTimeout = 1500
            try { read(input) } catch (_: IOException) { null }   // NONCE (only used for QR logins)
            s.soTimeout = 15_000
            val name = Build.MODEL.let { if (it.startsWith("Quest")) "Meta $it" else it }   // "Meta Quest 3"
            control(HubP.HELLO, JSONObject().put("name", name).put("os", "quest").put("pin", pin).toString().toByteArray())
            while (!closed) {
                val (t, p) = read(input)
                when (t) {
                    HubP.HELLO_BAD -> { onLogin?.invoke(false, String(p).ifEmpty { "pin" }, seenFp, null); finish("refused"); return }
                    HubP.HELLO_OK -> {
                        val o = try { JSONObject(String(p)) } catch (_: Exception) { JSONObject() }
                        onLogin?.invoke(true, "", seenFp, o)
                        Thread({ pingLoop() }, "hub-ping").start()
                    }
                    HubP.PING -> control(HubP.PONG, p)
                    HubP.PONG -> if (p.size >= 8) rtt = (System.currentTimeMillis() - ByteBuffer.wrap(p).long).toInt()
                    else -> onPacket?.invoke(t, p)
                }
            }
        } catch (e: Exception) {
            finish(if (closed) "closed" else e.message ?: e.toString())
        }
    }

    private fun read(input: DataInputStream): Pair<Int, ByteArray> {
        val t = input.readUnsignedByte()
        val len = input.readInt()
        if (len < 0 || len > (64 shl 20)) throw IOException("bad length")
        val b = ByteArray(len); input.readFully(b)
        return t to b
    }

    private fun pingLoop() {
        while (!closed) {
            control(HubP.PING, ByteBuffer.allocate(8).putLong(System.currentTimeMillis()).array())
            Thread.sleep(1000)
        }
    }

    private fun frame(type: Int, p: ByteArray) = ByteBuffer.allocate(5 + p.size).put(type.toByte()).putInt(p.size).put(p).array()

    /** Packets still waiting to be written (the headset's view skips frames when this grows). */
    fun backlog() = ctrl.size
    fun control(type: Int, p: ByteArray = ByteArray(0)) { if (!closed) ctrl.offer(frame(type, p)) }
    fun json(type: Int, o: JSONObject) = control(type, o.toString().toByteArray())

    /** File chunks: blocks while 6 are waiting, so notifications never queue behind a big upload. */
    fun bulk(type: Int, p: ByteArray) {
        val f = frame(type, p)
        while (!closed) if (bulkQ.offer(f, 200, TimeUnit.MILLISECONDS)) return
        throw IOException("closed")
    }

    private fun writeLoop() {
        try {
            val o = out ?: return
            while (!closed) {
                var f = ctrl.poll() ?: bulkQ.poll() ?: ctrl.poll(20, TimeUnit.MILLISECONDS)
                while (f != null) {
                    o.write(f)
                    f = ctrl.poll() ?: if (ctrl.isEmpty()) bulkQ.poll() else null
                }
                o.flush()
            }
        } catch (e: Exception) { finish("write error") }
    }

    fun close() = finish("closed")

    private fun finish(why: String) {
        if (closed) return
        closed = true
        try { socket?.close() } catch (_: Exception) {}
        onClosed?.invoke(why)
    }
}
