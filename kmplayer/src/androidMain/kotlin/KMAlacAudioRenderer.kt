package dev.brahmkshatriya.kmplayer.internal

import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DecoderAudioRenderer
import java.nio.ByteBuffer

@OptIn(UnstableApi::class)
internal class AlacDecoderException(
    message: String,
    cause: Throwable? = null,
) : DecoderException(message, cause)

@OptIn(UnstableApi::class)
internal class KMAlacMedia3Decoder(
    val config: AlacConfig,
    val outputPcmEncoding: Int,
    numInputBuffers: Int = 16,
    numOutputBuffers: Int = 16,
    initialInputBufferSize: Int = 64 * 1024,
) : SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, AlacDecoderException>(
    arrayOfNulls(numInputBuffers),
    arrayOfNulls(numOutputBuffers),
) {
    private val frameDecoder = AlacFrameDecoder(
        config = config,
        force16BitOutput = outputPcmEncoding == C.ENCODING_PCM_16BIT && config.bitDepth != 16,
    )
    private var scratchPacket = ByteArray(maxOf(initialInputBufferSize, config.maxFrameBytes.coerceAtLeast(4096)))

    init {
        setInitialInputBufferSize(initialInputBufferSize)
    }

    override fun getName(): String = "KMAlacDecoder"

    override fun createInputBuffer(): DecoderInputBuffer =
        DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT)

    override fun createOutputBuffer(): SimpleDecoderOutputBuffer =
        SimpleDecoderOutputBuffer(::releaseOutputBuffer)

    override fun createUnexpectedDecodeException(error: Throwable): AlacDecoderException =
        AlacDecoderException("Unexpected ALAC decode error", error)

    override fun decode(
        inputBuffer: DecoderInputBuffer,
        outputBuffer: SimpleDecoderOutputBuffer,
        reset: Boolean,
    ): AlacDecoderException? {
        val data = inputBuffer.data ?: return null
        val size = data.remaining()
        if (size <= 0) {
            outputBuffer.init(inputBuffer.timeUs, 0)
            return null
        }
        val bytes: ByteArray
        val offset: Int
        if (data.hasArray()) {
            bytes = data.array()
            offset = data.arrayOffset() + data.position()
        } else {
            if (scratchPacket.size < size) {
                scratchPacket = ByteArray(size)
            }
            data.duplicate().get(scratchPacket, 0, size)
            bytes = scratchPacket
            offset = 0
        }
        val outBuf: ByteBuffer = outputBuffer.init(inputBuffer.timeUs, frameDecoder.maxOutputFrameBytes())
        val written = try {
            frameDecoder.decodeFrame(bytes, offset, size, outBuf)
        } catch (error: Throwable) {
            return AlacDecoderException("Failed to decode ALAC frame", error)
        }
        if (written < 0) {
            return AlacDecoderException("Malformed ALAC frame")
        }
        outBuf.flip()
        return null
    }
}

/**
 * Software Media3 [DecoderAudioRenderer] for Apple Lossless (`audio/alac`), enabling bit-perfect
 * ALAC playback on Android devices that lack a platform MediaCodec ALAC decoder.
 */
@OptIn(UnstableApi::class)
internal class KMAlacAudioRenderer(
    eventHandler: Handler?,
    eventListener: AudioRendererEventListener?,
    audioSink: AudioSink,
) : DecoderAudioRenderer<KMAlacMedia3Decoder>(eventHandler, eventListener, audioSink) {

    override fun getName(): String = "KMAlacAudioRenderer"

    override fun supportsFormatInternal(format: Format): Int {
        if (!MimeTypes.AUDIO_ALAC.equals(format.sampleMimeType, ignoreCase = true)) {
            return C.FORMAT_UNSUPPORTED_TYPE
        }
        if (format.cryptoType != C.CRYPTO_TYPE_NONE) {
            return C.FORMAT_UNSUPPORTED_DRM
        }
        val cookie = format.initializationData.firstOrNull() ?: return C.FORMAT_UNSUPPORTED_SUBTYPE
        val config = AlacConfig.parse(cookie) ?: return C.FORMAT_UNSUPPORTED_SUBTYPE
        val encoding = resolveSupportedPcmEncoding(config) ?: return C.FORMAT_UNSUPPORTED_SUBTYPE
        return if (sinkSupportsFormat(buildPcmOutputFormat(config, encoding))) {
            C.FORMAT_HANDLED
        } else {
            C.FORMAT_UNSUPPORTED_SUBTYPE
        }
    }

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): KMAlacMedia3Decoder {
        val cookie = format.initializationData.firstOrNull()
            ?: throw AlacDecoderException("Missing ALAC initializationData cookie")
        val config = AlacConfig.parse(cookie)
            ?: throw AlacDecoderException("Invalid ALAC initializationData cookie (${cookie.size} bytes)")
        val encoding = resolveSupportedPcmEncoding(config) ?: C.ENCODING_PCM_16BIT
        val initialSize = format.maxInputSize.takeIf { it > 0 }
            ?: config.maxFrameBytes.takeIf { it > 0 }
            ?: (64 * 1024)
        return KMAlacMedia3Decoder(
            config = config,
            outputPcmEncoding = encoding,
            initialInputBufferSize = initialSize,
        )
    }

    override fun getOutputFormat(decoder: KMAlacMedia3Decoder): Format =
        buildPcmOutputFormat(decoder.config, decoder.outputPcmEncoding)

    private fun resolveSupportedPcmEncoding(config: AlacConfig): Int? {
        val preferred = when (config.bitDepth) {
            16 -> C.ENCODING_PCM_16BIT
            20, 24 -> C.ENCODING_PCM_24BIT
            32 -> C.ENCODING_PCM_32BIT
            else -> C.ENCODING_PCM_16BIT
        }
        if (sinkSupportsFormat(buildPcmOutputFormat(config, preferred))) return preferred
        if (preferred != C.ENCODING_PCM_16BIT &&
            sinkSupportsFormat(buildPcmOutputFormat(config, C.ENCODING_PCM_16BIT))
        ) {
            return C.ENCODING_PCM_16BIT
        }
        return null
    }

    private fun buildPcmOutputFormat(config: AlacConfig, encoding: Int): Format =
        Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setChannelCount(config.numChannels)
            .setSampleRate(config.sampleRate)
            .setPcmEncoding(encoding)
            .build()
}
