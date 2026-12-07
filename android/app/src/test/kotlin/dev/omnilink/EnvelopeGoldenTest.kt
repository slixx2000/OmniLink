package dev.omnilink

import dev.omnilink.net.PROTOCOL_VERSION
import dev.omnilink.protocol.v1.DeviceInfo
import dev.omnilink.protocol.v1.DeviceType
import dev.omnilink.protocol.v1.Envelope
import dev.omnilink.protocol.v1.deviceInfo
import dev.omnilink.protocol.v1.envelope
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rust and Kotlin must agree byte for byte on the wire format.
 * The golden file is written by the Rust side: `OLP_UPDATE_GOLDEN=1 cargo test -p olp`.
 */
class EnvelopeGoldenTest {
    /** Must build exactly the same message as `fixed_envelope` in desktop/protocol/src/lib.rs. */
    private fun fixedEnvelope(): Envelope {
        val device = deviceInfo {
            deviceId = "device-a"
            name = "Test Phone"
            type = DeviceType.DEVICE_TYPE_PHONE
            protocolVersion = PROTOCOL_VERSION
            capabilities += listOf("transfer", "clipboard")
        }
        return envelope {
            messageId = "msg-1"
            requestId = "req-1"
            protocolVersion = PROTOCOL_VERSION
            messageType = "olp.v1.DeviceInfo"
            senderId = "device-a"
            timestamp = 1_700_000_000_000
            payload = device.toByteString()
        }
    }

    @Test
    fun envelopeMatchesGolden() {
        // Unit tests run with the module directory (android/app) as working directory.
        val golden = File("../../protocol/testdata/envelope.bin").readBytes()
        assertArrayEquals("encoding differs from golden file", golden, fixedEnvelope().toByteArray())

        val decoded = Envelope.parseFrom(golden)
        assertEquals(fixedEnvelope(), decoded)
        assertEquals(DeviceType.DEVICE_TYPE_PHONE, DeviceInfo.parseFrom(decoded.payload).type)
    }
}
