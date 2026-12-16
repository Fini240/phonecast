package de.finn.phonecast

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.view.View
import android.widget.LinearLayout
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Locale
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * PhoneCast account (relay protocol v1): sign in once in the browser, then the phone and your computers
 * find each other through the account. A computer can send a pairing request (the QR text, end-to-end
 * encrypted with a key only the two devices can derive); the phone shows it for approval.
 *
 * Integration: `Account.Card(activity, ui)` is a self-contained view (`.view`); call `.refresh()` from
 * the 1 s tick. Everything else lives here. Signing out never unpairs anything.
 * Nothing secret is logged. The session (token + private key) is stored encrypted with a Keystore key.
 */
object Account {
    const val BASE = "https://phonecast-relay.fini240.workers.dev/account/"
    private const val SESSION_PREF = "account_session"
    private const val KS_ALIAS = "phonecast-account"
    private val DESKTOP = setOf("mac", "windows", "linux")

    class Device(val id: String, val name: String, val kind: String, val pub: String, val seen: Long)
    class Message(val from: String, val box: String)
    /** A pairing request waiting for the user's decision. */
    class Request(val from: Device, val request: String, val qr: String, val code: String, val key: ByteArray, val box: String)

    private class Session(val token: String, val id: String, val email: String, val priv: ByteArray, val pub: String)
    private class SignIn(val secret: String, val pair: KeyPair, val url: String, val code: String, val deadline: Long)
    private class Reply(val code: Int, val json: JSONObject?, val error: String?)

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()    // one request at a time
    private val rnd = SecureRandom()
    private var epoch = 0                                    // bumped on sign-in start/cancel/sign-out: stale answers are dropped
    private var session: Session? = null
    private var loaded = false
    private var signIn: SignIn? = null
    private var listInFlight = false
    private val listeners = LinkedHashSet<() -> Unit>()
    private val handled = HashSet<String>()                  // message boxes already decided/dropped
    private var dialogOpen = false
    private var dialog: AlertDialog? = null
    private var dialogReq: Request? = null
    private var dialogAct: Activity? = null

    // visible state
    var error: String? = null; private set
    var devices: List<Device> = emptyList(); private set
    var requests: List<Request> = emptyList(); private set
    var lastList = 0L; private set
    val busy get() = signIn != null
    val code get() = signIn?.code?.ifEmpty { null }
    fun signedIn(c: Context) = load(c) != null
    fun email(c: Context) = load(c)?.email ?: ""
    fun myId(c: Context) = load(c)?.id ?: ""

    fun t(en: String, de: String) = if (Locale.getDefault().language == "de") de else en

    private fun changed() { listeners.toList().forEach { it() } }

    // ---- HTTP ----

    /** Blocking; call on [io]. */
    private fun call(path: String, body: JSONObject, token: String?): Reply = try {
        val c = URL(BASE + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.connectTimeout = 15_000; c.readTimeout = 15_000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            if (token != null) c.setRequestProperty("Authorization", "Bearer $token")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.use { String(it.readBytes().take(1_000_000).toByteArray()) } ?: ""
            val j = try { JSONObject(text) } catch (_: Exception) { null }
            Reply(code, j, if (code in 200..299) null else j?.optString("error")?.takeIf { it.isNotBlank() } ?: "HTTP $code")
        } finally { c.disconnect() }
    } catch (e: Exception) { Reply(0, null, t("No connection to the account server", "Keine Verbindung zum Konto-Server")) }

    private fun async(token: String?, path: String, body: JSONObject, forEpoch: Int, done: (Reply) -> Unit) {
        io.execute {
            val r = call(path, body, token)
            main.post { if (forEpoch == epoch) done(r) }
        }
    }

    // ---- sign in ----

    fun startSignIn(c: Context) {
        if (signIn != null || load(c) != null) return
        val app = c.applicationContext
        error = null
        val my = ++epoch
        val secret = ByteArray(32).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val name = Build.MODEL.orEmpty().trim().take(64).ifEmpty { "Android phone" }
        val body = JSONObject().put("secret", secret).put("name", name).put("kind", "android").put("pub", pubB64(kp.public as ECPublicKey))
        signIn = SignIn(secret, kp, "", "", 0); changed()           // "starting" placeholder
        async(null, "start", body, my) { r ->
            val url = r.json?.optString("url").orEmpty(); val code = r.json?.optString("code").orEmpty()
            if (r.error != null || url.isEmpty() || code.isEmpty()) { signIn = null; error = r.error ?: t("Unexpected answer", "Unerwartete Antwort"); changed(); return@async }
            if (!url.startsWith(BASE)) { signIn = null; error = t("The server sent an unexpected link", "Der Server hat einen unerwarteten Link gesendet"); changed(); return@async }
            signIn = SignIn(secret, kp, url, code, System.currentTimeMillis() + 5 * 60_000L); changed()
            openBrowser(app, url)
            main.postDelayed({ poll(app, my) }, 3000)
        }
    }

