package de.finn.phonecast

import android.app.*
import android.content.Intent
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import java.net.*
import java.security.SecureRandom
import kotlin.concurrent.thread

class IrService : Service() {
    companion object {
        @Volatile var link: String? = null
            private set
        @Volatile var issue: String? = null
            private set
    }
    private val listener = ServerSocket()
    private var lock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?) = null
    override fun onCreate() {
        super.onCreate()
        issue = null
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("ir", "IR remote", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, IrActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        startForeground(8271, Notification.Builder(this, "ir").setSmallIcon(R.drawable.ic_stat_phonecast)
            .setContentTitle("PhoneCast · IR").setContentText(tr("Tap to manage IR access"))
            .setContentIntent(open).setOngoing(true).build())
        thread(name = "IR remote") {
            try {
                val cm = getSystemService(ConnectivityManager::class.java)
                val vpn = cm.activeNetwork
                check(cm.getNetworkCapabilities(vpn)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
                    { "Connect Tailscale first" }
                val ip = cm.getLinkProperties(vpn)?.linkAddresses?.map { it.address }
                    ?.firstOrNull { it is Inet4Address && it.address[0].toInt() == 100 &&
                        it.address[1].toInt() in 64..127 } ?: error("No Tailscale IPv4 address")
                val host = "${ip.hostAddress}:8794"
                val token = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
                val api = IrHttp(host, token, assets.open("remote.html").bufferedReader().use { it.readText() },
                    IrUsb.library(assets)) {
                    check(!listener.isClosed) { "Remote stopped" }
                    IrUsb.send(getSystemService(UsbManager::class.java), it)
                }
                listener.bind(InetSocketAddress(ip, 8794))
                listener.soTimeout = 3000
                synchronized(listener) {
                    if (listener.isClosed) return@thread
                    lock = getSystemService(PowerManager::class.java)
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneCast:IR").apply { acquire() }
                    link = "http://$host/#$token"
                }
                while (!listener.isClosed) {
                    check(cm.getLinkProperties(vpn)?.linkAddresses?.any { it.address == ip } == true)
                        { "Reconnect Tailscale and restart sharing" }
                    val peer = try { listener.accept() } catch (_: SocketTimeoutException) { continue }
                    peer.use { runCatching { api.serve(it) } }
                }
            } catch (e: Exception) {
                if (!listener.isClosed) {
                    issue = e.message ?: "Remote unavailable"
                    stopSelf()
                }
            }
        }
    }

    override fun onDestroy() {
        synchronized(listener) {
            listener.close()
            link = null
            lock?.release()
        }
        super.onDestroy()
    }
}
