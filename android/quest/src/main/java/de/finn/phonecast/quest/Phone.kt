package de.finn.phonecast.quest

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/**
 * Everything the headset knows about the phone, shared by every panel (main window, mirror, computer
 * screens, popped-out sections). One link, kept alive by [LinkService] while any panel is open.
 */
object Phone {
    private const val TAG = "PhoneCastQuest"
    lateinit var app: Context
        private set
    private val main = Handler(Looper.getMainLooper())

    enum class State { OFF, SEARCHING, CONNECTING, CONNECTED, BAD_PIN }
    @Volatile var state = State.OFF; private set
    @Volatile var detail = ""; private set
    @Volatile var phoneName = "Phone"; private set
    @Volatile var host: String? = null; private set
    @Volatile var status: JSONObject? = null; private set
    @Volatile var media: JSONObject? = null; private set
    @Volatile var call: JSONObject? = null; private set
    @Volatile var ringing = false; private set
    @Volatile var castReady = false; private set
    val notifs = LinkedHashMap<String, JSONObject>()          // key -> NOTIF json, oldest first
    val icons = HashMap<String, Bitmap>()                     // package -> app icon
    val transfers = ArrayList<String>()                       // newest first: "↓ photo.jpg (2.1 MB)"
    @Volatile var transferNow: String? = null; private set
    val rtt: Int get() = link?.rtt ?: -1

    /** Linked computers ("mac", "windows") the phone told us about. */
    fun hasComputer(os: String): Boolean {
        val a = status?.optJSONArray("computers") ?: return false
        for (i in 0 until a.length()) if (a.optJSONObject(i)?.optString("os") == os) return true
        return false
    }
    fun computerName(os: String): String? {
        val a = status?.optJSONArray("computers") ?: return null
        for (i in 0 until a.length()) a.optJSONObject(i)?.takeIf { it.optString("os") == os }?.let { return it.optString("name") }
        return null
    }

    private var link: HubLink? = null
    private val listeners = LinkedHashSet<() -> Unit>()
    /** Gets SCREEN_* packets (one computer screen panel at a time); type -1 = link lost. */
    @Volatile var screenSink: ((Int, ByteArray) -> Unit)? = null
    /** CAST_READY / CAST_STOPPED for the mirror panel. */
    @Volatile var castSink: ((Boolean) -> Unit)? = null

    fun listen(l: () -> Unit) { synchronized(listeners) { listeners += l } }
    fun unlisten(l: () -> Unit) { synchronized(listeners) { listeners -= l } }
    /** Something outside the link changed (casting started / stopped): redraw. */
    fun poke() = changed()
    private fun changed() = main.post { synchronized(listeners) { listeners.toList() }.forEach { try { it() } catch (e: Exception) { Log.w(TAG, "ui", e) } } }

    private var started = false
    private var tts: TextToSpeech? = null

    fun init(c: Context) {
        if (started) return
        started = true
        app = c.applicationContext
        Notify.channels(app)
        connect()
    }

    // ---- connecting: saved address, then the phone found on this network ----

    private var attempt = 0
    private var retryAt = 0L
    @Volatile private var wanted = true

    fun connect() {
        wanted = true
        if (!Store.paired(app) && Store.str(app, "pin").isNullOrEmpty()) { state = State.OFF; detail = "Not paired"; changed(); return }
        if (link != null) return
        val saved = Store.str(app, "host")
        state = State.SEARCHING; detail = ""; changed()
        // the address the user typed (or the last one that worked) first; every other try looks on the
        // network, in case the phone got a new address. Unpaired, discovery only takes a phone by name.
        if (saved != null && attempt % 2 == 0) { open(saved); return }
        if (Store.str(app, "phoneName") == null && saved != null) { open(saved); return }
        discover { found ->
            val h = found ?: saved
            if (h == null) { retry("Looking for the phone on this network…"); return@discover }
            open(h)
        }
    }

    /** Pair with the PIN shown in the phone app; [host] optional (otherwise found on the network). */
    fun pair(pin: String, host: String?) {
        disconnect()
        Store.set(app, "phoneKey", null)
        Store.set(app, "pin", pin.trim())
        if (!host.isNullOrBlank()) Store.set(app, "host", host.trim())
        attempt = 0
        connect()
    }

    fun disconnect() {
        wanted = false
        link?.close(); link = null
        state = State.OFF; detail = ""; changed()
    }

