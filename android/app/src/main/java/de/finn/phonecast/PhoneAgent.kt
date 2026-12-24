package de.finn.phonecast

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.inputmethod.EditorInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * AI agents on the linked computer (Claude Code, Codex) reading and operating this phone, without USB debugging:
 * requests "agent.*" (Features). The rules are in PhoneAgentPolicy.kt; here is the Android side of them. A session
 * needs a yes on the phone, lasts 10 minutes at most, belongs to the connection that asked, shows a notification
 * with Stop all the time, and ends when the screen turns off or locks or that connection is gone.
 *
 * Nothing that is on the screen or typed is ever logged, and refusals use fixed texts.
 */
object PhoneAgent {
    const val ACTION_ANSWER = "de.finn.phonecast.AGENT_PHONE_ANSWER"
    const val ACTION_STOP = "de.finn.phonecast.AGENT_PHONE_STOP"
    private const val CHANNEL_ASK = "phoneagent"
    private const val CHANNEL_LIVE = "phoneagent-live"
    private const val TAG_ASK = "phoneagent-ask"
    private const val TAG_LIVE = "phoneagent-live"

    private const val MAX_VISIT = 4000
    private const val MAX_DEPTH = 150
    private const val MAX_LISTED = 250
    private const val MAX_LABEL = 160
    private const val MAX_CHARS = 20_000
    private const val MAX_TYPE = 4000

    private val gate = AgentGate { SystemClock.elapsedRealtime() }
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var snap: UiSnapshot? = null
    private var nextSnap = 1
    /** A question is open: InputService drops everything a computer sends except letting go, so that only a finger on the phone can answer. */
    val asking: Boolean get() = gate.asking

    private fun refuse(code: String, msg: String): Nothing = throw AgentRefused(code, msg)

    /** The session of the computer [origin] right now. Asked when a request arrives, not when its turn comes: it must not slip into a later session. */
    fun session(origin: Any?): Long? = origin?.let { gate.active(it) }

    /** agent.stop: ends what the computer's start number "gen" or an earlier one began. Never waits (hub thread). False: there was nothing. */
    fun end(p: JSONObject, origin: Any?): Boolean = origin != null && gate.end(origin, p.optLong("gen", Long.MAX_VALUE))
    /** The rest of a Stop: clears up and waits for a press that is on its way. May take 2 s. */
    fun ended(hub: HubService) { teardown(hub); gate.idle(2000) }

    /** One request from the computer [origin] (its connection), which arrived in [session]. */
    fun handle(hub: HubService, m: String, p: JSONObject, origin: Any?, session: Long?): Any {
        val who = origin ?: refuse("session", "Only a linked computer can do that.")
        return try {
            when (m) {
                "agent.start" -> start(hub, p, who)
                "agent.screen" -> gate.exclusive { screen(op(hub, who, session)) }
                "agent.tap" -> gate.exclusive { tap(hub, p, who, op(hub, who, session)) }
                "agent.type" -> gate.exclusive { type(hub, p, who, op(hub, who, session)) }
                "agent.scroll" -> gate.exclusive { scroll(hub, p, who, op(hub, who, session)) }
                "agent.key" -> gate.exclusive { key(p, op(hub, who, session)) }
                "agent.open" -> gate.exclusive { open(hub, p, op(hub, who, session)) }
                else -> refuse("failed", "Unknown phone action.")
            }
        } catch (e: AgentRefused) { throw e
        } catch (_: Exception) {
            // whatever Android says could quote the screen: a fixed text instead
            refuse("failed", "The phone couldn't do that.")
        } finally {
            if (!gate.running()) teardown(hub)
        }
    }

    // ---------------- session ----------------

    private fun service() = InputService.instance ?: refuse("setup", "Turn on \"Mouse & keyboard\" in the Pockdoor app on the phone first.")

    private fun usable(ctx: Context) = ctx.getSystemService(PowerManager::class.java).isInteractive && !ctx.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun op(hub: HubService, who: Any, session: Long?) = AgentOp(gate, who, session, { usable(hub) }, { hub.linkedName(who) != null }).also { it.check() }

