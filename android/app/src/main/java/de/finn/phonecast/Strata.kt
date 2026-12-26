package de.finn.phonecast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Chats with the Strata models on the PC. They live on the dashboard, which runs on a box that is always on: it wakes
 * the PC, loads the model and writes the answer, so this phone may sleep or lose its network meanwhile. Every chat is
 * also kept here on the phone and can be read without any connection.
 */
object Strata {
    /** An answer being written, or how the last one ended. */
    class Live(val time: Long = 0) {
        @Volatile var active = true
        @Volatile var phase = "starting"
        @Volatile var pct = -1.0
        @Volatile var detail = ""
        /** The PC would have to do something that needs the user's word: "windows" or "engine". */
        @Volatile var need: String? = null
        @Volatile var text = ""
        @Volatile var reasoning = ""
        @Volatile var tools = JSONArray()
        /** The dashboard itself doesn't answer right now; the answer goes on there. */
        @Volatile var lost = false
        val since = System.currentTimeMillis()
    }

    class Model(val id: String, val label: String)
    class Refused(msg: String, val code: Int) : IOException(msg)

    private lateinit var app: Context
    private lateinit var dir: File
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(3)
    private val prefs get() = app.getSharedPreferences("strata", Context.MODE_PRIVATE)

    /** id, title, updated, model, count: newest first. */
    @Volatile var chats: List<JSONObject> = emptyList(); private set
    @Volatile var models: List<Model> = emptyList(); private set
    val live = ConcurrentHashMap<String, Live>()
    private val following = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var lastSync = 0L
    @Volatile private var syncing = false
    /** The chat on screen: no notification for it. */
    @Volatile var foreground: String? = null

    private val listeners = LinkedHashSet<(String, String?) -> Unit>()
    /** what: "list", "chat" (stored messages changed) or "live" (the answer grew), with the chat's id. */
    fun listen(l: (String, String?) -> Unit) { listeners += l }
    fun unlisten(l: (String, String?) -> Unit) { listeners -= l }
    private fun tell(what: String, id: String? = null) { main.post { listeners.toList().forEach { it(what, id) } } }

    fun init(c: Context) {
        if (::app.isInitialized) return
        app = c.applicationContext
        dir = File(app.filesDir, "strata").apply { mkdirs() }
        chats = try { arr(JSONArray(File(dir, "index.json").readText())) } catch (_: Exception) { emptyList() }
        readModels(try { JSONArray(prefs.getString("models", "[]")) } catch (_: Exception) { JSONArray() })
    }

    /** Show the page: this dashboard has Strata (now or the last time we asked), or there are chats to read. */
    val known: Boolean get() = prefs.getBoolean("known", false) || chats.isNotEmpty()

    /** The model, thinking level and web search for new questions. */
    var model: String
        get() = prefs.getString("model", "") ?: ""
        set(v) = prefs.edit().putString("model", v).apply()
    var thinking: String
        get() = prefs.getString("thinking", "low") ?: "low"
        set(v) = prefs.edit().putString("thinking", v).apply()
    var web: Boolean
        get() = prefs.getBoolean("web", true)
        set(v) = prefs.edit().putBoolean("web", v).apply()

    fun label(id: String): String = models.firstOrNull { it.id == id }?.label ?: id

    private fun arr(a: JSONArray) = (0 until a.length()).mapNotNull { a.optJSONObject(it) }

    private fun readModels(a: JSONArray) {
        val m = arr(a).map { Model(it.optString("id"), it.optString("label").ifEmpty { it.optString("id") }) }.filter { it.id.isNotEmpty() }
        if (m.isNotEmpty()) models = m
    }

    /** Once a second while the app is open: what the dashboard says about the PC. A sleeping PC reports no models: keep the last list. */
    fun onStats(s: JSONObject?) {
        s ?: return
        if (!prefs.getBoolean("known", false) && s.optString("strata_url").let { it.isNotEmpty() && it != "null" }) prefs.edit().putBoolean("known", true).apply()
        val a = s.optJSONArray("strata_models") ?: return
        if (a.length() > 0 && a.toString() != prefs.getString("models", "")) { prefs.edit().putString("models", a.toString()).apply(); readModels(a); tell("list") }
    }

    // ---- the copy on this phone ----

    private fun file(id: String) = File(dir, "c_" + id.filter { it.isLetterOrDigit() || it == '-' } + ".json")

    private fun write(f: File, s: String) {
        val t = File(f.path + ".part")
        t.writeText(s)
        if (!t.renameTo(f)) { f.delete(); t.renameTo(f) }
    }

