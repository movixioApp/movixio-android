package top.rootu.lampa.movixio

import android.content.Context
import android.os.Handler
import android.util.Log
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.Decoder
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.VideoDecoderOutputBuffer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.video.DecoderVideoRenderer
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener
import top.rootu.lampa.helpers.isTvBox
import java.nio.ByteBuffer
import android.media.MediaCodecInfo.CodecProfileLevel as Level

/**
 * The phone's own video decoders first, FFmpeg's (libmxvideo.so, tools/mxvideo) where the phone has none, where its
 * decoders don't know the kind of stream (10-bit H.264, HEVC Main 10), and for a video its decoder failed on ([force]).
 */
@OptIn(UnstableApi::class)
internal class MxRenderers(context: Context) : DefaultRenderersFactory(context) {
    /** The phone's decoder failed on this video: FFmpeg takes it (read when the player prepares). */
    @Volatile
    var force = false

    private val selector = MediaCodecSelector { mime, secure, tunneling ->
        val found = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
        when {
            !MimeTypes.isVideo(mime) || !MxFfmpegVideo.available -> found
            force && MxFfmpegVideo.codecOf(mime) >= 0 -> emptyList()
            // MPEG-4 ASP (DivX, Xvid): phones' decoders know its simple profile only and show garbage for the rest
            mime == MimeTypes.VIDEO_MP4V -> emptyList()
            else -> found
        }.let { list ->
            // Dolby Vision the phone has no decoder for (profile 7, the Blu-ray one, has no stand-in in Media3): its
            // base picture is ordinary HEVC
            if (mime != MimeTypes.VIDEO_DOLBY_VISION || force) list
            else list + MediaCodecSelector.DEFAULT.getDecoderInfos(MimeTypes.VIDEO_H265, secure, tunneling)
        }
    }

    init {
        setMediaCodecSelector(selector)
    }

    override fun buildVideoRenderers(
        context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector, enableDecoderFallback: Boolean,
        eventHandler: Handler, eventListener: VideoRendererEventListener, allowedVideoJoiningTimeMs: Long, out: ArrayList<Renderer>,
    ) {
        out.add(
            object : MediaCodecVideoRenderer(
                context, codecAdapterFactory, mediaCodecSelector, allowedVideoJoiningTimeMs, enableDecoderFallback, eventHandler,
                eventListener, MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
            ) {
                // Another surface (the screen was off): Media3 keeps the decoder running into nowhere meanwhile and then
                // points it at the new surface, which on some phones leaves the picture standing while the sound plays.
                // A new surface gets a new decoder; without one there is none, and nothing is decoded for nobody.
                override fun codecNeedsSetOutputSurfaceWorkaround(name: String) = true
            },
        )
        if (MxFfmpegVideo.available) out.add(MxSoftVideoRenderer(context, allowedVideoJoiningTimeMs, eventHandler, eventListener))
    }
}

