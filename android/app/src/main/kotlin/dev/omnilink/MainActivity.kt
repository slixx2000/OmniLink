package dev.omnilink

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.omnilink.net.LinkState

class MainActivity : ComponentActivity() {
    // Once granted, re-post the service notification, which was hidden until now.
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        (application as OmniLinkApp).ensureService()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as OmniLinkApp
        // Without it the connection notification is hidden; the service runs either way.
        if (savedInstanceState == null && Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Devices(app) }
            }
        }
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

@Composable
private fun Devices(app: OmniLinkApp) {
    val paired by app.paired.collectAsState()
    val states by app.linkStates.collectAsState()
    val discovered by app.discovered.collectAsState()
    val pairing by app.pairingRequest.collectAsState()
    val status by app.status.collectAsState()
    var address by rememberSaveable { mutableStateOf("") }
    val notificationAccess by app.notifications.access.collectAsState()
    var showExclusions by rememberSaveable { mutableStateOf(false) }

    Column(
        Modifier
            .safeDrawingPadding()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("OmniLink", style = MaterialTheme.typography.headlineMedium)

        Text("Paired devices", style = MaterialTheme.typography.titleMedium)
        if (paired.isEmpty()) Text("None yet")
        paired.forEach { device ->
            DeviceRow(device.name, describe(states[device.id]), "Unpair") { app.unpair(device.id) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Clipboard sync", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(device.clipboardSync, onCheckedChange = { app.setClipboardSync(device.id, it) })
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Phone notifications", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(device.notificationSync, onCheckedChange = { app.setNotificationSync(device.id, it) })
            }
        }

        Text("Notifications", style = MaterialTheme.typography.titleMedium)
        if (notificationAccess) {
            Text("Notification access is on.", style = MaterialTheme.typography.bodySmall)
        } else {
            Text(
                "Notification access is off, so no notifications reach your computers.",
                style = MaterialTheme.typography.bodySmall,
            )
            Button(onClick = {
                app.startActivity(
                    Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }) { Text("Allow notification access") }
        }
        TextButton(onClick = { showExclusions = true }) { Text("Excluded apps…") }

        Text("Nearby", style = MaterialTheme.typography.titleMedium)
        val unpaired = discovered.values.filter { found -> paired.none { it.id == found.id } }
        if (unpaired.isEmpty()) Text("Searching this network…")
        unpaired.forEach { found ->
            DeviceRow(found.name, found.host, "Pair") { app.connect(found.host, found.port) }
        }

        Text("Connect by address", style = MaterialTheme.typography.titleMedium)
        Text(
            "Use this when the computer does not appear above. Start pairing on it first.",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = address,
                onValueChange = { address = it },
                label = { Text("Address, e.g. 192.168.1.20") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Button(
                enabled = address.isNotBlank(),
                onClick = {
                    val (host, port) = parseAddress(address)
                    app.connect(host, port)
                },
            ) { Text("Connect") }
        }

        status?.let { Text(it, color = MaterialTheme.colorScheme.secondary) }
    }

    if (showExclusions) Exclusions(app.notifications) { showExclusions = false }

    pairing?.let { request ->
        AlertDialog(
            onDismissRequest = { request.answer.complete(false) },
            title = { Text("Pair with ${request.prompt.deviceName}?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Confirm only if the other device shows the same code.")
                    Text(request.prompt.code, style = MaterialTheme.typography.displaySmall)
                }
            },
            confirmButton = { Button(onClick = { request.answer.complete(true) }) { Text("Codes match") } },
            dismissButton = { TextButton(onClick = { request.answer.complete(false) }) { Text("Cancel") } },
        )
    }
}

/** Apps that posted notifications recently, plus those already excluded; a checked app is never forwarded. */
@Composable
private fun Exclusions(notifications: Notifications, onDismiss: () -> Unit) {
    val recent by notifications.recent.collectAsState()
    val excluded by notifications.excluded.collectAsState()
    val apps = (recent + excluded).map { it to notifications.label(it) }.sortedBy { it.second.lowercase() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Don't send notifications from") },
        text = {
            Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                if (apps.isEmpty()) Text("No app has posted a notification yet.")
                apps.forEach { (packageName, label) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(packageName in excluded, onCheckedChange = { notifications.setExcluded(packageName, it) })
                        Text(label)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } },
    )
}

@Composable
private fun DeviceRow(name: String, detail: String, action: String, onAction: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = onAction) { Text(action) }
    }
}

private fun describe(state: LinkState?): String = when (state) {
    is LinkState.Connected -> "Connected · ${state.roundTripMs} ms"
    is LinkState.Connecting -> "Connecting…"
    is LinkState.Disconnected -> "Disconnected · ${state.reason}"
    is LinkState.Unpaired, null -> "Not connected"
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
