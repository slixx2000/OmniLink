package dev.omnilink

import android.os.BatteryManager
import dev.omnilink.protocol.v1.BatteryStatus
import dev.omnilink.protocol.v1.batteryStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The battery feature without Android: what is sent per session, and how a reading is computed. */
class BatteryTest {
    private fun reading(percent: Int, charging: Boolean) = batteryStatus {
        this.percent = percent
        this.charging = charging
    }

    @Test
    fun sendsOnConnectAndOnlyOnChange() = runBlocking {
        val readings = MutableStateFlow<BatteryStatus?>(null)
        val sent = Channel<BatteryStatus>(Channel.UNLIMITED)
        suspend fun next() = withTimeout(5_000) { sent.receive() }
        suspend fun nothing() = assertNull(withTimeoutOrNull(200) { sent.receive() })

        // One session: nothing until there is a reading, then the reading.
        var session = launch(Dispatchers.Default) { report(readings) { sent.send(it) } }
        nothing()
        readings.value = reading(80, false)
        assertEquals(reading(80, false), next())

        // Another broadcast with the same percent and charging state sends nothing.
        readings.value = reading(80, false)
        nothing()
        readings.value = reading(80, true)
        assertEquals(reading(80, true), next())
        readings.value = reading(79, true)
        assertEquals(reading(79, true), next())
        session.cancelAndJoin()

        // A reconnect sends the unchanged value again.
        session = launch(Dispatchers.Default) { report(readings) { sent.send(it) } }
        assertEquals(reading(79, true), next())
        nothing()
        session.cancelAndJoin()
    }

    @Test
    fun computesReadings() {
        val charging = BatteryManager.BATTERY_STATUS_CHARGING
        val full = BatteryManager.BATTERY_STATUS_FULL
        val discharging = BatteryManager.BATTERY_STATUS_DISCHARGING
        val usb = BatteryManager.BATTERY_PLUGGED_USB
        assertEquals(reading(37, false), batteryStatus(37, 100, discharging, 0))
        assertEquals(reading(67, true), batteryStatus(2, 3, charging, usb)) // 66.7 rounds up
        assertEquals(reading(100, true), batteryStatus(100, 100, full, usb))
        // Unplugged: a lagging CHARGING or FULL status does not count.
        assertEquals(reading(100, false), batteryStatus(100, 100, full, 0))
        assertEquals(reading(50, false), batteryStatus(50, 100, charging, 0))
        assertEquals(reading(100, false), batteryStatus(120, 100, discharging, 0))
        assertNull(batteryStatus(-1, 100, discharging, 0))
        assertNull(batteryStatus(50, 0, discharging, 0))
    }
}
