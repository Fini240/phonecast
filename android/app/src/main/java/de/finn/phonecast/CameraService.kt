package de.finn.phonecast

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.*
import java.util.UUID

internal interface CameraPeer {
    val pairedName: String?
    val isOpen: Boolean
    var cameraQueue: CameraQueue?
    fun cameraStop(id: ByteArray)
    fun cameraFrame(queue: CameraQueue, key: Boolean, payload: () -> ByteArray): Boolean
}

private const val CHANNEL = "camera"
private const val CHANNEL_ASK = "cameraAsk"   // pops up; the running camera stays quiet
private const val REQUEST = 4710
private const val LIVE = 4711
private const val TOKEN = "cameraRequest"
private const val START = "start"
private const val SWITCH = "switch"
private const val STOP = "stop"

private fun Context.notifications() = getSystemService(NotificationManager::class.java)
internal fun Context.liveNotification() = visibleChannel(CHANNEL) && notifications().activeNotifications.any { it.id == LIVE }
private fun Context.visibleChannel(id: String) = notifications().areNotificationsEnabled() &&
    (notifications().getNotificationChannel(id)?.importance ?: 0) > 0

internal class CameraCall(val context: Context, val peer: CameraPeer, val id: ByteArray) {
    val token = UUID.randomUUID().toString()
    val request = CameraRequest(peer, Lens.BACK, id)
    val expires = SystemClock.elapsedRealtime() + 60_000
    val title = tr("Share camera with {0}?", peer.pairedName.orEmpty().take(64))
    var service: CameraService? = null
    var consent: CameraConsentActivity? = null
}

// All consent and ownership transitions run on main. The network cannot supply a local token.
internal object CameraShare {
    val main = Handler(Looper.getMainLooper())
    val session = CameraSession()
    private var call: CameraCall? = null
    val consentVisible get() = call?.consent != null

    fun receive(ctx: Context, peer: CameraPeer, type: Int, id: ByteArray) {
        main.post {
            if (!peer.isOpen) return@post
            val old = call
            if (old != null && old.request.matches(peer, id)) {
                if (type == CameraWire.STOP) end(ctx, old)
                if (type == CameraWire.KEY) old.service?.key()
                return@post
            }
            if (type != CameraWire.START) return@post
            if (old != null) { peer.cameraStop(id); return@post }
            val c = CameraCall(ctx, peer, id)
            call = c
            session.request(c.request)
            try {
                ctx.notifications().createNotificationChannel(NotificationChannel(
                    CHANNEL, tr("Phone camera"), NotificationManager.IMPORTANCE_LOW))
                ctx.notifications().createNotificationChannel(NotificationChannel(
                    CHANNEL_ASK, tr("Computers asking for the camera"), NotificationManager.IMPORTANCE_HIGH))
                check(ctx.visibleChannel(CHANNEL) && ctx.visibleChannel(CHANNEL_ASK))
                val open = Intent(ctx, CameraConsentActivity::class.java).putExtra(TOKEN, c.token)
                main.postDelayed({ if (call === c && session.state is CameraState.Pending) end(ctx, c) }, 60_000)
                if (withoutAsking(ctx) && InputService.instance?.let { svc ->
                        // Android only lets an app that is in front start the camera, so the see-through screen opens for a moment
                        try { svc.startActivity(Intent(open).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)); true }
                        catch (_: Exception) { false }
                    } == true) {
                    main.postDelayed({ if (pending(open) === c && c.consent == null) try { ask(ctx, c, open) } catch (_: Exception) { end(ctx, c) } }, 1_500)
                    return@post
                }
                ask(ctx, c, open)
            } catch (_: Exception) { end(ctx, c) }
        }
    }

    /** "Use the camera without asking" (Settings, off by default); a locked phone always asks. */
    fun withoutAsking(ctx: Context) = Prefs.autoCamera(ctx) && !AutoAllow.locked(ctx) && !PhoneAgent.asking &&
        ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun ask(ctx: Context, c: CameraCall, open: Intent) {
        val tap = PendingIntent.getActivity(ctx, REQUEST, open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)
        ctx.notifications().notify(REQUEST, Notification.Builder(ctx, CHANNEL_ASK)
            .setSmallIcon(android.R.drawable.ic_menu_camera).setContentTitle(c.title)
            .setContentText(tr("Tap to choose.")).setGroup(CHANNEL_ASK)   // never folded into the other notifications
            .setVisibility(CaptureService.questionVisibility(ctx))
            .setContentIntent(tap).setAutoCancel(true).setTimeoutAfter(60_000).build())
    }

    fun find(i: Intent?) = call?.takeIf { it.peer.isOpen && it.token == i?.getStringExtra(TOKEN) }
    fun pending(i: Intent?) = find(i)?.takeIf {
        session.state is CameraState.Pending && SystemClock.elapsedRealtime() < it.expires
    }

    fun lost(peer: CameraPeer) {
        main.post { call?.takeIf { it.peer === peer }?.let { end(it.context, it) } }
    }

    fun end(ctx: Context, c: CameraCall) {
        if (call !== c) return
        call = null
        session.stop(c.request)
        c.consent?.finish()
        ctx.notifications().cancel(REQUEST)
        c.service?.shutdown()
        c.peer.cameraStop(c.id)
    }
}

