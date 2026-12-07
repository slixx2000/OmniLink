package dev.omnilink

import dev.omnilink.net.Identity
import dev.omnilink.net.Link
import dev.omnilink.net.LinkState
import dev.omnilink.net.OlpConnection
import dev.omnilink.net.PROTOCOL_VERSION
import dev.omnilink.net.Pairing
import dev.omnilink.net.TrustStore
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.Envelope
import dev.omnilink.protocol.v1.Error
import dev.omnilink.protocol.v1.ErrorCode
import dev.omnilink.protocol.v1.Ping
import dev.omnilink.protocol.v1.Revoke
import dev.omnilink.protocol.v1.DeviceType
import dev.omnilink.protocol.v1.batteryStatus
import dev.omnilink.protocol.v1.clipboardSync
import dev.omnilink.protocol.v1.clipboardText
import dev.omnilink.protocol.v1.deviceInfo
import dev.omnilink.protocol.v1.notificationDismissed
import dev.omnilink.protocol.v1.openUrl
import com.google.protobuf.ByteString
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The Phase 1 vertical slice, Kotlin client against the real Rust daemon over
 * loopback TLS: pair, connect, reconnect after the daemon restarts, revoke.
 * Skipped unless the daemon is built (`cargo build` in desktop/).
 */
class SliceTest {
    private val daemonBinary = File("../../desktop/target/debug/omnilinkd")
    private val dataDir: File = Files.createTempDirectory("omnilink-test").toFile()
    private val port = ServerSocket(0).use { it.localPort }
    private var daemon: Daemon? = null

    private class Daemon(val process: Process) {
        val lines = LinkedBlockingQueue<String>()

        init {
            thread(isDaemon = true) { process.inputStream.bufferedReader().forEachLine(lines::add) }
        }

        /** Waits for a line of daemon output starting with [prefix] and returns the rest of it. */
        fun await(prefix: String): String {
            while (true) {
                val line = lines.poll(20, TimeUnit.SECONDS) ?: error("daemon never printed \"$prefix\"")
                if (line.startsWith(prefix)) return line.removePrefix(prefix)
            }
        }
    }

    private fun omnilinkd(vararg args: String): Process =
        ProcessBuilder(daemonBinary.path, *args)
            .apply {
                environment()["XDG_DATA_HOME"] = dataDir.path
                // Keep the test daemon off the user's real session bus.
                environment()["DBUS_SESSION_BUS_ADDRESS"] = "unix:path=/nonexistent"
                // And off the user's real clipboard: no Wayland display to find.
                environment().remove("WAYLAND_DISPLAY")
                environment()["XDG_RUNTIME_DIR"] = dataDir.path
            }
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()

    private fun startDaemon(vararg args: String): Daemon =
        Daemon(omnilinkd("--no-mdns", "--port", port.toString(), *args)).also {
            daemon = it
            it.await("Listening on port ")
        }

    @After
    fun stopDaemon() {
        daemon?.process?.destroyForcibly()
        dataDir.deleteRecursively()
    }