    private fun start(hub: HubService, p: JSONObject, who: Any): JSONObject {
        service()
        if (!usable(hub)) refuse("locked", "The phone is locked. The user has to unlock it first.")
        val nm = hub.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ASK, tr("AI agents asking to use this phone"), NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_LIVE, tr("An AI agent is using this phone"), NotificationManager.IMPORTANCE_LOW))
        // without the questions and the Stop button there is no session
        if (!nm.areNotificationsEnabled() || listOf(CHANNEL_ASK, CHANNEL_LIVE).any { nm.getNotificationChannel(it)?.importance == NotificationManager.IMPORTANCE_NONE })
            refuse("setup", "Turn on Pockdoor's notifications on the phone first; the user has to be able to say yes and to stop you.")
        val agent = PhoneAgentPolicy.clean(p.optString("agent"), 30).ifEmpty { "AI agent" }
        val reason = PhoneAgentPolicy.clean(p.optString("reason"), 200)
        if (reason.isEmpty()) refuse("failed", "Say what you want to do on the phone (reason).")
        var computer = ""
        val yes = question(hub, { gate.askStart(who, p.optLong("gen", Long.MAX_VALUE)) }, {
            // looked up once the question exists: a connection that ends from here on cancels it (lost)
            computer = PhoneAgentPolicy.clean(hub.linkedName(who) ?: refuse("session", "Only a linked computer can do that."), 40)
            tr("Let {0} use this phone?", agent) to
                "“$reason”\n" + tr("From {0}. For 10 minutes at most it can read the screen, tap and type. Sending, buying and deleting ask you each time.", computer)
        }) ?: refuse("denied", "The user didn't allow it on the phone (no, or no answer within 30 seconds).")
        synchronized(this) {
            if (gate.active(who) != yes.session) refuse("session", "The session ended.")
            live(hub, agent, computer)
        }
        return JSONObject().put("seconds", gate.left() / 1000)
    }

    /** Posts a question and waits for its answer. No answer, a swipe and the end of the session are all a no (null). */
    private fun question(hub: HubService, open: () -> AgentGate.Ask, words: () -> kotlin.Pair<String, String>): AgentGate.Ask? {
        val nm = hub.getSystemService(NotificationManager::class.java)
        return gate.put(open, show = { ask ->
            val (title, text) = words()
            val body = text + "\n" + tr("Answer on the phone itself. Mouse and keyboard from the computer are off until then.")
            fun answer(yes: Boolean): PendingIntent = PendingIntent.getService(hub, if (yes) 1 else 0,
                Intent(hub, HubService::class.java).setAction(ACTION_ANSWER).setData(Uri.parse("phonecast://phoneagent/${ask.nonce}/${if (yes) "yes" else "no"}")),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            fun button(label: String, yes: Boolean) = Notification.Action.Builder(null, tr(label), answer(yes))
                .apply { if (yes && Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true) }.build()
            // nothing new gets in any more; what a computer began before is over before the question shows
            if (!service().drainRemote { gate.open(ask) }) refuse("busy", "The phone is being touched from a computer. Try again in a moment.")
            if (!gate.open(ask)) return@put                      // stopped meanwhile
            nm.notify(TAG_ASK + ask.nonce, 1, Notification.Builder(hub, CHANNEL_ASK)
                .setSmallIcon(R.drawable.ic_tab_agents)
                .setContentTitle(title).setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setCategory(Notification.CATEGORY_REMINDER).setGroup(CHANNEL_ASK)
                .setVisibility(CaptureService.questionVisibility(hub))
                .setLocalOnly(true)                              // not on a watch or another device
                .setDeleteIntent(answer(false))
                .setTimeoutAfter(AgentGate.ANSWER_MS)
                .addAction(button("Allow", true)).addAction(button("Deny", false))
                .build())
        }, hide = { nm.cancel(TAG_ASK + it.nonce, 1) })
    }

    /** HubService: a button on one of our notifications. */
    fun onAction(hub: HubService, i: Intent) {
        if (i.action == ACTION_STOP) { stop(hub); return }
        val path = i.data?.pathSegments ?: return
        gate.answer(path.getOrNull(0) ?: return, path.getOrNull(1) == "yes")
        if (!gate.running()) teardown(hub)
    }

    private var screenOff: BroadcastReceiver? = null
    private val timeUp = Runnable { HubService.instance?.let { stop(it) } }
    /** The session runs: Stop button, clock, screen-off watch. */
    private fun live(hub: HubService, agent: String, computer: String) {
        snap = null
        val nm = hub.getSystemService(NotificationManager::class.java)
        val stop = PendingIntent.getService(hub, 2, Intent(hub, HubService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        nm.notify(TAG_LIVE, 1, Notification.Builder(hub, CHANNEL_LIVE)
            .setSmallIcon(R.drawable.ic_tab_agents)
            .setContentTitle(tr("{0} is using this phone", agent))
            .setContentText(tr("From {0}. Stop ends it at once.", computer))
            .setOngoing(true).setLocalOnly(true).setOnlyAlertOnce(true).setGroup(CHANNEL_LIVE)
            // a "live update" (Android 16): stays apart from the other notifications, so Stop is always in sight
            .apply {
                extras.putBoolean("android.requestPromotedOngoing", true)
                if (Build.VERSION.SDK_INT >= 36) try {
                    Notification.Builder::class.java.getMethod("setShortCriticalText", String::class.java).invoke(this, tr("Agent"))
                } catch (_: Exception) {}
            }
            .setUsesChronometer(true).setChronometerCountDown(true).setShowWhen(true).setWhen(System.currentTimeMillis() + gate.left())
            .setDeleteIntent(stop)                               // newer Androids let you swipe it away: that stops it too
            .addAction(Notification.Action.Builder(null, tr("Stop"), stop).build())
            .build())
        main.removeCallbacks(timeUp); main.postDelayed(timeUp, gate.left())
        if (screenOff == null) {
            val r = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { stop(hub) } }
            hub.registerReceiver(r, IntentFilter(Intent.ACTION_SCREEN_OFF))
            screenOff = r
        }
        imeFlag(true)
    }

    /** Ends the session and any open question, whoever it belongs to. */
    fun stop(hub: HubService) { gate.end(); teardown(hub) }
    /** A connection is gone (closed or replaced by its own reconnect). */
    fun lost(hub: HubService, who: Any) { if (gate.end(who)) teardown(hub) }

    @Synchronized private fun teardown(hub: HubService) {
        if (gate.running()) return
        snap = null
        main.removeCallbacks(timeUp)
        hub.getSystemService(NotificationManager::class.java).cancel(TAG_LIVE, 1)
        screenOff?.let { try { hub.unregisterReceiver(it) } catch (_: Exception) {}; imeFlag(false) }
        screenOff = null
    }

    /** Reading which action the keyboard's Enter key has (Android 13+) is only switched on during a session. Without it Enter always asks. */
    private fun imeFlag(on: Boolean) {
        val svc = InputService.instance ?: return
        if (Build.VERSION.SDK_INT < 33) return
        main.post {
            try {
                val f = AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                svc.serviceInfo = svc.serviceInfo.apply { flags = if (on) flags or f else flags and f.inv() }
            } catch (_: Exception) {}
        }
    }

    /** The keyboard shows "Search" for the field that has the cursor, and that is [field]. */
    private fun searchKey(svc: InputService, field: AccessibilityNodeInfo): Boolean {
        if (Build.VERSION.SDK_INT < 33 || !field.isFocused) return false
        val im = svc.inputMethod ?: return false
        val e = im.currentInputEditorInfo ?: return false
        return im.currentInputStarted && e.packageName == field.packageName?.toString() && e.actionLabel == null &&
            e.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION == 0 && e.imeOptions and EditorInfo.IME_MASK_ACTION == EditorInfo.IME_ACTION_SEARCH
    }

    // ---------------- reading the screen ----------------

    private fun appName(ctx: Context, pkg: String): String = try {
        ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }

    /** The active window, in full if at all possible: a part that is just changing gets two more chances. */
    private fun capture(svc: InputService): UiScreen {
        var s = captureOnce(svc)
        repeat(2) { if (s.cut) { Thread.sleep(150); s = captureOnce(svc) } }
        return s
    }

    /** Copies the active window's tree. Text of password and code fields is never even read. */
    private fun captureOnce(svc: InputService): UiScreen {
        if (Build.VERSION.SDK_INT >= 33) svc.clearCache()
        val root = svc.rootInActiveWindow ?: refuse("failed", "The phone shows nothing readable right now. Try again in a moment.")
        val pkg = root.packageName?.toString() ?: ""
        val app = appName(svc, pkg)
        // a blocked app isn't walked at all
        if (PhoneAgentPolicy.appBlock(pkg, app) != null) return UiScreen(pkg, app, copy(root, pkg, bare = true))
        var seen = 0; var cut = false; var bar: String? = null
        fun walk(i: AccessibilityNodeInfo, depth: Int): UiNode {
            seen++
            val n = copy(i, pkg)
            if (bar == null && n.viewId.substringAfterLast('/') in URL_BARS) bar = n.text.takeIf { it.isNotBlank() }
            if (n.secret) return n
            for (k in 0 until i.childCount) {
                if (seen >= MAX_VISIT || depth > MAX_DEPTH) { cut = true; break }
                val c = i.getChild(k) ?: run { cut = true; null } ?: continue
                val from = c.packageName?.toString() ?: pkg
                if (from != pkg && PhoneAgentPolicy.appBlock(from) != null) { n.gap = true; continue }   // a blocked app's widget
                if (c.isVisibleToUser) n.add(walk(c, depth + 1))
            }
            return n
        }
        val tree = walk(root, 0)
        // the address bar hides while a page scrolls: then the page remembered from it (WebNow)
        val seenPage = WebNow.last?.takeIf { WebNow.front && it.pkg == pkg }?.url
        val site = listOfNotNull(bar, seenPage).let { l -> l.firstOrNull { PhoneAgentPolicy.siteBlock(it) != null } ?: l.firstOrNull() }
        return UiScreen(pkg, app, tree, site, cut)
    }
    private val URL_BARS = setOf("url_bar", "location_bar_edit_text", "mozac_browser_toolbar_url_view", "url_field", "omnibarTextInput", "addressbarEdit")

    private fun copy(i: AccessibilityNodeInfo, pkg: String, bare: Boolean = false): UiNode {
        val r = Rect(); i.getBoundsInScreen(r)
        val id = i.viewIdResourceName ?: ""
        val hint = i.hintText?.toString() ?: ""
        val label = if (i.isEditable) i.labeledBy?.let { (it.text ?: it.contentDescription)?.toString() } ?: "" else ""
        val desc = i.contentDescription?.toString() ?: ""
        val secret = !bare && PhoneAgentPolicy.secretField(i.isPassword, i.isEditable, i.inputType, id, hint, label, if (i.isEditable) desc else "")
        val hide = bare || secret
        val extra = if (hide) "" else listOfNotNull(
            i.actionList.firstOrNull { it.id == AccessibilityNodeInfo.ACTION_CLICK }?.label, i.stateDescription, i.tooltipText, label.ifEmpty { null },
        ).joinToString(" · ")
        return UiNode(i, i.windowId, i.packageName?.toString() ?: pkg, i.className?.toString() ?: "", id,
            text = if (hide || i.isShowingHintText) "" else i.text?.toString() ?: "", desc = if (hide) "" else desc, hint = if (hide) "" else hint, extra = extra,
            l = r.left, t = r.top, r = r.right, b = r.bottom,
            clickable = i.isClickable, editable = i.isEditable, scrollable = i.isScrollable, enabled = i.isEnabled, checked = i.isChecked, secret = secret,
            pos = i.collectionItemInfo?.let { "${it.rowIndex},${it.columnIndex}" }.orEmpty() + (if (Build.VERSION.SDK_INT >= 33) i.uniqueId?.let { "#$it" }.orEmpty() else ""),
            collection = i.collectionInfo != null || LISTS.any { i.className?.endsWith(it) == true },
            numeric = i.inputType and 0xf == 2 || i.inputType and 0xf == 3, maxLen = i.maxTextLength)
    }

    private val LISTS = listOf("RecyclerView", "ListView", "GridView")

    private fun role(n: UiNode): String {
        val c = n.cls.substringAfterLast('.')
        return when {
            n.editable -> "text field"
            c.contains("Switch") || c.contains("Toggle") -> "switch"
            c.contains("CheckBox") -> "checkbox"
            c.contains("RadioButton") -> "radio button"
            c.contains("SeekBar") -> "slider"
            c.contains("Button") -> "button"
            c.contains("Image") -> "image"
            n.scrollable -> "list"
            n.clickable -> "button"
            else -> "text"
        }
    }

    private fun screen(op: AgentOp): JSONObject {
        val s = capture(service())
        val o = JSONObject().put("package", s.pkg).put("app", PhoneAgentPolicy.clean(s.app, 60))
        PhoneAgentPolicy.screenBlock(s)?.let { snap = null; return o.put("blocked", it).put("nodes", JSONArray()) }
        val listed = ArrayList<UiNode>()
        val id = nextSnap++
        val a = JSONArray()
        // the rules have seen all of it (screenBlock); only the answer is shortened
        var chars = 0; var cut = false
        for (n in s.nodes) {
            if (n.r <= n.l || n.b <= n.t) continue
            if (n.own.isEmpty() && !n.clickable && !n.editable && !n.scrollable) continue
            if (listed.size >= MAX_LISTED || chars > MAX_CHARS) { cut = true; break }
            val e = JSONObject().put("ref", "s$id-${listed.size}").put("role", role(n)).put("b", bounds(n))
            val label = PhoneAgentPolicy.clean(n.own.distinct().joinToString(" · "), MAX_LABEL)
            if (label.isNotEmpty()) e.put("text", label) else n.viewId.substringAfterLast('/').takeIf { it.isNotEmpty() }?.let { e.put("id", PhoneAgentPolicy.clean(it, 60)) }
            if (n.clickable) e.put("click", true)
            if (n.scrollable) e.put("scroll", true)
            if (n.checked) e.put("checked", true)
            if (!n.enabled) e.put("disabled", true)
            chars += label.length + 60
            listed += n
            a.put(e)
        }
        op.check()
        snap = UiSnapshot(id, s, listed)
        if (cut) o.put("cut", true)
        return o.put("nodes", a).put("seconds", gate.left() / 1000)
    }
    private fun bounds(n: UiNode) = JSONArray().put(n.l).put(n.t).put(n.r).put(n.b)

    // ---------------- acting ----------------

    private fun ref(p: JSONObject) = p.optString("ref").also { if (it.isEmpty() || it.length > 24) refuse("stale", "Unknown ref. Read the screen again and use a ref from it.") }

    private fun check(v: Verdict) { if (v is Verdict.Block) refuse("blocked", v.why) }

    /** What the user sees before a yes: the button's whole label, the app, the chat or page, and the text waiting in the field. */
    private fun confirm(hub: HubService, op: AgentOp, s: UiScreen, title: String, what: String, item: String, field: String) {
        val app = PhoneAgentPolicy.clean(s.app, 40)                // also in the title: a folded notification shows little else
        val lines = ArrayList<String>()
        lines += what + "\n" + tr("App: {0} ({1})", app, s.pkg)
        if (item.isNotBlank()) lines += tr("Belongs to: {0}", "“$item”")
        if (s.title.isNotBlank()) lines += tr("Screen: {0}", PhoneAgentPolicy.clean(s.title, 60))
        if (field.isNotBlank()) lines += tr("Text in the field: {0}", "“" + PhoneAgentPolicy.clean(field, 240) + "”")
        if (question(hub, op::ask, { tr(title, app) to lines.joinToString("\n") }) == null) {
            op.check()
            refuse("denied", "The user didn't allow this on the phone (no, or no answer within 30 seconds). Don't try it another way.")
        }
    }

    /** The text that a send button would send: the focused field's, else the first field with text. */
    private fun fieldText(s: UiScreen): String = s.nodes.filter { it.editable && !it.secret && it.text.isNotBlank() }
        .let { l -> l.firstOrNull { (it.key as? AccessibilityNodeInfo)?.isFocused == true } ?: l.firstOrNull() }?.text ?: ""

    /**
     * After a yes the notification shade may still cover the app: close it and wait until the app is in front again and
     * [find] recognises the screen (the keyboard may still be coming back). It has to match exactly; only the time to get there is given.
     */
    private fun <T> backTo(op: AgentOp, svc: InputService, pkg: String, find: (UiScreen) -> T): Pair<UiScreen, T> {
        if (Build.VERSION.SDK_INT >= 31) op.act { svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE) }
        val end = SystemClock.uptimeMillis() + 3000
        while (true) {
            Thread.sleep(300)
            val front = svc.rootInActiveWindow?.packageName?.toString()
            val late = SystemClock.uptimeMillis() > end
            if (front == pkg) {
                val s = capture(svc)
                if (s.cut && !late) continue
                try { return s to find(s) } catch (e: AgentRefused) { if (e.code != "stale" || late) throw e }
            } else if (late) refuse("stale", "The app isn't in front any more, so nothing was pressed. Read the screen again.")
        }
    }

    private fun live(n: UiNode) = n.key as AccessibilityNodeInfo

    /**
     * Looks the ref up on the screen as it is now, applies the rules, asks if they say so, and then does all of that
     * once more: the seconds a question is open are enough for another chat or button to slide in.
     */
    private fun approved(hub: HubService, who: Any, op: AgentOp, ref: String, title: String, what: (UiNode) -> String, verdict: (UiScreen, UiNode) -> Verdict): Triple<UiScreen, UiNode, Boolean> {
        val svc = service()
        val old = snap
        var s = capture(svc)
        PhoneAgentPolicy.screenBlock(s)?.let { refuse("blocked", it) }
        var n = PhoneAgentPolicy.resolve(old, ref, s)
        val v = verdict(s, n); check(v)
        if (v !is Verdict.Confirm) return Triple(s, n, false)
        val field = fieldText(s)
        val target = PhoneAgentPolicy.target(s, n)
        confirm(hub, op, s, title, what(n), target.text, field)
        val again = backTo(op, service(), s.pkg) { x -> PhoneAgentPolicy.resolve(old, ref, x).also { same(target, x, it) } }
        s = again.first; n = again.second
        check(verdict(s, n))
        if (fieldText(s) != field) refuse("stale", "The text changed while the question was open, so nothing was pressed. Read the screen again.")
        return Triple(s, n, true)
    }

    /** The list around it hasn't moved or changed since the question: the yes was for exactly this item. */
    private fun same(target: PhoneAgentPolicy.Target, s: UiScreen, n: UiNode) {
        if (PhoneAgentPolicy.target(s, n).state != target.state) refuse("stale", "The screen changed while the question was open, so nothing was pressed. Read the screen again.")
    }

    private fun name(n: UiNode): String {
        // the words that made it ask come first, so a long text around them can't push them out of the prompt
        val l = PhoneAgentPolicy.labels(n).sortedByDescending { PhoneAgentPolicy.riskyLabel(it) }
        if (l.isNotEmpty()) return "“" + PhoneAgentPolicy.clean(l.joinToString(" · "), 400) + "”"
        val id = PhoneAgentPolicy.clean((PhoneAgentPolicy.receiver(n) ?: n).viewId.substringAfterLast('/'), 60)
        return if (id.isEmpty()) tr("A button without a label") else tr("A button without a label ({0})", id)
    }

    private fun tap(hub: HubService, p: JSONObject, who: Any, op: AgentOp): JSONObject {
        val (_, n, asked) = approved(hub, who, op, ref(p), "Let the agent press this in {0}?", ::name, PhoneAgentPolicy::tap)
        val box = PhoneAgentPolicy.receiver(n) ?: refuse("blocked", "That element can't be pressed. Use one marked tap.")
        // a text field without a yes only gets the cursor; its click could do anything
        val a = if (box.editable && !asked) AccessibilityNodeInfo.ACTION_FOCUS else AccessibilityNodeInfo.ACTION_CLICK
        if (PhoneAgentPolicy.inWeb(box)) return webPress(op, ref(p), box, asked)
        // a field that has the cursor already doesn't take the focus again
        if (!op.act { (a == AccessibilityNodeInfo.ACTION_FOCUS && live(box).isFocused) || live(box).performAction(a) }) refuse("failed", "The app didn't take the press. Read the screen again.")
        return JSONObject().put("done", true).put("asked", asked)
    }

    /** [PhoneAgentPolicy.webPress]: focus exactly this element, look again that it is still the approved one, then the OK key. */
    private fun webPress(op: AgentOp, ref: String, box: UiNode, asked: Boolean): JSONObject {
        val how = PhoneAgentPolicy.webPress(box)
        val i = live(box)
        if (how == PhoneAgentPolicy.WebPress.NONE || Build.VERSION.SDK_INT < 33 || i.isCheckable)
            refuse("failed", "The browser doesn't let apps press this kind of element. Ask the user to press it.")
        val done = JSONObject().put("done", true).put("asked", asked)
        if (!i.isFocused) op.act { i.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        val end = SystemClock.uptimeMillis() + 1200
        while (!(i.refresh() && i.isFocused)) {
            if (SystemClock.uptimeMillis() > end) refuse("failed", "The browser doesn't let apps press this element, so nothing was pressed. Ask the user to press it.")
            Thread.sleep(60)
        }
        if (how == PhoneAgentPolicy.WebPress.FOCUS) return done
        // a page may react to the focus: the element has to say what it said when it was allowed
        val svc = service()
        val s = capture(svc)
        val n = PhoneAgentPolicy.resolve(snap, ref, s)
        val now = PhoneAgentPolicy.receiver(n)
        val v = PhoneAgentPolicy.tap(s, n); check(v)
        if (now == null || now.key != box.key || PhoneAgentPolicy.labels(now) != PhoneAgentPolicy.labels(box) || (v is Verdict.Confirm && !asked))
            refuse("stale", "The page changed, so nothing was pressed. Read the screen again.")
        val sent = op.act {
            svc.rootInActiveWindow?.windowId == box.win && svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) == i &&
                svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_DPAD_CENTER)
        }
        if (!sent) refuse("stale", "Something else came to the front, so nothing was pressed. Read the screen again.")
        return done
    }

    private fun type(hub: HubService, p: JSONObject, who: Any, op: AgentOp): JSONObject {
        val text = p.optString("text")
        val enter = p.optBoolean("enter")
        if (text.length > MAX_TYPE) refuse("failed", "That's too long to type at once (4000 characters at most).")
        if (text.any { Character.isISOControl(it) && it != '\n' }) refuse("failed", "Only plain text can be typed.")
        val r = ref(p)
        val (s, n, _) = approved(hub, who, op, r, "", ::name, PhoneAgentPolicy::type)
        val i = live(n)
        if ('\n' in text && !i.isMultiLine) refuse("failed", "That field takes one line. Leave out the line breaks.")
        val full = if (p.optBoolean("append")) n.text + text else text
        op.act { i.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        val ok = op.act { i.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, full) }) }
        if (!ok) refuse("failed", "The app didn't take the text.")
        val o = JSONObject().put("typed", true)
        if (!enter) return o
        return try { enter(hub, who, op, s, i); o.put("enter", true) }
        catch (e: AgentRefused) { o.put("enter", false).put("why", e.message) }
    }

    private fun enter(hub: HubService, who: Any, op: AgentOp, before: UiScreen, field: AccessibilityNodeInfo) {
        Thread.sleep(300)                                        // the app takes the text over
        fun now(s: UiScreen): UiNode {
            if (s.pkg != before.pkg || s.root.win != before.root.win) refuse("stale", "The screen changed after typing, so Enter wasn't pressed.")
            return s.nodes.firstOrNull { it.key == field } ?: refuse("stale", "The screen changed after typing, so Enter wasn't pressed.")
        }
        var s = capture(service())
        var n = now(s)
        val v = PhoneAgentPolicy.enter(s, n, n.text, searchKey(service(), live(n))); check(v)
        if (v is Verdict.Confirm) {
            val text = n.text; val title = s.title; val site = s.site
            val target = PhoneAgentPolicy.target(s, n)
            confirm(hub, op, s, "Let the agent press Enter in {0}?", tr("Enter sends or opens what is in the field."), target.text, text)
            val again = backTo(op, service(), before.pkg) { x ->
                now(x).also {
                    if (it.text != text || x.title != title || x.site != site) refuse("stale", "The screen changed while the question was open, so Enter wasn't pressed.")
                    same(target, x, it)
                }
            }
            s = again.first; n = again.second
            check(PhoneAgentPolicy.enter(s, n, n.text, false))
        }
        if (!op.act { live(n).performAction(AccessibilityAction.ACTION_IME_ENTER.id) }) refuse("failed", "The field has no Enter key.")
    }

    private fun scroll(hub: HubService, p: JSONObject, who: Any, op: AgentOp): JSONObject {
        val dir = p.optString("dir", "down")
        val (one, other) = when (dir) {
            "down" -> AccessibilityAction.ACTION_SCROLL_DOWN to AccessibilityAction.ACTION_SCROLL_FORWARD
            "up" -> AccessibilityAction.ACTION_SCROLL_UP to AccessibilityAction.ACTION_SCROLL_BACKWARD
            "right" -> AccessibilityAction.ACTION_SCROLL_RIGHT to AccessibilityAction.ACTION_SCROLL_FORWARD
            "left" -> AccessibilityAction.ACTION_SCROLL_LEFT to AccessibilityAction.ACTION_SCROLL_BACKWARD
            else -> refuse("failed", "Direction: up, down, left or right.")
        }
        val (_, n, _) = approved(hub, who, op, ref(p), "", ::name, PhoneAgentPolicy::scroll)
        val i = live(n)
        val a = listOf(one, other).firstOrNull { it in i.actionList }
        return JSONObject().put("moved", a != null && op.act { i.performAction(a.id) })   // false: already at the end
    }

    private fun key(p: JSONObject, op: AgentOp): JSONObject {
        val svc = service()
        val a = when (p.optString("key")) {
            "home" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
            "back" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
            "recents" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> refuse("failed", "Keys: back, home, recents.")
        }
        // on a blocked screen only the way out works (Back can also answer a dialog)
        if (a != android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME) PhoneAgentPolicy.screenBlock(capture(svc))?.let { refuse("blocked", it) }
        return JSONObject().put("done", op.act { svc.performGlobalAction(a) })
    }

    private fun open(hub: HubService, p: JSONObject, op: AgentOp): JSONObject {
        val pkg = p.optString("pkg")
        if (!Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$").matches(pkg) || pkg.length > 200) refuse("failed", "That isn't an app's package name.")
        PhoneAgentPolicy.appBlock(pkg, appName(hub, pkg))?.let { refuse("blocked", it) }
        val i = hub.packageManager.getLaunchIntentForPackage(pkg) ?: refuse("failed", "That app isn't installed.")
        val svc = service()
        op.act { svc.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        return JSONObject().put("done", true)
    }
}
