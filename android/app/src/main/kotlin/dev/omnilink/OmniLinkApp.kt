package dev.omnilink

import dev.omnilink.protocol.v1.DesktopTheme
import dev.omnilink.ui.Palette
import dev.omnilink.ui.palette
import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import dev.omnilink.net.Identity
import dev.omnilink.net.Link
import dev.omnilink.net.LinkState
import dev.omnilink.net.OlpConnection
import dev.omnilink.net.PROTOCOL_VERSION
import dev.omnilink.net.PairingInvite
import dev.omnilink.net.PairingPrompt
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.DeviceInfo
import dev.omnilink.protocol.v1.DeviceType
import dev.omnilink.protocol.v1.Revoke
import dev.omnilink.protocol.v1.deviceInfo
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Manual connections use this port unless one is given. Matches the daemon's default. */
const val DEFAULT_PORT = 47821

data class PairingRequestUi(val prompt: PairingPrompt, val answer: CompletableDeferred<Boolean>)

/**
 * Shared state for the UI and [LinkService]. The service runs the links;
 * this class pairs, unpairs and keeps the lists the UI shows.
 */
class OmniLinkApp : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var trust: PrefsTrustStore
        private set
    lateinit var discovered: StateFlow<Map<String, Found>>
        private set

    val paired = MutableStateFlow<List<PairedDevice>>(emptyList())
    val linkStates = MutableStateFlow<Map<String, LinkState>>(emptyMap())
    val pairingRequest = MutableStateFlow<PairingRequestUi?>(null)
    /** Progress or the latest problem, shown under the device lists. */
    val status = MutableStateFlow<String?>(null)

    /** A pairing QR code opened from the camera app, waiting for the user to connect. */
    val invite = MutableStateFlow<PairingInvite?>(null)
    private val appearance by lazy { getSharedPreferences("appearance", MODE_PRIVATE) }
    /** Meters drawn as the chameleon's tongue (4.8), or plain. */
    val tongueMeters by lazy { MutableStateFlow(appearance.getBoolean("tongueMeters", true)) }
    /** The app takes the computer's desktop theme (4.10), or keeps OmniLink's own. */
    val followTheme by lazy { MutableStateFlow(appearance.getBoolean("followTheme", true)) }

    /** The home screen's quick action tiles, in order (QuickActions.kt). */
    val tiles by lazy { MutableStateFlow(Tiles.parse(appearance.getString("tiles", null))) }
    val clipboard = Clipboard(this)
    val links = Links(this)
    val notifications = Notifications(this)
    val files = Files(this)
    /** The files on the flick screen (7.5), picked or shared; set before the screen opens. */
    // ponytail: one slot, so a share arriving while the picker's flick screen is open replaces it for the next opener.
    var flick: FlickSession? = null
    val media = Media(this)
    val calls = Calls(this)
    val microphone = Microphone(this)
    val camera = Camera(this)
    val screen = Screen(this)
    val photos = Photos(this)
    val sms = Sms(this)
    val find = Find(this)
    val remoteInput = RemoteInput(this)
    val workspaces = Workspaces(this)
    val computerScreens = ComputerScreens(::screensAllowed)
    val screensWidgets = ScreensWidgets(this)
    /** Computers that let this phone see their screens when last asked; they say so only in an answer. */
    val screensAllowed by lazy { MutableStateFlow(appearance.getStringSet("screensAllowed", null).orEmpty().toSet()) }
    val agents = Agents(this)
    val computer = Computer(this)
    val wallpapers = Wallpapers(this)
    val agentTasks = AgentTasks(this)
    val agentAlerts = AgentAlerts(this)

    // The key store is slow on first use; only ever touched off the main thread.
    private val identity: Identity by lazy { loadIdentity() }
    /** This phone's device id, for display. Slow on first use, like [identity]: read it off the main thread. */
    val deviceId: String get() = identity.deviceId
    /** The name computers know this phone by: what pairing and Hello send. */
    val deviceName: String = Build.MODEL
    private val own: DeviceInfo by lazy {
        deviceInfo {
            deviceId = identity.deviceId
            name = deviceName
            type = DeviceType.DEVICE_TYPE_PHONE
            protocolVersion = PROTOCOL_VERSION
        }
    }

    override fun onCreate() {
        super.onCreate()
        trust = PrefsTrustStore(getSharedPreferences("paired-devices", MODE_PRIVATE))
        discovered = discover(this)
            .catch { status.value = it.message }
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyMap())
        paired.value = trust.list()
        calls.start()
        applyTheme()
    }

    /**
     * Starts [LinkService] if any device is paired. Android allows this only
     * while the app is visible or from a few broadcasts such as boot.
     */
    fun ensureService() {
        if (paired.value.isEmpty()) return
        try {
            startForegroundService(Intent(this, LinkService::class.java))
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException: the app is in the background.
            Log.w("OmniLink", "could not start the link service", e)
        }
    }

    /**
     * Connects to a device by address. A device that is not yet paired is
     * paired first, which asks the user to compare codes.
     */
    fun connect(host: String, port: Int) = connect(listOf(host), port, null)

    /**
     * Tries [hosts] in order (a QR code lists every address of the computer).
     * With [expectedId], from a QR code, any other computer is refused.
     */
    fun connect(hosts: List<String>, port: Int, expectedId: String?) = scope.launch {
        var host = hosts.first()
        try {
            val opened = hosts.withIndex().firstNotNullOf { (i, candidate) ->
                host = candidate
                status.value = "Connecting to $candidate…"
                try {
                    OlpConnection.connect(identity, own, trust, candidate, port, if (hosts.size > 1) 3_000 else 10_000)
                } catch (e: IOException) {
                    if (i == hosts.lastIndex) throw e
                    null
                }
            }
            val peerId = opened.use { connection ->
                if (expectedId != null && connection.peerId != expectedId) {
                    status.value = "That is not the computer in the QR code"
                    return@launch
                }
                if (!trust.isTrusted(connection.peerId)) {
                    val paired = connection.pair { prompt ->
                        val answer = CompletableDeferred<Boolean>()
                        pairingRequest.value = PairingRequestUi(prompt, answer)
                        try {
                            answer.await().also { if (it) status.value = "Waiting for the other device…" }
                        } finally {
                            pairingRequest.value = null
                        }
                    }
                    if (!paired) {
                        status.value = "Pairing was not completed"
                        return@launch
                    }
                }
                connection.peerId
            }
            trust.setAddress(peerId, host, port)
            paired.value = trust.list()
            status.value = null
            ensureService()
        } catch (e: Exception) {
            Log.w("OmniLink", "connect to $host:$port failed", e)
            status.value = e.message ?: e.javaClass.simpleName
        }
    }

    /** Revokes a pairing, telling the other device if it can be reached. */
    fun unpair(deviceId: String) {
        val address = currentAddress(deviceId)
        // The service stops this device's link (and itself, if it was the last one).
        paired.update { list -> list.filterNot { it.id == deviceId } }
        if (address != null) scope.launch {
            // Best effort: the desktop also learns of it when this phone next fails to authenticate.
            runCatching {
                withTimeoutOrNull(5_000) {
                    OlpConnection.connect(identity, own, trust, address.hostString, address.port).use {
                        if (it.peerId == deviceId) it.openSession().send(Types.REVOKE, Revoke.getDefaultInstance())
                    }
                }
            }
            forget(deviceId)
        } else {
            forget(deviceId)
        }
    }

    private fun screensAllowed(deviceId: String, allowed: Boolean) {
        if (deviceId in screensAllowed.value == allowed) return
        screensAllowed.update { if (allowed) it + deviceId else it - deviceId }
        appearance.edit().putStringSet("screensAllowed", screensAllowed.value).apply()
    }

    fun setTongueMeters(on: Boolean) {
        appearance.edit().putBoolean("tongueMeters", on).apply()
        tongueMeters.value = on
        agents.updateWidget()
    }

    fun setTiles(list: List<Tile>) {
        appearance.edit().putString("tiles", Tiles.format(list)).apply()
        tiles.value = list
    }

    fun setFollowTheme(on: Boolean) {
        appearance.edit().putBoolean("followTheme", on).apply()
        followTheme.value = on
        applyTheme()
    }

    /** Each computer's latest DesktopTheme this process has seen, by device id; an empty one means it has none. */
    val desktopThemes = MutableStateFlow<Map<String, DesktopTheme>>(emptyMap())

    /** A computer's DesktopTheme; an empty one means it has none. */
    // ponytail: one theme, the last one received; with several computers the most recently connected wins.
    fun desktopTheme(deviceId: String, theme: DesktopTheme) {
        desktopThemes.update { it + (deviceId to theme) }
        val colors = listOf(theme.background, theme.foreground, theme.accent, theme.red).joinToString(",")
        appearance.edit().putString("desktopTheme", colors).apply()
        applyTheme()
    }

    private fun applyTheme() {
        val colors = appearance.getString("desktopTheme", "")!!.split(",")
        val followed = if (followTheme.value && colors.size == 4) Palette.from(colors[0], colors[1], colors[2], colors[3]) else null
        // Compose state, safe to write from the reader thread.
        palette = followed ?: Palette.Default
    }

    fun setClipboardSync(deviceId: String, enabled: Boolean) {
        trust.setClipboardSync(deviceId, enabled)
        paired.value = trust.list()
    }

    fun setNotificationSync(deviceId: String, enabled: Boolean) {
        trust.setNotificationSync(deviceId, enabled)
        paired.value = trust.list()
        if (!enabled) notifications.forget(deviceId)
    }

    fun setMediaControl(deviceId: String, enabled: Boolean) {
        trust.setMediaControl(deviceId, enabled)
        paired.value = trust.list()
        if (!enabled) media.forget(deviceId)
    }

    fun setPauseForCalls(deviceId: String, enabled: Boolean) {
        trust.setPauseForCalls(deviceId, enabled)
        paired.value = trust.list()
    }

    fun setSendPhotos(deviceId: String, enabled: Boolean) {
        // Only photos taken from now on: not the whole gallery the first time.
        if (enabled) photos.startFromNow(deviceId)
        trust.setSendPhotos(deviceId, enabled)
        paired.value = trust.list()
    }

    /** Turning it on turns on clipboard sync too, so this one switch is all a user sets. */
    fun setScreenshotsToClipboard(deviceId: String, enabled: Boolean) {
        // Only screenshots taken from now on.
        if (enabled) photos.startScreenshotsFromNow(deviceId)
        if (enabled && paired.value.none { it.id == deviceId && it.clipboardSync }) trust.setClipboardSync(deviceId, true)
        trust.setScreenshotsToClipboard(deviceId, enabled)
        paired.value = trust.list()
    }

    fun setBrowsePhotos(deviceId: String, enabled: Boolean) {
        trust.setBrowsePhotos(deviceId, enabled)
        paired.value = trust.list()
    }

    fun setSendSms(deviceId: String, enabled: Boolean) {
        trust.setSendSms(deviceId, enabled)
        paired.value = trust.list()
    }

    fun setComputerStatus(deviceId: String, enabled: Boolean) {
        trust.setComputerStatus(deviceId, enabled)
        paired.value = trust.list()
        if (!enabled) computer.forget(deviceId)
    }

    fun setWallpaper(deviceId: String, enabled: Boolean) {
        trust.setWallpaper(deviceId, enabled)
        paired.value = trust.list()
        if (!enabled) wallpapers.forget(deviceId)
    }

    fun setAgentUsage(deviceId: String, enabled: Boolean) {
        trust.setAgentUsage(deviceId, enabled)
        paired.value = trust.list()
        if (!enabled) agents.forget(deviceId)
    }

    fun setAgentAlerts(deviceId: String, enabled: Boolean) {
        trust.setAgentAlerts(deviceId, enabled)
        paired.value = trust.list()
        if (!enabled) agentAlerts.forget(deviceId)
    }

    fun forget(deviceId: String) {
        notifications.forget(deviceId)
        agents.forget(deviceId)
        agentTasks.forget(deviceId)
        agentAlerts.forget(deviceId)
        computer.forget(deviceId)
        screensWidgets.forget(deviceId)
        screensAllowed(deviceId, false)
        wallpapers.forget(deviceId)
        media.forget(deviceId)
        find.forget(deviceId)
        trust.revoke(deviceId)
        paired.value = trust.list()
        linkStates.update { it - deviceId }
    }

    /**
     * A fresh discovery result beats the saved address. In the background
     * [LinkService] runs discovery while a link is down and saves what it finds.
     */
    private fun currentAddress(deviceId: String): InetSocketAddress? =
        discovered.value[deviceId]?.let { InetSocketAddress.createUnresolved(it.host, it.port) }
            ?: trust.address(deviceId)

    fun newLink(deviceId: String) = Link(deviceId, identity, own, trust) { currentAddress(deviceId)?.takeIf { reachable(it.hostString) } }

    /** False if an attempt would only wake the mobile radio; see [elsewhere]. */
    private fun reachable(host: String): Boolean {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val active = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return true
        // A VPN over mobile data has both transports, and may lead to the computer.
        val mobile = active.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !active.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        if (!mobile || !InetAddresses.isNumericAddress(host)) return true
        // Includes the phone's own hotspot, which is not among Android's networks.
        val own = runCatching { NetworkInterface.getNetworkInterfaces().toList().flatMap { it.interfaceAddresses } }.getOrNull() ?: return true
        return !elsewhere(InetAddresses.parseNumericAddress(host), own.map { it.address to it.networkPrefixLength.toInt() })
    }

    /** Whether the computer is on this phone's own hotspot: what goes to it uses no mobile data. */
    fun onHotspot(deviceId: String): Boolean {
        val host = currentAddress(deviceId)?.hostString?.takeIf(InetAddresses::isNumericAddress) ?: return false
        val connectivity = getSystemService(ConnectivityManager::class.java)
        // Newer Androids do list the hotspot, as a network without internet.
        @Suppress("DEPRECATION")
        val upstream = connectivity.allNetworks.filter { network ->
            val it = connectivity.getNetworkCapabilities(network)
            it == null || it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) || it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }.mapNotNull { connectivity.getLinkProperties(it)?.interfaceName }.toSet()
        val interfaces = runCatching {
            NetworkInterface.getNetworkInterfaces().toList().filterNot { it.isLoopback || it.isPointToPoint }
                .associate { one -> one.name to one.interfaceAddresses.map { it.address to it.networkPrefixLength.toInt() } }
        }.getOrNull() ?: return false
        return onHotspot(InetAddresses.parseNumericAddress(host), interfaces, upstream)
    }
}

