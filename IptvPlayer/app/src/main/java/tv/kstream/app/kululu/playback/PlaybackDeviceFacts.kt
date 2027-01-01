@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package tv.kstream.app.kululu.playback

import android.app.ActivityManager
import android.app.UiModeManager
import android.content.Context
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.os.StatFs
import android.view.Display
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.audio.AudioCapabilities
import org.json.JSONArray
import org.json.JSONObject
import tv.kstream.app.kululu.SupportPayloadPolicy
import tv.kstream.app.kululu.playback.core.AudioFailureEvidence
import tv.kstream.app.kululu.playback.core.PlaybackVideoCodec
import java.util.Locale
import kotlin.math.roundToInt

/** One display mode as the platform reports it. */
internal class DisplayModeFact(val width: Int, val height: Int, val refreshHz: Float)

/** One decoder for one media type as the platform lists it. The size and rate fields are for video only. */
internal class DecoderFact(
    val mime: String, val name: String, val hardware: Boolean,
    val maxWidth: Int? = null, val maxHeight: Int? = null, val maxFps1080: Int? = null,
)

/**
 * What the support desk shows about the device next to its measurements, in the desk's wire format. The desk checks a
 * closed set of keys and limits and refuses the whole sample for one value outside them, so every value passes through
 * here: one that is missing, of the wrong kind or outside its limit is left out; none is sent as null and none is
 * guessed. Pure: [DeviceSpecsReader] and the reporter only collect plain values. Unit-tested (PlaybackDeviceFactsTest).
 */
internal object PlaybackDeviceFacts {
    private val texts = mapOf(
        "brand" to 64, "device" to 64, "product" to 64, "board" to 64, "hardware" to 64,
        "socManufacturer" to 64, "socModel" to 64, "osBuild" to 128,
    )
    private val numbers = mapOf(
        "cpuCores" to 1L..1024L, "memoryClassMb" to 0L..1_048_576L, "storageTotalMb" to 0L..1_073_741_824L,
        "storageFreeMb" to 0L..1_073_741_824L, "densityDpi" to 0L..10_000L, "audioMaxChannels" to 0L..64L,
    )
    private val flags = listOf("lowRamDevice", "television")
    private val hdrTypes = listOf("DOLBY_VISION", "HDR10", "HLG", "HDR10_PLUS")
    private val passthrough = listOf("AC3", "E_AC3", "E_AC3_JOC", "DTS", "DTS_HD", "TRUEHD")
    private val videoCodecs = setOf("H264", "H265", "AV1", "VP9", "MPEG2")

    /**
     * The "specs" object: what the device is, which does not change while the app runs. [facts] are plain values by
     * wire key. Texts are strings; "abis" is a list of strings; "display" is a [DisplayModeFact] and "displayModes" a
     * list of them; "hdr" and "audioPassthrough" are lists of the desk's tokens, where an empty list means the device
     * reports none and a missing one means it could not be read; "videoDecoders" and "audioDecoders" are lists of
     * [DecoderFact]. Any other key is ignored.
     */
    fun specs(facts: Map<String, Any?>): JSONObject {
        val result = JSONObject()
        texts.forEach { (key, max) -> text(facts[key], max)?.let { result.put(key, it) } }
        numbers.forEach { (key, range) -> whole(facts[key], range)?.let { result.put(key, it) } }
        flags.forEach { key -> (facts[key] as? Boolean)?.let { result.put(key, it) } }
        joined(list<String>(facts["abis"]).mapNotNull { text(it, 64)?.takeIf { abi -> ',' !in abi } }, 128)?.let { result.put("abis", it) }
        (facts["display"] as? DisplayModeFact)?.let(::mode)?.let { result.put("display", it) }
        val modes = list<DisplayModeFact>(facts["displayModes"])
            .sortedWith(compareByDescending<DisplayModeFact> { it.width.toLong() * it.height }.thenByDescending { it.refreshHz })
        joined(modes.mapNotNull(::mode), 512, 24)?.let { result.put("displayModes", it) }
        tokens(facts["hdr"], hdrTypes)?.let { result.put("hdr", it) }
        tokens(facts["audioPassthrough"], passthrough)?.let { result.put("audioPassthrough", it) }
        videoDecoders(list(facts["videoDecoders"])).takeIf { it.isNotEmpty() }?.let { result.put("videoDecoders", JSONArray(it)) }
        audioDecoders(list(facts["audioDecoders"])).takeIf { it.isNotEmpty() }?.let { result.put("audioDecoders", JSONArray(it)) }
        return result
    }