class CameraConsentActivity : Activity() {
    private var dialog: AlertDialog? = null
    private var starting = false
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val c = CameraShare.pending(intent) ?: return finish()
        c.consent = this
        if (CameraShare.withoutAsking(this)) return start()
        dialog = AlertDialog.Builder(this).setTitle(c.title)
            .setPositiveButton(tr("Start camera")) { _, _ ->
                if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) start()
                else requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            }.setNegativeButton(tr("Cancel")) { _, _ -> finish() }
            .setOnCancelListener { finish() }.show()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 1 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) start() else finish()
    }

    private fun start() {
        val c = CameraShare.pending(intent) ?: return finish()
        try {
            check(visibleChannel(CHANNEL))
            startForegroundService(Intent(this, CameraService::class.java).setAction(START).putExtra(TOKEN, c.token))
            starting = true
        } catch (_: Exception) { CameraShare.end(this, c) }
        finish()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        CameraShare.find(intent)?.let { if (it.consent === this) it.consent = null }
        if (!starting && isFinishing) CameraShare.pending(intent)?.let { CameraShare.end(this, it) }
        super.onDestroy()
    }
}

class CameraService : Service() {
    private var source: CameraSource? = null
    private var current: CameraCall? = null
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val c = CameraShare.find(intent)
        if (c == null) {
            if (current == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            when (intent?.action) {
                START -> if (CameraShare.pending(intent) === c) {
                    check(visibleChannel(CHANNEL))
                    current = c
                    c.service = this
                    startForeground(LIVE, notification(c), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
                    CameraShare.session.phoneApproved(c.request)
                    capture(c, c.request.lens)
                }
                SWITCH -> if (current === c) {
                    val active = CameraShare.session.state as CameraState.Active
                    val lens = if (active.lens == Lens.BACK) Lens.FRONT else Lens.BACK
                    CameraShare.session.switchLens(c.request, lens)
                    capture(c, lens)
                }
                STOP -> CameraShare.end(this, c)
            }
        } catch (_: Exception) { CameraShare.end(this, c) }
        if (current == null) stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun notification(c: CameraCall): Notification {
        fun action(name: String, label: String): Notification.Action {
            val i = Intent(this, CameraService::class.java).setAction(name).putExtra(TOKEN, c.token)
            return Notification.Action.Builder(null, label, PendingIntent.getService(this, LIVE, i,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_CANCEL_CURRENT)).build()
        }
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(tr("Sharing camera with {0}", c.peer.pairedName.orEmpty().take(64)))
            .setOngoing(true).setOnlyAlertOnce(true).setGroup(CHANNEL).setShowWhen(false)
            // a "live update" (Android 16) like the page from the Mac: stays apart from the other notifications, so Stop is one tap away
            .apply {
                extras.putBoolean("android.requestPromotedOngoing", true)
                if (Build.VERSION.SDK_INT >= 36) try {
                    Notification.Builder::class.java.getMethod("setShortCriticalText", String::class.java).invoke(this, tr("Camera"))
                } catch (_: Exception) {}
            }
            .addAction(action(STOP, tr("Stop"))).addAction(action(SWITCH, tr("Switch camera")))
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .build()
    }

    private fun capture(c: CameraCall, lens: Lens) {
        source?.close()
        val queue = CameraQueue()
        c.peer.cameraQueue = queue
        source = CameraSource(this, c, lens, queue) {
            CameraShare.main.post { if (c.peer.cameraQueue === queue) CameraShare.end(this, c) }
        }
    }

    fun key() { source?.key() }
    fun shutdown() {
        source?.close()
        source = null
        current?.peer?.cameraQueue = null
        current = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        current?.let { CameraShare.end(this, it) }
        super.onDestroy()
    }
}
