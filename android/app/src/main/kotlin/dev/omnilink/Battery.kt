package dev.omnilink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import dev.omnilink.net.Link
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.BatteryStatus
import dev.omnilink.protocol.v1.batteryStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull

/**
 * Reports the phone's battery to every connected desktop: the current reading
 * after each `Hello`, then each change of percent or charging.
 *
 * The source is the sticky ACTION_BATTERY_CHANGED broadcast through a
 * context-registered receiver: it pushes changes (BatteryManager properties
 * would need polling) and is delivered while [LinkService] keeps the process
 * in the foreground, screen off included. Registering returns the current
 * value at once, so no separate sticky read is needed.
 */
class Battery(private val context: Context) {
    private val readings = MutableStateFlow<BatteryStatus?>(null)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            readings.value = intent.toBatteryStatus() ?: return
        }
    }

    fun start() {
        context.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.toBatteryStatus()
            ?.let { readings.value = it }
    }

    fun stop() = context.unregisterReceiver(receiver)

    fun reportOn(link: Link) = link.whileConnected { report(readings) { link.send(Types.BATTERY_STATUS, it) } }
}

/**
 * Sends the current reading, then each one that differs from the last
 * (StateFlow drops equal values). Runs once per session, so every new
 * session starts with a send.
 */
suspend fun report(readings: StateFlow<BatteryStatus?>, send: suspend (BatteryStatus) -> Unit) =
    readings.filterNotNull().collect { send(it) }

private fun Intent.toBatteryStatus(): BatteryStatus? = batteryStatus(
    getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
    getIntExtra(BatteryManager.EXTRA_SCALE, -1),
    getIntExtra(BatteryManager.EXTRA_STATUS, -1),
    getIntExtra(BatteryManager.EXTRA_PLUGGED, 0),
)

/** A reading from ACTION_BATTERY_CHANGED extras, or null if they are missing. */
fun batteryStatus(level: Int, scale: Int, status: Int, plugged: Int): BatteryStatus? {
    if (level < 0 || scale <= 0) return null
    return batteryStatus {
        percent = Math.round(level * 100f / scale).coerceIn(0, 100)
        // FULL says nothing about the plug, and the status can lag an unplug, so require both.
        charging = plugged != 0 &&
            (status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
    }
}
