package dev.omnilink

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.omnilink.net.Link
import dev.omnilink.net.LinkState
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.ComputerScreen
import dev.omnilink.protocol.v1.Error
import dev.omnilink.protocol.v1.ErrorCode
import dev.omnilink.protocol.v1.Screens
import dev.omnilink.protocol.v1.screensRequest
import dev.omnilink.ui.Amber
import dev.omnilink.ui.BackButton
import dev.omnilink.ui.Card
import dev.omnilink.ui.Chameleon
import dev.omnilink.ui.Dim
import dev.omnilink.ui.Ink
import dev.omnilink.ui.Line
import dev.omnilink.ui.Mint
import dev.omnilink.ui.Mood
import dev.omnilink.ui.Panel
import dev.omnilink.ui.SectionLabel
import dev.omnilink.ui.TopBar
import dev.omnilink.ui.dots
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The computer answered with an Error: [unsupported] when it is too old to know the request. */
class ScreensRefused(val unsupported: Boolean, message: String) : IOException(message)

/**
 * The computer's screens (feature 7.7): asks for its monitors and a picture of each. The computer decides whether
 * this phone may see them ("Allow viewing screens" there, off by default, never while locked) and says so in each
 * answer. Nothing is kept here: the pictures live as long as the screen showing them.
 * [answered] hears after each answer whether the computer allows it.
 */
class ComputerScreens(private val answered: (deviceId: String, allowed: Boolean) -> Unit = { _, _ -> }) {
    // ponytail: like RemoteInput, entries of unpaired devices stay until the process ends.
    private val links = ConcurrentHashMap<String, Link>()
    private val waiting = HashMap<String, CompletableDeferred<Screens>>()
    /** One request at a time per computer, which refuses a second: the page and the widget take turns. */
    private val turns = ConcurrentHashMap<String, Mutex>()
    /** Spans each send, so an answer that beats `send`'s return finds its request. */
    private val lock = Mutex()

    fun attach(deviceId: String, link: Link) {
        links[deviceId] = link
        link.on(Types.SCREENS) { envelope ->
            val screens = Screens.parseFrom(envelope.payload)
            lock.withLock { waiting.remove(envelope.requestId) }?.complete(screens)
        }
    }

    /** An Error from a computer: true if it answered a request of this class. */
    suspend fun refused(requestId: String, error: Error): Boolean {
        val request = lock.withLock { waiting.remove(requestId) } ?: return false
        request.completeExceptionally(ScreensRefused(error.code == ErrorCode.ERROR_CODE_UNSUPPORTED_MESSAGE, error.message))
        return true
    }

    /** [deviceId]'s monitors, with pictures [maxSize] pixels long of all of them or only of [screen]. */
    suspend fun request(deviceId: String, screen: String?, maxSize: Int): Screens = turns.getOrPut(deviceId) { Mutex() }.withLock {
        ask(deviceId, screen, maxSize).also { if (it.unavailable.isEmpty() || it.unavailable == "off") answered(deviceId, it.unavailable.isEmpty()) }
    }

    private suspend fun ask(deviceId: String, screen: String?, maxSize: Int): Screens {
        val link = links[deviceId] ?: throw IOException("Not connected")
        val answer = CompletableDeferred<Screens>()
        val id = lock.withLock {
            link.send(Types.SCREENS_REQUEST, screensRequest { this.screen = screen.orEmpty(); this.maxSize = maxSize })
                .also { waiting[it] = answer }
        }
        try {
            return withTimeoutOrNull(ANSWER_TIMEOUT_MS) { answer.await() } ?: throw IOException("The computer did not answer")
        } finally {
            withContext(kotlinx.coroutines.NonCancellable) { lock.withLock { waiting.remove(id) } }
        }
    }
}

private const val ANSWER_TIMEOUT_MS = 15_000L

/** The pause between an answer and the next request: with all screens in view, and with one filling the phone. */
private const val OVERVIEW_PAUSE_MS = 1_000L
private const val CLOSE_UP_PAUSE_MS = 100L
private const val OVERVIEW_SIZE = 960
private const val CLOSE_UP_SIZE = 1920

/** The most a picture's side may be: larger is not something this app asked for. */
private const val MAX_SIDE = 4096

/** Why there are no screens to show, or null when there are. */
fun screensBlocked(reason: String): String? = when (reason) {
    "" -> null
    "off" -> "Turn on Allow viewing screens for this phone in OmniLink on the computer."
    "locked" -> "The computer is locked."
    "unsupported" -> "This desktop cannot show its screens. It takes Hyprland and the program grim."
    else -> reason
}

/** What to call a monitor: a laptop's own panel has only a meaningless model number. */
fun screenTitle(screen: ComputerScreen): String = when {
    listOf("eDP", "LVDS", "DSI").any { screen.name.startsWith(it) } -> "Built-in screen"
    screen.model.isBlank() || screen.model.startsWith("0x") -> screen.name
    else -> screen.model
}

