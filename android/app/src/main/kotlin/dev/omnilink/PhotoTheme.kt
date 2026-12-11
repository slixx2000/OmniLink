package dev.omnilink

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import dev.omnilink.net.Outcome
import dev.omnilink.protocol.v1.DesktopTheme
import dev.omnilink.ui.Amber
import dev.omnilink.ui.BackButton
import dev.omnilink.ui.Card
import dev.omnilink.ui.Chameleon
import dev.omnilink.ui.Coral
import dev.omnilink.ui.Dim
import dev.omnilink.ui.Dot
import dev.omnilink.ui.HelpLabel
import dev.omnilink.ui.Ink
import dev.omnilink.ui.Line
import dev.omnilink.ui.Meter
import dev.omnilink.ui.Mint
import dev.omnilink.ui.Mood
import dev.omnilink.ui.Page
import dev.omnilink.ui.Palette
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// Feature 7.4: a photo becomes the computer's theme. The phone picks the colours (PhotoPalette, pure) and sends the
// photo as a file transfer carrying them (Files.sendTheme); the computer builds and applies the theme, and the new
// theme comes back as a DesktopTheme, which recolours this app when it follows the computer's theme (4.10).

/** Colours from a photo; pure, so [PhotoThemeTest] runs it without Android. */
object PhotoPalette {
    const val MAX_COLORS = 8
    private const val CLUSTERS = 12
    private const val ROUNDS = 10
    /** Closer than this in Oklab and two colours are one. */
    private const val SAME = 0.06
    /** A colour covering less of the photo is dropped, unless it is its vivid minority. */
    private const val MIN_SHARE = 0.02
    private const val MIN_VIVID_SHARE = 0.003
    private const val VIVID_CHROMA = 0.1

    private class Cluster(var lab: DoubleArray, var weight: Long = 0, val rgb: LongArray = LongArray(3))

    /**
     * Up to [MAX_COLORS] colours of [pixels] (ARGB, as `Bitmap.getPixels` gives them; mostly transparent ones are
     * skipped), most prominent first, as "#rrggbb". Weighted k-means in Oklab over a 15-bit histogram, seeded
     * deterministically (the most common colour, then repeatedly the one furthest from every seed, weighted by how
     * common it is); near-duplicates merged, colours under 2% dropped, but the most vivid of them kept when it is
     * clearly more vivid than everything kept: a red umbrella in a grey street.
     */
    fun extract(pixels: IntArray): List<String> {
        val count = LongArray(1 shl 15)
        val sums = LongArray(3 shl 15)
        for (p in pixels) {
            if (p ushr 24 < 128) continue
            val (r, g, b) = Triple(p shr 16 and 255, p shr 8 and 255, p and 255)
            val key = (r shr 3 shl 10) or (g shr 3 shl 5) or (b shr 3)
            count[key]++
            sums[key * 3] += r.toLong(); sums[key * 3 + 1] += g.toLong(); sums[key * 3 + 2] += b.toLong()
        }
        val bins = count.indices.filter { count[it] > 0 }
        if (bins.isEmpty()) return listOf("#000000")
        val weight = LongArray(bins.size) { count[bins[it]] }
        val lab = Array(bins.size) { i ->
            val k = bins[i]
            oklab(((sums[k * 3] / count[k]).toInt() shl 16) or ((sums[k * 3 + 1] / count[k]).toInt() shl 8) or (sums[k * 3 + 2] / count[k]).toInt())
        }

        val first = weight.indices.maxBy { weight[it] }
        val seeds = mutableListOf(lab[first])
        val nearest = DoubleArray(bins.size) { distance2(lab[it], lab[first]) }
        while (seeds.size < CLUSTERS) {
            val next = nearest.indices.maxBy { nearest[it] * sqrt(weight[it].toDouble()) }
            if (nearest[next] == 0.0) break
            seeds += lab[next]
            for (i in nearest.indices) nearest[i] = minOf(nearest[i], distance2(lab[i], lab[next]))
        }

        val owner = IntArray(bins.size)
        repeat(ROUNDS) {
            for (i in bins.indices) owner[i] = seeds.indices.minBy { distance2(lab[i], seeds[it]) }
            for (s in seeds.indices) {
                val sum = DoubleArray(3)
                var w = 0L
                for (i in bins.indices) if (owner[i] == s) {
                    for (c in 0..2) sum[c] += lab[i][c] * weight[i]
                    w += weight[i]
                }
                if (w > 0) seeds[s] = DoubleArray(3) { sum[it] / w }
            }
        }
        val clusters = seeds.map { Cluster(it) }
        for (i in bins.indices) clusters[owner[i]].also { c ->
            c.weight += weight[i]
            for (ch in 0..2) c.rgb[ch] += sums[bins[i] * 3 + ch]
        }

        // Population order, then each folded into a more common one it is nearly the same as.
        val merged = mutableListOf<Cluster>()
        for (c in clusters.filter { it.weight > 0 }.sortedByDescending { it.weight }) {
            val same = merged.firstOrNull { sqrt(distance2(it.lab, c.lab)) < SAME }
            if (same == null) merged += c
            else {
                same.weight += c.weight
                for (ch in 0..2) same.rgb[ch] += c.rgb[ch]
            }
        }
        merged.sortByDescending { it.weight }

        val total = merged.sumOf { it.weight }.toDouble()
        val kept = merged.filter { it.weight / total >= MIN_SHARE }.ifEmpty { merged.take(1) }.toMutableList()
        val keptChroma = kept.maxOf { chroma(it.lab) }
        val vivid = merged.filter { it !in kept && it.weight / total >= MIN_VIVID_SHARE }.maxByOrNull { chroma(it.lab) }
            ?.takeIf { chroma(it.lab) >= VIVID_CHROMA && chroma(it.lab) > keptChroma + 0.04 }
        val chosen = if (vivid == null) kept.take(MAX_COLORS) else kept.take(MAX_COLORS - 1) + vivid
        return chosen.map { c -> hex(c.rgb.map { (it.toDouble() / c.weight).roundToInt().coerceIn(0, 255) }) }
    }

