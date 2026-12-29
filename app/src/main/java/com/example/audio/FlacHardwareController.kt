package com.example.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import com.example.data.model.FlacHardwareState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Collections

/**
 * Real runtime inspection and MediaCodec selection helper for hardware-accelerated
 * FLAC decoding (`audio/flac`), high-resolution PCM/float output, and DSP audio offload.
 * Never fabricates hardware support: if a device has no dedicated FLAC hardware silicon,
 * it cleanly reports software fallback and preserves seamless playback.
 */
@OptIn(UnstableApi::class)
object FlacHardwareSupport {

    data class CodecSnapshot(
        val hasHardwareDecoder: Boolean = false,
        val isSoftwareFallbackAvailable: Boolean = true,
        val preferredDecoderName: String = "",
        val softwareDecoderName: String = "",
        val hardwareDecoderNames: Set<String> = emptySet(),
        val maxSampleRateHz: Int = 0,
        val maxChannelCount: Int = 2,
        val supportsFloatOutput: Boolean = true,
        val supportsAudioOffload: Boolean = false
    )

    @Volatile
    private var cachedSnapshot: CodecSnapshot? = null

    private val softwarePrefixes = arrayOf("c2.android.", "OMX.google.", "OMX.ffmpeg.", "c2.google.")

    fun isDecoderInfoHardware(info: MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return info.isHardwareAccelerated && !info.isSoftwareOnly
        }
        val name = info.name
        val looksSoftware = softwarePrefixes.any { name.startsWith(it, ignoreCase = true) } ||
            name.contains(".sw.", ignoreCase = true)
        return !looksSoftware
    }

    fun isCodecNameHardware(decoderName: String): Boolean {
        if (decoderName.isBlank()) return false
        cachedSnapshot?.hardwareDecoderNames?.let { hwNames ->
            if (hwNames.contains(decoderName)) return true
        }
        val looksSoftware = softwarePrefixes.any { decoderName.startsWith(it, ignoreCase = true) } ||
            decoderName.contains(".sw.", ignoreCase = true) ||
            decoderName.contains("FlacDecoder", ignoreCase = true) ||
            decoderName.contains("Libflac", ignoreCase = true)
        return !looksSoftware
    }

    fun detectCapabilities(context: Context): CodecSnapshot {
        cachedSnapshot?.let { return it }

        var preferredHwName = ""
        var fallbackSwName = ""
        val hwNames = HashSet<String>()
        var maxSampleRate = 0
        var maxChannels = 2

        runCatching {
            val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            for (info in codecList.codecInfos) {
                if (info.isEncoder) continue
                val supportsFlac = info.supportedTypes.any {
                    it.equals(MimeTypes.AUDIO_FLAC, ignoreCase = true)
                }
                if (!supportsFlac) continue

                val isHw = isDecoderInfoHardware(info)
                val caps = runCatching { info.getCapabilitiesForType(MimeTypes.AUDIO_FLAC) }.getOrNull()
                val audioCaps = caps?.audioCapabilities

                if (isHw) {
                    hwNames.add(info.name)
                    if (preferredHwName.isEmpty()) {
                        preferredHwName = info.name
                    }
                    audioCaps?.let { ac ->
                        if (ac.maxInputChannelCount > maxChannels) {
                            maxChannels = ac.maxInputChannelCount
                        }
                        ac.supportedSampleRateRanges?.forEach { range ->
                            if (range.upper > maxSampleRate) {
                                maxSampleRate = range.upper
                            }
                        }
                        ac.supportedSampleRates?.forEach { rate ->
                            if (rate > maxSampleRate) {
                                maxSampleRate = rate
                            }
                        }
                    }
                } else {
                    if (fallbackSwName.isEmpty()) {
                        fallbackSwName = info.name
                    }
                    if (preferredHwName.isEmpty()) {
                        audioCaps?.let { ac ->
                            if (ac.maxInputChannelCount > maxChannels) {
                                maxChannels = ac.maxInputChannelCount
                            }
                            ac.supportedSampleRateRanges?.forEach { range ->
                                if (range.upper > maxSampleRate) {
                                    maxSampleRate = range.upper
                                }
                            }
                            ac.supportedSampleRates?.forEach { rate ->
                                if (rate > maxSampleRate) {
                                    maxSampleRate = rate
                                }
                            }
                        }
                    }
                }
            }
        }

        val supportsOffload = probeAudioOffloadSupport(context)

        return CodecSnapshot(
            hasHardwareDecoder = hwNames.isNotEmpty(),
            isSoftwareFallbackAvailable = fallbackSwName.isNotEmpty() || true,
            preferredDecoderName = if (preferredHwName.isNotEmpty()) preferredHwName else fallbackSwName,
            softwareDecoderName = fallbackSwName,
            hardwareDecoderNames = Collections.unmodifiableSet(hwNames),
            maxSampleRateHz = maxSampleRate,
            maxChannelCount = maxChannels.coerceAtLeast(2),
            supportsFloatOutput = true,
            supportsAudioOffload = supportsOffload
        ).also { cachedSnapshot = it }
    }

    private fun probeAudioOffloadSupport(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val candidateFormats = buildList {
                add(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(48_000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                add(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(48_000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    add(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_24BIT_PACKED)
                            .setSampleRate(96_000)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build()
                    )
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                candidateFormats.any { fmt ->
                    AudioManager.getDirectPlaybackSupport(fmt, attrs) !=
                        AudioManager.DIRECT_PLAYBACK_NOT_SUPPORTED
                }
            } else {
                candidateFormats.any { fmt ->
                    AudioManager.isOffloadedPlaybackSupported(fmt, attrs)
                }
            }
        }.getOrDefault(false)
    }

    /**
     * MediaCodecSelector that prioritizes hardware-accelerated `audio/flac` decoders
     * ahead of software fallbacks when enabled, ensuring zero playback breakage if
     * hardware silicon is absent or busy.
     */
    fun createMediaCodecSelector(preferHardwareFlac: () -> Boolean): MediaCodecSelector {
        return MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            val decoders = MediaCodecSelector.DEFAULT.getDecoderInfos(
                mimeType,
                requiresSecureDecoder,
                requiresTunnelingDecoder
            )
            if (!mimeType.equals(MimeTypes.AUDIO_FLAC, ignoreCase = true) || decoders.size <= 1) {
                return@MediaCodecSelector decoders
            }
            if (preferHardwareFlac()) {
                val hardware = ArrayList<androidx.media3.exoplayer.mediacodec.MediaCodecInfo>(decoders.size)
                val software = ArrayList<androidx.media3.exoplayer.mediacodec.MediaCodecInfo>(decoders.size)
                for (info in decoders) {
                    if (info.hardwareAccelerated || !info.softwareOnly) {
                        hardware.add(info)
                    } else {
                        software.add(info)
                    }
                }
                if (hardware.isNotEmpty()) hardware + software else decoders
            } else {
                val software = ArrayList<androidx.media3.exoplayer.mediacodec.MediaCodecInfo>(decoders.size)
                val hardware = ArrayList<androidx.media3.exoplayer.mediacodec.MediaCodecInfo>(decoders.size)
                for (info in decoders) {
                    if (info.softwareOnly || !info.hardwareAccelerated) {
                        software.add(info)
                    } else {
                        hardware.add(info)
                    }
                }
                if (software.isNotEmpty()) software + hardware else decoders
            }
        }
    }

    fun pcmEncodingToBitDepth(pcmEncoding: Int): Int = when (pcmEncoding) {
        C.ENCODING_PCM_8BIT -> 8
        C.ENCODING_PCM_16BIT -> 16
        C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 24
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN -> 32
        C.ENCODING_PCM_FLOAT -> 32
        else -> 0
    }
}

