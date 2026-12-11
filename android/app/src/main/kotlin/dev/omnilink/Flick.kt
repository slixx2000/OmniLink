package dev.omnilink

import android.content.Context
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.format.Formatter
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.omnilink.net.LinkState
import dev.omnilink.net.Outcome
import dev.omnilink.ui.Amber
import dev.omnilink.ui.BackButton
import dev.omnilink.ui.Chameleon
import dev.omnilink.ui.Coral
import dev.omnilink.ui.Cream
import dev.omnilink.ui.Dim
import dev.omnilink.ui.Ink
import dev.omnilink.ui.Mark
import dev.omnilink.ui.Meter
import dev.omnilink.ui.Mint
import dev.omnilink.ui.MintTint
import dev.omnilink.ui.Mood
import dev.omnilink.ui.OmniLinkTheme
import dev.omnilink.ui.Panel
import dev.omnilink.ui.Paper
import dev.omnilink.ui.SectionLabel
import dev.omnilink.ui.palette
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Feature 7.5, flick to send: the files as a stack of cards; flick the top one up off the screen and it goes to the
// computer as an ordinary file transfer (2.3), sideways or down to skip it.

/** What a released card does. */
enum class Release { SEND, SKIP, RETURN }

/** The gesture's decisions, in dp and dp/s with y growing downward; pure, so [FlickTest] runs them. */
object Flick {
    /** How far up a card must be dragged, or thrown, to go. */
    const val SEND_DP = 140f
    /** How far sideways or down, the same way, to be skipped. */
    const val SKIP_DP = 130f
    /** A release is judged where its velocity would carry it in this long (seconds), as iOS projects a fling. */
    const val PROJECT_S = 0.18f
    /** Below this a release is a drop, not a throw: the card flies along its offset instead of its velocity. */
    const val THROW_DPS = 400f
    /** A thrown card never leaves slower than this, so a slow drag past the line still flies. */
    const val MIN_SPEED_DPS = 2200f

    /** Send when the projected release is up and at most 45° off vertical, skip when far enough any other way. */
    fun release(dx: Float, dy: Float, vx: Float, vy: Float): Release {
        val x = dx + vx * PROJECT_S
        val y = dy + vy * PROJECT_S
        return when {
            -y >= SEND_DP && -y >= abs(x) -> Release.SEND
            abs(x) >= SKIP_DP || y >= SKIP_DP -> Release.SKIP
            else -> Release.RETURN
        }
    }

    /** How near a card dragged [dy] is to the computer, 0 to 1: the target glows with it. */
    fun nearness(dy: Float) = (-dy / SEND_DP).coerceIn(0f, 1f)

    /**
     * The unit direction a released card flies: along a throw, else along where it was dropped. A sent card bends
     * a third of the way toward straight up, the computer's side, and always goes up.
     */
    fun direction(dx: Float, dy: Float, vx: Float, vy: Float, send: Boolean): Pair<Float, Float> {
        var (x, y) = if (hypot(vx, vy) >= THROW_DPS) vx to vy else dx to dy
        if (hypot(x, y) == 0f) { x = 0f; y = if (send) -1f else 1f }
        var length = hypot(x, y)
        x /= length; y /= length
        if (send) {
            if (y > -0.3f) y = -0.3f
            x *= 2f / 3; y = y * 2f / 3 - 1f / 3
            length = hypot(x, y)
            x /= length; y /= length
        }
        return x to y
    }
}

/** The cards still to flick, top first, and what became of the rest. Pure ([FlickTest]). */
data class FlickStack<T>(val waiting: List<T>, val sent: List<T> = emptyList(), val skipped: List<T> = emptyList()) {
    val top get() = waiting.firstOrNull()
    val done get() = waiting.isEmpty()
    fun send() = if (done) this else copy(waiting = waiting.drop(1), sent = sent + waiting.first())
    fun skip() = if (done) this else copy(waiting = waiting.drop(1), skipped = skipped + waiting.first())
}

/** A card's file, as shown. */
data class FlickItem(val name: String, val size: Long, val type: String) {
    val visual get() = type.startsWith("image/") || type.startsWith("video/")
}

/** One card sent: its transfer (null while opening) or why it could not start. */
data class FlickSend(val index: Int, val name: String, val computer: String, val deviceId: String, val transferId: String? = null, val error: String? = null)

/**
 * The files picked or shared, held in app state ([OmniLinkApp.flick]) so they outlive a rotation and reach the
 * screen without going through the route string.
 */
