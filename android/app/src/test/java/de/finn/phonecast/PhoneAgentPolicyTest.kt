package de.finn.phonecast

import org.junit.Assert.*
import org.junit.Test
import kotlin.concurrent.thread

class PhoneAgentPolicyTest {
    private val P = PhoneAgentPolicy
    private val shop = "com.example.app"
    private var k = 0

    private fun n(text: String = "", desc: String = "", id: String = "", click: Boolean = true, edit: Boolean = false, hint: String = "", key: Any = "n${k++}",
                  pkg: String = shop, scroll: Boolean = false, secret: Boolean = false, cls: String = "android.widget.Button", extra: String = "", t: Int = 1000, l: Int = 0,
                  pos: String = "", coll: Boolean = false, num: Boolean = false, max: Int = -1) =
        UiNode(key, 7, pkg, cls, if (id.isEmpty()) "" else "$pkg:id/$id", text, desc, hint, extra, l, t, l + 100, t + 50,
            clickable = click, editable = edit, scrollable = scroll, secret = secret, pos = pos, collection = coll, numeric = num, maxLen = max)

    private fun screen(vararg kids: UiNode, pkg: String = shop, app: String = "Example", site: String? = null, win: Int = 7) =
        UiScreen(pkg, app, UiNode("root", win, pkg, "android.widget.FrameLayout", r = 1000, b = 2000).also { r -> kids.forEach { r.add(it) } }, site)

    private fun tap(x: UiNode, pkg: String = shop, app: String = "Example", vararg more: UiNode) = P.tap(screen(x, *more, pkg = pkg, app = app), x)
    private fun allow(x: UiNode, pkg: String = shop, vararg more: UiNode) = assertTrue("allow ${x.own} ${x.viewId}", tap(x, pkg, "Example", *more) is Verdict.Allow)
    private fun confirm(x: UiNode, pkg: String = shop, vararg more: UiNode) = assertTrue("confirm ${x.own} ${x.viewId}", tap(x, pkg, "Example", *more) is Verdict.Confirm)

    // ---- pressing in a web page ----