    fun chat(id: String): JSONObject? = try { JSONObject(file(id).readText()) } catch (_: Exception) { null }
    fun messages(c: JSONObject?): List<JSONObject> = c?.optJSONArray("messages")?.let { arr(it) } ?: emptyList()

    @Synchronized private fun edit(id: String, f: (JSONObject) -> Unit) {
        val c = chat(id) ?: JSONObject().put("id", id).put("messages", JSONArray())
        f(c)
        write(file(id), c.toString())
    }

    @Synchronized private fun setIndex(l: List<JSONObject>) {
        chats = l.sortedByDescending { it.optDouble("updated", 0.0) }
        write(File(dir, "index.json"), JSONArray(chats).toString())
    }

    /** Store the dashboard's copy, keeping questions that never got there. */
    @Synchronized private fun store(id: String, server: JSONObject) {
        val have = messages(server).mapNotNull { m -> m.optString("mid").takeIf { it.isNotEmpty() } }.toSet()
        val waiting = messages(chat(id)).filter { it.has("unsent") && it.optString("mid") !in have }
        waiting.forEach { server.getJSONArray("messages").put(it) }
        write(file(id), server.toString())
    }

    /** All text of a chat for the search, in lower case; read once per version of the chat. */
    private val texts = ConcurrentHashMap<String, Pair<Double, String>>()
    fun matches(c: JSONObject, q: String): Boolean {
        if (c.optString("title").lowercase().contains(q)) return true
        val id = c.optString("id")
        val v = c.optDouble("updated", 0.0)
        val t = texts[id]?.takeIf { it.first == v } ?: (v to messages(chat(id)).joinToString("\n") { it.optString("text") }.lowercase()).also { texts[id] = it }
        return t.second.contains(q)
    }

    // ---- the dashboard ----

