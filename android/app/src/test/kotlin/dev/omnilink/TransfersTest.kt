package dev.omnilink

import com.google.protobuf.ByteString
import dev.omnilink.net.WriteFailed
import dev.omnilink.net.answer
import dev.omnilink.net.copyExactly
import dev.omnilink.net.measure
import dev.omnilink.net.safeName
import dev.omnilink.net.sha256
import dev.omnilink.protocol.v1.fileOffer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** File transfer without sockets or Android: the receiver's answer, copying with the checksum, and names. */
class TransfersTest {
    private val data = ByteArray(200_000) { (it * 31).toByte() }
    private val offer = fileOffer {
        transferId = "t1"
        name = "a.bin"
        size = data.size.toLong()
        sha256 = ByteString.copyFrom(sha256(data))
    }

    @Test
    fun answersWithTheResumeOffset() {
        val fresh = answer(offer, held = 0, free = Long.MAX_VALUE)
        assertTrue(fresh.accepted)
        assertEquals("t1", fresh.transferId)
        assertEquals(0, fresh.offset)

        assertEquals(70_000, answer(offer, held = 70_000, free = Long.MAX_VALUE).offset)
        // A partial as long as the file still gets a data connection, with nothing on it.
        assertEquals(offer.size, answer(offer, held = offer.size, free = 0).offset)
    }

    @Test
    fun refusesWhenTheRestDoesNotFit() {
        val refused = answer(offer, held = 0, free = offer.size - 1)
        assertFalse(refused.accepted)
        assertTrue(refused.reason.isNotEmpty())
        // What is already held does not need room again.
        assertTrue(answer(offer, held = 100_000, free = offer.size - 100_000).accepted)
    }

    @Test
    fun resumedCopyHashesToTheWholeFile() {
        val (size, sha) = measure(ByteArrayInputStream(data))
        assertEquals(data.size.toLong(), size)
        assertArrayEquals(sha256(data), sha)

        // The receiver hashes the part it holds, then the rest as it arrives.
        val digest = MessageDigest.getInstance("SHA-256")
        copyExactly(ByteArrayInputStream(data, 0, 70_000), null, 70_000, digest)
        val out = ByteArrayOutputStream()
        val reported = mutableListOf<Long>()
        copyExactly(ByteArrayInputStream(data, 70_000, data.size), out, data.size - 70_000L, digest) { reported += it }
        assertArrayEquals(sha256(data), digest.digest())
        assertArrayEquals(data.copyOfRange(70_000, data.size), out.toByteArray())
        assertEquals(data.size - 70_000L, reported.last())
    }

    @Test
    fun copiesExactlyTheCountAndNoMore() {
        val out = ByteArrayOutputStream()
        copyExactly(ByteArrayInputStream(data), out, 10, null)
        assertEquals(10, out.size())
    }

    @Test(expected = EOFException::class)
    fun aShortStreamFails() {
        copyExactly(ByteArrayInputStream(data, 0, 5), ByteArrayOutputStream(), 10, null)
    }

    @Test
    fun aFailedWriteIsAStorageError() {
        val full = object : OutputStream() {
            override fun write(b: Int) = throw IOException("No space left on device")
            override fun write(b: ByteArray, off: Int, len: Int) = throw IOException("No space left on device")
        }
        val e = runCatching { copyExactly(ByteArrayInputStream(data), full, 10, null) }.exceptionOrNull()
        assertTrue(e is WriteFailed)
        assertEquals("No space left on device", e!!.message)
    }

    @Test
    fun namesAreMadeSafe() {
        assertEquals("passwd", safeName("../../etc/passwd"))
        assertEquals("evil.exe", safeName("C:\\Users\\x\\evil.exe"))
        assertEquals("bashrc", safeName(".bashrc"))
        assertEquals("ab.txt", safeName("a\u0000b\n.txt"))
        assertEquals("Screenshot 2026-12-07.png", safeName(" Screenshot 2026-12-07.png "))
        assertEquals("file", safeName(""))
        assertEquals("file", safeName(".."))
        assertEquals("file", safeName("dir/"))

        val long = safeName("é".repeat(300) + ".jpeg")
        assertTrue(long.endsWith(".jpeg"))
        assertTrue(long.encodeToByteArray().size <= 200)
    }
}