@OptIn(UnstableApi::class)
internal class MxSoftVideoRenderer(context: Context, joiningMs: Long, handler: Handler, listener: VideoRendererEventListener) :
    DecoderVideoRenderer(joiningMs, handler, listener, 50) {

    private var decoder: MxFfmpegVideo? = null

    private var nobody = false   // no surface: the screen is off
    private var over = false
    private val peek = DecoderInputBuffer.newNoDataInstance()

    override fun getName() = "MxSoftVideo"

    private val tv = context.isTvBox

    override fun handleMessage(messageType: Int, message: Any?) {
        if (messageType == Renderer.MSG_SET_VIDEO_OUTPUT) nobody = message == null
        super.handleMessage(messageType, message)
    }

    /**
     * Nothing is decoded for nobody: the reading only keeps to the latest key frame, and the decoder, with all it
     * remembers, goes on from there when the screen is back.
     */
    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        if (!nobody) return super.render(positionUs, elapsedRealtimeUs)
        skipSource(positionUs)
        peek.clear()
        val holder = formatHolder
        when (readSource(holder, peek, SampleStream.FLAG_PEEK or SampleStream.FLAG_OMIT_SAMPLE_DATA)) {
            C.RESULT_FORMAT_READ -> onInputFormatChanged(holder)
            C.RESULT_BUFFER_READ -> over = peek.isEndOfStream
        }
    }

    override fun isReady() = nobody || super.isReady()

    override fun isEnded() = if (nobody) over else super.isEnded()

    override fun onPositionReset(positionUs: Long, joining: Boolean) {
        over = false
        super.onPositionReset(positionUs, joining)
    }

    override fun supportsFormat(format: Format): Int {
        val mime = format.sampleMimeType
        val support = when {
            !MimeTypes.isVideo(mime) -> C.FORMAT_UNSUPPORTED_TYPE
            MxFfmpegVideo.codecOf(mime, format.codecs) < 0 -> C.FORMAT_UNSUPPORTED_SUBTYPE
            format.cryptoType != C.CRYPTO_TYPE_NONE -> C.FORMAT_UNSUPPORTED_DRM
            // as good as the phone's decoder at its limits: that one is asked first (a claim about size or level is
            // often too modest), FFmpeg comes in when it fails
            format.width * format.height > 1920 * 1088 || phoneKnows(format) -> C.FORMAT_EXCEEDS_CAPABILITIES
            else -> C.FORMAT_HANDLED
        }
        return RendererCapabilities.create(support, ADAPTIVE_NOT_SUPPORTED, TUNNELING_NOT_SUPPORTED)
    }

    /** One of the phone's decoders knows this kind of stream (its profile), whatever it says of the size. */
    private fun phoneKnows(f: Format): Boolean = try {
        val infos = MediaCodecUtil.getDecoderInfos(f.sampleMimeType!!, false, false)
        val profile = MediaCodecUtil.getCodecProfileAndLevel(f)?.first
        infos.isNotEmpty() && f.sampleMimeType != MimeTypes.VIDEO_MP4V &&
            // TV boxes name only HEVC Main and decode Main 10 with HDR all the same: theirs is tried first
            (profile == null || (tv && f.sampleMimeType == MimeTypes.VIDEO_H265 && infos.any { it.hardwareAccelerated }) || infos.any { i -> i.profileLevels.any { like(f.sampleMimeType!!, it.profile) == like(f.sampleMimeType!!, profile) } })
    } catch (e: Exception) {
        false
    }

    /** HDR10 is Main 10 with a note about the light: a decoder of Main 10 decodes it. */
    private fun like(mime: String, p: Int) =
        if (mime == MimeTypes.VIDEO_H265 && (p == Level.HEVCProfileMain10HDR10 || p == Level.HEVCProfileMain10HDR10Plus)) Level.HEVCProfileMain10 else p

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): Decoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException> =
        MxFfmpegVideo(format).also { decoder = it }

    override fun renderOutputBufferToSurface(outputBuffer: VideoDecoderOutputBuffer, surface: Surface) {
        try {
            decoder?.render(outputBuffer, surface)
        } finally {
            outputBuffer.release()
        }
    }

    override fun setDecoderOutputMode(outputMode: Int) = Unit
}

