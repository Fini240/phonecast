package de.finn.phonecast

import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/*
 * The rules for AI agents on the computer that operate this phone (PhoneAgent.kt). Nothing in this file touches
 * Android, so all of it is covered by plain JVM tests (PhoneAgentPolicyTest). The rules live on the phone and not
 * in the computer's tools, because text on the screen is untrusted and may talk the agent into anything.
 */

/** A refusal the agent gets to read. The texts are fixed: never put screen contents or typed text in one (they get logged). */
class AgentRefused(val code: String, message: String) : Exception(message)

/** One accessibility node, copied. [key] identifies the live node (AccessibilityNodeInfo; anything with equals in tests). */
class UiNode(
    val key: Any, val win: Int, val pkg: String, val cls: String = "", val viewId: String = "",
    val text: String = "", val desc: String = "", val hint: String = "",
    /** What Android calls the click ("double-tap to send"), the state and the tooltip. */
    val extra: String = "",
    val l: Int = 0, val t: Int = 0, val r: Int = 0, val b: Int = 0,
    val clickable: Boolean = false, val editable: Boolean = false, val scrollable: Boolean = false,
    val enabled: Boolean = true, val checked: Boolean = false,
    /** Password or other secret: such a node never carries text ([PhoneAgentPolicy.secretField]). */
    val secret: Boolean = false,
) {
    var parent: UiNode? = null
        private set
    /** Something in here was left out: it belongs to a blocked app (a widget of it on the home screen). */
    var gap = false
    val children = ArrayList<UiNode>()
    fun add(c: UiNode): UiNode { c.parent = this; children.add(c); return this }

    val own: List<String> get() = listOf(text, desc, extra, hint).filter { it.isNotBlank() }
    /** This node and everything in it, in reading order. */
    fun all(max: Int = Int.MAX_VALUE): List<UiNode> {
        val out = ArrayList<UiNode>()
        fun go(n: UiNode) { if (out.size >= max) return; out.add(n); n.children.forEach { go(it) } }
        go(this)
        return out
    }
}

/** What the app in front shows right now. [site]: the web address when it's a browser. */
class UiScreen(val pkg: String, val app: String, val root: UiNode, val site: String? = null, val cut: Boolean = false) {
    val nodes: List<UiNode> by lazy { root.all() }
    /** The page's or chat's name (first text near the top, outside lists): two chats look the same except for this. */
    val title: String by lazy {
        val limit = root.t + (root.b - root.t) / 5
        nodes.firstOrNull { n ->
            n.text.any { it.isLetter() } && !n.editable && !n.secret && n.t <= limit &&
                generateSequence(n.parent) { it.parent }.none { it.scrollable }
        }?.text ?: ""
    }
}

/** The screen as the agent last read it. Its refs ("s3-12") work only while the same thing is still there. */
class UiSnapshot(val id: Int, val screen: UiScreen, val listed: List<UiNode>) {
    fun ref(i: Int) = "s$id-$i"
}

sealed class Verdict {
    object Allow : Verdict()
    /** Ask on the phone first. */
    object Confirm : Verdict()
    class Block(val why: String) : Verdict()
}

object PhoneAgentPolicy {

    // ---------------- apps ----------------

