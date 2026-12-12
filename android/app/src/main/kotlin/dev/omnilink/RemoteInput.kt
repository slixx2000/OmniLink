package dev.omnilink

import android.util.Log
import android.view.KeyEvent
import dev.omnilink.net.Link
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.MouseButton
import dev.omnilink.protocol.v1.PresentationKey
import dev.omnilink.protocol.v1.RemoteInputState
import dev.omnilink.protocol.v1.pointerButton
import dev.omnilink.protocol.v1.pointerMotion
import dev.omnilink.protocol.v1.pointerScroll
import dev.omnilink.protocol.v1.remoteInput
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.hypot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import dev.omnilink.protocol.v1.RemoteInput as InputEvent

/**
 * Remote touchpad and presentation remote (feature 3.8). The computer decides
 * whether this phone may control it ("Allow remote input" there, off by
 * default, and never while it is locked) and says so in RemoteInputState after
 * every Hello and on each change; the phone keeps the latest per computer and
 * sends RemoteInput only while it says allowed. So the phone has no switch.
 */
class RemoteInput(private val app: OmniLinkApp) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // ponytail: like Media, entries of unpaired devices stay until the process ends.
    private val links = ConcurrentHashMap<String, Link>()
    private val _states = MutableStateFlow<Map<String, RemoteInputState>>(emptyMap())
    /** The latest RemoteInputState of each connected computer. */
    val states: StateFlow<Map<String, RemoteInputState>> = _states
    /** One queue for every computer, so events reach each in the order they happened. */
    private val outbox = Channel<Pair<String, InputEvent>>(Channel.UNLIMITED)

    init {
        scope.launch {
            for ((deviceId, event) in outbox) {
                if (!allowed(deviceId)) continue
                try {
                    links[deviceId]?.send(Types.REMOTE_INPUT, event)
                } catch (e: IOException) {
                    Log.w("OmniLink", "remote input to $deviceId failed", e)
                }
            }
        }
    }

    fun attach(deviceId: String, link: Link) {
        links[deviceId] = link
        // Only a state from this session counts: forget it when the session ends.
        link.whileConnected {
            try {
                awaitCancellation()
            } finally {
                _states.update { it - deviceId }
            }
        }
        link.on(Types.REMOTE_INPUT_STATE) { envelope ->
            val state = RemoteInputState.parseFrom(envelope.payload)
            _states.update { it + (deviceId to state) }
        }
    }

    fun allowed(deviceId: String) = _states.value[deviceId]?.allowed == true

    /** Queues [events] for [deviceId]; dropped unless it currently allows remote input. */
    fun send(deviceId: String, events: List<InputEvent>) {
        if (!allowed(deviceId)) return
        events.forEach { outbox.trySend(deviceId to it) }
    }

    fun key(deviceId: String, key: PresentationKey) = send(deviceId, listOf(keyEvent(key)))
}

/**
 * Why the phone may not control a computer now, as the screens say it, or null when it may.
 * The computer's reason is shown as it is, except the three it is expected to send.
 */
fun inputBlocked(state: RemoteInputState?, connected: Boolean): String? = when {
    !connected -> "Not connected."
    state == null -> "This computer's OmniLink has no remote input."
    state.allowed -> null
    else -> when (state.reason) {
        "", "off" -> "Turn on Allow remote input for this phone on the computer."
        "locked" -> "The computer is locked."
        "unsupported" -> "Remote input is not supported on this desktop."
        else -> state.reason
    }
}

/** While the presentation remote is in front: volume down = next slide, volume up = previous. */
fun volumeKey(keyCode: Int): PresentationKey? = when (keyCode) {
    KeyEvent.KEYCODE_VOLUME_DOWN -> PresentationKey.PRESENTATION_KEY_NEXT
    KeyEvent.KEYCODE_VOLUME_UP -> PresentationKey.PRESENTATION_KEY_PREVIOUS
    else -> null
}

fun keyEvent(key: PresentationKey): InputEvent = remoteInput { this.key = key }

fun buttonEvent(button: MouseButton, pressed: Boolean): InputEvent =
    remoteInput { this.button = pointerButton { this.button = button; this.pressed = pressed } }

private fun click(button: MouseButton) = listOf(buttonEvent(button, true), buttonEvent(button, false))

