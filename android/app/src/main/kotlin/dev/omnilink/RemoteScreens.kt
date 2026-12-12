package dev.omnilink

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.omnilink.net.LinkState
import dev.omnilink.protocol.v1.MouseButton
import dev.omnilink.protocol.v1.PresentationKey
import dev.omnilink.ui.Amber
import dev.omnilink.ui.BackButton
import dev.omnilink.ui.Dim
import dev.omnilink.ui.Line
import dev.omnilink.ui.Mint
import dev.omnilink.ui.MintTint
import dev.omnilink.ui.Panel
import dev.omnilink.ui.TopBar
import kotlinx.coroutines.delay
import dev.omnilink.protocol.v1.RemoteInput as InputEvent

/** Why this phone may not control [deviceId] now, or null when it may (see [inputBlocked]). */
@Composable
fun inputBlocked(app: OmniLinkApp, deviceId: String): String? {
    val states by app.remoteInput.states.collectAsState()
    val links by app.linkStates.collectAsState()
    return inputBlocked(states[deviceId], links[deviceId] is LinkState.Connected)
}

@Composable
fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
}

/** The surface fills the screen; the two buttons along the bottom are a laptop touchpad's. */
@Composable
fun TouchpadScreen(app: OmniLinkApp, device: PairedDevice, onDictate: () -> Unit, onBack: () -> Unit) {
    KeepScreenOn()
    val why = inputBlocked(app, device.id)
    val gestures = remember { Gestures() }
    val coalescer = remember { Coalescer() }
    val emit = { events: List<InputEvent> -> app.remoteInput.send(device.id, events.flatMap(coalescer::add)) }
    // About 60 a second, whatever rate the touch screen reports at.
    LaunchedEffect(device.id) {
        while (true) {
            delay(16)
            app.remoteInput.send(device.id, coalescer.take())
        }
    }
    // Leaving mid-drag must not leave the computer's button held.
    DisposableEffect(device.id) { onDispose { emit(gestures.cancel()) } }

    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { TopBar("Touchpad · ${device.name}") { BackButton(onBack) } }
            IconButton(onClick = onDictate, modifier = Modifier.padding(end = 8.dp).semantics { contentDescription = "Dictate" }) {
                Icon(painterResource(R.drawable.ic_microphone), contentDescription = null, tint = Mint)
            }
        }
        Box(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp)
                .background(Panel, MaterialTheme.shapes.medium)
                .border(1.dp, Line, MaterialTheme.shapes.medium)
                .pointerInput(device.id) {
                    awaitPointerEventScope {
                        while (true) {
                            awaitPointerEvent().changes.forEach { change ->
                                val id = change.id.value
                                val x = change.position.x / density
                                val y = change.position.y / density
                                val t = change.uptimeMillis
                                emit(
                                    when {
                                        change.changedToDownIgnoreConsumed() -> gestures.down(id, x, y, t)
                                        change.changedToUpIgnoreConsumed() -> gestures.up(id, t)
                                        change.pressed && change.positionChangeIgnoreConsumed() != Offset.Zero -> gestures.move(id, x, y, t)
                                        else -> emptyList()
                                    },
                                )
                                change.consume()
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                why ?: "Move: one finger\nClick: tap\nRight-click: tap with two fingers\nScroll: two fingers\nDrag: double-tap, hold and move",
                Modifier.padding(24.dp),
                color = if (why == null) Dim else Amber,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
        }
        Row(Modifier.fillMaxWidth().height(88.dp).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PadButton("left") { emit(listOf(buttonEvent(MouseButton.MOUSE_BUTTON_LEFT, it))) }
            PadButton("right") { emit(listOf(buttonEvent(MouseButton.MOUSE_BUTTON_RIGHT, it))) }
        }
    }
}

/** Pressed while touched, so it can be held while another finger moves the pointer. */
@Composable
private fun RowScope.PadButton(label: String, onPress: (Boolean) -> Unit) {
    var down by remember { mutableStateOf(false) }
    Box(
        Modifier.weight(1f).fillMaxHeight()
            .background(if (down) MintTint else Panel, MaterialTheme.shapes.medium)
            .border(1.dp, Line, MaterialTheme.shapes.medium)
            .semantics {
                role = Role.Button
                onClick("$label click") { onPress(true); onPress(false); true }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown().consume()
                    down = true
                    onPress(true)
                    waitForUpOrCancellation()
                    down = false
                    onPress(false)
                }
            },
        contentAlignment = Alignment.Center,
    ) { Text(label, color = Dim, style = MaterialTheme.typography.labelLarge) }
}

/** Big Next and Previous, Start and End; the volume keys turn slides while this is in front. */
@Composable
fun PresentationScreen(app: OmniLinkApp, device: PairedDevice, onBack: () -> Unit) {
    KeepScreenOn()
    val why = inputBlocked(app, device.id)
    val send = { key: PresentationKey -> app.remoteInput.key(device.id, key) }
    val activity = LocalContext.current as? MainActivity
    // Only while allowed: otherwise the volume keys keep changing the volume.
    DisposableEffect(activity, device.id, why == null) {
        val handler = send.takeIf { why == null }
        activity?.volumeKeys = handler
        onDispose { if (activity?.volumeKeys === handler) activity?.volumeKeys = null }
    }

    Column(Modifier.fillMaxSize()) {
        TopBar("Presentation · ${device.name}") { BackButton(onBack) }
        Column(Modifier.weight(1f).padding(start = 20.dp, end = 20.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                why ?: "Volume down: next slide. Volume up: previous.",
                color = if (why == null) Dim else Amber,
                style = MaterialTheme.typography.bodyMedium,
            )
            val enabled = why == null
            Button(
                onClick = { send(PresentationKey.PRESENTATION_KEY_NEXT) },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().weight(2f),
                shape = MaterialTheme.shapes.medium,
            ) { Text("next →", style = MaterialTheme.typography.headlineSmall) }
            OutlinedButton(
                onClick = { send(PresentationKey.PRESENTATION_KEY_PREVIOUS) },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().weight(1f),
                shape = MaterialTheme.shapes.medium,
                border = BorderStroke(1.dp, Line),
            ) { Text("← previous", style = MaterialTheme.typography.titleLarge) }
            Row(Modifier.fillMaxWidth().height(64.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                listOf(PresentationKey.PRESENTATION_KEY_START to "start", PresentationKey.PRESENTATION_KEY_END to "end").forEach { (key, label) ->
                    OutlinedButton(
                        onClick = { send(key) },
                        enabled = enabled,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        shape = MaterialTheme.shapes.medium,
                        border = BorderStroke(1.dp, Line),
                    ) { Text(label) }
                }
            }
        }
    }
}
