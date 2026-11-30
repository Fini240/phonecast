package de.finn.phonecast

import android.app.Activity
import android.app.Dialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * "Update available" on the phone: a pop-up when the app opens (once per version, unless skipped) and, from the
 * always-on HubService, a normal Android notification that opens it. Install = download + Android's installer; the
 * one-time "Install unknown apps" permission is explained and opened right here, and the install continues by
 * itself once it's allowed.
 */
object UpdatePrompt {
    const val EXTRA = "showUpdate"
    private const val CHANNEL = "updates"
    private val shown = HashSet<String>()
    /** Waiting for the user to allow "Install unknown apps" in Android's settings. */
    var waitingForPermission = false

    private fun prefs(c: Context) = c.getSharedPreferences("ui", Context.MODE_PRIVATE)
    fun skipped(c: Context, v: String) = prefs(c).getString("updSkipped", null) == v

    // ---- background: a notification (HubService, at start and every 6 hours) ----

    fun startBackground(c: Context) {
        val h = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                Updates.check(c, force = true) { notifyIfNew(c) }
                h.postDelayed(this, 6 * 3600_000L)
            }
        }
        h.postDelayed(tick, 30_000)   // not in the busy first seconds after boot
    }

    private fun notifyIfNew(c: Context) {
        val v = Updates.latest ?: return
        if (skipped(c, v) || prefs(c).getString("updNotified", null) == v) return
        prefs(c).edit().putString("updNotified", v).apply()
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, tr("App updates"), NotificationManager.IMPORTANCE_DEFAULT))
        val open = Intent(c, MainActivity::class.java).putExtra(EXTRA, true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pi = PendingIntent.getActivity(c, 7, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(7001, Notification.Builder(c, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(tr("PhoneCast {0} is available", v))
            .setContentText(tr("Tap to update. It takes a few seconds."))
            .setContentIntent(pi).setAutoCancel(true).build())
    }

    // ---- foreground: the pop-up ----

    /** When the app opens: once per version and app start, unless that version was skipped ([force]: from the notification). */
    fun maybeShow(a: Activity, u: Ui, force: Boolean = false) {
        if (waitingForPermission && a.packageManager.canRequestPackageInstalls()) {   // came back from Android's setting
            waitingForPermission = false
            Updates.install(a); show(a, u); return
        }
        val v = Updates.latest ?: return
        if (!force && (skipped(a, v) || v in shown)) return
        shown += v
        show(a, u)
    }

    fun show(a: Activity, u: Ui) {
        val v = Updates.latest ?: return
        val d = Dialog(a)
        val main = Handler(Looper.getMainLooper())
        val title = u.label(tr("A new version of PhoneCast is available"), 19f, bold = true)
        val sub = u.label(tr("PhoneCast {0} is out — you have {1}.", v, Updates.current(a)), 14f, secondary = true)
        val notes = u.label(Updates.notes, 14f).apply { setLineSpacing(0f, 1.15f) }
        val status = u.label("", 14f, secondary = true)
        val buttons = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        fun add(b: android.view.View) = buttons.addView(b, LinearLayout.LayoutParams(-2, -2).apply { marginStart = u.dp(4) })

        fun refresh() {
            buttons.removeAllViews()
            val busy = Updates.installing
            when {
                busy != null -> status.text = busy
                waitingForPermission -> {
                    status.text = tr("One step first: Android asks you once to let PhoneCast install its updates. Turn on “Allow from this source”, then come back here.")
                    add(u.quiet(tr("Later")) { d.dismiss() })
                    add(u.primary(tr("Open the setting")) { openPermission(a) })
                }
                else -> {
                    status.text = tr("Takes a few seconds. Pairing and settings stay as they are.")
                    add(u.quiet(tr("Skip"), u.text2) { prefs(a).edit().putString("updSkipped", v).apply(); d.dismiss() })
                    add(u.quiet(tr("Later")) { d.dismiss() })
                    add(u.primary(tr("Install")) {
                        if (!a.packageManager.canRequestPackageInstalls()) { waitingForPermission = true; refresh(); openPermission(a) }
                        else { Updates.install(a); refresh() }
                    })
                }
            }
        }

        val body = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(u.dp(24), u.dp(24), u.dp(24), u.dp(16))
            background = GradientDrawable().apply { cornerRadius = u.dp(28).toFloat(); setColor(u.surface) }
            addView(ImageView(a).apply { setImageResource(R.mipmap.ic_launcher_on) }, LinearLayout.LayoutParams(u.dp(52), u.dp(52)).apply { bottomMargin = u.dp(12) })
            addView(title); addView(sub)
            if (Updates.notes.isNotBlank()) {
                addView(u.label(tr("What's new"), 14f, bold = true).apply { setPadding(0, u.dp(14), 0, u.dp(4)) })
                // long notes scroll inside a fixed box, short ones just show
                addView(ScrollView(a).apply { addView(notes) }, LinearLayout.LayoutParams(-1, if (Updates.notes.length > 280) u.dp(180) else -2))
            }
            addView(status.apply { setPadding(0, u.dp(14), 0, u.dp(6)) })
            addView(buttons, LinearLayout.LayoutParams(-1, -2))
        }
        d.setContentView(body)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        d.window?.setLayout(minOf(a.resources.displayMetrics.widthPixels - u.dp(32), u.dp(440)), ViewGroup.LayoutParams.WRAP_CONTENT)
        refresh()
        // keep the progress text moving while it downloads
        val poll = object : Runnable { override fun run() { if (d.isShowing) { if (Updates.installing != null) refresh(); main.postDelayed(this, 400) } } }
        d.setOnShowListener { main.post(poll) }
        d.show()
    }

    private fun openPermission(a: Activity) {
        try { a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${a.packageName}"))) }
        catch (_: Exception) { a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)) }
    }
}