    private val blockedApps = listOf(
        // PhoneCast itself (its own Allow buttons, pairing, permissions)
        "de.finn.phonecast",
        // notification shade, lock screen, biometric prompts, quick settings; system dialogs and the share sheet
        "com.android.systemui", "android", "com.android.keyguard", "com.android.intentresolver", "com.google.android.intentresolver",
        // Settings, including the accessibility and notification-access pages
        "com.android.settings", "com.samsung.android.settings", "com.samsung.accessibility", "com.samsung.android.app.telephonyui",
        "com.google.android.settings", "com.samsung.android.lool", "com.samsung.android.sm", "com.samsung.android.app.routines",
        // installing apps, permissions, stores, Play Protect and Google's own credential and consent pages
        "com.android.packageinstaller", "com.google.android.packageinstaller", "com.samsung.android.packageinstaller",
        "com.android.permissioncontroller", "com.google.android.permissioncontroller", "com.samsung.android.permissioncontroller",
        "com.android.vending", "com.google.android.gms", "com.google.android.gsf", "com.sec.android.app.samsungapps", "org.fdroid.fdroid", "com.aurora.store",
        "com.android.credentialmanager", "com.android.keychain", "com.android.certinstaller", "com.android.managedprovisioning",
        "com.android.companiondevicemanager", "com.android.vpndialogs", "com.android.shell", "com.samsung.android.biometrics",
        "com.samsung.knox", "com.samsung.android.knox", "com.samsung.android.mobileservice", "com.osp.app.signin", "com.termux",
        // payment, wallets, passwords, codes
        "com.samsung.android.samsungpass", "com.samsung.android.samsungpassautofill", "com.samsung.android.spay", "com.samsung.android.spayfw",
        "com.google.android.apps.walletnfcrel", "com.google.android.apps.nbu.paisa.user", "com.google.android.apps.authenticator2",
        "com.azure.authenticator", "com.authy.authy", "com.beemdevelopment.aegis", "com.duosecurity.duomobile", "com.okta.android.auth",
        "com.x8bit.bitwarden", "com.bitwarden", "com.onepassword.android", "com.agilebits.onepassword", "com.lastpass.lpandroidapp",
        "com.dashlane", "com.callpod.android_apps.keeper", "keepass2android.keepass2android", "com.kunzisoft.keepass", "proton.android.pass",
        "de.traderepublic.app", "de.number26.android", "de.fiduciagad", "de.dkb", "de.ing", "com.starfinanz", "de.commerzbanking", "de.comdirect",
        "com.db.pwcc", "com.db.pbc", "de.postbank", "com.revolut", "com.transferwise", "com.wise", "com.venmo", "com.squareup.cash",
        "com.coinbase", "com.binance", "io.metamask", "com.wallet.crypto.trustapp", "com.myklarna", "com.satispay", "eu.scalable", "de.governikus.ausweisapp2",
    )
    private val blockedAppWords = listOf("bank", "sparkasse", "wallet", "paypal", "klarna", "authenticator", "authentifi", "password", "passwort",
        "kennwort", "keepass", "crypto", "bitcoin", "broker", "trading", "giropay", "wero", "payment", "securego", "pushtan", "phototan",
        "permissioncontroller", "packageinstaller", "biometric")
    private val blockedAppTokens = setOf("tan", "otp", "totp", "2fa", "pay", "vault", "pass", "finanzen", "finance", "depot", "banking", "settings", "einstellungen")

    /** Why the agent may neither see nor touch this app, or null. [label] is the app's name on the phone. */
    fun appBlock(pkg: String, label: String = ""): String? {
        val p = pkg.trim().lowercase(Locale.ROOT)
        if (p.isEmpty()) return "This screen is off limits for agents."
        val hit = blockedApps.any { p == it || (it != "android" && p.startsWith("$it.")) } || run {
            val name = plain(label)
            blockedAppWords.any { p.contains(it) || name.contains(it) } ||
                (p.split('.', '_', '-') + words(label)).any { it in blockedAppTokens }
        }
        return if (hit) "This app is off limits for agents (system, settings, payment, banking or passwords). Press home or open another app." else null
    }

    private val blockedSiteWords = listOf("bank", "sparkasse", "paypal", "klarna", "wallet", "stripe", "giropay", "traderepublic", "revolut",
        "coinbase", "binance", "n26", "wise.com", "bitwarden", "1password", "lastpass", "dashlane", "scalable.capital", "passwords.google",
        "accounts.google", "myaccount.google", "pay.google", "wallet.google", "login.microsoft", "account.microsoft", "appleid.apple", "account.apple")
    private val blockedSiteTokens = setOf("ing", "dkb", "comdirect", "consors", "postbank", "pay", "checkout", "banking")

    fun siteBlock(address: String?): String? {
        val h = host(address) ?: return null
        return if (blockedSiteWords.any { h.contains(it) } || h.split('.', '-').any { it in blockedSiteTokens })
            "This website is off limits for agents (payment, banking or account sign-in)." else null
    }

    private val hostish = Regex("""^(?:[a-z][a-z0-9+.-]*://)?(?:[^/@\s]*@)?([\p{L}0-9-]+(?:\.[\p{L}0-9-]+)+)(?::\d+)?(?:[/?#]\S*)?$""")
    private fun host(s: String?): String? = s?.let { hostish.find(strip(it).trim().lowercase(Locale.ROOT))?.groupValues?.get(1) }