    fun forget() { disconnect(); Store.forget(app); status = null; notifs.clear(); changed() }

    private fun open(h: String) {
        host = h
        state = State.CONNECTING; detail = h; changed()
        val l = HubLink(h, HubP.PORT, Store.str(app, "pin") ?: "", Store.str(app, "phoneKey"))
        link = l
        l.onLogin = { ok, why, fp, o ->
            if (ok) {
                attempt = 0
                if (Store.str(app, "phoneKey") == null && fp != null) Store.set(app, "phoneKey", fp)
                Store.set(app, "host", h)
                o?.optString("mirrorKey")?.takeIf { it.isNotEmpty() }?.let { Store.set(app, "mirrorKey", it) }
                phoneName = o?.optString("name")?.takeIf { it.isNotEmpty() } ?: "Phone"
                relays = o?.optJSONArray("relays")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet()
                Store.set(app, "phoneName", phoneName)
                state = State.CONNECTED; detail = ""
                sendStatus()
                changed()
            } else {
                state = State.BAD_PIN
                detail = when (why) {
                    "locked" -> "Too many wrong PINs. The phone waits 5 minutes."
                    "key" -> "This isn't the phone you paired. Pair again in Settings if you changed phones."
                    else -> "Wrong PIN. Check the PIN in the phone app (Settings)."
                }
                if (why == "locked") wanted = true else wanted = false
                changed()
            }
        }
        l.onPacket = { t, p -> packet(t, p) }
        l.onClosed = { why ->
            Log.i(TAG, "link to $h ended: $why")
            if (link === l) {
                link = null
                castReady = false
                screenSink?.invoke(-1, ByteArray(0))
                files.values.forEach { it.abort() }; files.clear()
                if (state != State.BAD_PIN) { state = State.SEARCHING; detail = why }
                changed()
                if (wanted) retry(why)
            }
        }
        l.start()
    }

    private fun retry(why: String) {
        if (!wanted) return
        val wait = minOf(15_000L, 2_000L * (1 shl minOf(attempt, 3)))
        attempt++
        state = State.SEARCHING; detail = why; changed()
        main.postDelayed({ if (wanted && link == null) connect() }, wait)
    }