    /** A throwaway identity; on a phone this comes from the AndroidKeyStore. */
    private fun testIdentity(): Identity {
        val file = File(dataDir, "phone.p12")
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val exit = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "id", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=omnilink", "-validity", "3650", "-storetype", "PKCS12",
            "-keystore", file.path, "-storepass", "testpass",
        ).inheritIO().start().waitFor()
        assertEquals(0, exit)
        val keyStore = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, "testpass".toCharArray()) } }
        return Identity(keyStore, "id", "testpass".toCharArray())
    }

    private class MemoryTrust : TrustStore {
        val devices = ConcurrentHashMap<String, String>()
        override fun isTrusted(deviceId: String) = devices.containsKey(deviceId)
        override fun trust(deviceId: String, name: String) { devices[deviceId] = name }
        override fun revoke(deviceId: String) { devices.remove(deviceId) }
    }

    @Test
    fun pairConnectReconnectRevoke() = runBlocking {
        assumeTrue("daemon not built", daemonBinary.canExecute())
        val identity = testIdentity()
        val trust = MemoryTrust()
        val own = deviceInfo {
            deviceId = identity.deviceId
            name = "Test Phone"
            type = DeviceType.DEVICE_TYPE_PHONE
            protocolVersion = PROTOCOL_VERSION
        }

        // Pair. Both sides must show the same code; the desktop user answers on the terminal.
        var running = startDaemon("--pair", "--name", "Test Desktop")
        val desktopId = OlpConnection.connect(identity, own, trust, "127.0.0.1", port).use { connection ->
            val paired = connection.pair { prompt ->
                assertEquals("Test Desktop", prompt.deviceName)
                assertEquals(running.await("Code: "), prompt.code)
                running.process.outputStream.apply { write("y\n".toByteArray()); flush() }
                true
            }
            assertTrue(paired)
            connection.peerId
        }
        assertTrue(trust.isTrusted(desktopId))

        // The link connects and exchanges messages.
        val link = Link(desktopId, identity, own, trust, pingIntervalMs = 200) {
            InetSocketAddress("127.0.0.1", port)
        }
        val job = launch(Dispatchers.Default) { link.run() }
        withTimeout(20_000) { link.state.first { it is LinkState.Connected } }

        // Messages go both ways outside the ping cycle: the daemon answers a type it does not know.
        val errors = Channel<Envelope>(Channel.UNLIMITED)
        link.on(Types.ERROR) { errors.send(it) }
        link.send("olp.v1.NotAMessage", Ping.getDefaultInstance())
        val error = withTimeout(20_000) { errors.receive() }
        assertEquals(ErrorCode.ERROR_CODE_UNSUPPORTED_MESSAGE, Error.parseFrom(error.payload).code)
        assertTrue(link.state.value is LinkState.Connected)

        // The daemon goes away: the link notices, then reconnects without pairing again.
        running.process.destroyForcibly().waitFor()
        withTimeout(20_000) { link.state.first { it is LinkState.Disconnected } }
        running = startDaemon()
        withTimeout(40_000) { link.state.first { it is LinkState.Connected } }

        // Revoked on the desktop: the link stops and the phone forgets the pairing.
        assertEquals(0, omnilinkd("unpair", identity.deviceId).waitFor())
        withTimeout(20_000) { link.state.first { it is LinkState.Unpaired } }
        assertFalse(trust.isTrusted(desktopId))
        job.cancelAndJoin()
    }

    @Test
    fun batteryReachesDesktop() = runBlocking {
        assumeTrue("daemon not built", daemonBinary.canExecute())
        val identity = testIdentity()
        val trust = MemoryTrust()
        val own = deviceInfo { deviceId = identity.deviceId; name = "Test Phone" }
        val running = startDaemon("--pair")
        val desktopId = OlpConnection.connect(identity, own, trust, "127.0.0.1", port).use { connection ->
            assertTrue(connection.pair {
                running.await("Code: ")
                running.process.outputStream.apply { write("y\n".toByteArray()); flush() }
                true
            })
            connection.peerId
        }

        // As Battery.reportOn does: a reading right after Hello. The desktop answers only a bad one.
        val link = Link(desktopId, identity, own, trust, pingIntervalMs = 200) { InetSocketAddress("127.0.0.1", port) }
        val errors = Channel<Envelope>(Channel.UNLIMITED)
        link.on(Types.ERROR) { errors.send(it) }
        link.whileConnected { link.send(Types.BATTERY_STATUS, batteryStatus { percent = 80; charging = true }) }
        val job = launch(Dispatchers.Default) { link.run() }
        withTimeout(20_000) { link.state.first { it is LinkState.Connected } }

        link.send(Types.BATTERY_STATUS, batteryStatus { percent = 150 })
        // Errors arrive in order, so this is the answer to the bad reading, not the good one.
        val error = Error.parseFrom(withTimeout(20_000) { errors.receive() }.payload)
        assertEquals(ErrorCode.ERROR_CODE_INVALID, error.code)
        assertTrue(link.state.value is LinkState.Connected)
        job.cancelAndJoin()
    }

    @Test
    fun clipboardTextNeedsSync() = runBlocking {
        assumeTrue("daemon not built", daemonBinary.canExecute())
        val identity = testIdentity()
        val trust = MemoryTrust()
        val own = deviceInfo { deviceId = identity.deviceId; name = "Test Phone" }
        val running = startDaemon("--pair")
        val desktopId = OlpConnection.connect(identity, own, trust, "127.0.0.1", port).use { connection ->
            assertTrue(connection.pair {
                running.await("Code: ")
                running.process.outputStream.apply { write("y\n".toByteArray()); flush() }
                true
            })
            connection.peerId
        }

        // Sync off, as a phone sends after Hello by default: the desktop refuses text and stays connected.
        // (Sync on would put the text on the desktop clipboard, so it is checked by hand, not here.)
        val link = Link(desktopId, identity, own, trust, pingIntervalMs = 200) { InetSocketAddress("127.0.0.1", port) }
        val errors = Channel<Envelope>(Channel.UNLIMITED)
        link.on(Types.ERROR) { errors.send(it) }
        link.whileConnected { link.send(Types.CLIPBOARD_SYNC, clipboardSync { enabled = false }) }
        val job = launch(Dispatchers.Default) { link.run() }
        withTimeout(20_000) { link.state.first { it is LinkState.Connected } }

        link.send(Types.CLIPBOARD_TEXT, clipboardText { text = "omnilink-test-1" })
        val error = Error.parseFrom(withTimeout(20_000) { errors.receive() }.payload)
        assertEquals(ErrorCode.ERROR_CODE_INVALID, error.code)
        assertTrue(link.state.value is LinkState.Connected)
        job.cancelAndJoin()
    }

    @Test
    fun invalidLinkIsRefused() = runBlocking {
        assumeTrue("daemon not built", daemonBinary.canExecute())
        val identity = testIdentity()
        val trust = MemoryTrust()
        val own = deviceInfo { deviceId = identity.deviceId; name = "Test Phone" }
        val running = startDaemon("--pair")
        val desktopId = OlpConnection.connect(identity, own, trust, "127.0.0.1", port).use { connection ->
            assertTrue(connection.pair {
                running.await("Code: ")
                running.process.outputStream.apply { write("y\n".toByteArray()); flush() }
                true
            })
            connection.peerId
        }

        // Only refusals: a valid URL would make this real daemon open the user's browser, so that is checked by hand.
        val link = Link(desktopId, identity, own, trust, pingIntervalMs = 200) { InetSocketAddress("127.0.0.1", port) }
        val errors = Channel<Envelope>(Channel.UNLIMITED)
        link.on(Types.ERROR) { errors.send(it) }
        val job = launch(Dispatchers.Default) { link.run() }
        withTimeout(20_000) { link.state.first { it is LinkState.Connected } }

        for (bad in listOf("file:///etc/passwd", "javascript:alert(1)", "https://example.com/a b")) {
            link.send(Types.OPEN_URL, openUrl { url = bad })
            val error = Error.parseFrom(withTimeout(20_000) { errors.receive() }.payload)
            assertEquals(bad, ErrorCode.ERROR_CODE_INVALID, error.code)
        }
        assertTrue(link.state.value is LinkState.Connected)
        job.cancelAndJoin()
    }

    @Test
    fun phoneNotificationIsAccepted() = runBlocking {
        assumeTrue("daemon not built", daemonBinary.canExecute())
        val identity = testIdentity()
        val trust = MemoryTrust()
        val own = deviceInfo { deviceId = identity.deviceId; name = "Test Phone" }
        val running = startDaemon("--pair")
        val desktopId = OlpConnection.connect(identity, own, trust, "127.0.0.1", port).use { connection ->
            assertTrue(connection.pair {
                running.await("Code: ")
                running.process.outputStream.apply { write("y\n".toByteArray()); flush() }
                true
            })
            connection.peerId
        }

        // This daemon has no notification server to show it on, so the check is only that it
        // knows the messages (it may answer INVALID for want of a server) and stays connected.
        val link = Link(desktopId, identity, own, trust, pingIntervalMs = 200) { InetSocketAddress("127.0.0.1", port) }
        val errors = Channel<Envelope>(Channel.UNLIMITED)
        link.on(Types.ERROR) { errors.send(it) }
        val job = launch(Dispatchers.Default) { link.run() }
        withTimeout(20_000) { link.state.first { it is LinkState.Connected } }

        val posted = Posted("0|com.example|1|null|10", "com.example", "OmniLink test", "omnilink-test-1", 1_000)
        link.send(Types.PHONE_NOTIFICATION, phoneNotification(posted, "Example", ByteString.EMPTY))
        link.send(Types.NOTIFICATION_DISMISSED, notificationDismissed { key = posted.key })
        val probe = link.send("olp.v1.NotAMessage", Ping.getDefaultInstance())
        while (true) {
            val reply = withTimeout(20_000) { errors.receive() }
            if (reply.requestId == probe) break
            assertNotEquals(ErrorCode.ERROR_CODE_UNSUPPORTED_MESSAGE, Error.parseFrom(reply.payload).code)
        }
        assertTrue(link.state.value is LinkState.Connected)
        job.cancelAndJoin()
    }

    @Test
    fun unpairedDeviceIsRefused() = runBlocking {
        assumeTrue("daemon not built", daemonBinary.canExecute())
        val identity = testIdentity()
        val trust = MemoryTrust()
        val own = deviceInfo { deviceId = identity.deviceId; name = "Test Phone" }
        startDaemon() // not in pairing mode

        OlpConnection.connect(identity, own, trust, "127.0.0.1", port).use { connection ->
            assertTrue(runCatching { connection.pair { true } }.isFailure)
            assertFalse(trust.isTrusted(connection.peerId))
        }
        // Even a client that wrongly believes it is paired is turned away, and then forgets.
        OlpConnection.connect(identity, own, trust, "127.0.0.1", port).use { connection ->
            trust.trust(connection.peerId, "Test Desktop")
            assertTrue(runCatching { connection.openSession() }.isFailure)
            assertFalse(trust.isTrusted(connection.peerId))
        }
    }

    @Test
    fun phoneRevokeReachesDesktop() = runBlocking {
        assumeTrue("daemon not built", daemonBinary.canExecute())
        val identity = testIdentity()
        val trust = MemoryTrust()
        val own = deviceInfo { deviceId = identity.deviceId; name = "Test Phone" }
        val running = startDaemon("--pair")

        OlpConnection.connect(identity, own, trust, "127.0.0.1", port).use { connection ->
            assertTrue(connection.pair {
                running.await("Code: ")
                running.process.outputStream.apply { write("y\n".toByteArray()); flush() }
                true
            })
            val session = connection.openSession()
            assertTrue(pairedOnDesktop().contains(identity.deviceId))
            session.send(Types.REVOKE, Revoke.getDefaultInstance())
            // The daemon forgets the phone, then hangs up; waiting for that makes the check below safe.
            assertTrue(runCatching { session.run(pingIntervalMs = 60_000) }.isFailure)
        }
        assertFalse(pairedOnDesktop().contains(identity.deviceId))
    }

    private fun pairedOnDesktop(): String =
        omnilinkd("devices").inputStream.bufferedReader().readText()

    /** The same vector is asserted in the daemon (pairing.rs). */
    @Test
    fun pairingCodeMatchesSharedVector() {
        val one = ByteArray(32) { 1 }
        val two = ByteArray(32) { 2 }
        val code = Pairing.code("initiator-cert".toByteArray(), "responder-cert".toByteArray(), one, two)
        assertEquals("822509", code)
        assertNotEquals(code, Pairing.code("responder-cert".toByteArray(), "initiator-cert".toByteArray(), one, two))
    }

    @Test
    fun parsesManualAddresses() {
        assertEquals("192.168.1.20" to DEFAULT_PORT, parseAddress(" 192.168.1.20 "))
        assertEquals("desk.local" to 5000, parseAddress("desk.local:5000"))
        assertEquals("fe80::1" to DEFAULT_PORT, parseAddress("fe80::1"))
    }

    @Test
    fun reflowsTheLicence() {
        val text = "---\nTITLE Version 1\n---\n\nDISCLAIMER\nTHE SOFTWARE IS\nPROVIDED.\n\nPlain text\nwraps."
        assertEquals("TITLE Version 1\n\nDISCLAIMER\nTHE SOFTWARE IS PROVIDED.\n\nPlain text wraps.", reflow(text))
    }
}
