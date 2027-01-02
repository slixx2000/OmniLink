package dev.omnilink

import androidx.annotation.DrawableRes
import androidx.compose.material3.Icon
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import androidx.compose.ui.res.painterResource
import dev.omnilink.protocol.v1.PresentationKey
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.FilterChip
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import dev.omnilink.ui.Ink
import dev.omnilink.ui.MintTint
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.omnilink.net.LinkState
import dev.omnilink.net.PairingInvite
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.omnilink.ui.Chameleon
import dev.omnilink.ui.Mood
import dev.omnilink.ui.BackButton
import dev.omnilink.ui.Card
import dev.omnilink.ui.Chevron
import dev.omnilink.ui.Coral
import dev.omnilink.ui.Dim
import dev.omnilink.ui.dots
import dev.omnilink.ui.Dot
import dev.omnilink.ui.Field
import dev.omnilink.ui.Line
import dev.omnilink.ui.Mark
import dev.omnilink.ui.MenuButton
import dev.omnilink.ui.Mint
import dev.omnilink.ui.Mono
import dev.omnilink.ui.OmniLinkTheme
import dev.omnilink.ui.palette
import dev.omnilink.ui.Page
import dev.omnilink.ui.Panel
import dev.omnilink.ui.Paper
import dev.omnilink.ui.PluginIcon
import dev.omnilink.ui.Prompt
import dev.omnilink.ui.Rows
import dev.omnilink.ui.ToggleRow
import dev.omnilink.ui.SectionLabel
import dev.omnilink.ui.StateLine
import dev.omnilink.ui.StatusLine
import dev.omnilink.ui.TerminalCard
import dev.omnilink.ui.Cream
import dev.omnilink.ui.CreamTint
import dev.omnilink.ui.cursor
import kotlin.concurrent.thread
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    // Once granted, re-post the service notification, which was hidden until now.
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        (application as OmniLinkApp).ensureService()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Light bar icons on the dark theme, whatever the system setting.
        enableEdgeToEdge(SystemBarStyle.dark(AndroidColor.TRANSPARENT), SystemBarStyle.dark(AndroidColor.TRANSPARENT))
        super.onCreate(savedInstanceState)
        val app = application as OmniLinkApp
        // Without it the connection notification is hidden; the service runs either way.
        if (savedInstanceState == null && Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        // Not after a restore: the intent would take the user back there on every rotation.
        if (savedInstanceState == null) opened(intent)
        setContent {
            // Bar icons that read on the theme's background, whatever the system setting.
            val light = palette.light
            LaunchedEffect(light) {
                val bars = if (light) SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                else SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                enableEdgeToEdge(bars, bars)
            }
            OmniLinkTheme {
                val scene by app.wallpapers.scene.collectAsState()
                // Its own surface, under this window's; the screens draw over it.
                scene?.let { WallpaperBackground(it) }
                Surface(Modifier.fillMaxSize(), color = if (scene == null) Ink else Color.Transparent, contentColor = Paper) { App(app, requested) }
            }
        }
    }

    /** A screen asked for from outside, e.g. by the widget; [App] goes there and clears it. */
    private val requested = mutableStateOf<String?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        opened(intent)
    }

    /** A route from the widget or a notification, or a pairing QR code from the camera app. */
    private fun opened(intent: Intent) {
        val invite = intent.dataString?.let(PairingInvite::parse)
        if (invite != null) (application as OmniLinkApp).invite.value = invite
        requested.value = if (invite != null) PAIR else intent.getStringExtra(EXTRA_ROUTE)
    }

    /** Set while the presentation remote is in front and allowed: the volume keys go to it instead. */
    var volumeKeys: ((PresentationKey) -> Unit)? = null

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val handler = volumeKeys
        val key = volumeKey(event.keyCode)
        if (handler == null || key == null) return super.dispatchKeyEvent(event)
        // The release is swallowed too, or the system would still change the volume; holding does not repeat.
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) handler(key)
        return true
    }

    override fun onStart() {
        super.onStart()
        // Starting a foreground service is allowed while visible.
        (application as OmniLinkApp).ensureService()
    }

    override fun onResume() {
        super.onResume()
        // The user may come back from the notification access screen.
        (application as OmniLinkApp).notifications.refreshAccess()
    }
}