    /**
     * The readings added to a sample's "device": whose line it is and how the device is doing right now. The Wi-Fi
     * values are given only while Wi-Fi is the active network; -127 dBm and -1 are the platform's "no reading".
     */
    fun device(
        account: String?, wifiSignalDbm: Int?, wifiLinkMbps: Int?, wifiFrequencyMhz: Int?, thermalStatus: Int?, uptimeMinutes: Long?,
    ): Map<String, Any> = buildMap {
        SupportPayloadPolicy.account(account)?.let { put("account", it) }
        wifiSignalDbm?.takeIf { it in -126..0 }?.let { put("wifiSignalDbm", it) }
        wifiLinkMbps?.takeIf { it in 0..100_000 }?.let { put("wifiLinkMbps", it) }
        wifiFrequencyMhz?.takeIf { it in 1..100_000 }?.let { put("wifiFrequencyMhz", it) }
        thermalStatus?.takeIf { it in 0..6 }?.let { put("thermalStatus", it) }
        uptimeMinutes?.takeIf { it in 0L..10_000_000L }?.let { put("uptimeMinutes", it) }
    }

    /** The desk's name for a video format it lists decoders of; null for every other format. */
    fun videoCodec(mime: String): String? = PlaybackVideoCodec.from(mime).name.takeIf { it in videoCodecs }

    /** The desk's name for an audio format; null when [mime] is not audio. */
    fun audioToken(mime: String): String? {
        val type = mime.trim().lowercase(Locale.ROOT)
        return when {
            !type.startsWith("audio/") -> null
            type.startsWith("audio/vnd.dts") -> "DTS"
            else -> audioCodec(type).name
        }
    }

    private inline fun <reified T> list(value: Any?): List<T> = (value as? List<*>).orEmpty().filterIsInstance<T>()

    /** One line without control characters, cut to [max]. "unknown" is what the platform writes when it has no value. */
    private fun text(value: Any?, max: Int): String? = (value as? String)
        ?.let { SupportPayloadPolicy.clean(it).replace('\n', ' ').replace('\t', ' ').trim().take(max).trim() }
        ?.takeIf { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }

    private fun whole(value: Any?, range: LongRange): Long? =
        when (value) { is Int -> value.toLong(); is Long -> value; else -> null }?.takeIf { it in range }

    /** Whole entries only: the last ones are left out until the list fits. */
    private fun joined(entries: List<String>, maxChars: Int, maxEntries: Int = Int.MAX_VALUE): String? {
        var kept = entries.distinct().take(maxEntries)
        while (kept.isNotEmpty() && kept.joinToString(",").length > maxChars) kept = kept.dropLast(1)
        return kept.takeIf { it.isNotEmpty() }?.joinToString(",")
    }

    private fun mode(fact: DisplayModeFact): String? {
        val hz = fact.refreshHz.takeIf { it.isFinite() }?.roundToInt() ?: return null
        return "${fact.width}x${fact.height}@$hz".takeIf { fact.width in 1..16384 && fact.height in 1..16384 && hz in 1..1000 }
    }

    /** "NONE" only when the device itself reported an empty list; a list of nothing but unknown names says nothing. */
    private fun tokens(value: Any?, allowed: List<String>): String? {
        val reported = value as? List<*> ?: return null
        if (reported.isEmpty()) return "NONE"
        return allowed.filter { it in reported }.takeIf { it.isNotEmpty() }?.joinToString(",")
    }

    private fun videoDecoders(facts: List<DecoderFact>): List<JSONObject> = facts.mapNotNull { fact ->
        val codec = videoCodec(fact.mime) ?: return@mapNotNull null
        val name = text(fact.name, 96) ?: return@mapNotNull null
        val width = fact.maxWidth?.takeIf { it in 1..16384 } ?: return@mapNotNull null
        val height = fact.maxHeight?.takeIf { it in 1..16384 } ?: return@mapNotNull null
        JSONObject().put("codec", codec).put("name", name).put("hardware", fact.hardware).put("maxWidth", width).put("maxHeight", height)
            .also { json -> fact.maxFps1080?.takeIf { it in 1..1000 }?.let { json.put("maxFps1080", it) } }
    }.distinctBy { it.getString("codec") to it.getString("name") }.take(24)

    /** The formats the desk names come first, so a long list of other decoders cannot push them out. */
    private fun audioDecoders(facts: List<DecoderFact>): List<JSONObject> = facts.mapNotNull { fact ->
        val codec = audioToken(fact.mime) ?: return@mapNotNull null
        val name = text(fact.name, 96) ?: return@mapNotNull null
        JSONObject().put("codec", codec).put("name", name).put("hardware", fact.hardware)
    }.distinctBy { it.getString("codec") to it.getString("name") }.sortedBy { it.getString("codec") == "OTHER" }.take(16)
}

/**
 * Reads the device for [PlaybackDeviceFacts.specs], once per process. Called on the reporter's IO thread, never on the
 * main thread. Every fact is read on its own and fenced: one the device refuses is left out and the others still go.
 */
internal object DeviceSpecsReader {
    private var cached: JSONObject? = null

