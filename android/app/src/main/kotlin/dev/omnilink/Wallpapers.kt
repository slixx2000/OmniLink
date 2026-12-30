package dev.omnilink

import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.SurfaceHolder
import androidx.compose.foundation.AndroidEmbeddedExternalSurface
import androidx.compose.foundation.AndroidExternalSurface
import androidx.compose.foundation.AndroidExternalSurfaceScope
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.unit.dp
import com.google.protobuf.ByteString
import dev.omnilink.net.Link
import dev.omnilink.net.Partial
import dev.omnilink.net.Progress
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.FileOffer
import dev.omnilink.protocol.v1.Wallpaper
import dev.omnilink.protocol.v1.WallpaperFile
import dev.omnilink.protocol.v1.wallpaperRequest
import dev.omnilink.protocol.v1.wallpaperSync
import dev.omnilink.ui.Card
import dev.omnilink.ui.Dim
import dev.omnilink.ui.Rows
import dev.omnilink.ui.SectionLabel
import dev.omnilink.ui.ToggleRow
import dev.omnilink.ui.Veil
import dev.omnilink.ui.palette
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** No wallpaper file is larger; the daemon sends none above it either. */
private const val MAX_FILE = 64L * 1024 * 1024

/**
 * How a wallpaper made for a wide screen is fitted to a tall one, the user's choice per wallpaper: which part shows
 * ([x], 0 left to 1 right), whether it is turned on its [side], and drifting [mist] over one that does not move.
 */
data class Look(val x: Float = 0.5f, val side: Boolean = false, val mist: Boolean = false) {
    override fun toString() = "$x,$side,$mist"

    companion object {
        fun parse(text: String?): Look? {
            val (x, side, mist) = text?.split(',')?.takeIf { it.size == 3 } ?: return null
            return Look(x.toFloatOrNull()?.takeIf { it in 0f..1f } ?: return null, side.toBoolean(), mist.toBoolean())
        }

        /** Where a wallpaper starts: the middle, and better for the ones tried by hand. */
        fun default(theme: String, name: String): Look = when ("$theme/$name") {
            "jade-horse/01-mountain-horses" -> Look(x = 0.83f, mist = true) // the moon over the two horses
            "jade-horse/02-ink-horse" -> Look(x = 0.76f, mist = true)
            // Seen from straight above, so it has no "up": turned, it fills a tall screen at full size.
            else -> Look(side = theme == "koi-pond")
        }
    }
}

/** What to draw: at least one of [still] and [loop] is there. */
data class Scene(val key: String, val still: File?, val loop: File?, val look: Look)

/**
 * The computer's wallpaper on this phone (feature 8.1), opt-in per computer: behind the app's screens and as
 * Android's live wallpaper ([ComputerWallpaper]), both drawn by [WallpaperRenderer]. The computer only describes its
 * wallpaper; this asks for the files it lacks, never over mobile data, and keeps them (the current wallpaper's only) under
 * their hash in private storage, so the last one stays while the computer is away.
 */
// ponytail: one wallpaper, the last one received, as with the theme (4.10): the most recently connected computer wins.
class Wallpapers(private val app: OmniLinkApp) {
    // Lazy: the app is not a usable Context while its fields are initialised.
    private val prefs by lazy { app.getSharedPreferences("wallpaper", Context.MODE_PRIVATE) }
    private val dir by lazy { File(app.filesDir, "wallpaper").apply { mkdirs() } }
    private val state by lazy { MutableStateFlow(current(wanted, null)) }
    val scene: StateFlow<Scene?> get() = state
    /** The wallpaper is known but its files wait for Wi-Fi. */
    val waiting = MutableStateFlow(false)
    /** The offer on Home was answered. */
    val offered by lazy { MutableStateFlow(prefs.getBoolean("offered", false)) }

    /** The files asked for and not received yet, by hash. */
    private val asked = mutableSetOf<String>()

    private var wanted: Wallpaper
        get() = runCatching { Wallpaper.parseFrom(Base64.getDecoder().decode(prefs.getString("wallpaper", ""))) }
            .getOrDefault(Wallpaper.getDefaultInstance())
        set(value) = prefs.edit().putString("wallpaper", Base64.getEncoder().encodeToString(value.toByteArray())).apply()