    private val address = Regex("""(?:[\p{L}0-9_-]+\.)+\p{L}{2,}|\b\d{1,3}(?:\.\d{1,3}){3}\b""")
    /** Everything in [s] that a browser could take for a server's name ("9.99" isn't one). */
    private fun hosts(s: String) = address.findAll(strip(s).lowercase(Locale.ROOT)).map { it.value }.toList()
    private fun hasAddress(s: String) = s.contains("://") || hosts(s).isNotEmpty()

    /**
     * An address typed into a field carries whatever is in it to its server, and the browser's suggestion row opens it
     * just like Enter does. So a label that repeats the typed address asks first.
     */
    private fun opensTyped(s: UiScreen, labels: List<String>): Boolean {
        val typed = s.nodes.filter { it.editable && !it.secret && hasAddress(it.text) }.map { strip(it.text).lowercase(Locale.ROOT).trim() }
        return typed.any { t -> labels.any { l ->
            val x = strip(l).lowercase(Locale.ROOT)
            x.contains(t.take(24)) || hosts(t).any { x.contains(it) } || (t.contains("://") && x.contains("://"))
        } }
    }

    // ---------------- text ----------------

    /** Compatibility forms folded (full-width, ligatures), invisible characters gone: what the eye sees. */
    private fun strip(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKC).filter { Character.getType(it) != Character.FORMAT.toInt() && it != '\u00AD' && it != '\u034F' }

