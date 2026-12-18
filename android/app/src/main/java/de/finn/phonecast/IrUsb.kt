package de.finn.phonecast

import android.hardware.usb.*

internal object IrUsb {
    fun supports(vendor: Int, product: Int) =
        vendor == 0x045c && product in listOf(0x0195, 0x02aa, 0x0134)

    fun find(manager: UsbManager) = manager.deviceList.values.firstOrNull {
        supports(it.vendorId, it.productId)
    }

    @Volatile private var catalog: IrLibrary? = null
    @Synchronized fun library(assets: android.content.res.AssetManager): IrLibrary =
        catalog ?: IrLibrary { assets.open(it) }.also { catalog = it }

    @Synchronized
    fun send(manager: UsbManager, key: String?): String {
        val signal = if (key == null || key in Epson.commands) null
            else catalog?.signal(key) ?: error("Unknown command")
        val device = find(manager) ?: error("Connect OCRustar USB-C")
        check(manager.hasPermission(device)) { "Allow USB access first" }
        val connection = manager.openDevice(device) ?: error("USB unavailable")
        try {
            for (i in 0 until device.interfaceCount) {
                val face = device.getInterface(i)
                fun endpoint(direction: Int) = (0 until face.endpointCount).map(face::getEndpoint)
                    .firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == direction }
                val input = endpoint(UsbConstants.USB_DIR_IN) ?: continue
                val output = endpoint(UsbConstants.USB_DIR_OUT) ?: continue
                check(connection.claimInterface(face, true)) { "USB busy" }
                val buf = ByteArray(maxOf(64, input.maxPacketSize))
                fun read(ms: Int) = connection.bulkTransfer(input, buf, buf.size, ms)
                fun write(bytes: ByteArray) {
                    check(connection.bulkTransfer(output, bytes, bytes.size, 500) == bytes.size) { "USB write failed" }
                }
                fun token(n: Int) = ByteArray(4) { n.toByte() }
                read(15)
                val hello = token(0xfc)
                check((1..3).any {
                    write(hello)
                    read(350) >= 6 && buf.copyOf(4).contentEquals(hello)
                }) { "No OCRustar handshake" }
                val type = when (val id = (buf[4].toInt() and 255) * 256 + (buf[5].toInt() and 255)) {
                    0x02aa -> "D226"
                    0x7001 -> "D552"
                    else -> error("Unknown USB reply %04X".format(id))
                }
                write(token(0xfa))
                Thread.sleep(50)
                if (key == null) return "OCRustar $type"
                val frames = if (signal == null) Epson.frames(key, type == "D226")
                    else Epson.frames(signal.pulses.map { it.toInt() and 255 }, signal.hz, type == "D226")
                frames.forEach {
                    write(it)
                    Thread.sleep(2)
                }
                // Never retry an unacknowledged toggle.
                return if (read(450) >= 4 && buf.copyOf(4).contentEquals(token(255)))
                    "USB acknowledged" else "USB written, no acknowledgement"
            }
            error("USB bulk endpoints missing")
        } finally {
            connection.close()
        }
    }
}