    fun attach(deviceId: String, link: Link) {
        link.whileConnected {
            coroutineScope {
                // Asked again when the network turns free, as the session may well outlive the change.
                launch { unmetered().collect { free -> if (free) fetch(link, waitingFrom(deviceId)) } }
                app.paired.map { list -> list.any { it.id == deviceId && it.wallpaper } }
                    .distinctUntilChanged()
                    .collect { on -> link.send(Types.WALLPAPER_SYNC, wallpaperSync { enabled = on }) }
            }
        }
        link.on(Types.WALLPAPER) { envelope ->
            val wallpaper = Wallpaper.parseFrom(envelope.payload)
            if (app.paired.value.none { it.id == deviceId && it.wallpaper }) return@on
            fetch(link, received(deviceId, wallpaper))
        }
    }

    private suspend fun fetch(link: Link, files: List<ByteString>) =
        files.forEach { link.send(Types.WALLPAPER_REQUEST, wallpaperRequest { sha256 = it }) }

    /** Whether the network in use costs nothing by the byte, now and whenever that changes. */
    private fun unmetered(): Flow<Boolean> = callbackFlow {
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                trySend(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            }
        }
        connectivity.registerDefaultNetworkCallback(callback)
        awaitClose { connectivity.unregisterNetworkCallback(callback) }
    }.distinctUntilChanged()

    /** The files of [deviceId]'s wallpaper that waited for Wi-Fi. */
    @Synchronized
    private fun waitingFrom(deviceId: String): List<ByteString> =
        if (waiting.value && prefs.getString("device", null) == deviceId) received(deviceId, wanted) else emptyList()

    /** Keeps [wallpaper] as the one to show and returns the files to ask for now. */
    @Synchronized
    private fun received(deviceId: String, wallpaper: Wallpaper): List<ByteString> {
        prefs.edit().putString("device", deviceId).apply()
        wanted = wallpaper
        val lacking = lacking(wallpaper) { File(dir, it).exists() }
        // To a computer on this phone's hotspot nothing goes over the metered network.
        val metered = app.getSystemService(ConnectivityManager::class.java).isActiveNetworkMetered && !app.onHotspot(deviceId)
        waiting.value = lacking.isNotEmpty() && metered
        asked.clear()
        if (!metered) asked += lacking.map { it.hex() }
        refresh()
        return if (metered) emptyList() else lacking
    }

    /** Where an offered wallpaper file goes; only one that was asked for. */
    @Synchronized
    fun partial(offer: FileOffer): Partial {
        val name = offer.sha256.hex()
        if (name !in asked || offer.size > MAX_FILE) throw IOException("not asked for")
        // An earlier try cut off with its connection may still be there, even writing.
        dir.listFiles()?.filter { it.name.startsWith("$name.") }?.forEach { it.delete() }
        return WallpaperPartial(File(dir, "$name.${System.nanoTime()}"), File(dir, name))
    }

    /** A wallpaper file's transfer changed; the user only sees the wallpaper change. */
    @Synchronized
    fun progress(progress: Progress) {
        val outcome = progress.outcome ?: return
        Log.i("OmniLink", "wallpaper file ${progress.name}: $outcome")
        refresh()
    }

    /** The user's [look] for the wallpaper on show. */
    @Synchronized
    fun setLook(look: Look) {
        val scene = state.value ?: return
        prefs.edit().putString("look/${scene.key}", look.toString()).apply()
        state.value = scene.copy(look = look)
    }

    fun answerOffer() {
        prefs.edit().putBoolean("offered", true).apply()
        offered.value = true
    }

    /** The setting was turned off or the computer unpaired: its wallpaper goes. */
    @Synchronized
    fun forget(deviceId: String) {
        if (prefs.getString("device", null) != deviceId) return
        prefs.edit().remove("device").remove("wallpaper").apply()
        asked.clear()
        waiting.value = false
        refresh()
    }

    private fun refresh() {
        val wallpaper = wanted
        state.value = current(wallpaper, state.value)
        // The files of an earlier wallpaper go once nothing shows them: a renderer reads them only when it starts one.
        val keep = files(wallpaper).map { it.sha256.hex() }.toSet() + setOfNotNull(state.value?.still?.name, state.value?.loop?.name)
        dir.listFiles()?.filter { it.name.substringBefore('.') !in keep }?.forEach { it.delete() }
    }

    private fun current(wallpaper: Wallpaper, shown: Scene?): Scene? {
        val key = "${wallpaper.theme}/${wallpaper.name}"
        val look = Look.parse(prefs.getString("look/$key", null)) ?: Look.default(wallpaper.theme, wallpaper.name)
        return choose(wallpaper, key, look, shown) { File(dir, it).takeIf(File::exists) }
    }
}

