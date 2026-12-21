package io.github.shikaban33.releasepicker

/**
 * Hardware video decoding a device has (Watch's pick skips releases it can't play smoothly, [decodableOn]).
 * A player can decode in software, but a TV box CPU is too weak for HEVC/AV1/VP9 at 1080p and up, so
 * only hardware decoders count here. On Android, build it with [capsFrom] from MediaCodecList.
 *
 * [hdr10]: a hardware decoder takes an HDR10 profile (HEVC/AV1/VP9); it says nothing about the display.
 */
data class DeviceCaps(
    val hevc: Boolean,
    val hevc10bit: Boolean,
    val av1: Boolean,
    val vp9: Boolean,
    val dolbyVision: Boolean,
    val hdr10: Boolean,
    val h264_10bit: Boolean,
) {
    companion object {
        /** Everything decodes: for tests and when detection fails. */
        val ANY = DeviceCaps(
            hevc = true, hevc10bit = true, av1 = true, vp9 = true,
            dolbyVision = true, hdr10 = true, h264_10bit = true,
        )
    }
}

/** One decoder as [capsFrom] sees it: plain values (Android's MediaCodecInfo read by the app). */
data class DecoderEntry(
    val name: String,
    val hardware: Boolean,
    /** MIME type (lowercase) → the profiles it declares for it (MediaCodecInfo.CodecProfileLevel.profile). */
    val profiles: Map<String, Set<Int>>,
)

const val MIME_AVC = "video/avc"
const val MIME_HEVC = "video/hevc"
const val MIME_AV1 = "video/av01"
const val MIME_VP9 = "video/x-vnd.on2.vp9"
const val MIME_DOLBY_VISION = "video/dolby-vision"

// MediaCodecInfo.CodecProfileLevel values (compile-time constants, the same on every API level)
private const val AVC_HIGH10 = 0x10
private const val HEVC_MAIN10 = 0x2
private const val HEVC_MAIN10_HDR10 = 0x1000
private const val HEVC_MAIN10_HDR10_PLUS = 0x2000
private const val AV1_MAIN10_HDR10 = 0x1000
private const val AV1_MAIN10_HDR10_PLUS = 0x2000
private const val VP9_PROFILE2_HDR = 0x1000
private const val VP9_PROFILE3_HDR = 0x2000
private const val VP9_PROFILE2_HDR10_PLUS = 0x4000
private const val VP9_PROFILE3_HDR10_PLUS = 0x8000

/** Before Android API 29 there is no isHardwareAccelerated: Google's and AOSP's software codecs go by name. */
fun isSoftwareCodecName(name: String): Boolean {
    val n = name.lowercase()
    return n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.startsWith("omx.ffmpeg.") ||
        n.startsWith("c2.ffmpeg.")
}

/** What the hardware decoders in [decoders] can do (software ones are ignored). */
fun capsFrom(decoders: List<DecoderEntry>): DeviceCaps {
    val hw = decoders.filter { it.hardware }
    fun has(mime: String) = hw.any { mime in it.profiles }
    fun hasProfile(mime: String, vararg profiles: Int) =
        hw.any { d -> d.profiles[mime]?.any { it in profiles } == true }
    val hevc10 = hasProfile(MIME_HEVC, HEVC_MAIN10, HEVC_MAIN10_HDR10, HEVC_MAIN10_HDR10_PLUS)
    return DeviceCaps(
        hevc = has(MIME_HEVC),
        hevc10bit = hevc10,
        av1 = has(MIME_AV1),
        vp9 = has(MIME_VP9),
        dolbyVision = has(MIME_DOLBY_VISION),
        hdr10 = hasProfile(MIME_HEVC, HEVC_MAIN10_HDR10, HEVC_MAIN10_HDR10_PLUS) ||
            hasProfile(MIME_AV1, AV1_MAIN10_HDR10, AV1_MAIN10_HDR10_PLUS) ||
            hasProfile(MIME_VP9, VP9_PROFILE2_HDR, VP9_PROFILE3_HDR, VP9_PROFILE2_HDR10_PLUS, VP9_PROFILE3_HDR10_PLUS),
        h264_10bit = hasProfile(MIME_AVC, AVC_HIGH10),
    )
}
