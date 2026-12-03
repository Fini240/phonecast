package de.finn.phonecast.quest

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.nio.ByteBuffer

/**
 * Shows what the headset shows on the Mac (MediaProjection: Horizon's compositor fills our surface,
 * the same picture Meta's own casting sends). H.264 like the computers' screens, passed through the
 * phone as VIEW_* packets. Horizon asks for consent every time, so it is started from MainActivity.
 */
class CastService : Service() {
    companion object {
        private const val TAG = "PhoneCastQuest"
        private const val STOP = "de.finn.phonecast.quest.CAST_STOP"
        @Volatile var instance: CastService? = null; private set
        val running get() = instance != null

        /** After the consent dialog (MainActivity). */
        fun start(c: Context, code: Int, data: Intent) {
            try { c.startForegroundService(Intent(c, CastService::class.java).putExtra("code", code).putExtra("data", data)) }
            catch (e: Exception) { Log.w(TAG, "cast", e) }
        }
        fun stop(c: Context) { c.stopService(Intent(c, CastService::class.java)) }

        /** The computer's VIEW_START / VIEW_KEY / VIEW_STOP (via the phone). */
        fun packet(c: Context, t: Int) {
            val s = instance
            when (t) {
                HubP.VIEW_START -> if (s != null) s.resend() else Notify.castAsk(c)
                HubP.VIEW_KEY -> s?.keyframe()
                HubP.VIEW_STOP -> s?.let { it.byComputer = true; it.stopSelf() }
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    @Volatile private var codec: MediaCodec? = null
    @Volatile private var config: ByteArray? = null
    private var w = 0; private var h = 0
    @Volatile private var awaitKey = false
    @Volatile var byComputer = false
    @Volatile var frames = 0; private set

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        if (i?.action == STOP) { stopSelf(); return START_NOT_STICKY }
        if (projection != null) return START_NOT_STICKY
        // Android 14: the media-projection service has to be in the foreground before the token is used
        val stopPi = PendingIntent.getService(this, 9, Intent(this, CastService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, Notify.CH_LINK).setSmallIcon(R.drawable.ic_stat_phonecast)
            .setContentTitle("Showing your view on the Mac").setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stopPi).build()).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(3, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION) else startForeground(3, n)
        @Suppress("DEPRECATION") val data = i?.getParcelableExtra<Intent>("data")
        val mp = try { data?.let { getSystemService(MediaProjectionManager::class.java).getMediaProjection(i.getIntExtra("code", 0), it) } } catch (e: Exception) { Log.w(TAG, "projection", e); null }
        if (mp == null) { stopSelf(); return START_NOT_STICKY }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() { override fun onStop() { main.post { stopSelf() } } }, main)
        if (!begin(mp)) { stopSelf(); return START_NOT_STICKY }
        instance = this
        Phone.poke()
        return START_NOT_STICKY
    }

    private fun begin(mp: MediaProjection): Boolean {
        val long = Store.int(this, "viewLong", 1920)
        w = long and 1.inv(); h = (long * 9 / 16) and 1.inv()
        return try {
            val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, Store.int(this@CastService, "viewMbps", 12) * 1_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 60)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)   // a still view keeps sending (µs)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LATENCY, 1)
            }
            val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surf = c.createInputSurface()
            c.start()
            codec = c
            display = mp.createVirtualDisplay("PhoneCast", w, h, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surf, null, null)
            sendFormat()
            Thread({ drain(c) }, "cast-out").start()
            Log.i(TAG, "cast: ${w}x$h")
            true
        } catch (e: Exception) { Log.e(TAG, "cast encoder", e); false }
    }

    private fun send(type: Int, p: ByteArray) = Phone.send(type, ByteArray(1 + p.size).also { System.arraycopy(p, 0, it, 1, p.size) })   // byte 0: 0 = the Mac
    private fun sendFormat() = send(HubP.VIEW_FORMAT, ByteBuffer.allocate(8).putInt(w).putInt(h).array())

    /** The computer opened its window again: format, SPS/PPS, then a keyframe. */
    fun resend() { sendFormat(); config?.let { send(HubP.VIEW_CONFIG, it) }; keyframe() }

    fun keyframe() {
        try { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } catch (_: Exception) {}
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (codec === c) {
                val o = c.dequeueOutputBuffer(info, 50_000)
                if (o < 0) continue
                val b = c.getOutputBuffer(o)
                if (b != null && info.size > 0) {
                    val out = ByteArray(info.size); b.position(info.offset); b.get(out)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) { config = out; send(HubP.VIEW_CONFIG, out) }
                    else {
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                        // a slow link to the phone: skip to the next keyframe instead of piling frames up
                        if (!key && (awaitKey || Phone.backlog() > 8)) { if (!awaitKey) { awaitKey = true; keyframe() } }
                        else {
                            awaitKey = false
                            send(HubP.VIEW_FRAME, ByteArray(out.size + 1).also { it[0] = if (key) 1 else 0; System.arraycopy(out, 0, it, 1, out.size) })
                            frames++
                        }
                    }
                }
                c.releaseOutputBuffer(o, false)
            }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        if (!byComputer && projection != null) send(HubP.VIEW_STOP, ByteArray(0))
        val c = codec; codec = null
        try { display?.release() } catch (_: Exception) {}
        try { c?.stop(); c?.release() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        projection = null; display = null
        Phone.poke()
        super.onDestroy()
    }
}