    fun openBrowser(c: Context, url: String = signIn?.url ?: "") {
        if (!url.startsWith(BASE)) return
        try { c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (_: Exception) { error = t("No browser found. Copy the link from the account page.", "Kein Browser gefunden."); changed() }
    }

    fun cancelSignIn() { epoch++; signIn = null; changed() }

    private fun poll(c: Context, my: Int) {
        val s = signIn ?: return
        if (my != epoch) return
        if (System.currentTimeMillis() > s.deadline) { signIn = null; error = t("Sign-in took too long. Try again.", "Die Anmeldung hat zu lange gedauert. Versuche es erneut."); changed(); return }
        async(null, "poll", JSONObject().put("secret", s.secret), my) { r ->
            val j = r.json
            when {
                r.error == null && j?.optBoolean("pending") == true -> main.postDelayed({ poll(c, my) }, 3000)
                r.error == null && j != null -> {
                    val token = j.optString("token"); val id = j.optString("id"); val email = j.optString("email")
                    if (token.isEmpty() || !id.matches(Regex("[0-9a-f]{32}"))) { signIn = null; error = t("Unexpected answer", "Unerwartete Antwort"); changed() }
                    else {
                        val ses = Session(token, id, email, s.pair.private.encoded, pubB64(s.pair.public as ECPublicKey))
                        save(c, ses); session = ses; loaded = true; signIn = null; error = null; handled.clear(); devices = emptyList(); requests = emptyList()
                        if (Prefs.relay(c)) Relay.start(c)       // first-time relay: on by default, an explicit "off" stays off
                        changed(); refreshList(c, true)
                    }
                }
                r.code in 400..499 -> { signIn = null; error = r.error; changed() }
                else -> main.postDelayed({ poll(c, my) }, 3000)    // network hiccup or server error: keep trying until the deadline
            }
        }
    }

    /** Local sign-out first (instant), then a best-effort removal of this phone's registration. */
    fun signOut(c: Context) {
        val s = load(c)
        epoch++; session = null; loaded = true; signIn = null; devices = emptyList(); requests = emptyList(); handled.clear(); error = null; listInFlight = false; closeStaleDialog()
        c.getSharedPreferences("phonecast", Context.MODE_PRIVATE).edit().remove(SESSION_PREF).apply()
        if (s != null) io.execute { call("logout", JSONObject(), s.token) }
        changed()
    }

    // ---- signed-in calls ----

    private fun expired(c: Context) {
        epoch++; session = null; devices = emptyList(); requests = emptyList(); listInFlight = false; closeStaleDialog()
        c.getSharedPreferences("phonecast", Context.MODE_PRIVATE).edit().remove(SESSION_PREF).apply()
        error = t("You were signed out. Sign in again.", "Du wurdest abgemeldet. Melde dich erneut an."); changed()
    }

    fun preferences(a: Activity, body: JSONObject, callback: (JSONObject?, String?) -> Unit) {
        val s = load(a) ?: return
        async(s.token, "preferences", body, epoch) { r ->
            if (r.code == 401) expired(a)
            if (!a.isFinishing && !a.isDestroyed) callback(r.json, r.error)
        }
    }

    fun refreshList(c: Context, force: Boolean = false) {
        val s = load(c) ?: return
        if (listInFlight) return
        if (!force && System.currentTimeMillis() - lastList < 4500) return
        listInFlight = true; lastList = System.currentTimeMillis()
        val my = epoch
        async(s.token, "list", JSONObject(), my) { r ->
            listInFlight = false
            if (r.code == 401) { expired(c); return@async }
            val j = r.json
            if (r.error != null || j == null) { error = r.error; changed(); return@async }
            error = null
            val devs = ArrayList<Device>(); val msgs = ArrayList<Message>()
            j.optJSONArray("devices")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { o ->
                devs += Device(o.optString("id"), o.optString("name").take(64), o.optString("kind"), o.optString("pub"), o.optLong("seen")) } }
            j.optJSONArray("messages")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { o -> msgs += Message(o.optString("from"), o.optString("box")) } }
            devices = devs
            requests = msgs.mapNotNull { m -> if (m.box in handled) null else decode(s, m, devs) ?: run { handled += m.box; dismiss(c, m.from); null } }
            closeStaleDialog()
            changed()
        }
    }

    /** The prompt on screen is gone from the mailbox (computer cancelled / replaced it / signed out): close it. */
    private fun closeStaleDialog() {
        val r = dialogReq ?: return
        if (requests.none { it.box == r.box }) {
            val d = dialog; dialogOpen = false; dialog = null; dialogReq = null; dialogAct = null
            try { d?.dismiss() } catch (_: Exception) {}
        }
    }

    private fun dismiss(c: Context, from: String) {
        val s = load(c) ?: return
        async(s.token, "dismiss", JSONObject().put("from", from), epoch) { if (it.code == 401) expired(c) }
    }

    private fun sendBox(c: Context, to: String, box: String, done: (Boolean) -> Unit) {
        val s = load(c) ?: return done(false)
        async(s.token, "send", JSONObject().put("to", to).put("box", box), epoch) { r -> if (r.code == 401) expired(c); done(r.error == null) }
    }

    // ---- pairing request (computer -> phone) ----

    /** Only from desktop devices we know; anything that doesn't decrypt or doesn't look like a QR is dropped. */
    private fun decode(s: Session, m: Message, devs: List<Device>): Request? {
        val d = devs.firstOrNull { it.id == m.from && it.kind in DESKTOP && it.id != s.id } ?: return null
        return try {
            val k = sharedKey(s, d.pub, d.id, s.id)
            val j = JSONObject(String(open(k, m.box)))
            val qr = j.optString("qr"); val req = j.optString("request")
            val q = Pairing.parse(qr) ?: return null
            if (q["v"] != "1" || !req.matches(Regex("[0-9a-f]{32}"))) return null
            if (!(q["id"] ?: "").matches(Regex("[0-9a-f]{16}")) || Auth.unhex(q["k"] ?: "")?.size != 32) return null
            Request(d, req, qr, codeOf(k), k, m.box)
        } catch (_: Exception) { null }
    }

    private fun approve(a: Activity, r: Request) {
        // Only act on a request that is still current for this session (not signed out, not replaced by a newer one).
        if (!signedIn(a) || requests.none { it.box == r.box }) {
            android.widget.Toast.makeText(a, t("That request is no longer valid. Ask the computer to try again.", "Diese Anfrage ist nicht mehr gültig. Starte sie am Computer neu."), android.widget.Toast.LENGTH_LONG).show()
            return
        }
        handled += r.box
        val res = Pairing.pair(a, r.qr)
        android.widget.Toast.makeText(a, tr(res.second), android.widget.Toast.LENGTH_LONG).show()
        if (res.first) {
            val reply = JSONObject().put("request", r.request).put("phoneKey", Auth.certSha256Hex()).put("mirrorKey", Prefs.token(a))
            sendBox(a, r.from.id, seal(r.key, reply.toString().toByteArray())) { ok ->
                if (!ok) android.widget.Toast.makeText(a, t("The computer didn't get the answer. Ask it to try again.", "Der Computer hat die Antwort nicht erhalten. Starte die Anfrage dort neu."), android.widget.Toast.LENGTH_LONG).show()
            }
        }
        dismiss(a, r.from.id)
        requests = requests.filter { it !== r }; changed()
    }

    private fun decline(a: Activity, r: Request) { handled += r.box; dismiss(a, r.from.id); requests = requests.filter { it !== r }; changed() }

    private fun askNext(a: Activity) {
        // host activity died with the prompt on screen: no listener fires then, so reset here
        if (dialogOpen && (dialogAct?.isFinishing != false || dialogAct?.isDestroyed != false)) { dialogOpen = false; dialog = null; dialogReq = null; dialogAct = null }
        if (dialogOpen || a.isFinishing || a.isDestroyed) return
        val r = requests.firstOrNull() ?: return
        dialogOpen = true; dialogReq = r; dialogAct = a
        dialog = AlertDialog.Builder(a)
            .setTitle(t("Pair with ${r.from.name}?", "Mit ${r.from.name} koppeln?"))
            .setMessage(t("${r.from.name} wants to pair with this phone.\n\nThe computer must show the same code: ${r.code}\n\nOnly approve if the codes match and you started this on your computer.",
                "${r.from.name} möchte sich mit diesem Handy koppeln.\n\nDer Computer muss denselben Code zeigen: ${r.code}\n\nBestätige nur, wenn die Codes übereinstimmen und du das am Computer gestartet hast."))
            .setPositiveButton(tr("Pair")) { _, _ -> dialogOpen = false; dialogReq = null; approve(a, r) }
            .setNegativeButton(tr("Decline")) { _, _ -> dialogOpen = false; dialogReq = null; decline(a, r) }
            .setOnCancelListener { dialogOpen = false; dialogReq = null; handled += r.box; requests = requests.filter { it !== r }; changed() }   // back = not now (stays in the mailbox)
            .show()
    }

    // ---- crypto ----

    private val p256: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
    }

    private fun fixed32(b: BigInteger): ByteArray { val r = b.toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else it }; return ByteArray(32 - r.size) + r }

    private fun pubB64(k: ECPublicKey): String =
        Base64.encodeToString(byteArrayOf(4) + fixed32(k.w.affineX) + fixed32(k.w.affineY), Base64.NO_WRAP)

    private fun peerKey(b64: String): ECPublicKey {
        val b = Base64.decode(b64, Base64.DEFAULT)
        require(b.size == 65 && b[0].toInt() == 4)
        val w = ECPoint(BigInteger(1, b.copyOfRange(1, 33)), BigInteger(1, b.copyOfRange(33, 65)))
        return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(w, p256)) as ECPublicKey
    }

    private fun sharedKey(s: Session, peerPub: String, desktopId: String, androidId: String): ByteArray {
        val priv = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(s.priv))
        val ka = KeyAgreement.getInstance("ECDH"); ka.init(priv); ka.doPhase(peerKey(peerPub), true)
        val raw = ka.generateSecret().let { if (it.size < 32) ByteArray(32 - it.size) + it else it }
        return MessageDigest.getInstance("SHA-256").digest(raw + "phonecast-v1:$desktopId:$androidId".toByteArray())
    }

    private fun codeOf(k: ByteArray) = MessageDigest.getInstance("SHA-256").digest(k).take(4).joinToString("") { "%02X".format(it) }

    private fun seal(k: ByteArray, plain: ByteArray): String {
        val n = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, n))
        return Base64.encodeToString(n + c.doFinal(plain), Base64.NO_WRAP)
    }

    private fun open(k: ByteArray, box: String): ByteArray {
        val b = Base64.decode(box, Base64.DEFAULT)
        require(b.size >= 12 + 16)
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, b, 0, 12))
        return c.doFinal(b, 12, b.size - 12)
    }

    // ---- storage (Keystore AES key wraps the session JSON) ----

    private fun storeKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KS_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KS_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    private fun save(c: Context, s: Session) {
        val j = JSONObject().put("token", s.token).put("id", s.id).put("email", s.email)
            .put("priv", Base64.encodeToString(s.priv, Base64.NO_WRAP)).put("pub", s.pub)
        val ci = Cipher.getInstance("AES/GCM/NoPadding"); ci.init(Cipher.ENCRYPT_MODE, storeKey())
        val out = Base64.encodeToString(ci.iv + ci.doFinal(j.toString().toByteArray()), Base64.NO_WRAP)
        c.getSharedPreferences("phonecast", Context.MODE_PRIVATE).edit().putString(SESSION_PREF, out).apply()
    }

    private fun load(c: Context): Session? {
        if (loaded) return session
        loaded = true
        session = try {
            val raw = c.getSharedPreferences("phonecast", Context.MODE_PRIVATE).getString(SESSION_PREF, null)
            if (raw == null) null else {
                val b = Base64.decode(raw, Base64.DEFAULT)
                val ci = Cipher.getInstance("AES/GCM/NoPadding"); ci.init(Cipher.DECRYPT_MODE, storeKey(), GCMParameterSpec(128, b, 0, 12))
                val j = JSONObject(String(ci.doFinal(b, 12, b.size - 12)))
                Session(j.getString("token"), j.getString("id"), j.optString("email"), Base64.decode(j.getString("priv"), Base64.DEFAULT), j.getString("pub"))
            }
        } catch (_: Exception) { null }
        return session
    }

    // ---- UI ----

    /** A card for Settings / unpaired Home. Create one per placement; call [refresh] from the tick. */
    class Card(private val a: Activity, private val u: Ui) {
        private val status = u.label("", 15f, secondary = true)
        private val codeView = u.label("", 30f, bold = true).apply { letterSpacing = 0.15f }
        private val note = u.label("", 13f, secondary = true)
        private val err = u.label("", 14f).apply { setTextColor(u.red) }
        private val rows = u.Rows()
        private val signInBtn = u.primary(t("Sign in with Google", "Mit Google anmelden")) { startSignIn(a) }
        private val browserBtn = u.tonal(t("Open the browser page again", "Browser-Seite erneut öffnen")) { openBrowser(a) }
        private val cancelBtn = u.quiet(t("Cancel", "Abbrechen")) { cancelSignIn() }
        private val backup = u.details(t("Mirror quality backup", "Sicherung der Spiegelqualität"),
            u.tonal(t("Back up quality settings", "Qualität sichern")) { SettingsSync.push(a) },
            u.tonal(t("Restore quality settings", "Qualität wiederherstellen")) { SettingsSync.pull(a) })
        private val refreshBtn = u.tonal(t("Refresh", "Aktualisieren")) { refreshList(a, true) }
        private val outBtn = u.quiet(t("Sign out", "Abmelden"), u.red) {
            AlertDialog.Builder(a).setTitle(t("Sign out?", "Abmelden?"))
                .setMessage(t("This removes the phone from your account. Computers you already paired stay paired until you remove them under Paired computers.",
                    "Das Handy wird aus dem Konto entfernt. Bereits gekoppelte Computer bleiben gekoppelt, bis du sie unter „Gekoppelte Computer“ entfernst."))
                .setPositiveButton(t("Sign out", "Abmelden")) { _, _ -> signOut(a) }
                .setNegativeButton(tr("Cancel"), null).show()
        }
        val view: View = u.card(u.title(t("PhoneCast account", "PhoneCast-Konto")), status, codeView, note, err, rows.view,
            signInBtn, browserBtn, cancelBtn, refreshBtn, backup, outBtn)
        private val onChange = { render() }

        init {
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) { listeners += onChange; render() }
                override fun onViewDetachedFromWindow(v: View) { listeners -= onChange }
            })
        }

        /** From the activity tick: lists devices every ~5 s, only while this card is on screen. */
        fun refresh() {
            if (signedIn(a) && view.isShown) { refreshList(a); askNext(a) }
            render()
        }

        private fun render() {
            val on = signedIn(a); val starting = busy
            val c = code
            u.gone(signInBtn, on || starting); u.gone(cancelBtn, !starting)
            u.gone(browserBtn, c == null); u.gone(codeView, c == null)
            u.gone(backup, !on); u.gone(refreshBtn, !on); u.gone(outBtn, !on); u.gone(rows.view, !on)
            u.gone(err, error == null); err.text = error ?: ""
            when {
                starting -> {
                    status.text = if (c == null) t("Starting…", "Starte …") else t("Finish signing in in your browser. The page must show this code:", "Melde dich im Browser an. Die Seite muss diesen Code zeigen:")
                    codeView.text = c ?: ""
                    note.text = ""
                }
                on -> {
                    status.text = t("Signed in as ${email(a)}", "Angemeldet als ${email(a)}")
                    note.text = t("Your computers with PhoneCast find this phone through your account. Signing out doesn't unpair anything.",
                        "Deine Computer mit PhoneCast finden dieses Handy über das Konto. Abmelden löst keine Kopplung.")
                    val me = myId(a)
                    rows.set(devices.filter { it.id != me }.map { d ->
                        val ago = (System.currentTimeMillis() - d.seen) / 60_000
                        Ui.Row(d.name, if (ago < 2) t("online", "online") else if (ago < 60) t("$ago min ago", "vor $ago Min.") else t("a while ago", "vor längerer Zeit"), if (ago < 2) u.green else u.grey)
                    }, t("No other devices yet. Sign in on your computer too.", "Noch keine anderen Geräte. Melde dich auch am Computer an."))
                }
                else -> {
                    status.text = t("Sign in to let your computers find this phone and pair without scanning a code.", "Melde dich an, damit deine Computer dieses Handy finden und ohne QR-Code koppeln können.")
                    note.text = t("Optional. Scanning a QR code still works without an account.", "Optional. Das Scannen eines QR-Codes funktioniert weiterhin ohne Konto.")
                }
            }
        }
    }
}
