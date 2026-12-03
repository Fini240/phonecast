package de.finn.phonecast.quest

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Low-latency H.264 decoder onto a Surface, for the phone's mirror and the computers' screens
 * (both send FORMAT w/h, CONFIG = SPS/PPS Annex B, FRAME = u8 keyframe + Annex B access unit).
 * Like the Mac app: no reordering, output released as soon as it is decoded.
 */
class Decoder(private val askKey: () -> Unit) {
    @Volatile var width = 0; private set
    @Volatile var height = 0; private set
    private var config: ByteArray? = null
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var drain: Thread? = null
    private var needKey = true
    private var lastAsk = 0L
    @Volatile var frames = 0; private set
    /** Decoded frames per second, updated once a second. */
    @Volatile var fps = 0; private set
    private var fpsCount = 0; private var fpsAt = 0L
    var recorder: Recorder? = null

    @Synchronized fun setSurface(s: Surface?) {
        if (s === surface) return
        release(); surface = s
        if (s != null) ask()
    }

    @Synchronized fun format(w: Int, h: Int) {
        if (w == width && h == height) return
        width = w; height = h; release()
    }

    @Synchronized fun config(c: ByteArray) {
        if (config?.contentEquals(c) == true) return
        config = c; release()
    }

    @Synchronized fun frame(p: ByteArray, off: Int, len: Int, key: Boolean) {
        recorder?.write(config, p, off, len, key)
        val c = ensure() ?: return ask()
        if (needKey && !key) return ask()
        try {
            val i = c.dequeueInputBuffer(20_000)
            if (i < 0) { needKey = true; return ask() }
            c.getInputBuffer(i)!!.put(p, off, len)
            c.queueInputBuffer(i, 0, len, SystemClock.uptimeMillis() * 1000, 0)
            needKey = false
            frames++
        } catch (e: Exception) {
            Log.w("PhoneCastQuest", "decode", e); release()
        }
    }

    private fun ask() {
        val now = SystemClock.uptimeMillis()
        if (now - lastAsk < 300) return
        lastAsk = now; askKey()
    }

    private fun ensure(): MediaCodec? {
        codec?.let { return it }
        val cfg = config ?: return null
        val s = surface ?: return null
        if (width == 0 || !s.isValid) return null
        return try {
            val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            f.setInteger(MediaFormat.KEY_PRIORITY, 0)
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            c.configure(f, s, null, 0)
            c.start()
            val i = c.dequeueInputBuffer(100_000)
            if (i >= 0) { c.getInputBuffer(i)!!.put(cfg); c.queueInputBuffer(i, 0, cfg.size, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG) }
            codec = c; needKey = true
            drain = Thread({ drainLoop(c) }, "decode-out").also { it.start() }
            c
        } catch (e: Exception) { Log.e("PhoneCastQuest", "decoder", e); null }
    }

    private fun drainLoop(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (codec === c) {
                val o = c.dequeueOutputBuffer(info, 50_000)
                if (o >= 0) {
                    c.releaseOutputBuffer(o, true)
                    fpsCount++
                    val now = SystemClock.uptimeMillis()
                    if (now - fpsAt >= 1000) { fps = fpsCount; fpsCount = 0; fpsAt = now }
                }
            }
        } catch (_: Exception) {}
    }

    @Synchronized fun release() {
        val c = codec ?: return
        codec = null
        try { drain?.join(200) } catch (_: Exception) {}
        try { c.stop() } catch (_: Exception) {}
        try { c.release() } catch (_: Exception) {}
        needKey = true
    }
}

/**
 * Records the picture as it arrives (no re-encoding: the phone's H.264 goes straight into an MP4),
 * saved to Movies/PhoneCast on the headset. Starts at the next keyframe.
 */
class Recorder(private val ctx: Context, private val w: Int, private val h: Int, private val name: String) {
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var t0 = -1L
    private var uri: Uri? = null
    private var pfd: android.os.ParcelFileDescriptor? = null
    @Volatile var seconds = 0; private set

    @Synchronized fun write(config: ByteArray?, p: ByteArray, off: Int, len: Int, key: Boolean) {
        if (muxer == null) {
            if (!key || config == null) return
            try { start(config) } catch (e: Exception) { Log.w("PhoneCastQuest", "record", e); return }
        }
        val m = muxer ?: return
        val now = SystemClock.elapsedRealtimeNanos() / 1000
        if (t0 < 0) t0 = now
        val info = MediaCodec.BufferInfo().apply { set(0, len, now - t0, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0) }
        try { m.writeSampleData(track, ByteBuffer.wrap(p, off, len), info) } catch (e: Exception) { Log.w("PhoneCastQuest", "record write", e) }
        seconds = ((now - t0) / 1_000_000).toInt()
    }

    private fun start(config: ByteArray) {
        val v = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/PhoneCast")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val u = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v) ?: throw IllegalStateException("no storage")
        uri = u
        val fd = ctx.contentResolver.openFileDescriptor(u, "rw")!!
        pfd = fd
        val m = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
        // SPS / PPS as separate csd buffers (split the Annex B config at its start codes)
        val nals = splitNals(config)
        nals.firstOrNull { (it[startLen(it)].toInt() and 0x1f) == 7 }?.let { f.setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
        nals.firstOrNull { (it[startLen(it)].toInt() and 0x1f) == 8 }?.let { f.setByteBuffer("csd-1", ByteBuffer.wrap(it)) }
        track = m.addTrack(f)
        m.start()
        muxer = m
    }

    /** Stops and keeps the video; returns its name, or null when nothing was recorded. */
    @Synchronized fun stop(): String? {
        val m = muxer
        muxer = null
        if (m == null) { uri?.let { try { ctx.contentResolver.delete(it, null, null) } catch (_: Exception) {} }; return null }
        try { m.stop() } catch (_: Exception) {}
        try { m.release() } catch (_: Exception) {}
        try { pfd?.close() } catch (_: Exception) {}
        uri?.let { ctx.contentResolver.update(it, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null) }
        return name
    }

    companion object {
        fun startLen(n: ByteArray) = if (n.size > 3 && n[2].toInt() == 1) 3 else 4
        fun splitNals(b: ByteArray): List<ByteArray> {
            val starts = ArrayList<Int>()
            var i = 0
            while (i + 3 < b.size) {
                if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && (b[i + 2].toInt() == 1 || (b[i + 2].toInt() == 0 && b[i + 3].toInt() == 1))) {
                    starts += i; i += if (b[i + 2].toInt() == 1) 3 else 4
                } else i++
            }
            return starts.mapIndexed { k, s -> b.copyOfRange(s, if (k + 1 < starts.size) starts[k + 1] else b.size) }
        }
    }
}