    private var nsdBusy = false
    /** Finds the phone's link on this Wi-Fi (Bonjour), up to 3 s. */
    private fun discover(done: (String?) -> Unit) {
        if (nsdBusy) { main.postDelayed({ done(null) }, 3000); return }
        nsdBusy = true
        val nsd = app.getSystemService(NsdManager::class.java)
        val lock = try { app.getSystemService(WifiManager::class.java).createMulticastLock("phonecast").apply { setReferenceCounted(false); acquire() } } catch (_: Exception) { null }
        var finished = false
        lateinit var listener: NsdManager.DiscoveryListener
        fun end(h: String?) {
            main.post {
                if (finished) return@post
                finished = true; nsdBusy = false
                try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
                try { lock?.release() } catch (_: Exception) {}
                done(h)
            }
        }
        val want = Store.str(app, "phoneName")
        listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(t: String?, e: Int) { end(null) }
            override fun onStopDiscoveryFailed(t: String?, e: Int) {}
            override fun onDiscoveryStarted(t: String?) {}
            override fun onDiscoveryStopped(t: String?) {}
            override fun onServiceLost(i: NsdServiceInfo?) {}
            override fun onServiceFound(i: NsdServiceInfo) {
                if (want != null && i.serviceName != want) return   // another PhoneCast phone on this network
                @Suppress("DEPRECATION")
                nsd.resolveService(i, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(i: NsdServiceInfo?, e: Int) {}
                    override fun onServiceResolved(r: NsdServiceInfo) {
                        @Suppress("DEPRECATION") r.host?.hostAddress?.let { end(it.substringBefore('%')) }
                    }
                })
            }
        }
        try { nsd.discoverServices(HubP.SERVICE, NsdManager.PROTOCOL_DNS_SD, listener) } catch (_: Exception) { end(null); return }
        main.postDelayed({ end(null) }, 3000)
    }

    // ---- packets from the phone ----

    private fun packet(t: Int, p: ByteArray) {
        when (t) {
            HubP.STATUS -> { status = try { JSONObject(String(p)) } catch (_: Exception) { status }; changed() }
            HubP.NOTIF -> {
                val o = JSONObject(String(p))
                val key = o.optString("key")
                o.optString("icon").takeIf { it.isNotEmpty() }?.let { b64 ->
                    try { val b = Base64.decode(b64, Base64.DEFAULT); BitmapFactory.decodeByteArray(b, 0, b.size)?.let { icons[o.optString("pkg")] = it } } catch (_: Exception) {}
                    o.remove("icon")
                }
                val isNew = !notifs.containsKey(key)
                synchronized(notifs) { notifs.remove(key); notifs[key] = o; while (notifs.size > 300) notifs.remove(notifs.keys.first()) }
                // the phone sends every open notification again when we connect: only fresh ones pop up
                val fresh = System.currentTimeMillis() - o.optLong("when") < 120_000
                if (fresh) Notify.phoneNotif(app, o, icons[o.optString("pkg")])
                if (fresh && isNew && Store.bool(app, "speak", false)) speak("${o.optString("app")}. ${o.optString("title")}. ${o.optString("text")}")
                changed()
            }
            HubP.NOTIF_GONE -> { val k = String(p); synchronized(notifs) { notifs.remove(k) }; Notify.cancelPhoneNotif(app, k); changed() }
            HubP.CLIP -> {
                val text = String(p)
                lastClip = text
                main.post { try { app.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("From the phone", text)) } catch (_: Exception) {} }
                note("Clipboard from the phone")
            }
            HubP.CAST_READY -> { castReady = true; castSink?.invoke(true); changed() }
            HubP.CAST_STOPPED -> { castReady = false; castSink?.invoke(false); changed() }
            HubP.EVENT -> event(JSONObject(String(p)))
            HubP.RESP -> {
                val o = JSONObject(String(p))
                val cb = synchronized(pending) { pending.remove(o.optInt("id")) } ?: return
                main.post { cb(o.optBoolean("ok"), o.opt("data"), o.optString("message", o.optString("error"))) }
            }
            HubP.FILE_BEGIN -> {
                val o = JSONObject(String(p))
                val id = o.getInt("id")
                files[id] = Incoming(o.optString("name", "file"), o.optLong("size", -1), o.optInt("req"), o.optString("kind"))
            }
            HubP.FILE_DATA -> { val id = ByteBuffer.wrap(p, 0, 4).int; files[id]?.write(p, 4, p.size - 4) }
            HubP.FILE_END -> files.remove(ByteBuffer.wrap(p, 0, 4).int)?.finish()
            HubP.FILE_CANCEL -> files.remove(ByteBuffer.wrap(p, 0, 4).int)?.abort()
            HubP.SCREEN_FORMAT, HubP.SCREEN_CONFIG, HubP.SCREEN_FRAME, HubP.SCREEN_DENIED,
            HubP.SCREEN_CURSOR, HubP.SCREEN_CURSOR_IMG -> screenSink?.invoke(t, p)
            HubP.VIEW_START, HubP.VIEW_KEY, HubP.VIEW_STOP -> CastService.packet(app, t)
        }
    }

    private fun event(o: JSONObject) {
        when (o.optString("e")) {
            "media" -> { media = if (o.has("title")) o else null; changed() }
            "ring" -> { ringing = o.optBoolean("on"); changed() }
            "call" -> {
                val st = o.optString("state")
                call = if (st == "idle" || st == "ended" || st.isEmpty()) null else o
                Notify.call(app, call)
                if (st == "ringing" && Store.bool(app, "speak", false)) speak("Call from ${o.optString("name").ifEmpty { o.optString("number") }}")
                changed()
            }
            "open" -> o.optString("url").takeIf { it.startsWith("http") }?.let { url ->
                // a link shared from the phone opens in the headset's browser
                try { app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
            }
        }
    }

    // ---- requests (Features on the phone) ----

    private val nextId = AtomicInteger(1)
    private val pending = HashMap<Int, (Boolean, Any?, String) -> Unit>()

    /** Ask the phone ([m] like "sms.threads"); [cb] runs on the main thread. */
    fun req(m: String, p: JSONObject = JSONObject(), cb: (ok: Boolean, data: Any?, message: String) -> Unit = { _, _, _ -> }) {
        val l = link
        if (l == null || state != State.CONNECTED) { main.post { cb(false, null, "Not connected to the phone") }; return }
        val id = nextId.getAndIncrement()
        synchronized(pending) { pending[id] = cb }
        l.json(HubP.REQ, JSONObject().put("id", id).put("m", m).put("p", p))
    }

    fun send(type: Int, p: ByteArray = ByteArray(0)) { link?.control(type, p) }
    fun backlog() = link?.backlog() ?: 0
    /** What the phone passes on for a headset (older phone apps: nothing new): "cursor", "view". */
    @Volatile var relays: Set<String> = emptySet(); private set
    fun sendJson(type: Int, o: JSONObject) { link?.json(type, o) }
    val connected get() = state == State.CONNECTED

    fun notifAction(key: String, action: String, text: String? = null) {
        sendJson(HubP.NOTIF_ACTION, JSONObject().put("key", key).put("action", action).apply { if (text != null) put("text", text) })
        if (action == "dismiss") { synchronized(notifs) { notifs.remove(key) }; Notify.cancelPhoneNotif(app, key); changed() }
    }

    // ---- clipboard ----

    @Volatile var lastClip: String? = null
    fun sendClip(text: String) {
        if (text.isEmpty() || !connected) return
        lastClip = text
        send(HubP.CLIP, text.toByteArray())
        note("Clipboard sent to the phone")
    }

    // ---- files ----

    /** Files the phone sends: by request id to whoever asked (a photo to show), else to Downloads/PhoneCast. */
    private val files = HashMap<Int, Incoming>()
    private val fileWaiters = HashMap<Int, (ByteArray?) -> Unit>()

    /** Asks for a file into memory (photos to show); [cb] on the main thread, null on failure. */
    fun fetch(m: String, p: JSONObject, cb: (ByteArray?) -> Unit) {
        val id = 900_000 + nextId.getAndIncrement()
        synchronized(fileWaiters) { fileWaiters[id] = cb }
        req(m, p.put("req", id)) { ok, _, _ -> if (!ok) synchronized(fileWaiters) { fileWaiters.remove(id) }?.invoke(null) }
    }

    /** Asks for a file to keep (Downloads/PhoneCast on the headset). */
    fun download(m: String, p: JSONObject) = req(m, p.put("req", 0)) { ok, _, msg -> if (!ok) note(msg) }

    private class Incoming(val name: String, val size: Long, val req: Int, val kind: String) {
        private val waiter: ((ByteArray?) -> Unit)? = synchronized(fileWaiters) { fileWaiters.remove(req) }
        private val mem = if (waiter != null) ByteArrayOutputStream() else null
        private var uri: Uri? = null
        private var out: OutputStream? = null
        private var got = 0L

        init {
            if (waiter == null) {
                val v = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PhoneCast")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                uri = try { app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) } catch (_: Exception) { null }
                out = uri?.let { app.contentResolver.openOutputStream(it)?.buffered(256 * 1024) }
            }
        }
        fun write(b: ByteArray, off: Int, len: Int) {
            if (mem != null) mem.write(b, off, len) else out?.write(b, off, len)
            got += len
            if (mem == null && size > 0) { transferNow = "Receiving $name ${got * 100 / size} %"; if (got * 100 / size % 10 == 0L) changed() }
        }
        fun finish() {
            if (mem != null) { val bytes = mem.toByteArray(); main.post { waiter?.invoke(bytes) }; return }
            try { out?.close() } catch (_: Exception) {}
            uri?.let { u -> app.contentResolver.update(u, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) }
            transferNow = null
            synchronized(transfers) { transfers.add(0, "↓ $name (${human(got)}) · Downloads/PhoneCast") }
            note(if (kind == "screenshot") "New phone screenshot: $name" else "Saved $name in Downloads/PhoneCast")
            changed()
        }
        fun abort() {
            if (mem != null) { main.post { waiter?.invoke(null) }; return }
            try { out?.close() } catch (_: Exception) {}
            uri?.let { try { app.contentResolver.delete(it, null, null) } catch (_: Exception) {} }
            transferNow = null; changed()
        }
    }

    /** Sends files from the headset to the phone ([dir] = a folder of the phone's file browser, else Downloads/PhoneCast). */
    fun sendFiles(uris: List<Uri>, dir: String? = null) {
        val l = link ?: return note("Not connected to the phone")
        Thread({
            for (u in uris) try {
                var name = "file"; var size = -1L
                app.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) { name = c.getString(0) ?: name; size = c.getLong(1) }
                }
                val id = nextId.getAndIncrement()
                l.json(HubP.FILE_BEGIN, JSONObject().put("id", id).put("name", name).put("size", size).apply { if (dir != null) put("dir", dir) })
                var sent = 0L
                app.contentResolver.openInputStream(u)!!.use { ins ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = ins.read(buf); if (n <= 0) break
                        l.bulk(HubP.FILE_DATA, ByteBuffer.allocate(4 + n).putInt(id).put(buf, 0, n).array())
                        sent += n
                        if (size > 0) { transferNow = "Sending $name ${sent * 100 / size} %"; changed() }
                    }
                }
                l.control(HubP.FILE_END, ByteBuffer.allocate(4).putInt(id).array())
                synchronized(transfers) { transfers.add(0, "↑ $name (${human(sent)}) · phone ${dir ?: "Downloads/PhoneCast"}") }
            } catch (e: Exception) { Log.w(TAG, "send $u", e); note("Couldn't send a file: ${e.message}") }
            transferNow = null; changed()
        }, "send-files").start()
    }

    fun human(b: Long): String = when {
        b >= 1_000_000_000 -> "%.1f GB".format(b / 1e9)
        b >= 1_000_000 -> "%.1f MB".format(b / 1e6)
        b >= 1_000 -> "%.0f KB".format(b / 1e3)
        else -> "$b B"
    }

    // ---- this headset's status for the phone (its Home card) ----

    fun sendStatus() {
        val bat = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val o = JSONObject().put("os", "quest")
        if (bat != null) {
            val scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            o.put("battery", bat.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / scale)
            o.put("charging", bat.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
        }
        if (rtt >= 0) o.put("rtt", rtt)
        sendJson(HubP.STATUS, o)
    }

    // ---- small things ----

    /** A short message in the open panels (and the log). */
    @Volatile var lastNote: Pair<Long, String>? = null; private set
    fun note(s: String) { lastNote = System.currentTimeMillis() to s; Log.i(TAG, s); changed() }

    fun speak(s: String) {
        main.post {
            val t = tts
            if (t == null) tts = TextToSpeech(app) { ok -> if (ok == TextToSpeech.SUCCESS) tts?.speak(s, TextToSpeech.QUEUE_ADD, null, "pc") }
            else t.speak(s, TextToSpeech.QUEUE_ADD, null, "pc")
        }
    }

    fun b64Bitmap(s: String?): Bitmap? = if (s.isNullOrEmpty()) null else try {
        val b = Base64.decode(s, Base64.DEFAULT); BitmapFactory.decodeByteArray(b, 0, b.size)
    } catch (_: Exception) { null }

    fun keepAlive() { if (started) main.postDelayed({ if (connected) sendStatus() }, 0) }
}