    /** A plain name for "#rrggbb", e.g. "deep teal", for screen readers. */
    fun name(hex: String): String {
        val lab = oklab(hex.removePrefix("#").toInt(16))
        val (l, c) = lab[0] to chroma(lab)
        if (c < 0.03) return when {
            l < 0.25 -> "black"
            l > 0.93 -> "white"
            l < 0.5 -> "dark grey"
            l > 0.8 -> "light grey"
            else -> "grey"
        }
        val hue = (Math.toDegrees(atan2(lab[2], lab[1])) + 360) % 360
        val base = when {
            hue < 15 || hue >= 345 -> "pink"
            hue < 45 -> "red"
            hue < 100 && l < 0.6 -> "brown"
            hue < 75 -> "orange"
            hue < 120 -> "yellow"
            hue < 165 -> "green"
            hue < 215 -> if (l > 0.75) "cyan" else "teal"
            hue < 275 -> "blue"
            hue < 315 -> "purple"
            else -> "magenta"
        }
        return when {
            l < 0.45 -> "deep $base"
            l > 0.85 || c < 0.06 -> "pale $base"
            else -> base
        }
    }

    private fun hex(rgb: List<Int>) = "#" + rgb.joinToString("") { it.toString(16).padStart(2, '0') }

    private fun chroma(lab: DoubleArray) = hypot(lab[1], lab[2])

    private fun distance2(a: DoubleArray, b: DoubleArray): Double {
        val (x, y, z) = Triple(a[0] - b[0], a[1] - b[1], a[2] - b[2])
        return x * x + y * y + z * z
    }

    /** Björn Ottosson's Oklab, from sRGB: distances there roughly match how different colours look. */
    private fun oklab(rgb: Int): DoubleArray {
        fun linear(c: Int) = (c / 255.0).let { if (it <= 0.04045) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
        val (r, g, b) = Triple(linear(rgb shr 16 and 255), linear(rgb shr 8 and 255), linear(rgb and 255))
        val l = cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b)
        val m = cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b)
        val s = cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b)
        return doubleArrayOf(
            0.2104542553 * l + 0.7936177850 * m - 0.0040720468 * s,
            1.9779984951 * l - 2.4285922050 * m + 0.4505937099 * s,
            0.0259040371 * l + 0.7827717662 * m - 0.8086757660 * s,
        )
    }
}

/** Why the computer refused or failed a theme photo, as a sentence; its three expected reasons put in words. */
fun themeRefusal(reason: String): String = when (reason) {
    "", "off" -> "Turn on Allow remote input for this phone on the computer: changing its theme is control of it."
    "locked" -> "The computer is locked."
    "unsupported" -> "This computer has no themes to switch; only Omarchy so far."
    else -> reason
}