// Routes, kept as a string so rememberSaveable restores them. The drawer's destinations are top level;
// "device/<id>" sits under Home, "plugin/<key>" under Plugins, "excluded" under the notifications plugin,
// "touchpad/<id>", "present/<id>", "workspaces/<id>" and "dictate/<id>" under the remote input plugin;
// "screens/<id>" (or "screens/<id>?<monitor>", from the widget) under the computer screens plugin; "ask/<id>" (the Ask
// agent quick action), "phototheme/<id>" (feature 7.4, also from Settings) and "flick/<id>" (Flick to computer) under Home.
private const val HOME = "home"
private const val PAIR = "pair"
private const val PLUGINS = "plugins"
private const val SETTINGS = "settings"
private const val ABOUT = "about"
private const val DEVICE = "device/"
private const val PLUGIN = "plugin/"
private const val EXCLUDED = "excluded"
private const val TOUCHPAD = "touchpad/"
private const val PRESENT = "present/"
private const val WORKSPACES = "workspaces/"
private const val DICTATE = "dictate/"
private const val SCREENS = "screens/"
private const val TILES = "tiles"
private const val ASK = "ask/"
private const val PHOTO_THEME = "phototheme/"
private const val FLICK = "flick/"

private fun remote(route: String) =
    route.startsWith(TOUCHPAD) || route.startsWith(PRESENT) || route.startsWith(WORKSPACES) || route.startsWith(DICTATE)

private fun up(route: String) = when {
    route.startsWith(PLUGIN) -> PLUGINS
    route == EXCLUDED -> PLUGIN + Plugin.NOTIFICATIONS.key
    remote(route) -> PLUGIN + Plugin.INPUT.key
    route.startsWith(SCREENS) -> PLUGIN + Plugin.SCREENS.key
    else -> HOME
}

private const val EXTRA_ROUTE = "dev.omnilink.ROUTE"

/** Opens the app on [plugin]'s screen, in the existing task if there is one. */
fun pluginIntent(context: Context, plugin: Plugin): Intent = routeIntent(context, PLUGIN + plugin.key)

/** The route of [deviceId]'s screens, with [screen] filling the phone if given. */
fun screensRoute(deviceId: String, screen: String? = null) = SCREENS + deviceId + if (screen == null) "" else "?$screen"

fun routeIntent(context: Context, route: String): Intent =
    Intent(context, MainActivity::class.java)
        .putExtra(EXTRA_ROUTE, route)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

private class Destination(val route: String, @DrawableRes val icon: Int, val label: String)

private val destinations = listOf(
    Destination(HOME, R.drawable.ic_computers, "Computers"),
    Destination(PAIR, R.drawable.ic_pair, "Pair a computer"),
    Destination(PLUGINS, R.drawable.ic_plugins, "Plugins"),
    Destination(SETTINGS, R.drawable.ic_settings, "Settings"),
    Destination(ABOUT, R.drawable.ic_about, "About"),
)

/** Which drawer entry a route belongs to. */
private fun section(route: String) = when {
    route.startsWith(DEVICE) -> HOME
    route.startsWith(PLUGIN) || route == EXCLUDED || remote(route) || route.startsWith(SCREENS) -> PLUGINS
    else -> route
}