/** "HDMI-A-1 · 1920×1080 · workspace 11". */
fun screenDetail(screen: ComputerScreen): String = listOfNotNull(
    screen.name.takeIf { it != screenTitle(screen) },
    "${screen.width}×${screen.height}",
    "workspace ${screen.workspace}".takeIf { screen.workspace > 0 },
).joinToString(" · ")

fun screenCount(count: Int): String = if (count == 1) "1 screen" else "$count screens"

/** The pictures to show after an answer: new ones replace old, and a screen that went away or sleeps has none. */
fun <T> merged(old: Map<String, T>, screens: List<ComputerScreen>, new: Map<String, T>): Map<String, T> =
    screens.filter { !it.asleep }.mapNotNull { s -> (new[s.name] ?: old[s.name])?.let { s.name to it } }.toMap()

/** How far a picture [scale] times the size of its [view] may be dragged either way without leaving it. */
fun panLimit(view: Int, scale: Float): Float = view * (scale - 1f).coerceAtLeast(0f) / 2f

/** The pictures in an answer, by monitor; off the main thread. */
suspend fun decoded(screens: List<ComputerScreen>): Map<String, Bitmap> = withContext(Dispatchers.Default) {
    screens.filter { !it.picture.isEmpty }.mapNotNull { s -> decode(s.picture.toByteArray())?.let { s.name to it } }.toMap()
}

private fun decode(jpeg: ByteArray): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
    if (bounds.outWidth !in 1..MAX_SIDE || bounds.outHeight !in 1..MAX_SIDE) return null
    return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
}

/** Every monitor of the computer with what it shows, refreshed while this is in front; tap one to fill the phone. */
@Composable
fun ComputerScreensScreen(app: OmniLinkApp, device: PairedDevice, first: String?, onBack: () -> Unit) {
    val links by app.linkStates.collectAsState()
    val connected = links[device.id] is LinkState.Connected
    var screens by remember { mutableStateOf<List<ComputerScreen>?>(null) }
    var pictures by remember { mutableStateOf<Map<String, ImageBitmap>>(emptyMap()) }
    var why by remember { mutableStateOf<String?>(null) }
    var open by rememberSaveable { mutableStateOf(first) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    LaunchedEffect(device.id, connected, open) {
        if (!connected) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val asked = open
                var pause = if (asked == null) OVERVIEW_PAUSE_MS else CLOSE_UP_PAUSE_MS
                try {
                    val answer = app.computerScreens.request(device.id, asked, if (asked == null) OVERVIEW_SIZE else CLOSE_UP_SIZE)
                    why = screensBlocked(answer.unavailable)
                    if (why != null) {
                        screens = null
                        pictures = emptyMap()
                    } else {
                        val new = decoded(answer.screensList).mapValues { it.value.asImageBitmap() }
                        // The bytes are decoded; only the descriptions are kept.
                        val list = answer.screensList.map { it.toBuilder().clearPicture().build() }
                        pictures = merged(pictures, list, new)
                        screens = list
                        if (list.none { it.name == open }) open = null
                    }
                } catch (e: ScreensRefused) {
                    // Otherwise a request this screen left behind is still being answered: try again.
                    if (e.unsupported) {
                        why = "Update OmniLink on the computer to see its screens."
                        return@repeatOnLifecycle
                    }
                    pause = CLOSE_UP_PAUSE_MS
                } catch (e: IOException) {
                    Log.w("OmniLink", "no screens from ${device.id}", e)
                    pause = OVERVIEW_PAUSE_MS
                }
                delay(pause)
            }
        }
    }

    val list = screens
    val shown = list?.find { it.name == open }
    val close = { open = null }
    BackHandler(enabled = open != null) { close() }
    Column(Modifier.fillMaxSize()) {
        TopBar(if (shown != null) screenTitle(shown) else "Screens · ${device.name}") { BackButton(if (shown != null) close else onBack) }
        when {
            !connected -> Message(Mood.ASLEEP, "Not connected.")
            why != null -> Message(Mood.ASLEEP, why!!)
            list == null -> Message(Mood.SEARCHING, "looking at the screens" + dots())
            shown != null -> key(shown.name) { CloseUp(shown, pictures[shown.name], list) { open = it } }
            else -> Overview(list, pictures) { open = it }
        }
    }
}

@Composable
private fun Message(mood: Mood, text: String) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Chameleon(mood, color = if (mood == Mood.ASLEEP) Dim else Mint)
        Text(text, color = if (mood == Mood.ASLEEP) Amber else Dim, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
    }
}