/** A photo ready to send: the JPEG, its preview and the colours picked from it. */
class ThemePhoto(val jpeg: ByteArray, val preview: ImageBitmap, val colors: List<String>)

/** The long side of the photo sent, and of the pixels the colours are picked from. */
private const val SENT_SIDE = 2560
private const val SAMPLED_SIDE = 96

/** Decodes [uri] upright (ImageDecoder applies the EXIF orientation), re-encodes it and picks its colours. Blocking. */
fun themePhoto(context: Context, uri: Uri): ThemePhoto {
    val decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        // Subsampling is the same whichever way the photo is turned; the exact size comes after.
        var sample = 1
        while (max(info.size.width, info.size.height) / (sample * 2) >= SENT_SIDE) sample *= 2
        decoder.setTargetSampleSize(sample)
    }
    val photo = scaled(decoded, SENT_SIDE)
    val jpeg = ByteArrayOutputStream().also { photo.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    val small = scaled(photo, SAMPLED_SIDE)
    val pixels = IntArray(small.width * small.height).also { small.getPixels(it, 0, small.width, 0, 0, small.width, small.height) }
    return ThemePhoto(jpeg, scaled(photo, 1440).asImageBitmap(), PhotoPalette.extract(pixels))
}

private fun scaled(bitmap: Bitmap, side: Int): Bitmap {
    val scale = side.toFloat() / max(bitmap.width, bitmap.height)
    if (scale >= 1f) return bitmap
    return Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt().coerceAtLeast(1), (bitmap.height * scale).roundToInt().coerceAtLeast(1), true)
}

/** A fresh file for the camera app to write a photo into, shared through the app's FileProvider; older ones go. */
private fun cameraTarget(context: Context): Uri {
    val dir = File(context.cacheDir, "camera").apply { mkdirs() }
    dir.listFiles()?.forEach { it.delete() }
    val file = File(dir, "photo-${System.currentTimeMillis()}.jpg")
    return FileProvider.getUriForFile(context, context.packageName + ".files", file)
}

/** The colour the chameleon takes: the most vivid picked colour that still reads on the background, else the accent. */
private fun chameleonColor(colors: List<String>): Color =
    colors.map { Color(0xFF000000 or it.substring(1).toLong(16)) }
        .filter { Palette.contrast(it, Ink) >= 3f }
        .maxByOrNull { maxOf(it.red, it.green, it.blue) - minOf(it.red, it.green, it.blue) } ?: Mint