    @Test fun webPresses() {
        fun web(x: UiNode) = P.webPress(x.also { UiNode("w", 7, shop, "android.webkit.WebView").add(it) })
        assertEquals(PhoneAgentPolicy.WebPress.APP, P.webPress(n("Send")))
        assertEquals(PhoneAgentPolicy.WebPress.KEY, web(n("Send")))
        assertEquals(PhoneAgentPolicy.WebPress.KEY, web(n("Read more", cls = "android.view.View")))
        assertEquals(PhoneAgentPolicy.WebPress.FOCUS, web(n("name", edit = true, cls = "android.widget.EditText")))
        for (c in listOf("CheckBox", "RadioButton", "Switch", "SeekBar", "Spinner", "EditText", "")) assertEquals(c, PhoneAgentPolicy.WebPress.NONE, web(n("x", cls = "android.widget.$c")))
    }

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
        for (u in listOf("https://www.paypal.com/checkout", "sparkasse-example.de", "https://banking.dkb.de/login", "accounts.google.com/signin", "https://user@www.deutsche-bank.de/x", "checkout.shop.com"))
            assertNotNull(u, P.siteBlock(u))
        for (u in listOf("https://de.wikipedia.org/wiki/Bank", "kleinanzeigen.de/s-anzeige/x", "news.example.com", null, "how do i cook rice")) assertNull(u, P.siteBlock(u))
        assertTrue(P.tap(screen(n("Hello"), site = "https://www.paypal.com"), n("Hello")) is Verdict.Block)
    }

    @Test fun credentialScreens() {
        for (t in listOf("Enter your PIN", "Enter PIN", "PIN eingeben", "Passwort bestätigen", "Confirm your password", "Gib deine Geräte-PIN ein", "Muster zeichnen", "Draw your pattern", "Enter the 6 digit otp"))
            assertNotNull(t, P.screenBlock(screen(n(t, click = false), n("1"))))
        assertNull(P.screenBlock(screen(n("Pinned chats", click = false), n("Settings"), n("Password tips for everyone"))))
    }

    // ---- review 7: credential screens ----

    @Test fun secretFieldBlocksTheScreen() {
        val s = screen(n("Next"), n(edit = true, secret = true), n("Help", click = false))
        assertNotNull(P.screenBlock(s)); assertTrue(P.tap(s, s.nodes[1]) is Verdict.Block); assertTrue(P.scroll(s, n(scroll = true)) is Verdict.Block)
    }

    @Test fun codeFields() {
        for (h in listOf("Code", "6-digit code", "Enter code", "SMS code", "Your code", "Sicherheitscode", "Freischaltcode", "6-stelliger Code", "unique code")) assertTrue(h, P.secretField(false, true, 2, "a:id/input", h))
        for (h in listOf("ZIP code", "Postal code", "Postcode", "Promo code", "Rabattcode", "Gutscheincode", "Country code", "Barcode", "Decode")) assertFalse(h, P.secretField(false, true, 1, "a:id/input", h))
        assertNotNull("one box per digit", P.screenBlock(screen(*Array(6) { n(edit = true, max = 1) })))
        assertNotNull("unlabelled short number field", P.screenBlock(screen(n(edit = true, num = true, max = 6))))
        assertNull(P.screenBlock(screen(n(edit = true, num = true, max = 6, hint = "Year"), n(edit = true, num = true, max = 2))))
    }

    @Test fun keypads() {
        fun pad(vararg more: String, pkg: String = shop) = P.screenBlock(screen(*((0..9).map { n("$it") } + more.map { n(it) }).toTypedArray(), pkg = pkg))
        assertNotNull(pad()); assertNotNull(pad("Welcome back", "Cancel"))
        assertNotNull("with letters", P.screenBlock(screen(*listOf("1", "2 ABC", "3 DEF", "4 GHI", "5 JKL", "6 MNO", "7 PQRS", "8 TUV", "9 WXYZ", "0").map { n(it) }.toTypedArray())))
        assertNotNull("digit inside a box", P.screenBlock(screen(*(0..9).map { n().add(n("$it", click = false)) }.toTypedArray())))
        assertNull("calculator", pad("=", "+")); assertNull("timer", pad("00")); assertNull("phone app", pad(pkg = "com.samsung.android.dialer"))
        assertNull("calendar", P.screenBlock(screen(*(1..31).map { n("$it") }.toTypedArray())))
    }

    @Test fun longInstructions() {
        val filler = "We care about the safety of your account and want to make sure that it is really you. ".repeat(20)
        for (t in listOf("To continue, please enter the six digit code that we sent to your phone. ", "Bitte gib zur Sicherheit den Code aus der SMS ein. ", "Please type in your current account password. ", "Bitte geben Sie Ihre persönliche PIN ein. ", "Wir haben dir einen 6-stelligen Code geschickt. "))
            for (x in listOf(t, filler + t, t + filler, filler + t + filler)) assertNotNull(t, P.screenBlock(screen(n(x, click = false))))
        assertNull(P.screenBlock(screen(n(filler, click = false), n("Enter your ZIP code", click = false), n("Use code SAVE10 at checkout", click = false))))
        assertNotNull("too long to judge", P.screenBlock(screen(n("a".repeat(20_001), click = false))))
        assertNull("what was typed isn't an instruction", P.screenBlock(screen(n("please enter the code", edit = true, hint = "Message"))))
    }

    @Test fun instructionsInPieces() {
        fun t(x: String) = n(x, click = false)
        val digits = n(edit = true, num = true)
        assertNotNull(P.screenBlock(screen(t("Enter your"), t("PIN"), digits)))
        assertNotNull(P.screenBlock(screen(t("Enter your"), t("PIN"))))                // also without the field
        assertNotNull(P.screenBlock(screen(t("Bitte"), t("Passwort"), t("eingeben"))))
        for (w in listOf("PIN", "TAN", "Code", "Password", "Security code")) assertNotNull(w, P.screenBlock(screen(t(w), digits)))
        assertNotNull(P.screenBlock(screen(digits, n("Forgot PIN?"))))
        assertNull(P.screenBlock(screen(t("PIN"), n(edit = true, hint = "Message"))))   // a word alone, and no digits wanted
        assertNull(P.screenBlock(screen(t("Quantity"), digits, t("Pattern: striped"))))
        assertNull("far away", P.screenBlock(screen(*(listOf(digits) + (1..12).map { t("Item $it") } + t("PIN")).toTypedArray())))
    }

    // ---- review 10 ----

    @Test fun incompleteScreenIsOffLimits() {
        val b = n("Library"); val f = n(edit = true, hint = "Message"); val l = n(scroll = true)
        val s = UiScreen(shop, "Example", UiNode("root", 7, shop, r = 1000, b = 2000).add(b).add(f).add(l), cut = true)
        assertNotNull(P.screenBlock(s))
        for (v in listOf(P.tap(s, b), P.type(s, f), P.enter(s, f, "x", true), P.scroll(s, l))) assertTrue(v is Verdict.Block)
    }

    // ---- review 8 ----

    @Test fun riskyFieldsAskToo() {
        confirm(n("Delete", edit = true)); confirm(n(desc = "Senden", edit = true)); confirm(n(edit = true, id = "btn_send")); confirm(n(edit = true, extra = "submit order"))
        confirm(n("Anna", edit = true), "com.samsung.android.dialer"); confirm(n(edit = true), "com.google.android.dialer")
        confirm(n("Widget", edit = true).also { it.gap = true })
        allow(n(edit = true, hint = "Message"), "com.whatsapp"); allow(n("evil.example/?q=x", edit = true, id = "url_bar"))
    }

    @Test fun moreRiskyWords() {
        allow(n("Übersetzen")); confirm(n("Ersetzen"))
        for (t in listOf("Jetzt abschließen", "Abschliessen", "Ausführen", "Ausfuehren", "Beseitigen", "Übertragen", "Übernehmen", "Überschreiben", "Unterschreiben", "Durchführen", "Einlösen", "Erwerben",
            "Hinzufügen", "Freischalten", "Trennen", "Beenden", "Ausschalten", "Vernichten", "Abgeben", "Anfordern", "Verschieben", "Gruppe austreten",
            "Execute", "Run", "Run now", "Complete purchase", "Finalize", "Destroy", "Terminate", "Disconnect", "Revoke access", "Overwrite", "Redeem", "Replace", "Sign document", "Turn off", "Turn in", "Request money", "Unfriend", "Claim", "Upgrade"))
            confirm(n(t))
    }

    // ---- review 4: which row a yes is for ----

    private fun ambiguous(s: UiScreen, x: UiNode) = try { P.target(s, x); fail("should be ambiguous") } catch (e: AgentRefused) { assertEquals("ambiguous", e.code) }
    private fun row(name: String?, key: String, t: Int, pos: String = "", button: String = "Delete") =
        UiNode("row$key", 7, shop, l = 0, t = t, r = 1000, b = t + 100, pos = pos).also { r ->
            if (name != null) r.add(n(name, click = false, key = "name$key", t = t)); r.add(n(button, key = "del$key", t = t, l = 800)) }
    private fun listOfRows(vararg rows: UiNode, coll: Boolean = true) =
        screen(UiNode("list", 7, shop, "androidx.recyclerview.widget.RecyclerView", r = 1000, b = 2000, scrollable = true, collection = coll).also { l -> rows.forEach { l.add(it) } })
    private fun UiScreen.at(key: String) = nodes.first { it.key == key }

    @Test fun recycledRowIsNotTheSame() {
        val s = listOfRows(row("Rent.pdf", "A", 100), row("Cat.jpg", "B", 200)); val snap = UiSnapshot(1, s, s.nodes)
        val i = s.nodes.indexOfFirst { it.key == "delA" }
        assertEquals("Rent.pdf", P.target(s, s.at("delA")).text)                       // the question names the row
        // the same button view at the same place, now for another file
        stale(snap, "s1-$i", listOfRows(row("Taxes.pdf", "A", 100), row("Cat.jpg", "B", 200)))
        // same text, another place in the list
        stale(UiSnapshot(1, listOfRows(row("x", "A", 100, "3,0")).let { it }, listOfRows(row("x", "A", 100, "3,0")).nodes), "s1-4", listOfRows(row("x", "A", 100, "4,0")))
    }

    @Test fun scrollingBetweenQuestionAndPressCounts() {
        val a = listOfRows(row("Rent.pdf", "A", 100), row("Cat.jpg", "B", 200))
        fun same(s: UiScreen) = P.target(a, a.at("delA")).state == P.target(s, s.at("delA")).state
        assertTrue(same(listOfRows(row("Rent.pdf", "A", 100), row("Cat.jpg", "B", 200))))
        assertFalse(same(listOfRows(row("Rent.pdf", "A", 100), row("Dog.jpg", "B", 200))))
        assertFalse(same(listOfRows(row("Rent.pdf", "A", 100), row("Cat.jpg", "B", 210))))
        assertFalse(same(listOfRows(row("Rent.pdf", "A", 100), row("Cat.jpg", "C", 200))))
    }

    @Test fun lookalikesAreRefused() {
        val twins = listOfRows(row("Photo", "A", 100), row("Photo", "B", 200)); ambiguous(twins, twins.at("delA"))
        val bare = listOfRows(row(null, "A", 100), row(null, "B", 200)); ambiguous(bare, bare.at("delA"))
        val lone = listOfRows(row(null, "A", 100)); ambiguous(lone, lone.at("delA"))
        // a flat page: nothing says which name goes with which button
        val flat = screen(n("One", click = false), n("Delete", key = "d1"), n("Two", click = false), n("Delete", key = "d2")); ambiguous(flat, flat.at("d1"))
        // rows in a plain scrolling page are told apart too
        val page = screen(UiNode("scroll", 7, shop, r = 1000, b = 2000, scrollable = true).add(UiNode("page", 7, shop).add(row("One", "A", 100)).add(row("Two", "B", 200))))
        assertEquals("Two", P.target(page, page.at("delB")).text)
    }

    @Test fun listInsideARow() {
        // [name, [Delete, Share] scrolling sideways]: the name is outside the inner list
        fun s(name: String?) = listOfRows(UiNode("row", 7, shop, r = 1000, t = 100, b = 200).also { r ->
            if (name != null) r.add(n(name, click = false, key = "name", t = 100))
            r.add(UiNode("inner", 7, shop, r = 1000, t = 100, b = 200, scrollable = true, collection = true).add(n("Delete", key = "del", t = 100)).also { if (name != null) it.add(n("Share", key = "share", t = 100)) }) })
        val a = s("Rent.pdf"); val b = s("Taxes.pdf")
        assertTrue(P.target(a, a.at("del")).text.contains("Rent.pdf"))
        assertNotEquals(P.target(a, a.at("del")).state, P.target(b, b.at("del")).state)
        stale(UiSnapshot(1, a, a.nodes), "s1-${a.nodes.indexOfFirst { it.key == "del" }}", b)
        val bare = s(null); ambiguous(bare, bare.at("del"))
    }

    @Test fun differenceHasToBeVisibleInTheQuestion() {
        val long = "a".repeat(300)
        val s = listOfRows(row(long + "1", "A", 100), row(long + "2", "B", 200)); ambiguous(s, s.at("delA"))
        val ok = listOfRows(row("1$long", "A", 100), row("2$long", "B", 200)); assertTrue(P.target(ok, ok.at("delA")).text.startsWith("1a"))
    }

    @Test fun ordinaryTargetsAreClear() {
        val dialog = screen(n("Delete file?", click = false), n("Cancel"), n("Delete", key = "d")); assertEquals("", P.target(dialog, dialog.at("d")).text)
        val menu = listOfRows(n("Share", key = "m1", pos = "0,0"), n("Delete", key = "m2", pos = "1,0")); P.target(menu, menu.at("m2"))
        // the item is the button, and the list doesn't say which one it is: the next could take its place unseen
        val unnamed = listOfRows(n("Delete", key = "m2")); ambiguous(unnamed, unnamed.at("m2"))
        val nested = n(key = "outer").add(n("Send", key = "inner")); val s = screen(nested); P.target(s, s.at("inner"))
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
        assertTrue(P.enter(screen(), n(edit = true, secret = true), "x", true) is Verdict.Block)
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

    @Test fun nothingPressableIsRefused() { assertTrue(tap(n("Chart", click = false)) is Verdict.Block) }   // review 5: no coordinate taps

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
        fun e(x: UiNode, text: String, pkg: String = shop, ime: Boolean = true) = P.enter(screen(x, pkg = pkg), x, text, ime)
        assertTrue(e(msg, "hi", "com.whatsapp") is Verdict.Confirm)
        assertTrue(e(msg, "hi", ime = false) is Verdict.Confirm)
        // review 9: a name is not enough, only the keyboard's own Search key
        for (x in listOf(search, url, n(edit = true, id = "query"), n(edit = true, hint = "Search"), n(edit = true, desc = "Suche"))) assertTrue(e(x, "weather berlin", ime = false) is Verdict.Confirm)
        assertTrue(e(search, "hi", "com.whatsapp") is Verdict.Confirm)
        assertTrue(e(search, "weather berlin") is Verdict.Allow)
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
        assertTrue("a search", row("weather berlin", "weather berlin tomorrow") is Verdict.Allow)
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
        val a = g.askAction(mac, g.need(mac)); g.answer(a.nonce, false)
        val b = g.askAction(mac, g.need(mac))
        assertFalse(g.answer(a.nonce, true)); assertFalse(g.answer("", true))
        assertTrue(g.answer(b.nonce, true)); assertTrue(g.await(b, 0))
    }

    @Test fun stopCancelsTheOpenQuestion() {
        begin()
        val t = g.need(mac); val a = g.askAction(mac, g.need(mac))
        var yes = true
        val w = thread { yes = g.await(a, 5_000) }
        assertTrue(g.end(mac)); w.join(2_000)
        assertFalse(yes); assertFalse(g.answer(a.nonce, true))
        begin(); refused("session") { g.same(mac, t) }    // a new session doesn't revive the old action
    }

    @Test fun anotherConnectionCantEndIt() { begin(); assertFalse(g.end(pc)); g.need(mac); assertTrue(g.end()); refused("session") { g.need(mac) } }

    @Test fun threeNosEndIt() {
        begin()
        repeat(AgentGate.MAX_DENIED) { val a = g.askAction(mac, g.need(mac)); g.answer(a.nonce, false) }
        refused("session") { g.need(mac) }
    }

    // ---- review 3: remote input is dropped while [AgentGate.asking] ----

    @Test fun askingLastsAsLongAsTheQuestion() {
        assertFalse(g.asking)
        val a = g.askStart(mac); assertTrue(g.asking); g.answer(a.nonce, true); assertFalse(g.asking)
        val b = g.askAction(mac, g.need(mac)); assertTrue(g.asking); g.answer("wrong", true); assertTrue(g.asking); g.await(b, 0); assertFalse(g.asking)
        g.askAction(mac, g.need(mac)); g.end(mac); assertFalse(g.asking)
        val c = g.askStart(mac); g.drop(c); assertFalse(g.asking)
        assertFalse("a dropped question can't be answered", g.answer(c.nonce, true))
        g.askStart(mac)                                   // and it was no refusal
    }

    @Test fun questionIsClosedWhateverFails() {
        fun boom(): Nothing = throw IllegalStateException()
        try { g.put({ g.askStart(mac) }, { boom() }, { boom() }); fail() } catch (_: IllegalStateException) {}
        assertFalse(g.asking)
        assertNotNull("cleaning up fails after a yes", g.put({ g.askStart(mac) }, { a -> assertTrue(g.asking); g.answer(a.nonce, true) }, { assertFalse(g.asking); boom() }))
        assertFalse(g.asking); g.end()
        g.askStart(mac); clock += AgentGate.ANSWER_MS; assertFalse("nobody waits for it", g.asking)
        refused("denied") { g.askStart(mac) }             // it counts as a no
        clock += AgentGate.COOLDOWN_MS; g.askStart(mac)   // and then it isn't in the way
    }

    @Test fun computerCantMoveTheScreenDuringAQuestion() {
        for (m in listOf("app.open", "url.open", "web.url", "call.dial")) assertTrue(m, P.movesScreen(m))
        for (m in listOf("agent.stop", "call.end", "sms.thread", "perms")) assertFalse(m, P.movesScreen(m))
    }

    // ---- review 6 ----

    @Test fun everyStepLooksAgain() {
        var unlocked = true; var linked = true; var did = 0
        fun op() = AgentOp(g, mac, g.active(mac), { unlocked }, { linked })
        refused("session") { op() }
        begin(); var o = op(); o.act { did++ }
        g.end(); refused("session") { o.act { did++ } }                       // Stop between two steps of typing
        begin(); refused("session") { o.act { did++ } }                       // a new session on the same connection
        o = op(); o.act { did++ }; unlocked = false; refused("session") { o.act { did++ } }
        unlocked = true; refused("session") { o.act { did++ } }               // locking ended it for good
        begin(); o = op(); linked = false; refused("session") { o.act { did++ } }; assertFalse(g.running())
        linked = true; begin(); o = op(); clock += AgentGate.SESSION_MS; refused("session") { o.act { did++ } }
        assertEquals(2, did)
    }

    @Test fun queuedRequestStaysInItsSession() {
        begin(); val old = g.active(mac)
        g.end(mac); begin()
        val o = AgentOp(g, mac, old, { false }, { true })
        refused("session") { o.ask() }; refused("session") { o.act { fail() } }
        assertTrue("and doesn't end the new one", g.running()); assertFalse(g.asking)
        refused("session") { AgentOp(g, mac, null, { true }, { true }) }
    }

    @Test fun stopWaitsForTheStepUnderWay() {
        begin(); val t = g.need(mac)
        val inside = java.util.concurrent.CountDownLatch(1); val go = java.util.concurrent.CountDownLatch(1)
        val w = thread { g.commit(mac, t) { inside.countDown(); go.await() } }
        inside.await()
        assertTrue("revoked at once", g.end(mac)); assertFalse(g.idle(20))
        refused("busy") { g.askStart(mac) }
        go.countDown(); assertTrue(g.idle(5_000)); w.join(2_000)
        refused("session") { g.commit(mac, t) { fail() } }
        try { begin(); g.commit(mac, g.need(mac)) { throw IllegalStateException() } } catch (_: IllegalStateException) {}
        assertTrue(g.idle(0))
    }

    @Test fun stopEndsOnlyItsOwnStartOrAnEarlierOne() {
        fun yes(gen: Long) { val a = g.askStart(mac, gen); g.answer(a.nonce, true); assertTrue(g.running()) }
        yes(2); assertFalse(g.end(mac, 1)); assertTrue(g.running())
        assertTrue(g.end(mac, 3)); assertFalse(g.end(mac, 3))                 // a refused restart has raised the number; again: nothing left
        refused("session") { g.askStart(mac, 3) }                             // the Stop was faster than its start
        val a = g.askStart(mac, 4); assertFalse(g.end(mac, 3)); assertTrue(g.asking); assertTrue(g.end(mac, 4)); assertFalse(g.answer(a.nonce, true))
        g.askStart(pc, 1); assertTrue(g.end(pc, 1))                           // each computer counts for itself
    }

    @Test fun anIgnoredQuestionCountsBeforeTheNextOne() {
        val a = g.askStart(mac); clock += AgentGate.ANSWER_MS                 // its waiter hasn't woken up yet
        refused("denied") { g.askStart(pc) }
        assertFalse(g.await(a, 0))
        clock += AgentGate.COOLDOWN_MS; begin()
        val t = g.need(mac)
        repeat(AgentGate.MAX_DENIED) { g.askAction(mac, t); clock += AgentGate.ANSWER_MS }
        refused("session") { g.askAction(mac, t) }                            // the third ignored one ended the session
    }

    @Test fun aStoppedQuestionIsNoLongerOpen() {
        val a = g.askStart(mac); assertTrue(g.open(a))
        g.end(mac); assertFalse(g.open(a))
        val b = g.askStart(mac); assertTrue(g.open(b)); assertFalse(g.open(a))
        clock += AgentGate.ANSWER_MS; assertFalse(g.open(b))
    }

    @Test fun calculatorKeysDontAsk() {
        for (k in listOf("×", "÷", "=", "−", "%", "Multiplication")) assertFalse(k, P.riskyLabel(k))
        for (k in listOf("+", "➤", "✓", "✕", "= ➤", ">")) assertTrue(k, P.riskyLabel(k))
    }

    @Test fun oneActionAtATime() {
        g.exclusive { refused("busy") { g.exclusive { } } }
        try { g.exclusive { throw IllegalStateException() } } catch (_: IllegalStateException) {}
        g.exclusive { }
    }
}
