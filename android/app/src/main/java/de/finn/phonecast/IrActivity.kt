package de.finn.phonecast

import android.app.*
import android.content.*
import android.hardware.usb.UsbManager
import android.os.*
import android.widget.TextView
import kotlin.concurrent.thread

class IrActivity : Activity() {
    private val usb by lazy { getSystemService(UsbManager::class.java) }
    private lateinit var status: TextView
    private var busy = false
    private val permission = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (IrUsb.find(usb)?.let { usb.hasPermission(it) } == true) send(null)
            else status.text = tr("USB access denied")
        }
    }

    private fun send(key: String?) {
        if (busy) return
        val device = IrUsb.find(usb)
        if (device == null) {
            val ids = usb.deviceList.values.joinToString { "%04X:%04X".format(it.vendorId, it.productId) }
            status.text = tr("Connect OCRustar USB-C") + " " + ids
            return
        }
        if (!usb.hasPermission(device)) {
            status.text = tr("Allow USB access first")
            usb.requestPermission(device, PendingIntent.getBroadcast(this, 0,
                Intent("$packageName.IR_USB").setPackage(packageName), PendingIntent.FLAG_IMMUTABLE))
            return
        }
        busy = true
        status.text = "…"
        thread {
            val result = try { IrUsb.send(usb, key) } catch (e: Exception) { e.message ?: "USB error" }
            runOnUiThread { busy = false; status.text = tr(result) }
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val filter = IntentFilter("$packageName.IR_USB")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(permission, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(permission, filter)
        val u = Ui(this)
        status = u.label("Connect OCRustar USB-C")
        val service = Intent(this, IrService::class.java)
        val info = u.hint("")
        val share = u.primary("Start private remote") {
            if (IrService.link != null) stopService(service)
            else if (IrUsb.find(usb)?.let { usb.hasPermission(it) } == true) startForegroundService(service)
            else send(null)
        }
        val copy = u.tonal("Copy private link") {
            IrService.link?.let {
                val clip = ClipData.newPlainText("PhoneCast IR", it)
                clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            }
        }
        info.post(object : Runnable {
            override fun run() {
                if (isDestroyed) return
                val active = IrService.link != null
                u.gone(copy, !active)
                share.text = tr(if (active) "Stop private remote" else "Start private remote")
                info.text = tr(if (active) "Open the private link on your phone or Mac. Stop to revoke it."
                    else IrService.issue ?: "Connect both devices to Tailscale. Sharing keeps this phone awake.")
                info.postDelayed(this, 750)
            }
        })
        fun button(label: String, key: String) = label to { send(key) }
        val page = u.page("Epson",
            u.card(status, u.tonal("Check USB") { send(null) },
                u.grid(3, button("Power","power"), button("Source","source"), button("HDMI","hdmi"),
                    button("Menu","menu"), button("↑","up"), button("Esc","esc"),
                    button("←","left"), button("OK","ok"), button("→","right"),
                    button("Freeze","freeze"), button("↓","down"), button("A/V mute","mute")),
                u.grid(2, button("Vol −","volDown"), button("Vol +","volUp"),
                    button("Zoom −","zoomOut"), button("Zoom +","zoomIn"))),
            u.card(u.title("Tailscale"), info, share, copy),
            u.quiet("Back") { finish() })
        if (!u.dark) {
            val light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.decorView.windowInsetsController?.setSystemBarsAppearance(light, light)
        }
        page.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or
                android.view.WindowInsets.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(page)
    }
    override fun onDestroy() {
        unregisterReceiver(permission)
        super.onDestroy()
    }
}
