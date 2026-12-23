package de.finn.phonecast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.os.StatFs
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal fun matchesRecipient(os: String, name: String, targetOs: String?, targetName: String?) =
    (targetOs == null && targetName == null) || (os == targetOs && name == targetName)

/**
 * The hub: an always-on connection to the Mac, separate from screen sharing.
 * Carries notifications, files, clipboard, device status, "cast now" signals and the
 * Mac's screen + input (phone controls the Mac).
 *
 * Both directions: [u8 type][u32 length][payload], big-endian. The Mac connects and sends
 * HELLO with the same PIN as screen sharing; nothing else is accepted before it matches.
 */
object HubProto {
    const val PORT = 27185
    const val SERVICE_TYPE = "_phonecasthub._tcp"

    const val HELLO = 1          // mac->phone: json {name, os?, pin?, qr?, proof?} (qr = QR pairing id, see Auth; os "windows" for the PC)
    const val HELLO_OK = 2       // phone->mac: json {name, fileAck?}
    const val HELLO_BAD = 3
    const val PING = 4           // either way, echoed as PONG
    const val PONG = 5
    const val STATUS = 6         // json, both ways
    const val NONCE = 7          // phone->mac, first packet: 16 random bytes for the QR proofs (Auth)

    const val NOTIF = 10         // phone->mac json
    const val NOTIF_GONE = 11    // phone->mac utf8 key
    const val NOTIF_ACTION = 12  // mac->phone json {key, action: reply|dismiss|open, text}

    const val FILE_BEGIN = 20    // json {id, name, size, req, kind?, dir?, clip?}
    const val FILE_DATA = 21     // u32 id, bytes
    const val FILE_END = 22      // u32 id
    const val FILE_CANCEL = 23   // u32 id (sender -> receiver: abort)
    // only to a peer that said "fileAck": true (a computer in HELLO, the phone in HELLO_OK); see FileXfer
    const val FILE_STOP = 24     // u32 id (receiver -> sender: stop sending that file; the sender answers FILE_CANCEL)
    const val FILE_RESULT = 25   // json {id, ok, got, error?} (receiver -> sender: after FILE_END, or when it failed)

    const val CLIP = 30          // utf8 text (lands on the other side's clipboard)

    const val CAST_READY = 40    // phone->mac: sharing started, connect the viewer now
    const val CAST_STOPPED = 41  // phone->mac
    const val CAST_REQUEST = 42  // mac->phone: please start sharing
    const val CAST_FORGET = 43   // mac->phone: the mirror window was closed, don't carry on after an unlock

    const val SCREEN_START = 50  // phone->mac: u16 long side, u8 Mbit/s
    const val SCREEN_STOP = 51   // phone->mac
    const val SCREEN_FORMAT = 52 // mac->phone: u32 w, u32 h
    const val SCREEN_CONFIG = 53 // mac->phone: SPS/PPS Annex B
    const val SCREEN_FRAME = 54  // mac->phone: u8 keyframe, Annex B access unit
    const val SCREEN_KEY = 55    // phone->mac: send a keyframe
    const val SCREEN_DENIED = 56 // mac->phone: utf8 reason (permissions missing)
    // the viewer draws the pointer itself (SCREEN_START byte 4 bit 0, a headset): the video leaves it out
    const val SCREEN_CURSOR = 57     // mac->viewer: u16 x, u16 y (0..65535), u8 1 = on the screen
    const val SCREEN_CURSOR_IMG = 58 // mac->viewer: u16 hot x, u16 hot y (PNG pixels), PNG at the video's scale

    // a Meta Quest's view on a computer, passed through the phone (Quest -> phone: first byte 0 = Mac, 1 = PC)
    const val VIEW_START = 90    // computer->quest: show me the headset
    const val VIEW_STOP = 91     // both ways
    const val VIEW_FORMAT = 92   // quest->computer: u32 w, u32 h
    const val VIEW_CONFIG = 93   // quest->computer: SPS/PPS Annex B
    const val VIEW_FRAME = 94    // quest->computer: u8 keyframe, Annex B access unit
    const val VIEW_KEY = 95      // computer->quest: send a keyframe

    const val REQ = 70           // mac->phone json {id, m, p}: see Features
    const val RESP = 71          // phone->mac json {id, ok, data | error, message}
    const val EVENT = 72         // phone->mac json {e: "call", state, number, name}

    const val AGENT_REQ = 80     // phone->mac json {id, m, p}: AI agents on the Mac (Agents.kt / AgentHub.swift)
    const val AGENT_RESP = 81    // mac->phone json {id, ok, data | message}
    const val AGENT_EVENT = 82   // mac->phone json {e: hello|sessions|msgs|alert, ...}

    const val INPUT = 60         // phone->mac, first byte = INPUT_*
    const val MAC_ACTION = 61    // phone->mac utf8: volup voldown mute play next prev lock displaysleep screenshot
    const val POINTER = 62       // mac->phone: the Mac's pointer on this phone (Pointer.kt: u8 AT/HIDE/INPUT, ...)
    const val IN_MOVE = 0        // u16 x, u16 y (0..65535 of the Mac screen)
    const val IN_DOWN = 1        // u8 button (0 left, 1 right), u16 x, u16 y
    const val IN_UP = 2          // same
    const val IN_SCROLL = 3      // i16 dx, i16 dy (pixels)
    const val IN_TEXT = 4        // u8 mods, utf8
    const val IN_KEY = 5         // u16 mac keycode, u8 mods
    const val IN_REL = 6         // i16 dx, i16 dy (Mac points): trackpad move from where the cursor is
    const val IN_HERE = 7        // u8 button, u8 down: click where the cursor is (trackpad)

    const val MOD_CMD = 1; const val MOD_OPT = 2; const val MOD_CTRL = 4; const val MOD_SHIFT = 8
}

class HubService : Service() {