/** One stream's FFmpeg decoder. A picture stays in FFmpeg's memory, in the output buffer's own slot, until it is shown. */
@OptIn(UnstableApi::class)
@Suppress("UNCHECKED_CAST") // SimpleDecoder fills both arrays itself
internal class MxFfmpegVideo(format: Format) : SimpleDecoder<DecoderInputBuffer, VideoDecoderOutputBuffer, DecoderException>(
    arrayOfNulls<DecoderInputBuffer>(8) as Array<DecoderInputBuffer>,
    arrayOfNulls<VideoDecoderOutputBuffer>(SLOTS) as Array<VideoDecoderOutputBuffer>,
) {
    private val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
    private var ctx: Long
    private var made = 0
    private val info = LongArray(3)

    init {
        // the extractors give H.264 and HEVC headers with start codes, as the samples: FFmpeg takes them in a row
        val extra = format.initializationData.fold(ByteArray(0)) { a, b -> a + b }
        ctx = nOpen(codecOf(format.sampleMimeType, format.codecs), extra, maxOf(0, format.width), maxOf(0, format.height), threads)
        if (ctx == 0L) {
            super.release()
            throw DecoderException("FFmpeg: no decoder for ${format.sampleMimeType}")
        }
        setInitialInputBufferSize(if (format.maxInputSize > 0) format.maxInputSize else 256 * 1024)
    }

    override fun getName() = NAME

    override fun createInputBuffer() = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT, PADDING)

    override fun createOutputBuffer(): VideoDecoderOutputBuffer =
        VideoDecoderOutputBuffer { releaseOutputBuffer(it) }.apply { decoderPrivate = made++ }

    override fun createUnexpectedDecodeException(error: Throwable) = DecoderException("FFmpeg", error)

    @Suppress("DEPRECATION") // the "decode only" mark is still how SimpleDecoder is told to skip a buffer
    override fun decode(input: DecoderInputBuffer, output: VideoDecoderOutputBuffer, reset: Boolean): DecoderException? {
        val data = input.data ?: return null
        val got = nDecode(ctx, data, data.limit(), input.timeUs, reset, output.decoderPrivate, info)
        if (got < 0) return DecoderException("FFmpeg can't decode this stream")
        if (got == 0) {
            output.shouldBeSkipped = true // it comes with one of the next packets
            return null
        }
        // the picture is of an earlier packet: whether it is wanted goes by its own time, not by this packet's
        output.clearFlag(C.BUFFER_FLAG_DECODE_ONLY)
        output.init(info[0], C.VIDEO_OUTPUT_MODE_SURFACE_YUV, null)
        output.initForPrivateFrame(info[1].toInt(), info[2].toInt())
        return null
    }

    fun render(b: VideoDecoderOutputBuffer, surface: Surface) {
        if (ctx != 0L && surface.isValid && nRender(ctx, b.decoderPrivate, surface) == -2) throw DecoderException("FFmpeg: unknown kind of picture")
    }

    override fun release() {
        super.release() // its thread has ended after this
        if (ctx != 0L) nClose(ctx)
        ctx = 0L
    }

    companion object {
        const val NAME = "ffmpeg-video"
        private const val SLOTS = 8 // mxvideo.c's
        private const val PADDING = 64 // AV_INPUT_BUFFER_PADDING_SIZE

        /** The order is mxvideo.c's. */
        private val CODECS = listOf(
            MimeTypes.VIDEO_H264, MimeTypes.VIDEO_H265, MimeTypes.VIDEO_MP4V, MimeTypes.VIDEO_MP42, MimeTypes.VIDEO_MP43,
            MimeTypes.VIDEO_H263, MimeTypes.VIDEO_MPEG, MimeTypes.VIDEO_MPEG2, MimeTypes.VIDEO_VC1, MimeTypes.VIDEO_VP8, MimeTypes.VIDEO_VP9,
            MimeTypes.VIDEO_AV1, // dav1d's
        )

        val available: Boolean by lazy {
            try {
                System.loadLibrary("mxvideo")
                true
            } catch (e: Throwable) {
                Log.w("MxSoftVideo", "no library", e)
                false
            }
        }

        /** FFmpeg's decoder for the type, -1 none. Dolby Vision's base picture is HEVC (H.264 for the dva* kinds). */
        fun codecOf(mime: String?, codecs: String? = null): Int = if (!available) -1 else CODECS.indexOf(
            when {
                mime == MimeTypes.VIDEO_DIVX -> MimeTypes.VIDEO_MP43
                mime != MimeTypes.VIDEO_DOLBY_VISION -> mime
                codecs?.startsWith("dva") == true -> MimeTypes.VIDEO_H264
                codecs?.startsWith("dav1") == true -> MimeTypes.VIDEO_AV1
                else -> MimeTypes.VIDEO_H265
            },
        )

        @JvmStatic private external fun nOpen(codec: Int, extra: ByteArray, w: Int, h: Int, threads: Int): Long
        @JvmStatic private external fun nDecode(ctx: Long, data: ByteBuffer, size: Int, time: Long, flush: Boolean, slot: Int, info: LongArray): Int
        @JvmStatic private external fun nRender(ctx: Long, slot: Int, surface: Surface): Int
        @JvmStatic private external fun nClose(ctx: Long)
    }
}
