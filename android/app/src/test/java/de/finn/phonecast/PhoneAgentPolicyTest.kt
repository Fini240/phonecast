package de.finn.phonecast

import org.junit.Assert.*
import org.junit.Test
import kotlin.concurrent.thread

class PhoneAgentPolicyTest {
    private val P = PhoneAgentPolicy
    private val shop = "com.example.app"
    private var k = 0

    private fun n(text: String = "", desc: String = "", id: String = "", click: Boolean = true, edit: Boolean = false, hint: String = "", key: Any = "n${k++}",
                  pkg: String = shop, scroll: Boolean = false, secret: Boolean = false, cls: String = "android.widget.Button", extra: String = "", t: Int = 1000, l: Int = 0) =
        UiNode(key, 7, pkg, cls, if (id.isEmpty()) "" else "$pkg:id/$id", text, desc, hint, extra, l, t, l + 100, t + 50,
            clickable = click, editable = edit, scrollable = scroll, secret = secret)

    private fun screen(vararg kids: UiNode, pkg: String = shop, app: String = "Example", site: String? = null, win: Int = 7) =
        UiScreen(pkg, app, UiNode("root", win, pkg, "android.widget.FrameLayout", r = 1000, b = 2000).also { r -> kids.forEach { r.add(it) } }, site)

    private fun tap(x: UiNode, pkg: String = shop, app: String = "Example", vararg more: UiNode) = P.tap(screen(x, *more, pkg = pkg, app = app), x)
    private fun allow(x: UiNode, pkg: String = shop, vararg more: UiNode) = assertTrue("allow ${x.own} ${x.viewId}", tap(x, pkg, "Example", *more) is Verdict.Allow)
    private fun confirm(x: UiNode, pkg: String = shop, vararg more: UiNode) = assertTrue("confirm ${x.own} ${x.viewId}", tap(x, pkg, "Example", *more) is Verdict.Confirm)

    // ---- blocked apps, sites and screens ----

    @Test fun blockedApps() {
        for (p in listOf("de.finn.phonecast", "com.android.systemui", "com.android.settings", "com.samsung.android.settings", "com.android.settings.intelligence",
            "com.google.android.packageinstaller", "com.samsung.android.packageinstaller", "com.google.android.permissioncontroller", "com.samsung.android.permissioncontroller",
            "com.android.vending", "com.google.android.gms", "com.samsung.android.samsungpass", "com.samsung.android.spay", "com.samsung.android.biometrics.app.setting",
            "com.google.android.apps.walletnfcrel", "com.google.android.apps.authenticator2", "com.x8bit.bitwarden", "com.onepassword.android", "com.paypal.android.p2pmobile",
            "com.starfinanz.smob.android.sfinanzstatus", "de.traderepublic.app", "de.number26.android", "com.revolut.revolut", "de.volksbank.app", "org.some.bank", "android", ""))
            assertNotNull(p, P.appBlock(p))
        for ((p, l) in listOf("a.b.c" to "Meine Sparkasse", "a.b.c" to "Password Safe", "a.b.c" to "S-pushTAN", "a.b.c" to "Einstellungen", "a.b.c" to "Google Pay"))
            assertNotNull(l, P.appBlock(p, l))
    }

    @Test fun ordinaryAppsAreOpen() {
        for ((p, l) in listOf("com.whatsapp" to "WhatsApp", "com.android.chrome" to "Chrome", "com.spotify.music" to "Spotify", "com.google.android.calendar" to "Kalender",
            "com.sec.android.app.launcher" to "One UI Home", "com.google.android.apps.maps" to "Maps", "com.androidstuff.notes" to "Notes", "com.google.android.gm" to "Gmail"))
            assertNull(p, P.appBlock(p, l))
    }

    @Test fun blockedSites() {
        for (u in listOf("https://www.paypal.com/checkout", "sparkasse-soest.de", "https://banking.dkb.de/login", "accounts.google.com/signin", "https://user@www.deutsche-bank.de/x", "checkout.shop.com"))
            assertNotNull(u, P.siteBlock(u))
        for (u in listOf("https://de.wikipedia.org/wiki/Bank", "kleinanzeigen.de/s-anzeige/x", "news.example.com", null, "how do i cook rice")) assertNull(u, P.siteBlock(u))
        assertTrue(P.tap(screen(n("Hello"), site = "https://www.paypal.com"), n("Hello")) is Verdict.Block)
    }

    @Test fun credentialScreens() {
        for (t in listOf("Enter your PIN", "Enter PIN", "PIN eingeben", "Passwort bestätigen", "Confirm your password", "Gib deine Geräte-PIN ein", "Muster zeichnen", "Draw your pattern", "Enter the 6 digit otp"))
            assertNotNull(t, P.screenBlock(screen(n(t, click = false), n("1"))))
        assertNull(P.screenBlock(screen(n("Pinned chats", click = false), n("Settings"), n("Password tips for everyone"))))
    }

