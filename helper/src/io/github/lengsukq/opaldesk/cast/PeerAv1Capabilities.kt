package io.github.lengsukq.opaldesk.cast

import android.media.MediaCodecList

internal object PeerAv1Capabilities {
    private const val MIME = "video/av01"

    fun available(): Boolean = io.github.lengsukq.opaldesk.net.Av1DecoderCapabilities.candidates(0, 0, 0).isNotEmpty()

    fun supports(width: Int, height: Int, fps: Int): Boolean =
        width > 0 && height > 0 && fps > 0 &&
            io.github.lengsukq.opaldesk.net.Av1DecoderCapabilities.candidates(width, height, fps).isNotEmpty()

    fun hevcAvailable(): Boolean = hasDecoder("video/hevc", 0, 0, 0)

    private fun hasDecoder(mime: String, width: Int, height: Int, fps: Int): Boolean = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
            !codec.isEncoder && codec.isHardwareAccelerated && !codec.isSoftwareOnly &&
                codec.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                (width == 0 || runCatching {
                    codec.getCapabilitiesForType(mime).videoCapabilities
                        ?.areSizeAndRateSupported(width, height, fps.toDouble()) == true
                }.getOrDefault(false))
        }
    }.getOrDefault(false)
}