@Composable
private fun App(app: OmniLinkApp, requested: MutableState<String?>) {
    val paired by app.paired.collectAsState()
    val states by app.linkStates.collectAsState()
    val pairing by app.pairingRequest.collectAsState()
    val status by app.status.collectAsState()
    var route by rememberSaveable { mutableStateOf(HOME) }
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val version = remember { app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "" }
    val menu: @Composable () -> Unit = { MenuButton { scope.launch { drawer.open() } } }
    val go = { to: String -> route = to }
    LaunchedEffect(requested.value) {
        requested.value?.let { route = it }
        requested.value = null
    }

    // Back: up a level, then Home, then out. Registered first so the drawer's and the code prompt's win.
    BackHandler(enabled = route != HOME) { route = up(route) }

    ModalNavigationDrawer(
        drawerState = drawer,
        // Opening is the menu button's job; an edge swipe would fight the system back gesture.
        gesturesEnabled = drawer.isOpen,
        drawerContent = {
            Drawer(version, section(route)) { to ->
                route = to
                scope.launch { drawer.close() }
            }
        },
    ) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Box(Modifier.weight(1f)) {
                // The code prompt takes the whole screen while it is up, whatever was showing.
                Crossfade(if (pairing != null) "code" else route, label = "screen") { target ->
                    // On a tablet, a foldable or in landscape, a readable column in the middle; the remotes use it all.
                    val remote = remote(target) || target.startsWith(SCREENS)
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        Box(if (remote) Modifier.fillMaxSize() else Modifier.widthIn(max = 640.dp).fillMaxSize()) {
                            val id = target.substringAfter('/').substringBefore('?')
                            val device = paired.find { it.id == id }
                            val plugin = Plugin.entries.find { it.key == id }
                            when {
                                target == "code" -> pairing?.let { PairingCode(it) }
                                target == PAIR -> PairScreen(app, menu) { route = HOME }
                                target == PLUGINS -> PluginsScreen(app, menu) { route = PLUGIN + it.key }
                                target.startsWith(PLUGIN) && plugin != null ->
                                    PluginScreen(app, plugin, { BackButton { route = PLUGINS } }, { route = EXCLUDED }) { route = it }
                                target == EXCLUDED -> ExcludedScreen(app.notifications) { BackButton { route = up(EXCLUDED) } }
                                target.startsWith(TOUCHPAD) && device != null -> TouchpadScreen(app, device, { route = DICTATE + id }) { route = up(target) }
                                target.startsWith(DICTATE) && device != null -> DictationScreen(app, device) { route = up(target) }
                                target.startsWith(PRESENT) && device != null -> PresentationScreen(app, device) { route = up(target) }
                                target.startsWith(WORKSPACES) && device != null -> WorkspacesScreen(app, device) { route = up(target) }
                                target.startsWith(SCREENS) && device != null -> ComputerScreensScreen(app, device, target.substringAfter('?', "").ifEmpty { null }) { route = up(target) }
                                target == TILES -> Page("Quick actions", { BackButton { route = HOME } }) { EditTiles(app) }
                                target.startsWith(ASK) && device != null ->
                                    Page("Ask agent", { BackButton { route = HOME } }) { AgentTaskCard(app, device, focus = true) }
                                target.startsWith(PHOTO_THEME) && device != null -> PhotoThemeScreen(app, device) { route = HOME }
                                target.startsWith(FLICK) && device != null -> {
                                    val session = remember { app.flick }
                                    if (session == null) LaunchedEffect(target) { route = HOME }
                                    else FlickScreen(app, session, device.id, { BackButton { route = HOME } }) { route = HOME }
                                }
                                target == SETTINGS -> SettingsScreen(app, menu) { route = PHOTO_THEME + it }
                                target == ABOUT -> AboutScreen(app, version, menu)
                                target.startsWith(DEVICE) && device != null ->
                                    DeviceScreen(app, device, states[id], onBack = { route = HOME }) { route = PLUGIN + it.key }
                                else -> {
                                    // An unpaired device's screen falls back to Home.
                                    if (target != HOME) LaunchedEffect(target) { route = HOME }
                                    HomeScreen(app, states, menu, { route = it }) { route = DEVICE + it }
                                }
                            }
                        }
                    }
                }
            }
            // Hidden under the code prompt: it would only repeat "Connecting to …".
            if (pairing == null) status?.let { StatusLine(it) }
        }
    }

    BackHandler(enabled = drawer.isOpen) { scope.launch { drawer.close() } }
}

