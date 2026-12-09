package dev.omnilink

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import dev.omnilink.net.Link
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.StreamKind
import dev.omnilink.protocol.v1.streamOpen
import java.io.OutputStream

/** This phone's microphone as a microphone on a computer (feature 5.2). */
class Microphone(app: OmniLinkApp) : Capture(app, MicrophoneService::class.java, Manifest.permission.RECORD_AUDIO) {
    @SuppressLint("MissingPermission") // checked by the UI before start; a revoked one fails below
    override suspend fun stream(link: Link) {
        val size = maxOf(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), CHUNK * 4)
        // Voice communication: the phone's echo cancelling and noise suppression, as for a call.
        val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
        try {
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("The microphone is not available")
            recorder.startRecording()
            val open = streamOpen {
                kind = StreamKind.STREAM_KIND_MICROPHONE
                sampleRate = RATE
                channels = 1
            }
            link.openStream(Types.STREAM_OPEN, open) { _, output ->
                pumpAudio({ recorder.read(it, 0, it.size) }, output)
            }
        } finally {
            recorder.release()
        }
    }

    companion object {
        const val RATE = 48_000
        /** 20 ms of mono 16-bit audio. */
        const val CHUNK = RATE / 50 * 2
    }
}

/**
 * Copies audio from [read] (bytes read, or negative on error) to [out] in [Microphone.CHUNK]s until [read]
 * fails or [out] throws; the caller's cancellation closes the connection, which makes the write throw.
 */
fun pumpAudio(read: (ByteArray) -> Int, out: OutputStream) {
    val buffer = ByteArray(Microphone.CHUNK)
    while (true) {
        val count = read(buffer)
        if (count < 0) throw IllegalStateException("The microphone stopped ($count)")
        if (count > 0) {
            out.write(buffer, 0, count)
            out.flush()
        }
    }
}

class MicrophoneService : CaptureService("microphone", ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, R.drawable.ic_microphone, 5) {
    override fun capture(app: OmniLinkApp) = app.microphone
}