/** Keeps the link up while the headset shows PhoneCast in any panel (and for notifications in between). */
class LinkService : Service() {
    override fun onBind(i: Intent?): IBinder? = null
    private val h = Handler(Looper.getMainLooper())
    private val tick = object : Runnable { override fun run() { Phone.keepAlive(); h.postDelayed(this, 30_000) } }

    override fun onCreate() {
        super.onCreate()
        Phone.init(this)
        val n = Notification.Builder(this, Notify.CH_LINK).setSmallIcon(R.drawable.ic_stat_phonecast)
            .setContentTitle("PhoneCast").setContentText("Linked with your phone")
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE) else startForeground(1, n)
        h.post(tick)
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int = START_STICKY
    override fun onDestroy() { h.removeCallbacks(tick); super.onDestroy() }

    companion object {
        fun start(c: Context) {
            Phone.init(c)
            try { c.startForegroundService(Intent(c, LinkService::class.java)) } catch (e: Exception) { Log.w("PhoneCastQuest", "service", e) }
        }
    }
}

/** Reply / clear / open from a headset notification, and answer / decline a call. */
class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Phone.init(c)
        val key = i.getStringExtra("key") ?: ""
        when (i.action) {
            Notify.A_REPLY -> {
                val text = RemoteInput.getResultsFromIntent(i)?.getCharSequence("reply")?.toString() ?: return
                Phone.notifAction(key, "reply", text)
                Notify.cancelPhoneNotif(c, key)
            }
            Notify.A_CLEAR -> Phone.notifAction(key, "dismiss")
            Notify.A_OPEN -> Phone.notifAction(key, "open")
            Notify.A_ANSWER -> Phone.req("call.answer")
            Notify.A_DECLINE -> Phone.req("call.end")
        }
    }
}

