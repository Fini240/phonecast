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
    /** Place in a list or grid and the app's own id for the item, as far as Android tells ("" = unknown). */
    val pos: String = "",
    /** A list or grid whose children are separate items. */
    val collection: Boolean = false,
    /** A field for digits, and how many characters it takes (-1 = no limit known). */
    val numeric: Boolean = false, val maxLen: Int = -1,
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

/** What the app in front shows right now. [site]: the web address when it's a browser. [cut]: parts couldn't be read, so the rules can't judge it. */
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
        // Pockdoor itself (its own Allow buttons, pairing, permissions)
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
        return editable && (about.toList() + idName(viewId)).any { secretName(it) }
    }

    /** Does [s] name a secret, whether or not it asks for one ("PIN", "Security code")? */
    private fun secretName(s: String): Boolean {
        val w = words(s); val p = w.joinToString(" ")
        return secretWords.any { p.contains(it) || p.contains(it.replace(" ", "")) } || w.any { it in secretTokens } || w.indices.any { secretCode(w, it) }
    }

    private val secretNouns = setOf("pin", "pins", "pincode", "passcode", "password", "passphrase", "pattern", "passwort", "kennwort", "muster", "sperrmuster", "geratepin", "tan", "otp", "cvv", "cvc", "puk")
    private val askVerbs = setOf("enter", "type", "input", "provide", "insert", "confirm", "eingeben", "gib", "gebe", "geben", "eintippen", "tippe", "eintragen", "bestatige", "bestatigen")
    private val setVerbs = setOf("draw", "use", "create", "set", "choose", "unlock", "zeichne", "zeichnen", "festlegen", "erstellen", "erstelle", "wahle", "entsperren", "verwenden")
    /** Codes that are no secrets: "zip code", "Rabattcode". */
    private val openCodes = listOf("zip", "post", "postal", "promo", "coupon", "gutschein", "rabatt", "discount", "country", "lander", "area", "bar", "qr", "source", "quell", "voucher", "uni", "vs", "color", "farb", "dress", "airport", "error", "fehler", "invite")

    /** Is word [i] a one-time or security code ("code", "codes", "sicherheitscode"), and not a zip or promo code? */
    private fun secretCode(w: List<String>, i: Int): Boolean {
        val x = w[i].removeSuffix("s")
        if (!x.endsWith("code") && x != "codenummer") return false
        if (x in setOf("decode", "encode", "transcode")) return false
        return openCodes.none { x.startsWith(it) || (i > 0 && w[i - 1] == it) }
    }

    /** Does the text ask for a secret: a word for one with a word for entering it at most [reach] words away? Any length of text. */
    fun asksForSecret(text: String, reach: Int = 5): Boolean {
        val w = words(text)
        for (i in w.indices) {
            val code = secretCode(w, i)
            if (!code && w[i] !in secretNouns) continue
            for (j in maxOf(0, i - reach)..minOf(w.size - 1, i + reach)) if (w[j] in askVerbs || (!code && w[j] in setVerbs)) return true
            if (code && i > 0 && (w[i - 1] in setOf("digit", "digits", "ziffern", "verification", "security", "login", "sms") || w[i - 1].endsWith("stellig") || w[i - 1].endsWith("stelligen") || w[i - 1].endsWith("stelliger"))) return true
        }
        return false
    }

    /** Boxes for the single digits of a code, or a short number field that doesn't say what it is for. */
    private fun codeBoxes(s: UiScreen): Boolean {
        val f = s.nodes.filter { it.editable }
        return f.count { it.maxLen == 1 } >= 4 || f.any { it.numeric && it.maxLen in 4..8 && it.own.none { x -> x.any { c -> c.isLetter() } } }
    }

    /** Instructions in pieces: "Enter your" and "PIN" as separate texts, or just "PIN" near a field for digits (ten texts up or down). */
    private fun asksInPieces(s: UiScreen): Boolean {
        val texts = s.nodes.filter { !it.editable && receiver(it) == null }.flatMap { it.own.distinct() }
        if (asksForSecret(texts.joinToString(" "), reach = 3)) return true
        val near = s.nodes.filter { it.own.isNotEmpty() || (it.editable && it.numeric) }
        return near.indices.any { i -> near[i].editable && near[i].numeric &&
            near.subList(maxOf(0, i - 10), minOf(near.size, i + 11)).any { n -> !n.editable && n.own.any { secretName(it) } } }
    }

    /** Buttons for all ten digits, as on a PIN screen. Calculators ("="), timers ("00") and the phone app have them too. */
    private fun keypad(s: UiScreen): Boolean {
        if (isDialer(s.pkg)) return false
        val keys = s.nodes.filter { receiver(it) != null && !it.editable }.flatMap { listOf(it.text, it.desc) }.map { it.trim() }
        if (keys.any { it == "=" || it == "00" || plain(it) == "equals" || plain(it) == "gleich" }) return false
        // "2", "2 ABC"
        return keys.mapNotNull { k -> words(k).takeIf { w -> w.size in 1..2 && w[0].length == 1 && w[0][0].isDigit() && (w.size == 1 || w[1].length in 1..4 && w[1].all { it.isLetter() }) }?.get(0) }.toSet().size == 10
    }

    /** Longer texts aren't scanned, and then the screen counts as unread. */
    private const val MAX_SCAN = 20_000

    /** Why this whole screen is hidden from the agent, or null. */
    fun screenBlock(s: UiScreen): String? {
        appBlock(s.pkg, s.app)?.let { return it }
        siteBlock(s.site)?.let { return it }
        // what couldn't be read could be anything, also a password field
        if (s.cut || s.nodes.any { n -> n.own.any { it.length > MAX_SCAN } }) return "The phone couldn't read this screen completely, so it is off limits for agents. Try again in a moment, or press home."
        val credential = "This screen asks for a password, PIN or code. That is off limits for agents."
        if (codeBoxes(s) || keypad(s) || asksInPieces(s)) return credential
        for (n in s.nodes) {
            if (n.secret) return credential
            // a permission dialog or a Google consent page embedded in another app
            if (n.pkg.isNotEmpty() && n.pkg != s.pkg && appBlock(n.pkg) != null) return "Part of this screen is off limits for agents."
            // not what stands in a field: the user or the agent wrote that
            for (x in listOf(n.desc, n.extra, n.hint) + (if (n.editable) emptyList() else listOf(n.text))) if (x.isNotBlank() && asksForSecret(x)) return credential
        }
        return null
    }

    // ---------------- what needs a yes on the phone ----------------

    /** Found anywhere inside a word ("abSENDen", "ein-KAUF-en", "deINSTALLieren"). Without accents, see [plain]. */
    private val riskyInside = listOf(
        "send", "submit", "publish", "purchase", "delet", "remov", "install", "subscri", "payment", "checkout", "donat", "transfer", "forward", "dial", "videocall",
        "schick", "ubermitt", "uebermitt", "losch", "loesch", "entfern", "kauf", "bestell", "bezahl", "uberweis", "ueberweis", "veroffentlich", "veroeffentlich",
        "anruf", "teilen", "einreich", "bestatig", "bestaetig", "abonn", "kundig", "kuendig", "spende", "weiterleit", "beantrag",
        "abschliess", "ausfuhr", "ausfuehr", "durchfuhr", "durchfuehr", "beseitig", "vernicht", "ubertrag", "uebertrag", "ubernehm", "uebernehm", "uberschreib", "ueberschreib",
        "unterschreib", "unterzeichn", "freischalt", "einlos", "einloes", "hinzufug", "hinzufueg", "erwerb", "erwirb", "wegwerf", "entfolg", "austret", "verschieb",
        "ausschalt", "abschalt", "einschalt", "abgeb", "anforder", "trenn", "beend",
        "execut", "destroy", "terminat", "finaliz", "finalis", "disconnect", "unlink", "revok", "overwrit", "redeem", "unfriend",
        // the same few verbs in languages that turn up in apps
        "envoy", "envia", "inviare", "acheter", "comprar", "compra", "suppr", "elimin", "borrar", "pagar", "payer", "verstuur", "wyslij", "partag", "compart",
    )
    /** At the start of a word. */
    private val riskyStart = listOf(
        "buy", "pay", "order", "call", "post", "share", "sharing", "reply", "repl", "respond", "tweet", "retweet", "repost", "comment", "follow", "unfollow", "invit", "accept",
        "agree", "allow", "grant", "permit", "confirm", "approv", "authori", "erase", "trash", "discard", "wipe", "reset", "clear", "block", "report", "upload", "apply",
        "book", "reserv", "rent", "bid", "topup", "refund", "withdraw", "deposit", "regist", "signup", "signin", "login", "logout", "signout", "join", "leave", "cancel",
        "ersetz", "complet", "perform", "replac", "renew", "upgrad", "request", "claim", "archiv", "restor", "sell", "invest", "exchang", "schedul", "dispatch", "commit", "hire", "kick",
        "vote", "rate", "react", "like", "record", "broadcast", "mail", "enable", "disable", "deactiv", "activ", "unlock",
        "zahl", "zahlungspflichtig", "kostenpflichtig", "ruf", "anmeld", "abmeld", "registrier", "antwort", "beantwort", "kommentier", "folge", "einlad", "akzept", "zustimm", "erlaub",
        "zulass", "gestatt", "genehmig", "verwerf", "zuruckset", "zuruecksetz", "leeren", "blockier", "sperr", "meld", "hochlad", "buch", "gebucht", "reservier", "miet", "biet",
        "beitret", "verlass", "stornier", "abbestell", "bewert", "gefallt", "aufnahm", "aufnehm", "aktivier", "deaktivier", "freigeb", "freigab", "einzahl", "auszahl", "absag", "zusag",
    )
    /** The whole label: harmless on their own, but often the yes of a dialog that isn't. */
    private val riskyWhole = setOf("ok", "okay", "yes", "ja", "y", "continue", "weiter", "fortfahren", "proceed", "next", "nachste", "nachster", "done", "fertig", "finish", "go", "los",
        "agreed", "einverstanden", "sure", "start", "starten", "jetzt starten", "enter", "sign in", "sign up", "log in", "log out", "sign out", "hang up", "auflegen", "add", "hinzufugen", "tip", "plus", "run", "sign", "end", "ban", "do it", "go ahead")
    private val riskyPhrase = listOf("sign in", "sign up", "sign out", "log in", "log out", "check out", "place order", "top up", "opt in", "turn in", "hand in", "turn on", "turn off", "sign here", "sign now", "sign document", "go ahead", "run now", "end call", "move to bin", "zur kasse", "papierkorb", "warenkorb", "add to cart", "to basket")
    /** Unlabelled buttons whose view id says something harmless. */
    private val harmlessIds = setOf("search", "menu", "back", "up", "nav", "navigation", "tab", "home", "drawer", "expand", "collapse", "close", "overflow", "scroll", "sort", "filter", "zoom", "thumbnail")
    private val harmlessWhole = setOf("back", "zuruck", "navigate up", "nach oben", "search", "suche", "suchen", "menu", "more options", "weitere optionen", "home", "startseite", "close", "schliessen")
    private val price = Regex("""([€$£¥]|\b(eur|usd|chf|gbp)\b)\s*\d|\d\s*([€$£¥]|\b(eur|usd|chf|gbp|euro)\b)""")

    /** Keys of a calculator. Not "+": that adds and follows elsewhere. */
    private val calculator = setOf("×", "÷", "=", "−", "%")

    /** Says or hints at sending, buying, deleting, calling and the like (or can't be read by these rules at all). */
    fun riskyLabel(s: String): Boolean {
        if (s.isBlank()) return false
        val shown = strip(s)
        if (shown.trim() in calculator) return false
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
        // no touch at a place on the screen instead: nobody knows what lies there by the time it lands
        if (box == null) return Verdict.Block("That element can't be pressed. Use one marked tap.")
        if (isDialer(s.pkg)) return Verdict.Confirm                 // a press on a row may already call
        val inside = box.all(MAX_INSIDE + 1)
        if (inside.size > MAX_INSIDE || inside.any { it.gap }) return Verdict.Confirm
        val shown = labels(n)
        val ids = (inside + n).map { idName(it.viewId) }.filter { it.isNotEmpty() }.distinct()
        if (shown.any { riskyLabel(it) } || ids.any { riskyId(it) }) return Verdict.Confirm
        if (box.editable) return Verdict.Allow                      // only gets the cursor (PhoneAgent.tap), and only after the rules above
        if (opensTyped(s, shown)) return Verdict.Confirm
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

    /**
     * The keyboard's Enter key with [text] in the field: sends in a chat, submits a form, opens an address. Asks, unless the
     * keyboard itself shows "Search" for this field ([imeSearch]); a field merely called "query" or "search" isn't enough.
     */
    fun enter(s: UiScreen, n: UiNode, text: String, imeSearch: Boolean): Verdict {
        val v = type(s, n)
        if (v is Verdict.Block) return v
        // an address carries whatever is written into it to its server, so only plain searches go through
        return if (imeSearch && !isMessenger(s.pkg, s.app) && !hasAddress(text) && !text.contains('\n')) Verdict.Allow else Verdict.Confirm
    }

    fun scroll(s: UiScreen, n: UiNode): Verdict {
        screenBlock(s)?.let { return Verdict.Block(it) }
        val c = n.cls.lowercase(Locale.ROOT)
        if (listOf("seekbar", "slider", "picker", "ratingbar").any { c.contains(it) }) return Verdict.Block("That is a slider, not a list. Agents can't move it.")   // "slide to pay"
        return if (n.scrollable) Verdict.Allow else Verdict.Block("That can't be scrolled.")
    }

    // ---------------- refs ----------------

    private fun print(n: UiNode): List<Any> = listOf(n.win, n.pkg, n.cls, idName(n.viewId), n.l, n.t, n.r, n.b, n.clickable, n.editable, n.enabled, n.checked, n.secret, n.text, n.desc, n.hint, n.extra, n.pos)
    /** All that makes a node "the same thing": itself, the box that gets the press and what is written in it. */
    fun fingerprint(n: UiNode): List<Any> = print(n) + (receiver(n)?.all(MAX_INSIDE + 1)?.map { print(it) } ?: emptyList()) +
        // the row it stands in: a recycled "Delete" looks the same, the name beside it doesn't
        rows(n).let { r -> r.lastOrNull { it.b - it.t <= (generateSequence(n) { x -> x.parent }.last().let { x -> x.b - x.t }) / 2 } ?: r.firstOrNull() }
            ?.let { it.all(MAX_ROW).flatMap { x -> x.own + x.pos } }.orEmpty()

    private const val MAX_ROW = 200
    /** The lists and scrolling pages around [n], from the nearest to the outermost real list (a row can hold a list of its own). */
    private fun lists(n: UiNode): List<UiNode> {
        val all = generateSequence(n.parent) { it.parent }.filter { it.collection || it.scrollable }.toList()
        return all.take(maxOf(1, all.indexOfLast { it.collection } + 1))
    }
    /** For each of [lists]: its direct child that [n] is in. */
    private fun rows(n: UiNode): List<UiNode> = lists(n).map { l -> generateSequence(n) { it.parent }.first { it.parent === l } }

    /** What a yes is for: the item the pressed button belongs to. [text] tells it apart from the others; [state] has to stay the same until the press. */
    class Target(val text: String, val state: List<Any>)

    /**
     * Ties a question to the item around the button: its text, its place in the list, and everything the list shows
     * (which is also how far it is scrolled). Refuses when the user couldn't tell from the question which item is meant.
     */
    fun target(s: UiScreen, n: UiNode): Target {
        val unclear = AgentRefused("ambiguous", "Several things on the screen look the same here, so the phone can't ask which one is meant. Nothing was pressed. Open the item first.")
        val box = receiver(n) ?: n
        fun looks(x: UiNode) = labels(x).let { l -> if (l.isEmpty()) listOf(idName(x.viewId)) else l }
        val over = generateSequence(box.parent) { it.parent }.toSet()
        val twins = s.nodes.filter { it !== box && it !in over && it.clickable && it.win == box.win && looks(it) == looks(box) && generateSequence(it.parent) { p -> p.parent }.none { p -> p === box } }
        // the largest box around the button that holds none of its lookalikes
        fun item(x: UiNode, others: List<UiNode>): UiNode {
            val around = others.flatMap { generateSequence(it) { p -> p.parent } }.toSet()
            return generateSequence(x) { it.parent }.takeWhile { it !in around }.lastOrNull() ?: x
        }
        fun beside(item: UiNode, x: UiNode): List<String> {
            val mine = x.all().toSet()
            return item.all().filter { it !in mine && !it.editable }.flatMap { it.own }.map { it.trim() }.distinct()
        }
        // compared as the question shows it: a difference that is cut off there helps nobody
        fun shown(l: List<String>) = clean(l.joinToString(" · "), 160)
        val text: String
        if (twins.isNotEmpty()) {
            text = shown(beside(item(box, twins), box))
            if (text.isEmpty() || twins.any { t -> shown(beside(item(t, twins - t + box), t)) == text }) throw unclear
        } else {
            val row = rows(box).lastOrNull()
            text = shown(rows(box).flatMap { beside(it, box) }.distinct())
            // alone in view, but in a row of a list (or the row itself) that says neither what nor which it is: the next one would look just like it
            if (row != null && row.parent?.collection == true && text.isEmpty() && row.all().all { it.pos.isEmpty() }) throw unclear
        }
        val seen = lists(box).lastOrNull()?.all() ?: if (twins.isEmpty()) box.all() else item(box, twins).all()
        return Target(text, seen.map { print(it) + it.key })
    }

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

    // ---------------- pressing in a web page ----------------

    enum class WebPress { APP, FOCUS, KEY, NONE }
    fun inWeb(n: UiNode) = generateSequence(n) { it.parent }.any { it.cls == "android.webkit.WebView" }

    /**
     * Chrome (seen with 159) says yes to an app's click and drops it. The page still takes the focus and Android's OK key, which goes
     * to the focused element and never to a place on the screen. That key is Enter to the page, and Enter in a field or on
     * a checkbox sends the whole form: fields only get the cursor, and the others aren't pressed at all.
     */
    fun webPress(n: UiNode): WebPress = when {
        !inWeb(n) -> WebPress.APP
        n.editable -> WebPress.FOCUS
        n.checked || n.cls.substringAfterLast('.') !in keyPressed -> WebPress.NONE
        else -> WebPress.KEY
    }
    private val keyPressed = setOf("Button", "ImageButton", "ToggleButton", "View", "TextView", "Image", "ImageView")

    /** Requests of a computer that press something or bring something to the front: refused while a question is open. */
    fun movesScreen(request: String): Boolean = request in setOf("app.open", "url.open", "web.url", "call.dial")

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

    /** [gen]: which start of its computer it belongs to. */
    class Ask internal constructor(val nonce: String, internal val owner: Any, internal val start: Boolean, internal val gen: Long, internal val until: Long) {
        /** The session a yes to a start began. */
        internal var session = 0L
        internal val latch = CountDownLatch(1)
        @Volatile internal var yes = false
    }

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") private val lock = this as Object
    private val rnd = java.security.SecureRandom()
    @Volatile private var ask: Ask? = null
    private var owner: Any? = null
    private var until = 0L
    private var token = 0L
    private var denied = 0
    private var quietUntil = Long.MIN_VALUE
    private var busy = false
    /** The final step of an action is being carried out ([commit]). */
    private var acting = false
    private var gen = 0L
    /** The latest start each computer has taken back: a start that arrives or runs after its own Stop asks nothing. */
    private val stopped = java.util.WeakHashMap<Any, Long>()

    /** Which session is running for [who] (a number), or null. Ends it when its time is up. */
    @Synchronized fun active(who: Any): Long? {
        if (owner != null && now() >= until) clear()
        return if (owner != null && owner === who) token else null
    }
    @Synchronized fun left(): Long = if (owner == null) 0 else maxOf(0, until - now())
    @Synchronized fun running(): Boolean { if (owner != null && now() >= until) clear(); return owner != null }

    internal fun none() = AgentRefused("session", "No active phone session. Start one first; it needs a yes on the phone.")
    fun need(who: Any): Long = active(who) ?: throw none()
    /** Still the very session that began the action (it may have ended while a question was open). */
    fun same(who: Any, t: Long) { if (active(who) != t) throw none() }

    /** A question is open. Input from a computer is dropped as long as this is true (InputService). Over at its deadline in any case. */
    val asking: Boolean get() = ask?.let { now() < it.until } ?: false

    /** [a] is still waiting for its answer (not answered, stopped or run out). */
    @Synchronized fun open(a: Ask): Boolean = ask === a && now() < a.until

    /** A question whose time is up is a no, even when the one waiting for it hasn't woken up yet: nobody may ask again before that counts. */
    private fun expire() { ask?.let { if (now() >= it.until) settle(it, false) } }

    /** [gen]: the computer's number for this start ([end]). */
    @Synchronized fun askStart(who: Any, gen: Long = Long.MAX_VALUE): Ask {
        if (gen <= (stopped[who] ?: Long.MIN_VALUE)) throw AgentRefused("session", "The session was stopped.")
        expire()
        if (running()) throw AgentRefused("busy", "A phone session is already running.")
        if (acting) throw AgentRefused("busy", "One action at a time. Wait for the last one.")
        if (asking) throw AgentRefused("busy", "The phone is already asking. Wait for the answer.")
        if (now() < quietUntil) throw AgentRefused("denied", "The user just said no on the phone. Don't ask again right away.")
        return newAsk(who, true, gen)
    }

    /** [t]: the session the action began in. */
    @Synchronized fun askAction(who: Any, t: Long): Ask {
        expire()
        same(who, t)
        if (asking) throw AgentRefused("busy", "The phone is already asking. Wait for the answer.")
        return newAsk(who, false, gen)
    }

    private fun newAsk(who: Any, start: Boolean, gen: Long): Ask {
        val nonce = ByteArray(16).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        return Ask(nonce, who, start, gen, now() + ANSWER_MS).also { ask = it }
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
            if (yes) { owner = a.owner; until = now() + SESSION_MS; a.session = ++token; gen = a.gen; denied = 0 } else quietUntil = now() + COOLDOWN_MS
        } else if (yes) denied = 0 else if (++denied >= MAX_DENIED) clear()
        a.latch.countDown()
    }

    /** Waits for the answer; none in time is a no. */
    fun await(a: Ask, waitMs: Long = ANSWER_MS): Boolean {
        a.latch.await(waitMs, TimeUnit.MILLISECONDS)
        synchronized(this) { if (ask === a) settle(a, false) }
        return a.yes
    }

    /** The question couldn't be put to the user after all: gone, without counting as a no. */
    @Synchronized fun drop(a: Ask) { if (ask === a) { ask = null; a.latch.countDown() } }

    /** A question from beginning to end. However it goes, also when [show] or [hide] fails, it is closed afterwards. Null: no yes. */
    fun put(open: () -> Ask, show: (Ask) -> Unit, hide: (Ask) -> Unit): Ask? {
        val a = open()
        try {
            show(a)
            return if (await(a)) a else null
        } finally {
            drop(a)
            try { hide(a) } catch (_: Exception) {}              // its buttons are dead by now
        }
    }

    private fun clear() { owner = null; until = 0; denied = 0 }

    /**
     * Ends the session and any open question ([who] null: whoever has it). True when there was something to end.
     * [upTo]: only what came of this start of the computer or an earlier one, so that a late Stop doesn't hit a newer session.
     * Never waits: what is already being carried out can only be waited for ([idle]).
     */
    @Synchronized fun end(who: Any? = null, upTo: Long = Long.MAX_VALUE): Boolean {
        if (who != null && upTo != Long.MAX_VALUE) stopped[who] = maxOf(upTo, stopped[who] ?: upTo)
        var did = false
        ask?.let { if ((who == null || it.owner === who) && it.gen <= upTo) { ask = null; it.latch.countDown(); did = true } }
        if (owner != null && (who == null || owner === who) && gen <= upTo) { clear(); did = true }
        return did
    }

    /**
     * The final step of an action in session [t]. A Stop comes either before it, and then [f] doesn't run, or after it began,
     * and then [idle] waits for it. [f] runs outside the lock: Android may take seconds.
     */
    fun <T> commit(who: Any, t: Long, f: () -> T): T {
        synchronized(this) { same(who, t); acting = true }
        try { return f() } finally { synchronized(this) { acting = false; lock.notifyAll() } }
    }
    /** Waits until nothing is being carried out any more; false after [ms]. */
    @Synchronized fun idle(ms: Long): Boolean {
        val end = System.nanoTime() + ms * 1_000_000
        while (acting) {
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) return false
            lock.wait(left)
        }
        return true
    }

    /** One action at a time: two in parallel could slip a second press past the first one's question. */
    fun <T> exclusive(f: () -> T): T {
        synchronized(this) { if (busy) throw AgentRefused("busy", "One action at a time. Wait for the last one."); busy = true }
        try { return f() } finally { synchronized(this) { busy = false } }
    }
}

/**
 * One request of an agent, tied to session [t], the one that ran when the request arrived (null: none). Everything that
 * changes something on the phone goes through [act], which looks again right before: same session (not a newer one), phone
 * unlocked, computer still linked.
 */
class AgentOp(private val gate: AgentGate, private val who: Any, t: Long?, private val unlocked: () -> Boolean, private val linked: () -> Boolean) {
    private val token = t ?: throw gate.none()

    fun check() {
        gate.same(who, token)                                    // first: an old request must not end a newer session below
        if (!linked()) { gate.end(who); throw AgentRefused("session", "The computer isn't linked any more, so the session ended.") }
        if (!unlocked()) { gate.end(who); throw AgentRefused("session", "The phone is locked, so the session ended.") }
    }
    fun ask() = gate.askAction(who, token)
    fun <T> act(f: () -> T): T { check(); return gate.commit(who, token, f) }
}