    private fun http(method: String, path: String, body: JSONObject? = null, read: Int = 15000): String {
        val base = Dashboard.base.ifEmpty { throw IOException(tr("No dashboard address is set.")) }
        val c = URL("$base/api/$path").openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 5000; c.readTimeout = read
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                val b = body.toString().toByteArray()
                c.setFixedLengthStreamingMode(b.size)
                c.outputStream.use { it.write(b) }
            }
            val code = c.responseCode
            val t = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            if (code < 400) return t
            val why = try { JSONObject(t).optJSONObject("error")?.optString("message") } catch (_: Exception) { null }
            throw Refused(if (code == 403) tr("The dashboard only answers over Tailscale. Turn it on, on this phone.") else why ?: "HTTP $code", code)
        } finally { c.disconnect() }
    }

    /** Tailscale gives every device an address in 100.64.0.0/10. */
    val tailscaleOff: Boolean get() {
        val host = Uri.parse(Dashboard.base).host ?: return false
        fun ts(ip: String): Boolean { val p = ip.split('.').mapNotNull { it.toIntOrNull() }; return p.size == 4 && p[0] == 100 && p[1] in 64..127 }
        if (!ts(host) && !host.endsWith(".ts.net")) return false
        return try { NetworkInterface.getNetworkInterfaces().toList().none { n -> n.isUp && n.inetAddresses.toList().any { ts(it.hostAddress ?: "") } } } catch (_: Exception) { false }
    }

    /** Bring the phone's copy up to date: the list, then every chat that changed. At most every 15 s unless [force]d. */
    fun sync(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (syncing || Dashboard.base.isEmpty() || (!force && now - lastSync < 15000)) return
        syncing = true; lastSync = now
        io.execute {
            try {
                val list = arr(JSONArray(http("GET", "chats"))).filter { it.optString("target").let { t -> t.isEmpty() || t == "null" || t == "model" } }
                val old = chats.associateBy { it.optString("id") }
                val ids = list.map { it.optString("id") }.toSet()
                // the first time the titles come at once, the chats behind them follow
                if (chats.isEmpty() && list.isNotEmpty()) { setIndex(list); tell("list") }
                for (c in list) {
                    val id = c.optString("id")
                    if (c.has("job")) follow(id)
                    else if (old[id]?.optDouble("updated") != c.optDouble("updated") || !file(id).exists()) {
                        try { store(id, JSONObject(http("GET", "chats/$id"))) } catch (_: Refused) { continue }   // one bad chat doesn't hold up the rest
                        tell("chat", id)
                    }
                }
                // gone on the dashboard: gone here too, except chats it has never seen. An empty answer is more likely
                // a dashboard that lost its disk than somebody deleting everything, so it deletes nothing.
                val keep = chats.filter { c -> c.optString("id") !in ids && (list.isEmpty() || c.optBoolean("local")) }
                if (list.isNotEmpty()) old.keys.filter { id -> id !in ids && keep.none { it.optString("id") == id } }.forEach { file(it).delete(); live.remove(it) }
                setIndex(list + keep)
                tell("list")
            } catch (_: Exception) {
            } finally { syncing = false }
        }
    }

    /** A chat was opened: its newest version, and whether an answer is under way (or waits for the user's word). */
    fun refresh(id: String) {
        if (Dashboard.base.isEmpty() || id in following) return
        io.execute {
            try {
                val o = JSONObject(http("GET", "chats/$id/live"))
                if (o.optBoolean("active")) { follow(id); return@execute }
                if (o.optString("phase") == "needs") { live[id] = Live().also { apply(it, o) }; tell("live", id) }
                val c = try { JSONObject(http("GET", "chats/$id")) } catch (e: Refused) { if (e.code == 404) return@execute else throw e }
                if (c.optDouble("updated") != chat(id)?.optDouble("updated")) { store(id, c); tell("chat", id) }
            } catch (_: Exception) {}
        }
    }

    fun newId() = System.currentTimeMillis().toString(36) + "-" + UUID.randomUUID().toString().take(6)

    /**
     * Ask. [keep] = go on after that many messages (edit or try again), dropping the rest; without [text] the last
     * question is answered (again). [allow] = what the user agreed to.
     */
    fun send(id: String, text: String?, images: List<JSONObject> = emptyList(), files: List<JSONObject> = emptyList(), keep: Int? = null, allow: List<String> = emptyList()) {
        val body = JSONObject().put("thinking", thinking).put("web", web)
        if (model.isNotEmpty()) body.put("model", model)
        if (keep != null) body.put("keep", keep)
        if (allow.isNotEmpty()) body.put("allow", JSONArray(allow))
        val now = System.currentTimeMillis()
        val asks = text != null || images.isNotEmpty() || files.isNotEmpty()
        val mid = UUID.randomUUID().toString()
        if (asks) body.put("text", text ?: "").put("mid", mid).put("images", JSONArray(images)).put("files", JSONArray(files))
        edit(id) { c ->
            val msgs = messages(c).let { m -> if (keep != null) m.take(keep) else m }.toMutableList()
            if (asks) msgs += JSONObject().put("role", "user").put("text", text ?: "").put("time", now).put("mid", mid)
                .put("images", JSONArray(images)).put("files", JSONArray(files)).put("unsent", "").apply { if (keep != null) put("keep", keep) }
            c.put("messages", JSONArray(msgs))
        }
        if (chats.none { it.optString("id") == id })
            setIndex(chats + JSONObject().put("id", id).put("title", (text ?: "").lineSequence().first().take(60).ifBlank { tr("New chat") })
                .put("updated", now / 1000.0).put("count", 1).put("local", true))
        tell("list")
        post(id, body, if (asks) mid else null)
    }

    /** A question that never reached the dashboard: once more, with the same id, so it can't be asked twice. */
    fun resend(id: String, m: JSONObject) {
        val body = JSONObject().put("thinking", thinking).put("web", web).put("text", m.optString("text")).put("mid", m.optString("mid"))
            .put("images", m.optJSONArray("images") ?: JSONArray()).put("files", m.optJSONArray("files") ?: JSONArray())
        if (model.isNotEmpty()) body.put("model", model)
        if (m.has("keep")) body.put("keep", m.optInt("keep"))
        post(id, body, m.optString("mid"))
    }

    fun dropUnsent(id: String, mid: String) { edit(id) { c -> c.put("messages", JSONArray(messages(c).filterNot { it.optString("mid") == mid && it.has("unsent") })) }; tell("chat", id) }

    private fun unsent(id: String, mid: String?, why: String?) {
        if (mid != null) edit(id) { c -> messages(c).firstOrNull { it.optString("mid") == mid }?.let { if (why == null) it.remove("unsent") else it.put("unsent", why) } }
    }

    private fun post(id: String, body: JSONObject, mid: String?) {
        live[id] = Live()
        unsent(id, mid, "")
        tell("chat", id)
        io.execute {
            try {
                http("POST", "chats/$id/send", body, 60000)
                unsent(id, mid, null)
                follow(id)
            } catch (e: Exception) {
                val why = if (e is Refused) e.message!! else if (tailscaleOff) tr("Tailscale is off on this phone.") else tr("The dashboard doesn't answer.")
                if (mid != null) { live.remove(id); unsent(id, mid, why) }
                else live[id] = Live().apply { active = false; phase = "error"; detail = why }
                tell("chat", id)
            }
        }
    }

    fun stop(id: String) { io.execute { try { http("POST", "chats/$id/stop", JSONObject()) } catch (_: Exception) {} } }

    fun rename(id: String, title: String, done: (String?) -> Unit) = change(done) { http("PUT", "chats/$id", JSONObject().put("title", title)); lastSync = 0; sync() }

    fun delete(id: String, done: (String?) -> Unit) = change(done) {
        // a chat that never left the phone is only here
        if (chats.firstOrNull { it.optString("id") == id }?.optBoolean("local") != true) http("DELETE", "chats/$id")
        file(id).delete(); live.remove(id); texts.remove(id)
        setIndex(chats.filterNot { it.optString("id") == id })
        tell("list")
    }

    private fun change(done: (String?) -> Unit, f: () -> Unit) = io.execute {
        val err = try { f(); null } catch (e: Refused) { e.message } catch (_: Exception) { tr("The dashboard doesn't answer.") }
        main.post { done(err) }
    }

    private fun apply(l: Live, o: JSONObject) {
        l.text = l.text.take(MdParse.cut(l.text, o.optInt("t"))) + o.optString("text")
        l.reasoning = l.reasoning.take(MdParse.cut(l.reasoning, o.optInt("r"))) + o.optString("reasoning")
        l.pct = o.optDouble("pct", -1.0).let { if (it.isNaN()) -1.0 else it }
        l.detail = o.optString("detail")
        l.need = o.optString("need").takeIf { it.isNotEmpty() && it != "null" }
        l.tools = o.optJSONArray("tools") ?: JSONArray()
        l.lost = false
        l.phase = o.optString("phase", "none")
        l.active = o.optBoolean("active")
    }

    /** Read an answer as it is written, until it ends. A lost network only pauses this: the dashboard goes on alone. */
    private fun follow(id: String) {
        if (!following.add(id)) return
        Thread({
            val l = Live()
            var seen = false
            try {
                var rev = -1; var t = 0; var r = 0; var fails = 0
                while (fails < 90) {
                    val o = try { JSONObject(http("GET", "chats/$id/live?rev=$rev&t=$t&r=$r", null, 35000)) }
                    catch (e: Refused) { if (e.code == 404) break; fails++; null } catch (_: Exception) { fails++; null }
                    if (o == null) { l.lost = true; if (seen) tell("live", id); Thread.sleep(minOf(1000L * fails, 10000L)); continue }
                    fails = 0
                    if (o.optString("phase") == "none") { l.active = false; break }   // the dashboard was restarted
                    rev = o.optInt("rev"); t = o.optInt("tn"); r = o.optInt("rn")
                    apply(l, o)
                    live[id] = l; seen = true
                    if (!l.active) break
                    tell("live", id)
                    Thread.sleep(60)
                }
            } catch (_: InterruptedException) {
            } finally { following.remove(id) }
            finish(id, l)
        }, "strata-$id").start()
    }

    private fun finish(id: String, l: Live) {
        val ended = !l.active
        // the stored chat replaces the live text in one step; without it the live text stays on screen
        val got = ended && try { store(id, JSONObject(http("GET", "chats/$id"))); true } catch (_: Exception) { false }
        if (ended && l.phase != "needs" && got) live.remove(id)
        l.active = false
        if (!ended && live[id] === l) live.remove(id)
        tell("chat", id)
        sync(force = true)
        if (ended && foreground != id && l.phase in listOf("done", "error", "needs")) main.post { alert(id, l) }
    }

    // ---- "your answer is there" ----

    const val EXTRA_CHAT = "strataChat"
    private const val CHANNEL = "strata"
    private fun notifId(id: String) = 80000 + (id.hashCode() and 0xFFFF)

    private fun alert(id: String, l: Live) {
        val nm = app.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) nm.createNotificationChannel(NotificationChannel(CHANNEL, tr("Strata answers"), NotificationManager.IMPORTANCE_DEFAULT))
        val body = when (l.phase) { "done" -> Speech.clean(l.text).trim().take(400); "needs" -> tr("Needs your OK to go on: {0}", tr(l.detail)); else -> tr("No answer: {0}", l.detail) }
        val open = Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .setData(Uri.parse("phonecast://strata/$id")).putExtra(EXTRA_CHAT, id)
        nm.notify(notifId(id), Notification.Builder(app, CHANNEL).setSmallIcon(R.drawable.ic_tab_strata)
            .setContentTitle(chats.firstOrNull { it.optString("id") == id }?.optString("title") ?: "Strata")
            .setContentText(body).setStyle(Notification.BigTextStyle().bigText(body)).setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(app, notifId(id), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build())
    }

    fun clearNotification(id: String) = app.getSystemService(NotificationManager::class.java).cancel(notifId(id))
}