/**
 * Whether [target] is a private address outside all of this phone's [own] networks (address, prefix length). On
 * mobile data alone no such computer can answer, and each attempt wakes the radio for nothing.
 */
// ponytail: a public IPv6 address of the computer counts as reachable, since from mobile data it can be.
fun elsewhere(target: InetAddress, own: List<Pair<InetAddress, Int>>): Boolean {
    val bytes = target.address
    // IPv6's private range, fc00::/7, is not "site local" to Java.
    val private = target.isSiteLocalAddress || bytes.size == 16 && bytes[0].toInt() and 0xfe == 0xfc
    return private && !within(target, own)
}

/**
 * Whether [target] is on one of this phone's [interfaces] (name to addresses and prefix lengths) that is not
 * [upstream], one it gets its own internet through: its hotspot.
 */
fun onHotspot(target: InetAddress, interfaces: Map<String, List<Pair<InetAddress, Int>>>, upstream: Set<String>): Boolean =
    within(target, interfaces.filterKeys { it !in upstream }.values.flatten())

private fun within(target: InetAddress, networks: List<Pair<InetAddress, Int>>): Boolean {
    val bytes = target.address
    return networks.any { (address, prefix) ->
        val other = address.address
        other.size == bytes.size && (0 until prefix).all { bit ->
            val mask = 0x80 shr bit % 8
            bytes[bit / 8].toInt() and mask == other[bit / 8].toInt() and mask
        }
    }
}
