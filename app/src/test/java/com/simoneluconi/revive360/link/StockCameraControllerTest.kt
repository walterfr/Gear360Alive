package com.simoneluconi.revive360.link

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StockCameraControllerTest {

    @Test
    fun initialCameraState() {
        val state = StockCameraState()
        assertEquals(StockMode.IOS, state.mode)
        assertEquals(WifiLayerState.Disconnected, state.wifi)
        assertEquals(CameraHealthState.Unknown, state.health)
        assertEquals(SessionLayerState.Idle, state.session)
    }

    @Test
    fun stateCopyAndLayerTransitions() {
        var state = StockCameraState()

        // Transition 1: Wi-Fi connecting
        state = state.copy(wifi = WifiLayerState.Connecting)
        assertEquals(WifiLayerState.Connecting, state.wifi)

        // Transition 2: Wi-Fi connected
        state = state.copy(wifi = WifiLayerState.Connected(host = "192.168.43.1", frequencyMhz = 2412, linkMbps = 72))
        assertTrue(state.wifi is WifiLayerState.Connected)
        val connectedWifi = state.wifi as WifiLayerState.Connected
        assertEquals("192.168.43.1", connectedWifi.host)
        assertEquals(2412, connectedWifi.frequencyMhz)
        assertEquals(72, connectedWifi.linkMbps)

        // Transition 3: Session live preview
        state = state.copy(session = SessionLayerState.LivePreview)
        assertEquals(SessionLayerState.LivePreview, state.session)

        // Transition 4: back to idle (no countdown: the session is kept, the Wi-Fi stays)
        state = state.copy(session = SessionLayerState.Idle)
        assertEquals(SessionLayerState.Idle, state.session)

        // Transition 5: Wi-Fi lost
        val lostTime = 1700000000000L
        state = state.copy(wifi = WifiLayerState.Lost(lostTime), lastDropReason = "Wi-Fi lost")
        assertEquals(lostTime, (state.wifi as WifiLayerState.Lost).atMillis)
        assertEquals("Wi-Fi lost", state.lastDropReason)
    }

    @Test
    fun parseAutoPowerOffMinutesCases() {
        assertEquals(15, StockCameraController.parseAutoPowerOffMinutes("15min"))
        assertEquals(15, StockCameraController.parseAutoPowerOffMinutes("15 Min"))
        assertEquals(5, StockCameraController.parseAutoPowerOffMinutes("5min"))
        assertEquals(3, StockCameraController.parseAutoPowerOffMinutes("3min"))
        assertEquals(1, StockCameraController.parseAutoPowerOffMinutes("1min"))
        assertNull(StockCameraController.parseAutoPowerOffMinutes("Off"))
        assertNull(StockCameraController.parseAutoPowerOffMinutes("None"))
        assertNull(StockCameraController.parseAutoPowerOffMinutes(null))
        assertNull(StockCameraController.parseAutoPowerOffMinutes(""))
        assertNull(StockCameraController.parseAutoPowerOffMinutes("0min"))
        assertNull(StockCameraController.parseAutoPowerOffMinutes("invalid"))
    }

    @Test
    fun autoPowerOffMinutesRemainingCases() {
        val connectedAt = 1_000_000L
        assertEquals(15, StockCameraController.autoPowerOffMinutesRemaining(connectedAt, "15min", connectedAt))
        assertEquals(
            2,
            StockCameraController.autoPowerOffMinutesRemaining(connectedAt, "15min", connectedAt + 13 * 60_000L)
        )
        assertEquals(
            0,
            StockCameraController.autoPowerOffMinutesRemaining(connectedAt, "15min", connectedAt + 16 * 60_000L)
        )
        assertEquals(
            0,
            StockCameraController.autoPowerOffMinutesRemaining(connectedAt, "15min", connectedAt + 15 * 60_000L + 1_000L)
        )
        assertNull(StockCameraController.autoPowerOffMinutesRemaining(connectedAt, "Off", connectedAt))
        assertNull(StockCameraController.autoPowerOffMinutesRemaining(null, "15min", connectedAt))
    }
}