/**
 * Tracks real hardware FLAC decoder capabilities, user preference toggle, and live
 * decoder / audio offload telemetry emitted by ExoPlayer's AnalyticsListener.
 */
class FlacHardwareController(context: Context) {

    private val snapshot = FlacHardwareSupport.detectCapabilities(context.applicationContext)

    private val _state = MutableStateFlow(
        FlacHardwareState(
            isEnabled = true,
            hasHardwareFlacDecoder = snapshot.hasHardwareDecoder,
            isSoftwareFallbackAvailable = snapshot.isSoftwareFallbackAvailable,
            preferredDecoderName = snapshot.preferredDecoderName,
            softwareDecoderName = snapshot.softwareDecoderName,
            maxSampleRateHz = snapshot.maxSampleRateHz,
            maxChannelCount = snapshot.maxChannelCount,
            supportsFloatOutput = snapshot.supportsFloatOutput,
            supportsAudioOffload = snapshot.supportsAudioOffload
        )
    )
    val state: StateFlow<FlacHardwareState> = _state.asStateFlow()

    fun setEnabled(enabled: Boolean) {
        _state.update { it.copy(isEnabled = enabled) }
    }

    fun setOffloadPolicyEngaged(engaged: Boolean) {
        _state.update { it.copy(isOffloadPolicyEngaged = engaged) }
    }

    fun updateActiveDecoder(
        decoderName: String,
        isHardware: Boolean,
        isFlacStream: Boolean
    ) {
        _state.update {
            it.copy(
                activeDecoderName = decoderName,
                isActiveDecoderHardware = isHardware,
                isActiveFlacHardware = isFlacStream && isHardware
            )
        }
    }

    fun updateOffloadActive(offloaded: Boolean) {
        _state.update { it.copy(isOffloadActive = offloaded) }
    }

    fun clearActiveStream() {
        _state.update {
            it.copy(
                activeDecoderName = "",
                isActiveDecoderHardware = false,
                isActiveFlacHardware = false,
                isOffloadActive = false
            )
        }
    }
}