fun ByteString.hex(): String = toByteArray().joinToString("") { "%02x".format(it) }

private fun files(wallpaper: Wallpaper): List<WallpaperFile> =
    listOfNotNull(wallpaper.still.takeIf { wallpaper.hasStill() }, wallpaper.loop.takeIf { wallpaper.hasLoop() })

/** The files of [wallpaper] this phone does not have: the still first, so something shows soon. */
fun lacking(wallpaper: Wallpaper, have: (String) -> Boolean): List<ByteString> =
    files(wallpaper).filter { it.sha256.size() == 32 && it.size in 1..MAX_FILE && !have(it.sha256.hex()) }.map { it.sha256 }

/**
 * What to show for [wallpaper] with the files there are: null if the computer has none, what is [shown] until
 * something of the new one has arrived, and the still alone until its loop has.
 */
fun choose(wallpaper: Wallpaper, key: String, look: Look, shown: Scene?, file: (String) -> File?): Scene? {
    if (files(wallpaper).isEmpty()) return null
    val still = if (wallpaper.hasStill()) file(wallpaper.still.sha256.hex()) else null
    val loop = if (wallpaper.hasLoop()) file(wallpaper.loop.sha256.hex()) else null
    return if (still == null && loop == null) shown else Scene(key, still, loop, look)
}

/** A file that appears under its hash once it is whole. */
private class WallpaperPartial(private val part: File, private val whole: File) : Partial {
    init {
        FileOutputStream(part).close()
    }

    override val length get() = part.length()
    override fun read() = part.inputStream()
    override fun append() = FileOutputStream(part, true)
    override fun commit(): String {
        if (!part.renameTo(whole)) throw IOException("cannot store the wallpaper")
        return whole.path
    }

    override fun discard() {
        part.delete()
    }
}

/** Android's live wallpaper showing the computer's; the system starts it, chosen in [liveWallpaperIntent]'s screen. */
class ComputerWallpaper : WallpaperService() {
    override fun onCreateEngine(): Engine = ComputerEngine()

    private inner class ComputerEngine : Engine() {
        private val app = application as OmniLinkApp
        private val renderer = WallpaperRenderer(this@ComputerWallpaper)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        private var colors: WallpaperColors? = null
        private var following: Job? = null

        override fun onCreate(holder: SurfaceHolder) {
            super.onCreate(holder)
            following = scope.launch {
                app.wallpapers.scene.collect { scene ->
                    renderer.show(scene, null)
                    // The system's own colours (Material You) follow the wallpaper, and so the computer.
                    colors = scene?.still?.let { still -> withContext(Dispatchers.IO) { runCatching { WallpaperColors.fromBitmap(thumbnail(still)) }.getOrNull() } }
                    notifyColorsChanged()
                }
            }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = renderer.attach(holder.surface, width, height)
        override fun onSurfaceDestroyed(holder: SurfaceHolder) = renderer.detach()
        override fun onVisibilityChanged(visible: Boolean) = renderer.play(visible)
        override fun onComputeColors(): WallpaperColors? = colors

        override fun onDestroy() {
            following?.cancel()
            scope.cancel()
            renderer.close()
            super.onDestroy()
        }
    }
}

private fun thumbnail(still: File): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(still)) { decoder, info, _ ->
    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    decoder.setTargetSize(128, (128 * info.size.height / info.size.width).coerceAtLeast(1))
}

/** Android's own screen for setting a live wallpaper, open on this one. */
fun liveWallpaperIntent(context: Context): Intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
    .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, ComponentName(context, ComputerWallpaper::class.java))

/** The wallpaper behind the app's screens, kept dark (or light) enough by [Veil] for every text to read on it. */
@Composable
fun WallpaperBackground(scene: Scene) {
    val renderer = rememberRenderer(scene, palette.veil())
    AndroidExternalSurface(Modifier.fillMaxSize()) { draw(renderer) }
}

@Composable
private fun rememberRenderer(scene: Scene, veil: Veil?): WallpaperRenderer {
    val context = LocalContext.current
    val renderer = remember { WallpaperRenderer(context.applicationContext) }
    DisposableEffect(Unit) { onDispose { renderer.close() } }
    LaunchedEffect(scene, veil) { renderer.show(scene, veil) }
    return renderer
}