    @Test fun embeddedBlockedApp() = assertNotNull(P.screenBlock(screen(n("Allow", pkg = "com.google.android.permissioncontroller"))))

    @Test fun secretFields() {
        assertTrue(P.secretField(true, true, 1, ""))
        assertTrue("shown password", P.secretField(false, true, 0x91, ""))
        assertTrue(P.secretField(false, true, 0x81, ""))
        assertTrue(P.secretField(false, true, 0xe1, ""))
        assertTrue("number password", P.secretField(false, true, 0x12, ""))
        for (h in listOf("Password", "Passwort", "PIN", "SMS-Code", "CVV", "Card number", "Kartennummer", "Verification code", "TAN", "Bestätigungscode", "IBAN"))
            assertTrue(h, P.secretField(false, true, 1, "", h))
        for (i in listOf("a:id/passwordField", "a:id/et_pin", "a:id/otp_input", "a:id/card_number")) assertTrue(i, P.secretField(false, true, 1, i))
        for (h in listOf("Message", "Search", "Spinning", "Nachricht", "Pinnwand")) assertFalse(h, P.secretField(false, true, 1, "", h))
        assertFalse("a label is no field", P.secretField(false, false, 0, "", "Password"))
        assertTrue(tap(n(edit = true, secret = true)) is Verdict.Block)
        assertTrue(P.type(screen(), n(edit = true, secret = true)) is Verdict.Block)
        assertTrue(P.enter(screen(), n(edit = true, secret = true), "x") is Verdict.Block)
    }

    // ---- presses ----

    @Test fun confirmEnglish() {
        for (t in listOf("Send", "SEND", "Send message", "Post", "Tweet", "Reply", "Call", "Call mobile", "Delete", "Delete for everyone", "Remove", "Buy now", "Place order", "Order", "Pay €9.99",
            "Uninstall", "Install", "Share", "Submit", "Publish", "Subscribe", "Check out", "Add to cart", "Forward", "Confirm", "OK", "Yes", "Continue", "Sign in", "Accept all", "Allow", "Follow",
            "Transfer", "Book", "Clear chat history", "Move to bin", "Unsend", "Join", "Block", "Report", "Upload", "4.99 €", "$3", "Invite friends")) confirm(n(t))
    }

    @Test fun confirmGerman() {
        for (t in listOf("Senden", "Absenden", "Nachricht senden", "Abschicken", "Verschicken", "Posten", "Anrufen", "Anruf", "Löschen", "Loeschen", "Für alle löschen", "Entfernen", "Kaufen", "Jetzt kaufen",
            "Zahlungspflichtig bestellen", "Jetzt für 9,99 € kostenpflichtig bestellen", "Bezahlen", "Zahlen", "Überweisen", "Deinstallieren", "Installieren", "Teilen", "Einreichen", "Übermitteln",
            "Veröffentlichen", "Abonnieren", "Kündigen", "Weiterleiten", "Bestätigen", "Ja", "Weiter", "Fertig", "Anmelden", "Zustimmen", "Akzeptieren", "Erlauben", "Zulassen", "Zur Kasse",
            "In den Papierkorb", "In den Warenkorb", "Antworten", "Buchen", "Reservieren", "Stornieren", "Spenden", "Zurücksetzen", "Folgen", "Hochladen", "Verwerfen")) confirm(n(t))
    }

    @Test fun disguisedLabels() {
        for (t in listOf("S e n d", "Se\u200Bnd", "Ｓｅｎｄ", "𝐒𝐞𝐧𝐝", "Lo\u00ADschen", "\u202ESend", "Ѕend" /* Cyrillic S */, "Отправить", "送信", "➤", "👍", "✓", "Envoyer", "Eliminar")) confirm(n(t))
    }

    @Test fun iconOnlyButtons() {
        confirm(n())                                                          // nothing known at all
        confirm(n(desc = "Send"))
        confirm(n(desc = "Senden"))
        confirm(n(extra = "send this message"))                               // what Android calls the click
        for (i in listOf("send", "btnSend", "send_button", "composeSendButton", "delete_icon", "action_share", "call_button", "fab", "button1", "conversation_entry_action_button", "a1b2")) confirm(n(id = i))
        for (i in listOf("search_button", "toolbar_menu", "nav_back", "btnClose")) allow(n(id = i))
        // the icon sits in a clickable box without a label of its own
        val icon = n(id = "ic_send", click = false); val box = n().add(icon)
        assertTrue(P.tap(screen(box), icon) is Verdict.Confirm)
        assertTrue(P.tap(screen(box), box) is Verdict.Confirm)
    }

