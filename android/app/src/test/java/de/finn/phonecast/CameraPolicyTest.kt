package de.finn.phonecast

import org.junit.Assert.*
import org.junit.Test

class CameraPolicyTest {
    private val hd = CameraMode(1280, 720, true)
    private val full = CameraMode(1920, 1080, true)
    private val client = Any()
    private val id = byteArrayOf(1,2,3,4,5,6,7,8)
    private val request = CameraRequest(client, Lens.BACK, id)
    private val session = CameraSession()

    @Test fun prefersFullHdAndCapsResolution() {
        assertEquals(full, chooseCameraMode(listOf(hd, CameraMode(3840, 2160, true), full)))
    }

    @Test fun prefersWideFallbackAndRejectsSlowModes() {
        val slow = full.copy(supports30Fps = false)
        val standard = CameraMode(1440, 1080, true)
        assertEquals(hd, chooseCameraMode(listOf(slow, standard, hd)))
        assertEquals(standard, chooseCameraMode(listOf(standard)))
        assertNull(chooseCameraMode(listOf(slow, hd.copy(width = 0))))
    }

    @Test fun handlesAllDisplayRotationsAndBothSensors() {
        val display = listOf(0, 90, 180, 270)
        assertEquals(listOf(90, 0, 270, 180), display.map { cameraRotation(90, it, Lens.BACK) })
        assertEquals(listOf(270, 0, 90, 180), display.map { cameraRotation(270, it, Lens.FRONT) })
        assertEquals(90, cameraRotation(0, 90, Lens.FRONT))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsRawSurfaceRotationConstant() {
        cameraRotation(90, 1, Lens.BACK)
    }

    @Test fun onlyLocalApprovalOfPendingRequestStartsSession() {
        session.phoneApproved(request)
        assertEquals(CameraState.Idle, session.state)
        session.request(request)
        session.switchLens(request, Lens.FRONT)
        session.phoneApproved(CameraRequest(client, Lens.BACK, id))
        assertEquals(CameraState.Pending(request), session.state)
        session.phoneApproved(request)
        assertEquals(CameraState.Active(request, Lens.BACK), session.state)
        session.switchLens(request, Lens.FRONT)
        assertEquals(CameraState.Active(request, Lens.FRONT), session.state)
        session.stop(request)
        session.phoneApproved(request)
        assertEquals(CameraState.Idle, session.state)
    }

    @Test fun disconnectInvalidatesConsentEvenForEqualClientNames() {
        val first = String(charArrayOf('A'))
        val second = String(charArrayOf('A'))
        val old = CameraRequest(first, Lens.FRONT, id)
        val fresh = CameraRequest(second, Lens.BACK, id)
        session.request(old)
        session.disconnected(first)
        session.request(fresh)
        session.phoneApproved(old)
        assertEquals(CameraState.Pending(fresh), session.state)
        session.phoneApproved(fresh)
        session.request(old)
        session.switchLens(old, Lens.FRONT)
        session.stop(old)
        session.disconnected(first)
        assertEquals(CameraState.Active(fresh, Lens.BACK), session.state)
        session.disconnected(second)
        assertEquals(CameraState.Idle, session.state)
    }

    @Test fun denialOrExpiryInvalidatesPendingTap() {
        session.request(request)
        session.stop(request)
        session.phoneApproved(request)
        assertEquals(CameraState.Idle, session.state)
    }
    @Test fun packetNeedsBothExactPeerAndRequestId() {
        assertTrue(request.matches(client, id.copyOf()))
        assertFalse(request.matches(Any(), id))
        assertFalse(request.matches(client, id.reversedArray()))
    }

    @Test fun busySessionRejectsAnotherPeerAndOldCommands() {
        val other = CameraRequest(Any(), Lens.FRONT, id)
        session.request(request)
        session.request(other)
        session.phoneApproved(other)
        assertEquals(CameraState.Pending(request), session.state)
        session.phoneApproved(request)
        session.stop(request)
        session.request(other)
        session.phoneApproved(other)
        session.disconnected(client)
        session.stop(request)
        assertEquals(CameraState.Active(other, Lens.FRONT), session.state)
    }

    @Test fun networkOrderAndDecoderPayload() {
        val cfg = byteArrayOf(0,0,1,103)
        val data = byteArrayOf(0,0,1,101)
        val header = id + byteArrayOf(7,-128,4,56,3)
        assertArrayEquals(header + byteArrayOf(1) + cfg + data,
            CameraWire.frame(id, full, 3, true, cfg, data))
        assertArrayEquals(header + byteArrayOf(0) + data,
            CameraWire.frame(id, full, 3, false, cfg, data))
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidTokenCannotShiftFrameFields() {
        CameraWire.frame(byteArrayOf(1), hd, 1, false, id, id)
    }

    @Test(expected = IllegalArgumentException::class)
    fun boundsIncludeConfig() {
        CameraWire.frame(id, hd, 1, true, id, ByteArray(CameraWire.MAX_BYTES))
    }

    @Test fun congestionClearsBacklogAndWaitsForSync() {
        val q = CameraQueue()
        assertFalse(q.offer(false, false) { error("needs IDR") })
        assertFalse(q.offer(true, false) { id })
        assertFalse(q.offer(false, false) { id })
        assertTrue(q.offer(false, false) { error("full") })
        assertNull(q.poll())
        assertFalse(q.offer(false, false) { error("still waiting") })
        assertFalse(q.offer(true, true) { error("file takes priority") })
        assertFalse(q.offer(true, false) { id })
        assertSame(id, q.poll())
        assertTrue(q.offer(false, true) { error("busy") })
        q.offer(true, false) { id }
        q.close()
        q.offer(true, false) { error("closed") }
        assertNull(q.poll())
    }
}
