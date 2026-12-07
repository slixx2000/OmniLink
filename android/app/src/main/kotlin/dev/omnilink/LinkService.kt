package dev.omnilink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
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

    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = links.values.forEach { (link, _) -> link.retryNow() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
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
            // E.g. the desktop refusing clipboard text or a link while its screen is locked; nothing to do but note it.
            link.on(Types.ERROR) { envelope ->
                val error = Error.parseFrom(envelope.payload)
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

    private fun notification(): Notification {
        // The launcher intent brings the existing task forward instead of stacking a new screen.
        val open = PendingIntent.getActivity(
            this, 0, packageManager.getLaunchIntentForPackage(packageName), PendingIntent.FLAG_IMMUTABLE,
        )
        // ponytail: a framework icon until the app has its own.
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle("OmniLink")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_send),
                    "Send clipboard",
                    PendingIntent.getActivity(this, 1, SendClipboardActivity.intent(this), PendingIntent.FLAG_IMMUTABLE),
                ).build(),
            )
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        if (started) {
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
            battery.stop()
        }
        scope.cancel()
        super.onDestroy()
    }
}

/** Reconnects after a reboot or an app update without the user opening the app. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            (context.applicationContext as OmniLinkApp).ensureService()
        }
    }
}