    /** Lower case without accents: "Löschen" -> "loschen", "Straße" -> "strasse". */
    fun plain(s: String): String = Normalizer.normalize(strip(s), Normalizer.Form.NFD)
        .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }.lowercase(Locale.ROOT).replace("ß", "ss")

    /** Words of a label or a view id ("btnSend_message" -> btn, send, message; "S E N D" -> send). */
    fun words(s: String): List<String> {
        val split = strip(s).replace(Regex("(?<=[\\p{Ll}0-9])(?=\\p{Lu})"), " ")
        val raw = plain(split).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        val out = ArrayList<String>()
        var i = 0
        while (i < raw.size) {
            var j = i
            while (j < raw.size && raw[j].length == 1 && raw[j][0].isLetter()) j++
            if (j - i >= 3) { out += raw.subList(i, j).joinToString(""); i = j } else out += raw[i++]
        }
        return out
    }

    private fun idName(viewId: String) = viewId.substringAfterLast('/')

    // ---------------- secrets ----------------

    private const val TYPE_CLASS_TEXT = 1
    private const val TYPE_CLASS_NUMBER = 2
    private val secretWords = listOf("password", "passwort", "kennwort", "passcode", "passphrase", "kontrasena", "mot de passe", "security code",
        "sicherheitscode", "verification code", "bestatigungscode", "einmalcode", "one-time", "one time code", "sms code", "card number", "kartennummer", "zugangscode", "recovery", "seed phrase")
    private val secretTokens = setOf("pin", "puk", "otp", "totp", "tan", "cvv", "cvc", "cvn", "2fa", "mfa", "iban", "pwd", "passwd", "secret")

    /** A field whose contents nobody but the user may see. Called before any text is copied out of the node. */
    fun secretField(password: Boolean, editable: Boolean, inputType: Int, viewId: String, vararg about: String): Boolean {
        if (password) return true
        val cls = inputType and 0xf
        val variation = inputType and 0xff0
        // "show password" clears isPassword but keeps the input type
        if (cls == TYPE_CLASS_TEXT && variation in setOf(0x80, 0x90, 0xe0)) return true
        if (cls == TYPE_CLASS_NUMBER && variation == 0x10) return true
        if (!editable) return false
        return (about.toList() + idName(viewId)).any { s ->
            val w = words(s); val p = w.joinToString(" ")
            secretWords.any { p.contains(it) || p.contains(it.replace(" ", "")) } || w.any { it in secretTokens }
        }
    }

    private val credentialAsk = listOf(
        Regex("""\b(enter|type|confirm|draw|use|input|unlock with|create|set)\b( \w+){0,3} (pin|pins|passcode|password|pattern|cvv|cvc|otp|tan)\b"""),
        Regex("""\b(pin|passwort|kennwort|muster|passcode|sperrmuster|geratepin|tan|cvv)\b( \w+){0,2} (eingeben|bestatigen|zeichnen|festlegen|erstellen)\b"""),
        Regex("""\b(gib|geben|bestatige|zeichne)\b( \w+){0,4} (pin|passwort|kennwort|muster|tan)\b"""),
    )

    /** Why this whole screen is hidden from the agent, or null. */
    fun screenBlock(s: UiScreen): String? {
        appBlock(s.pkg, s.app)?.let { return it }
        siteBlock(s.site)?.let { return it }
        for (n in s.nodes) {
            // a permission dialog or a Google consent page embedded in another app
            if (n.pkg.isNotEmpty() && n.pkg != s.pkg && appBlock(n.pkg) != null) return "Part of this screen is off limits for agents."
            for (x in n.own) if (x.length <= 70) {
                val p = words(x).joinToString(" ")
                if (credentialAsk.any { it.containsMatchIn(p) }) return "This screen asks for a password, PIN or code. That is off limits for agents."
            }
        }
        return null
    }

    // ---------------- what needs a yes on the phone ----------------

    /** Found anywhere inside a word ("abSENDen", "ein-KAUF-en", "deINSTALLieren"). Without accents, see [plain]. */
    private val riskyInside = listOf(
        "send", "submit", "publish", "purchase", "delet", "remov", "install", "subscri", "payment", "checkout", "donat", "transfer", "forward", "dial", "videocall",
        "schick", "ubermitt", "uebermitt", "losch", "loesch", "entfern", "kauf", "bestell", "bezahl", "uberweis", "ueberweis", "veroffentlich", "veroeffentlich",
        "anruf", "teilen", "einreich", "bestatig", "bestaetig", "abonn", "kundig", "kuendig", "spende", "weiterleit", "beantrag",
        // the same few verbs in languages that turn up in apps
        "envoy", "envia", "inviare", "acheter", "comprar", "compra", "suppr", "elimin", "borrar", "pagar", "payer", "verstuur", "wyslij", "partag", "compart",
    )
    /** At the start of a word. */
    private val riskyStart = listOf(
        "buy", "pay", "order", "call", "post", "share", "sharing", "reply", "repl", "respond", "tweet", "retweet", "repost", "comment", "follow", "unfollow", "invit", "accept",
        "agree", "allow", "grant", "permit", "confirm", "approv", "authori", "erase", "trash", "discard", "wipe", "reset", "clear", "block", "report", "upload", "apply",
        "book", "reserv", "rent", "bid", "topup", "refund", "withdraw", "deposit", "regist", "signup", "signin", "login", "logout", "signout", "join", "leave", "cancel",
        "vote", "rate", "react", "like", "record", "broadcast", "mail", "enable", "disable", "deactiv", "activ", "unlock",
        "zahl", "zahlungspflichtig", "kostenpflichtig", "ruf", "anmeld", "abmeld", "registrier", "antwort", "beantwort", "kommentier", "folge", "einlad", "akzept", "zustimm", "erlaub",
        "zulass", "gestatt", "genehmig", "verwerf", "zuruckset", "zuruecksetz", "leeren", "blockier", "sperr", "meld", "hochlad", "buch", "gebucht", "reservier", "miet", "biet",
        "beitret", "verlass", "stornier", "abbestell", "bewert", "gefallt", "aufnahm", "aufnehm", "aktivier", "deaktivier", "freigeb", "freigab", "einzahl", "auszahl", "absag", "zusag",
    )
    /** The whole label: harmless on their own, but often the yes of a dialog that isn't. */
    private val riskyWhole = setOf("ok", "okay", "yes", "ja", "y", "continue", "weiter", "fortfahren", "proceed", "next", "nachste", "nachster", "done", "fertig", "finish", "go", "los",
        "agreed", "einverstanden", "sure", "start", "starten", "jetzt starten", "enter", "sign in", "sign up", "log in", "log out", "sign out", "hang up", "auflegen", "add", "hinzufugen", "tip", "plus")
    private val riskyPhrase = listOf("sign in", "sign up", "sign out", "log in", "log out", "check out", "place order", "top up", "opt in", "move to bin", "zur kasse", "papierkorb", "warenkorb", "add to cart", "to basket")
    /** Unlabelled buttons whose view id says something harmless. */
    private val harmlessIds = setOf("search", "menu", "back", "up", "nav", "navigation", "tab", "home", "drawer", "expand", "collapse", "close", "overflow", "scroll", "sort", "filter", "zoom", "thumbnail")
    private val harmlessWhole = setOf("back", "zuruck", "navigate up", "nach oben", "search", "suche", "suchen", "menu", "more options", "weitere optionen", "home", "startseite", "close", "schliessen")
    private val price = Regex("""([€$£¥]|\b(eur|usd|chf|gbp)\b)\s*\d|\d\s*([€$£¥]|\b(eur|usd|chf|gbp|euro)\b)""")

    /** Says or hints at sending, buying, deleting, calling and the like (or can't be read by these rules at all). */
    fun riskyLabel(s: String): Boolean {
        if (s.isBlank()) return false
        val shown = strip(s)
        if (shown.none { it.isLetterOrDigit() }) return true                                    // "➤", "👍", "✓"
        if (shown.any { it.isLetter() && Character.UnicodeScript.of(it.code) != Character.UnicodeScript.LATIN && Character.UnicodeScript.of(it.code) != Character.UnicodeScript.COMMON }) return true
        val w = words(s); val p = w.joinToString(" ")
        if (p in riskyWhole || riskyPhrase.any { " $p ".contains(" $it ") }) return true
        if (w.any { x -> riskyInside.any { x.contains(it) } || riskyStart.any { x.startsWith(it) } }) return true
        return p.length <= 24 && price.containsMatchIn(plain(s))
    }

    private val messengerWords = listOf("messag", "messenger", "whatsapp", "telegram", "signal", "securesms", "threema", "discord", "slack", "teams", "facebook", "instagram", "snapchat",
        "viber", "skype", "tencent", "mail", "gm", "outlook", "twitter", "reddit", "musically", "tiktok", "matrix", "element", "mastodon", "bluesky", "beeper", "chat", "sms", "imoim", "zoom", "linkedin", "tinder", "bumble", "hinge", "katana", "orca", "barcelona", "bereal")
    fun isMessenger(pkg: String, label: String = ""): Boolean {
        val p = pkg.lowercase(Locale.ROOT)
        return messengerWords.any { w -> if (w.length <= 3) p.split('.').contains(w) else p.contains(w) || plain(label).contains(w) }
    }
    private fun isDialer(pkg: String) = listOf("dialer", "incallui", "com.android.phone", "com.android.server.telecom", "com.samsung.android.app.contacts", "com.google.android.contacts").any { pkg.contains(it) }

    /** The node that gets the press: this one, or the clickable box around it. Null when nothing there takes one. */
    fun receiver(n: UiNode): UiNode? = generateSequence(n) { it.parent }.take(7).firstOrNull { it.clickable }

    fun isSearch(n: UiNode): Boolean {
        val w = (listOf(idName(n.viewId), n.hint, n.desc).flatMap { words(it) })
        return n.editable && !n.secret && w.any { it == "search" || it.startsWith("such") || it == "url" || it == "omnibox" || it == "query" }
    }

    /** Every label that says what pressing [n] does, whole and unshortened (this is what the prompt shows). */
    fun labels(n: UiNode): List<String> {
        val box = receiver(n)
        return (n.own + (box?.all(MAX_INSIDE)?.filter { !it.secret }?.flatMap { it.own } ?: emptyList())).map { it.trim() }.distinct()
    }

    const val MAX_INSIDE = 60

    fun tap(s: UiScreen, n: UiNode): Verdict {
        screenBlock(s)?.let { return Verdict.Block(it) }
        val box = receiver(n)
        if (n.secret || box?.secret == true) return Verdict.Block("Password and code fields are off limits for agents.")
        if (box == null) return Verdict.Confirm                     // a press at a place on the screen: nobody knows what is under it
        if (box.editable) return Verdict.Allow                      // puts the cursor there
        if (isDialer(s.pkg)) return Verdict.Confirm                 // a press on a row may already call
        val inside = box.all(MAX_INSIDE + 1)
        if (inside.size > MAX_INSIDE || inside.any { it.gap }) return Verdict.Confirm
        val shown = labels(n)
        if (opensTyped(s, shown)) return Verdict.Confirm
        val ids = (inside + n).map { idName(it.viewId) }.filter { it.isNotEmpty() }.distinct()
        if (shown.any { riskyLabel(it) } || ids.any { riskyId(it) }) return Verdict.Confirm
        if (shown.isEmpty()) return if (ids.any { id -> words(id).any { it in harmlessIds } }) Verdict.Allow else Verdict.Confirm
        // an open chat or mail: suggested replies, stickers and reactions send with one press
        if (isMessenger(s.pkg, s.app) && s.nodes.any { it.editable && !isSearch(it) } &&
            shown.any { words(it).joinToString(" ") !in harmlessWhole }) return Verdict.Confirm
        return Verdict.Allow
    }

    private fun riskyId(id: String): Boolean {
        val w = words(id)
        return w.any { x -> riskyInside.any { x.contains(it) } || riskyStart.any { x.startsWith(it) } } || w.any { it == "ok" || it == "yes" || it == "positive" || it == "fab" } || id == "button1"
    }

    fun type(s: UiScreen, n: UiNode): Verdict {
        screenBlock(s)?.let { return Verdict.Block(it) }
        if (n.secret) return Verdict.Block("Password and code fields are off limits for agents.")
        if (!n.editable) return Verdict.Block("That isn't a text field.")
        return Verdict.Allow
    }

    /** The keyboard's Enter key with [text] in the field: sends in a chat, submits a form, opens an address. */
    fun enter(s: UiScreen, n: UiNode, text: String): Verdict {
        val v = type(s, n)
        if (v is Verdict.Block) return v
        // an address carries whatever is written into it to its server, so only plain searches go through
        return if (isSearch(n) && !isMessenger(s.pkg, s.app) && !hasAddress(text) && !text.contains('\n')) Verdict.Allow else Verdict.Confirm
    }

    fun scroll(s: UiScreen, n: UiNode): Verdict {
        screenBlock(s)?.let { return Verdict.Block(it) }
        val c = n.cls.lowercase(Locale.ROOT)
        if (listOf("seekbar", "slider", "picker", "ratingbar").any { c.contains(it) }) return Verdict.Block("That is a slider, not a list. Agents can't move it.")   // "slide to pay"
        return if (n.scrollable) Verdict.Allow else Verdict.Block("That can't be scrolled.")
    }

    // ---------------- refs ----------------

    private fun print(n: UiNode): List<Any> = listOf(n.win, n.pkg, n.cls, idName(n.viewId), n.l, n.t, n.r, n.b, n.clickable, n.editable, n.enabled, n.checked, n.secret, n.text, n.desc, n.hint, n.extra)
    /** All that makes a node "the same thing": itself, the box that gets the press and what is written in it. */
    fun fingerprint(n: UiNode): List<Any> = print(n) + (receiver(n)?.all(MAX_INSIDE + 1)?.map { print(it) } ?: emptyList())

    /** The node [ref] meant, found again on the screen as it is [now]; refuses when it isn't clearly the same thing. */
    fun resolve(snap: UiSnapshot?, ref: String, now: UiScreen): UiNode {
        val m = Regex("""^s(\d{1,9})-(\d{1,6})$""").find(ref.trim()) ?: throw AgentRefused("stale", "Unknown ref. Read the screen again and use a ref from it.")
        if (snap == null || m.groupValues[1].toInt() != snap.id) throw AgentRefused("stale", "That ref is from an older reading of the screen. Read the screen again.")
        val old = snap.listed.getOrNull(m.groupValues[2].toInt()) ?: throw AgentRefused("stale", "Unknown ref. Read the screen again and use a ref from it.")
        val changed = AgentRefused("stale", "The screen changed since you read it, so nothing was pressed. Read the screen again.")
        if (now.pkg != snap.screen.pkg || now.root.win != snap.screen.root.win || now.title != snap.screen.title || now.site != snap.screen.site) throw changed
        val found = now.nodes.filter { it.key == old.key }.singleOrNull() ?: throw changed
        if (fingerprint(found) != fingerprint(old)) throw changed
        return found
    }

    // ---------------- showing untrusted text in a prompt ----------------

    /** One line without control, direction or placeholder characters; a shortened text says so with "[…]". */
    fun clean(s: String, max: Int): String {
        val one = s.map { c -> if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') ' ' else c }.joinToString("")
            .let { strip(it) }.replace(Regex("[“”„\"{}]"), "'").replace(Regex("\\s+"), " ").trim()
        return if (one.length <= max) one else one.take(max).trimEnd { it.isHighSurrogate() } + " […]"
    }
}

