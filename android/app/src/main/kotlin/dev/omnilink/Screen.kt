package dev.omnilink

import android.app.Activity
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import dev.omnilink.net.Link
import dev.omnilink.net.Types
import dev.omnilink.protocol.v1.StreamKind
import dev.omnilink.protocol.v1.streamOpen

/**
 * This phone's screen in a window on a computer (feature 5.6): MediaProjection into a virtual display drawn
 * straight into the hardware H.264 encoder, sent the way the camera's is (5.1).
 *
 * Android asks the user every time (its "start recording or casting?" dialog, [consentIntent]); the answer is
 * single use and is handed over in [consent] before [start]. Android shows its own casting indicator; the
 * user stopping it there ends the stream.
 * ponytail: the size is fixed when it starts, so turning the phone letterboxes the picture; restart the
 * encoder on rotation if that bites. No input goes back to the phone (see docs/future-features.md).
 */
class Screen(app: OmniLinkApp) : Capture(app, ScreenService::class.java, null) {
    /** The answer from [consentIntent]'s dialog, for the next start only. */
    @Volatile
    var consent: Intent? = null

    fun consentIntent(): Intent = app.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent()

    override suspend fun stream(link: Link) {
        val data = consent ?: throw IllegalStateException("Android did not allow sharing the screen")
        consent = null
        // Only now, with the service in the foreground as mediaProjection: Android 14 requires it.
        val projection = app.getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, data)
            ?: throw IllegalStateException("Android did not allow sharing the screen")
        val thread = HandlerThread("screen").apply { start() }
        val handler = Handler(thread.looper)
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        var surface: Surface? = null
        var display: VirtualDisplay? = null
        try {
            // Before the display, as Android 14 requires. Stopping it from the status bar ends the stream.
            projection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() = stop()
            }, handler)
            @Suppress("DEPRECATION") // getRealMetrics: the whole screen, bars included, on every version
            val real = DisplayMetrics().also {
                app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(it)
            }
            val video = encoder.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
            val (width, height) = LONG_SIDES.map { videoSize(real.widthPixels, real.heightPixels, it) }
                .firstOrNull { (w, h) -> video?.isSizeSupported(w, h) ?: true }
                ?: throw IllegalStateException("This phone cannot encode its screen")
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000) // text stays sharp
                setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                // A still screen draws nothing: repeat the last frame (pumpVideo keeps the stream alive
                // until the first one, which only comes once something on the screen changes).
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setInteger(MediaFormat.KEY_LATENCY, 1)
            }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = encoder.createInputSurface()
            encoder.start()
            display = projection.createVirtualDisplay(
                "OmniLink", width, height, real.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, handler,
            )
            link.openStream(Types.STREAM_OPEN, streamOpen { kind = StreamKind.STREAM_KIND_SCREEN }) { _, output ->
                pumpVideo(encoder, output, null)
            }
        } finally {
            display?.release()
            projection.stop()
            encoder.release()
            surface?.release()
            thread.quitSafely()
        }
    }

    companion object {
        const val FPS = 30
        /** Long sides to try, largest first, until the encoder takes one. */
        val LONG_SIDES = listOf(1920, 1600, 1280, 960)
    }
}

/** The video size for a [width]×[height] screen: the same shape, its long side at most [longSide], both multiples of 16. */
fun videoSize(width: Int, height: Int, longSide: Int): Pair<Int, Int> {
    val scale = minOf(1.0, longSide.toDouble() / maxOf(width, height))
    return (width * scale).toInt() / 16 * 16 to (height * scale).toInt() / 16 * 16
}

class ScreenService : CaptureService("screen", ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION, R.drawable.ic_screen_mirror, 8) {
    override fun capture(app: OmniLinkApp) = app.screen
    override fun title(name: String) = "Showing this screen on $name"
    override fun text(name: String) = "$name sees everything on this screen until you stop it"
}
