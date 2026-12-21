package de.finn.phonecast

/** Candidates must already be supported by both Camera2 and the AVC Surface encoder. */
internal data class CameraMode(val width: Int, val height: Int, val supports30Fps: Boolean)

internal fun chooseCameraMode(modes: Iterable<CameraMode>): CameraMode? =
    modes.filter { it.supports30Fps && it.width in 1..1920 && it.height in 1..1080 }
        .maxWithOrNull(compareBy<CameraMode> { it.width * 9 == it.height * 16 }
            .thenBy { it.width * it.height }
            .thenBy { it.width })

internal enum class Lens { FRONT, BACK }

/** Clockwise correction for unmirrored encoder buffers, as in CameraX
 * CameraOrientationUtil.getRelativeImageRotation. Display rotation in degrees.
 */
internal fun cameraRotation(sensorDegrees: Int, displayDegrees: Int, lens: Lens): Int {
    require(sensorDegrees in 0..270 && sensorDegrees % 90 == 0)
    require(displayDegrees in 0..270 && displayDegrees % 90 == 0)
    val sign = if (lens == Lens.BACK) 1 else -1
    return (sensorDegrees - displayDegrees * sign + 360) % 360
}

/** Mint once locally per authenticated request. Identity distinguishes reconnects and retries. */
internal class CameraRequest(val client: Any, val lens: Lens, val id: ByteArray) {
    fun matches(peer: Any, packetId: ByteArray) = peer === client && id.contentEquals(packetId)
}

internal sealed interface CameraState {
    data object Idle : CameraState
    data class Pending(val request: CameraRequest) : CameraState
    data class Active(val request: CameraRequest, val lens: Lens) : CameraState
}

/** Serialize transitions with capture callbacks. Only Active may publish to request.client. */
internal class CameraSession {
    var state: CameraState = CameraState.Idle
        private set

    fun request(request: CameraRequest) {
        if (state == CameraState.Idle) state = CameraState.Pending(request)
    }

    /** Local approval only, after permissions and foreground notification are ready. */
    fun phoneApproved(request: CameraRequest) {
        if ((state as? CameraState.Pending)?.request === request)
            state = CameraState.Active(request, request.lens)
    }

    fun switchLens(request: CameraRequest, lens: Lens) {
        val active = state as? CameraState.Active ?: return
        if (active.request === request) state = active.copy(lens = lens)
    }

    private fun current() = when (val s = state) {
        CameraState.Idle -> null
        is CameraState.Pending -> s.request
        is CameraState.Active -> s.request
    }

    /** Also used for denial, expiry and capture failures. */
    fun stop(request: CameraRequest) {
        if (current() === request) state = CameraState.Idle
    }

    fun disconnected(client: Any) {
        if (current()?.client === client) state = CameraState.Idle
    }
}

// Hub payloads begin with the Mac's opaque 8-byte request ID. It correlates replies,
// never authorizes them. Each IDR includes SPS/PPS so a dropped frame needs no replay.
internal object CameraWire {
    const val START = 96
    const val STOP = 97
    const val FRAME = 98
    const val KEY = 99
    const val MAX_BYTES = 2 shl 20

    fun frame(id: ByteArray, mode: CameraMode, turns: Int, key: Boolean,
              config: ByteArray, data: ByteArray): ByteArray {
        require(id.size == 8 && turns in 0..3 && data.isNotEmpty())
        require(mode.width in 1..1920 && mode.height in 1..1080)
        val extra = if (key) config.size else 0
        require(extra <= MAX_BYTES && data.size <= MAX_BYTES - extra)
        return java.nio.ByteBuffer.allocate(14 + extra + data.size)
            .put(id).putShort(mode.width.toShort()).putShort(mode.height.toShort())
            .put(turns.toByte()).put(if (key) 1.toByte() else 0.toByte())
            .put(config, 0, extra).put(data).array()
    }
}

/** Single producer per lens. Hub writer consumes only after control and file queues. */
internal class CameraQueue {
    private val frames = java.util.concurrent.ArrayBlockingQueue<ByteArray>(2)
    private var waiting = true
    private var closed = false
    fun poll(): ByteArray? = frames.poll()

    @Synchronized fun close() {
        closed = true
        frames.clear()
    }

    /** True once per loss burst, asking the codec for a sync frame. */
    @Synchronized fun offer(key: Boolean, busy: Boolean, packet: () -> ByteArray): Boolean {
        if (closed || (waiting && !key)) return false
        if (busy || frames.remainingCapacity() == 0) {
            val request = !waiting
            waiting = true
            frames.clear()
            return request
        }
        frames.add(packet())
        waiting = false
        return false
    }
}