@Composable
private fun Overview(screens: List<ComputerScreen>, pictures: Map<String, ImageBitmap>, onOpen: (String) -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("${screenCount(screens.size)} · tap one to look closer", Modifier.fillMaxWidth(), color = Dim, style = MaterialTheme.typography.labelSmall)
        screens.forEach { screen ->
            Column(
                Modifier.widthIn(max = 640.dp).fillMaxWidth().clip(MaterialTheme.shapes.medium).background(Panel)
                    .clickable(onClickLabel = "Look closer", role = Role.Button) { onOpen(screen.name) }.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        screenTitle(screen), Modifier.weight(1f), color = if (screen.focused) Mint else MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    if (screen.focused) Text("in use", color = Mint, style = MaterialTheme.typography.labelSmall)
                }
                Text(screenDetail(screen), color = Dim, style = MaterialTheme.typography.labelSmall)
                Box(
                    Modifier.fillMaxWidth().aspectRatio(aspect(screen)).clip(MaterialTheme.shapes.small).background(Ink)
                        .border(1.dp, if (screen.focused) Mint.copy(alpha = 0.6f) else Line, MaterialTheme.shapes.small),
                    contentAlignment = Alignment.Center,
                ) { Picture(screen, pictures[screen.name]) }
            }
        }
    }
}

private fun aspect(screen: ComputerScreen) =
    if (screen.width > 0 && screen.height > 0) (screen.width.toFloat() / screen.height).coerceIn(0.2f, 5f) else 16f / 9f

@Composable
private fun Picture(screen: ComputerScreen, picture: ImageBitmap?) {
    when {
        screen.asleep -> Text("asleep", color = Dim, style = MaterialTheme.typography.bodySmall)
        picture == null -> Text("no picture", color = Dim, style = MaterialTheme.typography.bodySmall)
        else -> Image(picture, "What ${screenTitle(screen)} shows", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
    }
}

/** One monitor as large as the phone allows; pinch to zoom, drag to look around, double-tap for all of it. */
@Composable
private fun CloseUp(screen: ComputerScreen, picture: ImageBitmap?, all: List<ComputerScreen>, onOpen: (String) -> Unit) {
    KeepScreenOn()
    var scale by remember { mutableFloatStateOf(1f) }
    var moved by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val transform = rememberTransformableState { centroid, zoom, pan, _ ->
        val before = scale
        scale = (scale * zoom).coerceIn(1f, 6f)
        // What is under the fingers stays under them.
        val fingers = centroid - Offset(size.width / 2f, size.height / 2f)
        val to = fingers + (moved - fingers) * (scale / before) + pan
        val (x, y) = panLimit(size.width, scale) to panLimit(size.height, scale)
        moved = Offset(to.x.coerceIn(-x, x), to.y.coerceIn(-y, y))
    }
    Column(Modifier.fillMaxSize().padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            Modifier.weight(1f).fillMaxWidth().clipToBounds().onSizeChanged { size = it }
                .pointerInput(Unit) { detectTapGestures(onDoubleTap = { if (scale > 1f) { scale = 1f; moved = Offset.Zero } else scale = 2.5f }) }
                .transformable(transform),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = moved.x; translationY = moved.y },
                contentAlignment = Alignment.Center,
            ) { Picture(screen, picture) }
        }
        Text(
            "${screenDetail(screen)} · pinch to zoom", Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            color = Dim, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center,
        )
        if (all.size > 1) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                all.forEach { other ->
                    val here = other.name == screen.name
                    OutlinedButton(
                        onClick = { onOpen(other.name) }, modifier = Modifier.weight(1f).semantics { selected = here }, shape = MaterialTheme.shapes.small,
                        border = BorderStroke(1.dp, if (here) Mint else Line),
                    ) { Text(screenTitle(other), color = if (here) Mint else Dim, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
    }
}

/** The plugin's page: the way to each computer's screens, and how it works. */
@Composable
fun ComputerScreensSection(app: OmniLinkApp, onOpen: (route: String) -> Unit) {
    val paired by app.paired.collectAsState()
    SectionLabel("computers")
    if (paired.isEmpty()) Text("Pair a computer first.", color = Dim, style = MaterialTheme.typography.bodyMedium)
    paired.forEach { device ->
        Card {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(device.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                OutlinedButton(
                    onClick = { onOpen("screens/${device.id}") }, shape = MaterialTheme.shapes.small, border = BorderStroke(1.dp, Line),
                ) { Text("see screens") }
            }
        }
    }
    OutlinedButton(
        onClick = { if (!app.screensWidgets.pin()) app.toast("Add it from your home screen's widget list") },
        modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small, border = BorderStroke(1.dp, Line),
    ) { Text("add the home-screen widget") }
    Explain(
        "how it works",
        "The computer decides: turn on Allow viewing screens for this phone there. It is off by default, apart from " +
            "remote input, and never works while the computer is locked. Each monitor shows as a picture that renews " +
            "about once a second while that page is open; tap one to fill the phone with it, sharper and more often. " +
            "The computer shows that you are looking, and the pictures are not saved on this phone. " +
            "The home-screen widget looks for 30 seconds each time you unlock the phone or tap its refresh button, and clears when the phone's screen turns off.",
    )
}
