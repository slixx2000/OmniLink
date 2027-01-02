package dev.omnilink

import dev.omnilink.net.FileSource
import dev.omnilink.net.Identity
import dev.omnilink.net.Inbox
import dev.omnilink.net.Outcome
import dev.omnilink.net.Partial
import dev.omnilink.net.Progress
import dev.omnilink.net.Transfers
import dev.omnilink.net.safeName
import dev.omnilink.net.Link
import dev.omnilink.net.LinkState
import dev.omnilink.net.OlpConnection
import dev.omnilink.net.PROTOCOL_VERSION
import dev.omnilink.net.Pairing
import dev.omnilink.net.TrustStore
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.Envelope
import dev.omnilink.protocol.v1.FileOffer
import dev.omnilink.protocol.v1.Error
import dev.omnilink.protocol.v1.ErrorCode
import dev.omnilink.protocol.v1.Ping
import dev.omnilink.protocol.v1.Revoke
import dev.omnilink.protocol.v1.RingPhone
import dev.omnilink.protocol.v1.RemoteInputState
import dev.omnilink.protocol.v1.PresentationKey
import dev.omnilink.protocol.v1.DeviceType
import dev.omnilink.protocol.v1.batteryStatus
import dev.omnilink.protocol.v1.callState
import dev.omnilink.protocol.v1.clipboardSync
import dev.omnilink.protocol.v1.clipboardText
import dev.omnilink.protocol.v1.deviceInfo
import dev.omnilink.protocol.v1.MediaAction
import dev.omnilink.protocol.v1.mediaCommand
import dev.omnilink.protocol.v1.mediaControl
import dev.omnilink.protocol.v1.notificationDismissed
import dev.omnilink.protocol.v1.openUrl
import com.google.protobuf.ByteString
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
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
    /** Where the daemon saves received files. */
    private val downloads = File(dataDir, "Downloads").apply { mkdirs() }
    /** The daemon's session bus: none, unless a test starts a private one. */
    private var bus = "unix:path=/nonexistent"
    private var dbusDaemon: Process? = null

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

    private fun omnilinkd(vararg args: String, mergeErrors: Boolean = false): Process =
        ProcessBuilder(daemonBinary.path, *args)
            .apply {
                environment()["XDG_DATA_HOME"] = dataDir.path
                environment()["XDG_STATE_HOME"] = dataDir.path // agent usage records (4.6)
                environment()["XDG_CONFIG_HOME"] = dataDir.path // gestures.conf, and the user's real Herdr (4.13)
                environment().keys.removeAll { it.startsWith("HERDR_") }
                // Keep the test daemon off the user's real session bus.
                environment()["DBUS_SESSION_BUS_ADDRESS"] = bus
                environment()["XDG_DOWNLOAD_DIR"] = downloads.path
                // And off the user's real clipboard: no Wayland display to find.
                environment().remove("WAYLAND_DISPLAY")
                environment()["XDG_RUNTIME_DIR"] = dataDir.path
            }
            .apply { if (mergeErrors) redirectErrorStream(true) else redirectError(ProcessBuilder.Redirect.INHERIT) }
            .start()

    private fun startDaemon(vararg args: String): Daemon =
        Daemon(omnilinkd("--no-mdns", "--port", port.toString(), *args)).also {
            daemon = it
            it.await("Listening on port ")
        }

    @After
    fun stopDaemon() {
        daemon?.process?.destroyForcibly()
        dbusDaemon?.destroyForcibly()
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
    fun mediaCommandNeedsControl() = runBlocking {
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

        // Control off, as a phone sends after Hello by default: the desktop refuses the command and stays connected.
        // (Control on would act on the desktop's real player, so it is checked by hand, not here.)
        val link = Link(desktopId, identity, own, trust, pingIntervalMs = 200) { InetSocketAddress("127.0.0.1", port) }
        val errors = Channel<Envelope>(Channel.UNLIMITED)
        link.on(Types.ERROR) { errors.send(it) }
        link.whileConnected { link.send(Types.MEDIA_CONTROL, mediaControl { enabled = false }) }
        val job = launch(Dispatchers.Default) { link.run() }
        withTimeout(20_000) { link.state.first { it is LinkState.Connected } }

        link.send(Types.MEDIA_COMMAND, mediaCommand { action = MediaAction.MEDIA_ACTION_PLAY_PAUSE })
        val error = Error.parseFrom(withTimeout(20_000) { errors.receive() }.payload)
        assertEquals(ErrorCode.ERROR_CODE_INVALID, error.code)
        assertTrue(link.state.value is LinkState.Connected)
        job.cancelAndJoin()
    }

    @Test
    fun callStateIsUnderstood() = runBlocking {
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

        // The daemon answers nothing to CallState (its players are on a private bus, so none is paused), so a
        // MediaCommand with control off follows it: the first Error must be that command's INVALID, not an
        // UNSUPPORTED_MESSAGE for the CallState.
        val link = Link(desktopId, identity, own, trust, pingIntervalMs = 200) { InetSocketAddress("127.0.0.1", port) }
        val errors = Channel<Envelope>(Channel.UNLIMITED)
        link.on(Types.ERROR) { errors.send(it) }
        link.whileConnected { link.send(Types.MEDIA_CONTROL, mediaControl { enabled = false }) }
        val job = launch(Dispatchers.Default) { link.run() }
        withTimeout(20_000) { link.state.first { it is LinkState.Connected } }

        link.send(Types.CALL_STATE, callState { inCall = true })
        link.send(Types.CALL_STATE, callState { inCall = false })
        val command = link.send(Types.MEDIA_COMMAND, mediaCommand { action = MediaAction.MEDIA_ACTION_PLAY_PAUSE })
        val envelope = withTimeout(20_000) { errors.receive() }
        val error = Error.parseFrom(envelope.payload)
        assertEquals("${error.code}: ${error.message}", ErrorCode.ERROR_CODE_INVALID, error.code)
        assertEquals(command, envelope.requestId)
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

    /** Pairs a fresh test identity with a daemon in pairing mode; returns a link to it, not yet running. */
    private suspend fun pairedLink(): Link {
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
        return Link(desktopId, identity, own, trust, pingIntervalMs = 200) { InetSocketAddress("127.0.0.1", port) }
    }

    /**
     * Received files land in [dir] as Download/OmniLink would on a phone. Like a fresh MediaStore entry, a new
     * partial has no file to read until something is written. [slow] writes at about 3 MB/s.
     */
    private class DirInbox(val dir: File, val slow: Boolean = false) : Inbox {
        override fun free() = Long.MAX_VALUE
        override fun create(offer: FileOffer): Partial {
            val part = File(dir, offer.transferId + ".part")
            return object : Partial {
                override val length get() = part.length()
                override fun read() = part.inputStream()
                override fun append(): OutputStream = FileOutputStream(part, true).let { out ->
                    if (!slow) out else object : FilterOutputStream(out) {
                        override fun write(b: ByteArray, off: Int, len: Int) {
                            Thread.sleep(20)
                            out.write(b, off, len)
                        }
                    }
                }
                override fun commit() = File(dir, safeName(offer.name)).also { assertTrue(part.renameTo(it)) }.path
                override fun discard() { part.delete() }
            }
        }
    }

    private class LocalFile(val file: File) : FileSource {
        override val name: String = file.name
        override val mimeType = "text/plain"
        override fun open(offset: Long) = file.inputStream().also { it.channel.position(offset) }
        override fun close() = Unit
    }

    @Test
    fun fileReachesDesktop() = runBlocking {
        assumeTrue("daemon not built", daemonBinary.canExecute())
        val link = pairedLink()
        val outcomes = Channel<Outcome>(Channel.UNLIMITED)
        val unsupported = CompletableDeferred<Unit>()
        link.on(Types.ERROR) {
            if (Error.parseFrom(it.payload).code == ErrorCode.ERROR_CODE_UNSUPPORTED_MESSAGE) unsupported.complete(Unit)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transfers = Transfers(link, DirInbox(dataDir), scope, replyTimeoutMs = 20_000) { p -> p.outcome?.let { outcomes.trySend(it) } }
        val job = launch(Dispatchers.Default) { link.run() }
        try {
            withTimeout(20_000) { link.state.first { it is LinkState.Connected } }

            // Several chunks, so the data connection streams rather than sending one write.
            val content = "omnilink-test file line\n".repeat(40_000)
            val file = File(dataDir, "omnilink-test.txt").apply { writeText(content) }
            transfers.send(LocalFile(file))
            val outcome = withTimeout(40_000) {
                select<Outcome?> {
                    outcomes.onReceive { it }
                    unsupported.onAwait { null }
                }
            }
            assumeTrue("the daemon does not handle FileOffer yet (UNSUPPORTED_MESSAGE)", outcome != null)
            assertEquals(Outcome.Sent, outcome)
            assertEquals(content, File(downloads, "omnilink-test.txt").readText())
            assertTrue(link.state.value is LinkState.Connected)
        } finally {
            scope.cancel()
            job.cancelAndJoin()
        }
    }

    @Test
    fun interruptedSendResumes() = runBlocking {
        assumeTrue("daemon not built", daemonBinary.canExecute())
        val link = pairedLink()
        val outcomes = Channel<Outcome>(Channel.UNLIMITED)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transfers = Transfers(link, DirInbox(dataDir), scope, replyTimeoutMs = 20_000) { p -> p.outcome?.let { outcomes.trySend(it) } }
        val job = launch(Dispatchers.Default) { link.run() }
        try {
            withTimeout(20_000) { link.state.first { it is LinkState.Connected } }
            val content = "omnilink-test resume line\n".repeat(40_000)
            val file = File(dataDir, "omnilink-resume.txt").apply { writeText(content) }
            // Opened once to hash, then for the first attempt, which breaks after 300 kB; the retry asks where to go on.
            val offsets = mutableListOf<Long>()
            val source = object : FileSource by LocalFile(file) {
                override fun open(offset: Long): InputStream {
                    offsets += offset
                    val stream = file.inputStream().also { it.channel.position(offset) }
                    if (offsets.size != 2) return stream
                    return object : FilterInputStream(stream) {
                        var read = 0
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (read >= 300_000) throw IOException("simulated drop")
                            return super.read(b, off, minOf(len, 300_000 - read)).also { read += it }
                        }
                    }
                }
            }
            transfers.send(source)
            assertEquals(Outcome.Sent, withTimeout(60_000) { outcomes.receive() })
            assertEquals(content, File(downloads, "omnilink-resume.txt").readText())
            assertEquals(3, offsets.size)
            assertTrue("resumed from ${offsets[2]}", offsets[2] in 1..300_000)
        } finally {
            scope.cancel()
            job.cancelAndJoin()
        }
    }

    @Test
    fun fileReachesPhone() = runBlocking {
        assumeTrue("daemon not built", daemonBinary.canExecute())
        privateBus()
        val link = pairedLink()
        val outcomes = Channel<Outcome>(Channel.UNLIMITED)
        val phone = File(dataDir, "phone").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        Transfers(link, DirInbox(phone), scope, replyTimeoutMs = 20_000) { p -> p.outcome?.let { outcomes.trySend(it) } }
        val job = launch(Dispatchers.Default) { link.run() }
        try {
            withTimeout(20_000) { link.state.first { it is LinkState.Connected } }

            val content = "omnilink-test screenshot stand-in\n".repeat(30_000)
            val file = File(dataDir, "omnilink-test-to-phone.txt").apply { writeText(content) }
            val cli = omnilinkd("send-file", file.path)
            val outcome = withTimeout(40_000) { outcomes.receive() }
            assertTrue("$outcome", outcome is Outcome.Received)
            assertEquals(content, File((outcome as Outcome.Received).location).readText())
            assertTrue(cli.waitFor(20, TimeUnit.SECONDS))
            assertEquals(0, cli.exitValue())
        } finally {
            scope.cancel()
            job.cancelAndJoin()
        }
    }

    @Test
    fun desktopCancelIsReported() = runBlocking {
        assumeTrue("daemon not built", daemonBinary.canExecute())
        privateBus()
        val link = pairedLink()
        val reports = Channel<Progress>(Channel.UNLIMITED)
        val phone = File(dataDir, "phone").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        Transfers(link, DirInbox(phone, slow = true), scope, replyTimeoutMs = 20_000) { reports.trySend(it) }
        val job = launch(Dispatchers.Default) { link.run() }
        try {
            withTimeout(20_000) { link.state.first { it is LinkState.Connected } }
            val file = File(dataDir, "omnilink-test-cancel.bin").apply { writeBytes(ByteArray(30_000_000)) }
            val cli = omnilinkd("send-file", file.path)
            withTimeout(40_000) { while (reports.receive().bytes < 1_000_000) Unit }
            // Ctrl-C on send-file cancels the transfer on the computer, mid-stream.
            // Process.pid() exists on the test JVM but not in the Android API the tests compile against.
            val pid = Process::class.java.getMethod("pid").invoke(cli)
            assertEquals(0, ProcessBuilder("kill", "-INT", pid.toString()).start().waitFor())
            val outcome = withTimeout(20_000) {
                var report = reports.receive()
                while (report.outcome == null) report = reports.receive()
                report.outcome
            }
            assertEquals(Outcome.Failed("Cancelled on the computer"), outcome)
            withTimeout(5_000) { while (phone.list()!!.isNotEmpty()) delay(50) }
        } finally {
            scope.cancel()
            job.cancelAndJoin()
        }
    }

    @Test
    fun desktopRingsAndStopsPhone() = runBlocking {
        assumeTrue("daemon not built", daemonBinary.canExecute())
        privateBus()
        val usage = omnilinkd("ring", mergeErrors = true).inputStream.bufferedReader().readText()
        assumeTrue("the daemon has no ring yet", "unknown argument ring" !in usage)
        val link = pairedLink()
        val rings = Channel<Boolean>(Channel.UNLIMITED)
        link.on(Types.RING_PHONE) { rings.trySend(RingPhone.parseFrom(it.payload).ring) }
        val job = launch(Dispatchers.Default) { link.run() }
        try {
            withTimeout(20_000) { link.state.first { it is LinkState.Connected } }
            for ((args, ring) in listOf(arrayOf("ring") to true, arrayOf("ring", "--stop") to false)) {
                val cli = omnilinkd(*args)
                assertTrue(cli.waitFor(20, TimeUnit.SECONDS))
                assertEquals(0, cli.exitValue())
                assertEquals(ring, withTimeout(20_000) { rings.receive() })
            }
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun remoteInputNeedsPermission() = runBlocking {
        assumeTrue("daemon not built", daemonBinary.canExecute())
        val link = pairedLink()
        val states = Channel<RemoteInputState>(Channel.UNLIMITED)
        val errors = Channel<Envelope>(Channel.UNLIMITED)
        link.on(Types.REMOTE_INPUT_STATE) { states.send(RemoteInputState.parseFrom(it.payload)) }
        link.on(Types.ERROR) { errors.send(it) }
        val job = launch(Dispatchers.Default) { link.run() }
        try {
            withTimeout(20_000) { link.state.first { it is LinkState.Connected } }
            // "Allow remote input" is off by default, so the state after Hello says not allowed...
            assertFalse(withTimeout(20_000) { states.receive() }.allowed)
            // ...and input sent anyway is refused, without dropping the session. (Allowed input would move the
            // test machine's real pointer, so that is checked by hand.)
            val sent = link.send(Types.REMOTE_INPUT, keyEvent(PresentationKey.PRESENTATION_KEY_NEXT))
            val envelope = withTimeout(20_000) { errors.receive() }
            val error = Error.parseFrom(envelope.payload)
            assertEquals("${error.code}: ${error.message}", ErrorCode.ERROR_CODE_INVALID, error.code)
            assertEquals(sent, envelope.requestId)
            assertTrue(link.state.value is LinkState.Connected)
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test
    fun screensNeedPermission() = runBlocking {
        assumeTrue("daemon not built", daemonBinary.canExecute())
        val link = pairedLink()
        val screens = ComputerScreens()
        screens.attach("computer", link)
        val job = launch(Dispatchers.Default) { link.run() }
        try {
            withTimeout(20_000) { link.state.first { it is LinkState.Connected } }
            // "Allow viewing screens" is off by default: an answer, with the reason and nothing else.
            val answer = screens.request("computer", null, 960)
            assertEquals("off", answer.unavailable)
            assertEquals(0, answer.screensCount)
            assertTrue(link.state.value is LinkState.Connected)
        } finally {
            job.cancelAndJoin()
        }
    }

    /** Starts a private session bus for the daemon (skipping without dbus-daemon or a daemon without send-file). */
    private fun privateBus() {
        val dbus = listOf("/usr/bin/dbus-daemon", "/bin/dbus-daemon").map(::File).firstOrNull { it.canExecute() }
        assumeTrue("dbus-daemon not installed", dbus != null)
        val usage = omnilinkd("send-file", mergeErrors = true).inputStream.bufferedReader().readText()
        assumeTrue("the daemon has no send-file yet", "unknown argument send-file" !in usage)
        dbusDaemon = ProcessBuilder(dbus!!.path, "--session", "--print-address", "--nofork")
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        bus = dbusDaemon!!.inputStream.bufferedReader().readLine().trim()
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