class FlickSession(val uris: List<Uri>) {
    var stack by mutableStateOf(FlickStack(uris.indices.toList()))
    val items = mutableStateMapOf<Int, FlickItem>()
    val sends = mutableStateListOf<FlickSend>()
}

private class Flight(val index: Int, val from: Offset, val rotation: Float, val velocity: Offset, val send: Boolean)

private fun describe(context: Context, uri: Uri): FlickItem {
    val resolver = context.contentResolver
    val (name, size) = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) (it.getString(0) ?: "") to (if (it.isNull(1)) -1L else it.getLong(1)) else null
        }
    }.getOrNull() ?: ("" to -1L)
    return FlickItem(name.ifEmpty { uri.lastPathSegment ?: "file" }, size, runCatching { resolver.getType(uri) }.getOrNull().orEmpty())
}

private fun thumbnail(context: Context, uri: Uri): ImageBitmap? =
    runCatching { context.contentResolver.loadThumbnail(uri, Size(720, 720), null).asImageBitmap() }.getOrNull()

private fun View.buzz(api30: Int, fallback: Int) {
    performHapticFeedback(if (Build.VERSION.SDK_INT >= 30) api30 else fallback)
}

/**
 * The flick screen: the stack under a "→ computer" target that glows as the top card nears it. Drag the top card
 * anywhere in the stack's area; it follows, tilts and lifts. A release up past [Flick.SEND_DP] (or a throw that
 * would carry it there) sends it and it flies off with the throw's speed and angle; sideways or down skips it;
 * anything less springs back. While the computer is away a send springs back with a shake. Screen readers get
 * "Send to …" and "Skip" on the card, and two buttons do the same for everyone.
 */