    companion object {
        private const val TAG = "PhoneCastHub"
        private const val NOTIF_ID = 2
        private const val HANDOFF_NOTIF = 8
        private const val CHANNEL = "hub"
        private const val CHANNEL_FILES = "files"
        private const val CHANNEL_CAST = "cast"
        private const val CHANNEL_HANDOFF = "macPage"
        const val ACTION_SEND_FILES = "de.finn.phonecast.SEND_FILES"
        const val ACTION_SEND_TEXT = "de.finn.phonecast.SEND_TEXT"
        const val EXTRA_URIS = "uris"
        const val EXTRA_TEXT = "text"
        const val ACTION_QUEUE_FILES = "de.finn.phonecast.QUEUE_FILES"
        const val EXTRA_PAIR = "pair"
        /** Optional receiver of ACTION_SEND_FILES / ACTION_SEND_TEXT (the Share sheet's choice); absent = the only computer. */
        const val EXTRA_OS = "os"
        const val EXTRA_NAME = "name"

        @Volatile var instance: HubService? = null
            private set

        /** Intent that queues [uris] offline for the QR-paired computer [pairId] (see [Outbox]); the URIs' read grant travels with it. */
        fun queueIntent(c: Context, uris: List<Uri>, pairId: String): Intent = Intent(c, HubService::class.java).apply {
            action = ACTION_QUEUE_FILES
            putExtra(EXTRA_PAIR, pairId)
            putParcelableArrayListExtra(EXTRA_URIS, ArrayList(uris))
            if (uris.isNotEmpty()) {
                clipData = android.content.ClipData.newRawUri("", uris[0]).also { cd -> uris.drop(1).forEach { cd.addItem(android.content.ClipData.Item(it)) } }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        /** Offline queue for one explicitly chosen QR-paired computer; copies in the background, toasts the result. */
        fun queue(c: Context, uris: List<Uri>, pairId: String) {
            try { c.startForegroundService(queueIntent(c, uris, pairId)) } catch (e: Exception) { Log.w(TAG, "can't queue", e) }
        }

        fun start(c: Context) {
            try { c.startForegroundService(Intent(c, HubService::class.java)) }
            catch (e: Exception) { Log.w(TAG, "can't start hub", e) }
        }
    }

    // A Mac and a Windows PC can be linked at the same time. The Mac tab talks to the Mac, the PC tab to the PC
    // (by os, "mac" or "windows"); Home shows one card per computer.
    private fun client(os: String): Client? = clients.firstOrNull { it.os == os }
    /** What that computer last told us about itself (and, for the Mac, the devices it watches). */
    fun statusOf(os: String, name: String? = null): JSONObject? = clients.firstOrNull { it.os == os && (name == null || it.name == name) }?.status
    fun nameOf(os: String): String? = client(os)?.name
    fun has(os: String): Boolean = client(os) != null
    /** The Mac's status (the Mac tab, devices). */
    val macStatus: JSONObject? get() = statusOf("mac")
    /** Every connected computer: (name, os). */
    val computers: List<Pair<String, String>> get() = clients.map { it.name to it.os }
    /** The Hermes dashboard address any linked computer told us about. */
    val dashboardBase: String? get() = clients.firstNotNullOfOrNull { c -> c.status?.optString("dashboard")?.takeIf { it.isNotEmpty() } }
    /** Buttons, input and the screen request go to one computer only. */
    fun sendTo(os: String, type: Int, payload: ByteArray = ByteArray(0)) { client(os)?.control(type, payload) }
    /** Every connected computer's name ("Finn's MacBook Air + Finn-Windows"), null when none. */
    val macName: String? get() = clients.map { it.name }.takeIf { it.isNotEmpty() }?.joinToString(" + ")
    val connected: Boolean get() = clients.isNotEmpty()
    @Volatile var transfer: String? = null   // "Sending photo.jpg 40 %" for the UI
        private set

    /** Last clipboard text that went either way (so an automatic copy isn't sent straight back). */
    @Volatile var lastClip: String? = null

    /** The activity showing the Mac's screen (gets SCREEN_* packets). */
    @Volatile var screenSink: ((Int, ByteArray) -> Unit)? = null

    /** Every connected computer (a Mac and a Windows PC can be linked at the same time). Things the
     *  phone announces (notifications, status, clipboard, events) go to all of them; answers to a
     *  request and the files it asked for go back to the one that asked ([origin]). */
    private val clients = java.util.concurrent.CopyOnWriteArrayList<Client>()
    /** The computer whose request this thread is answering (set by Features for its request thread). */
    val origin = ThreadLocal<Any?>()
    /** The computer showing its screen on this phone (SCREEN_* packets), if any. */
    @Volatile private var screenClient: Client? = null
    /** A Meta Quest (os "quest") watching a computer's screen through this phone: (quest, computer). */
    @Volatile private var screenRelay: kotlin.Pair<Client, Client>? = null
    @Volatile private var relayAwaitKey = false
    /** The computer watching the headset (VIEW_*), and whether its frames wait for a keyframe. */
    @Volatile private var viewRelay: Client? = null
    @Volatile private var viewAwaitKey = false
    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val fileIds = AtomicInteger(1)
    /** File sends (share, requested photos/files, screenshots, clipboard pictures): a few at a time, the rest wait. */
    private val xfer = java.util.concurrent.Executors.newFixedThreadPool(3) { r -> Thread(r, "hub-xfer") }
    /** Folders zipped for sending; one unique file per transfer, emptied at start. */
    private val zipDir get() = java.io.File(cacheDir, "send-zips")
    lateinit var features: Features
        private set
    private val smsCodes = SmsCodeObserver(this)
    lateinit var extras: Extras
        private set

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Connection to the Mac", NotificationManager.IMPORTANCE_MIN))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_FILES, "Files from the Mac", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_CAST, "Cast requests from the Mac", NotificationManager.IMPORTANCE_HIGH))
        // high: it pops up as a banner; one short buzz, no sound
        nm.createNotificationChannel(NotificationChannel(CHANNEL_HANDOFF, tr("Continue from the Mac"), NotificationManager.IMPORTANCE_HIGH).apply { setSound(null, null); enableVibration(true); vibrationPattern = longArrayOf(0, 60) })
        listOf("handoff", "handoffLive").forEach { nm.deleteNotificationChannel(it) }   // a channel can't be changed afterwards
        Dimmer.restoreLeftover(this)
        UpdatePrompt.startBackground(this)   // "Pockdoor X is available" as a notification, every 6 hours
    }

    /** A link from the Mac when no activity may be started from here: a heads-up to tap. */
    fun notifyLink(url: String) {
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(this, url.hashCode(), i, PendingIntent.FLAG_IMMUTABLE)
        getSystemService(NotificationManager::class.java).notify(url.hashCode(), Notification.Builder(this, CHANNEL_CAST)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(tr("Tab from the Mac"))
            .setContentText(url)
            .setContentIntent(pi).setAutoCancel(true).build())
    }

    /** The Mac was locked: the page it had open waits here until it's tapped, the Mac is unlocked, or half an hour passed. */
    fun offerPage(url: String, title: String) {
        val u = Uri.parse(url)
        require((u.scheme == "http" || u.scheme == "https") && !u.host.isNullOrEmpty()) { "only web links" }
        val host = u.host!!.removePrefix("www.")
        val pi = PendingIntent.getActivity(this, HANDOFF_NOTIF, Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun base() = Notification.Builder(this, CHANNEL_HANDOFF).setSmallIcon(R.drawable.ic_stat_phonecast)
            .setContentTitle(tr("Continue from the Mac"))
            // a "live update" (Android 16): status bar chip, lock screen and Samsung's Now Bar; must be ongoing
            .setOngoing(true).setShowWhen(false).apply {
                extras.putBoolean("android.requestPromotedOngoing", true)
                if (Build.VERSION.SDK_INT >= 36) try {
                    Notification.Builder::class.java.getMethod("setShortCriticalText", String::class.java).invoke(this, "Mac")
                } catch (_: Exception) {}
            }
        // a locked phone that hides private content shows the website only, not the page's title
        getSystemService(NotificationManager::class.java).notify(HANDOFF_NOTIF, base()
            .setContentText(title.ifBlank { host }).setSubText(host)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(base().setContentText(host).build())
            .setContentIntent(pi).setAutoCancel(true).setTimeoutAfter(30 * 60_000L).build())
    }

    fun withdrawPage() = getSystemService(NotificationManager::class.java).cancel(HANDOFF_NOTIF)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        if (!running) {
            running = true
            zipDir.listFiles()?.forEach { it.delete() }   // leftovers of a send the app was killed during
            instance = this
            Thread({ acceptLoop() }, "hub-accept").start()
            registerNsd()
            multicastLock = applicationContext.getSystemService(WifiManager::class.java)
                .createMulticastLock("phonecast-hub").apply { setReferenceCounted(false); acquire() }
            Thread({ statusLoop() }, "hub-status").start()
            features = Features(this, this)
            features.startCallWatch()
            extras = Extras(this, this)
            extras.start()
            smsCodes.start()
            Relay.start(this)
        }
        when (intent?.action) {
            ACTION_SEND_FILES -> {
                val uris = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(EXTRA_URIS, Uri::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(EXTRA_URIS)
                uris?.let { sendFiles(it, intent.getStringExtra(EXTRA_OS), intent.getStringExtra(EXTRA_NAME)) }
            }
            ACTION_QUEUE_FILES -> {
                val uris = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(EXTRA_URIS, Uri::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(EXTRA_URIS)
                val pair = intent.getStringExtra(EXTRA_PAIR)
                if (uris != null && pair != null) xfer.execute {
                    val (ok, no) = Outbox.stage(this, pair, uris)
                    val who = Auth.pairs(this)[pair]?.name ?: "computer"
                    toast(if (ok > 0) tr("Queued {0} file(s) for {1}; sent when it reconnects (24 h)", ok, who) + (if (no > 0) tr(" – {0} skipped (limit)", no) else "")
                        else tr("Couldn't queue (limit {0} files / 200 MB)", Outbox.MAX_ITEMS))
                    if (ok > 0) clients.firstOrNull { it.qrId == pair }?.let { drainOutbox(it) }   // it connected meanwhile
                }
            }
            ACTION_SEND_TEXT -> intent.getStringExtra(EXTRA_TEXT)?.let { t ->
                // a shared link opens in the Mac's browser; other text goes to its clipboard
                val url = t.trim()
                val os = intent.getStringExtra(EXTRA_OS); val nm = intent.getStringExtra(EXTRA_NAME)
                if (Regex("^https?://\\S+$").matches(url) && connected) {
                    val to = clients.filter { matchesRecipient(it.os, it.name, os, nm) }
                    if (to.isEmpty()) toast("Device disconnected")
                    else to.forEach { it.control(HubProto.EVENT, JSONObject().put("e", "open").put("url", url).toString().toByteArray()) }
                } else sendClip(t, os, nm)
            }
            PhoneAgent.ACTION_ANSWER, PhoneAgent.ACTION_STOP -> PhoneAgent.onAction(this, intent)
            Extras.ACTION_STOP_RING -> if (::extras.isInitialized) extras.ring(false)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        PhoneAgent.stop(this)
        smsCodes.stop()
        instance = null
        if (::features.isInitialized) features.stopCallWatch()
        Relay.stop()
        try { serverSocket?.close() } catch (_: Exception) {}
        clients.forEach { it.close() }
        nsdListener?.let { try { getSystemService(NsdManager::class.java).unregisterService(it) } catch (_: Exception) {} }
        multicastLock?.release()
        xfer.shutdownNow()
        super.onDestroy()
    }

    // ---- public API (any thread) ----

    fun send(type: Int, payload: ByteArray = ByteArray(0)) { clients.forEach { it.control(type, payload) } }
    fun sendJson(type: Int, o: JSONObject) = send(type, o.toString().toByteArray())
    /** A login code: only to Macs, the only ones that show it. */
    fun sendCode(o: JSONObject) = clients.filter { it.os == "mac" }.forEach { it.control(HubProto.EVENT, o.toString().toByteArray()) }
    /** An agents request to the computer that hosts them ([Agents.host]). */
    /** This phone's own address on the connection [to] came in on (for servers the computer should reach). */
    fun localAddressFor(to: Any?): String? = (to as? Client)?.socket?.let { WebDav.localAddressFor(it) }

    /** The name of the computer behind an [origin], while it is linked. */
    fun linkedName(to: Any?): String? = (to as? Client)?.takeIf { it in clients }?.name

    fun agentHostAddress(to: Any?): String? = (to as? Client)?.socket?.inetAddress?.hostAddress?.substringBefore('%')
    fun sendAgent(to: Any, p: ByteArray) { (to as? Client)?.takeIf { it in clients }?.control(HubProto.AGENT_REQ, p) }
    /** To the computer [to] (an [origin]); to every computer when [to] is null. */
    fun sendJsonTo(to: Any?, type: Int, o: JSONObject) {
        val c = to as? Client
        if (c != null) c.control(type, o.toString().toByteArray()) else sendJson(type, o)
    }

    /** Who a file goes to: the computer that asked, else every connected one. */
    private fun targets(): List<Client> = (origin.get() as? Client)?.let { listOf(it) } ?: clients.toList()

    /** Share intents broadcast. A Home action always names one destination. */
    fun sendClip(text: String, os: String? = null, name: String? = null) {
        val to = clients.filter { matchesRecipient(it.os, it.name, os, name) }
        if (to.isEmpty()) { toast("Device disconnected"); return }
        lastClip = text
        to.forEach { it.control(HubProto.CLIP, text.toByteArray()) }
        toast(tr("Sent to {0}", to.joinToString { it.name }))
    }

    /** A copied picture -> the Mac's clipboard (FILE_BEGIN kind "clipimg"; the Mac keeps no copy in Downloads). */
    fun sendClipImage(u: Uri, os: String? = null, name: String? = null) {
        val to = clients.filter { matchesRecipient(it.os, it.name, os, name) }
        if (to.isEmpty()) { toast("Device disconnected"); return }
        xfer.execute {
            // the toast only once every computer has it (confirmed where the computer supports fileAck)
            try { to.forEach { sendOne(it, u, 0, "clipimg") }; toast(tr("Sent to {0}", to.joinToString { it.name })) }
            catch (e: Exception) { Log.w(TAG, "clip image", e); toast("Couldn't send a file: ${e.message}") }
            transfer = null; updateNotification()
        }
    }

    /** The picture this app last put on the clipboard (from the Mac), so it isn't sent straight back. */
    @Volatile var clipImageUri: Uri? = null
    @Volatile var clipImageSetAt = 0L

    fun castStarted() = send(HubProto.CAST_READY)
    fun castStopped() = send(HubProto.CAST_STOPPED)

    fun sendFiles(uris: List<Uri>, os: String? = null, name: String? = null) {
        val to = clients.filter { matchesRecipient(it.os, it.name, os, name) }
        if (to.isEmpty()) { toast("Device disconnected"); return }
        xfer.execute {
            for (c in to) for (u in uris) {
                if (c !in clients) break
                try { sendOne(c, u) } catch (e: Exception) { Log.w(TAG, "send $u", e); toast("Couldn't send a file: ${e.message}") }
            }
            transfer = null; updateNotification()
        }
    }

    /** Queued offline files go out only to a computer that just proved the QR secret of the pair they were queued for. */
    private fun drainOutbox(c: Client) {
        val pair = c.qrId ?: return
        if (Outbox.count(this, pair) == 0) return
        xfer.execute {
            var sent = 0
            while (c in clients && c.isOpen) {
                val q = Outbox.claim(this, pair) ?: break
                try {
                    sendStream(c, q.name, q.size, 0, history = true) { Outbox.open(this, q) }
                    Outbox.done(this, q); sent++
                } catch (e: Exception) {
                    Log.w(TAG, "queued send ${q.name}", e)
                    Outbox.release(this, q, c in clients && c.isOpen)   // a lost connection isn't the file's fault
                    break
                }
            }
            if (sent > 0) toast(tr("Sent {0} queued file(s) to {1}", sent, c.name))
            transfer = null; updateNotification()
        }
    }

    private fun sendOne(c: Client, u: Uri, req: Int = 0, kind: String? = null) {
        val (name, size) = Outbox.shareInfo(this, u)
        sendStream(c, name, size, req, kind, history = req == 0 && kind == null) { contentResolver.openInputStream(u)!! }
    }

    /** The Mac asked for a photo/video ([req] = its request id, so it knows where the file belongs). */
    fun sendUriAsFile(u: Uri, req: Int, kind: String? = null) {
        val to = targets()
        if (to.isEmpty()) return
        xfer.execute { for (c in to) try { sendOne(c, u, req, kind) } catch (e: Exception) { Log.w(TAG, "send $u", e) }; transfer = null; updateNotification() }
    }

    /** A file or folder from the phone's storage (folders arrive as a .zip). */
    fun sendPathAsFile(rel: String, req: Int) {
        val c = targets().firstOrNull() ?: return
        val f = java.io.File(features.storagePath(rel))
        xfer.execute {
            var zip: java.io.File? = null
            try {
                if (f.isDirectory) {
                    // a unique temp per transfer (two folders with the same name may be on their way); the
                    // computer still sees "<folder>.zip"
                    val complete = try {
                        val tmp = java.io.File.createTempFile("send-", ".zip", zipDir.apply { mkdirs() })
                        zip = tmp
                        FileXfer.zipFolder(f, tmp)
                    } catch (e: Exception) {
                        // The request was accepted already. Receivers match CANCEL by transfer id,
                        // so announce the failed request first, just like a failed file open.
                        val id = fileIds.getAndIncrement()
                        beginFile(c, id, f.name + ".zip", -1, req, null)
                        c.control(HubProto.FILE_CANCEL, ByteBuffer.allocate(4).putInt(id).array())
                        throw e
                    }
                    val z = checkNotNull(zip)
                    val suffix = if (complete) ".zip" else " (incomplete).zip"
                    sendStream(c, f.name + suffix, z.length(), req) { z.inputStream() }
                } else sendStream(c, f.name, f.length(), req) { f.inputStream() }
            } catch (e: Exception) { Log.w(TAG, "send $rel", e)
            } finally { zip?.delete() }
            transfer = null; updateNotification()
        }
    }

    private fun beginFile(c: Client, id: Int, name: String, size: Long, req: Int, kind: String?) {
        c.control(HubProto.FILE_BEGIN, JSONObject().put("id", id).put("name", name).put("size", size).put("req", req).apply { if (kind != null) put("kind", kind) }.toString().toByteArray())
    }

    /**
     * [kind] tells the Mac what an unrequested file is for ("screenshot", "clipimg"); [req] answers a request.
     * Returns only when the file went through: confirmed by the computer (FILE_RESULT) when it supports fileAck,
     * else when everything was sent. Throws otherwise, after telling the computer (FILE_CANCEL).
     */
    private fun sendStream(c: Client, name: String, size: Long, req: Int, kind: String? = null, history: Boolean = false, open: () -> java.io.InputStream) {
        val id = fileIds.getAndIncrement()
        val st = FileXfer.Outgoing(id)
        c.outgoing[id] = st
        var ended = false
        try {
            beginFile(c, id, name, size, req, kind)
            var sent = 0L; var lastPct = -1
            fun check() {
                if (c !in clients || !c.isOpen) throw IllegalStateException("the Mac disconnected")
                if (st.stopped) throw java.io.IOException(st.await(0)?.error ?: "the computer stopped the transfer")
            }
            open().use { ins ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    check()
                    val p = ByteBuffer.allocate(4 + n).putInt(id).put(buf, 0, n).array()
                    c.bulk(HubProto.FILE_DATA, p)
                    sent += n
                    val pct = FileXfer.percent(sent, size)
                    if (pct != lastPct) { lastPct = pct; transfer = "Sending $name" + if (pct >= 0) " $pct %" else ""; updateNotification() }
                }
            }
            // a file that shrank or grew while sending would arrive wrong: cancel it instead of ending it
            FileXfer.sendError(size, sent)?.let { throw java.io.IOException(it) }
            check()
            c.bulk(HubProto.FILE_END, ByteBuffer.allocate(4).putInt(id).array())
            ended = true
            if (c.fileAck) FileXfer.outcome(true, st.await(FileXfer.ACK_TIMEOUT_MS))?.let { throw java.io.IOException(it) }
            if (history) TransferHistory.record(this, false, name, true, c.name)
        } catch (e: Exception) {
            if (history) TransferHistory.record(this, false, name, false, c.name)
            // best effort: on the priority queue, so it isn't stuck behind chunks (a closed connection drops it)
            if (!ended) c.control(HubProto.FILE_CANCEL, ByteBuffer.allocate(4).putInt(id).array())
            throw e
        } finally {
            c.outgoing.remove(id)
        }
    }

    // ---- server ----

    private fun acceptLoop() {
        try {
            // TLS 1.3, key kept in the phone's keystore (Auth)
            val ss = Auth.serverSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(HubProto.PORT))
            serverSocket = ss
            while (running) {
                val s = ss.accept()
                Thread({ handle(s) }, "hub-client").start()
            }
        } catch (e: Exception) {
            if (running) Log.e(TAG, "accept loop died", e)
        }
    }

    private fun readPacket(i: DataInputStream): Pair<Int, ByteArray> {
        val t = i.readUnsignedByte()
        val len = i.readInt()
        require(len in 0..(32 shl 20)) { "bad length $len" }
        return t to ByteArray(len).also { i.readFully(it) }
    }

    private fun handle(s: Socket) {
        var c: Client? = null
        try {
            s.tcpNoDelay = true
            s.soTimeout = 10_000
            val input = DataInputStream(s.getInputStream().buffered(64 * 1024))
            // a fresh nonce first, for QR-paired computers' proofs (older Macs just send HELLO anyway)
            val nonce = Auth.nonce()
            s.getOutputStream().apply { write(ByteBuffer.allocate(5 + nonce.size).put(HubProto.NONCE.toByte()).putInt(nonce.size).put(nonce).array()); flush() }
            val (t, p) = readPacket(input)
            val hello = try { JSONObject(String(p)) } catch (_: Exception) { JSONObject() }
            val qrId = hello.optString("qr")
            val qr = if (t == HubProto.HELLO && qrId.isNotEmpty()) Auth.checkHubQr(this, qrId, hello.optString("proof"), nonce) else null
            val pin = hello.optString("pin")
            val pinOk = qr == null && t == HubProto.HELLO && pin.isNotEmpty() && Auth.checkPin(this, pin)
            if (qr == null && !pinOk) {
                Log.w(TAG, "rejected ${s.inetAddress}: ${if (qrId.isNotEmpty() && pin.isEmpty()) "unknown QR pairing" else "bad pin"}")
                // "locked" = too many wrong PINs lately: the Mac waits and tries again instead of giving up;
                // "qr" = this computer's QR code wasn't scanned (or was removed): fall back to the PIN
                val why = when {
                    Auth.locked() -> "locked"
                    qrId.isNotEmpty() && pin.isEmpty() -> "qr"
                    else -> ""
                }.toByteArray()
                s.getOutputStream().write(ByteBuffer.allocate(5 + why.size).put(HubProto.HELLO_BAD.toByte()).putInt(why.size).put(why).array())
                s.close(); return
            }
            s.soTimeout = 8_000  // the Mac pings every second
            // a computer with its own relay hands its address over (only from a logged-in computer)
            val relay = hello.optString("relay")
            if (relay.startsWith("wss://") && relay.length < 200 && relay != Prefs.relayUrl(this)) {
                Prefs.setRelayUrl(this, relay); Relay.restart(this)
            }
            val cl = Client(s, hello.optString("name", qr?.name ?: "Mac"), hello.optString("os", "mac"), hello.optBoolean("fileAck"), qr?.id, qr?.name)
            c = cl
            // the same computer reconnecting replaces its old connection; other computers stay
            clients.filter { it.name == cl.name && it.os == cl.os }.forEach { clients.remove(it); it.close() }
            clients.add(cl)
            Log.i(TAG, "${cl.os} '${cl.name}' linked (${clients.size} connected)")
            // the mirror key: lets the mirror connect without sending the PIN in the clear
            val ok = JSONObject().put("name", deviceName()).put("mirrorKey", Prefs.token(this))
                .put("relays", org.json.JSONArray(listOf("cursor", "view")))   // what a headset may ask for (0.14)
                .put("fileAck", true)   // this phone sends and understands FILE_STOP / FILE_RESULT
            if (qr != null) ok.put("proof", Auth.hubPhoneProof(qr, nonce)).put("qr", true)
            c.control(HubProto.HELLO_OK, ok.toString().toByteArray())
            if (CaptureService.instance != null) c.control(HubProto.CAST_READY, ByteArray(0))
            NotifListener.instance?.connected()
            updateNotification()
            pushStatus()
            extras.connected()
            drainOutbox(cl)

            // files this computer is sending us; only this thread touches the map
            val files = HashMap<Int, Incoming>()
            var lastSweep = SystemClock.elapsedRealtime()
            try {
                while (true) {
                    val (type, payload) = readPacket(input)
                    dispatch(c, type, payload, files)
                    // a file with no data for a minute is dropped (the computer pings every second, so this runs)
                    val now = SystemClock.elapsedRealtime()
                    if (files.isNotEmpty() && now - lastSweep > 5_000) {
                        lastSweep = now
                        files.filterValues { FileXfer.idle(it.lastData, now) }.forEach { (id, f) -> files.remove(id); f.abort("no data for 60 s") }
                    }
                }
            } finally {
                files.values.forEach { it.abort(null) }   // the connection is gone: nobody to tell
                files.clear()
            }
        } catch (e: Exception) {
            Log.i(TAG, "client ended: ${e.message}")
        } finally {
            c?.close()
            c?.outgoing?.values?.forEach { it.lost() }   // senders waiting for this computer give up now
            if (c != null && clients.remove(c)) {
                Log.i(TAG, "${c.os} '${c.name}' left (${clients.size} connected)")
                Agents.lost(c)
                if (c.os == "mac") InputService.instance?.pointerLost()
                if (screenClient === c) { screenClient = null; screenSink?.invoke(-1, ByteArray(0)) }
                if (viewRelay === c) { viewRelay = null; client("quest")?.control(HubProto.VIEW_STOP, ByteArray(0)) }
                if (c.os == "quest") viewRelay?.let { viewRelay = null; it.control(HubProto.VIEW_STOP, "The headset disconnected.".toByteArray()) }
                screenRelay?.let { (q, comp) ->
                    if (q === c) { screenRelay = null; if (screenSink == null) comp.control(HubProto.SCREEN_STOP, ByteArray(0)) }
                    else if (comp === c) { screenRelay = null; q.control(HubProto.SCREEN_DENIED, "The computer disconnected.".toByteArray()) }
                }
                updateNotification()
            }
            // an agent's phone session belongs to this very connection (also when a reconnect already replaced it above)
            c?.let { PhoneAgent.lost(this, it) }
            try { s.close() } catch (_: Exception) {}
        }
    }

    private fun dispatch(c: Client, type: Int, p: ByteArray, files: HashMap<Int, Incoming>) {
        when (type) {
            CameraWire.START, CameraWire.STOP, CameraWire.KEY -> {
                if (p.size == 8 && c.isOpen && c in clients) {
                    if (c.pairedName != null && c.os == "mac")
                        CameraShare.receive(applicationContext, c, type, p)
                    else if (type == CameraWire.START) c.cameraStop(p)
                }
            }
            HubProto.PING -> c.control(HubProto.PONG, p)
            HubProto.PONG -> {}
            HubProto.STATUS -> c.status = try { JSONObject(String(p)) } catch (_: Exception) { null }
            HubProto.CLIP -> {
                val text = String(p)
                lastClip = text
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("From the Mac", text))
                toast("Copied from the Mac")
                // one shared clipboard: copy on the Mac, paste on the PC (and the other way round)
                clients.forEach { if (it !== c) it.control(HubProto.CLIP, p) }
            }
            HubProto.NOTIF_ACTION -> NotifListener.instance?.action(JSONObject(String(p)))
            HubProto.CAST_REQUEST -> requestCast(c)
            HubProto.CAST_FORGET -> CaptureService.stoppedByLock = false
            HubProto.POINTER -> InputService.instance?.pointerPacket(p)
            HubProto.REQ -> features.handle(JSONObject(String(p)), c)
            HubProto.AGENT_RESP, HubProto.AGENT_EVENT -> Agents.packet(this, c, type, p, c.name)
            HubProto.FILE_BEGIN -> {
                val o = JSONObject(String(p))
                val id = o.getInt("id")
                files.remove(id)?.abort(null)
                val f = Incoming(id, o.optString("name", "file"), o.optLong("size", -1), o.optString("dir").takeIf { it.isNotEmpty() },
                    clip = o.optBoolean("clip"), from = c)
                // no place to write it: tell the computer now (its chunks still on the way are ignored below)
                f.failed?.let { f.abort(it) } ?: run { files[id] = f }
            }
            HubProto.FILE_DATA -> {
                val id = ByteBuffer.wrap(p, 0, 4).int
                val f = files[id]
                if (f != null && !f.write(p, 4, p.size - 4)) { files.remove(id); f.abort(f.failed) }
            }
            HubProto.FILE_END -> files.remove(ByteBuffer.wrap(p, 0, 4).int)?.finish()
            HubProto.FILE_CANCEL -> files.remove(ByteBuffer.wrap(p, 0, 4).int)?.abort(null)
            // answers about files this phone sends (FileXfer.Outgoing, waited for in sendStream)
            HubProto.FILE_STOP -> if (p.size >= 4) c.outgoing[ByteBuffer.wrap(p, 0, 4).int]?.stop()
            HubProto.FILE_RESULT -> try {
                val o = JSONObject(String(p))
                c.outgoing[o.optInt("id", -1)]?.complete(FileXfer.Result(o.optBoolean("ok"), o.optLong("got"), o.optString("error").takeIf { it.isNotEmpty() }))
            } catch (e: Exception) { Log.w(TAG, "bad FILE_RESULT", e) }
            HubProto.SCREEN_FORMAT, HubProto.SCREEN_CONFIG, HubProto.SCREEN_FRAME, HubProto.SCREEN_DENIED,
            HubProto.SCREEN_CURSOR, HubProto.SCREEN_CURSOR_IMG -> {
                screenRelay?.takeIf { it.second === c }?.first?.let { q ->
                    // a slow headset link drops in-between frames instead of piling them up, then asks for a keyframe
                    val key = p.isNotEmpty() && p[0].toInt() != 0
                    if (type == HubProto.SCREEN_FRAME && !key && (relayAwaitKey || q.backlog() > 6)) {
                        // skip until the next keyframe (later frames build on the skipped one); ask for it once
                        if (!relayAwaitKey) { relayAwaitKey = true; c.control(HubProto.SCREEN_KEY, ByteArray(0)) }
                    } else {
                        if (type == HubProto.SCREEN_FRAME) relayAwaitKey = false
                        q.control(type, p)
                    }
                }
                if (screenSink != null || screenRelay?.second !== c) {
                    screenClient = c
                    screenSink?.invoke(type, p)
                }
            }
            // a Meta Quest shows and controls the Mac / PC through this phone: first byte = 0 Mac, 1 PC
            HubProto.SCREEN_START, HubProto.SCREEN_STOP, HubProto.SCREEN_KEY, HubProto.INPUT, HubProto.MAC_ACTION ->
                if (c.os == "quest" && p.isNotEmpty()) relayFromQuest(c, type, p)
            // the headset's view on a computer: the Quest sends, the computer asks
            HubProto.VIEW_FORMAT, HubProto.VIEW_CONFIG, HubProto.VIEW_FRAME, HubProto.VIEW_STOP ->
                if (c.os == "quest" && p.isNotEmpty()) viewFromQuest(c, type, p)
                else if (type == HubProto.VIEW_STOP) { if (viewRelay === c) viewRelay = null; client("quest")?.control(type, ByteArray(0)) }
            HubProto.VIEW_START, HubProto.VIEW_KEY -> if (c.os != "quest") {
                if (type == HubProto.VIEW_START) { viewRelay = c; viewAwaitKey = false }
                client("quest")?.control(type, ByteArray(0))
                    ?: c.control(HubProto.VIEW_STOP, "No headset is connected to the phone.".toByteArray())
            }
            else -> {}   // a packet type from a newer computer: ignored, never an error
        }
    }

    private fun viewFromQuest(q: Client, type: Int, p: ByteArray) {
        val to = client(if (p[0].toInt() == 1) "windows" else "mac") ?: return
        if (type != HubProto.VIEW_STOP) viewRelay = to else if (viewRelay === to) viewRelay = null
        val rest = p.copyOfRange(1, p.size)
        // a slow computer link drops in-between frames, then asks the headset for a keyframe (like the screen relay)
        if (type == HubProto.VIEW_FRAME && rest.isNotEmpty() && rest[0].toInt() == 0 && (viewAwaitKey || to.backlog() > 6)) {
            if (!viewAwaitKey) { viewAwaitKey = true; q.control(HubProto.VIEW_KEY, ByteArray(0)) }
            return
        }
        if (type == HubProto.VIEW_FRAME) viewAwaitKey = false
        to.control(type, rest)
    }

    private fun relayFromQuest(q: Client, type: Int, p: ByteArray) {
        val target = client(if (p[0].toInt() == 1) "windows" else "mac")
        if (target == null) {
            if (type == HubProto.SCREEN_START) q.control(HubProto.SCREEN_DENIED, (if (p[0].toInt() == 1) "The PC isn't connected to the phone." else "The Mac isn't connected to the phone.").toByteArray())
            return
        }
        val rest = p.copyOfRange(1, p.size)
        when (type) {
            HubProto.SCREEN_START -> { screenRelay = q to target; relayAwaitKey = false }
            HubProto.SCREEN_STOP -> {
                if (screenRelay?.first === q) screenRelay = null
                if (screenSink != null) return   // the phone itself still shows that screen
            }
        }
        target.control(type, rest)
    }

    /** The Mac's "Cast phone": open the share prompt (an accessibility service may start activities). */
    private fun requestCast(c: Client) {
        if (PhoneAgent.asking) return   // nothing comes to the front while an agent's question is open
        if (CaptureService.instance != null) { send(HubProto.CAST_READY); return }
        if (c.pairedName != null) AutoAllow.requested()   // a computer that only knows the PIN always asks
        val open = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(MainActivity.EXTRA_RESUME, true)
        val viaA11y = InputService.instance?.let { svc ->
            try { svc.startActivity(open); true } catch (_: Exception) { false }
        } ?: false
        if (viaA11y) return
        // fallback: a heads-up notification the user taps
        val pi = PendingIntent.getActivity(this, 3, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        getSystemService(NotificationManager::class.java).notify(4, Notification.Builder(this, CHANNEL_CAST)
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .setContentTitle(tr("The Mac wants to show this phone"))
            .setContentText(tr("Tap to start sharing"))
            .setContentIntent(pi).setAutoCancel(true).build())
    }

    // ---- incoming files -> Download/PhoneCast ----

    /**
     * One file a computer is sending us (sender id [id]). Nothing half-written is kept: a write failure, a short
     * file, a failed close or commit deletes the MediaStore entry / partial file, and with fileAck the computer
     * hears about it (FILE_STOP while it is still sending, FILE_RESULT always).
     */
    private inner class Incoming(val id: Int, val name: String, val size: Long, dir: String?, val clip: Boolean = false, val from: Client) {
        private var uri: Uri? = null
        private var out: OutputStream? = null
        /** Upload into a folder the Mac's file browser is showing (needs "All files access"). */
        private var target: java.io.File? = null
        private var got = 0L
        private var lastPct = -1
        /** When data last came (the reader drops files idle for [FileXfer.IDLE_MS]). */
        var lastData = SystemClock.elapsedRealtime()
            private set
        /** Why this file can't be received, null while all is well. */
        var failed: String? = null
            private set

        init {
            try {
                target = dir?.takeIf { Environment.isExternalStorageManager() }?.let {
                    val d = java.io.File(features.storagePath(it))
                    if (!d.mkdirs() && !d.isDirectory) throw java.io.IOException("Couldn't create the folder")
                    java.io.File.createTempFile(".phonecast-put-", ".part", d)
                }
                val t = target
                if (t != null) {
                    out = t.outputStream().buffered(256 * 1024)
                } else {
                    val v = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + if (clip) "/PhoneCast/Clipboard" else "/PhoneCast")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
                    out = uri?.let { contentResolver.openOutputStream(it)?.buffered(256 * 1024) }
                }
                if (out == null) failed = "couldn't create the file"
            } catch (e: Exception) {
                Log.w(TAG, "receive $name", e)
                failed = "couldn't create the file: ${e.message}"
            }
        }

        /** False when the file can't take more (then [failed] says why and the caller aborts it). */
        fun write(b: ByteArray, off: Int, len: Int): Boolean {
            val o = out ?: run { if (failed == null) failed = "couldn't create the file"; return false }
            try { o.write(b, off, len) } catch (e: Exception) {
                Log.w(TAG, "receive $name", e); failed = "couldn't write the file: ${e.message}"; return false
            }
            got += len
            lastData = SystemClock.elapsedRealtime()
            val pct = FileXfer.percent(got, size)
            if (pct != lastPct && pct % 5 == 0) { lastPct = pct; transfer = "Receiving $name $pct %"; updateNotification() }
            return true
        }

        private fun result(ok: Boolean, error: String? = null) {
            if (from.fileAck) from.control(HubProto.FILE_RESULT, FileXfer.resultJson(id, ok, got, error).toByteArray())
        }

        fun finish() {
            failed?.let { abort(it); return }
            val closed = try { out?.close(); out != null } catch (e: Exception) { Log.w(TAG, "receive $name", e); false }
            out = null
            FileXfer.receiveError(size, got, closed)?.let { abort(it); return }
            val t = target
            if (t != null) {
                val saved = try { FileXfer.publish(t, name) } catch (e: Exception) {
                    abort(e.message ?: "Couldn't save the file"); return
                }
                target = null
                result(true)
                TransferHistory.record(this@HubService, true, name, true, from.name)
                android.media.MediaScannerConnection.scanFile(this@HubService, arrayOf(saved.path), null, null)
                transfer = null; updateNotification(); return
            }
            val u = uri ?: run { abort("couldn't create the file"); return }
            val committed = try {
                contentResolver.update(u, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) > 0
            } catch (e: Exception) { Log.w(TAG, "receive $name", e); false }
            if (!committed) { abort("couldn't save the file"); return }
            result(true)
            if (!clip) TransferHistory.record(this@HubService, true, name, true, from.name)
            transfer = null; updateNotification()
            if (clip) {
                // a picture copied on the Mac: onto this phone's clipboard, ready to paste. Android pastes
                // pictures from a file, so it is kept in Downloads/PhoneCast/Clipboard, but only the newest one.
                clipImageSetAt = SystemClock.elapsedRealtime(); clipImageUri = u
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newUri(contentResolver, "Picture from the Mac", u))
                Prefs.lastClipImage(this@HubService)?.let { old -> if (old != u.toString()) try { contentResolver.delete(Uri.parse(old), null, null) } catch (_: Exception) {} }
                Prefs.setLastClipImage(this@HubService, u.toString())
                toast("Picture copied from the Mac")
                // one shared clipboard: the other linked computer (Mac <-> PC) gets the picture too
                val others = clients.filter { it !== from }
                if (others.isNotEmpty()) xfer.execute {
                    for (o in others) try { sendOne(o, u, 0, "clipimg") } catch (e: Exception) { Log.w(TAG, "clip relay", e) }
                    transfer = null; updateNotification()
                }
                return
            }
            val apk = name.endsWith(".apk", ignoreCase = true)
            val mime = if (apk) "application/vnd.android.package-archive" else contentResolver.getType(u) ?: "*/*"
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(u, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            if (apk && !PhoneAgent.asking) {
                // an app dropped on the mirror: open Android's installer right away (the user still confirms)
                val svc = InputService.instance
                val opened = try { (svc ?: this@HubService).startActivity(view); svc != null } catch (_: Exception) { false }
                if (opened) { transfer = null; updateNotification(); return }
            }
            val pi = PendingIntent.getActivity(this@HubService, u.hashCode(), view, PendingIntent.FLAG_IMMUTABLE)
            getSystemService(NotificationManager::class.java).notify(u.hashCode(), Notification.Builder(this@HubService, CHANNEL_FILES)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(tr("From the Mac: {0}", name))
                .setContentText(tr("Saved in Downloads/PhoneCast · {0}", human(got)))
                .setContentIntent(pi).setAutoCancel(true).build())
        }

        /**
         * Drops the file: the MediaStore row (no IS_PENDING leftovers) or the partial file goes.
         * [error] = it failed here, so the computer is told (FILE_STOP + FILE_RESULT); null = the computer
         * cancelled or the connection is gone.
         */
        fun abort(error: String?) {
            try { out?.close() } catch (_: Exception) {}
            out = null
            uri?.let { try { contentResolver.delete(it, null, null) } catch (_: Exception) {} }
            target?.delete()
            if (!clip) TransferHistory.record(this@HubService, true, name, false, from.name)
            if (error != null) {
                Log.w(TAG, "receive $name failed: $error")
                if (from.fileAck) from.control(HubProto.FILE_STOP, ByteBuffer.allocate(4).putInt(id).array())
                result(false, error)
            }
            transfer = null; updateNotification()
        }
    }

    private fun human(b: Long) = when {
        b >= 1 shl 30 -> "%.1f GB".format(b / 1073741824.0)
        b >= 1 shl 20 -> "%.1f MB".format(b / 1048576.0)
        else -> "${b / 1024} KB"
    }

    // ---- status ----

    private fun statusLoop() {
        while (running) {
            try { if (connected) pushStatus() } catch (e: Exception) { Log.w(TAG, "status", e) }
            Thread.sleep(2000)
        }
    }

    /** Send the status now (after a change the Mac made, e.g. Do Not Disturb). */
    fun refreshStatus() { Thread({ try { pushStatus() } catch (_: Exception) {} }, "hub-status-now").start() }

    private fun pushStatus() {
        val o = JSONObject()
        o.put("name", deviceName())
        val bat = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (bat != null) {
            val scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            o.put("battery", bat.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / scale)
            o.put("charging", bat.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
            o.put("batteryTemp", bat.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0)
            // charging speed + time to full (older computers ignore the extra keys)
            try {
                Charge.read(this, getSystemService(BatteryManager::class.java), bat)?.let { c ->
                    c.watts?.let { o.put("watts", Math.round(it * 10) / 10.0) }
                    c.fullMin?.let { o.put("fullMin", it) }
                    c.by?.let { o.put("fullBy", it) }
                }
            } catch (_: Exception) {}
        }
        val pm = getSystemService(PowerManager::class.java)
        o.put("thermal", pm.currentThermalStatus)
        val cm = getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        o.put("net", when {
            caps == null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            else -> "other"
        })
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
            @Suppress("DEPRECATION")
            val rssi = applicationContext.getSystemService(WifiManager::class.java).connectionInfo.rssi
            if (rssi in -120..-1) o.put("rssi", rssi)
        }
        try {
            val st = StatFs(Environment.getDataDirectory().path)
            o.put("freeGB", st.availableBytes / 1e9)
        } catch (_: Exception) {}
        o.put("casting", CaptureService.instance != null)
        o.put("control", InputService.instance != null)
        // the screen's shape for the Mac's layout (the pointer on the phone); changes with rotation and folding
        try {
            val m = android.util.DisplayMetrics()
            @Suppress("DEPRECATION") getSystemService(android.hardware.display.DisplayManager::class.java)
                .getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealMetrics(m)
            o.put("screen", JSONArray().put(m.widthPixels).put(m.heightPixels))
            o.put("screenOn", getSystemService(android.os.PowerManager::class.java).isInteractive)
        } catch (_: Exception) {}
        o.put("notifications", NotifListener.instance != null)
        runCatching { android.provider.Telephony.Sms.getDefaultSmsPackage(this) }.getOrNull()?.let { o.put("smsPackage", it) }
        // Do Not Disturb: the Mac stays quiet too
        val filter = getSystemService(NotificationManager::class.java).currentInterruptionFilter
        o.put("dnd", filter != NotificationManager.INTERRUPTION_FILTER_ALL && filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN)
        o.put("perms", features.perms())
        transfer?.let { o.put("transfer", it) }
        WebNow.status(pm.isInteractive)?.let { o.put("web", it) }          // the browser's page, for "Open on Mac"
        // shared keyboard & mouse: the linked computers connect to each other directly (the PC dials the Mac's own
        // network addresses, which it reports in its STATUS as "lan"); this phone only hands out the secret
        // which computers are linked (a Meta Quest shows Mac / PC buttons for them)
        o.put("computers", JSONArray().apply { for (c in clients) put(JSONObject().put("name", c.name).put("os", c.os)) })
        // (a Meta Quest is a viewer, not a computer with a mouse: it takes no part)
        val desks = clients.filter { it.os == "mac" || it.os == "windows" }
        if (desks.size > 1) o.put("desk", JSONObject().put("key", Prefs.deskKey(this)).put("peers", JSONArray().apply {
            for (c in desks) put(JSONObject().put("name", c.name).put("os", c.os)
                .put("lan", c.status?.optJSONArray("lan") ?: JSONArray()))
        }))
        sendJson(HubProto.STATUS, o)
    }

    fun deviceName(): String = Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME) ?: Build.MODEL

