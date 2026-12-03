package de.finn.phonecast.quest

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates from the same GitHub release as the phone, Mac and Windows apps (asset PhoneCast-Quest.apk).
 * Checked once every 6 hours when the main window opens; installs through Android's PackageInstaller.
 */
object Updates {
    private const val ASSET = "PhoneCast-Quest.apk"
    @Volatile private var busy = false

    fun current(c: Context): String = try { c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: "0" } catch (_: Exception) { "0" }

    fun check(a: Activity, manual: Boolean) {
        val p = a.getSharedPreferences("upd", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (busy || (!manual && now - p.getLong("checked", 0) < 6 * 3600_000L)) return
        busy = true
        val main = Handler(Looper.getMainLooper())
        Thread {
            val result: Pair<String?, String> = try {
                // the release page redirect, not the API (60 calls an hour per address)
                val con = URL("https://github.com/Fini240/phonecast/releases/latest").openConnection() as HttpURLConnection
                con.instanceFollowRedirects = false; con.connectTimeout = 10_000; con.readTimeout = 10_000
                val loc = con.getHeaderField("Location") ?: ""
                val code = con.responseCode; con.disconnect()
                if (code !in 300..399 || !loc.contains("/releases/tag/")) throw java.io.IOException("GitHub answered $code")
                val tag = loc.substringAfterLast("/releases/tag/").substringBefore('?')
                p.edit().putLong("checked", now).apply()
                val v = tag.trimStart('v', 'V')
                if (newer(v, current(a))) tag to "PhoneCast $v is out" else null to "Up to date (${current(a)})"
            } catch (e: Exception) { null to "Couldn't check for updates: ${e.message}" }
            busy = false
            main.post {
                if (a.isFinishing) return@post
                val tag = result.first
                if (tag != null) AlertDialog.Builder(a).setTitle(result.second)
                    .setMessage("Download and install the new PhoneCast for Quest? Your pairing stays.")
                    .setPositiveButton("Install") { _, _ -> install(a, "https://github.com/Fini240/phonecast/releases/download/$tag/$ASSET") }
                    .setNegativeButton("Later", null).show()
                else if (manual) Phone.note(result.second)
            }
        }.start()
    }

    fun newer(a: String, b: String): Boolean {
        val x = a.split('.').map { it.toIntOrNull() ?: 0 }; val y = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) { val p = x.getOrElse(i) { 0 }; val q = y.getOrElse(i) { 0 }; if (p != q) return p > q }
        return false
    }

    private fun install(c: Context, src: String) {
        val app = c.applicationContext
        Phone.note("Downloading the update…")
        Thread {
            try {
                val con = URL(src).openConnection() as HttpURLConnection
                con.instanceFollowRedirects = true; con.connectTimeout = 15_000; con.readTimeout = 30_000
                val total = con.contentLengthLong
                val pi = app.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(app.packageName) }
                val id = pi.createSession(params)
                pi.openSession(id).use { s ->
                    s.openWrite("quest.apk", 0, total).use { out -> con.inputStream.use { it.copyTo(out, 256 * 1024) }; s.fsync(out) }
                    s.commit(PendingIntent.getBroadcast(app, 12, Intent(app, UpdateReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE).intentSender)
                }
            } catch (e: Exception) { Phone.note("Update failed: ${e.message}") }
        }.start()
    }
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_INTENT)
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { c.startActivity(it) }
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            else -> Phone.note("Update: " + (i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "cancelled"))
        }
    }
}
