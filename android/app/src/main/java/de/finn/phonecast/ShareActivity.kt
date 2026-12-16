package de.finn.phonecast

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle

/** "Share → PhoneCast to Mac": files go to the Mac's Downloads, text/links to its clipboard. No UI. */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val i = intent
        val uris = ArrayList<Uri>()
        if (i.action == Intent.ACTION_SEND_MULTIPLE) {
            val l = if (Build.VERSION.SDK_INT >= 33) i.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") i.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            l?.let { uris.addAll(it) }
        } else {
            val u = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_STREAM)
            u?.let { uris.add(it) }
        }
        // read permission for shared URIs belongs to this activity; take what we can for the service
        val svc = Intent(this, HubService::class.java)
        if (uris.isNotEmpty()) {
            svc.action = HubService.ACTION_SEND_FILES
            svc.putParcelableArrayListExtra(HubService.EXTRA_URIS, uris)
            svc.clipData = android.content.ClipData.newRawUri("", uris[0]).also { c -> uris.drop(1).forEach { c.addItem(android.content.ClipData.Item(it)) } }
            svc.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            val text = i.getStringExtra(Intent.EXTRA_TEXT)
            if (text != null) { svc.action = HubService.ACTION_SEND_TEXT; svc.putExtra(HubService.EXTRA_TEXT, text) }
        }
        // Offline file share: opt in per share by picking one QR-paired computer (see Outbox); nothing is queued otherwise.
        val pairs = Auth.pairs(this).values.toList()
        if (uris.isNotEmpty() && HubService.instance?.connected != true && pairs.isNotEmpty()) {
            val names = pairs.map { it.name } + tr("Don't queue")
            android.app.AlertDialog.Builder(this)
                .setTitle(tr("Not connected – send later to:"))
                .setItems(names.toTypedArray()) { _, which ->
                    if (which < pairs.size) HubService.queue(this, uris, pairs[which].id)
                    finish()
                }
                .setOnCancelListener { finish() }
                .show()
            return
        }
        // Several computers connected: the user picks the receiver; a share never goes to all of them by mistake.
        val live = HubService.instance?.computers.orEmpty().distinct()
        if (live.size > 1 && svc.action != null) {
            android.app.AlertDialog.Builder(this)
                .setTitle(tr("Send to:"))
                .setItems(live.map { it.first }.toTypedArray()) { _, which ->
                    svc.putExtra(HubService.EXTRA_OS, live[which].second).putExtra(HubService.EXTRA_NAME, live[which].first)
                    go(svc)
                    finish()
                }
                .setOnCancelListener { finish() }
                .show()
            return
        }
        go(svc)
        finish()
    }

    private fun go(svc: Intent) { try { startForegroundService(svc) } catch (_: Exception) {} }
}
