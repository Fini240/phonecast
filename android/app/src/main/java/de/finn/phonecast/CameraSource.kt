package de.finn.phonecast

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.*
import android.hardware.display.DisplayManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.*
import android.view.Display
import android.view.Surface

/** One lens, one encoder and one private queue. All device callbacks run on the worker. */
internal class CameraSource(
    private val context: Context, private val call: CameraCall, private val lens: Lens,
    private val queue: CameraQueue, private val failed: () -> Unit
) {
    private val thread = HandlerThread("camera-avc").apply { start() }
    private val worker = Handler(thread.looper)
    @Volatile private var closed = false
    private var opening = false
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val started = SystemClock.elapsedRealtime()
    private var lastFrame = started

    init { worker.post { guarded { open() } } }

    private inline fun guarded(block: () -> Unit) {
        if (closed) return
        try { block() } catch (_: Exception) { fail() }
    }

    private fun fail() {
        if (!closed) { close(); failed() }
    }

    fun close() {
        closed = true
        queue.close()
        worker.post {
            runCatching { session?.close() }
            runCatching { device?.close() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { surface?.release() }
            // A late onOpened still needs a live looper to close its camera.
            if (!opening) thread.quitSafely()
        }
    }

    fun key() {
        worker.post { guarded {
            codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } }
    }

    private fun watchdog() {
        if (closed) return
        guarded {
            check(call.peer.isOpen && (SystemClock.elapsedRealtime() - started < 3000 || context.liveNotification()))
            check(SystemClock.elapsedRealtime() - lastFrame < 8_000)
            worker.postDelayed({ watchdog() }, 1000)
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun open() {
        watchdog()
        if (closed) return
        val cameras = context.getSystemService(CameraManager::class.java)
        val facing = if (lens == Lens.FRONT) CameraCharacteristics.LENS_FACING_FRONT
            else CameraCharacteristics.LENS_FACING_BACK
        val id = cameras.cameraIdList.first {
            cameras.getCameraCharacteristics(it)[CameraCharacteristics.LENS_FACING] == facing
        }
        val props = cameras.getCameraCharacteristics(id)
        val sensor = props[CameraCharacteristics.SENSOR_ORIENTATION]!!
        val fps = props[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]!!
            .filter { it.upper == 30 }.maxBy { it.lower }
        val map = props[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]!!
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val encoder = MediaCodec.createEncoderByType(mime)
        codec = encoder
        val caps = encoder.codecInfo.getCapabilitiesForType(mime).videoCapabilities!!
        val mode = checkNotNull(chooseCameraMode(map.getOutputSizes(MediaCodec::class.java).map {
            val duration = map.getOutputMinFrameDuration(MediaCodec::class.java, it)
            CameraMode(it.width, it.height, duration <= 33_334_000 &&
                caps.areSizeAndRateSupported(it.width, it.height, 30.0))
        }))
        val format = MediaFormat.createVideoFormat(mime, mode.width, mode.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 5_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        encoder.setCallback(output(mode, sensor), worker)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val target = encoder.createInputSurface()
        surface = target
        encoder.start()
        if (closed) return
        cameras.openCamera(id, object : CameraDevice.StateCallback() {
            private fun unavailable(camera: CameraDevice) {
                opening = false
                camera.close()
                if (closed) thread.quitSafely() else fail()
            }
            override fun onDisconnected(camera: CameraDevice) = unavailable(camera)
            override fun onError(camera: CameraDevice, error: Int) = unavailable(camera)
            override fun onOpened(camera: CameraDevice) {
                opening = false
                if (closed) { camera.close(); thread.quitSafely(); return }
                device = camera
                guarded {
                    camera.createCaptureSession(listOf(target), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigureFailed(s: CameraCaptureSession) = fail()
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (closed) { s.close(); return }
                            session = s
                            guarded {
                                val record = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                record.addTarget(target)
                                record.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
                                if (Build.VERSION.SDK_INT >= 31) record.set(CaptureRequest.SCALER_ROTATE_AND_CROP, CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)
                                s.setRepeatingRequest(record.build(), null, worker)
                            }
                        }
                    }, worker)
                }
            }
        }, worker)
        opening = true
    }

    private fun output(mode: CameraMode, sensor: Int) = object : MediaCodec.Callback() {
        private var config = ByteArray(0)
        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) = fail()
        override fun onInputBufferAvailable(c: MediaCodec, index: Int) {}
        override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) = guarded {
            config = format.getByteBuffer("csd-0")!!.duplicate().let { ByteArray(it.remaining()).also(it::get) } +
                format.getByteBuffer("csd-1")!!.duplicate().let { ByteArray(it.remaining()).also(it::get) }
        }

        override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) = guarded {
            try {
                check(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0)
                if (info.size == 0 || info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) return@guarded
                lastFrame = SystemClock.elapsedRealtime()
                val sync = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                val rotation = displays.getDisplay(Display.DEFAULT_DISPLAY).rotation * 90
                val turns = cameraRotation(sensor, rotation, lens) / 90
                if (call.peer.cameraFrame(queue, sync) {
                    check(info.size <= CameraWire.MAX_BYTES)
                    val bytes = ByteArray(info.size)
                    c.getOutputBuffer(index)!!.apply { position(info.offset); get(bytes) }
                    CameraWire.frame(call.id, mode, turns, sync, config, bytes)
                }) key()
            } finally { c.releaseOutputBuffer(index, false) }
        }
    }
}
