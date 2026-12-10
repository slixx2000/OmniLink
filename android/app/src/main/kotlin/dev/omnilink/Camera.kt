package dev.omnilink

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.ServiceInfo
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Display
import android.view.Surface
import dev.omnilink.net.Link
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.StreamKind
import dev.omnilink.protocol.v1.streamOpen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.OutputStream
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * This phone's camera as a camera on a computer (feature 5.1): Camera2 straight into the hardware H.264
 * encoder, whose output goes to the computer as it comes.
 *
 * Frames go in the sensor's orientation with the turn that makes them upright as the phone is held when
 * it starts (StreamOpen.rotation, applied by the desktop's ffmpeg).
 * ponytail: turning the phone while it streams turns the picture; follow the orientation sensor if that bites.
 */
class Camera(app: OmniLinkApp) : Capture(app, CameraService::class.java, Manifest.permission.CAMERA) {
    /** The front camera (on the screen's side) rather than the back one. Not saved. */
    val front = MutableStateFlow(false)

    @SuppressLint("MissingPermission") // checked by the UI before start; a revoked one fails below
    override suspend fun stream(link: Link) {
        val manager = app.getSystemService(CameraManager::class.java)
        val cameras = manager.cameraIdList.map { it to manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) }
        val id = pickCamera(cameras, front.value) ?: throw IllegalStateException("This phone has no such camera")
        val sensor = manager.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val held = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).rotation * 90
        val turn = uprightRotation(sensor, held, front.value)
        val thread = HandlerThread("camera").apply { start() }
        val handler = Handler(thread.looper)
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        var surface: Surface? = null
        var device: CameraDevice? = null
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                // A key frame a second: a computer that starts watching late waits at most that.
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 0) // real time
                // Each frame out as soon as it is in: no B-frames (they wait for later frames), no lookahead.
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setInteger(MediaFormat.KEY_LATENCY, 1)
            }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = encoder.createInputSurface()
            encoder.start()
            device = openCamera(manager, id, handler)
            val session = configure(device, surface, handler)
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(FPS, FPS))
                // Stabilisation holds frames back to smooth them; some phones turn it on for recording.
                set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
            }
            session.setRepeatingRequest(request.build(), null, handler)
            val open = streamOpen {
                kind = StreamKind.STREAM_KIND_CAMERA
                rotation = turn
            }
            link.openStream(Types.STREAM_OPEN, open) { _, output ->
                pumpVideo(encoder, output, "The camera stopped")
            }
        } finally {
            device?.close() // and its session
            encoder.release()
            surface?.release()
            thread.quitSafely()
        }
    }

    companion object {
        const val WIDTH = 1280
        const val HEIGHT = 720
        const val FPS = 30
    }
}

/**
 * Degrees to turn the camera's frames clockwise to stand upright, for a sensor mounted at [sensor] degrees
 * and a phone turned [held] degrees from its natural orientation (Camera2's JPEG orientation rule).
 */
fun uprightRotation(sensor: Int, held: Int, front: Boolean) =
    if (front) (sensor + held) % 360 else (sensor - held + 360) % 360

/** The first camera facing the way asked for ([front] or back), from (id, LENS_FACING) pairs. */
fun pickCamera(cameras: List<Pair<String, Int?>>, front: Boolean): String? {
    val facing = if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
    return cameras.firstOrNull { it.second == facing }?.first
}

@SuppressLint("MissingPermission")
private suspend fun openCamera(manager: CameraManager, id: String, handler: Handler): CameraDevice =
    suspendCancellableCoroutine { done ->
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) = done.resume(camera) { _, _, _ -> camera.close() }
            override fun onDisconnected(camera: CameraDevice) = failed(camera, "Another app took the camera")
            override fun onError(camera: CameraDevice, error: Int) = failed(camera, "The camera failed ($error)")
            private fun failed(camera: CameraDevice, why: String) {
                camera.close()
                if (done.isActive) done.resumeWithException(IllegalStateException(why))
            }
        }, handler)
    }

private suspend fun configure(device: CameraDevice, surface: Surface, handler: Handler): CameraCaptureSession =
    suspendCancellableCoroutine { done ->
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) = done.resume(session)
            override fun onConfigureFailed(session: CameraCaptureSession) =
                done.resumeWithException(IllegalStateException("The camera cannot film at ${Camera.WIDTH}×${Camera.HEIGHT}"))
        }
        val executor = Executor { handler.post(it) }
        device.createCaptureSession(
            SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(surface)), executor, callback),
        )
    }

/**
 * Sends what [encoder] makes to [out] as it comes (SPS and PPS first, then frames), until [out] throws.
 * If nothing comes for 5 s it throws [stalled] (another app took the camera, which a stream would otherwise
 * hide); with [stalled] null (the screen, which draws nothing while nothing changes) it sends an access unit
 * delimiter each second instead, which keeps the desktop's 5 s read timeout from ending a still stream.
 */
internal fun pumpVideo(encoder: MediaCodec, out: OutputStream, stalled: String?) {
    val info = MediaCodec.BufferInfo()
    var last = System.nanoTime()
    while (true) {
        val index = encoder.dequeueOutputBuffer(info, 100_000)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) Log.i("OmniLink", "video encoder: ${encoder.outputFormat}")
        if (index < 0) {
            val quiet = System.nanoTime() - last
            if (stalled != null && quiet > 5_000_000_000) throw IllegalStateException(stalled)
            if (stalled == null && quiet > 1_000_000_000) {
                out.write(ACCESS_UNIT_DELIMITER)
                out.flush()
                last = System.nanoTime()
            }
            continue
        }
        last = System.nanoTime()
        val buffer = encoder.getOutputBuffer(index) ?: continue
        val bytes = ByteArray(info.size)
        buffer.position(info.offset)
        buffer.get(bytes)
        encoder.releaseOutputBuffer(index, false)
        out.write(bytes)
        // A frame ends where the next begins, so the desktop's decoder would wait a frame (33 ms) to show
        // this one. An access unit delimiter now starts the next one at once.
        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) out.write(ACCESS_UNIT_DELIMITER)
        out.flush()
    }
}

/** H.264 NAL unit type 9, any slice types. */
private val ACCESS_UNIT_DELIMITER = byteArrayOf(0, 0, 0, 1, 0x09, 0xf0.toByte())

class CameraService : CaptureService("camera", ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA, R.drawable.ic_webcam, 6) {
    override fun capture(app: OmniLinkApp) = app.camera
}