/**
 * Who may act and until when: one session at a time, for the computer that asked, only after a yes on the phone.
 * [now] is a clock in ms that keeps running while the phone sleeps.
 */
class AgentGate(private val now: () -> Long) {
    companion object {
        const val SESSION_MS = 10 * 60_000L
        const val ANSWER_MS = 30_000L
        /** After a no, the same or another agent can't ask for a new session right away. */
        const val COOLDOWN_MS = 30_000L
        /** So many refused or ignored questions end the session: an agent can't wear the user down. */
        const val MAX_DENIED = 3
    }

    class Ask internal constructor(val nonce: String, internal val owner: Any, internal val start: Boolean, internal val until: Long) {
        internal val latch = CountDownLatch(1)
        @Volatile internal var yes = false
    }

    private val rnd = java.security.SecureRandom()
    private var ask: Ask? = null
    private var owner: Any? = null
    private var until = 0L
    private var token = 0L
    private var denied = 0
    private var quietUntil = Long.MIN_VALUE
    private var busy = false

    /** Which session is running for [who] (a number), or null. Ends it when its time is up. */
    @Synchronized fun active(who: Any): Long? {
        if (owner != null && now() >= until) clear()
        return if (owner != null && owner === who) token else null
    }
    @Synchronized fun left(): Long = if (owner == null) 0 else maxOf(0, until - now())
    @Synchronized fun running(): Boolean { if (owner != null && now() >= until) clear(); return owner != null }