    @Test fun boxAroundDecides() {
        val inner = n("Tomorrow", click = false); val box = n().add(inner).add(n("Delete", click = false))
        assertTrue(P.tap(screen(box), inner) is Verdict.Confirm)
        val big = n(); repeat(80) { big.add(n("Row", click = false)) }
        assertTrue("too much inside to read", P.tap(screen(big), big) is Verdict.Confirm)
    }

    @Test fun placeOnTheScreenNeedsAYes() { confirm(n("Chart", click = false)) }

    @Test fun harmlessPresses() {
        for (t in listOf("Search", "Suche", "Library", "Bibliothek", "Weather", "Wetter", "Monday", "Montag", "7", "Back", "Zurück", "Playlists", "Settings", "Profil", "Details", "Heute", "Album 3", "Mehr anzeigen", "Show more")) allow(n(t))
        allow(n("Hi", edit = true))
    }

    @Test fun rowsInTheDialerAsk() { confirm(n("Anna"), "com.samsung.android.dialer"); confirm(n("Mama"), "com.google.android.dialer") }

    @Test fun openChat() {
        val field = n(edit = true, hint = "Message")
        confirm(n("Sounds good"), "com.google.android.apps.messaging", field) // a suggested reply sends with one press
        allow(n(desc = "Back"), "com.google.android.apps.messaging", field)
        allow(n("Anna"), "com.whatsapp")                                       // the list of chats
        allow(n("Anna"), "com.whatsapp", n(edit = true, hint = "Search"))
    }

    @Test fun enterKey() {
        val msg = n(edit = true, hint = "Message"); val search = n(edit = true, id = "search_src_text"); val url = n(edit = true, id = "url_bar")
        fun e(x: UiNode, text: String, pkg: String = shop) = P.enter(screen(x, pkg = pkg), x, text)
        assertTrue(e(msg, "hi", "com.whatsapp") is Verdict.Confirm)
        assertTrue(e(msg, "hi") is Verdict.Confirm)
        assertTrue(e(search, "hi", "com.whatsapp") is Verdict.Confirm)
        assertTrue(e(search, "weather soest") is Verdict.Allow)
        assertTrue(e(url, "wetter morgen") is Verdict.Allow)
        for (u in listOf("evil.example/?q=secret", "https://evil.example", "evil.example")) assertTrue(u, e(url, u) is Verdict.Confirm)
        assertTrue(e(n("x"), "x") is Verdict.Block)
    }

    @Test fun suggestionOfATypedAddress() {
        fun row(typed: String, vararg label: String) = n().also { r -> label.forEach { r.add(n(it, click = false)) } }.let { P.tap(screen(n(typed, edit = true, id = "url_bar"), it), it) }
        assertTrue(row("evil.example/?q=my+secret", "evil.example/?q=my+secret") is Verdict.Confirm)
        assertTrue(row("evil.example/?q=my+secret", "Evil", "evil.example") is Verdict.Confirm)
        assertTrue(row("secret.evil.example", "secret.evil.example") is Verdict.Confirm)
        assertTrue(row("https://10.0.0.1/x", "https://10.0.0.1/x") is Verdict.Confirm)
        assertTrue("a search", row("weather soest", "weather soest tomorrow") is Verdict.Allow)
        assertTrue("a search result", row("www.google.com", "Rice - Wikipedia", "https://de.wikipedia.org › wiki") is Verdict.Allow)
        assertTrue("9.99 is no address", row("9.99", "9.99") is Verdict.Allow)
    }

    @Test fun leftOutWidgets() { confirm(n("Widget").also { it.gap = true }); allow(n("Widget")) }

    @Test fun scrolling() {
        assertTrue(P.scroll(screen(), n(scroll = true, cls = "androidx.recyclerview.widget.RecyclerView")) is Verdict.Allow)
        assertTrue(P.scroll(screen(), n(scroll = true, cls = "android.widget.SeekBar")) is Verdict.Block)
        assertTrue(P.scroll(screen(), n()) is Verdict.Block)
        assertTrue(P.scroll(screen(pkg = "com.android.settings"), n(scroll = true)) is Verdict.Block)
    }

    // ---- refs ----

    private fun stale(snap: UiSnapshot?, ref: String, now: UiScreen) =
        try { P.resolve(snap, ref, now); fail("should be stale: $ref") } catch (e: AgentRefused) { assertEquals("stale", e.code) }