@Composable
fun FlickScreen(app: OmniLinkApp, session: FlickSession, initial: String?, nav: @Composable () -> Unit, onDone: () -> Unit) {
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current.density
    val scope = rememberCoroutineScope()
    val paired by app.paired.collectAsState()
    val states by app.linkStates.collectAsState()
    val connected = paired.filter { states[it.id] is LinkState.Connected }
    var chosen by rememberSaveable { mutableStateOf(initial) }
    val computer = paired.find { it.id == chosen } ?: connected.firstOrNull() ?: paired.firstOrNull()
    if (computer == null) {
        LaunchedEffect(Unit) { onDone() }
        return
    }
    val reachable = states[computer.id] is LinkState.Connected
    val still = remember { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }
    val stack = session.stack

    LaunchedEffect(session) {
        withContext(Dispatchers.IO) {
            session.uris.forEachIndexed { i, uri -> if (i !in session.items) session.items[i] = describe(context, uri) }
        }
    }
    val flights = remember { mutableStateListOf<Flight>() }
    // Thumbnails only for the cards on screen: a share of a hundred photos would not fit in memory.
    val thumbs = remember { mutableStateMapOf<Int, ImageBitmap>() }
    val visible = stack.waiting.take(3)
    LaunchedEffect(visible) {
        thumbs.keys.retainAll((visible + flights.map { it.index }).toSet())
        withContext(Dispatchers.IO) {
            for (i in visible) if (i !in thumbs) thumbnail(context, session.uris[i])?.let { thumbs[i] = it }
        }
    }

    val offset = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    // The card the offset belongs to: cleared the moment a card leaves, so the next one starts in place.
    var held by remember { mutableStateOf<Int?>(null) }
    val lift by animateFloatAsState(if (held != null) 1f else 0f, spring(stiffness = Spring.StiffnessMediumLow), label = "lift")
    val pulse = remember { Animatable(0f) }
    var awayAt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(awayAt) {
        if (awayAt != 0L) {
            delay(2600)
            awayAt = 0L
        }
    }
    val near = if (held != null) Flick.nearness(offset.value.y / density) else 0f

    val current by rememberUpdatedState(computer)
    val canSend by rememberUpdatedState(reachable)
    fun start(index: Int) {
        val c = current
        session.sends += FlickSend(index, session.items[index]?.name ?: "file", c.name, c.id)
        thread {
            val result = runCatching { app.files.sendTo(session.uris[index], c.id) }
            val at = session.sends.indexOfFirst { it.index == index }
            if (at >= 0) session.sends[at] = session.sends[at].copy(
                transferId = result.getOrNull(),
                error = result.exceptionOrNull()?.let { it.message ?: "cannot read it" },
            )
        }
    }
    fun leave(send: Boolean, velocity: Offset) {
        val index = session.stack.top ?: return
        val from = if (held == index) offset.value else Offset.Zero
        held = null
        if (send) {
            view.buzz(HapticFeedbackConstants.CONFIRM, HapticFeedbackConstants.VIRTUAL_KEY)
            start(index)
            if (!still) scope.launch { pulse.snapTo(1f); pulse.animateTo(0f, tween(900)) }
        }
        session.stack = if (send) session.stack.send() else session.stack.skip()
        if (!still) flights += Flight(index, from, from.x / density / 18f, velocity, send)
    }
    fun refuse(velocity: Offset) {
        view.buzz(HapticFeedbackConstants.REJECT, HapticFeedbackConstants.LONG_PRESS)
        awayAt = System.currentTimeMillis()
        val index = session.stack.top ?: return
        if (still) { held = null; return }
        held = index
        scope.launch {
            offset.animateTo(Offset.Zero, spring(0.6f, Spring.StiffnessMedium), velocity)
            val s = 14f * density
            offset.animateTo(Offset.Zero, keyframes {
                durationMillis = 380
                Offset(s, 0f) at 60
                Offset(-s * 0.8f, 0f) at 140
                Offset(s * 0.5f, 0f) at 220
                Offset(-s * 0.2f, 0f) at 300
            })
            if (held == index) held = null
        }
    }
    fun release(velocity: Offset) {
        val o = offset.value
        when (Flick.release(o.x / density, o.y / density, velocity.x / density, velocity.y / density)) {
            Release.SEND -> if (canSend) leave(true, velocity) else refuse(velocity)
            Release.SKIP -> leave(false, velocity)
            Release.RETURN -> scope.launch {
                val index = held
                offset.animateTo(Offset.Zero, spring(0.55f, Spring.StiffnessMediumLow), velocity)
                if (held == index) held = null
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            nav()
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                Target(computer.name, reachable, max(near, pulse.value), connected.size > 1, connected) { chosen = it }
            }
            Spacer(Modifier.width(48.dp))
        }
        Text(
            when {
                awayAt != 0L -> "${computer.name} is away · the card stays here"
                stack.done -> ""
                else -> "flick up to send · sideways to skip"
            },
            Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
            color = if (awayAt != 0L) Amber else Dim,
            style = MaterialTheme.typography.labelMedium,
            textAlign = TextAlign.Center,
        )
        BoxWithConstraints(
            Modifier.weight(1f).fillMaxWidth().pointerInput(Unit) {
                val tracker = VelocityTracker()
                var ticked = false
                detectDragGestures(
                    onDragStart = {
                        tracker.resetTracking()
                        ticked = false
                        val top = session.stack.top
                        if (top != null) {
                            if (held != top) scope.launch { offset.snapTo(Offset.Zero) }
                            held = top
                        }
                    },
                    onDragEnd = { if (held != null) release(tracker.calculateVelocity().let { Offset(it.x, it.y) }) },
                    onDragCancel = { if (held != null) release(Offset.Zero) },
                ) { change, amount ->
                    change.consume()
                    tracker.addPosition(change.uptimeMillis, change.position)
                    if (held == null) return@detectDragGestures
                    val next = offset.value + amount
                    // A tick as the card crosses the line: let go now and it goes.
                    val over = Flick.nearness(next.y / density) >= 1f
                    if (over && !ticked) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    ticked = over
                    scope.launch { offset.snapTo(next) }
                }
            },
            contentAlignment = Alignment.Center,
        ) {
            val travel = hypot(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat()) * 1.3f
            val card = Modifier.fillMaxWidth(0.74f).widthIn(max = 300.dp).aspectRatio(0.8f)
            if (stack.done && flights.isEmpty()) {
                Done(session, computer.name, onDone)
            }
            visible.asReversed().forEach { i ->
                key(i) {
                    val depth = visible.indexOf(i)
                    val base by animateFloatAsState(depth.toFloat(), spring(0.7f, Spring.StiffnessMediumLow), label = "depth")
                    // The cards behind rise a little as the top one nears the computer.
                    val d = if (depth == 0) base else base - near * 0.4f
                    val o = if (held == i) offset.value else Offset.Zero
                    val item = session.items[i]
                    val semantics = if (depth != 0) Modifier.clearAndSetSemantics {} else Modifier.semantics {
                        contentDescription = item?.let { "${it.name}${sizeText(context, it.size)}" } ?: "file"
                        customActions = listOf(
                            CustomAccessibilityAction("Send to ${computer.name}") { if (reachable) leave(true, Offset.Zero) else refuse(Offset.Zero); true },
                            CustomAccessibilityAction("Skip") { leave(false, Offset.Zero); true },
                        )
                    }
                    CardFace(
                        item, thumbs[i],
                        card.then(semantics).graphicsLayer {
                            translationX = o.x
                            translationY = o.y + d * 14.dp.toPx()
                            rotationZ = o.x / density / 18f
                            val l = if (depth == 0) lift else 0f
                            scaleX = (1f - 0.06f * d) * (1f + 0.03f * l)
                            scaleY = scaleX
                            alpha = (1f - 0.3f * d).coerceIn(0f, 1f)
                            shadowElevation = (2f + 22f * l) * density
                            shape = RoundedCornerShape(24.dp)
                            clip = true
                        },
                    )
                }
            }
            flights.forEach { flight -> key("flight", flight) { Flying(flight, session.items[flight.index], thumbs[flight.index], card, travel, density) { flights.remove(flight) } } }
        }
        if (!stack.done) Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.Center) {
            TextButton(onClick = { leave(false, Offset.Zero) }) { Text("skip", color = Dim) }
            Spacer(Modifier.width(16.dp))
            OutlinedButton(onClick = { if (reachable) leave(true, Offset.Zero) else refuse(Offset.Zero) }, shape = MaterialTheme.shapes.small) {
                Text("send ↑")
            }
        }
        Sent(app, session)
    }
}