    /** null when the device gave nothing at all. A read that failed as a whole is not tried again. */
    @Synchronized fun specs(context: Context): JSONObject? =
        (cached ?: runCatching { PlaybackDeviceFacts.specs(read(context)) }.getOrDefault(JSONObject()).also { cached = it })
            .takeIf { it.length() > 0 }

    // DEPRECATION: HdrCapabilities.getSupportedHdrTypes is the only call that answers from Android 7 to 14.
    @Suppress("DEPRECATION")
    private fun read(context: Context): Map<String, Any?> = buildMap {
        fun fact(key: String, read: () -> Any?) { runCatching { read() }.getOrNull()?.let { put(key, it) } }
        fact("brand") { Build.BRAND }
        fact("device") { Build.DEVICE }
        fact("product") { Build.PRODUCT }
        fact("board") { Build.BOARD }
        fact("hardware") { Build.HARDWARE }
        fact("osBuild") { Build.DISPLAY }
        if (Build.VERSION.SDK_INT >= 31) {
            fact("socManufacturer") { Build.SOC_MANUFACTURER }
            fact("socModel") { Build.SOC_MODEL }
        }
        fact("abis") { Build.SUPPORTED_ABIS.toList() }
        fact("cpuCores") { Runtime.getRuntime().availableProcessors() }
        fact("memoryClassMb") { (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).memoryClass }
        fact("lowRamDevice") { (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice }
        // The volume of the app's own data. A size of 0 is the file system's "no such volume", not a reading
        val storage = runCatching { StatFs(context.filesDir.path) }.getOrNull()?.takeIf { it.totalBytes > 0 }
        fact("storageTotalMb") { storage?.totalBytes?.div(1_048_576L) }
        fact("storageFreeMb") { storage?.availableBytes?.div(1_048_576L) }
        fact("densityDpi") { context.resources.displayMetrics.densityDpi }
        fact("television") {
            (context.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager).currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
                context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        }
        val display = runCatching { (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY) }.getOrNull()
        fact("display") { display?.mode?.let(::mode) }
        fact("displayModes") { display?.supportedModes?.map(::mode) }
        if (Build.VERSION.SDK_INT >= 24) fact("hdr") {
            display?.hdrCapabilities?.supportedHdrTypes?.map { type ->
                when (type) {
                    Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "DOLBY_VISION"
                    Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
                    Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
                    4 -> "HDR10_PLUS" // HDR_TYPE_HDR10_PLUS, a constant of Android 10
                    else -> "OTHER"
                }
            }
        }
        // What the player itself would hand to the current audio output without decoding it
        fact("audioPassthrough") {
            val output = AudioCapabilities.getCapabilities(context, AudioAttributes.DEFAULT, null)
            listOf(
                C.ENCODING_AC3 to "AC3", C.ENCODING_E_AC3 to "E_AC3", C.ENCODING_E_AC3_JOC to "E_AC3_JOC",
                C.ENCODING_DTS to "DTS", C.ENCODING_DTS_HD to "DTS_HD", C.ENCODING_DOLBY_TRUEHD to "TRUEHD",
            ).filter { output.supportsEncoding(it.first) }.map { it.second }
        }
        // The HDMI sink's own answer. Media3's channel count is a fixed default on most TV devices, so it is not used.
        fact("audioMaxChannels") {
            context.registerReceiver(null, IntentFilter(AudioManager.ACTION_HDMI_AUDIO_PLUG))
                ?.takeIf { it.getIntExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, 0) == 1 }
                ?.getIntExtra(AudioManager.EXTRA_MAX_CHANNEL_COUNT, -1)
        }
        // The regular list leaves out the secure and tunnelled twins of a decoder
        val decoders = runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder } }.getOrNull().orEmpty()
        fun decoders(wanted: (String) -> Boolean) = decoders.flatMap { info ->
            runCatching { info.supportedTypes.filter(wanted).mapNotNull { type -> runCatching { decoder(info, type) }.getOrNull() } }.getOrNull().orEmpty()
        }
        put("videoDecoders", decoders { PlaybackDeviceFacts.videoCodec(it) != null })
        put("audioDecoders", decoders { PlaybackDeviceFacts.audioToken(it) != null })
    }

    private fun mode(mode: Display.Mode) = DisplayModeFact(mode.physicalWidth, mode.physicalHeight, mode.refreshRate)

    private fun decoder(info: MediaCodecInfo, type: String): DecoderFact {
        val video = if (type.startsWith("video/")) info.getCapabilitiesForType(type).videoCapabilities else null
        return DecoderFact(
            type, info.name,
            // Before Android 10 the platform does not say; the name rule is the one the audio evidence already uses
            if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else audioDecoder(info.name) == AudioFailureEvidence.Decoder.HARDWARE,
            video?.supportedWidths?.upper, video?.supportedHeights?.upper,
            video?.takeIf { it.isSizeSupported(1920, 1080) }?.getSupportedFrameRatesFor(1920, 1080)?.upper?.roundToInt(),
        )
    }
}
