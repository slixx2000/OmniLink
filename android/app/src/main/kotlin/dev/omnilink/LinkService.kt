package dev.omnilink

import dev.omnilink.protocol.v1.DesktopTheme
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.os.IBinder
import android.util.Log
import dev.omnilink.net.Link
import dev.omnilink.net.LinkState
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.Error
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val CHANNEL_ID = "connection"
private const val NOTIFICATION_ID = 1

/**
 * Keeps a [Link] to every paired device while at least one is paired, so the
 * connection survives with the app closed. Stops itself when the last device
 * is unpaired.
 *
 * Type `connectedDevice`: its runtime prerequisite is met by the
 * CHANGE_NETWORK_STATE install-time permission, and unlike `dataSync` it has
 * no daily time limit and may be started from BOOT_COMPLETED on Android 15+.
 */
class LinkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val links = ConcurrentHashMap<String, Pair<Link, Job>>()
    private var started = false
    private val battery = Battery(this)
    @Volatile private var text = "Not connected"
    /** Bumped on every new default network, restarting discovery. */
    private val networks = MutableStateFlow(0)

    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            networks.update { it + 1 }
            links.values.forEach { (link, _) -> link.retryNow() }
        }
    }

    /** Sent only to receivers registered while running, hence here and not in the manifest. */
    private val unlocked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val widgets = (application as OmniLinkApp).screensWidgets
            if (intent.action == Intent.ACTION_SCREEN_OFF) widgets.sleep() else widgets.wake()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        registerReceiver(unlocked, IntentFilter(Intent.ACTION_USER_PRESENT).apply { addAction(Intent.ACTION_SCREEN_OFF) })
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Connection", NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: IllegalStateException) {
            // Not allowed from the background (e.g. a sticky restart); the next app launch or boot retries.
            Log.w("OmniLink", "could not enter the foreground", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!started) {
            started = true
            val app = application as OmniLinkApp
            battery.start()
            scope.launch { app.paired.collect { devices -> reconcile(app, devices.map { it.id }.toSet()) } }
            scope.launch { rediscover(app) }
            scope.launch {
                combine(app.paired, app.linkStates) { devices, states ->
                    val connected = devices.filter { states[it.id] is LinkState.Connected }.map { it.name }
                    if (connected.isEmpty()) "Not connected" else "Connected to ${connected.joinToString()}"
                }.distinctUntilChanged().collect {
                    text = it
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
                }
            }
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
        }
        return START_STICKY
    }

    private fun reconcile(app: OmniLinkApp, ids: Set<String>) {
        if (ids.isEmpty()) {
            stopSelf()
            return
        }
        (links.keys - ids).forEach { links.remove(it)?.second?.cancel() }
        (ids - links.keys).forEach { id ->
            val link = app.newLink(id)
            battery.reportOn(link)
            app.clipboard.attach(id, link)
            app.links.attach(id, link)
            app.notifications.attach(id, link)
            app.media.attach(id, link)
            app.calls.attach(id, link)
            app.find.attach(id, link)
            app.remoteInput.attach(id, link)
            app.workspaces.attach(id, link)
            app.computerScreens.attach(id, link)
            app.agents.attach(id, link)
            app.computer.attach(id, link)
            app.wallpapers.attach(id, link)
            app.agentTasks.attach(id, link)
            app.agentAlerts.attach(id, link)
            // In this service's scope, so a transfer outlives the screen that started it.
            app.files.attach(id, link, scope)
            app.microphone.attach(id, link)
            app.camera.attach(id, link)
            app.screen.attach(id, link)
            app.photos.attach(id, link)
            app.sms.attach(id, link, scope)
            link.on(Types.DESKTOP_THEME) { app.desktopTheme(id, DesktopTheme.parseFrom(it.payload)) }
            // A refused agent task start is shown on that task. Anything else, e.g. the desktop refusing clipboard
            // text or a link while its screen is locked, there is nothing to do but note.
            link.on(Types.ERROR) { envelope ->
                val error = Error.parseFrom(envelope.payload)
                if (app.agentTasks.refused(id, envelope.requestId, error.message)) return@on
                if (app.computerScreens.refused(envelope.requestId, error)) return@on
                Log.w("OmniLink", "$id answered ${envelope.requestId} with ${error.code}: ${error.message}")
            }
            links[id] = link to scope.launch {
                launch { link.state.collect { state -> app.linkStates.update { it + (id to state) } } }
                link.run()
                // run() only returns when the other device revoked the pairing.
                links.remove(id)
                app.forget(id)
                app.status.value = "The other device unpaired this phone"
                coroutineContext[Job]?.cancel()
            }
        }
    }

    /**
     * Runs discovery while some paired device is not connected (restarting it
     * on a network change), so a desktop that moved, e.g. to another Wi-Fi with
     * a new address, is found without opening the app. A new address is saved
     * for later starts and a waiting link retries at once. Stopped while every
     * device is connected, to spare the battery.
     */
    private suspend fun rediscover(app: OmniLinkApp) =
        combine(app.paired, app.linkStates, networks) { devices, states, network ->
            network.takeIf { devices.any { states[it.id] !is LinkState.Connected } }
        }.distinctUntilChanged().collectLatest { network ->
            if (network == null) return@collectLatest
            discover(this).catch { Log.w("OmniLink", "background discovery failed", it) }.collect { found ->
                val moved = moved(found, app.paired.value)
                moved.forEach { app.trust.setAddress(it.id, it.host, it.port) }
                if (moved.isNotEmpty()) app.paired.value = app.trust.list()
                found.keys.forEach { id ->
                    if (app.linkStates.value[id] is LinkState.Disconnected) links[id]?.first?.retryNow()
                }
            }
        }

    private fun notification(): Notification {
        // The launcher intent brings the existing task forward instead of stacking a new screen.
        val open = PendingIntent.getActivity(
            this, 0, packageManager.getLaunchIntentForPackage(packageName), PendingIntent.FLAG_IMMUTABLE,
        )
        // ponytail: a framework icon until the app has its own.
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_omnilink)
            .setContentTitle("OmniLink")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_send_clipboard),
                    "Send clipboard",
                    PendingIntent.getActivity(this, 1, SendClipboardActivity.intent(this), PendingIntent.FLAG_IMMUTABLE),
                ).build(),
            )
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        unregisterReceiver(unlocked)
        if (started) {
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
            battery.stop()
        }
        scope.cancel()
        super.onDestroy()
    }
}

/** Paired devices that discovery [found] somewhere other than their saved address. */
fun moved(found: Map<String, Found>, paired: List<PairedDevice>): List<Found> =
    paired.mapNotNull { device -> found[device.id]?.takeIf { it.host != device.host || it.port != device.port } }

/** Reconnects after a reboot or an app update without the user opening the app. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            (context.applicationContext as OmniLinkApp).ensureService()
        }
    }
}