    // ---- discovery + notification ----

    private fun registerNsd() {
        val info = NsdServiceInfo().apply { serviceName = deviceName(); serviceType = HubProto.SERVICE_TYPE; port = HubProto.PORT }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(i: NsdServiceInfo) {}
            override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) { Log.w(TAG, "nsd failed $e") }
            override fun onServiceUnregistered(i: NsdServiceInfo) {}
            override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
        }
        try { getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, l); nsdListener = l }
        catch (e: Exception) { Log.w(TAG, "nsd", e) }
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val text = transfer ?: if (connected) tr("Connected to {0}", macName ?: "Mac") else tr("Waiting for the Mac")
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(if (connected) R.drawable.ic_stat_phonecast else R.drawable.ic_stat_phonecast_off)
            .setContentTitle(tr("Pockdoor link"))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification() {
        LauncherIcon.request(this, connected)
        try { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification()) } catch (_: Exception) {}
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private fun toast(s: String) = main.post { android.widget.Toast.makeText(this, tr(s), android.widget.Toast.LENGTH_SHORT).show() }

    /**
     * One Mac. Two send queues: control packets (pings, notifications, input echoes) always go
     * before bulk packets (file chunks), so a big transfer never delays a notification.
     */
    /** One linked computer; [os] "mac", "windows" or "quest" (a Meta Quest headset, from its HELLO). */
    private class Client(val socket: Socket, val name: String, val os: String, val fileAck: Boolean = false, val qrId: String? = null,
                         override val pairedName: String? = null) : CameraPeer {
        @Volatile override var cameraQueue: CameraQueue? = null
        override fun cameraStop(id: ByteArray) = control(CameraWire.STOP, id)
        override fun cameraFrame(queue: CameraQueue, key: Boolean, payload: () -> ByteArray): Boolean =
            queue.offer(key, !open || cameraQueue !== queue || backlog() > 6 || bulkQ.isNotEmpty()) {
                frame(CameraWire.FRAME, payload())
            }

        /** What it last said about itself (STATUS). */
        @Volatile var status: JSONObject? = null
        /** Files this phone is sending it, by id (for FILE_STOP / FILE_RESULT). */
        val outgoing = java.util.concurrent.ConcurrentHashMap<Int, FileXfer.Outgoing>()
        override val isOpen get() = open
        private val out = BufferedOutputStream(socket.getOutputStream(), 256 * 1024)
        private val ctrl = LinkedBlockingQueue<ByteArray>()
        private val bulkQ = ArrayBlockingQueue<ByteArray>(6)
        @Volatile private var open = true
        private val writer = Thread({ writeLoop() }, "hub-write").also { it.start() }

        private fun frame(type: Int, p: ByteArray) =
            ByteBuffer.allocate(5 + p.size).put(type.toByte()).putInt(p.size).put(p).array()

        fun control(type: Int, p: ByteArray) { if (open) ctrl.offer(frame(type, p)) }
        /** Packets still waiting to be written (relayed video skips frames when this grows). */
        fun backlog(): Int = ctrl.size

        /** Blocks while the queue is full (back-pressure for file sends). */
        fun bulk(type: Int, p: ByteArray) {
            val f = frame(type, p)
            while (open) { if (bulkQ.offer(f, 200, TimeUnit.MILLISECONDS)) return }
            throw IllegalStateException("connection closed")
        }

        private fun writeLoop() {
            try {
                while (open) {
                    // One camera packet at most per flush. Always service messages/files first.
                    var f = ctrl.poll() ?: bulkQ.poll() ?: cameraQueue?.poll()
                        ?: ctrl.poll(20, TimeUnit.MILLISECONDS)
                    while (f != null) {
                        out.write(f)
                        f = ctrl.poll() ?: if (ctrl.isEmpty()) bulkQ.poll() else null
                    }
                    out.flush()
                }
            } catch (e: Exception) {
                close()
            }
        }

        fun close() {
            if (!open) return
            open = false
            cameraQueue?.close()
            CameraShare.lost(this)
            try { socket.close() } catch (_: Exception) {}
        }
    }
}
