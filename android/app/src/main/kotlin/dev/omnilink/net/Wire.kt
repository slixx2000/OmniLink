package dev.omnilink.net

import com.google.protobuf.ByteString
import com.google.protobuf.MessageLite
import dev.omnilink.protocol.v1.Envelope
import dev.omnilink.protocol.v1.Error
import dev.omnilink.protocol.v1.ErrorCode
import dev.omnilink.protocol.v1.ProtocolVersion
import dev.omnilink.protocol.v1.envelope
import dev.omnilink.protocol.v1.protocolVersion
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The protocol version this build speaks. Keep in step with `PROTOCOL_VERSION`
 * in the Rust `olp` crate; the golden test fails if they drift.
 */
val PROTOCOL_VERSION: ProtocolVersion = protocolVersion {
    major = 0
    minor = 1
    patch = 0
}

/**
 * Values of Envelope.message_type. Spelled out rather than derived from class
 * names, which code shrinking would rename.
 */
object Types {
    const val ERROR = "olp.v1.Error"
    const val HELLO = "olp.v1.Hello"
    const val PING = "olp.v1.Ping"
    const val PONG = "olp.v1.Pong"
    const val PAIRING_REQUEST = "olp.v1.PairingRequest"
    const val PAIRING_RESPONSE = "olp.v1.PairingResponse"
    const val PAIRING_REVEAL = "olp.v1.PairingReveal"
    const val PAIRING_CONFIRM = "olp.v1.PairingConfirm"
    const val REVOKE = "olp.v1.Revoke"
    const val BATTERY_STATUS = "olp.v1.BatteryStatus"
    const val CLIPBOARD_SYNC = "olp.v1.ClipboardSync"
    const val CLIPBOARD_TEXT = "olp.v1.ClipboardText"
    const val OPEN_URL = "olp.v1.OpenUrl"
    const val PHONE_NOTIFICATION = "olp.v1.PhoneNotification"
    const val NOTIFICATION_DISMISSED = "olp.v1.NotificationDismissed"
    const val NOTIFICATION_ACTION_INVOKED = "olp.v1.NotificationActionInvoked"
    const val NOTIFICATION_REPLY = "olp.v1.NotificationReply"
    const val NOTIFICATION_REPLIED = "olp.v1.NotificationReplied"
    const val FILE_OFFER = "olp.v1.FileOffer"
    const val FILE_RESPONSE = "olp.v1.FileResponse"
    const val TRANSFER_OPEN = "olp.v1.TransferOpen"
    const val FILE_DONE = "olp.v1.FileDone"
    const val FILE_CANCEL = "olp.v1.FileCancel"
    const val MEDIA_CONTROL = "olp.v1.MediaControl"
    const val MEDIA_STATE = "olp.v1.MediaState"
    const val MEDIA_COMMAND = "olp.v1.MediaCommand"
    const val CALL_STATE = "olp.v1.CallState"
    const val RING_PHONE = "olp.v1.RingPhone"
    const val REMOTE_INPUT_STATE = "olp.v1.RemoteInputState"
    const val REMOTE_INPUT = "olp.v1.RemoteInput"
    const val AGENT_USAGE_SYNC = "olp.v1.AgentUsageSync"
    const val AGENT_USAGE = "olp.v1.AgentUsage"
    const val COMPUTER_STATUS_SYNC = "olp.v1.ComputerStatusSync"
    const val COMPUTER_STATUS = "olp.v1.ComputerStatus"
    const val AGENT_TASK_STATE = "olp.v1.AgentTaskState"
    const val START_AGENT_TASK = "olp.v1.StartAgentTask"
    const val AGENT_TASK_STARTED = "olp.v1.AgentTaskStarted"
    const val AGENT_TASK_ENDED = "olp.v1.AgentTaskEnded"
    const val AGENT_ALERTS_SYNC = "olp.v1.AgentAlertsSync"
    const val AGENT_STATES = "olp.v1.AgentStates"
    const val STREAM_OPEN = "olp.v1.StreamOpen"
    const val PHOTO_LIST_REQUEST = "olp.v1.PhotoListRequest"
    const val PHOTO_LIST = "olp.v1.PhotoList"
    const val PHOTO_REQUEST = "olp.v1.PhotoRequest"
    const val SEND_SMS = "olp.v1.SendSms"
    const val SMS_SENT = "olp.v1.SmsSent"
    const val DESKTOP_THEME = "olp.v1.DesktopTheme"
    const val WALLPAPER_SYNC = "olp.v1.WallpaperSync"
    const val WALLPAPER = "olp.v1.Wallpaper"
    const val WALLPAPER_REQUEST = "olp.v1.WallpaperRequest"
    const val WORKSPACE_MAP_WATCH = "olp.v1.WorkspaceMapWatch"
    const val WORKSPACE_MAP = "olp.v1.WorkspaceMap"
    const val WORKSPACE_COMMAND = "olp.v1.WorkspaceCommand"
    const val SCREENS_REQUEST = "olp.v1.ScreensRequest"
    const val SCREENS = "olp.v1.Screens"
}

/** The peer told us we are no longer (or never were) paired with it. */
class RevokedException : IOException("The other device is no longer paired with this one")

/** Control messages are small. File contents never travel in an Envelope. */
const val MAX_FRAME = 1024 * 1024

private val random = SecureRandom()

fun randomBytes(size: Int): ByteArray = ByteArray(size).also(random::nextBytes)

fun sha256(vararg parts: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").apply { parts.forEach(::update) }.digest()

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

/** The device id belonging to a certificate. */
fun fingerprint(certDer: ByteArray): String = sha256(certDer).toHex()

/** Wraps [message] in an Envelope. [requestId] is the message being answered, or empty. */
fun pack(senderId: String, type: String, message: MessageLite, requestId: String = ""): Envelope =
    envelope {
        messageId = randomBytes(16).toHex()
        this.requestId = requestId
        protocolVersion = PROTOCOL_VERSION
        messageType = type
        this.senderId = senderId
        timestamp = System.currentTimeMillis()
        payload = message.toByteString()
    }

/** Framing: a 4-byte big-endian length followed by the encoded Envelope. */
fun DataOutputStream.writeEnvelope(envelope: Envelope) {
    val body = envelope.toByteArray()
    if (body.size > MAX_FRAME) throw IOException("frame too large")
    writeInt(body.size)
    write(body)
    flush()
}

fun DataInputStream.readEnvelope(): Envelope {
    val length = readInt()
    if (length < 0 || length > MAX_FRAME) throw IOException("frame too large: $length bytes")
    val body = ByteArray(length)
    readFully(body)
    return Envelope.parseFrom(body)
}

/** Returns the payload if the envelope carries [type]; otherwise explains why not. */
fun Envelope.expect(type: String): ByteString {
    if (protocolVersion.major != PROTOCOL_VERSION.major) {
        throw IOException("Unsupported protocol version ${protocolVersion.major}.${protocolVersion.minor}")
    }
    if (messageType == Types.REVOKE) throw RevokedException()
    if (messageType == Types.ERROR && type != Types.ERROR) {
        val error = Error.parseFrom(payload)
        if (error.code == ErrorCode.ERROR_CODE_UNAUTHORIZED) throw RevokedException()
        throw IOException("The other device reported ${error.code}: ${error.message}")
    }
    if (messageType != type) throw IOException("expected $type, got $messageType")
    return payload
}