    private fun none() = AgentRefused("session", "No active phone session. Start one first; it needs a yes on the phone.")
    fun need(who: Any): Long = active(who) ?: throw none()
    /** Still the very session that began the action (it may have ended while a question was open). */
    fun same(who: Any, t: Long) { if (active(who) != t) throw none() }

    @Synchronized fun askStart(who: Any): Ask {
        if (running()) throw AgentRefused("busy", "A phone session is already running.")
        if (ask != null) throw AgentRefused("busy", "The phone is already asking. Wait for the answer.")
        if (now() < quietUntil) throw AgentRefused("denied", "The user just said no on the phone. Don't ask again right away.")
        return newAsk(who, true)
    }

    @Synchronized fun askAction(who: Any): Ask {
        need(who)
        if (ask != null) throw AgentRefused("busy", "The phone is already asking. Wait for the answer.")
        return newAsk(who, false)
    }

    private fun newAsk(who: Any, start: Boolean): Ask {
        val nonce = ByteArray(16).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        return Ask(nonce, who, start, now() + ANSWER_MS).also { ask = it }
    }

    /** From the notification's buttons. An old or unknown question changes nothing. True when it counted. */
    @Synchronized fun answer(nonce: String, yes: Boolean): Boolean {
        val a = ask ?: return false
        if (a.nonce != nonce || now() >= a.until) return false
        settle(a, yes)
        return true
    }