private fun AndroidExternalSurfaceScope.draw(renderer: WallpaperRenderer) = onSurface { surface, width, height ->
    renderer.attach(surface, width, height)
    renderer.play(true)
    surface.onChanged { w, h -> renderer.attach(surface, w, h) }
    surface.onDestroyed { renderer.detach() }
}

/** The plugin's page: the wallpaper as this phone shows it, how it is fitted, and Android's own wallpaper. */
@Composable
fun WallpaperSection(app: OmniLinkApp) {
    val scene by app.wallpapers.scene.collectAsState()
    val waiting by app.wallpapers.waiting.collectAsState()
    val paired by app.paired.collectAsState()
    val context = LocalContext.current
    if (waiting) Text("The wallpaper comes over when this phone is on Wi-Fi, or the computer on its hotspot.", color = Dim, style = MaterialTheme.typography.bodyMedium)
    val shown = scene
    if (shown == null) {
        if (paired.any { it.wallpaper } && !waiting) Text(
            "No wallpaper yet. It comes from a connected computer running Omarchy.",
            color = Dim,
            style = MaterialTheme.typography.bodyMedium,
        )
    } else {
        SectionLabel("on this phone")
        Preview(shown, app.wallpapers::setLook)
        Rows(if (shown.loop == null) listOf(0, 1) else listOf(0)) {
            if (it == 0) ToggleRow("On its side", "Turns a wide wallpaper to fill this screen. Best for one seen from above.", shown.look.side) { on ->
                app.wallpapers.setLook(shown.look.copy(side = on))
            } else ToggleRow("Drifting mist", "Moves a wallpaper that does not move by itself.", shown.look.mist) { on ->
                app.wallpapers.setLook(shown.look.copy(mist = on))
            }
        }
        Button(
            onClick = {
                try {
                    context.startActivity(liveWallpaperIntent(context))
                } catch (e: ActivityNotFoundException) {
                    app.toast("This phone has no live wallpapers")
                }
            },
            Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.small,
        ) { Text("Set as this phone's wallpaper") }
    }
}

/** The screen in small. Dragging moves the part that shows; TalkBack gets it as two actions. */
@Composable
private fun Preview(scene: Scene, onLook: (Look) -> Unit) {
    val renderer = rememberRenderer(scene, null)
    val window = LocalWindowInfo.current.containerSize
    val look by rememberUpdatedState(scene.look)
    fun move(by: Float) = onLook(look.copy(x = (look.x + by).coerceIn(0f, 1f)))
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AndroidEmbeddedExternalSurface(
            Modifier.height(360.dp).aspectRatio(window.width.coerceAtLeast(1) / window.height.coerceAtLeast(1).toFloat())
                .clip(MaterialTheme.shapes.medium)
                .pointerInput(Unit) {
                    detectHorizontalDragGestures { change, dx ->
                        change.consume()
                        move(-dx / size.width / 2)
                    }
                }
                .clearAndSetSemantics {
                    contentDescription = "The wallpaper as this phone shows it"
                    customActions = listOf(
                        CustomAccessibilityAction("Show more of the left") { move(-0.1f); true },
                        CustomAccessibilityAction("Show more of the right") { move(0.1f); true },
                    )
                },
        ) {
            onSurface { surface, width, height ->
                renderer.attach(surface, width, height)
                renderer.play(true)
                surface.onChanged { w, h -> renderer.attach(surface, w, h) }
                surface.onDestroyed { renderer.detach() }
            }
        }
        Text("Drag to choose the part that shows.", color = Dim, style = MaterialTheme.typography.bodySmall)
    }
}

/** On Home until answered: a connected computer has a theme, so a wallpaper to share. */
@Composable
fun WallpaperOffer(app: OmniLinkApp, computer: PairedDevice) {
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Bring ${computer.name}'s wallpaper here?", style = MaterialTheme.typography.titleSmall)
            Text(
                "It shows behind this app, moving if it moves there, and changes with the computer's. Never uses mobile data.",
                color = Dim,
                style = MaterialTheme.typography.bodySmall,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                TextButton(onClick = app.wallpapers::answerOffer) { Text("Not now") }
                Button(
                    onClick = {
                        app.wallpapers.answerOffer()
                        app.setWallpaper(computer.id, true)
                    },
                    shape = MaterialTheme.shapes.small,
                ) { Text("Show it") }
            }
        }
    }
}