// Calibration knobs, in dp and ms. Pointer motion is finger dp times the gain, in the desktop's logical pixels.
/** Movement under this is still a tap (Android's own touch slop). */
const val TOUCH_SLOP = 8f
/** A tap is lifted within this. */
const val TAP_MS = 250L
/** A second touch this soon after a tap, near it, may become a drag. */
const val DOUBLE_TAP_MS = 300L
const val DOUBLE_TAP_SLOP = 48f
/** Gain at rest; it grows with finger speed (dp/ms) up to MAX_GAIN. */
const val BASE_GAIN = 1.4f
const val ACCELERATION = 1.2f
const val MAX_GAIN = 6f
const val SCROLL_GAIN = 1.5f

/** Pointer gain for a finger moving at [speed] dp/ms: precise when slow, fast across the screen when quick. */
fun gain(speed: Float) = (BASE_GAIN * (1 + ACCELERATION * speed)).coerceAtMost(MAX_GAIN)

/**
 * Touchpad gestures to RemoteInput events, without Android: positions in dp, times in ms.
 *
 * - One finger moves the pointer (relative, accelerated) once it has moved past [TOUCH_SLOP].
 * - A tap (no movement, lifted within [TAP_MS]) is a left click.
 * - Two fingers that do not move, lifted within [TAP_MS], are a right click; moving them scrolls the way
 *   the fingers go (content follows them, as on the phone's own screens).
 * - A touch within [DOUBLE_TAP_MS] of a tap, near it, that then moves presses the left button and drags until
 *   lifted; lifted without moving it is another click (so tap-tap is a double click).
 * - Feature 7.3: two fingers whose spread changes more than their centre moves pinch instead of scrolling
 *   ([isPinch], sent as one gesture on lift, [pinchName]); three or four fingers send no pointer events at all
 *   and are one swipe on lift ([swipeName]), measured from when the last finger landed.
 *
 * Motion is not throttled here; [Coalescer] does that. One instance per surface, not thread-safe.
 */
class Gestures {
    private class Point(var x: Float, var y: Float)

    private val fingers = LinkedHashMap<Long, Point>()
    private var primary = 0L
    private var most = 0
    private var moved = false
    private var startAt = 0L
    private val start = Point(0f, 0f)
    private val last = Point(0f, 0f)
    private var lastAt = 0L
    /** After a tap: when and where, for a following double-tap. */
    private var tapAt: Long? = null
    private val tap = Point(0f, 0f)
    /** This touch followed a tap: moving it drags. */
    private var armed = false
    /** The left button is held for a drag. */
    private var pressed = false
    /** Two fingers: their spread when the second landed and now, and whether the move is a pinch. */
    private var spread0 = 0f
    private var spreadNow = 0f
    private var pinching = false

    fun down(id: Long, x: Float, y: Float, t: Long): List<InputEvent> {
        if (pressed) return emptyList() // dragging: other fingers are ignored
        if (fingers.isEmpty()) {
            primary = id
            most = 0
            moved = false
            pinching = false
            startAt = t
            start.x = x; start.y = y
            last.x = x; last.y = y
            lastAt = t
            val since = tapAt
            armed = since != null && t - since <= DOUBLE_TAP_MS && hypot(x - tap.x, y - tap.y) <= DOUBLE_TAP_SLOP
            tapAt = null
        }
        fingers[id] = Point(x, y)
        most = maxOf(most, fingers.size)
        if (fingers.size >= 2 && fingers.size == most) {
            // Now a two-finger gesture (or a swipe): measure from the fingers' centre.
            armed = false
            moved = false
            pinching = false
            centre(start)
            if (fingers.size == 2) spread0 = spread().also { spreadNow = it }
        }
        // A finger more moves the centre, not the content.
        if (fingers.size >= 2) centre(last)
        return emptyList()
    }