    private fun settle(a: Ask, yes: Boolean) {
        ask = null
        a.yes = yes
        if (a.start) {
            if (yes) { owner = a.owner; until = now() + SESSION_MS; token++; denied = 0 } else quietUntil = now() + COOLDOWN_MS
        } else if (yes) denied = 0 else if (++denied >= MAX_DENIED) clear()
        a.latch.countDown()
    }

    /** Waits for the answer; none in time is a no. */
    fun await(a: Ask, waitMs: Long = ANSWER_MS): Boolean {
        a.latch.await(waitMs, TimeUnit.MILLISECONDS)
        synchronized(this) { if (ask === a) settle(a, false) }
        return a.yes
    }

    private fun clear() { owner = null; until = 0; denied = 0 }

    /** Ends the session and any open question ([who] null: whoever has it). True when there was something to end. */
    @Synchronized fun end(who: Any? = null): Boolean {
        var did = false
        ask?.let { if (who == null || it.owner === who) { ask = null; it.latch.countDown(); did = true } }
        if (owner != null && (who == null || owner === who)) { clear(); did = true }
        return did
    }

    /** One action at a time: two in parallel could slip a second press past the first one's question. */
    fun <T> exclusive(f: () -> T): T {
        synchronized(this) { if (busy) throw AgentRefused("busy", "One action at a time. Wait for the last one."); busy = true }
        try { return f() } finally { synchronized(this) { busy = false } }
    }
}
