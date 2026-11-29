package com.iptv.player.player

import com.iptv.player.data.model.DecoderMode
import com.iptv.player.data.model.PlayerMode
import com.iptv.player.player.PlaybackRoutingPolicy.Failure
import com.iptv.player.player.PlaybackRoutingPolicy.Stage

/**
 * Pure ladder resolution behind PlayerController.nextStage: the compatibility
 * ladder minus every stage this device/stream cannot use (tried stages, VLC
 * hardware on Amlogic, software for QHD/4K, HEVC without a software rescue and
 * software HD on constrained devices). Side-effect free so the Exo engine can
 * ask "would a VIDEO verdict go anywhere?" without toasts or telemetry.
 */
internal object LiveVideoRoute {

    /** [softwareHdExcluded] feeds the controller's "too heavy" notice. */
    data class Resolved(val next: Stage?, val softwareHdExcluded: Set<Stage>)

    fun next(
        mode: PlayerMode,
        decoderMode: DecoderMode,
        current: Stage,
        reason: Failure,
        triedStages: Set<Stage>,
        bypassVlcHardware: Boolean,
        constrainedDevice: Boolean,
        allowSoftwareHdFallback: Boolean,
        allowSoftwareHevcRescue: Boolean,
        width: Int,
        height: Int,
        codec: String?,
        /** AUTO engine mode: software HD is withheld on every device (1.6.3). */
        automaticMode: Boolean = false,
        /** Amlogic interlaced-H.264 exception (SoftwareHdFallbackPolicy). */
        allowInterlacedSoftwareRescue: Boolean = false,
    ): Resolved {
        val softwareCodecUnavailable = !allowSoftwareHevcRescue && isHevcCodec(codec)
        // Sticks must not be pushed onto software HD/HEVC: it trades a green
        // picture for a CPU-bound slideshow. Remote override re-enables it.
        val softwareHdExcluded = SoftwareHdFallbackPolicy.excludedStages(
            constrainedDevice = constrainedDevice,
            width = width,
            height = height,
            codec = codec,
            allowSoftwareHdFallback = allowSoftwareHdFallback,
            automaticMode = automaticMode,
            allowInterlacedSoftwareRescue = allowInterlacedSoftwareRescue,
        )
        val unavailableAwareTriedStages =
            triedStages + VlcHardwareDevicePolicy.unavailableStages(
                bypassVlcHardware = bypassVlcHardware,
                width = width,
                height = height,
            ) + (if (softwareCodecUnavailable) setOf(Stage.VLC_SW) else emptySet()) +
                softwareHdExcluded
        val next = PlaybackRoutingPolicy.nextStage(
            mode = mode,
            decoderMode = decoderMode,
            current = current,
            failure = reason,
            triedStages = unavailableAwareTriedStages,
        ) ?: VlcHardwareDevicePolicy.fallbackAfterHardwareSubstitution(
            mode = mode,
            current = current,
            failure = reason,
            triedStages = unavailableAwareTriedStages,
            bypassVlcHardware = bypassVlcHardware,
        )
        return Resolved(next, softwareHdExcluded)
    }

    /**
     * Size and codec the ladder decides on: the failing engine's, or what this
     * channel last showed. libVLC has none while a native call is pending, and
     * 0x0 would let an HD stream through to the withheld software rung.
     */
    fun knownStream(current: StreamInfo?, remembered: StreamInfo?): StreamInfo? =
        current?.takeIf { it.width > 0 && it.height > 0 } ?: remembered

    fun isHevcCodec(codec: String?): Boolean {
        val normalized = codec?.trim()?.lowercase().orEmpty()
        return normalized.contains("hevc") ||
            normalized.contains("h265") ||
            normalized.contains("h.265") ||
            normalized.contains("hev1") ||
            normalized.contains("hvc1")
    }
}