/** "→ ◆ computer" at the top edge: glows with [glow]; a tap picks another connected computer when there are several. */
@Composable
private fun Target(name: String, reachable: Boolean, glow: Float, choose: Boolean, connected: List<PairedDevice>, onChoose: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier
                .clip(RoundedCornerShape(50))
                .background(lerp(Panel, MintTint, glow))
                .border(1.dp, Mint.copy(alpha = glow), RoundedCornerShape(50))
                .then(if (choose) Modifier.clickable { open = true } else Modifier)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .graphicsLayer { alpha = if (reachable) 1f else 0.6f },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("→", color = Mint, style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.width(8.dp))
            Mark(Modifier.size(26.dp, 20.dp).graphicsLayer { scaleX = 1f + 0.25f * glow; scaleY = scaleX })
            Spacer(Modifier.width(8.dp))
            Text(
                if (reachable) name else "$name · away",
                color = lerp(Paper, Mint, glow),
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (choose) Text(" ▾", color = Dim, style = MaterialTheme.typography.titleSmall)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            connected.forEach { device ->
                DropdownMenuItem(text = { Text(device.name) }, onClick = { open = false; onChoose(device.id) })
            }
        }
    }
}

/** A photo card shows the picture, a file card a large icon; both carry the name and size. */
@Composable
private fun CardFace(item: FlickItem?, thumb: ImageBitmap?, modifier: Modifier) {
    val context = LocalContext.current
    Box(modifier.background(Panel)) {
        if (thumb != null) {
            Image(thumb, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            Column(
                Modifier.align(Alignment.BottomStart).fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Ink.copy(alpha = 0.85f))))
                    .padding(start = 16.dp, end = 16.dp, top = 28.dp, bottom = 14.dp),
            ) {
                Text(item?.name.orEmpty(), color = Paper, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(item?.let { sizeText(context, it.size).removePrefix(", ") }.orEmpty(), color = Dim, style = MaterialTheme.typography.labelMedium)
            }
        } else {
            Column(
                Modifier.fillMaxSize().padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(painterResource(if (item?.visual == true) R.drawable.ic_photos else R.drawable.ic_files), null, Modifier.size(72.dp), tint = Cream)
                Spacer(Modifier.size(20.dp))
                Text(item?.name.orEmpty(), color = Paper, style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                Text(item?.let { sizeText(context, it.size).removePrefix(", ") }.orEmpty(), color = Dim, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

private fun sizeText(context: Context, size: Long) = if (size < 0) "" else ", " + Formatter.formatShortFileSize(context, size)

/**
 * A card that has left: it keeps the release's speed and angle until it is off screen ([Flick.direction]); a slow
 * release speeds up as it goes, as if pulled. A sent card shrinks toward the far computer.
 */
@Composable
private fun Flying(flight: Flight, item: FlickItem?, thumb: ImageBitmap?, card: Modifier, travel: Float, density: Float, onGone: () -> Unit) {
    val position = remember { Animatable(flight.from, Offset.VectorConverter) }
    val progress = remember { Animatable(0f) }
    LaunchedEffect(flight) {
        val v = flight.velocity / density
        val (x, y) = Flick.direction(flight.from.x / density, flight.from.y / density, v.x, v.y, flight.send)
        val speed = max(hypot(v.x, v.y), Flick.MIN_SPEED_DPS) * density
        val thrown = hypot(v.x, v.y) >= Flick.MIN_SPEED_DPS
        val ms = (travel / speed * 1000).toInt().coerceIn(160, 520)
        val easing = if (thrown) LinearEasing else FastOutLinearInEasing
        launch { progress.animateTo(1f, tween(ms, easing = easing)) }
        position.animateTo(flight.from + Offset(x, y) * travel, tween(ms, easing = easing))
        onGone()
    }
    val p = progress.value
    CardFace(
        item, thumb,
        card.clearAndSetSemantics {}.graphicsLayer {
            translationX = position.value.x
            translationY = position.value.y
            rotationZ = flight.rotation + p * (if (flight.velocity.x >= 0) 14f else -14f)
            val s = if (flight.send) 1.03f - 0.45f * p else 1f
            scaleX = s
            scaleY = s
            alpha = 1f - p * p
            shadowElevation = 24f * density
            shape = RoundedCornerShape(24.dp)
            clip = true
        },
    )
}

@Composable
private fun Done(session: FlickSession, computer: String, onDone: () -> Unit) {
    val count = session.sends.size
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Chameleon(if (count > 0) Mood.FOUND else Mood.IDLE)
        Text(
            when (count) {
                0 -> "Nothing sent."
                1 -> "1 file flicked to $computer."
                else -> "$count files flicked to $computer."
            },
            color = Paper,
            style = MaterialTheme.typography.titleSmall,
        )
        OutlinedButton(onClick = onDone, shape = MaterialTheme.shapes.small) { Text("done") }
    }
}

/** Each sent card, newest first: progress on the tongue, then the result in words. */
@Composable
private fun Sent(app: OmniLinkApp, session: FlickSession) {
    if (session.sends.isEmpty()) return
    val context = LocalContext.current
    val active by app.files.active.collectAsState()
    val ended by app.files.ended.collectAsState()
    val tongue by app.tongueMeters.collectAsState()
    Column(Modifier.fillMaxWidth().heightIn(max = 200.dp).padding(horizontal = 20.dp).verticalScroll(rememberScrollState())) {
        SectionLabel("sent")
        session.sends.asReversed().forEach { s ->
            val key = "${s.deviceId}/${s.transferId}"
            val running = active[key]?.progress
            val outcome = ended[key]?.outcome
            val (detail, color) = when {
                s.error != null -> "could not send: ${s.error}" to Coral
                running != null && (running.size > 0 || running.bytes > 0) -> progressText(context, running) to Dim
                outcome == Outcome.Sent -> "on ${s.computer}" to Mint
                outcome is Outcome.Failed -> "could not send: ${outcome.reason}" to Coral
                outcome == Outcome.Cancelled -> "cancelled" to Dim
                else -> "preparing…" to Dim
            }
            Column(Modifier.padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(s.name, color = Paper, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(detail, color = color, style = MaterialTheme.typography.labelMedium, maxLines = 2)
                    }
                    if (running != null) TextButton(onClick = { app.files.cancel(s.deviceId, s.transferId!!) }) { Text("cancel") }
                }
                if (s.error == null && outcome == null) Meter(running?.takeIf { it.size > 0 }?.let { permille(it) / 1000f }, tongue)
            }
        }
    }
}

/**
 * The share target "Flick to computer": hosts the flick screen itself, because the read grant on shared files
 * lives as long as the activity that received them. Only other apps' content URIs ([shareable]). It asks nothing
 * first ([confirmShare]'s job elsewhere): nothing goes without the user's own flick or Send on a card showing the file.
 */
class FlickActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(SystemBarStyle.dark(AndroidColor.TRANSPARENT), SystemBarStyle.dark(AndroidColor.TRANSPARENT))
        super.onCreate(savedInstanceState)
        val app = application as OmniLinkApp
        val uris = sharedUris(intent).filter { shareable(it.scheme, it.authority, packageName) }
        if (uris.isEmpty() || app.paired.value.isEmpty()) {
            if (uris.isNotEmpty()) app.toast("Pair a computer first")
            return finish()
        }
        val session = app.flick?.takeIf { savedInstanceState != null && it.uris == uris } ?: FlickSession(uris).also { app.flick = it }
        setContent {
            val light = palette.light
            LaunchedEffect(light) {
                val bars = if (light) SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT) else SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                enableEdgeToEdge(bars, bars)
            }
            OmniLinkTheme {
                Surface(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
                        Box(Modifier.widthIn(max = 640.dp).fillMaxSize()) {
                            FlickScreen(app, session, null, { BackButton { finish() } }) { finish() }
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (application as OmniLinkApp).ensureService()
    }
}
