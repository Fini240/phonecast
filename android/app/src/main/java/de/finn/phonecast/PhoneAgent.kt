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
import android.view.accessibility.AccessibilityWindowInfo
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

    private const val MAX_VISIT = 2500
    private const val MAX_LISTED = 250
    private const val MAX_LABEL = 160
    private const val MAX_CHARS = 20_000
    private const val MAX_TYPE = 4000

    private val gate = AgentGate { SystemClock.elapsedRealtime() }
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var snap: UiSnapshot? = null
    private var nextSnap = 1
    /** Shows the open question again with a note (a press through the mirror doesn't count). */
    @Volatile private var repost: ((String?) -> Unit)? = null

    private fun refuse(code: String, msg: String): Nothing = throw AgentRefused(code, msg)

    /** One request from the computer [origin] (its connection). Runs on that request's own thread. */
    fun handle(hub: HubService, m: String, p: JSONObject, origin: Any?): Any {
        val who = origin ?: refuse("session", "Only a linked computer can do that.")
        return try {
            when (m) {
                "agent.start" -> start(hub, p, who)
                "agent.stop" -> JSONObject().put("stopped", gate.end(who).also { teardown(hub) })
                "agent.screen" -> gate.exclusive { screen(hub, who) }
                "agent.tap" -> gate.exclusive { tap(hub, p, who) }
                "agent.type" -> gate.exclusive { type(hub, p, who) }
                "agent.scroll" -> gate.exclusive { scroll(hub, p, who) }
                "agent.key" -> gate.exclusive { key(hub, p, who) }
                "agent.open" -> gate.exclusive { open(hub, p, who) }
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

    private fun service() = InputService.instance ?: refuse("setup", "Turn on \"Mouse & keyboard\" in the PhoneCast app on the phone first.")

    private fun usable(ctx: Context) = ctx.getSystemService(PowerManager::class.java).isInteractive && !ctx.getSystemService(KeyguardManager::class.java).isKeyguardLocked

    /** Session still there, phone unlocked. Asked before every action and again right before the press. */
    private fun ready(hub: HubService, who: Any): Long {
        val t = gate.need(who)
        if (!usable(hub)) { stop(hub); refuse("session", "The phone is locked, so the session ended.") }
        return t
    }

    private fun start(hub: HubService, p: JSONObject, who: Any): JSONObject {
        service()
        if (!usable(hub)) refuse("locked", "The phone is locked. The user has to unlock it first.")
        val nm = hub.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ASK, tr("AI agents asking to use this phone"), NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_LIVE, tr("An AI agent is using this phone"), NotificationManager.IMPORTANCE_LOW))
        // without the questions and the Stop button there is no session
        if (!nm.areNotificationsEnabled() || listOf(CHANNEL_ASK, CHANNEL_LIVE).any { nm.getNotificationChannel(it)?.importance == NotificationManager.IMPORTANCE_NONE })
            refuse("setup", "Turn on PhoneCast's notifications on the phone first; the user has to be able to say yes and to stop you.")
        val agent = PhoneAgentPolicy.clean(p.optString("agent"), 30).ifEmpty { "AI agent" }
        val reason = PhoneAgentPolicy.clean(p.optString("reason"), 200)
        if (reason.isEmpty()) refuse("failed", "Say what you want to do on the phone (reason).")
        val ask = gate.askStart(who)
        // checked after the question exists: a connection that ends from here on cancels it (lost)
        val computer = hub.linkedName(who) ?: run { gate.end(who); refuse("session", "Only a linked computer can do that.") }
        val yes = question(hub, ask, tr("Let {0} use this phone?", agent),
            "“$reason”\n" + tr("From {0}. For 10 minutes at most it can read the screen, tap and type. Sending, buying and deleting ask you each time.", PhoneAgentPolicy.clean(computer, 40)))
        if (!yes) refuse("denied", "The user didn't allow it on the phone (no, or no answer within 30 seconds).")
        synchronized(this) {
            if (gate.active(who) == null) refuse("session", "The session ended.")
            live(hub, agent, PhoneAgentPolicy.clean(computer, 40))
        }
        return JSONObject().put("seconds", gate.left() / 1000)
    }

    /** Posts a question and waits for its answer. No answer, a swipe and the end of the session are all a no. */
    private fun question(hub: HubService, ask: AgentGate.Ask, title: String, text: String): Boolean {
        val nm = hub.getSystemService(NotificationManager::class.java)
        fun answer(yes: Boolean): PendingIntent = PendingIntent.getService(hub, if (yes) 1 else 0,
            Intent(hub, HubService::class.java).setAction(ACTION_ANSWER).setData(Uri.parse("phonecast://phoneagent/${ask.nonce}/${if (yes) "yes" else "no"}")),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun button(label: String, yes: Boolean) = Notification.Action.Builder(null, tr(label), answer(yes))
            .apply { if (yes && Build.VERSION.SDK_INT >= 31) setAuthenticationRequired(true) }.build()
        val post = { note: String? ->
            val body = if (note == null) text else tr(note) + "\n" + text
            nm.notify(TAG_ASK, 1, Notification.Builder(hub, CHANNEL_ASK)
                .setSmallIcon(R.drawable.ic_tab_agents)
                .setContentTitle(title).setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setCategory(Notification.CATEGORY_REMINDER)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setLocalOnly(true)                              // not on a watch or another device
                .setDeleteIntent(answer(false))
                .setTimeoutAfter(AgentGate.ANSWER_MS)
                .addAction(button("Allow", true)).addAction(button("Deny", false))
                .build())
        }
        repost = post
        try {
            post(null)
            return gate.await(ask)
        } finally {
            repost = null
            nm.cancel(TAG_ASK, 1)
        }
    }

    /** HubService: a button on one of our notifications. */
    fun onAction(hub: HubService, i: Intent) {
        if (i.action == ACTION_STOP) { stop(hub); return }
        val path = i.data?.pathSegments ?: return
        val yes = path.getOrNull(1) == "yes"
        // the yes must come from a finger on the phone, not from the mirror: an agent that controls the computer's
        // mouse could press Allow there
        if (yes && InputService.instance?.touchedRemotely(2000) != false) { repost?.invoke("Tap Allow on the phone itself, not on the computer."); return }
        gate.answer(path.getOrNull(0) ?: return, yes)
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
            .setOngoing(true).setLocalOnly(true).setOnlyAlertOnce(true)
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
        windowsFlag(true)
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
        screenOff?.let { try { hub.unregisterReceiver(it) } catch (_: Exception) {}; windowsFlag(false) }
        screenOff = null
    }

    /** Seeing what lies over the app (needed before a press at a place) is only switched on during a session. */
    private fun windowsFlag(on: Boolean) {
        val svc = InputService.instance ?: return
        try {
            val f = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            svc.serviceInfo = svc.serviceInfo.apply { flags = if (on) flags or f else flags and f.inv() }
        } catch (_: Exception) {}
    }

    // ---------------- reading the screen ----------------

    private fun appName(ctx: Context, pkg: String): String = try {
        ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }

    /** Copies the active window's tree. Text of password and code fields is never even read. */
    private fun capture(svc: InputService): UiScreen {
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
                if (seen >= MAX_VISIT || depth > 80) { cut = true; break }
                val c = i.getChild(k) ?: continue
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
            clickable = i.isClickable, editable = i.isEditable, scrollable = i.isScrollable, enabled = i.isEnabled, checked = i.isChecked, secret = secret)
    }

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

    private fun screen(hub: HubService, who: Any): JSONObject {
        ready(hub, who)
        val s = capture(service())
        val o = JSONObject().put("package", s.pkg).put("app", PhoneAgentPolicy.clean(s.app, 60))
        PhoneAgentPolicy.screenBlock(s)?.let { snap = null; return o.put("blocked", it).put("nodes", JSONArray()) }
        val listed = ArrayList<UiNode>()
        val id = nextSnap++
        val a = JSONArray()
        var chars = 0; var cut = s.cut
        for (n in s.nodes) {
            if (n.r <= n.l || n.b <= n.t) continue
            if (n.secret) { a.put(JSONObject().put("role", "password field").put("b", bounds(n))); continue }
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
        gate.need(who)
        snap = UiSnapshot(id, s, listed)
        if (cut) o.put("cut", true)
        return o.put("nodes", a).put("seconds", gate.left() / 1000)
    }
    private fun bounds(n: UiNode) = JSONArray().put(n.l).put(n.t).put(n.r).put(n.b)

    // ---------------- acting ----------------

    private fun ref(p: JSONObject) = p.optString("ref").also { if (it.isEmpty() || it.length > 24) refuse("stale", "Unknown ref. Read the screen again and use a ref from it.") }

    private fun check(v: Verdict) { if (v is Verdict.Block) refuse("blocked", v.why) }

    /** What the user sees before a yes: the button's whole label, the app, the chat or page, and the text waiting in the field. */
    private fun confirm(hub: HubService, who: Any, s: UiScreen, title: String, what: String, field: String) {
        val app = PhoneAgentPolicy.clean(s.app, 40)                // also in the title: a folded notification shows little else
        val lines = ArrayList<String>()
        lines += what + "\n" + tr("App: {0} ({1})", app, s.pkg)
        if (s.title.isNotBlank()) lines += tr("Screen: {0}", PhoneAgentPolicy.clean(s.title, 60))
        if (field.isNotBlank()) lines += tr("Text in the field: {0}", "“" + PhoneAgentPolicy.clean(field, 240) + "”")
        val ask = gate.askAction(who)
        if (!question(hub, ask, tr(title, app), lines.joinToString("\n"))) {
            gate.need(who)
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
    private fun <T> backTo(svc: InputService, pkg: String, find: (UiScreen) -> T): Pair<UiScreen, T> {
        if (Build.VERSION.SDK_INT >= 31) svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
        val end = SystemClock.uptimeMillis() + 3000
        while (true) {
            Thread.sleep(300)
            val front = svc.rootInActiveWindow?.packageName?.toString()
            val late = SystemClock.uptimeMillis() > end
            if (front == pkg) {
                val s = capture(svc)
                try { return s to find(s) } catch (e: AgentRefused) { if (e.code != "stale" || late) throw e }
            } else if (late) refuse("stale", "The app isn't in front any more, so nothing was pressed. Read the screen again.")
        }
    }

    private fun live(n: UiNode) = n.key as AccessibilityNodeInfo

    /**
     * Looks the ref up on the screen as it is now, applies the rules, asks if they say so, and then does all of that
     * once more: the seconds a question is open are enough for another chat or button to slide in.
     */
    private fun approved(hub: HubService, who: Any, ref: String, title: String, what: (UiNode) -> String, verdict: (UiScreen, UiNode) -> Verdict): Triple<UiScreen, UiNode, Boolean> {
        val t = ready(hub, who)
        val svc = service()
        val old = snap
        var s = capture(svc)
        PhoneAgentPolicy.screenBlock(s)?.let { refuse("blocked", it) }
        var n = PhoneAgentPolicy.resolve(old, ref, s)
        val v = verdict(s, n); check(v)
        if (v !is Verdict.Confirm) { ready(hub, who); return Triple(s, n, false) }
        val field = fieldText(s)
        confirm(hub, who, s, title, what(n), field)
        val again = backTo(service(), s.pkg) { PhoneAgentPolicy.resolve(old, ref, it) }
        s = again.first; n = again.second
        check(verdict(s, n))
        if (fieldText(s) != field) refuse("stale", "The text changed while the question was open, so nothing was pressed. Read the screen again.")
        ready(hub, who); gate.same(who, t)
        return Triple(s, n, true)
    }

    private fun name(n: UiNode): String {
        // the words that made it ask come first, so a long text around them can't push them out of the prompt
        val l = PhoneAgentPolicy.labels(n).sortedByDescending { PhoneAgentPolicy.riskyLabel(it) }
        if (l.isNotEmpty()) return "“" + PhoneAgentPolicy.clean(l.joinToString(" · "), 400) + "”"
        val id = PhoneAgentPolicy.clean((PhoneAgentPolicy.receiver(n) ?: n).viewId.substringAfterLast('/'), 60)
        return if (id.isEmpty()) tr("A button without a label") else tr("A button without a label ({0})", id)
    }

    private fun tap(hub: HubService, p: JSONObject, who: Any): JSONObject {
        val (_, n, asked) = approved(hub, who, ref(p), "Let the agent press this in {0}?", ::name, PhoneAgentPolicy::tap)
        val box = PhoneAgentPolicy.receiver(n)
        if (box != null) {
            if (!live(box).performAction(AccessibilityNodeInfo.ACTION_CLICK)) refuse("failed", "The app didn't take the press. Read the screen again.")
        } else gesture(hub, who, n)
        return JSONObject().put("done", true).put("asked", asked)
    }

    /** Last resort, always after a yes: a real touch in the middle of the node. */
    private fun gesture(hub: HubService, who: Any, n: UiNode) {
        val svc = service()
        val x = (n.l + n.r) / 2; val y = (n.t + n.b) / 2
        if (CaptureService.instance?.watched == true) refuse("busy", "That spot needs a real touch, and those are off while the phone is mirrored to a computer.")
        // something lying over the app would get the touch instead (a heads-up, a bubble, the keyboard)
        val wins = svc.windows
        val own = wins.firstOrNull { it.id == n.win } ?: refuse("failed", "The phone can't tell what is at that spot, so nothing was pressed.")
        val r = Rect()
        if (wins.any { w -> w.layer > own.layer && w.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && run { w.getBoundsInScreen(r); r.contains(x, y) } })
            refuse("failed", "Something covers that spot, so nothing was pressed. Read the screen again.")
        ready(hub, who)
        val done = java.util.concurrent.FutureTask { svc.agentTap(x.toFloat(), y.toFloat()) }
        main.post(done)
        val ok = try { done.get(2, java.util.concurrent.TimeUnit.SECONDS) } catch (e: java.util.concurrent.TimeoutException) { done.cancel(false); throw e }   // never late
        if (!ok) refuse("busy", "Another finger is on the screen, so nothing was pressed. Try again.")
    }

    private fun type(hub: HubService, p: JSONObject, who: Any): JSONObject {
        val text = p.optString("text")
        val enter = p.optBoolean("enter")
        if (text.length > MAX_TYPE) refuse("failed", "That's too long to type at once (4000 characters at most).")
        if (text.any { Character.isISOControl(it) && it != '\n' }) refuse("failed", "Only plain text can be typed.")
        val r = ref(p)
        val (s, n, _) = approved(hub, who, r, "", ::name, PhoneAgentPolicy::type)
        val i = live(n)
        if ('\n' in text && !i.isMultiLine) refuse("failed", "That field takes one line. Leave out the line breaks.")
        val full = if (p.optBoolean("append")) n.text + text else text
        i.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val ok = i.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, full) })
        if (!ok) refuse("failed", "The app didn't take the text.")
        val o = JSONObject().put("typed", true)
        if (!enter) return o
        return try { enter(hub, who, s, i); o.put("enter", true) }
        catch (e: AgentRefused) { o.put("enter", false).put("why", e.message) }
    }

    private fun enter(hub: HubService, who: Any, before: UiScreen, field: AccessibilityNodeInfo) {
        val t = ready(hub, who)
        Thread.sleep(300)                                        // the app takes the text over
        fun now(s: UiScreen): UiNode {
            if (s.pkg != before.pkg || s.root.win != before.root.win) refuse("stale", "The screen changed after typing, so Enter wasn't pressed.")
            return s.nodes.firstOrNull { it.key == field } ?: refuse("stale", "The screen changed after typing, so Enter wasn't pressed.")
        }
        var s = capture(service())
        var n = now(s)
        val v = PhoneAgentPolicy.enter(s, n, n.text); check(v)
        if (v is Verdict.Confirm) {
            val text = n.text; val title = s.title
            confirm(hub, who, s, "Let the agent press Enter in {0}?", tr("Enter sends or opens what is in the field."), text)
            val again = backTo(service(), before.pkg) { x ->
                now(x).also { if (it.text != text || x.title != title) refuse("stale", "The screen changed while the question was open, so Enter wasn't pressed.") }
            }
            s = again.first; n = again.second
            check(PhoneAgentPolicy.enter(s, n, n.text))
        }
        ready(hub, who); gate.same(who, t)
        if (!live(n).performAction(AccessibilityAction.ACTION_IME_ENTER.id)) refuse("failed", "The field has no Enter key.")
    }

    private fun scroll(hub: HubService, p: JSONObject, who: Any): JSONObject {
        val dir = p.optString("dir", "down")
        val (one, other) = when (dir) {
            "down" -> AccessibilityAction.ACTION_SCROLL_DOWN to AccessibilityAction.ACTION_SCROLL_FORWARD
            "up" -> AccessibilityAction.ACTION_SCROLL_UP to AccessibilityAction.ACTION_SCROLL_BACKWARD
            "right" -> AccessibilityAction.ACTION_SCROLL_RIGHT to AccessibilityAction.ACTION_SCROLL_FORWARD
            "left" -> AccessibilityAction.ACTION_SCROLL_LEFT to AccessibilityAction.ACTION_SCROLL_BACKWARD
            else -> refuse("failed", "Direction: up, down, left or right.")
        }
        val (_, n, _) = approved(hub, who, ref(p), "", ::name, PhoneAgentPolicy::scroll)
        val i = live(n)
        val a = listOf(one, other).firstOrNull { it in i.actionList }
        return JSONObject().put("moved", a != null && i.performAction(a.id))   // false: already at the end
    }

    private fun key(hub: HubService, p: JSONObject, who: Any): JSONObject {
        ready(hub, who)
        val svc = service()
        val a = when (p.optString("key")) {
            "home" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
            "back" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
            "recents" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> refuse("failed", "Keys: back, home, recents.")
        }
        // on a blocked screen only the way out works (Back can also answer a dialog)
        if (a != android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME) PhoneAgentPolicy.screenBlock(capture(svc))?.let { refuse("blocked", it) }
        ready(hub, who)
        return JSONObject().put("done", svc.performGlobalAction(a))
    }

    private fun open(hub: HubService, p: JSONObject, who: Any): JSONObject {
        ready(hub, who)
        val pkg = p.optString("pkg")
        if (!Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$").matches(pkg) || pkg.length > 200) refuse("failed", "That isn't an app's package name.")
        PhoneAgentPolicy.appBlock(pkg, appName(hub, pkg))?.let { refuse("blocked", it) }
        val i = hub.packageManager.getLaunchIntentForPackage(pkg) ?: refuse("failed", "That app isn't installed.")
        service().startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return JSONObject().put("done", true)
    }
}
