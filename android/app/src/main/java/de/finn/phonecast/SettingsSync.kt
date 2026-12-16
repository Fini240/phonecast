package de.finn.phonecast

import android.app.Activity
import android.app.AlertDialog
import android.widget.Toast
import org.json.JSONObject

/** Opt-in manual backup of mirror quality (resolution, bitrate) to the signed-in account. Never automatic. */
object SettingsSync {
    private fun toast(a: Activity, m: String) = a.runOnUiThread { Toast.makeText(a, m, Toast.LENGTH_LONG).show() }

    fun push(a: Activity) {
        val s = JSONObject().put("maxSize", Prefs.maxSize(a)).put("bitrateMbps", Prefs.bitrateMbps(a))
        AlertDialog.Builder(a).setTitle("Back up settings?")
            .setMessage("Saves video resolution and bitrate to your account, replacing the previous backup. Nothing else is sent.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Back up") { _, _ ->
                Account.preferences(a, JSONObject().put("settings", s)) { _, err ->
                    toast(a, if (err == null) "Settings backed up" else "Backup failed: $err")
                }
            }.show()
    }

    fun pull(a: Activity) {
        Account.preferences(a, JSONObject()) { r, err ->
            val s = r?.optJSONObject("settings")
            a.runOnUiThread {
                if (err != null || r == null) { toast(a, "Restore failed: ${err ?: "no answer"}"); return@runOnUiThread }
                if (s == null) { toast(a, "No backup on this account yet"); return@runOnUiThread }
                val size = s.optInt("maxSize", Prefs.maxSize(a)); val mbps = s.optInt("bitrateMbps", Prefs.bitrateMbps(a))
                val whenTxt = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(r.optLong("changedAt")))
                AlertDialog.Builder(a).setTitle("Restore settings?")
                    .setMessage("Backup from $whenTxt:\nResolution ${if (size == 0) "native" else "$size px"}, bitrate $mbps Mbps.\n" +
                        "This replaces the current values on this phone.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Restore") { _, _ ->
                        if (size == 0 || size in 320..7680) Prefs.setMaxSize(a, size)
                        if (mbps in 1..100) Prefs.setBitrateMbps(a, mbps)
                        CaptureService.instance?.restartVideo()
                    }.show()
            }
        }
    }
}