/** Route "phototheme/<id>": take or choose a photo, see its colours, make [device]'s theme from it. */
@Composable
fun PhotoThemeScreen(app: OmniLinkApp, device: PairedDevice, onBack: () -> Unit) {
    val id = device.id
    val context = androidx.compose.ui.platform.LocalContext.current
    var uri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var shot by rememberSaveable { mutableStateOf<Uri?>(null) }
    var transferId by rememberSaveable { mutableStateOf<String?>(null) }
    /** The computer's theme when Apply was tapped: a different one arriving means it changed. */
    var before by remember { mutableStateOf<DesktopTheme?>(null) }
    val photo by produceState<Result<ThemePhoto>?>(null, uri) {
        value = null
        val chosen = uri ?: return@produceState
        value = withContext(Dispatchers.Default) { runCatching { themePhoto(context, chosen) } }
    }
    val sends by app.files.themeSends.collectAsState()
    val themes by app.desktopThemes.collectAsState()
    val follow by app.followTheme.collectAsState()
    val tongue by app.tongueMeters.collectAsState()
    val blocked = inputBlocked(app, id)
    val noThemes = themes[id]?.background?.isEmpty() == true
    val send = sends[id]?.takeIf { it.transferId == transferId }
    val outcome = send?.outcome
    val sending = send != null && outcome == null
    val applied = outcome == Outcome.Sent
    val recoloured = applied && themes[id] != before

    val take = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) { uri = shot; transferId = null }
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) take.launch(cameraTarget(context).also { shot = it })
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { picked ->
        if (picked != null) { uri = picked; transferId = null }
    }
    val ready = photo?.getOrNull()

    Page("Theme from a photo", { BackButton(onBack) }) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Chameleon(
                when {
                    applied -> Mood.FOUND
                    sending || (uri != null && photo == null) -> Mood.SEARCHING
                    else -> Mood.IDLE
                },
                color = if (ready != null && !applied) chameleonColor(ready.colors) else Mint,
            )
            Text("the chameleon takes the colour of what it sees", color = Dim, style = MaterialTheme.typography.labelSmall)
        }
        if (blocked != null || noThemes) Card {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(if (noThemes) themeRefusal("unsupported") else blocked!!, color = Amber, style = MaterialTheme.typography.bodyMedium)
                if (!noThemes && blocked != "Not connected.") Text(
                    "Changing ${device.name}'s theme is control of it, so it follows Allow remote input there, like the touchpad.",
                    color = Dim, style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) take.launch(cameraTarget(context).also { shot = it })
                    else camera.launch(Manifest.permission.CAMERA)
                },
                modifier = Modifier.weight(1f), shape = MaterialTheme.shapes.small, border = BorderStroke(1.dp, Line),
            ) { Text("take a photo", maxLines = 1) }
            OutlinedButton(
                onClick = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                modifier = Modifier.weight(1f), shape = MaterialTheme.shapes.small, border = BorderStroke(1.dp, Line),
            ) { Text("choose a photo", maxLines = 1) }
        }
        photo?.exceptionOrNull()?.let { Text("Cannot read that photo: ${it.message ?: it.javaClass.simpleName}", color = Coral, style = MaterialTheme.typography.bodyMedium) }
        if (ready != null) {
            Image(
                ready.preview, "The chosen photo", Modifier.fillMaxWidth().heightIn(max = 420.dp).clip(MaterialTheme.shapes.medium),
                contentScale = ContentScale.Fit,
            )
            Swatches(ready)
            Button(
                onClick = {
                    before = themes[id]
                    transferId = app.files.sendTheme(id, ready.jpeg, ready.colors)
                },
                enabled = blocked == null && !noThemes && !sending,
                modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.small,
            ) { Text("Apply to ${device.name}") }
        }
        when {
            sending -> {
                val p = send!!
                val made = p.size > 0 && p.bytes >= p.size
                Text(if (made) "making the theme…" else "sending the photo…", color = Dim, style = MaterialTheme.typography.labelMedium)
                Meter(if (p.size > 0) permille(p) / 1000f else null, tongue)
                if (!made) TextButton(onClick = { app.files.cancel(id, p.transferId) }) { Text("cancel") }
            }
            applied -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Dot("applied", Mint, device.name)
                when {
                    follow && recoloured -> Text("This app took the new colours too.", color = Dim, style = MaterialTheme.typography.bodyMedium)
                    !follow -> {
                        Text("${device.name} changed its theme; this app keeps its own colours.", color = Dim, style = MaterialTheme.typography.bodyMedium)
                        OutlinedButton(onClick = { app.setFollowTheme(true) }, shape = MaterialTheme.shapes.small, border = BorderStroke(1.dp, Line)) {
                            Text("match the computer's theme")
                        }
                    }
                }
            }
            outcome is Outcome.Failed -> Text(themeRefusal(outcome.reason), color = Coral, style = MaterialTheme.typography.bodyMedium)
        }
        HelpLabel()
        Text(
            "Up to eight colours are picked from the photo, most common first. ${device.name} builds a whole theme from " +
                "them, with the photo as its wallpaper, and switches to it. Each new photo theme replaces the last one; " +
                "your other themes stay where they are.",
            color = Dim, style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/** The picked colours, appearing one after another; each described for screen readers. */
@Composable
private fun Swatches(photo: ThemePhoto) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        photo.colors.forEachIndexed { i, hex ->
            val shown = remember(photo) { Animatable(0f) }
            LaunchedEffect(photo) {
                delay(i * 140L)
                shown.animateTo(1f, tween(420))
            }
            val name = PhotoPalette.name(hex) + if (i == 0) ", most prominent" else ""
            Box(
                Modifier.weight(1f).aspectRatio(1f)
                    .graphicsLayer {
                        alpha = shown.value
                        scaleX = 0.6f + 0.4f * shown.value
                        scaleY = scaleX
                    }
                    .clip(MaterialTheme.shapes.small)
                    .background(Color(0xFF000000 or hex.substring(1).toLong(16)))
                    .semantics { contentDescription = name },
            )
        }
        // An empty slot per missing colour, so eight or three, the swatches keep one size.
        repeat(PhotoPalette.MAX_COLORS - photo.colors.size) { Box(Modifier.weight(1f).clearAndSetSemantics {}) }
    }
}