    fun move(id: Long, x: Float, y: Float, t: Long): List<InputEvent> {
        val finger = fingers[id] ?: return emptyList()
        finger.x = x; finger.y = y
        if (most >= 3) {
            // A swipe: follow the centre only while every finger is down, so lifting one does not move it.
            if (fingers.size == most) centre(last)
            return emptyList()
        }
        if (most >= 2) {
            // Until every finger lifts the gesture stays a two-finger one, even after one lifts.
            if (fingers.size < 2) return emptyList()
            val c = Point(0f, 0f).also(::centre)
            if (!moved) {
                val shift = hypot(c.x - start.x, c.y - start.y)
                val change = spread() - spread0
                if (shift <= TOUCH_SLOP && abs(change) <= TOUCH_SLOP) return emptyList()
                moved = true
                pinching = isPinch(change, shift)
            }
            if (pinching) {
                spreadNow = spread()
                return emptyList()
            }
            val dx = c.x - last.x
            val dy = c.y - last.y
            last.x = c.x; last.y = c.y
            return listOf(remoteInput { scroll = pointerScroll { this.dx = -dx * SCROLL_GAIN; this.dy = -dy * SCROLL_GAIN } })
        }
        if (id != primary) return emptyList()
        val out = mutableListOf<InputEvent>()
        if (!moved) {
            if (hypot(x - start.x, y - start.y) <= TOUCH_SLOP) return emptyList()
            moved = true
            if (armed) {
                pressed = true
                out += buttonEvent(MouseButton.MOUSE_BUTTON_LEFT, true)
            }
        }
        val dx = x - last.x
        val dy = y - last.y
        val g = gain(hypot(dx, dy) / maxOf(1L, t - lastAt))
        last.x = x; last.y = y
        lastAt = t
        out += remoteInput { motion = pointerMotion { this.dx = dx * g; this.dy = dy * g } }
        return out
    }

    fun up(id: Long, t: Long): List<InputEvent> {
        if (fingers.remove(id) == null) return emptyList()
        if (fingers.isNotEmpty()) return emptyList()
        val quick = t - startAt <= TAP_MS
        return when {
            pressed -> {
                pressed = false
                listOf(buttonEvent(MouseButton.MOUSE_BUTTON_LEFT, false))
            }
            most >= 3 -> listOfNotNull(swipeName(most, last.x - start.x, last.y - start.y)?.let(::gestureEvent))
            pinching -> listOfNotNull(pinchName(spreadNow - spread0)?.let(::gestureEvent))
            most >= 2 -> if (!moved && quick) click(MouseButton.MOUSE_BUTTON_RIGHT) else emptyList()
            !moved && (quick || armed) -> {
                tapAt = t
                tap.x = start.x; tap.y = start.y
                click(MouseButton.MOUSE_BUTTON_LEFT)
            }
            else -> emptyList()
        }
    }

    /** The touch was cancelled or the surface went away: release a held button. */
    fun cancel(): List<InputEvent> {
        fingers.clear()
        tapAt = null
        armed = false
        if (!pressed) return emptyList()
        pressed = false
        return listOf(buttonEvent(MouseButton.MOUSE_BUTTON_LEFT, false))
    }

    private fun spread(): Float {
        val (a, b) = fingers.values.take(2)
        return hypot(a.x - b.x, a.y - b.y)
    }

    private fun centre(into: Point) {
        into.x = fingers.values.sumOf { it.x.toDouble() }.toFloat() / fingers.size
        into.y = fingers.values.sumOf { it.y.toDouble() }.toFloat() / fingers.size
    }
}

/**
 * Sums motion and scroll until [take], which the touchpad calls about 60 times a second, so the
 * computer gets at most that many of each however fast the touch screen reports. Anything else
 * (buttons, keys) goes out at once, after the motion before it, so a click lands where the pointer went.
 */
class Coalescer {
    private var mx = 0f
    private var my = 0f
    private var sx = 0f
    private var sy = 0f

    /** What to send now for [event]: nothing for motion or scroll, else what was pending and then [event]. */
    fun add(event: InputEvent): List<InputEvent> = when (event.eventCase) {
        InputEvent.EventCase.MOTION -> { mx += event.motion.dx; my += event.motion.dy; emptyList() }
        InputEvent.EventCase.SCROLL -> { sx += event.scroll.dx; sy += event.scroll.dy; emptyList() }
        else -> take() + event
    }

    fun take(): List<InputEvent> {
        val out = mutableListOf<InputEvent>()
        if (mx != 0f || my != 0f) {
            val dx = mx; val dy = my
            out += remoteInput { motion = pointerMotion { this.dx = dx; this.dy = dy } }
        }
        if (sx != 0f || sy != 0f) {
            val dx = sx; val dy = sy
            out += remoteInput { scroll = pointerScroll { this.dx = dx; this.dy = dy } }
        }
        mx = 0f; my = 0f; sx = 0f; sy = 0f
        return out
    }
}
