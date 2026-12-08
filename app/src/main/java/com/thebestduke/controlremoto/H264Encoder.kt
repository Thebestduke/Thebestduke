package com.thebestduke.controlremoto

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.view.Surface

/**
 * Codificador de video H.264 por hardware. La pantalla virtual dibuja directamente
 * sobre [surface] (sin copias en la CPU) y cada fotograma comprimido se entrega a [sink].
 */
class H264Encoder(
    private val handler: Handler,
    private val sink: (type: Int, data: ByteArray) -> Unit,
    private val onFailure: (String) -> Unit,
) {
    companion object {
        const val TYPE_CONFIG = 1
        const val TYPE_KEY = 2
        const val TYPE_DELTA = 3
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

        /** Ajusta el tamaño a lo que admite el codificador del equipo (múltiplos de 8). */
        fun fitSize(width: Int, height: Int): Pair<Int, Int> {
            var w = width / 8 * 8
            var h = height / 8 * 8
            val caps = encoderCaps() ?: return w to h
            var guard = 0
            while (!caps.isSizeSupported(w, h) && guard++ < 20) {
                w = (w * 0.85).toInt() / 8 * 8
                h = (h * 0.85).toInt() / 8 * 8
            }
            return w to h
        }

        private fun encoderCaps(): MediaCodecInfo.VideoCapabilities? = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .firstOrNull { it.isEncoder && it.supportedTypes.any { t -> t.equals(MIME, true) } }
                ?.getCapabilitiesForType(MIME)?.videoCapabilities
        } catch (e: Exception) {
            null
        }
    }

    private var codec: MediaCodec? = null
    var surface: Surface? = null
        private set
    private var lastKeyRequest = 0L

    private fun format(w: Int, h: Int, q: StreamQuality, highProfile: Boolean) =
        MediaFormat.createVideoFormat(MIME, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, q.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, q.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)
            // Si la pantalla no cambia, repite el último fotograma cada 100 ms:
            // el controlador siempre recibe imagen y la calidad se afina sola.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // tiempo real
            if (Build.VERSION.SDK_INT >= 29) {
                setFloat("max-fps-to-encoder", q.fps.toFloat())
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) // sin fotogramas B: menor latencia
            }
            if (highProfile) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
            }
        }

    /** Devuelve true si el codificador quedó funcionando. */
    fun start(w: Int, h: Int, q: StreamQuality): Boolean {
        release()
        for (high in listOf(true, false)) {
            var c: MediaCodec? = null
            try {
                c = MediaCodec.createEncoderByType(MIME)
                c.setCallback(callback, handler)
                c.configure(format(w, h, q, high), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val s = c.createInputSurface()
                c.start()
                codec = c
                surface = s
                return true
            } catch (e: Exception) {
                try {
                    c?.release()
                } catch (ignored: Exception) {
                }
            }
        }
        return false
    }

    fun requestKeyFrame() {
        val c = codec ?: return
        val now = SystemClock.uptimeMillis()
        if (now - lastKeyRequest < 500) return
        lastKeyRequest = now
        try {
            c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        } catch (e: Exception) {
            // El codificador se está cerrando.
        }
    }

    fun release() {
        val c = codec
        codec = null
        try {
            c?.stop()
        } catch (e: Exception) {
        }
        try {
            c?.release()
        } catch (e: Exception) {
        }
        surface?.release()
        surface = null
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (codec !== this@H264Encoder.codec) return
            try {
                if (info.size > 0) {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null) {
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val data = ByteArray(info.size)
                        buffer.get(data)
                        val type = when {
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 -> TYPE_CONFIG
                            info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 -> TYPE_KEY
                            else -> TYPE_DELTA
                        }
                        sink(type, data)
                    }
                }
                codec.releaseOutputBuffer(index, false)
            } catch (e: IllegalStateException) {
                // Codificador detenido mientras entregaba el fotograma.
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            if (codec === this@H264Encoder.codec) onFailure("Error del codificador de video: ${e.diagnosticInfo}")
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit
    }
}