/** Headset notifications (Horizon OS shows them in its notification panel). */
object Notify {
    const val CH_LINK = "link"; const val CH_PHONE = "phone"; const val CH_CALL = "call"
    const val A_REPLY = "de.finn.phonecast.quest.REPLY"; const val A_CLEAR = "de.finn.phonecast.quest.CLEAR"
    const val A_OPEN = "de.finn.phonecast.quest.OPEN"; const val A_ANSWER = "de.finn.phonecast.quest.ANSWER"
    const val A_DECLINE = "de.finn.phonecast.quest.DECLINE"

    fun channels(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_LINK, "Link", NotificationManager.IMPORTANCE_MIN))
        nm.createNotificationChannel(NotificationChannel(CH_PHONE, "Phone notifications", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_CALL, "Calls", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun pi(c: Context, action: String, key: String, mutable: Boolean = false): PendingIntent =
        PendingIntent.getBroadcast(c, (action + key).hashCode(), Intent(action).setPackage(c.packageName).putExtra("key", key),
            PendingIntent.FLAG_UPDATE_CURRENT or if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE)

    /** The Mac asked to see the headset: Horizon wants a tap in the headset before it shares the view. */
    fun castAsk(c: Context) {
        val open = PendingIntent.getActivity(c, 8, Intent(c, MainActivity::class.java).putExtra("open", "cast"), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        c.getSystemService(NotificationManager::class.java).notify(8, Notification.Builder(c, CH_PHONE).setSmallIcon(R.drawable.ic_stat_phonecast)
            .setContentTitle("The Mac wants to see your view").setContentText("Tap to show the headset on the Mac")
            .setContentIntent(open).setAutoCancel(true).setTimeoutAfter(60_000).build())
    }

    fun phoneNotif(c: Context, o: JSONObject, icon: Bitmap?) {
        if (!Store.bool(c, "banners", true)) return
        val key = o.optString("key")
        val b = Notification.Builder(c, CH_PHONE).setSmallIcon(R.drawable.ic_stat_phonecast)
            .setContentTitle(o.optString("title").ifEmpty { o.optString("app") })
            .setContentText(o.optString("text")).setSubText(o.optString("app"))
            .setStyle(Notification.BigTextStyle().bigText(o.optString("text")))
            .setWhen(o.optLong("when", System.currentTimeMillis())).setShowWhen(true)
            .setContentIntent(PendingIntent.getActivity(c, key.hashCode(), Intent(c, MainActivity::class.java).putExtra("section", "notifications"), PendingIntent.FLAG_IMMUTABLE))
            .setAutoCancel(true)
        if (icon != null) b.setLargeIcon(icon)
        if (o.optBoolean("reply")) b.addAction(Notification.Action.Builder(null, "Reply", pi(c, A_REPLY, key, true))
            .addRemoteInput(RemoteInput.Builder("reply").setLabel("Reply").build()).build())
        b.addAction(Notification.Action.Builder(null, "Open on phone", pi(c, A_OPEN, key)).build())
        b.addAction(Notification.Action.Builder(null, "Clear", pi(c, A_CLEAR, key)).build())
        try { c.getSystemService(NotificationManager::class.java).notify(key, 10, b.build()) } catch (_: Exception) {}
    }

    fun cancelPhoneNotif(c: Context, key: String) = try { c.getSystemService(NotificationManager::class.java).cancel(key, 10) } catch (_: Exception) {}

    fun call(c: Context, o: JSONObject?) {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (o == null) { nm.cancel(11); return }
        val who = o.optString("name").ifEmpty { o.optString("number").ifEmpty { "Unknown number" } }
        val ringing = o.optString("state") == "ringing"
        val b = Notification.Builder(c, CH_CALL).setSmallIcon(R.drawable.ic_stat_phonecast)
            .setContentTitle(if (ringing) "Call from $who" else "On a call with $who").setContentText("On your phone")
            .setOngoing(true).setCategory(Notification.CATEGORY_CALL)
            .setContentIntent(PendingIntent.getActivity(c, 11, Intent(c, MainActivity::class.java).putExtra("section", "calls"), PendingIntent.FLAG_IMMUTABLE))
        if (ringing) b.addAction(Notification.Action.Builder(null, "Answer", pi(c, A_ANSWER, "")).build())
        b.addAction(Notification.Action.Builder(null, if (ringing) "Decline" else "Hang up", pi(c, A_DECLINE, "")).build())
        try { nm.notify(11, b.build()) } catch (_: Exception) {}
    }
}