@Composable
private fun Drawer(version: String, selected: String, onGo: (String) -> Unit) {
    ModalDrawerSheet(drawerContainerColor = Panel, drawerShape = RoundedCornerShape(topEnd = 16.dp, bottomEnd = 16.dp)) {
        Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
            Row(Modifier.padding(start = 12.dp, top = 20.dp, bottom = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Mark()
                Column(Modifier.padding(start = 12.dp)) {
                    Text("OmniLink", style = MaterialTheme.typography.titleLarge)
                    Text("v$version", color = Dim, style = MaterialTheme.typography.labelMedium)
                }
            }
            HorizontalDivider(color = Line, modifier = Modifier.padding(bottom = 12.dp))
            destinations.forEach { d ->
                NavigationDrawerItem(
                    label = { Text(d.label, style = MaterialTheme.typography.titleSmall) },
                    icon = { Icon(painterResource(d.icon), contentDescription = null) },
                    selected = d.route == selected,
                    onClick = { onGo(d.route) },
                    shape = MaterialTheme.shapes.small,
                    colors = NavigationDrawerItemDefaults.colors(
                        selectedContainerColor = CreamTint,
                        selectedIconColor = Cream,
                        selectedTextColor = Paper,
                        unselectedIconColor = Dim,
                        unselectedTextColor = Paper,
                    ),
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                "One Connection.\nInfinite Possibilities.",
                Modifier.padding(start = 12.dp, bottom = 16.dp),
                color = Dim,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

// ---- Home --------------------------------------------------------------------------------------

@Composable
private fun HomeScreen(
    app: OmniLinkApp,
    states: Map<String, LinkState>,
    menu: @Composable () -> Unit,
    onRoute: (String) -> Unit,
    onOpen: (String) -> Unit,
) {
    val paired by app.paired.collectAsState()
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            menu()
            Mark(Modifier.padding(start = 4.dp))
            Text("OmniLink", Modifier.padding(start = 12.dp).semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (paired.isEmpty()) {
                // First run leads straight into pairing.
                TerminalCard {
                    Hunting(app, Modifier.padding(vertical = 4.dp))
                    Tagline()
                    Prompt()
                }
                // Nearby computers first: most people pair the one in front of them.
                PairSources(app)
                Steps()
            } else {
                SectionLabel("computers")
                paired.forEach { device -> DeviceCard(device, states[device.id]) { onOpen(device.id) } }
                TransferList(app)
                val offered by app.wallpapers.offered.collectAsState()
                val themes by app.desktopThemes.collectAsState()
                val themed = paired.find { states[it.id] is LinkState.Connected && themes[it.id]?.name?.isNotEmpty() == true }
                if (!offered && themed != null && paired.none { it.wallpaper }) WallpaperOffer(app, themed)
                QuickActions(app, paired, states, onRoute)
            }
        }
    }
}

@Composable
private fun Tagline() =
    Text("One Connection.\nInfinite Possibilities.", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Normal))

@Composable
private fun Steps() {
    var open by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TextButton(onClick = { open = !open }, contentPadding = PaddingValues(0.dp)) {
            Text(if (open) "how pairing works ▴" else "how pairing works ▾", color = Dim, style = MaterialTheme.typography.labelLarge)
        }
        if (open) {
            Step("1", startPairing("On the computer, open ", " from the launcher, or run "))
            Step("2", AnnotatedString("It shows up under Nearby as ready to pair: tap Pair. Or scan its QR code, or connect by its address."))
            Step("3", AnnotatedString("Accept only if both screens show the same code."))
        }
    }
}

/** "[before]Pair a phone (OmniLink)[middle]omnilinkd pair." */
private fun startPairing(before: String, middle: String) = buildAnnotatedString {
    append(before)
    withStyle(SpanStyle(color = Paper, fontWeight = FontWeight.Bold)) { append("Pair a phone (OmniLink)") }
    append(middle)
    withStyle(SpanStyle(fontFamily = Mono, color = Mint)) { append("omnilinkd pair") }
    append(".")
}

@Composable
private fun Step(number: String, text: AnnotatedString) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(number, Modifier.alignByBaseline(), color = Mint, style = MaterialTheme.typography.labelLarge)
        Text(text, Modifier.alignByBaseline(), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun DeviceCard(device: PairedDevice, state: LinkState?, onOpen: () -> Unit) {
    Card(Modifier.clickable(onClickLabel = "open", onClick = onOpen)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(device.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                StateLine(state, brief = true)
            }
            Chevron()
        }
    }
}

/**
 * The few things done most often, for one computer: the connected one, or the one picked when several are
 * paired. Everything else stays on the computer's and the plugins' pages.
 */
@OptIn(ExperimentalLayoutApi::class)
/** The computer the tiles act on (a chip each when there are several), then the tiles. */
@Composable
private fun QuickActions(app: OmniLinkApp, paired: List<PairedDevice>, states: Map<String, LinkState>, onRoute: (String) -> Unit) {
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    val device = paired.find { it.id == picked } ?: paired.firstOrNull { states[it.id] is LinkState.Connected } ?: paired.first()
    if (paired.size > 1) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            paired.forEach { d ->
                FilterChip(
                    selected = d.id == device.id,
                    onClick = { picked = d.id },
                    label = { Text(d.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
        }
    }
    QuickTiles(app, paired, states, device, onEdit = { onRoute(TILES) }, onRoute = onRoute)
}

// ---- Pairing -----------------------------------------------------------------------------------

@Composable
private fun PairScreen(app: OmniLinkApp, menu: @Composable () -> Unit, onPaired: () -> Unit) {
    val paired by app.paired.collectAsState()
    // Back to Home once a new computer is paired.
    val before = remember { paired.size }
    if (paired.size > before) LaunchedEffect(Unit) { onPaired() }
    Page("Pair a computer", menu) {
        Hunting(app)
        Text(startPairing("Start pairing on the computer first: ", " in its launcher, or "), color = Dim, style = MaterialTheme.typography.bodyMedium)
        PairSources(app)
    }
}

/** The chameleon looking for computers on this network, flicking its tongue once one shows up. */
@Composable
private fun Hunting(app: OmniLinkApp, modifier: Modifier = Modifier) {
    val paired by app.paired.collectAsState()
    val discovered by app.discovered.collectAsState()
    // The tongue flicks once a computer is ready to pair (its pairing mode is on).
    val found = discovered.values.any { found -> found.pairing && paired.none { it.id == found.id } }
    Chameleon(if (found) Mood.FOUND else Mood.SEARCHING, modifier)
}

/** Nearby computers and the manual address, shared by the first-run Home and the Pair screen. */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
private fun PairSources(app: OmniLinkApp) {
    val paired by app.paired.collectAsState()
    val discovered by app.discovered.collectAsState()
    var address by rememberSaveable { mutableStateOf("") }
    var focused by remember { mutableStateOf(false) }
    val keepVisible = remember { BringIntoViewRequester() }
    val imeVisible = WindowInsets.isImeVisible
    val connect: () -> Unit = {
        val (host, port) = parseAddress(address)
        app.connect(host, port)
    }
    val scan = rememberLauncherForActivityResult(ScanContract()) { result ->
        val text = result.contents ?: return@rememberLauncherForActivityResult // cancelled
        val invite = PairingInvite.parse(text)
        if (invite == null) app.status.value = "That is not an OmniLink QR code"
        else app.connect(invite.hosts, invite.port, invite.id)
    }
    // Once the keyboard is up, scroll so the Connect button sits above it, not just the field.
    LaunchedEffect(focused, imeVisible) { if (focused && imeVisible) keepVisible.bringIntoView() }

    SectionLabel("nearby")
    Card {
        // Ready ones (pairing mode on) first; the rest need pairing turned on there before Pair works.
        val unpaired = discovered.values.filter { found -> paired.none { it.id == found.id } }.sortedByDescending { it.pairing }
        Column(Modifier.padding(vertical = 4.dp)) {
            if (unpaired.isEmpty()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("> searching this network" + dots(), color = Mint, style = MaterialTheme.typography.labelLarge)
                    Text("Not showing up? The network may block discovery; scan the QR code or use the address below.", color = Dim, style = MaterialTheme.typography.bodySmall)
                }
            }
            unpaired.forEachIndexed { i, found ->
                if (i > 0) HorizontalDivider(color = Line)
                Row(Modifier.padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(found.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (found.pairing) Dot("ready to pair", Mint)
                        else Text("turn pairing on there first", color = Dim, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (found.pairing) {
                        Button(onClick = { app.connect(found.host, found.port) }, shape = MaterialTheme.shapes.small) { Text("Pair") }
                    } else {
                        TextButton(onClick = { app.connect(found.host, found.port) }) { Text("pair →", color = Dim) }
                    }
                }
            }
        }
    }

    OutlinedButton(
        onClick = {
            scan.launch(
                ScanOptions()
                    .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt("Scan the QR code on the computer's Pair a phone screen")
                    .setBeepEnabled(false)
                    .setOrientationLocked(false),
            )
        },
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.small,
    ) { Text("Scan QR code") }

    // From the camera app, so any page could have sent it: connect only on a tap.
    app.invite.collectAsState().value?.let { invite ->
        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("> scanned QR code", color = Mint, style = MaterialTheme.typography.labelLarge)
                Text("Pair with the computer at ${invite.hosts.joinToString(", ")}?", style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { app.invite.value = null; app.connect(invite.hosts, invite.port, invite.id) }, shape = MaterialTheme.shapes.small) { Text("Connect") }
                    TextButton(onClick = { app.invite.value = null }) { Text("Dismiss") }
                }
            }
        }
    }

    SectionLabel("connect by address")
    Column(Modifier.bringIntoViewRequester(keepVisible), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = address,
            onValueChange = { address = it },
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
            label = { Text("Computer address") },
            placeholder = { Text("192.168.1.20", fontFamily = Mono) },
            supportingText = { Text("Port $DEFAULT_PORT unless you add :port") },
            textStyle = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Normal, fontSize = 16.sp),
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { if (address.isNotBlank()) connect() }),
        )
        Button(onClick = connect, enabled = address.isNotBlank(), modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small) { Text("Connect") }
    }
}

