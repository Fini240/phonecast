package de.finn.phonecast

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * The phone app: a bottom bar with Home (link + quick actions), Mac (control it, media keys),
 * PC (remote and optional dashboard), Agents and Settings.
 */
class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private val pages = LinkedHashMap<String, View>()
    private val tabViews = HashMap<String, LinearLayout>()
    private var current = "home"
    /** Everything that refreshes once a second. */
    private val updaters = mutableListOf<() -> Unit>()

    private val qualities = intArrayOf(1280, 1920, 2560, 0)
    private val bitrates = intArrayOf(8, 16, 24, 40)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dashWeb = DashWeb(this)
        Strata.init(this)
        learnDashboard()
        pcSub = savedInstanceState?.getString("pcSub") ?: "windows"
        filesTo = savedInstanceState?.getString("filesTo")
        filesName = savedInstanceState?.getString("filesName")
        current = savedInstanceState?.getString("tab") ?: "home"
        buildUi()
        HubService.start(this)
        resumeIfAsked(intent)
        openAgentIfAsked(intent)
        openStrataIfAsked(intent)
        // opened from the "PhoneCast X is available" notification
        if (intent?.getBooleanExtra(UpdatePrompt.EXTRA, false) == true) { intent.removeExtra(UpdatePrompt.EXTRA); UpdatePrompt.maybeShow(this, u, force = true) }
    }

    /** A tapped agent notification: the Agents tab with that chat open. */
    private fun openAgentIfAsked(i: Intent?) {
        if (i?.getBooleanExtra("agentsDemo", false) == true) { i.removeExtra("agentsDemo"); Agents.demo(this) }
        val sid = i?.getStringExtra(Agents.EXTRA_SID) ?: return
        i.removeExtra(Agents.EXTRA_SID)
        show("agents")
        if (sid.isNotEmpty()) agents?.openChat(sid)
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("tab", current)
        out.putString("pcSub", pcSub)
        out.putString("filesTo", filesTo)
        out.putString("filesName", filesName)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(UpdatePrompt.EXTRA, false)) { intent.removeExtra(UpdatePrompt.EXTRA); UpdatePrompt.maybeShow(this, u, force = true) }
        resumeIfAsked(intent)
        openAgentIfAsked(intent)
        openStrataIfAsked(intent)
    }

    /** A tapped "your answer is there" notification: that chat. */
    private fun openStrataIfAsked(i: Intent?) {
        val id = i?.getStringExtra(Strata.EXTRA_CHAT) ?: return
        i.removeExtra(Strata.EXTRA_CHAT)
        show("strata"); strata?.openChat(id)
    }

    /** Opened to share the screen right away (Quick Settings tile, the Mac's "Mirror phone", after unlock). */
    private fun resumeIfAsked(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_RESUME, false) != true) return
        i.removeExtra(EXTRA_RESUME)
        if (CaptureService.instance == null) toggleCast()
    }

    override fun onResume() {
        super.onResume(); LauncherIcon.appVisible = true
        agents?.visible(current == "agents")
        strata?.visible(current == "strata")
        Strata.sync()      // the offline copy follows whenever the app is opened, not only its tab
        // a new version: the pop-up (once per version) as soon as the check has an answer
        // (not on top of the first-open tour)
        val prompt = { if (tour?.running != true && Tour.seen(this)) UpdatePrompt.maybeShow(this, u) }
        Updates.check(this) { prompt() }
        prompt()
        tick()
    }
    override fun onPause() { super.onPause(); LauncherIcon.appVisible = false; ui.removeCallbacksAndMessages(null); agents?.visible(false); strata?.visible(false) }
    override fun onDestroy() { agents?.destroy(); strata?.destroy(); super.onDestroy() }

    /** The Agents tab (AgentsPage.kt); rebuilt with the rest of the UI. */
    private var agents: AgentsPage? = null
    /** The Strata tab (StrataPage.kt), there when the dashboard has Strata. */
    private var strata: StrataPage? = null

    private lateinit var u: Ui
    /** The dashboard's Chat/Builder/Studio pages inside the PC tab; outlives UI rebuilds. */
    private lateinit var dashWeb: DashWeb
    /** Which part of the PC tab shows: "control" (native) or a dashboard view ("chat", "builder", "studio"). */
    private var pcSub = "control"
    private var pcHolder: FrameLayout? = null
    private var pcNative: View? = null
    private var pcWindows: View? = null
    private var pcSeg: Ui.Segmented<String>? = null

    private fun dp(v: Int) = u.dp(v)

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // folding/unfolding or dark mode: rebuild so the columns and colours match
        val nowWide = newConfig.screenWidthDp >= 600
        val nowDark = (newConfig.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        if (nowWide != u.wide || nowDark != u.dark) { updaters.clear(); pages.clear(); tabViews.clear(); pcHolder = null; agents?.destroy(); strata?.destroy(); buildUi() }
    }

    private fun buildUi() {
        u = Ui(this)
        // Material 3: a bottom bar on the phone, a navigation rail on the left when the Fold is open (wide)
        val rail = u.wide
        val root = LinearLayout(this).apply { orientation = if (rail) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL; setBackgroundColor(u.bg) }
        val content = FrameLayout(this)

        castParts()
        pages["home"] = homePage()
        pages["mac"] = computerPage("mac")
        pages["pc"] = pcContainer()
        agents = AgentsPage(this, u)
        pages["agents"] = agents!!.view
        strata = StrataPage(this, u)
        pages["strata"] = strata!!.view
        pages["settings"] = settingsPage()
        pages.values.forEach { content.addView(it, FrameLayout.LayoutParams(-1, -1)) }

        val bar = LinearLayout(this).apply {
            orientation = if (rail) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            setBackgroundColor(if (rail) u.bg else u.barBg)   // M3: the rail sits on the page colour
            if (rail) gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(if (rail) 24 else 10), 0, dp(10))
        }
        for ((id, icon, name) in listOf(
            Triple("home", R.drawable.ic_tab_home, "Home"), Triple("mac", R.drawable.ic_tab_mac, "Mac"),
            Triple("pc", R.drawable.ic_tab_pc, "PC"), Triple("agents", R.drawable.ic_tab_agents, "Agents"),
            Triple("strata", R.drawable.ic_tab_strata, "Strata"),
            Triple("settings", R.drawable.ic_tab_settings, "Settings"),
        )) {
            val tab = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                setOnClickListener { show(id) }
                contentDescription = tr(name)
                // Material 3 navigation: the selected icon sits in a pill
                addView(FrameLayout(this@MainActivity).apply {
                    addView(ImageView(this@MainActivity).apply { setImageResource(icon) },
                        FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
                }, LinearLayout.LayoutParams(dp(60), dp(32)))
                addView(TextView(this@MainActivity).apply { text = if (id == "settings" && !rail) settingsTabLabel() else tr(name); textSize = 12f; maxLines = 1; setAutoSizeTextTypeUniformWithConfiguration(10, 12, 1, TypedValue.COMPLEX_UNIT_SP); gravity = Gravity.CENTER; setPadding(0, dp(4), 0, 0) })
            }
            tabViews[id] = tab
            if (id == "strata") u.gone(tab, !Strata.known)
            if (rail) bar.addView(tab, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
            else bar.addView(tab, LinearLayout.LayoutParams(0, -2, 1f))
        }
        if (rail) {
            root.addView(bar, LinearLayout.LayoutParams(dp(88), -1))
            root.addView(content, LinearLayout.LayoutParams(0, -1, 1f))
        } else {
            root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
            root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        }
        setContentView(root)
        // the first-open walkthrough (Tour.kt); a rebuild (fold/unfold, dark mode) carries a running tour over
        val restartTour = tour?.running == true
        tour?.dismiss()
        tour = Tour(this, u, tabViews, ::show) { UpdatePrompt.maybeShow(this, u) }.also { if (restartTour) it.start() else it.startIfNew() }
        window.statusBarColor = u.bg
        window.navigationBarColor = u.barBg
        if (!u.dark) window.insetsController?.setSystemBarsAppearance(
            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS)
        // the page starts below the status bar; the bar's colour runs down behind the gesture area
        root.setOnApplyWindowInsetsListener { v, ins ->
            val sb = ins.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            // keyboard up (the chat's composer, a text field): the page ends above it and the tab bar steps aside
            val ime = ins.getInsets(android.view.WindowInsets.Type.ime()).bottom
            val kb = ime > sb.bottom
            if (!rail) bar.visibility = if (kb) View.GONE else View.VISIBLE
            if (rail) {   // rail beside the content, both below the status bar and above the gesture area
                v.setPadding(sb.left, sb.top, sb.right, if (kb) ime else sb.bottom)
            } else {
                v.setPadding(sb.left, sb.top, sb.right, if (kb) ime else 0)
                bar.setPadding(0, dp(10), 0, dp(10) + sb.bottom)
            }
            ins
        }
        show(current)
    }

    private var tour: Tour? = null

    private fun show(target: String) {
        val id = if (target in pages && (target != "strata" || Strata.known)) target else "home"
        if (id == "pc" && current != id && pcSub in listOf("windows", "control")) {
            showPc(if (Dashboard.base.isNotEmpty() && HubService.instance?.has("windows") != true) "control" else "windows")
        }
        current = id
        if (target == "home") (pages[id] as? ScrollView)?.scrollTo(0, 0)
        pages.forEach { (k, v) -> v.visibility = if (k == id) View.VISIBLE else View.GONE }
        agents?.visible(id == "agents")
        strata?.visible(id == "strata")
        tabViews.forEach { (k, t) ->
            val on = k == id
            t.isSelected = on
            val pill = t.getChildAt(0) as FrameLayout
            pill.background = if (on) GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(u.tonalBg) } else null
            (pill.getChildAt(0) as ImageView).setColorFilter(if (on) u.onTonal else u.text2)
            (t.getChildAt(1) as TextView).apply {
                setTextColor(if (on) u.text else u.text2)
                typeface = if (on) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.DEFAULT
            }
        }
        tick()
    }

    // ---- Home ----

    private fun homePage(): View {
        val transfer = u.label("", 13f, secondary = true)
        val devices = u.Rows()
        // one card per linked computer (a Mac and a PC can both be linked), or one "nothing connected" card
        val computersBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val noneStatus = u.Status()
        val pair = u.primary("Pair a computer") { scanComputer() }
        val later = u.tonal("Send files later") {
            val pairs = Auth.pairs(this).values.toList()
            AlertDialog.Builder(this).setTitle(tr("Send when this computer reconnects"))
                .setItems(pairs.map { it.name }.toTypedArray()) { _, i ->
                    pickFiles("queue", pairs[i].id)
                }.show()
        }
        val noneCard = u.card(noneStatus.view, later, pair,
            u.quiet("Connection settings") { show("settings"); (pages["settings"] as? ScrollView)?.scrollTo(0, 0) })
        val gettingStarted = u.card(u.title("Before you connect"),
            u.label("Install Pockdoor on your computer. The QR code is in Settings on the computer.", 15f, secondary = true),
            u.tonal("Get the desktop app") {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/Fini240/phonecast#get-started")))
            })
        val homeAccount = Account.Card(this, u)
        updaters += { homeAccount.refresh(); u.gone(homeAccount.view, Auth.pairs(this).isNotEmpty() || (HubService.instance?.computers?.isNotEmpty() ?: false)) }
        var computersSig: String? = null
        val cardStatus = HashMap<Pair<String, String>, Ui.Status>()
        val network = u.card(u.title("Network status"), devices.view)
        val agentSummary = u.label("", 15f, secondary = true)
        val agentCard = u.card(u.title("Agents"), agentSummary,
            u.grid(2, "Open chats" to { show("agents") },
                "New chat" to { show("agents"); agents?.newChat() }))
        val chargeView = u.label("", 13f, secondary = true).apply { visibility = View.GONE }
        val sharingCard = u.card(castStatus.view, chargeView, castBtn)
        updaters += { updateCharge(chargeView) }
        val pcLink = u.tonal("Open PC dashboard") { show("pc"); if (pcSub != "control") showPc("control") }

        updaters += {
            val hub = HubService.instance
            val comps = hub?.computers ?: emptyList()
            val paired = comps.isNotEmpty() || Auth.pairs(this).isNotEmpty()
            val csig = comps.joinToString("|") { it.second + ":" + it.first }
            if (csig != computersSig) {
                computersSig = csig
                computersBox.removeAllViews(); cardStatus.clear()
                if (comps.isEmpty()) computersBox.addView(noneCard)
                for ((name, os) in comps) {
                    val st = u.Status()
                    cardStatus[name to os] = st
                    val actions = mutableListOf(
                        Triple(R.drawable.ic_action_files, "Send files") { pickFiles(os, name) },
                        Triple(R.drawable.ic_action_clipboard, "Send clipboard") { sendClipboard(os, name) },
                    )
                    if (os != "quest" && hub?.nameOf(os) == name) {
                        actions += Triple(R.drawable.ic_action_remote, if (os == "windows") "View PC" else "View Mac") { openControl(os) }
                        actions += Triple(R.drawable.ic_action_trackpad, "Trackpad") { openControl(os, trackpad = true) }
                    }
                    computersBox.addView(u.card(st.view, u.actions(*actions.toTypedArray())))
                }
                (transfer.parent as? ViewGroup)?.removeView(transfer)
                computersBox.addView(transfer)
            }
            when {
                hub == null -> noneStatus.set(u.grey, "Starting…", "")
                !paired -> noneStatus.set(u.grey, "Connect a computer", "Open Pockdoor on your Mac or PC and scan its QR code.")
                comps.isEmpty() -> noneStatus.set(u.grey, "No computer connected", "Open Pockdoor on a paired computer to reconnect.")
            }
            pair.text = tr(if (paired) "Pair another computer" else "Scan a computer's QR code")
            u.gone(later, Auth.pairs(this).isEmpty())
            u.gone(pair, hub == null)
            u.gone(gettingStarted, hub == null || paired)
            u.gone(sharingCard, !paired && CaptureService.instance == null)
            u.gone(pcLink, Dashboard.base.isBlank())
            u.gone(agentCard, !Agents.connected)
            if (Agents.connected) {
                val chats = Agents.sessions.filterNot { it.optBoolean("sub") }
                agentSummary.text = tr("Running: {0} · Needs input: {1}", chats.count(Agents::isActive), chats.count(Agents::needsYou))
            }
            for ((device, st) in cardStatus) {
                val (name, os) = device
                val s = hub?.statusOf(os, name)
                st.set(u.green, name, listOfNotNull(
                    s?.optInt("rtt", -1)?.takeIf { it >= 0 }?.let { tr("Connected · {0} ms", it) } ?: tr("Connected"),
                    s?.optInt("battery", -1)?.takeIf { it >= 0 }?.let { "$it %" + if (s.optBoolean("charging")) " ⚡" else "" },
                ).joinToString(" · "))
            }

            transfer.text = hub?.transfer ?: ""
            u.gone(transfer, hub?.transfer == null)
            val others = deviceRows()
            u.gone(network, others.isEmpty())
            devices.set(others)
        }
        val updateText = u.label("", 14f, secondary = true)
        lateinit var updateBtn: Button
        val updateCard = u.card(u.title("Update available"), updateText,
            u.primary("Install update") {
                if (Updates.apkUrl != null) Updates.install(this)
                else Updates.url?.let { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it))) }
            }.also { updateBtn = it },
            u.quiet("What's new") { Updates.url?.let { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it))) } })
        updaters += {
            val v = Updates.latest
            u.gone(updateCard, v == null)
            if (v != null) {
                updateText.text = Updates.installing ?: tr("Pockdoor {0} is out (you have {1}). It installs over this app; your pairing stays.", v, Updates.current(this))
                updateBtn.isEnabled = Updates.installing == null
                updateBtn.alpha = if (Updates.installing == null) 1f else 0.5f
            }
        }
        // Keep both screen directions on the left and secondary actions on the right.
        return u.page2("Pockdoor",
            left = listOf(computersBox, sharingCard),
            right = listOf(gettingStarted, homeAccount.view, agentCard, pcLink, network, updateCard))
    }

    private fun scanComputer() {
        Pairing.scan(this) { ok, msg -> toast(msg); if (ok) tick() }
    }

    private fun deviceRows(): List<Ui.Row> {
        val hub = HubService.instance ?: return emptyList()
        val out = ArrayList<Ui.Row>()
        val names = hub.computers.map { it.first }.toSet()
        val devs = (hub.macStatus ?: hub.statusOf("windows"))?.optJSONArray("devices")
        if (devs != null) for (i in 0 until devs.length()) {
            val d = devs.getJSONObject(i)
            val name = d.optString("name")
            if (name in names) continue
            val ms = d.optInt("ms", -1)
            out += Ui.Row(name, if (ms >= 0) "$ms ms" else "offline", if (ms >= 0) u.green else u.grey)
        }
        return out
    }

    // ---- Mac / Windows PC: the same controls, each on its own tab ----

    private fun macAction(os: String, a: String) {
        val hub = HubService.instance
        if (hub?.has(os) != true) { toast(if (os == "windows") "The PC isn't connected" else "The Mac isn't connected"); return }
        hub.sendTo(os, HubProto.MAC_ACTION, a.toByteArray())
    }

    /** The Mac tab ("mac") or the PC tab's Windows page ("windows"). */
    private fun computerPage(os: String): View {
        val pc = os == "windows"
        val status = u.Status()
        val stats = u.Rows()
        val shortcutsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var shownShortcuts: String? = null
        // a PC shows Shortcuts when its PhoneCast offers them (Linux: scripts in ~/.config/phonecast/shortcuts)
        val shortcutsCard = u.card(u.title(if (pc) "Shortcuts" else "Mac Shortcuts"), shortcutsBox)
        if (pc) shortcutsCard.visibility = View.GONE
        // stay awake (Mac LidAwake.swift / Windows KeepAwake.cs): status line + buttons, hint until it's set up on the Mac
        val lidStatus = u.Status()
        val lidHint = u.hint("")
        val lidButtons = u.grid(3,
            "1 h" to { macAction(os, "lidawake:60") }, "2 h" to { macAction(os, "lidawake:120") }, "8 h" to { macAction(os, "lidawake:480") },
            "Until off" to { macAction(os, "lidawake:0") }, "Off" to { macAction(os, "lidawake:off") })
        updaters += {
            val hub = HubService.instance
            val st = hub?.statusOf(os)
            val connected = hub?.has(os) == true
            val la = st?.optJSONObject("lidAwake")
            when {
                !connected || la == null -> lidStatus.set(u.grey, if (pc) "PC not connected" else "Mac not connected", "")
                la.optBoolean("on") -> lidStatus.set(u.orange, if (pc) "The PC stays awake" else "Stays awake with the lid closed",
                    la.optLong("until", 0).takeIf { it > 0 }?.let {
                        tr("Until {0}", android.text.format.DateFormat.getTimeFormat(this).format(java.util.Date(it * 1000)))
                    } ?: tr("Until you turn it off"))
                else -> lidStatus.set(u.grey, if (pc) "Sleeps as usual" else "Sleeps when the lid closes", "")
            }
            val note = la?.optString("note", "").orEmpty()
            lidHint.text = when {
                la != null && !la.optBoolean("ready") -> tr("The first time, macOS asks for the password on the Mac. Tap a time while you're at the Mac.")
                note.isNotEmpty() -> note
                pc -> tr("No sleep, also not with a laptop's lid closed. Turns itself off on battery below {0} % and when Pockdoor quits.", la?.optInt("min", 20) ?: 20)
                else -> tr("Turns itself off on battery below {0} %, when the Mac gets too hot, and when Pockdoor quits.", la?.optInt("min", 20) ?: 20)
            }
            lidButtons.alpha = if (connected) 1f else 0.5f

            val offered = st?.optJSONArray("shortcuts")
            u.gone(shortcutsCard, !connected || (offered?.length() ?: 0) == 0)
            if (offered != null) {
                val names = (0 until offered.length()).map { offered.optString(it) }
                if (names.joinToString("\n") != shownShortcuts) {      // rebuild only when the list changed
                    shownShortcuts = names.joinToString("\n")
                    shortcutsBox.removeAllViews()
                    if (names.isNotEmpty()) {
                        shortcutsBox.addView(u.grid(2, *names.map { n -> n to { macAction(os, "shortcut:$n") } }.toTypedArray()))
                        shortcutsBox.addView(u.hint(if (pc) "Tap one to run it on the PC." else "Tap one to run it on the Mac."))
                    }
                }
            }
            if (connected) status.set(u.green, hub!!.nameOf(os) ?: if (pc) "PC" else "Mac",
                st?.optInt("rtt", -1)?.takeIf { it >= 0 }?.let { tr("Connected · {0} ms", it) } ?: "Connected")
            else if (pc) status.set(u.grey, "PC not connected", "Open Pockdoor on Windows or Linux to reconnect. For a new PC, scan its QR code.")
            else status.set(u.grey, "Mac not connected", "Open Pockdoor on the Mac.")
            stats.set(if (st == null || !connected) emptyList() else buildList {
                st.optInt("battery", -1).takeIf { it >= 0 }?.let { add(Ui.Row("Battery", if (st.optBoolean("charging")) tr("{0} % · on power", it) else "$it %")) }
                if (st.has("cpu")) add(Ui.Row("CPU", "${st.optInt("cpu")} %"))
                if (st.has("mem")) add(Ui.Row("Memory", "${st.optInt("mem")} %"))
                if (!pc) add(Ui.Row("Heat", st.optString("thermal", "—")))
            })
        }
        val commands = listOf<View>(
            u.card(u.title("Sound & media"), u.grid(3,
                "Vol −" to { macAction(os, "voldown") }, "Mute" to { macAction(os, "mute") }, "Vol +" to { macAction(os, "volup") },
                "⏮" to { macAction(os, "prev") }, "⏯" to { macAction(os, "play") }, "⏭" to { macAction(os, "next") },
            )),
            u.card(u.title(if (pc) "On the PC" else "On the Mac"), u.grid(2,
                "Screenshot" to { macAction(os, "screenshot") }, "Get browser tab" to { macAction(os, "tab") },
                "Lock" to { macAction(os, "lock") }, "Screen off" to { macAction(os, "displaysleep") },
            )),
        )
        val pairing = u.tonal("Pair a computer") { scanComputer() }
        val dashboard = u.tonal("Open PC dashboard") { showPc("control") }
        val controls = u.card(status.view, dashboard, pairing)
        val remote = u.card(u.title(if (pc) "Control the PC" else "Control the Mac"),
                    u.primary(if (pc) "Open the PC's screen" else "Open the Mac's screen") { openControl(os) },
                    u.tonal("Trackpad & keyboard only") { openControl(os, trackpad = true) },
                    u.details("How it works",
                        u.hint("Tap = click, drag = drag, long press or two-finger tap = right click, two fingers = scroll."),
                        u.hint("Trackpad mode shows no picture: it saves battery and works on a slow connection.")),
                )
        val awake = u.card(u.title(if (pc) "Stay awake" else "Keep Mac awake"), lidStatus.view, lidButtons, lidHint)
        val health = u.card(u.title("System status"), stats.view)
        updaters += {
            val connected = HubService.instance?.has(os) == true
            u.gone(pairing, connected)
            u.gone(dashboard, !pc || connected || Dashboard.base.isEmpty())
            u.gone(remote, !connected)
            u.gone(health, !connected || HubService.instance?.statusOf(os) == null)
            u.gone(awake, !connected || HubService.instance?.statusOf(os)?.optJSONObject("lidAwake") == null)
            commands.forEach { u.gone(it, !connected) }
        }
        return u.page2(if (pc) "PC" else "Mac", listOf(controls, remote) + commands,
            listOf(awake, shortcutsCard, health))
    }

    private fun openControl(os: String, trackpad: Boolean = false) {
        if (HubService.instance?.has(os) != true) { toast(if (os == "windows") "The PC isn't connected" else "The Mac isn't connected"); return }
        startActivity(Intent(this, MacViewActivity::class.java)
            .putExtra(MacViewActivity.EXTRA_TRACKPAD, trackpad).putExtra(MacViewActivity.EXTRA_OS, os))
    }

    // ---- PC ----

    /** The PC tab: the Windows PC (PhoneCast for Windows) and, with a Hermes dashboard, its controls, Chat, Builder
     *  and Studio, switched at the top. */
    private fun pcContainer(): View {
        pcNative = pcPage()
        pcWindows = computerPage("windows")
        val tools = listOf("Chat" to "chat", "Builder" to "builder", "Studio" to "studio")
        val seg = u.Segmented("", listOf("Remote" to "windows", "Dashboard" to "control", "Tools" to "tools"),
            { if (tools.any { it.second == pcSub }) "tools" else pcSub }, { target ->
                if (target != "tools") showPc(target)
                else AlertDialog.Builder(this).setTitle(tr("Dashboard tools"))
                    .setItems(tools.map { tr(it.first) }.toTypedArray()) { _, i -> showPc(tools[i].second) }.show()
            })
        pcSeg = seg
        val holder = FrameLayout(this)
        pcHolder = holder
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(u.bg)
            addView(seg.view.apply { setPadding(dp(16), dp(4), dp(16), dp(4)) }, LinearLayout.LayoutParams(-1, -2))
            addView(holder, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        showPc(pcSub)
        return col
    }

    private fun showPc(sub: String) {
        val holder = pcHolder ?: return
        pcSub = if (sub in listOf("control", "chat", "builder", "studio") && Dashboard.base.isNotEmpty()) sub else "windows"
        // without a dashboard there is nothing to switch between
        pcSeg?.view?.visibility = if (Dashboard.base.isNotEmpty()) View.VISIBLE else View.GONE
        holder.removeAllViews()
        val v = when (pcSub) { "windows" -> pcWindows!!; "control" -> pcNative!!; else -> dashWeb.view(pcSub, Dashboard.base, u) }
        (v.parent as? android.view.ViewGroup)?.removeView(v)
        holder.addView(v, FrameLayout.LayoutParams(-1, -1))
        pcSeg?.refresh()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (tour?.running == true) { tour?.onBack(); return }
        // inside a dashboard view: back in the page first, then back to the controls
        if (current == "pc" && pcSub !in listOf("control", "windows")) { if (!dashWeb.back(pcSub)) showPc("control"); return }
        if (current == "agents" && agents?.back() == true) return
        if (current == "strata" && strata?.back() == true) return
        if (current != "home") { show("home"); return }
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    private fun pcPage(): View {
        val status = u.Status()
        val stats = u.Rows()
        val ai = u.Rows()
        val tokens = u.Rows()
        val tokensCard = u.card(u.title("Hermes tokens"), tokens.view)
        val engines = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var enginesSig = ""
        val msg = u.label("", 13f, secondary = true)
        fun onlineOnly(view: View): View {
            updaters += { u.gone(view, !Dashboard.online || Dashboard.error != null) }
            return view
        }
        fun act(path: String, body: org.json.JSONObject, ask: String? = null) {
            val go = {
                msg.text = "…"
                Dashboard.action(path, body) { m -> ui.post { msg.text = m; tick() } }
            }
            if (ask == null) go() else AlertDialog.Builder(this).setTitle(tr(ask))
                .setMessage(tr("Anything unsaved on the PC may be lost."))
                .setPositiveButton(tr("Do it")) { _, _ -> go() }.setNegativeButton(tr("Cancel"), null).show()
        }
        fun j(vararg kv: Pair<String, Any>) = org.json.JSONObject().apply { kv.forEach { (k, v) -> put(k, v) } }
        fun gb(v: Double) = if (v > 0) "%.1f GB".format(v / 1e9) else "—"
        fun pct(v: Double) = v.takeIf { it >= 0 }?.let { "%.0f %%".format(it) } ?: "—"
        updaters += {
            if (current == "pc" && Dashboard.base.isNotBlank()) Dashboard.poll()
            val pc = Dashboard.pc
            val st = Dashboard.stats.takeIf { Dashboard.error == null }
            val sub = Dashboard.error ?: st?.optJSONObject("boot")?.optString("message")?.takeIf { it != "null" } ?: ""
            when {
                st == null -> status.set(u.grey, "PC", sub.ifEmpty { "Waiting for the dashboard…" })
                Dashboard.online -> status.set(u.green, "PC · ${Dashboard.os.replaceFirstChar { it.uppercase() }}", sub)
                else -> status.set(u.grey, "The PC is asleep or off", sub)
            }
            stats.set(if (pc == null || !Dashboard.online) emptyList() else buildList {
                add(Ui.Row("GPU", pct(pc.optDouble("busy", -1.0))))
                add(Ui.Row("Video memory", gb(pc.optDouble("vram_used", 0.0)) + " / " + gb(pc.optDouble("vram_total", 0.0))))
                pc.optDouble("temp", Double.NaN).takeIf { !it.isNaN() }?.let { add(Ui.Row("GPU temp", "%.0f °C".format(it))) }
                pc.optDouble("power", Double.NaN).takeIf { !it.isNaN() }?.let { add(Ui.Row("GPU power", "%.0f W".format(it))) }
                add(Ui.Row("CPU", pct(pc.optDouble("cpu_pct", -1.0))))
                pc.optDouble("cpu_temp", Double.NaN).takeIf { !it.isNaN() }?.let { add(Ui.Row("CPU temp", "%.0f °C".format(it))) }
                add(Ui.Row("RAM", gb(pc.optDouble("mem_used", 0.0)) + " / " + gb(pc.optDouble("mem_total", 0.0))))
                pc.optLong("uptime", -1).takeIf { it >= 0 }?.let { add(Ui.Row("Up for", if (it > 3600) "${it / 3600} h ${it % 3600 / 60} min" else "${it / 60} min")) }
            })
            // "engine" is {active, model, state} while the PC runs Linux, null on Windows
            val eng = st?.optJSONObject("engine")
            val strata = st?.optJSONArray("strata_models")
            val strataList = (0 until (strata?.length() ?: 0)).map { strata!!.getJSONObject(it) }
            ai.set(st?.let { s ->
                val active = eng?.optString("active")?.takeIf { it.isNotEmpty() && it != "null" }
                val label = strataList.firstOrNull { it.optString("id") == eng?.optString("model") }?.optString("label")
                buildList {
                    add(Ui.Row("Engine", when {
                        active == null -> if (Dashboard.os == "windows") tr("Windows (no switch)") else tr("Off")
                        active == "strata" -> listOfNotNull("Strata", label, eng.optString("state").takeIf { it.isNotEmpty() && it != "null" && it != "ready" }).joinToString(" · ")
                        active == "h3" -> tr("Making a video")
                        else -> active.replaceFirstChar { it.uppercase() }
                    }))
                    s.optJSONObject("boot")?.let { b ->
                        val ph = b.optString("phase")
                        val to = b.optString("target").takeIf { it.isNotEmpty() && it != "null" }
                        if (to != null && ph !in listOf("", "null", "idle", "done")) add(Ui.Row("Switching OS", "${to.replaceFirstChar { it.uppercase() }} · $ph"))
                    }
                }
            } ?: emptyList())
            // engine buttons: Off plus each installed Strata model (rebuilt only when that list changes)
            val sig = strataList.joinToString { it.optString("id") } + "|" + (eng?.optString("active") ?: "") + (eng?.optString("model") ?: "")
            if (sig != enginesSig) {
                enginesSig = sig
                engines.removeAllViews()
                val items = mutableListOf<Pair<String, () -> Unit>>(tr("Off") to { act("engine", j("engine" to "off")) })
                if (strataList.isEmpty()) items += "Strata" to { act("engine", j("engine" to "strata")) }
                strataList.forEach { m -> items += m.optString("label", "Strata") to { act("engine", j("engine" to "strata", "model" to m.optString("id"))) } }
                engines.addView(u.grid(2, *items.toTypedArray()))
            }
            val t = st?.optJSONObject("tokens")
            u.gone(tokensCard, t == null)   // no empty card while the dashboard is unreachable
            tokens.set(if (t == null) emptyList() else buildList {
                fun m(v: Double) = if (v >= 1e6) "%.1f M".format(v / 1e6) else "%.0f k".format(v / 1e3)
                add(Ui.Row("In", m(t.optDouble("in", 0.0)) + tr(" · {0} cached", m(t.optDouble("cache_read", 0.0)))))
                add(Ui.Row("Out", m(t.optDouble("out", 0.0))))
                add(Ui.Row("Calls", tr("{0} in {1} sessions", t.optInt("calls"), t.optInt("sessions"))))
                t.optJSONObject("current")?.let { c -> add(Ui.Row("Last session", "${c.optString("model")} · ${c.optInt("calls")} " + tr("calls"))) }
            })
        }
        return u.page("Dashboard",
            u.card(status.view,
                u.primary("Wake PC") { if ((Dashboard.stats == null || Dashboard.error != null) && Prefs.pcMac(this).isNotEmpty()) wakePc() else act("wake", j()) }
                    .also { wake -> updaters += { u.gone(wake, Dashboard.online && Dashboard.error == null) } },
                onlineOnly(u.details("System status", stats.view)),
                onlineOnly(u.details("Sleep, shut down or restart", u.grid(2,
                    "Sleep" to { act("power", j("action" to "suspend"), "Put the PC to sleep?") },
                    "Shut down" to { act("power", j("action" to "poweroff"), "Shut the PC down?") },
                    "Start Linux" to { act("boot", j("os" to "linux"), "Restart into Linux?") },
                    "Start Windows" to { act("boot", j("os" to "windows"), "Restart into Windows?") },
                ))), msg),
            onlineOnly(u.card(u.title("Monitors & lights"), u.grid(2,
                "Monitors on" to { act("display", j("action" to "on")) },
                "Monitors off" to { act("display", j("action" to "off")) },
            ), u.swatches(
                0xFFEF4444.toInt() to { act("rgb", j("color" to "red")) },
                0xFFA855F7.toInt() to { act("rgb", j("color" to "purple")) },
                0xFF3B82F6.toInt() to { act("rgb", j("color" to "blue")) },
                0xFF22C55E.toInt() to { act("rgb", j("color" to "green")) },
                off = { act("rgb", j("color" to "off")) },
            ), u.tonal("Lights follow the PC's load") { act("rgbauto", j("on" to true)) })),
            onlineOnly(u.card(u.title("AI"), ai.view, engines.also { box -> updaters += { u.gone(box, Dashboard.os != "linux") } }, u.hint("Switching engines works while the PC runs Linux. Strata takes about 80 s to load."))),
            tokensCard,
            u.card(u.title("Use the PC"),
                u.label("Moonlight streams the PC (Sunshine) to this phone with touch, mouse and gamepad.", 14f, secondary = true),
                u.tonal("Open Moonlight") { openMoonlight() },
                u.tonal("Full dashboard") { if (Dashboard.base.isNotEmpty()) startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Dashboard.base))) },
                u.hint("The controls only work over Tailscale (the dashboard refuses everything else).")),
        )
    }

    private fun openMoonlight() {
        val i = packageManager.getLaunchIntentForPackage("com.limelight")
        if (i != null) startActivity(i)
        else startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.limelight")))
    }

    /** Wake-on-LAN magic packet (6×FF + 16× the MAC) to the local network, and to the Tailscale peer on port 9. */
    private fun wakePc() {
        val mac = Prefs.pcMac(this)
        if (mac.isEmpty()) { askPcMac(); return }
        val bytes = mac.split(':', '-').mapNotNull { it.toIntOrNull(16)?.toByte() }
        if (bytes.size != 6) { toast("That address doesn't look like AA:BB:CC:DD:EE:FF"); return }
        val packet = ByteArray(6) { 0xff.toByte() } + (0 until 16).flatMap { bytes }.toByteArray()
        Thread {
            var sent = 0
            try {
                DatagramSocket().use { s ->
                    s.broadcast = true
                    val targets = mutableListOf(InetAddress.getByName("255.255.255.255"))
                    NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                        .flatMap { it.interfaceAddresses }.mapNotNull { it.broadcast }.forEach { targets += it }
                    for (t in targets) for (port in intArrayOf(9, 7)) { s.send(DatagramPacket(packet, packet.size, t, port)); sent++ }
                }
            } catch (_: Exception) {}
            ui.post { toast(if (sent > 0) "Wake signal sent. The PC needs about 20 s to boot." else "Couldn't send (no Wi-Fi?)") }
        }.start()
    }

    private fun askDashboard() {
        val f = EditText(this).apply { setText(Prefs.dashboard(this@MainActivity)); hint = "http://100.x.y.z:8765"; inputType = InputType.TYPE_TEXT_VARIATION_URI }
        AlertDialog.Builder(this).setTitle(tr("Dashboard address"))
            .setMessage(tr("Empty = use the one set on the Mac."))
            .setView(f).setPositiveButton(tr("Save")) { _, _ -> Prefs.setDashboard(this, f.text.toString().trim()); tick() }
            .setNegativeButton(tr("Cancel"), null).show()
    }

    private fun askPcMac() {
        val f = EditText(this).apply {
            setText(Prefs.pcMac(this@MainActivity)); hint = "AA:BB:CC:DD:EE:FF"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        AlertDialog.Builder(this).setTitle(tr("PC's network card address (MAC)"))
            .setMessage(tr("For Wake-on-LAN. On Linux: ip link · on Windows: getmac"))
            .setView(f).setPositiveButton(tr("Save")) { _, _ -> Prefs.setPcMac(this, f.text.toString().trim().uppercase()); tick() }
            .setNegativeButton(tr("Cancel"), null).show()
    }

    // ---- Cast (this phone's screen) ----

    /** Sharing this screen: the live status + button go on Home, the options (mouse & keyboard, quality,
     *  screen shape, dimming) into Settings. Built once, placed by homePage()/settingsPage(). */
    private lateinit var castStatus: Ui.Status
    private lateinit var castBtn: Button
    private lateinit var castCards: Map<String, View>

    private fun castParts() {
        val status = u.Status(16f)
        val startBtn = u.primary("") { AutoAllow.requested(); toggleCast() }
        castStatus = status; castBtn = startBtn
        val res = u.Segmented("Resolution (long side)", listOf("1280" to 1280, "1920" to 1920, "2560" to 2560, "Native" to 0),
            { Prefs.maxSize(this) }, { v -> Prefs.setMaxSize(this, v); CaptureService.instance?.restartVideo() }) { tr("{0} px, set by the computer", it) }
        val rate = u.Segmented("Bitrate (Mbit/s)", listOf("8" to 8, "16" to 16, "24" to 24, "40" to 40),
            { Prefs.bitrateMbps(this) }, { v -> Prefs.setBitrateMbps(this, v); CaptureService.instance?.restartVideo() }) { tr("{0}, set by the computer", it) }
        val audio = u.SwitchRow("Game audio", { Prefs.audio(this) }) { on ->
            Prefs.setAudio(this, on); tick()
            if (CaptureService.instance != null) toast("Takes effect next time you start sharing")
        }
        val shapeView = u.label("", 14f, secondary = true)
        val shapeNormalBtn = u.primary("Back to normal shape") { setShape(0, 0) }
        val shapeMacBtn = u.tonal("") { Prefs.lastShape(this)?.let { (w, h) -> setShape(w, h) } }
        val grantHelp = u.details("How to allow it",
            u.label("Once, from a computer with USB debugging on:", 13f, secondary = true),
            u.mono("adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"))

        updaters += {
            val svc = CaptureService.instance
            when {
                svc == null -> status.set(u.grey, "This phone", "Show your phone screen on a computer.")
                svc.clientAddress != null && UsbBridge.active && svc.clientAddress == "127.0.0.1" -> status.set(u.green, "Shown on the Mac", "over the USB cable")
                svc.clientAddress == "127.0.0.1" && Relay.tunnels > 0 -> status.set(u.green, "Shown on a computer", "over the internet relay")
                svc.clientAddress != null -> status.set(u.green, "Shown on a computer", svc.clientAddress ?: "")
                else -> status.set(u.orange, "Sharing", "Waiting for the Mac or PC to connect…")
            }
            startBtn.text = tr(if (svc == null) "Share phone screen" else "Stop sharing")
            res.refresh(); rate.refresh(); audio.refresh()
            val allowed = DisplaySize.hasPermission(this)
            val changed = DisplaySize.changedSize(this)
            val last = Prefs.lastShape(this)
            shapeView.text = when {
                !allowed -> tr("The Mac can fit the phone's screen shape to its display. That needs a one-time permission.")
                changed != null -> tr("Changed to fit the Mac ({0}×{1}). Set it back before using the phone on its own.", changed.first, changed.second)
                else -> tr("Normal.")
            }
            u.gone(grantHelp, allowed)
            u.gone(shapeNormalBtn, !(allowed && changed != null))
            u.gone(shapeMacBtn, !(allowed && changed == null && last != null))
            if (last != null) shapeMacBtn.text = tr("Fit the Mac again ({0}:{1})", last.first, last.second)
        }
        val dim = u.SwitchRow("Dim the phone while a computer shows it", { Dimmer.enabled(this) }) { on ->
            Dimmer.setEnabled(this, on)
            if (on && !Dimmer.canWrite(this)) openWriteSettings()
            CaptureService.instance?.let { Dimmer.update(this, it.clientAddress != null) }
            tick()
        }
        val dimBtn = u.tonal("Allow changing brightness") { openWriteSettings() }
        updaters += {
            dim.refresh(if (Dimmer.enabled(this) && !Dimmer.canWrite(this)) "Needs \"Modify system settings\" for Pockdoor" else "Off by default")
            u.gone(dimBtn, !Dimmer.enabled(this) || Dimmer.canWrite(this))
        }
        castCards = mapOf(
            "quality" to u.card(u.title("Mirror quality"), res.view, rate.view, audio.view,
                u.hint("A connected Mac or PC sets resolution and bitrate from its own Quality menu.")),
            "shape" to u.card(u.details("Screen shape", shapeView, grantHelp, shapeNormalBtn, shapeMacBtn)),
            "dim" to u.card(u.title("Dim while shown"), dim.view, dimBtn,
                u.details("How it works", u.hint("Turns the phone's brightness all the way down while a computer shows it (saves battery and heat, and nobody next to you sees the screen). The computer's picture stays bright. With the adb grant from Screen shape it uses Extra dim too. Brightness comes back when sharing stops."))),
        )
    }

    // ---- Settings ----

    private fun settingsPage(): View {
        val updMsg = u.label("", 14f, secondary = true)
        val pinView = u.label("", 34f, bold = true).apply { letterSpacing = 0.18f; setTextIsSelectable(true); setPadding(0, dp(4), 0, dp(2)) }
        val addrRows = u.Rows()
        val keyView = u.mono()
        val clip = u.SwitchRow("Sync clipboard", { Prefs.autoClip(this) }) { on -> Prefs.setAutoClip(this, on); tick() }
        val relay = u.SwitchRow("Reachable away from home", { Prefs.relay(this) }) { on -> Prefs.setRelay(this, on); Relay.restart(this); tick() }
        val shots = u.SwitchRow("Send new screenshots", { Prefs.autoShots(this) }) { on -> Prefs.setAutoShots(this, on); tick() }
        val autoScreen = u.SwitchRow("Show the screen without asking", { Prefs.autoScreen(this) }) { on -> Prefs.setAutoScreen(this, on); tick() }
        val autoCamera = u.SwitchRow("Use the camera without asking", { Prefs.autoCamera(this) }) { on ->
            Prefs.setAutoCamera(this, on)
            if (on && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
            tick()
        }
        updaters += {
            val a11y = InputService.instance == null
            autoScreen.refresh(if (Prefs.autoScreen(this) && a11y) "Needs Mouse & keyboard (Permissions above)" else "“Mirror phone” on the computer starts right away")
            autoCamera.refresh(when {
                Prefs.autoCamera(this) && a11y -> "Needs Mouse & keyboard (Permissions above)"
                Prefs.autoCamera(this) && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED -> "Needs the camera permission"
                else -> "“Phone camera” on the Mac starts right away"
            })
        }
        val dashView = u.label("", 14f, secondary = true)
        // install straight from here: same download + Android installer as the Home card
        val updInstall = u.primary("Install update") {
            if (Updates.apkUrl != null) Updates.install(this)
            else Updates.url?.let { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(it))) }
            tick()
        }.apply { visibility = View.GONE }
        updaters += {
            val v = Updates.latest
            u.gone(updInstall, v == null)
            if (v != null) {
                updMsg.text = Updates.installing ?: tr("Pockdoor {0} is out (you have {1}). It installs over this app; your pairing stays.", v, Updates.current(this))
                updInstall.isEnabled = Updates.installing == null
                updInstall.alpha = if (Updates.installing == null) 1f else 0.5f
            }
        }
        updaters += {
            pinView.text = Prefs.pin(this)
            addrRows.set(addressRows(), "No network. Connect to Wi-Fi.")
            relay.refresh(when {
                !Prefs.relay(this) -> "Only on the same Wi-Fi, by cable or over Tailscale"
                System.currentTimeMillis() < Relay.refusedUntil -> "The relay refused this phone (on the Mac: relay/allow.sh)"
                Relay.online -> "Online: paired computers reach this phone from any network, no Tailscale needed"
                else -> "Connecting to the Pockdoor relay…"
            })
            shots.refresh("Save a copy on connected computers")
            clip.refresh(if (Prefs.autoClip(this) && InputService.instance == null) "Needs Mouse & keyboard (Permissions above)" else "Copy here, paste on connected computers")
        }
        // every permission in one list, each with its own "Allow" (was spread over Cast and two Settings cards)
        fun perm(k: String) = HubService.instance?.let { try { it.features.perms().optBoolean(k) } catch (_: Exception) { null } } ?: false
        val openFiles = {
            try { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
            catch (_: Exception) { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        }
        val perms = listOf(
            u.PermRow("Mouse & keyboard", "The computer can tap and type on the phone", { InputService.instance != null }) { openAccessibility() },
            u.PermRow("Notifications", "Phone notifications show on the computer", { NotifListener.instance != null }) { openNotificationAccess() },
            u.PermRow("Messages, calls, contacts & photos", "Access them from your computer",
                { listOf("sms", "calls", "callControl", "contacts", "photos").all { perm(it) } }) { requestFeatures() },
            u.PermRow("Phone files", "Browse phone storage on your computer", { perm("files") }) { openFiles() },
            u.PermRow("Location", "Show the phone on the Mac's map", { perm("location") }) { requestLocation() },
            u.PermRow("Brightness", "Only for “Dim while shown”", { Dimmer.canWrite(this) }) { openWriteSettings() },
        )
        updaters += { perms.forEach { it.refresh() } }
        val permCard = u.card(u.details("Permissions", *perms.map { it.view }.toTypedArray(),
            u.details("Help",
                u.hint("Sideloaded apps may first need App info → ⋮ → Allow restricted settings."),
                u.hint("Mouse & keyboard uses an Accessibility service to tap for you. Games may treat tap injection like a cheat tool. Test on a throwaway account first."))))
        keyView.text = Auth.fingerprint()
        updaters += {
            dashView.text = if (Dashboard.base.isEmpty()) tr("Not set. With a Hermes-style dashboard, the PC tab shows your PC and its controls.")
                else Dashboard.base + if (Prefs.dashboard(this).isEmpty()) tr("  (from the Mac)") else ""
        }
        val pairsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var shownPairs: String? = null
        updaters += {
            val pairs = Auth.pairs(this).values.sortedBy { it.name.lowercase() }
            val sig = pairs.joinToString { it.id }
            if (sig != shownPairs) {       // rebuild the rows only when the list changed
                shownPairs = sig
                pairsBox.removeAllViews()
                if (pairs.isEmpty()) pairsBox.addView(u.hint("No computer paired yet."))
                for (pr in pairs) pairsBox.addView(LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(6), 0, 0)
                    addView(u.label(pr.name, 16f), LinearLayout.LayoutParams(0, -2, 1f))
                    addView(u.quiet("Remove", u.red) {
                        AlertDialog.Builder(this@MainActivity).setTitle(tr("Remove {0}?", pr.name))
                            .setMessage(tr("It can't connect until you scan its code again (or enter the PIN)."))
                            .setPositiveButton(tr("Remove")) { _, _ -> Outbox.cancelPair(this@MainActivity, pr.id); Auth.removePair(this@MainActivity, pr.id); tick() }
                            .setNegativeButton(tr("Cancel"), null).show()
                    }.apply { layoutParams = LinearLayout.LayoutParams(-2, -2) })
                })
            }
        }
        val accountCard = Account.Card(this, u)
        updaters += { accountCard.refresh() }
        return u.page2("Settings", left = listOf(
            accountCard.view,
            TransferHistory.view(this, u),
            u.card(u.title("Computers"),
                u.tonal("Scan a computer's QR code") { scanComputer() },
                u.details("Paired computers", pairsBox),
                u.quiet(loc("Share a file with a guest", "Datei mit Gast teilen")) {
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://phonecast-relay.fini240.workers.dev/share"))) }
                    catch (_: Exception) { toast("No browser found.") }
                },
                u.hint(loc("Opens a web page: one file up to 64 MiB, sent directly; both sides must be online.", "Öffnet eine Webseite: eine Datei bis 64 MiB, direkt gesendet; beide müssen online sein.")),
                u.quiet("Queued files") {
                    val items = Outbox.items(this)
                    if (items.isEmpty()) toast("No files waiting to send")
                    else {
                        val names = Auth.pairs(this)
                        AlertDialog.Builder(this).setTitle(tr("Tap to cancel a transfer"))
                            .setItems(items.map { it.name + " → " + names[it.pair]?.name }.toTypedArray()) { _, i ->
                                if (!Outbox.cancel(this, items[i].id)) toast("Already sending")
                            }.show()
                    }
                },
                u.details("Pair with a PIN instead",
                    u.label("Enter this on the computer once:", 14f, secondary = true),
                    pinView, addrRows.view,
                    u.label("Link key (the Mac shows the same in Settings)", 13f, secondary = true).apply { setPadding(0, dp(10), 0, dp(2)) },
                    keyView,
                    u.quiet("New PIN", u.red) {
                        AlertDialog.Builder(this).setTitle(tr("Make a new PIN?"))
                            .setMessage(tr("Computers paired with the PIN have to enter the new one. QR-paired computers stay paired."))
                            .setPositiveButton(tr("New PIN")) { _, _ -> Prefs.newPin(this); Relay.restart(this); toast("New PIN made"); tick() }
                            .setNegativeButton(tr("Cancel"), null).show()
                    })),
            permCard,
            u.card(u.title("Allow without asking"), autoScreen.view, autoCamera.view,
                u.hint("Only for computers paired by QR code, and only while the phone is unlocked. Programs running on such a computer can then start the screen or camera too. Android always shows when one is on. AI agents still ask every time.")),
            u.card(u.title("Sync"), clip.view, shots.view, relay.view),
            u.card(u.details("PC dashboard (optional)", dashView,
                u.tonal("Set the dashboard address…") { askDashboard() })),
            ), right = listOf(
            castCards.getValue("quality"),
            castCards.getValue("dim"),
            castCards.getValue("shape"),
            u.card(u.title("Updates"), updMsg.apply { text = tr("Pockdoor {0}", Updates.current(this@MainActivity)) },
                updInstall,
                u.tonal("Check for updates") {
                    updMsg.text = tr("Checking…")
                    Updates.check(this, force = true) { m -> updMsg.text = m; tick() }
                },
                u.quiet("Show the tour") { tour?.start() })),
        )
    }

    // ---- refresh ----

    private var statTries = 0

    /** The dashboard's address: set here, or told by a linked Mac and remembered, so it also works while the Mac is off. */
    private fun learnDashboard() {
        val hub = HubService.instance
        val told = hub?.dashboardBase
        if (told != null) { if (told != Prefs.dashboardTold(this)) Prefs.setDashboardTold(this, told) }
        else if (hub?.macStatus != null) Prefs.setDashboardTold(this, "")      // the Mac is here and has none
        Dashboard.base = Prefs.dashboard(this).ifEmpty { Prefs.dashboardTold(this) }.trimEnd('/')
    }

    private fun tick() {
        // the PC tab: for a Windows PC with PhoneCast (linked now or before) and/or a Hermes dashboard (set here or on the Mac)
        learnDashboard()
        // ask once in a while even off the PC tab, so the Strata tab appears by itself
        if (Dashboard.base.isNotEmpty() && Dashboard.stats == null && ++statTries % 20 == 1) Dashboard.poll()
        Strata.onStats(Dashboard.stats)
        tabViews["strata"]?.let { u.gone(it, !Strata.known) }
        if (pcSeg?.view?.visibility == View.VISIBLE != Dashboard.base.isNotEmpty()) showPc(pcSub)
        updaters.forEach { it() }
        if (current == "agents") agents?.tick()
        if (current == "strata") strata?.tick()
        ui.removeCallbacksAndMessages(null)
        ui.postDelayed({ tick() }, 1000)
    }

    // ---- helpers ----

    /** The phone's addresses a computer can reach: Wi-Fi, Tailscale/VPN, Ethernet (mobile data is useless for this). */
    private fun addressRows(): List<Ui.Row> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { ni ->
                val kind = when {
                    ni.name.startsWith("wlan") || ni.name.startsWith("swlan") -> "Wi-Fi"
                    ni.name.startsWith("tun") -> "Tailscale / VPN"
                    ni.name.startsWith("eth") || ni.name.startsWith("usb") || ni.name.startsWith("rndis") || ni.name.startsWith("ncm") -> "Cable"
                    else -> null
                }
                if (kind == null) emptyList()
                else ni.inetAddresses.toList().filterIsInstance<Inet4Address>().map { Ui.Row(kind, it.hostAddress ?: "") }
            }
    } catch (_: Exception) { emptyList() }

    private fun accessibilityEnabled(): Boolean {
        val list = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(this, InputService::class.java)
        val splitter = TextUtils.SimpleStringSplitter(':').apply { setString(list) }
        return splitter.any { ComponentName.unflattenFromString(it) == me }
    }

    private fun openAccessibility() {
        try { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        catch (_: Exception) { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
    }

    private fun openNotificationAccess() {
        try {
            startActivity(Intent("android.settings.NOTIFICATION_LISTENER_DETAIL_SETTINGS")
                .putExtra("android.provider.extra.NOTIFICATION_LISTENER_COMPONENT_NAME",
                    ComponentName(this, NotifListener::class.java).flattenToString()))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
    }

    private fun requestFeatures() {
        val want = mutableListOf(Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS, Manifest.permission.READ_CONTACTS,
            Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_PHONE_STATE, Manifest.permission.CALL_PHONE,
            Manifest.permission.ANSWER_PHONE_CALLS)
        want += if (android.os.Build.VERSION.SDK_INT >= 33) listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
            else listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        requestPermissions(want.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray(), REQ_FEATURES)
    }

    /** Location for "Show phone on a map": first while in use, then Android's settings page for "Allow all
     *  the time" (the Mac asks while PhoneCast is in the background). */
    private fun requestLocation() {
        val fine = Manifest.permission.ACCESS_FINE_LOCATION
        if (checkSelfPermission(fine) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(fine, Manifest.permission.ACCESS_COARSE_LOCATION), REQ_FEATURES); return
        }
        if (android.os.Build.VERSION.SDK_INT >= 29 && checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            toast("Pick \"Allow all the time\"")
            requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), REQ_FEATURES)
        }
    }

    private fun openWriteSettings() {
        try { startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))) }
        catch (_: Exception) { toast("Allow \"Modify system settings\" for Pockdoor in Android's settings") }
    }

    /** Preserve the chosen recipient across recreation while the picker is open. */
    private var filesTo: String? = null
    private var filesName: String? = null

    private fun pickFiles(os: String, name: String) {
        if (os != "queue" && HubService.instance?.connected != true) { toast("Device disconnected"); return }
        filesTo = os; filesName = name
        if (android.os.Build.VERSION.SDK_INT < 33) { openFilesPicker(); return }
        AlertDialog.Builder(this).setTitle(tr("Send files"))
            .setItems(arrayOf(loc("Files (including Drive)", "Dateien (auch Drive)"), loc("Photos and videos", "Fotos und Videos"))) { _, i ->
                if (i == 0) openFilesPicker() else openPhotosPicker()
            }.show()
    }

    private fun openFilesPicker() {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), REQ_FILES)
    }

    /** System Photos picker (API 33+); same REQ_FILES callback, so sending and the offline queue are unchanged. */
    private fun openPhotosPicker() {
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(android.provider.MediaStore.ACTION_PICK_IMAGES)
                .putExtra(android.provider.MediaStore.EXTRA_PICK_IMAGES_MAX, android.provider.MediaStore.getPickImagesMaxLimit()), REQ_FILES)
        } catch (_: Exception) { openFilesPicker() }
    }

    private fun loc(en: String, de: String) = if (java.util.Locale.getDefault().language == "de") de else en

    private var chargeAt = 0L
    /** Charging line in the This Phone card: read at most every ~5 s, only while visible and plugged in. */
    private fun updateCharge(v: TextView) {
        val bat = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (bat == null || bat.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) == 0) { v.visibility = View.GONE; chargeAt = 0; return }
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - chargeAt < 5000 && v.visibility == View.VISIBLE) return
        chargeAt = now
        val r = Charge.read(this, getSystemService(android.os.BatteryManager::class.java), bat)
        val parts = mutableListOf(loc("Charging", "Lädt"))
        r?.watts?.let { w -> parts += String.format(java.util.Locale.getDefault(), "%.1f W", w) }
        r?.fullMin?.let { m ->
            parts += if (m <= 0) loc("Full", "Voll")
            else loc("full in ", "voll in ") + (if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min")
        }
        v.text = parts.joinToString(" · "); v.visibility = View.VISIBLE
    }

    private fun sendClipboard(os: String, name: String) {
        val clip = getSystemService(android.content.ClipboardManager::class.java).primaryClip
        clip?.takeIf { it.itemCount > 0 && it.description.hasMimeType("image/*") }?.getItemAt(0)?.uri?.let { img ->
            HubService.instance?.takeIf { it.connected }?.sendClipImage(img, os, name) ?: toast("Device disconnected"); return
        }
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrEmpty()) { toast("The clipboard is empty"); return }
        HubService.instance?.sendClip(text, os, name) ?: toast("Device disconnected")
    }

    // ---- start / stop sharing ----

    private fun toggleCast() {
        if (CaptureService.instance != null) {
            startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
            ui.postDelayed({ tick() }, 300)
            return
        }
        val need = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) need += Manifest.permission.POST_NOTIFICATIONS
        if (Prefs.audio(this) && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) need += Manifest.permission.RECORD_AUDIO
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), REQ_PERMS) else askCapture()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (dashWeb.onPermission(requestCode, grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)) return
        if (requestCode == Voice.REQ_MIC && current == "strata") { strata?.onPermission(grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED); return }
        if (requestCode == Voice.REQ_MIC) { agents?.onPermission(requestCode, grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED); return }
        if (requestCode == REQ_PERMS) askCapture()
        if (requestCode == REQ_FEATURES) HubService.instance?.features?.startCallWatch()
    }

    private fun askCapture() {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        // Android 14+: ask for the whole screen directly (skips the "one app / entire screen" choice)
        val req = if (android.os.Build.VERSION.SDK_INT >= 34)
            mpm.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
        else mpm.createScreenCaptureIntent()
        AutoAllow.arm(this)
        @Suppress("DEPRECATION")
        startActivityForResult(req, REQ_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (dashWeb.onResult(requestCode, resultCode, data)) return
        if (agents?.onResult(requestCode, resultCode, data) == true) return
        if (strata?.onResult(requestCode, resultCode, data) == true) return
        if (requestCode == REQ_FILES) {
            if (resultCode != RESULT_OK || data == null) return
            val uris = ArrayList<Uri>()
            data.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) }
            if (uris.isEmpty()) data.data?.let { uris.add(it) }
            val os = filesTo ?: return toast("Select the receiving device again")
            val name = filesName ?: return toast("Select the receiving device again")
            if (os == "queue") return HubService.queue(this, uris, name)
            HubService.instance?.sendFiles(uris, os, name) ?: toast("Device disconnected")
            return
        }
        if (requestCode != REQ_CAPTURE) return
        AutoAllow.disarm()
        if (resultCode != RESULT_OK || data == null) { toast("Screen sharing was not allowed"); return }
        startForegroundService(Intent(this, CaptureService::class.java)
            .putExtra(CaptureService.EXTRA_CODE, resultCode).putExtra(CaptureService.EXTRA_DATA, data))
        ui.postDelayed({ tick() }, 500)
    }

    private fun setShape(w: Int, h: Int) {
        when (DisplaySize.apply(this, w, h)) {
            DisplaySize.OK -> {}
            DisplaySize.NO_PERMISSION -> toast("Needs the one-time permission (see above)")
            else -> toast("Android refused to change the screen shape")
        }
        ui.postDelayed({ tick() }, 800)
    }

    private fun toast(s: String) = android.widget.Toast.makeText(this, tr(s), android.widget.Toast.LENGTH_LONG).show()

    companion object {
        private const val REQ_PERMS = 1
        private const val REQ_CAPTURE = 2
        private const val REQ_FILES = 3
        private const val REQ_FEATURES = 4
        private const val REQ_CAMERA = 5
        const val EXTRA_RESUME = "resume"
    }
}