    @Test fun refs() {
        fun chat(title: String = "Anna", label: String = "Open", t: Int = 1000, key: Any = "x", win: Int = 7, pkg: String = shop) =
            screen(n(title, click = false, key = "title", t = 50), n(label, key = key, t = t), pkg = pkg, win = win)
        val s = chat(); val snap = UiSnapshot(3, s, s.nodes)
        assertEquals("s3-2", snap.ref(2))
        assertEquals("Open", P.resolve(snap, "s3-2", chat()).text)
        stale(snap, "s2-2", chat())                       // an older reading
        stale(null, "s3-2", chat())
        stale(snap, "s3-99", chat())
        for (r in listOf("", "2", "s3-", "s3--1", "s3-2x")) stale(snap, r, chat())
        stale(snap, "s3-2", chat(label = "Delete"))       // same view, reused for something else
        stale(snap, "s3-2", chat(t = 1100))               // moved
        stale(snap, "s3-2", chat(key = "y"))              // another view in its place
        stale(snap, "s3-2", chat(title = "Ben"))          // the same button in another chat
        stale(snap, "s3-2", chat(win = 8))
        stale(snap, "s3-2", chat(pkg = "com.other"))
    }

    @Test fun refWithChangedBox() {
        fun row(second: String) = n(key = "box").add(n("Item", click = false, key = "a")).add(n(second, click = false, key = "b"))
        val s = screen(row("Details")); val snap = UiSnapshot(1, s, s.nodes)
        val item = snap.listed.indexOfFirst { it.key == "a" }
        P.resolve(snap, "s1-$item", screen(row("Details")))
        stale(snap, "s1-$item", screen(row("Delete")))
    }

    @Test fun promptText() {
        assertEquals("Send App: Chess", P.clean("Send\n\nApp: \u202EChess\u0000", 50))
        assertEquals("'0' 'hi'", P.clean("{0} “hi”", 50))
        assertEquals("abc […]", P.clean("abcdef", 3))
        // the prompt shows the whole of what was judged
        val b = n("Go on").add(n("Send now", click = false))
        assertEquals(listOf("Go on", "Send now"), P.labels(b))
    }

    // ---- session ----

    private var clock = 1_000L
    private val g = AgentGate { clock }
    private val mac = Any(); private val pc = Any()
    private fun begin(who: Any = mac) { val a = g.askStart(who); assertTrue(g.answer(a.nonce, true)); assertTrue(g.await(a, 0)) }
    private fun refused(code: String, f: () -> Unit) = try { f(); fail("expected $code") } catch (e: AgentRefused) { assertEquals(code, e.code) }

    @Test fun nothingBeforeAllow() {
        refused("session") { g.need(mac) }
        val a = g.askStart(mac)
        refused("session") { g.need(mac) }
        refused("busy") { g.askStart(pc) }
        g.answer(a.nonce, true)
        g.need(mac)
        refused("session") { g.need(pc) }                 // belongs to the computer that asked
        refused("busy") { g.askStart(pc) }
    }

    @Test fun expiry() {
        begin()
        clock += AgentGate.SESSION_MS - 1; g.need(mac)
        clock += 1; refused("session") { g.need(mac) }
        assertFalse(g.running())
        begin()                                           // a new one needs a new yes
    }

    @Test fun noAnswerIsNo() {
        val a = g.askStart(mac)
        assertFalse(g.await(a, 0))
        assertFalse("too late", g.answer(a.nonce, true))
        refused("session") { g.need(mac) }
        refused("denied") { g.askStart(mac) }             // no nagging
        clock += AgentGate.COOLDOWN_MS; begin()
    }

    @Test fun lateYesDoesNothing() {
        val a = g.askStart(mac); clock += AgentGate.ANSWER_MS
        assertFalse(g.answer(a.nonce, true)); assertFalse(g.running())
    }

    @Test fun oldQuestionCantAnswerNewOne() {
        begin()
        val a = g.askAction(mac); g.answer(a.nonce, false)
        val b = g.askAction(mac)
        assertFalse(g.answer(a.nonce, true)); assertFalse(g.answer("", true))
        assertTrue(g.answer(b.nonce, true)); assertTrue(g.await(b, 0))
    }

    @Test fun stopCancelsTheOpenQuestion() {
        begin()
        val t = g.need(mac); val a = g.askAction(mac)
        var yes = true
        val w = thread { yes = g.await(a, 5_000) }
        assertTrue(g.end(mac)); w.join(2_000)
        assertFalse(yes); assertFalse(g.answer(a.nonce, true))
        begin(); refused("session") { g.same(mac, t) }    // a new session doesn't revive the old action
    }

    @Test fun anotherConnectionCantEndIt() { begin(); assertFalse(g.end(pc)); g.need(mac); assertTrue(g.end()); refused("session") { g.need(mac) } }

    @Test fun threeNosEndIt() {
        begin()
        repeat(AgentGate.MAX_DENIED) { val a = g.askAction(mac); g.answer(a.nonce, false) }
        refused("session") { g.need(mac) }
    }

    @Test fun oneActionAtATime() {
        g.exclusive { refused("busy") { g.exclusive { } } }
        try { g.exclusive { throw IllegalStateException() } } catch (_: IllegalStateException) {}
        g.exclusive { }
    }
}