/** The short authentication string, full screen: the one decision in pairing that matters. */
@Composable
private fun PairingCode(request: PairingRequestUi) {
    BackHandler { request.answer.complete(false) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    ) {
        Text("> pairing request", color = Mint, style = MaterialTheme.typography.labelLarge)
        Text("Pair with ${request.prompt.deviceName}?", Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
        Text(
            "Accept only if ${request.prompt.deviceName} shows the same code. A different code means someone else is answering.",
            color = Dim,
            style = MaterialTheme.typography.bodyMedium,
        )
        Card(Modifier.fillMaxWidth()) {
            Text(
                request.prompt.code,
                Modifier.fillMaxWidth().padding(vertical = 28.dp).semantics {
                    // Read digit by digit.
                    contentDescription = request.prompt.code.toList().joinToString(" ")
                },
                color = Mint,
                style = MaterialTheme.typography.displaySmall.copy(fontSize = 44.sp, letterSpacing = 6.sp),
                textAlign = TextAlign.Center,
            )
        }
        Spacer(Modifier.size(8.dp))
        Button(
            onClick = { request.answer.complete(true) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            shape = MaterialTheme.shapes.small,
        ) { Text("Codes match") }
        OutlinedButton(
            onClick = { request.answer.complete(false) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            shape = MaterialTheme.shapes.small,
            border = BorderStroke(1.dp, Line),
        ) { Text("Cancel") }
    }
}

// ---- Computer detail ---------------------------------------------------------------------------

@Composable
private fun DeviceScreen(app: OmniLinkApp, device: PairedDevice, state: LinkState?, onBack: () -> Unit, onPlugin: (Plugin) -> Unit) {
    val access by app.notifications.access.collectAsState()
    val screens by app.screensAllowed.collectAsState()
    val remote by app.remoteInput.states.collectAsState()
    var confirmUnpair by rememberSaveable { mutableStateOf(false) }

    Page(device.name, { BackButton(onBack) }) {
        Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                StateLine(state, brief = false)
                device.host?.let { Field("address", "$it:${device.port}") }
                Field("id", device.id.take(16).chunked(4).joinToString(" ") + " …")
            }
        }

        SectionLabel("plugins")
        Rows(Plugin.entries) { plugin ->
            val (word, color) = plugin.forDevice(device, access, remote[device.id]?.allowed == true, device.id in screens)
            Row(
                Modifier.fillMaxWidth().clickable { onPlugin(plugin) }.heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PluginIcon(plugin.icon, small = true)
                Text(plugin.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Dot(word, color)
                Chevron()
            }
        }

        Spacer(Modifier.size(4.dp))
        OutlinedButton(
            onClick = { confirmUnpair = true },
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.small,
            border = BorderStroke(1.dp, Coral.copy(alpha = 0.5f)),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = Coral),
        ) { Text("Unpair") }
    }

    if (confirmUnpair) {
        AlertDialog(
            onDismissRequest = { confirmUnpair = false },
            title = { Text("Unpair ${device.name}?", style = MaterialTheme.typography.titleLarge) },
            text = { Text("Both devices forget each other. To connect again you pair from the start, comparing codes.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmUnpair = false
                        app.unpair(device.id)
                        onBack()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = Coral),
                ) { Text("Unpair") }
            },
            dismissButton = { TextButton(onClick = { confirmUnpair = false }) { Text("Cancel") } },
        )
    }
}

/** "host" or "host:port". IPv6 literals need the default port. */
internal fun parseAddress(text: String): Pair<String, Int> {
    val trimmed = text.trim()
    val port = trimmed.substringAfterLast(':', "").toIntOrNull()
    return if (port != null && trimmed.count { it == ':' } == 1) {
        trimmed.substringBeforeLast(':') to port
    } else {
        trimmed to DEFAULT_PORT
    }
}
